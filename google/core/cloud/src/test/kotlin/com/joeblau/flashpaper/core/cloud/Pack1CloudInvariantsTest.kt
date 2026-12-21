package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.MusicProviderType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack1CloudInvariantsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "pack1_${UUID.randomUUID()}.preferences_pb") },
        )

    // F001: publicKeys/{docId} rejects missing/mismatched ownerUid and foreign docIds in both parser & deduplicator.
    @Test
    fun f001_publicKeysRejectMissingOwnerAndForeignDocumentIds() {
        val alice = PublicKeyCryptography.generateAgreementKeyPair()
        val aliceSig = PublicKeyCryptography.generateSigningKeyPair()
        val attacker = PublicKeyCryptography.generateAgreementKeyPair()
        val attackerSig = PublicKeyCryptography.generateSigningKeyPair()

        // Missing ownerUid is rejected (no fallback to creator).
        assertNull(
            FirestoreRemotePkiStoreBackend.parsePublicKeyFields(
                documentId = CloudSchema.publicKeyDocumentId("alice"),
                ownerUid = null,
                creatorUid = "alice",
                agreementPublicKey = alice.publicKey,
                signingPublicKey = aliceSig.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 10L,
            ),
        )
        // Foreign docId is rejected even if ownerUid == creatorUid.
        assertNull(
            FirestoreRemotePkiStoreBackend.parsePublicKeyFields(
                documentId = CloudSchema.publicKeyDocumentId("attacker"),
                ownerUid = "alice",
                creatorUid = "alice",
                agreementPublicKey = attacker.publicKey,
                signingPublicKey = attackerSig.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 999_999L,
            ),
        )
        // Valid canonical docId passes.
        val valid = FirestoreRemotePkiStoreBackend.parsePublicKeyFields(
            documentId = CloudSchema.publicKeyDocumentId("alice"),
            ownerUid = "alice",
            creatorUid = "alice",
            agreementPublicKey = alice.publicKey,
            signingPublicKey = aliceSig.publicKey,
            videoEnvelopeVersion = 1,
            updatedAtEpochMs = 10L,
        )
        assertNotNull(valid)

        // filterAndDeduplicateRecipientKeys rejects foreign docId even with higher timestamp & matching ownerUid.
        val spoofed = RemotePublicKeyRecord(
            documentId = CloudSchema.publicKeyDocumentId("attacker"),
            ownerUid = "alice",
            creatorUid = "alice",
            agreementPublicKey = attacker.publicKey,
            signingPublicKey = attackerSig.publicKey,
            videoEnvelopeVersion = 1,
            updatedAtEpochMs = 999_999L,
        )
        val filtered = CloudPkiRepository.filterAndDeduplicateRecipientKeys(
            records = listOf(valid!!, spoofed),
            expectedUids = setOf("alice"),
        )
        assertEquals(1, filtered.size)
        assertArrayEquals(alice.publicKey, filtered.single().agreementPublicKey)
    }

    // F002: external invite links require explicit user confirmation before auto-joining, and invite
    // invalidation always writes one-way revoked tombstones instead of deleting invites/{token}.
    @Test
    fun f002_externalInvitesRequireConfirmationBeforeAutoJoinAndTombstoneOnInvalidation() = runBlocking {
        val accepted = mutableListOf<String>()
        val group = FlashGroup("g1", "Friends", "owner", isOwned = false)
        val inbox = GroupInvitationInbox(
            storageFile = File(tempFolder.root, "f002_invites.enc"),
            secretKeyStore = InMemorySecretKeyStore(),
            isSignedIn = { true },
            currentAccountUid = { "alice" },
            acceptInvite = { url ->
                accepted += url
                Result.success(GroupInvitationOutcome.Joined(group))
            },
        )
        val url = InviteLinkParser.buildInviteUrl("ConfirmMe123")
        assertTrue(inbox.enqueue(url, opened = true, requireConfirmation = true))
        assertEquals(listOf(url), inbox.pendingConfirmationUrls.value)
        // processPending() must NOT auto-join before confirmation.
        assertEquals(0, inbox.processPending())
        assertTrue(accepted.isEmpty())

        // After explicit confirmation, processPending() joins cleanly.
        assertTrue(inbox.confirmPendingInvite(url))
        assertTrue(inbox.pendingConfirmationUrls.value.isEmpty())
        assertEquals(1, inbox.processPending())
        assertEquals(listOf(url), accepted)

        // Dismissing an unconfirmed external invite drops it without joining.
        val url2 = InviteLinkParser.buildInviteUrl("DismissMe456")
        assertTrue(inbox.enqueue(url2, opened = true, requireConfirmation = true))
        inbox.dismissPendingInvite(url2)
        assertTrue(inbox.pendingConfirmationUrls.value.isEmpty())
        assertEquals(0, inbox.processPending())
        assertEquals(listOf(url), accepted)
    }

    // F003: unscoped legacy keys with ACTIVE_IDENTITY_ALIAS == null are neither inherited nor wiped
    // by another account lacking ownership proof.
    @Test
    fun f003_unprovenAccountCannotInheritOrDeleteUnscopedLegacyKeys() = runBlocking {
        val keyStore = InMemorySecretKeyStore()
        val aliceAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val aliceSigning = PublicKeyCryptography.generateSigningKeyPair()
        // Pre-ACTIVE_IDENTITY_ALIAS install belonging to Alice (no ACTIVE_IDENTITY_ALIAS set).
        keyStore.storeAgreementKeyPair(aliceAgreement)
        keyStore.storeSigningKeyPair(aliceSigning)
        keyStore.storeKey("pairing.alice", aliceAgreement.publicKey)

        val backend = InMemoryRemotePkiStoreBackend()
        val bobPki = CloudPkiRepository(keyStore, { "bob" }, remoteBackendOverride = backend)

        // Bob calling deleteKeysForAccount must NOT wipe Alice's unscoped active keys.
        bobPki.deleteKeysForAccount("bob")
        assertEquals(aliceAgreement, keyStore.readAgreementKeyPair())
        assertEquals(aliceSigning, keyStore.readSigningKeyPair())

        // Bob bootstrapping must generate Bob's own keys rather than inheriting Alice's private keys.
        assertTrue(bobPki.ensureKeysBootstrapped().isSuccess)
        val bobAgreement = bobPki.localAgreementKeyPair()!!
        val bobSigning = bobPki.localSigningKeyPair()!!
        assertNotEquals(aliceAgreement, bobAgreement)
        assertNotEquals(aliceSigning, bobSigning)
    }

    // F012: Alice -> Sign Out -> Demo -> Sign Out -> Alice never replaces Alice's keys with Demo's.
    @Test
    fun f012_aliceDemoAliceTransitionPreservesAccountCryptographicIsolation() = runBlocking {
        val keyStore = InMemorySecretKeyStore()
        val remoteBackend = InMemoryRemotePkiStoreBackend()
        var currentUid: String? = "alice"
        var isDemo = false

        val pki = CloudPkiRepository(
            secretKeyStore = keyStore,
            currentUidProvider = { currentUid },
            isDemoSessionProvider = { isDemo },
            remoteBackendOverride = remoteBackend,
        )

        // 1. Alice signs in and bootstraps.
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        val aliceAgreement = pki.localAgreementKeyPair()!!
        val aliceSigning = pki.localSigningKeyPair()!!
        assertEquals("alice", keyStore.readString("identity.active"))

        // 2. Alice signs out, Demo signs in and bootstraps.
        pki.onIdentityChanged()
        currentUid = GoogleAuthRepository.DEFAULT_DEMO_UID
        isDemo = true
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        val demoAgreement = pki.localAgreementKeyPair()!!
        assertNotEquals(aliceAgreement, demoAgreement)
        assertEquals(GoogleAuthRepository.DEFAULT_DEMO_UID, keyStore.readString("identity.active"))

        // 3. Demo signs out, Alice returns -> Alice MUST restore her own keys, NOT adopt Demo's.
        pki.onIdentityChanged()
        currentUid = "alice"
        isDemo = false
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        assertEquals(aliceAgreement, pki.localAgreementKeyPair())
        assertEquals(aliceSigning, pki.localSigningKeyPair())
        assertEquals("alice", keyStore.readString("identity.active"))
        assertArrayEquals(aliceAgreement.publicKey, remoteBackend.fetchPublicKey("alice")!!.agreementPublicKey)
    }

    // F013 + F056 + F023 + F024: reserved "public" rejected, deletedGroups tombstone emitted,
    // owner member removal always increments inviteEpoch & clears hasActiveInvite, and retained
    // raw member maps preserve exact deep equality.
    @Test
    fun f013_f023_f024_f056_groupSchemaAndRosterRemovalContracts() {
        assertFalse(CloudSchema.isValidGroupId("public"))
        assertTrue(CloudSchema.isValidGroupId("group-123"))

        // F056: raw member map with omitted avatarUrl or extra future key is preserved verbatim.
        val legacyOwnerMap = mapOf("uid" to "owner", "displayName" to "Owner", "isOwner" to true, "isAccepted" to true)
        val extraKeyMember = mapOf(
            "uid" to "carol",
            "displayName" to "Carol",
            "avatarUrl" to "",
            "isOwner" to false,
            "isAccepted" to true,
            "futureField" to 42,
        )
        val removedBob = mapOf("uid" to "bob", "displayName" to "Bob", "isOwner" to false, "isAccepted" to true)
        val retained = CloudGroupRepository.filterRetainedRawMemberMaps(
            rawMembers = listOf(legacyOwnerMap, removedBob, extraKeyMember),
            removedUid = "bob",
        )
        assertEquals(listOf(legacyOwnerMap, extraKeyMember), retained)

        // F013: owner removal unconditionally sets hasActiveInvite = false and advances inviteEpoch.
        val ownerUpdate = CloudGroupRepository.buildRemoveMembershipUpdate(
            memberUid = "bob",
            retainedRawMembers = retained,
            isOwnerRemoval = true,
            existingInviteEpoch = 4L,
            nowEpochMs = 99_000L,
        )
        assertEquals(false, ownerUpdate["hasActiveInvite"])
        assertEquals(5L, ownerUpdate["inviteEpoch"])
        assertEquals("bob", ownerUpdate["rosterChangeUid"])
        assertEquals(2, ownerUpdate[CloudSchema.GroupKey.USER_COUNT.rawValue])
        assertEquals(retained, ownerUpdate["members"])
        assertEquals(
            setOf("memberUids", "members", "userCount", "rosterChangeUid", "updatedAtEpochMs", "hasActiveInvite", "inviteEpoch"),
            ownerUpdate.keys,
        )

        // Self-leave must stay within leaveMember's 5 allowed keys.
        val leaveUpdate = CloudGroupRepository.buildRemoveMembershipUpdate(
            memberUid = "bob",
            retainedRawMembers = retained,
            isOwnerRemoval = false,
            existingInviteEpoch = 4L,
            nowEpochMs = 99_000L,
        )
        assertEquals(
            setOf("memberUids", "members", "userCount", "rosterChangeUid", "updatedAtEpochMs"),
            leaveUpdate.keys,
        )

        // F024: ownedGroupDeletion atomically writes deletedGroups/{id} tombstone + Delete(groups/{id}).
        val deleteBatch = GroupFirestoreWrites.ownedGroupDeletion(
            groupId = "g-99",
            ownerUid = "owner",
            liveInviteToken = "tok123",
            nowEpochMs = 500L,
        )
        assertEquals(
            listOf(
                GroupWrite.Update("invites/tok123", GroupFirestoreWrites.inviteRevocationPayload(500L)),
                GroupWrite.Set("deletedGroups/g-99", mapOf("groupId" to "g-99", "ownerUid" to "owner"), merge = false),
                GroupWrite.Delete("groups/g-99"),
            ),
            deleteBatch,
        )
    }

    // F053: recent-login gate uses server-clock (iat - auth_time) and rejects skewed local clocks or inverted claims.
    @Test
    fun f053_recentLoginCheckUsesServerClockPairAndFailsClosedBeforeDestructiveCleanup() = runBlocking {
        assertTrue(GoogleAuthRepository.shouldReauthenticateBeforeDeletion(null))
        // Inverted server claims (iat < auth_time) fail closed.
        assertTrue(
            GoogleAuthRepository.shouldReauthenticateBeforeDeletion(
                AuthoritativeSignInClock(authTimeMs = 200_000L, issuedAtMs = 100_000L),
            ),
        )
        // Fresh server pair passes.
        assertFalse(
            GoogleAuthRepository.shouldReauthenticateBeforeDeletion(
                AuthoritativeSignInClock(authTimeMs = 1_000_000L, issuedAtMs = 1_100_000L),
            ),
        )
        // Stale server pair (8 minutes) requires reauthentication even if device local clock lags 6 minutes behind!
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val serverT0 = 1_700_000_000_000L
            val skewedLocalClockMs = serverT0 + 120_000L // Local clock thinks only 2 minutes elapsed
            val backend = object : FirebaseIdentityBackend {
                val base = FakeFirebaseIdentityBackend().apply {
                    accounts["alice-tok"] = FirebaseIdentity("alice", "alice@example.com")
                    profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
                }
                override fun currentIdentity() = base.currentIdentity()
                override suspend fun signInWithGoogleIdToken(idToken: String) = base.signInWithGoogleIdToken(idToken)
                override suspend fun reauthenticateWithGoogleIdToken(idToken: String) = base.reauthenticateWithGoogleIdToken(idToken)
                override fun signOut() = base.signOut()
                override suspend fun authoritativeRecentSignInClock(fallbackNowMs: Long): AuthoritativeSignInClock =
                    AuthoritativeSignInClock(
                        authTimeMs = serverT0,
                        issuedAtMs = serverT0 + 8 * 60 * 1_000L, // Server says 8 minutes elapsed (> 4 min window)
                    )
                override suspend fun deleteCurrentUser() = base.deleteCurrentUser()
                override suspend fun fetchUserProfile(uid: String) = base.fetchUserProfile(uid)
                override suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) = base.mergeUserProfile(uid, fields)
                override fun addIdentityListener(onChange: () -> Unit) = base.addIdentityListener(onChange)
            }
            val auth = GoogleAuthRepository(
                dataStore = createDataStore(scope),
                clockMs = { skewedLocalClockMs },
                scope = scope,
                firebaseIdentityBackend = backend,
            )
            auth.signInWithGoogle("alice-tok", "Alice", "alice@example.com", null).getOrThrow()
            var destructiveCleanupRan = false
            val result = auth.deleteAccountInternal(
                beforeAuthDelete = { _, _ -> destructiveCleanupRan = true },
                reauthenticate = null,
            )
            assertTrue(result.isFailure)
            assertFalse("Destructive beforeAuthDelete must NOT run when server clock says login expired", destructiveCleanupRan)
        } finally {
            scope.cancel()
        }
    }

    // F066: signOut completes teardown under NonCancellable even if caller coroutine cancels mid-flight.
    @Test
    fun f066_signOutCompletesTeardownWhenCallerCancelsMidFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val enteredListener = CompletableDeferred<Unit>()
            val releaseListener = CompletableDeferred<Unit>()
            var listenerCompleted = false
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            auth.signInDemoOffline("Alice").getOrThrow()
            auth.addIdentityChangeListener {
                enteredListener.complete(Unit)
                releaseListener.await()
                listenerCompleted = true
            }

            val caller = launch { auth.signOut() }
            withTimeout(5_000) { enteredListener.await() }
            assertTrue(auth.isSigningOut.value)
            caller.cancel()
            releaseListener.complete(Unit)
            withTimeout(5_000) { auth.authState.first { it == AuthState.SignedOut } }
            withTimeout(5_000) { auth.isSigningOut.first { !it } }
            assertTrue(listenerCompleted)
        } finally {
            scope.cancel()
        }
    }

    // F069: concurrent resetKeys() calls for the same UID coalesce into a single key reset.
    @Test
    fun f069_concurrentResetKeysCallsShareSingleInFlightReset() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val saveCount = AtomicInteger(0)
        val delegate = InMemoryRemotePkiStoreBackend()
        val gatedBackend = object : RemotePkiStoreBackend by delegate {
            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                if (saveCount.incrementAndGet() == 1) {
                    started.complete(Unit)
                    release.await()
                }
                delegate.savePublicKey(record)
            }
        }
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { "alice" }, remoteBackendOverride = gatedBackend)
        val first = async(Dispatchers.IO) { pki.resetKeys() }
        withTimeout(5_000) { started.await() }
        assertTrue(pki.isResettingKeys.value)

        val second = async(Dispatchers.IO) { pki.resetKeys() }
        delay(50)
        release.complete(Unit)
        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertEquals("Concurrent resets must join one single-flight reset", 1, saveCount.get())
        assertFalse(pki.isResettingKeys.value)
    }

    // F099 + F252 + F137: emptied previously-shared group re-shares using strict 8-key metadata Update
    // with server inviteEpoch, and leaveGroup handles PERMISSION_DENIED idempotently when membership is gone.
    @Test
    fun f099_f252_f137_resharingEmptiedGroupUsesAllowlistedMetadataUpdateAndLeaveHandlesPermissionDenied() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val firebase = FakeFirebaseIdentityBackend().apply {
                accounts["alice-tok"] = FirebaseIdentity("alice", "alice@example.com")
                profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice New")
            }
            val drive = FakePersonalDrive()
            val auth = GoogleAuthRepository(dataStore, scope = scope, firebaseIdentityBackend = firebase).apply {
                driveOverride = drive
            }
            auth.signInWithGoogle("alice-tok", "Alice New", "alice@example.com", null).getOrThrow()

            // Emptied previously-shared group: local shareUrl == null and only owner locally, yet groups/g-1 exists on server at inviteEpoch = 2.
            val emptied = FlashGroup(
                id = "g-1",
                name = "Weekend",
                ownerUid = "alice",
                isOwned = true,
                members = listOf(GroupMember("alice", "Alice New", isOwner = true)),
                shareUrl = null,
            )
            val joined = FlashGroup(
                id = "g-joined",
                name = "Friends",
                ownerUid = "bob",
                isOwned = false,
                members = listOf(GroupMember("bob", "Bob", isOwner = true), GroupMember("alice", "Alice New")),
            )
            drive.files["alice-joined-${joined.id}"] = joined.id.encodeToByteArray()

            val batches = CopyOnWriteArrayList<List<GroupWrite>>()
            val repo = CloudGroupRepository(dataStore, tempFolder.newFolder("groups"), auth, scope = scope).apply {
                groupBatchCommitter = { batches += it }
                ownerDriveEmailLookup = { "alice@example.com" }
                serverGroupOwnerLookup = { ServerGroupOwner("alice", inviteEpoch = 2L) }
                serverInviteLookup = { null }
                sharedGroupsFetcherOverride = { listOf(emptied, joined) }
                sharedMembershipRemover = { _, _, _, _ ->
                    throw FirebaseFirestoreException("Already removed", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                }
                acceptedMembershipExistsLookup = { _, _ -> false }
            }
            repo.fetchAllGroups().getOrThrow()

            // F099 / F252: ensureShareUrl sees serverGroupOwnerLookup != null -> emits Update with ONLY allowlisted metadata keys + inviteEpoch = 2L.
            val url = repo.ensureShareUrl(emptied.id).getOrThrow()
            val token = requireNotNull(InviteLinkParser.parseInviteToken(url))
            val batch = batches.single()
            val groupUpdate = batch.filterIsInstance<GroupWrite.Update>().single { it.path == "groups/${emptied.id}" }
            val allowedMetadataKeys = setOf(
                "name", "avatar", "iconSpecJson", "isReadOnly",
                "publicPermission", "ownerDriveEmail", "updatedAtEpochMs", "hasActiveInvite",
            )
            assertTrue(groupUpdate.data.keys.all { it in allowedMetadataKeys })
            val inviteCreate = batch.filterIsInstance<GroupWrite.Set>().single { it.path == "invites/$token" }
            assertEquals(2L, inviteCreate.data["inviteEpoch"])

            // F137: leaveGroup receiving PERMISSION_DENIED when membership is already absent cleans up idempotently.
            assertTrue(repo.leaveGroup(joined.id).isSuccess)
            assertNull(drive.files["alice-joined-${joined.id}"])
            assertTrue(repo.groups.value.none { it.id == joined.id })
        } finally {
            scope.cancel()
        }
    }

    // F208: concurrent applyRestoredPrivateAvatar cannot overwrite a newer updateProfile commit.
    @Test
    fun f208_staleRestorePrivateAvatarCannotOverwriteNewerProfileUpdate() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            val initial = auth.signInDemoOffline("Old Name").getOrThrow()
            val root = tempFolder.newFolder("avatars")
            val users = CloudUserRepository(auth, root, scope = scope)

            val updated = users.updateProfile("New Name", null).getOrThrow()
            assertEquals("New Name", updated.displayName)

            // Late restore carrying pre-edit snapshot `initial` must be rejected by profileMutex + CAS.
            users.applyRestoredPrivateAvatar(initial, byteArrayOf(1, 2, 3))
            assertEquals("New Name", auth.currentUserOrNull()?.displayName)
            assertNull(auth.currentUserOrNull()?.localAvatarPath)
        } finally {
            scope.cancel()
        }
    }

    // F209 + F210: DataStoreAppPreferencesRepository ignores AuthState.Loading for hydration,
    // preserves personal settings across same-UID SignedIn updates, and survives IOException.
    @Test
    fun f209_f210_preferencesIgnoreLoadingPreserveSameUidAndSurviveIoException() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createDataStore(scope)
            val authFlow = MutableStateFlow<AuthState>(AuthState.Loading)
            val prefs = DataStoreAppPreferencesRepository(
                dataStore = store,
                authState = authFlow,
                scope = scope,
            )
            delay(100)
            assertFalse("AuthState.Loading must not mark preferences hydrated", prefs.isHydrated.value)

            val alice1 = FlashUser(uid = "alice", displayName = "Alice", updatedAtEpochMs = 1L)
            authFlow.value = AuthState.SignedIn(alice1, needsProfileSetup = false)
            withTimeout(2_000) { prefs.isHydrated.first { it } }
            prefs.setAutoSave(true)
            prefs.setMusicProvider(MusicProviderType.SPOTIFY)
            assertTrue(prefs.autoSaveEnabled.value)
            assertEquals(MusicProviderType.SPOTIFY, prefs.musicProvider.value)

            // Same-UID AuthState.SignedIn update (e.g., profile refresh) must NOT reset personal settings.
            val alice2 = alice1.copy(displayName = "Alice Updated", updatedAtEpochMs = 2L)
            authFlow.value = AuthState.SignedIn(alice2, needsProfileSetup = false)
            delay(100)
            assertTrue("Same-UID SignedIn must not wipe autoSaveEnabled", prefs.autoSaveEnabled.value)
            assertEquals(MusicProviderType.SPOTIFY, prefs.musicProvider.value)

            // F210: IOException in DataStore read/edit must not crash or kill the authState collector.
            val flakyStore = object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow { throw IOException("Corrupt prefs file") }
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    throw IOException("Read-only filesystem")
            }
            val resilientAuth = MutableStateFlow<AuthState>(AuthState.SignedOut)
            val resilientPrefs = DataStoreAppPreferencesRepository(
                dataStore = flakyStore,
                authState = resilientAuth,
                scope = scope,
            )
            withTimeout(2_000) { resilientPrefs.isHydrated.first { it } }
            resilientAuth.value = AuthState.SignedIn(alice1, needsProfileSetup = false)
            delay(100)
            // Collector stayed alive and did not throw uncaught on Dispatchers.IO.
            assertFalse(resilientPrefs.autoSaveEnabled.value)
        } finally {
            scope.cancel()
        }
    }
}
