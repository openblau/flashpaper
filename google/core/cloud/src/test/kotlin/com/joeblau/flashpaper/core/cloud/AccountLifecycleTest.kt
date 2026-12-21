package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.DeliveryPlan
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.KeyStoreException
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.crypto.SigningKeyPair
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.MusicProviderType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountLifecycleTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb") },
        )

    @Test
    fun multiDeviceIdentitiesRemainAvailableAndUseLegacyFanout() = runBlocking {
        val uid = "alice"
        val backend = InMemoryRemotePkiStoreBackend()
        val first = CloudPkiRepository(InMemorySecretKeyStore(), { uid }, remoteBackendOverride = backend, clockMs = { 1_000L })
        val second = CloudPkiRepository(InMemorySecretKeyStore(), { uid }, remoteBackendOverride = backend, clockMs = { 2_000L })

        first.ensureKeysBootstrapped().getOrThrow()
        val firstKeys = first.localAgreementKeyPair()!!
        second.ensureKeysBootstrapped().getOrThrow()
        val secondKeys = second.localAgreementKeyPair()!!
        assertNotEquals(firstKeys, secondKeys)

        val recipients = second.fetchRecipientPublicKeys(listOf(uid))
        assertEquals(2, recipients.size)
        assertTrue(recipients.any { it.agreementPublicKey.contentEquals(firstKeys.publicKey) })
        assertTrue(recipients.any { it.agreementPublicKey.contentEquals(secondKeys.publicKey) })

        val plan = VideoEnvelopeCodec.planDelivery(
            captureMediaType = CaptureMediaType.VIDEO,
            isReadOnly = false,
            recipientKeys = recipients,
            expectedCount = 1,
        )
        assertTrue(plan is DeliveryPlan.LegacyPerRecipient)
        assertEquals(2, (plan as DeliveryPlan.LegacyPerRecipient).recipientDeviceKeys.size)

        val canonical = backend.fetchPublicKey(uid)!!
        backend.savePublicKey(canonical.copy(documentId = uid, updatedAtEpochMs = 9_000L))
        val withRawLegacyId = second.fetchRecipientPublicKeys(listOf(uid))
        assertEquals(2, withRawLegacyId.size)
        assertTrue(withRawLegacyId.any { it.agreementPublicKey.contentEquals(firstKeys.publicKey) })
        assertEquals(
            CloudSchema.publicKeyDocumentId(uid, secondKeys.publicKey),
            CloudSchema.publicKeyDocumentId(uid, secondKeys.publicKey.copyOf()),
        )
    }

    @Test
    fun temporaryKeyReadFailureDoesNotRegenerateOrPublishIdentity() = runBlocking {
        val delegate = InMemorySecretKeyStore()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        delegate.storeAgreementKeyPair(agreement)
        delegate.storeSigningKeyPair(signing)
        delegate.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:0")
        val failing = object : SecretKeyStore by delegate {
            override fun readKey(alias: String): ByteArray? {
                if (alias == KeyStoreAliases.PRIVATE_ENCRYPTION_KEY) {
                    throw KeyStoreException("Temporarily locked")
                }
                return delegate.readKey(alias)
            }

            override fun readAgreementKeyPair(): AgreementKeyPair? {
                throw KeyStoreException("Temporarily locked")
            }

            override fun readSigningKeyPair(): SigningKeyPair? = delegate.readSigningKeyPair()
        }
        val backend = InMemoryRemotePkiStoreBackend()
        val pki = CloudPkiRepository(failing, { "alice" }, remoteBackendOverride = backend)

        assertTrue(pki.ensureKeysBootstrapped().isFailure)
        assertTrue(backend.fetchPublicKeys(listOf("alice")).isEmpty())
        assertEquals(agreement, delegate.readAgreementKeyPair())
        assertEquals(signing, delegate.readSigningKeyPair())
    }

    @Test
    fun remoteLookupFailurePreservesExistingPublication() = runBlocking {
        val keys = InMemorySecretKeyStore()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        keys.storeAgreementKeyPair(agreement)
        keys.storeSigningKeyPair(signing)
        keys.storeKey("pairing.alice", agreement.publicKey)
        keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:0")
        val delegate = InMemoryRemotePkiStoreBackend()
        val published = RemotePublicKeyRecord(
            documentId = CloudSchema.publicKeyDocumentId("alice"),
            ownerUid = "alice",
            creatorUid = "alice",
            agreementPublicKey = PublicKeyCryptography.generateAgreementKeyPair().publicKey,
            signingPublicKey = PublicKeyCryptography.generateSigningKeyPair().publicKey,
            videoEnvelopeVersion = 1,
            updatedAtEpochMs = 10L,
            cryptoVersion = 2,
        )
        delegate.savePublicKey(published)
        var saves = 0
        val failing = object : RemotePkiStoreBackend by delegate {
            override suspend fun fetchPublicKey(uid: String, documentId: String): RemotePublicKeyRecord? {
                throw IllegalStateException("Remote lookup failed")
            }

            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                saves += 1
                delegate.savePublicKey(record)
            }
        }
        val pki = CloudPkiRepository(keys, { "alice" }, remoteBackendOverride = failing)

        assertTrue(pki.ensureKeysBootstrapped().isFailure)
        assertEquals(0, saves)
        assertArrayEquals(published.agreementPublicKey, delegate.fetchPublicKey("alice")!!.agreementPublicKey)
    }

    @Test
    fun offlineMigrationKeepsWorkingIdentityAndRetriesLater() = runBlocking {
        val keys = InMemorySecretKeyStore()
        val oldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val oldSigning = PublicKeyCryptography.generateSigningKeyPair()
        keys.storeAgreementKeyPair(oldAgreement)
        keys.storeSigningKeyPair(oldSigning)
        keys.storeKey("pairing.alice", oldAgreement.publicKey)
        val delegate = InMemoryRemotePkiStoreBackend()
        var offline = true
        val backend = object : RemotePkiStoreBackend by delegate {
            override suspend fun fetchPublicKey(uid: String, documentId: String): RemotePublicKeyRecord? {
                if (offline) throw IOException("Offline")
                return delegate.fetchPublicKey(uid, documentId)
            }

            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                if (offline) throw IOException("Offline")
                delegate.savePublicKey(record)
            }
        }
        val pki = CloudPkiRepository(keys, { "alice" }, remoteBackendOverride = backend)

        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        assertEquals(oldAgreement, pki.localAgreementKeyPair())
        assertEquals(oldSigning, pki.localSigningKeyPair())
        assertTrue(backend.fetchPublicKeys(listOf("alice")).isEmpty())

        offline = false
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        assertNotEquals(oldAgreement, pki.localAgreementKeyPair())
        assertNotEquals(oldSigning, pki.localSigningKeyPair())
        assertArrayEquals(
            oldSigning.publicKey,
            backend.fetchPublicKey("alice")!!.previousSigningPublicKey,
        )
    }

    @Test
    fun previousSigningRetirementRetriesWithoutDiscardingLocalGraceKeys() = runBlocking {
        val keys = InMemorySecretKeyStore()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        val oldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val oldSigning = PublicKeyCryptography.generateSigningKeyPair()
        keys.storeAgreementKeyPair(agreement)
        keys.storeSigningKeyPair(signing)
        keys.storeKey("pairing.alice", agreement.publicKey)
        keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, oldAgreement.privateKey)
        keys.storeKey("legacyPairing.alice", oldAgreement.publicKey)
        keys.storeString(
            KeyStoreAliases.PKI_KEY_METADATA,
            "v2:${1_000L - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS}",
        )
        val delegate = InMemoryRemotePkiStoreBackend()
        delegate.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId("alice"),
                ownerUid = "alice",
                creatorUid = "alice",
                agreementPublicKey = agreement.publicKey,
                signingPublicKey = signing.publicKey,
                previousSigningPublicKey = oldSigning.publicKey,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 1L,
                cryptoVersion = 2,
            ),
        )
        var failSave = true
        val backend = object : RemotePkiStoreBackend by delegate {
            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                if (failSave) throw IllegalStateException("Publication failed")
                delegate.savePublicKey(record)
            }
        }
        val pki = CloudPkiRepository(keys, { "alice" }, remoteBackendOverride = backend, clockMs = { 1_000L })

        assertTrue(pki.ensureKeysBootstrapped().isFailure)
        assertNotNull(keys.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertNotNull(delegate.fetchPublicKey("alice")!!.previousSigningPublicKey)

        failSave = false
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        assertNull(keys.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertNull(delegate.fetchPublicKey("alice")!!.previousSigningPublicKey)
    }

    @Test
    fun identityReadsWaitForRotationInsteadOfReturningPartialPairs() = runBlocking {
        val oldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val oldSigning = PublicKeyCryptography.generateSigningKeyPair()
        val delegate = InMemorySecretKeyStore()
        delegate.storeAgreementKeyPair(oldAgreement)
        delegate.storeSigningKeyPair(oldSigning)
        delegate.storeKey("pairing.alice", oldAgreement.publicKey)
        delegate.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:0")
        val writeStarted = java.util.concurrent.CountDownLatch(1)
        val finishWrite = java.util.concurrent.CountDownLatch(1)
        val store = object : SecretKeyStore by delegate {
            override fun commitMutations(mutations: Map<String, ByteArray?>) {
                if (KeyStoreAliases.PRIVATE_ENCRYPTION_KEY in mutations) {
                    writeStarted.countDown()
                    finishWrite.await()
                }
                delegate.commitMutations(mutations)
            }
        }
        val backend = InMemoryRemotePkiStoreBackend()
        val pki = CloudPkiRepository(store, { "alice" }, remoteBackendOverride = backend)
        val reset = async(Dispatchers.IO) { pki.resetKeys() }
        writeStarted.await()
        val read = async(Dispatchers.IO) { pki.localAgreementKeyPair() }
        kotlinx.coroutines.delay(50)
        assertTrue(read.isActive)
        finishWrite.countDown()
        assertTrue(reset.await().isSuccess)
        val resolved = read.await()!!
        assertArrayEquals(resolved.publicKey, backend.fetchPublicKey("alice")!!.agreementPublicKey)
        assertNotEquals(oldAgreement, resolved)
    }

    @Test
    fun partialLocalKeyWriteRestoresPreviousIdentity() = runBlocking {
        val oldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val oldSigning = PublicKeyCryptography.generateSigningKeyPair()
        val delegate = InMemorySecretKeyStore()
        delegate.storeAgreementKeyPair(oldAgreement)
        delegate.storeSigningKeyPair(oldSigning)
        delegate.storeKey("pairing.alice", oldAgreement.publicKey)
        delegate.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:0")
        var failNextCommit = true
        val store = object : SecretKeyStore by delegate {
            override fun commitMutations(mutations: Map<String, ByteArray?>) {
                if (failNextCommit && KeyStoreAliases.PRIVATE_SIGNING_KEY in mutations) {
                    failNextCommit = false
                    throw KeyStoreException("Temporary write failure")
                }
                delegate.commitMutations(mutations)
            }
        }
        val backend = InMemoryRemotePkiStoreBackend()
        val pki = CloudPkiRepository(store, { "alice" }, remoteBackendOverride = backend)

        assertTrue(pki.resetKeys().isFailure)
        assertEquals(oldAgreement, delegate.readAgreementKeyPair())
        assertEquals(oldSigning, delegate.readSigningKeyPair())
        assertTrue(backend.fetchPublicKeys(listOf("alice")).isEmpty())
    }

    @Test
    fun pendingInvitesOnlyProcessForTheirIntendedAccount() = runBlocking {
        var uid = "alice"
        var signedIn = true
        val accepted = mutableListOf<String>()
        val group = FlashGroup("group", "Friends", "owner", isOwned = false)
        val inbox = GroupInvitationInbox(
            storageFile = File(tempFolder.root, "AccountInvites.enc"),
            secretKeyStore = InMemorySecretKeyStore(),
            isSignedIn = { signedIn },
            currentAccountUid = { uid },
            acceptInvite = {
                accepted += uid
                Result.success(GroupInvitationOutcome.Joined(group))
            },
        )
        val link = InviteLinkParser.buildInviteUrl("AccountScope123")
        assertTrue(inbox.enqueue(link))

        uid = "bob"
        assertEquals(0, inbox.processPending())
        assertEquals(0, inbox.pendingCount())
        assertEquals(1, inbox.pendingCountForAccount("alice"))
        assertEquals(emptyList<String>(), accepted)

        signedIn = false
        uid = "alice"
        assertEquals(0, inbox.processPending())
        signedIn = true
        assertEquals(1, inbox.processPending())
        assertEquals(listOf("alice"), accepted)
        assertEquals(0, inbox.pendingCountForAccount("alice"))
    }

    @Test
    fun startupTokenAndDriveConsentWaitsAreBounded() = runTest {
        val token = CloudPushBridge.withTokenRetrievalTimeout<String> { awaitCancellation() }
        assertNull(token)
        val drive = runCatching {
            DriveStartupPolicy.withConsentTimeout<Unit> { awaitCancellation() }
        }
        assertTrue(drive.exceptionOrNull() is CloudSyncError.NetworkError)
    }

    @Test
    fun preferencesHydrateBeforeStartupDefaultsAndIdentityPoliciesMatchAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createDataStore(scope)
            store.edit { prefs ->
                prefs[DataStoreAppPreferencesRepository.KEY_AUTO_SAVE] = true
                prefs[DataStoreAppPreferencesRepository.KEY_ONBOARDING_COMPLETE] = true
                prefs[DataStoreAppPreferencesRepository.KEY_MUSIC_PROVIDER] = MusicProviderType.SPOTIFY.rawValue
            }
            val preferences = DataStoreAppPreferencesRepository(store, scope = scope)
            withTimeout(2_000) { preferences.isHydrated.first { it } }
            assertTrue(preferences.autoSaveEnabled.value)
            assertTrue(preferences.onboardingCompleted.value)
            assertEquals(MusicProviderType.SPOTIFY, preferences.musicProvider.value)

            assertTrue(GoogleAuthRepository.shouldRestorePersistedIdentity("a", "a", false, true))
            assertFalse(GoogleAuthRepository.shouldRestorePersistedIdentity("a", "b", false, true))
            assertFalse(GoogleAuthRepository.shouldRestorePersistedIdentity("a", null, false, true))
            assertTrue(GoogleAuthRepository.shouldRestorePersistedIdentity("a", null, true, true))
            assertTrue(GoogleAuthRepository.shouldRestorePersistedIdentity(GoogleAuthRepository.DEFAULT_DEMO_UID, null, true, true))
            assertFalse(GoogleAuthRepository.shouldRestorePersistedIdentity("local-alice_example.com", null, true, true))
            assertTrue(GoogleAuthRepository.shouldRestorePersistedIdentity("local-alice_example.com", null, true, false))
            assertTrue(GoogleAuthRepository.shouldRestorePersistedIdentity("a", null, false, false))
            assertFalse(GoogleAuthRepository.shouldReauthenticateBeforeDeletion(900L, 1_000L))
            assertFalse(GoogleAuthRepository.shouldReauthenticateBeforeDeletion(760_000L, 1_000_000L))
            assertTrue(GoogleAuthRepository.shouldReauthenticateBeforeDeletion(759_999L, 1_000_000L))
            assertTrue(GoogleAuthRepository.shouldReauthenticateBeforeDeletion(null, 1_000L))
            assertTrue(DriveAccess.consentMatchesAccount("a", "a"))
            assertFalse(DriveAccess.consentMatchesAccount("a", "b"))
            assertFalse(DriveAccess.consentMatchesAccount(null, "a"))

            val reachability = NetworkReachabilityMonitor(RuntimeEnvironment.getApplication())
            assertFalse(reachability.isOnline.value)
            reachability.setStatusForTesting(ReachabilityStatus.UNKNOWN)
            assertFalse(reachability.isOnline.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signInMethodsDoNotReuseProfileFieldsAcrossAccounts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
            val users = CloudUserRepository(auth, tempFolder.newFolder("profile"), scope = scope)
            users.updateProfile("Alice", byteArrayOf(1, 2, 3)).getOrThrow()
            assertNotNull(auth.currentUserOrNull()!!.localAvatarPath)
            auth.signOut()

            val bob = auth.signInWithGoogle("bob-token", "Bob", "bob@example.com", null).getOrThrow()
            assertNull(bob.localAvatarPath)
            assertEquals("Bob", auth.suggestedProfileName())
            auth.signOut()

            val demo = auth.signInDemoOffline("Demo").getOrThrow()
            assertNull(demo.localAvatarPath)
            assertNull(demo.avatarUrl)
            assertEquals("Demo", auth.suggestedProfileName())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun accountOutboxesAndPeerTransfersAreDeletedOnlyForThatAccount() = runBlocking {
        val root = tempFolder.newFolder("media")
        val aliceOutbox = MediaStoragePaths.outboxDirectory(root, "alice").apply { mkdirs() }
        val bobOutbox = MediaStoragePaths.outboxDirectory(root, "bob").apply { mkdirs() }
        File(aliceOutbox, "pending.jpg").writeBytes(byteArrayOf(1))
        File(bobOutbox, "pending.jpg").writeBytes(byteArrayOf(2))
        val aliceEncrypted = MediaStoragePaths.encryptedOutboxDirectory(root, "alice").apply { mkdirs() }
        File(aliceEncrypted, "pending.dat").writeBytes(byteArrayOf(3))

        FlashpaperCloudContainer.deleteRequired(aliceOutbox)
        FlashpaperCloudContainer.deleteRequired(aliceEncrypted)
        assertFalse(aliceOutbox.exists())
        assertFalse(aliceEncrypted.exists())
        assertTrue(File(bobOutbox, "pending.jpg").exists())

        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val peer = PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = InMemorySecretKeyStore(),
            notifications = NotificationHelper(app),
            scope = scope,
            ownedGroup = { null },
            onInbox = {},
            uid = { "alice" },
        )
        try {
            val mediaRoot = File(app.noBackupFilesDir, "peer-media")
            val aliceRoute = File(mediaRoot, "route-alice").apply { mkdirs() }
            val bobRoute = File(mediaRoot, "route-bob").apply { mkdirs() }
            File(aliceRoute, "pending").writeBytes(byteArrayOf(4))
            File(bobRoute, "pending").writeBytes(byteArrayOf(5))
            val history = app.getSharedPreferences("peer_media_receipts", android.content.Context.MODE_PRIVATE)
            history.edit()
                .putString("ids.route-alice", "a")
                .putString("ids.route-bob", "b")
                .putString(peer.media.pendingMediaKey("alice"), "[]")
                .putString(peer.media.pendingMediaKey("bob"), "[]")
                .putString(peer.media.trackedUploadsKey("alice"), "[]")
                .putString(peer.media.trackedUploadsKey("bob"), "[]")
                .commit()
            peer.media.deleteAccountTransferData("alice", setOf("route-alice"))
            assertFalse(aliceRoute.exists())
            assertTrue(bobRoute.exists())
            assertNull(history.getString("ids.route-alice", null))
            assertNull(history.getString(peer.media.pendingMediaKey("alice"), null))
            assertNull(history.getString(peer.media.trackedUploadsKey("alice"), null))
            assertEquals("b", history.getString("ids.route-bob", null))
            assertEquals("[]", history.getString(peer.media.pendingMediaKey("bob"), null))
            bobRoute.deleteRecursively()
            history.edit()
                .remove("ids.route-bob")
                .remove(peer.media.pendingMediaKey("bob"))
                .remove(peer.media.trackedUploadsKey("bob"))
                .commit()
            Unit
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signOutUnregistersCurrentDeviceBeforeClearingSession() = runBlocking {
        val unregistered = mutableListOf<Pair<String, String>>()
        val container = FlashpaperCloudContainer(
            context = RuntimeEnvironment.getApplication(),
            secretKeyStore = InMemorySecretKeyStore(),
            fcmTokenRegistrar = object : FcmDeviceTokenRegistrar {
                override suspend fun registerDeviceToken(
                    uid: String,
                    deviceId: String,
                    fcmToken: String,
                    updatedAtEpochMs: Long,
                ) = Unit

                override suspend fun unregisterDeviceToken(uid: String, deviceId: String) {
                    unregistered += uid to deviceId
                }
            },
        )
        try {
            CloudPushBridge.recordToken("synthetic-signout-token")
            val user = container.authRepository.signInDemoOffline("Alice").getOrThrow()
            container.authRepository.signOut()
            assertEquals(
                listOf(user.uid to FlashpaperCloudContainer.fcmDeviceDocumentId("synthetic-signout-token")),
                unregistered,
            )
            assertEquals(AuthState.SignedOut, container.authRepository.authState.value)
        } finally {
            container.close()
        }
    }

    @Test
    fun staleLocalFallbackSessionClearsWhenFirebaseBecomesAvailable() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createDataStore(scope)
            // First simulate signing in with Google on a build missing google-services.json.
            val unconfigured = GoogleAuthRepository(store, scope = scope)
            val fallback = unconfigured.signInWithGoogle("id-token", "Joe", "joe@example.com", null).getOrThrow()
            assertTrue(fallback.uid.startsWith("local-"))
            assertTrue(unconfigured.isDemoSession())

            // Reopen the same DataStore once Firebase is configured with no FirebaseAuth user yet.
            val fakeBackend = object : FirebaseIdentityBackend {
                override fun currentIdentity(): FirebaseIdentity? = null
                override suspend fun signInWithGoogleIdToken(idToken: String): FirebaseIdentity = error("unused")
                override suspend fun reauthenticateWithGoogleIdToken(idToken: String) = error("unused")
                override fun signOut() = Unit
                override suspend fun authoritativeRecentSignInMs(): Long? = null
                override suspend fun deleteCurrentUser() = error("unused")
                override suspend fun fetchUserProfile(uid: String): Map<String, Any?>? = null
                override suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) = Unit
                override fun addIdentityListener(onChange: () -> Unit): () -> Unit = {}
            }
            val configured = GoogleAuthRepository(store, scope = scope, firebaseIdentityBackend = fakeBackend)
            try {
                assertEquals(AuthState.SignedOut, configured.awaitSessionRestored())
                assertEquals(AuthState.SignedOut, configured.refreshSession())
            } finally {
                configured.close()
            }
        } finally {
            scope.cancel()
        }
    }
}
