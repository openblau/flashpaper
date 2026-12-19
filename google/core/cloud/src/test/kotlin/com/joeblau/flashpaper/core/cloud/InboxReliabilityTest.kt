package com.joeblau.flashpaper.core.cloud

import android.graphics.Bitmap
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InboxReliabilityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb") },
        )

    private fun createJpeg(file: File): File {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        return file
    }

    private fun repository(
        dataStore: DataStore<Preferences>,
        rootDir: File,
        auth: GoogleAuthRepository,
        pki: CloudPkiRepository,
        groups: () -> List<FlashGroup>,
        backend: RemoteMessageStoreBackend,
        scope: CoroutineScope,
    ) = CloudMessageRepository(
        dataStore = dataStore,
        rootDir = rootDir,
        authRepository = auth,
        pkiRepository = pki,
        groupsProvider = groups,
        remoteBackendOverride = backend,
        scope = scope,
    )

    @Test
    fun coalescedCallersShareOriginalFailureAndDifferentAccountsDoNotCoalesce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val expected = IOException("original scan failure")
            val first = async {
                coordinator.requestResult("alice", triggeredByPush = false) {
                    started.complete(Unit)
                    release.await()
                    InboxSyncResult(InboxSyncOutcome.FAILED, expected)
                }
            }
            started.await()
            val coalesced = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.requestResult("alice", triggeredByPush = true) {
                    error("A coalesced caller must not start another scan")
                }
            }
            val otherAccount = async {
                coordinator.requestResult("bob", triggeredByPush = false) {
                    InboxSyncResult(InboxSyncOutcome.NEW_DATA)
                }
            }
            assertEquals(InboxSyncOutcome.NEW_DATA, otherAccount.await().outcome)
            release.complete(Unit)
            assertSame(expected, first.await().failure)
            assertSame(expected, coalesced.await().failure)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun processedHistoryAndEnvelopeIdentityArePartitioned() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ProcessedMessageStore(createDataStore(scope))
            store.markProcessed(listOf("record"), accountUid = "alice")
            assertTrue(store.contains("record", accountUid = "alice"))
            assertFalse(store.contains("record", accountUid = "bob"))
            store.markProcessed(listOf("record"), accountUid = "bob")
            assertTrue(store.contains("record", accountUid = "alice"))
            assertTrue(store.contains("record", accountUid = "bob"))
            store.clear(accountUid = "alice")
            assertFalse(store.contains("record", accountUid = "alice"))
            assertTrue(store.contains("record", accountUid = "bob"))

            assertNotEquals(
                VideoEnvelopeCodec.processedId("alice", "shared-id", "group-a"),
                VideoEnvelopeCodec.processedId("alice", "shared-id", "group-b"),
            )
            val backend = InMemoryMessageStoreBackend()
            fun envelope(groupId: String) = RemoteVideoEnvelopeRecord(
                envelopeId = "shared-id",
                groupId = groupId,
                scope = CloudDatabaseScope.SHARED,
                senderUid = "sender",
                manifestBytes = byteArrayOf(1),
                manifestSignature = byteArrayOf(2),
                createdAtEpochMs = 1L,
            )
            backend.uploadVideoEnvelope(envelope("group-a"), byteArrayOf(3))
            backend.uploadVideoEnvelope(envelope("group-b"), byteArrayOf(4))
            assertArrayEquals(byteArrayOf(3), backend.downloadVideoEnvelopeCiphertext("group-a", "shared-id"))
            assertArrayEquals(byteArrayOf(4), backend.downloadVideoEnvelopeCiphertext("group-b", "shared-id"))
            backend.saveVideoReceipts(
                listOf("group-a", "group-b").map { groupId ->
                    RemoteVideoReceiptRecord("receipt", "shared-id", groupId, CloudDatabaseScope.SHARED, 1L)
                },
            )
            assertTrue(backend.deleteVideoEnvelope(CloudDatabaseScope.SHARED, "group-a", "shared-id"))
            assertNull(backend.downloadVideoEnvelopeCiphertext("group-a", "shared-id"))
            assertArrayEquals(byteArrayOf(4), backend.downloadVideoEnvelopeCiphertext("group-b", "shared-id"))
            val groupB = FlashGroup("group-b", "B", "owner", isOwned = false)
            assertEquals(listOf("group-b"), backend.scanInbox(listOf(groupB), "alice").videoReceipts.map { it.groupId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun downloadBudgetBoundsConcurrencyAndAggregateBytes() = runBlocking {
        val concurrent = InboxDownloadBudget(maxAggregateBytes = 64, maxConcurrentDownloads = 2)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val jobs = List(3) {
            async(Dispatchers.Default) {
                concurrent.withDownload(1) {
                    val running = active.incrementAndGet()
                    maximum.getAndUpdate { previous -> maxOf(previous, running) }
                    delay(50)
                    active.decrementAndGet()
                    byteArrayOf(1)
                }
            }
        }
        jobs.forEach { it.await() }
        assertEquals(2, maximum.get())

        val aggregate = InboxDownloadBudget(maxAggregateBytes = 8, maxConcurrentDownloads = 1)
        aggregate.withDownload(6) { ByteArray(6) }
        assertTrue(runCatching { aggregate.withDownload(4) { ByteArray(4) } }.isFailure)
        aggregate.withDownload(2) { ByteArray(2) }
        assertEquals(8, aggregate.aggregateBytes)
    }

    @Test
    fun transientScanFailureIsNotAnEmptyInbox() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val root = tempFolder.newFolder("scan-failure")
            val auth = GoogleAuthRepository(dataStore, scope = scope)
            auth.signInWithGoogle("scan-token", "Bob", "bob@example.com", null).getOrThrow()
            val uid = auth.currentUidOrNull()!!
            val pki = CloudPkiRepository(InMemorySecretKeyStore(), { uid })
            pki.ensureKeysBootstrapped().getOrThrow()
            val expected = IOException("temporary query failure")
            val backend = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
                override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult =
                    throw expected
            }
            val messages = repository(dataStore, root, auth, pki, { emptyList() }, backend, scope)
            createJpeg(MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO))
            messages.loadLocalInbox(uid)

            val result = messages.syncInbox()
            assertSame(expected, result.exceptionOrNull())
            assertEquals(1, messages.inboxTaps.value.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun accountChangeDuringScanStopsStaleWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val root = tempFolder.newFolder("account-change")
            val auth = GoogleAuthRepository(dataStore, scope = scope)
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
            val aliceUid = auth.currentUidOrNull()!!
            val pki = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() })
            pki.ensureKeysBootstrapped().getOrThrow()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val backend = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
                override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult {
                    started.complete(Unit)
                    release.await()
                    return RemoteInboxScanResult()
                }
            }
            val messages = repository(dataStore, root, auth, pki, { emptyList() }, backend, scope)
            createJpeg(MediaStoragePaths.nextInboxFile(root, aliceUid, CaptureMediaType.PHOTO))
            messages.loadLocalInbox(aliceUid)

            val syncing = async { messages.syncInbox() }
            started.await()
            auth.signOut()
            auth.signInWithGoogle("bob-token", "Bob", "bob@example.com", null).getOrThrow()
            release.complete(Unit)
            val result = syncing.await()
            assertTrue(result.exceptionOrNull() is CloudSyncError.AccountUnavailable)
            assertTrue(messages.inboxTaps.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun partialScanPersistsSuccessfulDeliveryAndRecipientValidationPrecedesSending() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val pkiBackend = InMemoryRemotePkiStoreBackend()
            val messageBackend = InMemoryMessageStoreBackend()
            val aliceStore = createDataStore(scope)
            val bobStore = createDataStore(scope)
            val aliceAuth = GoogleAuthRepository(aliceStore, scope = scope)
            val bobAuth = GoogleAuthRepository(bobStore, scope = scope)
            aliceAuth.signInWithGoogle("partial-alice", "Alice", "alice@example.com", null).getOrThrow()
            bobAuth.signInWithGoogle("partial-bob", "Bob", "bob@example.com", null).getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            val bobUid = bobAuth.currentUidOrNull()!!
            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = pkiBackend)
            val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = pkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            bobPki.ensureKeysBootstrapped().getOrThrow()
            val group = FlashGroup(
                id = "partial-group",
                name = "Partial",
                ownerUid = aliceUid,
                isOwned = true,
                members = listOf(
                    GroupMember(aliceUid, "Alice", isOwner = true, isAccepted = true),
                    GroupMember(bobUid, "Bob", isAccepted = true),
                ),
            )
            val aliceRoot = tempFolder.newFolder("partial-alice")
            val bobRoot = tempFolder.newFolder("partial-bob")
            val aliceMessages = repository(aliceStore, aliceRoot, aliceAuth, alicePki, { listOf(group) }, messageBackend, scope)
            aliceMessages.sendMedia(
                createJpeg(File(aliceRoot, "photo.jpg")),
                CaptureMediaType.PHOTO,
                group,
                PlaybackMetadata(),
            ).getOrThrow()

            val expected = IOException("video query failed after photos succeeded")
            var failScan = true
            val partialBackend = object : RemoteMessageStoreBackend by messageBackend {
                override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult {
                    val result = messageBackend.scanInbox(groups, recipientUid)
                    return if (failScan) result.copy(failures = listOf(expected)) else result
                }
            }
            val bobMessages = repository(
                bobStore,
                bobRoot,
                bobAuth,
                bobPki,
                { listOf(group.copy(isOwned = false)) },
                partialBackend,
                scope,
            )
            val partialResult = bobMessages.syncInbox()
            assertSame(expected, partialResult.exceptionOrNull())
            assertEquals(1, bobMessages.inboxTaps.value.size)
            assertTrue(messageBackend.allMessageIds().isEmpty())
            failScan = false
            assertEquals(1, bobMessages.syncInbox().getOrThrow().size)
            assertEquals(1, bobMessages.inboxTaps.value.size)

            val rejected = CloudSyncError.PermissionDenied("Recipient set is incomplete")
            val validatingBackend = object : RemoteMessageStoreBackend by messageBackend {
                override suspend fun validateRecipients(groupId: String?, recipientUids: List<String>) {
                    throw rejected
                }

                override suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>) {
                    error("No recipient may be uploaded after validation fails")
                }
            }
            val guardedAlice = repository(aliceStore, aliceRoot, aliceAuth, alicePki, { listOf(group) }, validatingBackend, scope)
            val sendResult = guardedAlice.sendMedia(
                createJpeg(File(aliceRoot, "guarded.jpg")),
                CaptureMediaType.PHOTO,
                group,
                PlaybackMetadata(),
            )
            assertSame(rejected, sendResult.exceptionOrNull())
            assertTrue(messageBackend.allMessageIds().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun flushPoliciesAndSchedulesAreAccountScopedAndRecoverAfterClockRollback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val auth = GoogleAuthRepository(dataStore, scope = scope)
            auth.signInWithGoogle("flush-alice", "Alice", "alice@example.com", null).getOrThrow()
            val scans = AtomicInteger()
            val backend = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
                override suspend fun scanFlushableHeaders(
                    groups: List<FlashGroup>,
                    currentUserUid: String,
                ): List<FlushableServerRecord> {
                    scans.incrementAndGet()
                    return emptyList()
                }
            }
            val messages = repository(
                dataStore,
                tempFolder.newFolder("flush-schedule"),
                auth,
                CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull() }),
                { emptyList() },
                backend,
                scope,
            )
            val now = 1_800_000_000_000L
            messages.setAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK)
            assertNotNull(messages.autoFlushExpiredMessagesIfEnabled(now).getOrThrow())
            assertEquals(1, scans.get())
            assertNull(messages.autoFlushExpiredMessagesIfEnabled(now + 1_000L).getOrThrow())
            assertEquals(1, scans.get())
            assertNotNull(messages.autoFlushExpiredMessagesIfEnabled(now - 1_000L).getOrThrow())
            assertEquals(2, scans.get())
            messages.setAutoFlushPolicy(AutoFlushPolicy.ONE_YEAR)
            assertNotNull(messages.autoFlushExpiredMessagesIfEnabled(now + 2_000L).getOrThrow())
            assertEquals(3, scans.get())

            auth.signOut()
            auth.signInWithGoogle("flush-bob", "Bob", "bob@example.com", null).getOrThrow()
            assertNull(messages.autoFlushExpiredMessagesIfEnabled(now + 200_000L).getOrThrow())
            messages.setAutoFlushPolicy(AutoFlushPolicy.ONE_MONTH)
            assertNotNull(messages.autoFlushExpiredMessagesIfEnabled(now + 200_000L).getOrThrow())
            assertEquals(4, scans.get())

            auth.signOut()
            auth.signInWithGoogle("flush-alice", "Alice", "alice@example.com", null).getOrThrow()
            assertNull(messages.autoFlushExpiredMessagesIfEnabled(now + 300_000L).getOrThrow())
            assertEquals(4, scans.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun partialFlushIsReportedAndRetriedWithoutWaitingSixHours() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val auth = GoogleAuthRepository(dataStore, scope = scope)
            auth.signInWithGoogle("cleanup-token", "Alice", "alice@example.com", null).getOrThrow()
            val uid = auth.currentUidOrNull()!!
            val group = FlashGroup("cleanup-group", "Cleanup", uid, isOwned = true)
            val backend = InMemoryMessageStoreBackend()
            backend.uploadEncryptedMessages(
                listOf(
                    RemoteEncryptedMessage(
                        recordId = "old-photo",
                        groupId = group.id,
                        scope = CloudDatabaseScope.PRIVATE,
                        senderUid = uid,
                        recipientUid = "recipient",
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "",
                        senderSigningPublicKey = byteArrayOf(1),
                        ephemeralPublicKey = byteArrayOf(2),
                        ciphertext = byteArrayOf(3),
                        signature = byteArrayOf(4),
                        createdAtEpochMs = 1L,
                    ),
                ),
            )
            val failingBackend = object : RemoteMessageStoreBackend by backend {
                override suspend fun deleteMessages(
                    scope: CloudDatabaseScope,
                    groupId: String?,
                    recordIds: List<String>,
                ): Int = 0
            }
            val now = 1_800_000_000_000L
            val messages = repository(
                dataStore,
                tempFolder.newFolder("partial-flush"),
                auth,
                CloudPkiRepository(InMemorySecretKeyStore(), { uid }),
                { listOf(group) },
                failingBackend,
                scope,
            )
            messages.setAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK)
            val first = messages.autoFlushExpiredMessagesIfEnabled(now).getOrThrow()
            assertEquals(1, first!!.failedCount)
            assertNotNull(messages.autoFlushExpiredMessagesIfEnabled(now + 1L).getOrThrow())
            val manual = messages.flushUndownloadedMessages(manual = true)
            val failure = manual.exceptionOrNull()
            assertTrue(failure is CloudSyncError.PartialCleanup)
            assertEquals(0, (failure as CloudSyncError.PartialCleanup).deletedCount)
            assertEquals(1, failure.failedCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun legacyRecipientFieldRemainsInInboxAndFlushQueries() {
        assertEquals(
            listOf("recipientRecordName", "recipientUid"),
            FirestoreMessageStoreBackend.RECIPIENT_QUERY_FIELDS,
        )
    }
}
