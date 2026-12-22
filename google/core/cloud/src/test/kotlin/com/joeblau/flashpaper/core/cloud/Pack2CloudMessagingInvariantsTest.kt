package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.google.firebase.Timestamp
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive JVM/Robolectric unit test suite covering every Pack 2 cloud messaging,
 * PKI, push sync, flush, retention, and security invariant:
 * F014, F030, F034, F037, F038, F039, F041, F043, F050, F054, F062, F063,
 * F096, F098, F118, F126, F140, F141, F149, F184, F226.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack2CloudMessagingInvariantsTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "pack2_${UUID.randomUUID()}.preferences_pb") },
        )

    private fun withScope(block: suspend CoroutineScope.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F014: Auto-flush policy serialization & cancellation
    // -------------------------------------------------------------------------

    @Test
    fun f014_setAutoFlushPolicyCancelsInFlightAutoFlushAndPreventsStaleDeletes() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f014")
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val uid = auth.currentUidOrNull()!!
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        pki.ensureKeysBootstrapped().getOrThrow()

        val scanStarted = CompletableDeferred<Unit>()
        val allowScanReturn = CompletableDeferred<Unit>()
        val deletedIds = CopyOnWriteArrayList<String>()
        val nowMs = 1_700_000_000_000L
        val oldTimestamp = nowMs - (30L * 86_400_000L)

        val backend = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
            override suspend fun scanFlushableHeaders(
                groups: List<FlashGroup>,
                currentUserUid: String,
            ): List<FlushableServerRecord> {
                scanStarted.complete(Unit)
                allowScanReturn.await()
                return listOf(
                    FlushableServerRecord(
                        recordId = "old-msg-1",
                        recordType = CloudRecordType.MESSAGE,
                        scope = CloudDatabaseScope.PUBLIC,
                        groupId = null,
                        createdAtEpochMs = oldTimestamp,
                        recipientUid = currentUserUid,
                        creatorUid = "sender",
                    ),
                )
            }

            override suspend fun deleteMessages(
                scope: CloudDatabaseScope,
                groupId: String?,
                recordIds: List<String>,
            ): Int {
                deletedIds.addAll(recordIds)
                return recordIds.size
            }
        }

        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { emptyList() },
            remoteBackendOverride = backend,
            scope = scope,
            clockMs = { nowMs },
        )
        repo.setAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK)

        val autoFlush = async { repo.autoFlushExpiredMessagesIfEnabled(nowEpochMs = nowMs) }
        withTimeout(20_000L) { scanStarted.await() }

        // User switches policy to OFF while auto-flush is scanning: cancels in-flight flush!
        val policySwitch = async { repo.setAutoFlushPolicy(AutoFlushPolicy.OFF) }
        delay(50)
        allowScanReturn.complete(Unit)
        policySwitch.await()

        val caughtCancel = runCatching { autoFlush.await() }.exceptionOrNull()
        assertTrue(
            "In-flight auto-flush must be cancelled or prevented from deleting after policy switch",
            caughtCancel is CancellationException || deletedIds.isEmpty(),
        )
        assertTrue("Stale ONE_WEEK auto-flush must not delete messages after policy switched to OFF", deletedIds.isEmpty())
        // The stored-settings stream may still be delivering the earlier value.
        withTimeout(20_000L) { while (repo.autoFlushPolicy.value != AutoFlushPolicy.OFF) delay(10) }
    }

    // -------------------------------------------------------------------------
    // F030 & F126: Durable consumeLocalTap + file retention barrier
    // -------------------------------------------------------------------------

    @Test
    fun f030_f126_consumeLocalTapDefersUnlinkUntilRetainedReleasedAndSurvivesCallerCancellation() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f030")
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val uid = auth.currentUidOrNull()!!
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { emptyList() },
            remoteBackendOverride = InMemoryMessageStoreBackend(),
            scope = scope,
        )

        val tapFile = MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        val loaded = repo.loadLocalInbox(uid)
        assertEquals(1, loaded.size)
        val tapId = loaded.single().id

        // Hold retention token (simulating in-flight Heart/Export) and call consumeLocalTap from a short-lived job.
        assertTrue(repo.supportsFileRetention)
        val release = repo.retainLocalTapFile(tapId)
        val callerJob = async { repo.consumeLocalTap(tapId) }

        // Tap immediately vanishes from UI inboxTaps, while backing file stays intact on disk!
        withTimeout(20_000L) {
            while (repo.inboxTaps.value.isNotEmpty()) delay(10)
        }
        assertTrue("Retained inbox file must remain on disk until save/export releases it", tapFile.exists())

        // Cancel the caller (simulating PlaybackViewModel.onCleared() / route pop) BEFORE releasing retention!
        callerJob.cancel()
        delay(50)
        assertTrue("File must still remain intact while retention token is active", tapFile.exists())

        // Release retention -> durable repositoryScope cleanup must still unlink the file!
        release()
        withTimeout(20_000L) {
            while (tapFile.exists()) delay(10)
        }
        assertFalse("Durable consumeLocalTap must unlink file after retention releases despite caller cancellation", tapFile.exists())
    }

    /** Holds every launched coroutine until the test opens it, like a busy device at startup. */
    private class HeldDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val held = mutableListOf<Runnable>()
        private var isOpen = false
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            val runNow = synchronized(held) { if (!isOpen) held += block; isOpen }
            if (runNow) Dispatchers.IO.dispatch(context, block)
        }
        fun open() {
            val waiting = synchronized(held) { isOpen = true; held.toList().also { held.clear() } }
            waiting.forEach { Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, it) }
        }
    }

    @Test
    fun aFlashViewedBeforeTheFirstAccountEventStaysGone() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("slow-start")
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val uid = auth.currentUidOrNull()!!
        val slowStart = HeldDispatcher()
        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() }),
            groupsProvider = { emptyList() },
            remoteBackendOverride = InMemoryMessageStoreBackend(),
            scope = CoroutineScope(scope.coroutineContext + slowStart),
        )
        repeat(2) {
            MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO).apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            }
        }
        val taps = repo.loadLocalInbox(uid)
        assertEquals(2, taps.size)
        val viewed = taps.first().id
        val unread = taps.last().id
        val release = repo.retainLocalTapFile(viewed)
        val consume = async { repo.consumeLocalTap(viewed) }
        withTimeout(20_000L) { while (repo.inboxTaps.value.size != 1) delay(5) }

        val seen = CopyOnWriteArrayList<List<String>>()
        val watcher = scope.launch { repo.inboxTaps.collect { inbox -> seen += inbox.map { it.id } } }
        withTimeout(20_000L) { while (seen.isEmpty()) delay(5) }
        slowStart.open()
        delay(500)
        assertTrue("The viewed flash came back or the unread one vanished: $seen", seen.all { it == listOf(unread) })
        release()
        consume.await().getOrThrow()
        assertEquals(listOf(unread), repo.inboxTaps.value.map { it.id })
        watcher.cancel()
    }

    // -------------------------------------------------------------------------
    // F034: Storage / Drive ciphertext path boundary validation
    // -------------------------------------------------------------------------

    @Test
    fun f034_storageAndDriveCiphertextPathValidatorsRejectOutOfScopePointers() {
        // Valid Drive paths
        assertTrue(FirestoreMessageStoreBackend.isValidDriveCiphertextPath("drive:abcDEF_123-xyz"))
        assertFalse(FirestoreMessageStoreBackend.isValidDriveCiphertextPath("drive:../escape"))
        assertFalse(FirestoreMessageStoreBackend.isValidDriveCiphertextPath("drive:"))
        assertFalse(FirestoreMessageStoreBackend.isValidDriveCiphertextPath("drive:a/b"))

        // Valid & invalid message paths
        val validGroupMsgPath = CloudSchema.messageAssetStoragePath("group1", "msg1", "ciphertext")
        assertEquals(
            validGroupMsgPath,
            FirestoreMessageStoreBackend.resolveValidatedMessageCiphertextPath(
                ciphertextStoragePath = validGroupMsgPath,
                ciphertextPath = null,
                scope = CloudDatabaseScope.PRIVATE,
                groupId = "group1",
                messageId = "msg1",
            ),
        )
        assertEquals(
            "drive:file_123",
            FirestoreMessageStoreBackend.resolveValidatedMessageCiphertextPath(
                ciphertextStoragePath = null,
                ciphertextPath = "drive:file_123",
                scope = CloudDatabaseScope.PRIVATE,
                groupId = "group1",
                messageId = "msg1",
            ),
        )
        // Cross-group & traversal paths MUST be rejected!
        assertNull(
            FirestoreMessageStoreBackend.resolveValidatedMessageCiphertextPath(
                ciphertextStoragePath = CloudSchema.messageAssetStoragePath("otherGroup", "msg1", "ciphertext"),
                ciphertextPath = null,
                scope = CloudDatabaseScope.SHARED,
                groupId = "group1",
                messageId = "msg1",
            ),
        )
        assertNull(
            FirestoreMessageStoreBackend.resolveValidatedMessageCiphertextPath(
                ciphertextStoragePath = "users/victim/avatars/avatar.jpg",
                ciphertextPath = null,
                scope = CloudDatabaseScope.PUBLIC,
                groupId = null,
                messageId = "msg1",
            ),
        )
        assertNull(
            FirestoreMessageStoreBackend.resolveValidatedMessageCiphertextPath(
                ciphertextStoragePath = "groups/group1/messages/../secret.dat",
                ciphertextPath = null,
                scope = CloudDatabaseScope.PRIVATE,
                groupId = "group1",
                messageId = "msg1",
            ),
        )

        // Valid & invalid video envelope paths
        val validVideoPath = CloudSchema.videoEnvelopeStoragePath("group1", "video-abc")
        assertEquals(
            validVideoPath,
            FirestoreMessageStoreBackend.resolveValidatedVideoCiphertextPath(
                ciphertextStoragePath = validVideoPath,
                ciphertextPath = null,
                groupId = "group1",
                envelopeId = "video-abc",
            ),
        )
        assertNull(
            FirestoreMessageStoreBackend.resolveValidatedVideoCiphertextPath(
                ciphertextStoragePath = CloudSchema.videoEnvelopeStoragePath("otherGroup", "video-abc"),
                ciphertextPath = null,
                groupId = "group1",
                envelopeId = "video-abc",
            ),
        )
    }

    // -------------------------------------------------------------------------
    // F037: Account deletion flushes joined-group messages & incoming movie-* records
    // -------------------------------------------------------------------------

    @Test
    fun f037_inMemoryScanFlushableHeadersRespectsGroupScopeAndAccountDeletionFlushesLegacyMovies() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f037")
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("bob-token", "Bob", "bob@example.com", null).getOrThrow()
        val bobUid = auth.currentUidOrNull()!!
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        val backend = InMemoryMessageStoreBackend()
        val nowMs = 1_700_000_000_000L

        val joinedGroup = FlashGroup(
            id = "joined-group-1",
            name = "Friends",
            ownerUid = "alice",
            isOwned = false,
            hasCloudDocument = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true), GroupMember(bobUid, "Bob")),
        )
        val legacyMovieToBob = RemoteEncryptedMessage(
            recordId = "movie-legacy-1",
            groupId = joinedGroup.id,
            scope = CloudDatabaseScope.SHARED,
            senderUid = "alice",
            recipientUid = bobUid,
            mediaType = CaptureMediaType.VIDEO,
            notificationTitle = "",
            senderSigningPublicKey = ByteArray(32),
            ephemeralPublicKey = ByteArray(32),
            ciphertext = byteArrayOf(1, 2, 3),
            signature = ByteArray(64),
            createdAtEpochMs = nowMs - 1_000L,
        )
        val photoToBob = legacyMovieToBob.copy(recordId = "photo-1", mediaType = CaptureMediaType.PHOTO)
        backend.uploadEncryptedMessages(listOf(legacyMovieToBob, photoToBob))

        // Without the joined group in scope, scanFlushableHeaders returns nothing (mirrors Firestore membership rules).
        assertTrue(backend.scanFlushableHeaders(emptyList(), bobUid).isEmpty())

        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { emptyList() },
            remoteBackendOverride = backend,
            scope = scope,
            clockMs = { nowMs },
        )

        // Normal manual flush protects movie-* records.
        val normalFlush = repo.flushUndownloadedMessages(
            window = MessageFlushWindow.ALL,
            nowEpochMs = nowMs,
            groupsOverride = listOf(joinedGroup),
            includeIncomingLegacyMovies = false,
        ).getOrThrow()
        assertEquals(1, normalFlush.deletedCount)
        assertEquals(1, backend.scanFlushableHeaders(listOf(joinedGroup), bobUid).size)

        // Account-deletion flush includes incoming legacy movie-* records while joinedGroup is still accessible.
        val deletionFlush = repo.flushUndownloadedMessages(
            window = MessageFlushWindow.ALL,
            nowEpochMs = nowMs,
            groupsOverride = listOf(joinedGroup),
            includeIncomingLegacyMovies = true,
        ).getOrThrow()
        assertEquals(1, deletionFlush.deletedCount)
        assertEquals(0, deletionFlush.failedCount)
        assertTrue(backend.scanFlushableHeaders(listOf(joinedGroup), bobUid).isEmpty())
    }

    // -------------------------------------------------------------------------
    // F038: Resilient PKI public key parsing (no ClassCastException / legacy variants)
    // -------------------------------------------------------------------------

    @Test
    fun f038_parsePublicKeyDataHandlesLegacyBase64AndNeverThrowsOnMalformedFields() {
        val enc = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val sig = PublicKeyCryptography.generateSigningKeyPair().publicKey
        val uid = "alice"
        val docId = CloudSchema.publicKeyDocumentId(uid)

        // Valid legacy Base64 string encoding
        val legacyParsed = FirestoreRemotePkiStoreBackend.parsePublicKeyData(
            documentId = docId,
            data = mapOf(
                "ownerUid" to uid,
                "creatorUid" to uid,
                "encryptionKeyBase64" to Base64.getEncoder().encodeToString(enc),
                "signingKeyBase64" to Base64.getEncoder().encodeToString(sig),
                CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue to 1L,
                CloudSchema.CryptoKey.CRYPTO_VERSION.rawValue to 2,
                "updatedAtEpochMs" to 12345L,
            ),
        )
        assertNotNull(legacyParsed)
        assertArrayEquals(enc, legacyParsed!!.agreementPublicKey)
        assertArrayEquals(sig, legacyParsed.signingPublicKey)
        assertEquals(1, legacyParsed.videoEnvelopeVersion)
        assertEquals(2, legacyParsed.cryptoVersion)

        // Malformed wrong field types (Ints/Maps/invalid Base64) return null safely instead of throwing!
        val malformed = FirestoreRemotePkiStoreBackend.parsePublicKeyData(
            documentId = docId,
            data = mapOf(
                "ownerUid" to 42,
                CloudSchema.CryptoKey.CREATOR.rawValue to uid,
                CloudSchema.CryptoKey.ENCRYPTION.rawValue to "!!!not-base64!!!",
                CloudSchema.CryptoKey.SIGNING.rawValue to mapOf("nested" to true),
                CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue to "not-a-number",
            ),
        )
        assertNull(malformed)
    }

    // -------------------------------------------------------------------------
    // F039: Idempotent deleteMessageChunk on concurrent deletion / permission races
    // -------------------------------------------------------------------------

    @Test
    fun f039_deleteMessageChunkTreatsAlreadyDeletedAndConfirmedAbsentPermissionDeniedAsDeleted() = withScope {
        val storageDeleted = mutableListOf<String>()
        val batchDeleted = mutableListOf<String>()
        val singleDeleted = mutableListOf<String>()

        val raceGoneLegacyPath = CloudSchema.messageAssetStoragePath("public", "race-gone", "ciphertext")
        val deletedCount = FirestoreMessageStoreBackend.deleteMessageChunk(
            scope = CloudDatabaseScope.PUBLIC,
            groupId = null,
            recordIds = listOf("missing-null", "not-found", "perm-absent", "perm-present", "poisoned-ptr", "race-gone"),
            currentUid = "alice",
            fetchDoc = { id ->
                when (id) {
                    "missing-null" -> null
                    "not-found" -> throw FirebaseFirestoreException("gone", FirebaseFirestoreException.Code.NOT_FOUND)
                    "perm-absent" -> throw FirebaseFirestoreException("denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                    "perm-present" -> throw FirebaseFirestoreException("denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                    "poisoned-ptr" -> mapOf(
                        "creatorUid" to "alice",
                        "ciphertextStoragePath" to "users/victim/secrets.bin", // out of scope -> skipped for Storage, still deleted from Firestore!
                    )
                    "race-gone" -> mapOf(
                        "creatorUid" to "alice",
                        "ciphertextStoragePath" to raceGoneLegacyPath,
                    )
                    else -> null
                }
            },
            confirmStillExists = { id ->
                id == "perm-present" // perm-absent and race-gone confirmed absent; perm-present still exists
            },
            deleteLegacyStorage = { pointer -> storageDeleted.add(pointer) },
            commitBatchDelete = { throw FirebaseFirestoreException("batch race", FirebaseFirestoreException.Code.PERMISSION_DENIED) },
            deleteSingleDoc = { id ->
                if (id == "race-gone") {
                    throw FirebaseFirestoreException("already deleted", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                }
                singleDeleted.add(id)
            },
        )

        // 5 of 6 succeed: missing-null, not-found, perm-absent, poisoned-ptr, race-gone. Only perm-present fails!
        assertEquals(5, deletedCount)
        assertEquals(listOf(raceGoneLegacyPath), storageDeleted)
        assertEquals(listOf("poisoned-ptr"), singleDeleted)
        assertTrue(batchDeleted.isEmpty())
    }

    // -------------------------------------------------------------------------
    // F041: Direct SignedIn(A) -> SignedIn(B) account switch clears caches & friends
    // -------------------------------------------------------------------------

    @Test
    fun f041_directAccountSwitchClearsFriendsAndInboxCachesWithoutSignedOutTransition() = withScope { scope ->
        val firebase = FakeFirebaseIdentityBackend().apply {
            accounts["alice-tok"] = FirebaseIdentity("alice", "alice@example.com")
            accounts["bob-tok"] = FirebaseIdentity("bob", "bob@example.com")
            profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
            profiles["bob"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Bob")
        }
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f041")
        val auth = GoogleAuthRepository(
            dataStore = dataStore,
            scope = scope,
            firebaseIdentityBackend = firebase,
        )
        auth.signInWithGoogle("alice-tok", "Alice", "alice@example.com", null).getOrThrow()

        val refreshStarted = CompletableDeferred<Unit>()
        val allowRefreshFinish = CompletableDeferred<Unit>()
        val aliceGroups = listOf(
            FlashGroup(
                id = "g-alice",
                name = "Alice Group",
                ownerUid = "alice",
                isOwned = true,
                members = listOf(
                    GroupMember("alice", "Alice", isOwner = true, isAccepted = true),
                    GroupMember("friend-a", "Alice Friend", isAccepted = true),
                ),
            ),
        )
        val users = CloudUserRepository(
            authRepository = auth,
            rootDir = root,
            groupsProvider = { if (auth.currentUidOrNull() == "alice") aliceGroups else emptyList() },
            scope = scope,
            serverAliasFetcher = { uids ->
                if ("friend-a" in uids) {
                    refreshStarted.complete(Unit)
                    allowRefreshFinish.await()
                    listOf(com.joeblau.flashpaper.core.model.FlashUser("friend-a", "Alice Friend"))
                } else {
                    emptyList()
                }
            },
        )

        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        val messages = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { emptyList() },
            remoteBackendOverride = InMemoryMessageStoreBackend(),
            scope = scope,
        )
        val aliceFile = MediaStoragePaths.nextInboxFile(root, "alice", CaptureMediaType.PHOTO).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        messages.loadLocalInbox("alice")
        assertEquals(1, messages.inboxTaps.value.size)

        // Start refreshFriends for Alice, then switch directly to Bob while it's in flight!
        val refreshJob = async { users.refreshFriends() }
        withTimeout(20_000L) { refreshStarted.await() }

        auth.signInWithGoogle("bob-tok", "Bob", "bob@example.com", null).getOrThrow()
        allowRefreshFinish.complete(Unit)
        refreshJob.await()

        withTimeout(20_000L) {
            while (messages.inboxTaps.value.isNotEmpty() || users.friends.value.isNotEmpty()) {
                delay(10)
            }
        }
        assertTrue("Alice's friends must never bleed into Bob's session", users.friends.value.isEmpty())
        assertTrue("Alice's inbox must clear immediately on direct switch to Bob", messages.inboxTaps.value.isEmpty())
        assertTrue(aliceFile.exists()) // Disk file preserved for Alice, only in-memory state cleared.
    }

    // -------------------------------------------------------------------------
    // F043: Reject unverified VideoEnvelope header BEFORE downloading ciphertext
    // -------------------------------------------------------------------------

    @Test
    fun f043_syncInboxDoesNotDownloadVideoCiphertextWhenHeaderSignatureIsInvalid() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f043")
        val pkiBackend = InMemoryRemotePkiStoreBackend()
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("bob-tok", "Bob", "bob@example.com", null).getOrThrow()
        val bobUid = auth.currentUidOrNull()!!
        val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = pkiBackend)
        bobPki.ensureKeysBootstrapped().getOrThrow()

        // Publish Alice's authoritative keys, then seal a VideoEnvelope with an IMPOSTOR signing key!
        val aliceAuthKeys = PublicKeyCryptography.generateSigningKeyPair()
        val aliceEncKeys = PublicKeyCryptography.generateAgreementKeyPair()
        pkiBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId("alice"),
                ownerUid = "alice",
                creatorUid = "alice",
                agreementPublicKey = aliceEncKeys.publicKey,
                signingPublicKey = aliceAuthKeys.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 1_000L,
            ),
        )
        val impostorSigning = PublicKeyCryptography.generateSigningKeyPair()
        val bobEncPub = bobPki.localDecryptionKeyPairs().first().publicKey
        val forgedEnvelope = VideoEnvelopeCodec().seal(
            videoBytes = "forged-video-64mb-bait".toByteArray(),
            recipients = mapOf(bobUid to bobEncPub),
            senderSigningPrivateKey = impostorSigning.privateKey,
            groupId = "g1",
            notification = "",
            bindContext = true,
        )
        val group = FlashGroup(
            id = "g1",
            name = "Group 1",
            ownerUid = "alice",
            isOwned = false,
            hasCloudDocument = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true), GroupMember(bobUid, "Bob")),
        )

        val baseBackend = InMemoryMessageStoreBackend()
        baseBackend.uploadVideoEnvelope(
            RemoteVideoEnvelopeRecord(
                envelopeId = forgedEnvelope.envelopeId,
                groupId = "g1",
                scope = CloudDatabaseScope.SHARED,
                senderUid = "alice",
                manifestBytes = forgedEnvelope.manifestBytes,
                manifestSignature = forgedEnvelope.manifestSignature,
                createdAtEpochMs = 2_000L,
            ),
            forgedEnvelope.ciphertext,
        )
        val downloadAttempts = AtomicInteger(0)
        val trackingBackend = object : RemoteMessageStoreBackend by baseBackend {
            override suspend fun downloadVideoEnvelopeCiphertext(
                groupId: String,
                envelopeId: String,
                downloadBudget: InboxDownloadBudget?,
            ): ByteArray? {
                downloadAttempts.incrementAndGet()
                return baseBackend.downloadVideoEnvelopeCiphertext(groupId, envelopeId, downloadBudget)
            }
        }

        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = bobPki,
            groupsProvider = { listOf(group) },
            remoteBackendOverride = trackingBackend,
            scope = scope,
        )
        repo.syncInbox(silent = true)

        assertEquals(
            "Ciphertext download MUST NOT execute when VideoEnvelope header fails authentication",
            0,
            downloadAttempts.get(),
        )
        assertTrue(repo.inboxTaps.value.isEmpty())
    }

    // -------------------------------------------------------------------------
    // F050: PKI resetKeys deletes stale per-device key documents
    // -------------------------------------------------------------------------

    @Test
    fun f050_resetKeysReplacesCanonicalAndDeletesOtherOwnedKeyDocuments() = withScope {
        val pkiBackend = InMemoryRemotePkiStoreBackend()
        val keyStore = InMemorySecretKeyStore()
        val uid = "alice"
        val pki = CloudPkiRepository(
            secretKeyStore = keyStore,
            currentUidProvider = { uid },
            remoteBackendOverride = pkiBackend,
        )
        pki.ensureKeysBootstrapped().getOrThrow()

        // Seed two stale per-device key docs owned by the same user.
        val staleEnc1 = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val staleEnc2 = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val staleSig = PublicKeyCryptography.generateSigningKeyPair().publicKey
        pkiBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(uid, staleEnc1),
                ownerUid = uid,
                creatorUid = uid,
                agreementPublicKey = staleEnc1,
                signingPublicKey = staleSig,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 1L,
            ),
        )
        pkiBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(uid, staleEnc2),
                ownerUid = uid,
                creatorUid = uid,
                agreementPublicKey = staleEnc2,
                signingPublicKey = staleSig,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 2L,
            ),
        )
        assertEquals(3, pkiBackend.fetchPublicKeys(listOf(uid)).size)
        assertTrue(pki.hasMultiplePublishedKeys(uid))

        pki.resetKeys().getOrThrow()

        val remaining = pkiBackend.fetchPublicKeys(listOf(uid))
        assertEquals("resetKeys must leave only the single fresh canonical key doc", 1, remaining.size)
        assertEquals(CloudSchema.publicKeyDocumentId(uid), remaining.single().documentId)
        assertFalse(pki.hasMultiplePublishedKeys(uid))
    }

    // -------------------------------------------------------------------------
    // F054: FlashGroup.hasCloudDocument persists after removing the last member
    // -------------------------------------------------------------------------

    @Test
    fun f054_groupWithHasCloudDocumentStaysCloudBackedAfterRemovingLastMember() {
        val localOnlyGroup = FlashGroup(
            id = "local-1",
            name = "Solo",
            ownerUid = "alice",
            isOwned = true,
            hasCloudDocument = false,
            shareUrl = null,
            members = listOf(GroupMember("alice", "Alice", isOwner = true)),
        )
        assertFalse(localOnlyGroup.hasCloudGroupDocument())

        val previouslySharedNowSolo = localOnlyGroup.copy(hasCloudDocument = true)
        assertTrue(
            "Group whose last member was removed must remain cloud-backed when hasCloudDocument=true",
            previouslySharedNowSolo.hasCloudGroupDocument(),
        )
    }

    // -------------------------------------------------------------------------
    // F062: VideoEnvelope & VideoReceipt tolerant parsing & legacy Base64 support
    // -------------------------------------------------------------------------

    @Test
    fun f062_parseVideoEnvelopeAndReceiptSupportBase64StringsAndIsolateMalformedDocs() {
        val manifest = byteArrayOf(1, 2, 3, 4)
        val sig = byteArrayOf(5, 6, 7, 8)
        val parsed = FirestoreMessageStoreBackend.parseVideoEnvelopeDocData(
            envelopeId = "video-abc",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            data = mapOf(
                "creatorUid" to "alice",
                "videoManifestBase64" to Base64.getEncoder().encodeToString(manifest),
                CloudSchema.MessageKey.MANIFEST_SIGNATURE.rawValue to Base64.getEncoder().encodeToString(sig),
                "createdAtEpochMs" to 999L,
            ),
        )
        assertNotNull(parsed)
        assertArrayEquals(manifest, parsed!!.manifestBytes)
        assertArrayEquals(sig, parsed.manifestSignature)

        // Malformed wrong-type document returns null cleanly instead of throwing.
        val malformedEnv = FirestoreMessageStoreBackend.parseVideoEnvelopeDocData(
            envelopeId = "video-bad",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            data = mapOf(
                CloudSchema.MessageKey.VIDEO_MANIFEST.rawValue to 12345,
                CloudSchema.MessageKey.MANIFEST_SIGNATURE.rawValue to emptyList<String>(),
            ),
        )
        assertNull(malformedEnv)

        val receipt = FirestoreMessageStoreBackend.parseVideoReceiptDocData(
            receiptId = "receipt-1",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            data = mapOf(
                "envelopeId" to "video-abc",
                "createdAtEpochMs" to 1000L,
            ),
        )
        assertNotNull(receipt)
        assertEquals("video-abc", receipt!!.envelopeId)

        val malformedReceipt = FirestoreMessageStoreBackend.parseVideoReceiptDocData(
            receiptId = "receipt-bad",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            data = mapOf(CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue to 999),
        )
        assertNull(malformedReceipt)
    }

    // -------------------------------------------------------------------------
    // F063: Multi-device sibling-device message skipping & non-failing syncInbox
    // -------------------------------------------------------------------------

    @Test
    fun f063_siblingDeviceMessagesWithForeignFingerprintOrMultiDeviceLegacyAreSkippedCleanly() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f063")
        val pkiBackend = InMemoryRemotePkiStoreBackend()
        val msgBackend = InMemoryMessageStoreBackend()
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("bob-tok", "Bob", "bob@example.com", null).getOrThrow()
        val bobUid = auth.currentUidOrNull()!!
        val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = pkiBackend)
        bobPki.ensureKeysBootstrapped().getOrThrow()

        // Publish a second device key for Bob (sibling device) + Alice's sender key.
        val bobSiblingEnc = PublicKeyCryptography.generateAgreementKeyPair()
        val bobSiblingSig = PublicKeyCryptography.generateSigningKeyPair()
        pkiBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(bobUid, bobSiblingEnc.publicKey),
                ownerUid = bobUid,
                creatorUid = bobUid,
                agreementPublicKey = bobSiblingEnc.publicKey,
                signingPublicKey = bobSiblingSig.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 1_000L,
            ),
        )
        val aliceEnc = PublicKeyCryptography.generateAgreementKeyPair()
        val aliceSig = PublicKeyCryptography.generateSigningKeyPair()
        pkiBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId("alice"),
                ownerUid = "alice",
                creatorUid = "alice",
                agreementPublicKey = aliceEnc.publicKey,
                signingPublicKey = aliceSig.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 1_000L,
            ),
        )

        val crypto = PublicKeyCryptography()
        val sealedForSibling = crypto.encrypt(
            plaintext = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            recipientAgreementPublicKey = bobSiblingEnc.publicKey,
            senderSigningPrivateKey = aliceSig.privateKey,
        )
        // 1. Fingerprinted message addressed to sibling tablet
        val fingerprintedMsg = RemoteEncryptedMessage(
            recordId = "msg-tablet-fp",
            groupId = "g1",
            scope = CloudDatabaseScope.SHARED,
            senderUid = "alice",
            recipientUid = bobUid,
            mediaType = CaptureMediaType.PHOTO,
            notificationTitle = "",
            senderSigningPublicKey = aliceSig.publicKey,
            ephemeralPublicKey = sealedForSibling.ephemeralPublicKey,
            ciphertext = sealedForSibling.ciphertext,
            signature = sealedForSibling.signature,
            createdAtEpochMs = 2_000L,
            recipientKeyFingerprint = PublicKeyCryptography.sha256Hex(bobSiblingEnc.publicKey),
        )
        // 2. Legacy unfingerprinted message addressed to sibling tablet
        val legacySiblingMsg = fingerprintedMsg.copy(
            recordId = "msg-tablet-legacy",
            recipientKeyFingerprint = null,
        )
        msgBackend.uploadEncryptedMessages(listOf(fingerprintedMsg, legacySiblingMsg))

        val group = FlashGroup(
            id = "g1",
            name = "G1",
            ownerUid = "alice",
            isOwned = false,
            hasCloudDocument = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true), GroupMember(bobUid, "Bob")),
        )
        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = bobPki,
            groupsProvider = { listOf(group) },
            remoteBackendOverride = msgBackend,
            scope = scope,
        )

        val syncResult = repo.syncInbox(silent = true)
        assertTrue("Sibling-device messages must not fail syncInbox()", syncResult.isSuccess)
        assertTrue(repo.inboxTaps.value.isEmpty())
        // Both sibling messages must stay untouched on server for the tablet to pick up!
        assertEquals(2, msgBackend.scanInbox(listOf(group), bobUid).messages.size)
    }

    // -------------------------------------------------------------------------
    // F096, F098, F118, F184: Wire payload schema invariants
    // -------------------------------------------------------------------------

    @Test
    fun f096_f098_f118_f184_firestorePayloadsMatchSharedContracts() {
        val now = 1_700_000_000_000L
        val msg = RemoteEncryptedMessage(
            recordId = "msg-1",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            senderUid = "alice",
            recipientUid = "bob",
            mediaType = CaptureMediaType.PHOTO,
            notificationTitle = "",
            senderSigningPublicKey = ByteArray(32) { 1 },
            ephemeralPublicKey = ByteArray(32) { 2 },
            ciphertext = ByteArray(16) { 3 },
            signature = ByteArray(64) { 4 },
            createdAtEpochMs = now,
            recipientKeyFingerprint = "abcd1234",
        )
        val msgPayload = FirestoreMessageStoreBackend.remoteEncryptedMessagePayload(msg, "drive:file1")
        // F098 & F118: BOTH recipientUid and recipientRecordName written identically
        assertEquals("bob", msgPayload["recipientUid"])
        assertEquals("bob", msgPayload[CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue])
        assertEquals("abcd1234", msgPayload[FirestoreMessageStoreBackend.RECIPIENT_KEY_FINGERPRINT_FIELD])

        // F096 & F184: VideoEnvelope writes expiresAt Timestamp (+30 days) and sorted recipientUids/hashes
        val envelope = RemoteVideoEnvelopeRecord(
            envelopeId = "video-123",
            groupId = "g1",
            scope = CloudDatabaseScope.PRIVATE,
            senderUid = "alice",
            manifestBytes = byteArrayOf(1, 2),
            manifestSignature = byteArrayOf(3, 4),
            createdAtEpochMs = now,
            recipientUids = listOf("bob", "carol"),
            expectedReceiptHashes = listOf("hash-bob", "hash-carol"),
        )
        val envPayload = FirestoreMessageStoreBackend.remoteVideoEnvelopePayload(envelope, "drive:vid1")
        val expiresAt = envPayload["expiresAt"] as? Timestamp
        assertNotNull("videoEnvelopes payload MUST include expiresAt Timestamp (F096)", expiresAt)
        val expectedExpiryMs = now + FirestoreMessageStoreBackend.VIDEO_ENVELOPE_TTL_MS
        assertEquals(expectedExpiryMs / 1000L, expiresAt!!.seconds)
        assertEquals(listOf("bob", "carol"), envPayload["recipientUids"])
        assertEquals(listOf("hash-bob", "hash-carol"), envPayload["expectedReceiptHashes"])
    }

    // -------------------------------------------------------------------------
    // F140: Offline local inbox hydration
    // -------------------------------------------------------------------------

    @Test
    fun f140_ensureLocalInboxLoadedHydratesOfflineInboxFiles() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f140")
        val auth = GoogleAuthRepository(dataStore, scope = scope)
        auth.signInWithGoogle("alice-tok", "Alice", "alice@example.com", null).getOrThrow()
        val uid = auth.currentUidOrNull()!!
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        val repo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { emptyList() },
            remoteBackendOverride = InMemoryMessageStoreBackend(),
            // Held, so the background load can't hydrate the inbox before this test asks for it.
            scope = CoroutineScope(scope.coroutineContext + HeldDispatcher()),
        )

        // Write a decrypted inbox file to disk while inboxTaps is still empty (cold launch offline).
        MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        assertTrue(repo.inboxTaps.value.isEmpty())

        val hydrated = repo.ensureLocalInboxLoaded(uid)
        assertEquals(1, hydrated.size)
        assertEquals(1, repo.inboxTaps.value.size)
    }

    // -------------------------------------------------------------------------
    // F141: Push sync ALWAYS awaits authoritative group fetch before syncInbox
    // -------------------------------------------------------------------------

    @Test
    fun f141_runConcurrentPushSyncAwaitsAuthoritativeGroupsBeforeSyncInboxAndPropagatesFailures() = withScope { scope ->
        val dataStore = createDataStore(scope)
        val root = tempFolder.newFolder("f141")
        val firebase = FakeFirebaseIdentityBackend().apply {
            accounts["alice-tok"] = FirebaseIdentity("alice", "alice@example.com")
            profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
        }
        val drive = FakePersonalDrive()
        val auth = GoogleAuthRepository(
            dataStore = dataStore,
            scope = scope,
            firebaseIdentityBackend = firebase,
        ).apply { driveOverride = drive }
        auth.signInWithGoogle("alice-tok", "Alice", "alice@example.com", null).getOrThrow()
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
        pki.ensureKeysBootstrapped().getOrThrow()
        val events = CopyOnWriteArrayList<String>()

        drive.groupIndexGate = {
            events.add("groups-start")
            delay(40)
            events.add("groups-end")
        }
        val groupRepo = CloudGroupRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            scope = scope,
        ).apply {
            sharedGroupsFetcherOverride = { emptyList() }
        }
        val msgBackend = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
            override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult {
                events.add("inbox-sync")
                return RemoteInboxScanResult()
            }
        }
        val msgRepo = CloudMessageRepository(
            dataStore = dataStore,
            rootDir = root,
            authRepository = auth,
            pkiRepository = pki,
            groupsProvider = { groupRepo.groups.value },
            remoteBackendOverride = msgBackend,
            scope = scope,
        )

        val result = FlashpaperMessagingService.runConcurrentPushSync(
            authRepository = auth,
            groupRepository = groupRepo,
            messageRepository = msgRepo,
        )
        assertTrue(result.isSuccess)
        assertEquals(listOf("groups-start", "groups-end", "inbox-sync"), events)

        // When authoritative Firestore group refresh fails with UNAVAILABLE, fetchAllGroups(true)
        // MUST NOT silently downgrade to cached groups, syncInbox MUST NOT run, and failure propagates!
        events.clear()
        drive.groupIndexGate = null
        groupRepo.sharedGroupsFetcherOverride = {
            events.add("groups-fail")
            throw FirebaseFirestoreException("unavailable", FirebaseFirestoreException.Code.UNAVAILABLE)
        }
        val failed = FlashpaperMessagingService.runConcurrentPushSync(
            authRepository = auth,
            groupRepository = groupRepo,
            messageRepository = msgRepo,
        )
        assertTrue(failed.isFailure)
        assertEquals(listOf("groups-fail"), events)

        // Membership authorization signature detects member privilege / acceptance changes!
        val before = FlashpaperMessagingService.membershipAuthorizationSignature(
            listOf(
                FlashGroup(
                    id = "g1",
                    name = "G",
                    ownerUid = "alice",
                    isOwned = true,
                    members = listOf(GroupMember("bob", "Bob", isAccepted = true, isOwner = false)),
                ),
            ),
        )
        val after = FlashpaperMessagingService.membershipAuthorizationSignature(
            listOf(
                FlashGroup(
                    id = "g1",
                    name = "G",
                    ownerUid = "alice",
                    isOwned = true,
                    members = listOf(GroupMember("bob", "Bob", isAccepted = false, isOwner = false)),
                ),
            ),
        )
        assertNotEquals(before, after)
    }

    // -------------------------------------------------------------------------
    // F149: Push identity transition mutex serializes FCM registration vs signOut
    // -------------------------------------------------------------------------

    @Test
    fun f149_signOutAndRegisterFcmTokenSerializeSoOldUidDeviceDocIsNeverRecreated() = withScope {
        val context = RuntimeEnvironment.getApplication()
        val firebase = FakeFirebaseIdentityBackend().apply {
            accounts["alice-tok"] = FirebaseIdentity("alice", "alice@example.com")
            profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
        }
        val activeRegistrations = ConcurrentHashMap<Pair<String, String>, String>()
        val unregisterEntered = CompletableDeferred<Unit>()
        val allowUnregisterFinish = CompletableDeferred<Unit>()

        val registrar = object : FcmDeviceTokenRegistrar {
            override suspend fun registerDeviceToken(
                uid: String,
                deviceId: String,
                fcmToken: String,
                updatedAtEpochMs: Long,
            ) {
                activeRegistrations[uid to deviceId] = fcmToken
            }

            override suspend fun unregisterDeviceToken(uid: String, deviceId: String) {
                unregisterEntered.complete(Unit)
                allowUnregisterFinish.await()
                activeRegistrations.remove(uid to deviceId)
            }
        }

        val container = FlashpaperCloudContainer(
            context = context,
            secretKeyStore = InMemorySecretKeyStore(),
            fcmTokenRegistrar = registrar,
            firebaseIdentityBackend = firebase,
        )
        try {
            val token = "fcm-token-f149-${UUID.randomUUID()}"
            val deviceId = FlashpaperCloudContainer.fcmDeviceDocumentId(token)
            CloudPushBridge.recordToken(token)
            container.authRepository.signInWithGoogle("alice-tok", "Alice", "alice@example.com", null).getOrThrow()
            container.registerFcmDeviceToken(token).getOrThrow()
            assertTrue(activeRegistrations.containsKey("alice" to deviceId))

            // Start signOut (holds pushIdentityMutex across unregister -> firebase signOut -> clearLocalSession)
            val signOutJob = async { container.authRepository.signOut() }
            withTimeout(20_000L) { unregisterEntered.await() }

            // Concurrent FCM token registration arrives mid-sign-out!
            val racingRegister = async { container.registerFcmDeviceToken(token) }
            delay(50)
            allowUnregisterFinish.complete(Unit)

            signOutJob.await()
            val registerResult = racingRegister.await()
            assertTrue("Concurrent registration during signOut must fail once signed out", registerResult.isFailure)
            assertFalse(
                "Old account device registration MUST NOT be recreated after signOut",
                activeRegistrations.containsKey("alice" to deviceId),
            )
        } finally {
            container.close()
        }
    }

    // -------------------------------------------------------------------------
    // F226: Firestore group & member decoders strip untrusted avatar/icon URLs
    // -------------------------------------------------------------------------

    @Test
    fun f226_groupSnapshotDecoderStripsUntrustedIconAndMemberAvatarUrls() {
        val trustedAvatar = "https://lh3.googleusercontent.com/a/trusted-user"
        val trustedIcon = "https://firebasestorage.googleapis.com/v0/b/flashpaper/o/icon.png?alt=media"
        val decoded = GroupSnapshotDecoder.decode(
            id = "g-safe",
            fields = mapOf(
                "name" to "Safe Group",
                "ownerUid" to "alice",
                CloudSchema.GroupKey.AVATAR.rawValue to "https://evil.example/pixel.png",
                "members" to listOf(
                    mapOf("uid" to "alice", "displayName" to "Alice", "avatarUrl" to trustedAvatar, "isOwner" to true),
                    mapOf("uid" to "bob", "displayName" to "Bob", "avatarUrl" to "http://tracker.evil/ip.gif"),
                ),
            ),
            currentUid = "alice",
        )
        assertNotNull(decoded)
        assertNull("Untrusted group iconUrl must be stripped", decoded!!.iconUrl)
        assertEquals(trustedAvatar, decoded.members.first { it.uid == "alice" }.avatarUrl)
        assertNull("Untrusted member avatarUrl must be stripped", decoded.members.first { it.uid == "bob" }.avatarUrl)
        assertTrue(decoded.hasCloudDocument)

        val decodedTrustedIcon = GroupSnapshotDecoder.decode(
            id = "g-icon",
            fields = mapOf(
                "name" to "Trusted Icon",
                "ownerUid" to "alice",
                CloudSchema.GroupKey.AVATAR.rawValue to trustedIcon,
            ),
            currentUid = "alice",
        )
        assertEquals(trustedIcon, decodedTrustedIcon?.iconUrl)
        assertNull(AvatarUrlSecurity.sanitizeRemoteAvatarUrl("data:image/jpeg;base64,/9j/4AAQ"))
        assertNotNull(AvatarUrlSecurity.sanitizeRemoteOrInlineAvatarUrl("data:image/jpeg;base64,/9j/4AAQ"))
    }
}
