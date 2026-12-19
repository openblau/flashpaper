package com.joeblau.flashpaper.core.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Firebase Auth and `users/{uid}` in memory. Accounts are keyed by Google ID token. */
internal class FakeFirebaseIdentityBackend : FirebaseIdentityBackend {
    val accounts = ConcurrentHashMap<String, FirebaseIdentity>()
    val profiles = ConcurrentHashMap<String, MutableMap<String, Any?>>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var current: FirebaseIdentity? = null
    @Volatile var recentSignInMs: Long? = null
    @Volatile var profileFetchFailure: Throwable? = null
    @Volatile var profileMergeFailure: ((uid: String, fields: Map<String, Any?>) -> Throwable?)? = null
    val signOutCount = AtomicInteger()
    val deleteCount = AtomicInteger()

    fun emitIdentityChange() = listeners.forEach { it() }

    override fun currentIdentity(): FirebaseIdentity? = current

    override suspend fun signInWithGoogleIdToken(idToken: String): FirebaseIdentity =
        requireNotNull(accounts[idToken]) { "Unknown synthetic token" }.also { current = it }

    override suspend fun reauthenticateWithGoogleIdToken(idToken: String) = Unit

    override fun signOut() {
        signOutCount.incrementAndGet()
        current = null
    }

    override suspend fun authoritativeRecentSignInMs(): Long? = recentSignInMs

    override suspend fun deleteCurrentUser() {
        deleteCount.incrementAndGet()
        current = null
    }

    override suspend fun fetchUserProfile(uid: String): Map<String, Any?>? {
        profileFetchFailure?.let { throw it }
        return profiles[uid]?.toMap()
    }

    override suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) {
        profileMergeFailure?.invoke(uid, fields)?.let { throw it }
        profiles.getOrPut(uid) { mutableMapOf() }.putAll(fields)
    }

    override fun addIdentityListener(onChange: () -> Unit): () -> Unit {
        listeners += onChange
        return { listeners -= onChange }
    }
}

/** Private appDataFolder files in memory, keyed `"<uid>-<name>"` like Drive. */
internal class FakePersonalDrive : PersonalDrive(authorization = { throw IOException("No network in tests") }) {
    val files = ConcurrentHashMap<String, ByteArray>()

    @Volatile var groupIndexGate: (suspend (uid: String) -> Unit)? = null

    override suspend fun groupIndex(uid: String): List<Entry> {
        groupIndexGate?.invoke(uid)
        return files.keys.filter { it.startsWith("$uid-") }.map { Entry(it, it, emptyMap()) }
    }

    override suspend fun read(uid: String, name: String): ByteArray? = files["$uid-$name"]?.copyOf()

    override suspend fun download(uid: String, id: String, limit: Long): ByteArray =
        files[id]?.copyOf() ?: throw IOException("Missing synthetic Drive file")

    /** Delivery files in My Drive, keyed by file ID. */
    val deliveryFiles = ConcurrentHashMap<String, ByteArray>()

    /** File IDs whose delete call succeeds without removing anything. */
    val undeletable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override suspend fun delete(uid: String, id: String) {
        if (id in undeletable) return
        files.remove(id)
        deliveryFiles.remove(id)
    }

    override suspend fun remove(uid: String, name: String) {
        files.remove("$uid-$name")
    }

    override suspend fun put(uid: String, name: String, bytes: ByteArray) {
        files["$uid-$name"] = bytes.copyOf()
    }

    override suspend fun deliveries(uid: String): List<Entry> =
        deliveryFiles.keys.filter { it.startsWith("$uid-") }.map { Entry(it, it, mapOf("sender" to uid)) }
}

/** `users/{uid}`, its device registrations, and public messages in memory. */
internal class FakeAccountCloudRecords : AccountCloudRecordStore {
    val devices: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()
    val publicMessages = ConcurrentHashMap<String, String>()
    val userRecords: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Kind of record ("device", "publicMessage", "user") whose deletes silently do nothing. */
    @Volatile var stuck: String? = null

    /** Called before every delete, so tests can check what had already happened. */
    @Volatile var onDelete: (kind: String) -> Unit = {}

    override suspend fun deviceRegistrationIds(uid: String): List<String> =
        devices.filter { it.first == uid }.map { it.second }

    override suspend fun deleteDeviceRegistration(uid: String, deviceId: String) {
        onDelete("device")
        if (stuck != "device") devices.remove(uid to deviceId)
    }

    override suspend fun publicMessageIds(uid: String): Set<String> =
        publicMessages.filterValues { it == uid }.keys.toSet()

    override suspend fun deletePublicMessage(messageId: String) {
        onDelete("publicMessage")
        if (stuck != "publicMessage") publicMessages.remove(messageId)
    }

    override suspend fun deleteUserRecord(uid: String) {
        onDelete("user")
        if (stuck != "user") userRecords.remove(uid)
    }

    override suspend fun userRecordExists(uid: String): Boolean = uid in userRecords
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccountIdentityTransitionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val nowMs = 10_000_000_000L
    private val uidKey = stringPreferencesKey("current_user_cloudkit_record_name")

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb") },
        )

    private fun fakeFirebase() = FakeFirebaseIdentityBackend().apply {
        accounts["alice-token"] = FirebaseIdentity("alice", "alice@example.com")
        accounts["bob-token"] = FirebaseIdentity("bob", null)
        profiles["alice"] = mutableMapOf(
            CloudSchema.UserAliasKey.NAME.rawValue to "Alice",
            CloudSchema.UserAliasKey.AVATAR.rawValue to "https://example.com/alice.jpg",
            "updatedAtEpochMs" to 1L,
        )
        profiles["bob"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Bob")
        recentSignInMs = nowMs
    }

    private fun withScope(block: suspend CoroutineScope.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    private fun auth(
        scope: CoroutineScope,
        firebase: FirebaseIdentityBackend?,
        dataStore: DataStore<Preferences> = createDataStore(scope),
    ) = GoogleAuthRepository(
        dataStore = dataStore,
        scope = scope,
        clockMs = { nowMs },
        firebaseIdentityBackend = firebase,
    )

    private fun pngBytes(color: Int = 0xFF3366CC.toInt()): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    // C0351 + C0296: switching accounts without signing out never carries profile fields over.
    @Test
    fun accountSwitchesWithoutSignOutDoNotReuseProfileFields() = withScope { scope ->
        val firebase = fakeFirebase()
        val cloud = auth(scope, firebase)
        val alice = cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        assertEquals("https://example.com/alice.jpg", alice.avatarUrl)
        assertTrue(cloud.updateCachedUser(alice.copy(localAvatarPath = "/private/avatars/alice.jpg")))

        val bob = cloud.signInWithGoogle(
            "bob-token", "Bob", "bob-google@example.com", "https://example.com/google-photo.jpg",
        ).getOrThrow()
        assertEquals("bob", bob.uid)
        assertNull(bob.localAvatarPath)
        // An existing profile without an avatar never falls back to the Google account photo.
        assertNull(bob.avatarUrl)
        assertEquals("bob-google@example.com", bob.email)
        assertEquals("Bob", cloud.suggestedProfileName())

        val offline = auth(scope, firebase = null)
        val offlineAlice = offline.signInWithGoogle("alice-local", "Alice", "alice@example.com", "https://example.com/a.jpg")
            .getOrThrow()
        assertTrue(
            offline.updateCachedUser(
                offlineAlice.copy(localAvatarPath = "/private/avatars/a.jpg", email = "alice-private@example.com"),
            ),
        )
        val demo = offline.signInDemoOffline("Demo").getOrThrow()
        assertNull(demo.localAvatarPath)
        assertNull(demo.avatarUrl)
        assertEquals("demo@flashpaper.app", demo.email)
        assertEquals("Demo", offline.suggestedProfileName())

        assertTrue(
            offline.updateCachedUser(
                demo.copy(localAvatarPath = "/private/avatars/demo.jpg", avatarUrl = "file:///demo.jpg", email = "d@example.com"),
            ),
        )
        val offlineBob = offline.signInWithGoogle("bob-local", "Bob", "bob@example.com", null).getOrThrow()
        assertNull(offlineBob.localAvatarPath)
        assertNull(offlineBob.avatarUrl)
        assertEquals("bob@example.com", offlineBob.email)
    }

    // G1_068: a failed profile setup leaves neither a Firebase session nor a persisted app session.
    @Test
    fun profileProvisioningFailureRollsBackPartialSignIn() = withScope { scope ->
        val firebase = fakeFirebase()
        val dataStore = createDataStore(scope)
        val cloud = auth(scope, firebase, dataStore)
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()

        firebase.profileFetchFailure = IllegalStateException("Profile record unavailable")
        val result = cloud.signInWithGoogle("bob-token", "Bob", "bob@example.com", null)

        assertTrue(result.isFailure)
        assertEquals(AuthState.SignedOut, cloud.authState.value)
        assertNull(firebase.current)
        assertTrue(firebase.signOutCount.get() >= 1)
        assertNull(cloud.suggestedProfileName())
        assertNull(dataStore.data.first()[uidKey])
    }

    // C0352: external Firebase sign-outs and user switches update the app session.
    @Test
    fun firebaseIdentityChangesWhileSignedInClearOrRefreshTheSession() = withScope { scope ->
        val firebase = fakeFirebase()
        val dataStore = createDataStore(scope)
        val cloud = auth(scope, firebase, dataStore)
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()

        firebase.current = null
        firebase.emitIdentityChange()
        withTimeout(5_000) { cloud.authState.first { it == AuthState.SignedOut } }
        assertNull(dataStore.data.first()[uidKey])

        val alice = cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        assertTrue(cloud.updateCachedUser(alice.copy(localAvatarPath = "/private/avatars/alice.jpg")))
        firebase.current = firebase.accounts.getValue("bob-token")
        firebase.emitIdentityChange()
        val switched = withTimeout(5_000) {
            cloud.authState.first { (it as? AuthState.SignedIn)?.user?.uid == "bob" }
        } as AuthState.SignedIn
        assertNull(switched.user.localAvatarPath)
        assertEquals("bob", dataStore.data.first()[uidKey])

        // refreshSession rejects a cached account that no longer matches Firebase.
        firebase.current = firebase.accounts.getValue("alice-token")
        firebase.profileFetchFailure = IOException("Offline")
        assertEquals(AuthState.SignedOut, cloud.refreshSession())
        assertNull(dataStore.data.first()[uidKey])

        // A persisted session is not restored for a different (or missing) Firebase user.
        firebase.profileFetchFailure = null
        cloud.signInWithGoogle("bob-token", "Bob", null, null).getOrThrow()
        firebase.current = null
        val restored = auth(scope, firebase, dataStore)
        assertEquals(AuthState.SignedOut, restored.awaitSessionRestored())
        restored.close()
        cloud.close()
    }

    // C0298 + G1_115: deletion needs an authoritative recent sign-in and finishes remote cleanup first.
    @Test
    fun accountDeletionRequiresRecentSignInAndCompletedRemoteCleanup() = withScope { scope ->
        val firebase = fakeFirebase()
        val dataStore = createDataStore(scope)
        val cloud = auth(scope, firebase, dataStore)
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val cleanups = mutableListOf<Pair<String, Boolean>>()
        val cleanup: suspend (String, Boolean) -> Unit = { uid, useFirebase -> cleanups += uid to useFirebase }

        for (unconfirmed in listOf(null, nowMs - 10 * 60 * 1000L)) {
            firebase.recentSignInMs = unconfirmed
            assertTrue(cloud.deleteAccountInternal(beforeAuthDelete = cleanup, reauthenticate = null).isFailure)
        }
        assertTrue(cleanups.isEmpty())
        assertEquals(0, firebase.deleteCount.get())
        assertEquals("alice", cloud.currentUidOrNull())

        // Reauthentication that lands on a different account never deletes anything.
        firebase.recentSignInMs = null
        val switched = cloud.deleteAccountInternal(
            beforeAuthDelete = cleanup,
            reauthenticate = {
                firebase.current = firebase.accounts.getValue("bob-token")
                Result.success(Unit)
            },
        )
        assertTrue(switched.isFailure)
        assertTrue(cleanups.isEmpty())
        assertEquals(0, firebase.deleteCount.get())
        firebase.current = firebase.accounts.getValue("alice-token")

        // A failed remote reconciliation step stops before Firebase Auth deletion.
        firebase.recentSignInMs = nowMs - 30_000L
        val remoteFailure = cloud.deleteAccountInternal(
            beforeAuthDelete = { _, useFirebase ->
                assertTrue(useFirebase)
                throw IOException("Device registrations could not be removed.")
            },
            reauthenticate = null,
        )
        assertEquals("Device registrations could not be removed.", remoteFailure.exceptionOrNull()?.message)
        assertEquals(0, firebase.deleteCount.get())
        assertEquals("alice", cloud.currentUidOrNull())
        assertEquals("alice", dataStore.data.first()[uidKey])

        var reauthentications = 0
        firebase.recentSignInMs = nowMs - 10 * 60 * 1000L
        val deleted = cloud.deleteAccountInternal(
            beforeAuthDelete = cleanup,
            reauthenticate = {
                reauthentications += 1
                Result.success(Unit)
            },
        )
        assertTrue("Deletion failed: ${deleted.exceptionOrNull()}", deleted.isSuccess)
        assertEquals(1, reauthentications)
        assertEquals(listOf("alice" to true), cleanups)
        assertEquals(1, firebase.deleteCount.get())
        assertEquals(AuthState.SignedOut, cloud.authState.value)

        assertEquals(1_700_000_000_000L, GoogleAuthRepository.authTimeClaimToEpochMs(1_700_000_000L))
        assertEquals(1_700_000_000_000L, GoogleAuthRepository.authTimeClaimToEpochMs(1_700_000_000))
        assertEquals(1_700_000_000_000L, GoogleAuthRepository.authTimeClaimToEpochMs(1_700_000_000_000L))
        assertNull(GoogleAuthRepository.authTimeClaimToEpochMs(null))
        assertNull(GoogleAuthRepository.authTimeClaimToEpochMs("1700000000"))
        assertNull(GoogleAuthRepository.authTimeClaimToEpochMs(0L))
    }

    // C0353: only credential failures retry, exactly once; cancellation never opens a second picker.
    @Test
    fun reauthenticationRetriesOnlyCredentialFailuresOnce() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val cancelled = runCatching {
            GoogleAuthRepository.withReauthenticationCredentialFallback<String> { filter ->
                calls += filter
                throw GetCredentialCancellationException("Dismissed")
            }
        }.exceptionOrNull()
        assertTrue(cancelled is GetCredentialCancellationException)
        assertEquals(listOf(true), calls)

        calls.clear()
        val coroutineCancelled = runCatching {
            GoogleAuthRepository.withReauthenticationCredentialFallback<String> { filter ->
                calls += filter
                throw CancellationException("Screen closed")
            }
        }.exceptionOrNull()
        assertTrue(coroutineCancelled is CancellationException)
        assertEquals(listOf(true), calls)

        calls.clear()
        val fallback = GoogleAuthRepository.withReauthenticationCredentialFallback { filter ->
            calls += filter
            if (filter) throw NoCredentialException("No authorized account") else "credential"
        }
        assertEquals("credential", fallback)
        assertEquals(listOf(true, false), calls)

        calls.clear()
        val bothFailed = runCatching {
            GoogleAuthRepository.withReauthenticationCredentialFallback<String> { filter ->
                calls += filter
                throw NoCredentialException("No account")
            }
        }.exceptionOrNull()
        assertTrue(bothFailed is NoCredentialException)
        assertEquals(listOf(true, false), calls)
    }

    // C0270: a profile save that fails after the Drive write restores Drive, Firestore and the local copy.
    @Test
    fun failedProfileSaveRestoresDriveFirestoreAndLocalAvatar() = withScope { scope ->
        val firebase = fakeFirebase()
        val drive = FakePersonalDrive()
        val cloud = auth(scope, firebase).apply { driveOverride = drive }
        val alice = cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val root = tempFolder.newFolder("profile-root")
        val oldAvatar = byteArrayOf(9, 8, 7, 6)
        drive.files["alice-avatar"] = oldAvatar
        val localAvatar = File(MediaStoragePaths.avatarsDirectory(root).apply { mkdirs() }, "alice.jpg")
            .apply { writeBytes(oldAvatar) }
        assertTrue(cloud.updateCachedUser(alice.copy(localAvatarPath = localAvatar.absolutePath)))
        val users = CloudUserRepository(cloud, root, scope = scope)
        val name = CloudSchema.UserAliasKey.NAME.rawValue

        firebase.profileMergeFailure = { _, fields ->
            if (fields[name] == "Alice Updated") IOException("Firestore unavailable") else null
        }
        assertTrue(users.updateProfile("Alice Updated", pngBytes()).isFailure)
        assertArrayEquals(oldAvatar, drive.files["alice-avatar"])
        assertArrayEquals(oldAvatar, localAvatar.readBytes())
        assertEquals("Alice", firebase.profiles.getValue("alice")[name])
        assertEquals("Alice", cloud.currentUserOrNull()?.displayName)

        // The account changes after the local avatar is written: every copy goes back.
        firebase.profileMergeFailure = null
        users.avatarFileWriter = { file, bytes ->
            MediaStoragePaths.writeAtomically(file, bytes)
            cloud.signOut()
        }
        val switched = users.updateProfile("Alice Updated", pngBytes(0xFF00AA00.toInt()))
        assertTrue(switched.exceptionOrNull() is CloudSyncError.AccountUnavailable)
        assertArrayEquals(oldAvatar, localAvatar.readBytes())
        assertArrayEquals(oldAvatar, drive.files["alice-avatar"])
        assertEquals("Alice", firebase.profiles.getValue("alice")[name])
        assertEquals("https://example.com/alice.jpg", firebase.profiles.getValue("alice")[CloudSchema.UserAliasKey.AVATAR.rawValue])
    }

    // C0296: a profile without a published avatar drops the stale private copy.
    @Test
    fun missingDriveAvatarClearsTheObsoleteLocalAvatar() = withScope { scope ->
        val firebase = fakeFirebase().apply { profiles["alice"]!!.remove(CloudSchema.UserAliasKey.AVATAR.rawValue) }
        val drive = FakePersonalDrive()
        val dataStore = createDataStore(scope)
        val cloud = auth(scope, firebase, dataStore).apply { driveOverride = drive }
        val alice = cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        assertNull(alice.avatarUrl)
        val root = tempFolder.newFolder("restore-root")
        val localAvatar = File(MediaStoragePaths.avatarsDirectory(root).apply { mkdirs() }, "alice.jpg")
            .apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(cloud.updateCachedUser(alice.copy(localAvatarPath = localAvatar.absolutePath)))
        val users = CloudUserRepository(cloud, root, scope = scope)

        users.restorePrivateAvatar("alice")

        assertFalse(localAvatar.exists())
        assertNull(cloud.currentUserOrNull()?.localAvatarPath)
        assertNull(dataStore.data.first()[stringPreferencesKey("current_user_local_avatar_path")])

        drive.files["alice-avatar"] = byteArrayOf(4, 5, 6)
        users.restorePrivateAvatar("alice")
        assertArrayEquals(byteArrayOf(4, 5, 6), localAvatar.readBytes())
        assertEquals(localAvatar.absolutePath, cloud.currentUserOrNull()?.localAvatarPath)
    }

    private suspend fun seedGroups(dataStore: DataStore<Preferences>, uid: String, groups: List<FlashGroup>) {
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("cached_groups.$uid")] =
                Json.encodeToString(ListSerializer(FlashGroup.serializer()), groups)
        }
    }

    // C0349: a stale local owner flag never deletes a group the server says belongs to someone else.
    @Test
    fun groupDeletionRequiresServerConfirmedOwnership() = withScope { scope ->
        val firebase = fakeFirebase()
        val drive = FakePersonalDrive()
        val dataStore = createDataStore(scope)
        val group = FlashGroup(
            id = "shared-group-1",
            name = "Weekend",
            ownerUid = "alice",
            isOwned = true,
            members = listOf(
                GroupMember("alice", "Alice", isOwner = true),
                GroupMember("bob", "Bob"),
            ),
        )
        seedGroups(dataStore, "alice", listOf(group))
        drive.files["alice-group-${group.id}"] = byteArrayOf(1)
        val cloud = auth(scope, firebase, dataStore).apply { driveOverride = drive }
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val groups = CloudGroupRepository(dataStore, tempFolder.newFolder("groups"), cloud, scope = scope)
        val lookups = mutableListOf<String>()
        groups.serverGroupOwnerLookup = { id ->
            lookups += id
            ServerGroupOwner("mallory")
        }

        val denied = groups.deleteGroup(group.id)
        assertTrue(
            "Expected PermissionDenied, got ${denied.exceptionOrNull()}",
            denied.exceptionOrNull() is CloudSyncError.PermissionDenied,
        )
        assertEquals(listOf(group.id), lookups)
        assertEquals(listOf(group.id), groups.groups.value.map { it.id })
        assertNotNull(drive.files["alice-group-${group.id}"])

        // Once the server record is gone the local copy can be removed.
        groups.serverGroupOwnerLookup = { null }
        assertTrue(groups.deleteGroup(group.id).isSuccess)
        assertTrue(groups.groups.value.isEmpty())
        assertNull(drive.files["alice-group-${group.id}"])
    }

    // C0252: a cached link whose invite was rotated or removed elsewhere is replaced, and the new
    // batch never deletes a missing or foreign invite (the rules deny that and fail the batch).
    @Test
    fun regeneratingAnInviteOnlyDeletesInvitesTheOwnerStillHolds() = withScope { scope ->
        val firebase = fakeFirebase()
        val drive = FakePersonalDrive()
        val dataStore = createDataStore(scope)
        val group = FlashGroup(
            id = "shared-group-1",
            name = "Weekend",
            ownerUid = "alice",
            isOwned = true,
            isReadOnly = false,
            hasActiveInvite = true,
            shareUrl = InviteLinkParser.buildInviteUrl("staleToken1"),
            members = listOf(GroupMember("alice", "Alice", isOwner = true)),
        )
        seedGroups(dataStore, "alice", listOf(group))
        val cloud = auth(scope, firebase, dataStore).apply { driveOverride = drive }
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val groups = CloudGroupRepository(
            dataStore,
            tempFolder.newFolder("groups"),
            cloud,
            scope = scope,
            clockMs = { nowMs },
        )

        // Server invites, with the invites delete rule: only an existing invite owned by the caller.
        val invites = ConcurrentHashMap<String, ServerInvite>()
        val deleted = CopyOnWriteArrayList<String>()
        groups.serverInviteLookup = { token -> invites[token] }
        groups.inviteIssuer = { issued, token, invalidate ->
            if (invalidate.any { invites[it]?.ownerUid != "alice" }) {
                throw CloudSyncError.PermissionDenied("invites delete denied: $invalidate")
            }
            invalidate.forEach { invites.remove(it); deleted += it }
            invites[token] = ServerInvite(
                revoked = false,
                groupId = issued.id,
                ownerUid = issued.ownerUid,
                createdAtEpochMs = nowMs,
                lifetimeMs = Constants.INVITE_LIFETIME_MS,
            )
        }
        fun tokenOf(url: String) = requireNotNull(InviteLinkParser.parseInviteToken(url))

        // The cached token's invite is gone: a new link is minted and nothing is deleted.
        val first = groups.ensureShareUrl(group.id)
        assertTrue("Expected a new link, got ${first.exceptionOrNull()}", first.isSuccess)
        val firstToken = tokenOf(first.getOrThrow())
        assertTrue(firstToken != "staleToken1")
        assertTrue(deleted.isEmpty())
        assertEquals(first.getOrThrow(), groups.groups.value.single().shareUrl)

        // A live link is reused as is.
        assertEquals(first.getOrThrow(), groups.ensureShareUrl(group.id).getOrThrow())

        // An expired invite this owner holds is superseded and deleted in the same batch.
        invites[firstToken] = invites.getValue(firstToken).copy(createdAtEpochMs = nowMs - Constants.INVITE_LIFETIME_MS)
        val second = groups.ensureShareUrl(group.id).getOrThrow()
        assertEquals(listOf(firstToken), deleted.toList())
        val secondToken = tokenOf(second)

        // Another device took the invite over: regenerate without touching the foreign invite.
        invites[secondToken] = invites.getValue(secondToken).copy(ownerUid = "mallory")
        val third = groups.ensureShareUrl(group.id)
        assertTrue("Expected a new link, got ${third.exceptionOrNull()}", third.isSuccess)
        assertEquals(listOf(firstToken), deleted.toList())
        assertNotNull(invites[secondToken])

        // Rotation after another device removed the current invite also succeeds.
        invites.remove(tokenOf(third.getOrThrow()))
        val rotated = groups.createInvite(group.id, rotate = true)
        assertTrue("Expected a rotated link, got ${rotated.exceptionOrNull()}", rotated.isSuccess)
        assertEquals(listOf(firstToken), deleted.toList())
        assertEquals(rotated.getOrThrow(), groups.groups.value.single().shareUrl)
    }

    // C0299 + G1_115: an unavailable shared-group inventory stops deletion before anything is removed.
    @Test
    fun accountDeletionFailsClosedWhenTheGroupInventoryIsUnavailable() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val firebase = fakeFirebase().apply { recentSignInMs = System.currentTimeMillis() }
        val keyStore = InMemorySecretKeyStore()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        keyStore.storeAgreementKeyPair(agreement)
        val container = FlashpaperCloudContainer(
            context = app,
            secretKeyStore = keyStore,
            clockMs = { nowMs },
            firebaseIdentityBackend = firebase,
        )
        try {
            container.authRepository.driveOverride = FakePersonalDrive()
            container.authRepository.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
            var sharedFetches = 0
            container.groupRepository.sharedGroupsFetcherOverride = {
                sharedFetches += 1
                throw FirebaseFirestoreException("Offline", FirebaseFirestoreException.Code.UNAVAILABLE)
            }
            val inbox = MediaStoragePaths.inboxDirectory(app.filesDir, "alice").apply { mkdirs() }
            val pending = File(inbox, "tap-1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            val result = container.deleteAccount()

            val error = result.exceptionOrNull()
            assertTrue("Expected UNAVAILABLE, got $error", error is FirebaseFirestoreException)
            assertEquals(FirebaseFirestoreException.Code.UNAVAILABLE, (error as FirebaseFirestoreException).code)
            assertEquals(1, sharedFetches)
            assertEquals(0, firebase.deleteCount.get())
            assertEquals("alice", container.authRepository.currentUidOrNull())
            assertTrue(pending.exists())
            assertEquals(agreement, keyStore.readAgreementKeyPair())
            inbox.deleteRecursively()
            Unit
        } finally {
            container.close()
        }
    }

    private class RemoteDeletionFixture(
        val container: FlashpaperCloudContainer,
        val firebase: FakeFirebaseIdentityBackend,
        val records: FakeAccountCloudRecords,
        val drive: FakePersonalDrive,
        val keyStore: InMemorySecretKeyStore,
        val agreement: com.joeblau.flashpaper.core.crypto.AgreementKeyPair,
    )

    /** A Firebase-backed container signed in as alice, with remote records on every surface. */
    private suspend fun remoteDeletionFixture(): RemoteDeletionFixture {
        val app = RuntimeEnvironment.getApplication()
        val firebase = fakeFirebase().apply { recentSignInMs = System.currentTimeMillis() }
        val keyStore = InMemorySecretKeyStore()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        keyStore.storeAgreementKeyPair(agreement)
        val container = FlashpaperCloudContainer(
            context = app,
            secretKeyStore = keyStore,
            clockMs = { nowMs },
            firebaseIdentityBackend = firebase,
        )
        val drive = FakePersonalDrive()
        val records = FakeAccountCloudRecords()
        container.authRepository.driveOverride = drive
        container.accountCloudRecords = records
        container.authRepository.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        container.groupRepository.sharedGroupsFetcherOverride = { emptyList() }

        records.userRecords += setOf("alice", "bob")
        records.devices += setOf("alice" to "phone", "alice" to "tablet", "bob" to "phone")
        records.publicMessages += mapOf("sent-1" to "alice", "received-1" to "alice", "bob-1" to "bob")
        drive.files["alice-pending-invites"] = byteArrayOf(1)
        drive.files["alice-keys-v1"] = byteArrayOf(2)
        drive.files["bob-pending-invites"] = byteArrayOf(3)
        drive.deliveryFiles["alice-delivery-1"] = byteArrayOf(4)
        drive.deliveryFiles["bob-delivery-1"] = byteArrayOf(5)
        return RemoteDeletionFixture(container, firebase, records, drive, keyStore, agreement)
    }

    // G1_115: Firestore records and Drive data are removed and re-read before Auth deletion, and
    // only this account's records are touched.
    @Test
    fun accountDeletionRemovesAndVerifiesRemoteRecordsBeforeAuthDeletion() = runBlocking {
        val fixture = remoteDeletionFixture()
        val deletes = CopyOnWriteArrayList<String>()
        fixture.records.onDelete = { kind ->
            assertEquals("Auth was deleted before $kind", 0, fixture.firebase.deleteCount.get())
            assertEquals("Keys were deleted before $kind", fixture.agreement, fixture.keyStore.readAgreementKeyPair())
            deletes += kind
        }
        try {
            val result = fixture.container.deleteAccount()

            assertTrue("Deletion failed: ${result.exceptionOrNull()?.stackTraceToString()}", result.isSuccess)
            assertEquals(listOf("device", "device", "publicMessage", "publicMessage", "user"), deletes)
            assertEquals(setOf("bob" to "phone"), fixture.records.devices.toSet())
            assertEquals(mapOf("bob-1" to "bob"), fixture.records.publicMessages.toMap())
            assertEquals(setOf("bob"), fixture.records.userRecords.toSet())
            assertEquals(setOf("bob-pending-invites"), fixture.drive.files.keys.toSet())
            assertEquals(setOf("bob-delivery-1"), fixture.drive.deliveryFiles.keys.toSet())
            assertEquals(1, fixture.firebase.deleteCount.get())
            assertNull(fixture.container.authRepository.currentUidOrNull())
            assertNull(fixture.keyStore.readAgreementKeyPair())
        } finally {
            fixture.container.close()
        }
    }

    /** A record that survives its delete stops deletion before keys and Auth are removed. */
    private fun assertRemainingRemoteRecordStopsDeletion(
        expectedMessage: String,
        arrange: (RemoteDeletionFixture) -> Unit,
    ) = runBlocking {
        val fixture = remoteDeletionFixture()
        try {
            arrange(fixture)

            val result = fixture.container.deleteAccount()

            val error = result.exceptionOrNull()
            assertTrue("Expected IllegalStateException, got $error", error is IllegalStateException)
            assertEquals(expectedMessage, error?.message)
            assertEquals(0, fixture.firebase.deleteCount.get())
            assertEquals("alice", fixture.container.authRepository.currentUidOrNull())
            assertEquals(fixture.agreement, fixture.keyStore.readAgreementKeyPair())
        } finally {
            fixture.container.close()
        }
    }

    // G1_115
    @Test
    fun accountDeletionStopsWhenDeviceRegistrationsRemain() =
        assertRemainingRemoteRecordStopsDeletion("Device registrations could not be removed.") {
            it.records.stuck = "device"
        }

    // G1_115
    @Test
    fun accountDeletionStopsWhenPublicMessagesRemain() =
        assertRemainingRemoteRecordStopsDeletion("Some public messages could not be removed.") {
            it.records.stuck = "publicMessage"
        }

    // G1_115
    @Test
    fun accountDeletionStopsWhenTheUserRecordRemains() =
        assertRemainingRemoteRecordStopsDeletion("The cloud profile could not be removed.") {
            it.records.stuck = "user"
        }

    // G1_115
    @Test
    fun accountDeletionStopsWhenPrivateDriveFilesRemain() =
        assertRemainingRemoteRecordStopsDeletion("Some private Drive files could not be removed.") {
            it.drive.undeletable += "alice-pending-invites"
        }

    // G1_115
    @Test
    fun accountDeletionStopsWhenDriveDeliveriesRemain() =
        assertRemainingRemoteRecordStopsDeletion("Some Drive deliveries could not be removed.") {
            it.drive.undeletable += "alice-delivery-1"
        }

    // G1_115: the deletion checks above are only meaningful if the store reads past the cache.
    @Test
    fun accountCloudRecordStoreReadsOnlyFromTheServer() {
        val text = File("src/main/kotlin/com/joeblau/flashpaper/core/cloud/AccountCloudRecordStore.kt").readText()
        val reads = Regex("""\.get\(([^)]*)\)""").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(5, reads.size)
        assertEquals(reads.map { "Source.SERVER" }, reads)
    }

    // G1_116: deletion clears Coil's memory and disk caches, which can hold account images.
    @Test
    fun accountDeletionClearsImageCaches() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val diskDir = tempFolder.newFolder("image-cache")
        val loader = ImageLoader.Builder(app)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(4L * 1024 * 1024).build() }
            .diskCache { DiskCache.Builder().directory(diskDir.absolutePath.toPath()).build() }
            .build()
        SingletonImageLoader.setUnsafe(loader)
        val container = FlashpaperCloudContainer(context = app, secretKeyStore = InMemorySecretKeyStore())
        try {
            container.authRepository.signInDemoOffline("Alice").getOrThrow()
            val memory = requireNotNull(loader.memoryCache)
            val key = MemoryCache.Key("https://example.com/avatar.jpg")
            memory[key] = MemoryCache.Value(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).asImage())
            val disk = requireNotNull(loader.diskCache)
            val editor = requireNotNull(disk.openEditor("avatar"))
            disk.fileSystem.write(editor.data) { writeUtf8("synthetic image") }
            disk.fileSystem.write(editor.metadata) { writeUtf8("{}") }
            editor.commit()
            assertNotNull(memory[key])
            assertNotNull(disk.openSnapshot("avatar")?.also { it.close() })

            val result = container.deleteAccount()

            assertTrue("Deletion failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertNull(memory[key])
            assertEquals(0, memory.size)
            assertNull(disk.openSnapshot("avatar"))
        } finally {
            container.close()
            SingletonImageLoader.reset()
        }
    }

    // C0347: leaving an account cancels peer media waiters that belong to it.
    @Test
    fun signOutCancelsPeerMediaBackgroundWaiters() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val authState = MutableStateFlow<AuthState>(
            AuthState.SignedIn(FlashUser("alice", "Alice"), needsProfileSetup = false),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val peer = PeerPush(
                authState = authState,
                context = app,
                keyStore = InMemorySecretKeyStore(),
                notifications = NotificationHelper(app),
                scope = scope,
                ownedGroup = { null },
                onInbox = {},
                uid = { (authState.value as? AuthState.SignedIn)?.user?.uid },
            )
            val waiter = requireNotNull(peer.media.installBackgroundWaiter("route-alice", "media-1"))
            delay(50)
            assertTrue(waiter.isActive)

            authState.value = AuthState.SignedOut

            withTimeout(5_000) { while (!waiter.isCancelled) delay(10) }
            assertTrue(waiter.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    // C0362: a Drive consent result for an account that is no longer signed in is discarded.
    @Test
    fun driveConsentResultsApplyOnlyToTheInitiatingAccount() {
        val finished = mutableListOf<String>()
        val finish: (String) -> Unit = { finished += it }
        assertNull(DriveAccess.consentResult("alice", "bob", approved = true, finish = finish))
        assertNull(DriveAccess.consentResult("alice", null, approved = true, finish = finish))
        assertNull(DriveAccess.consentResult(null, "alice", approved = true, finish = finish))
        assertTrue(finished.isEmpty())
        assertEquals(false, DriveAccess.consentResult("alice", "alice", approved = false, finish = finish))
        assertTrue(finished.isEmpty())
        assertEquals(true, DriveAccess.consentResult("alice", "alice", approved = true, finish = finish))
        assertEquals(listOf("alice"), finished)
        assertEquals(false, DriveAccess.consentResult("alice", "alice", approved = true) { error("Scope missing") })
    }

    // C0288: the upload-side compressor rejects unreadable input and empty encoder output.
    @Test
    fun profileAvatarCompressionRejectsUndecodableInputAndEmptyOutput() {
        assertNull(AvatarImageProcessor.compressProfileAvatar(byteArrayOf(1, 2, 3)))
        assertNull(AvatarImageProcessor.compressProfileAvatar(ByteArray(0)))
        val jpeg = requireNotNull(AvatarImageProcessor.compressProfileAvatar(pngBytes()))
        assertTrue(jpeg.isNotEmpty() && jpeg.size <= AvatarImageProcessor.APPLE_EXIF_SAFE_AVATAR_MAX_BYTES)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
        assertEquals(AvatarImageProcessor.AVATAR_SIDE_PX, decoded.width)
        assertEquals(AvatarImageProcessor.AVATAR_SIDE_PX, decoded.height)

        assertNull(AvatarImageProcessor.firstAvatarJpegWithinBudget { ByteArray(0) })
        assertNull(AvatarImageProcessor.firstAvatarJpegWithinBudget { null })
        val qualities = mutableListOf<Int>()
        val chosen = AvatarImageProcessor.firstAvatarJpegWithinBudget { quality ->
            qualities += quality
            when (qualities.size) {
                1 -> ByteArray(0)
                2 -> ByteArray(AvatarImageProcessor.APPLE_EXIF_SAFE_AVATAR_MAX_BYTES + 1)
                else -> ByteArray(10)
            }
        }
        assertEquals(10, chosen?.size)
        assertEquals(3, qualities.size)
    }

    // G1_110: work started for one account that finishes after another signs in leaves the new account alone.
    @Test
    fun lateGroupFetchAfterAccountSwitchLeavesTheNewAccountUntouched() = withScope { scope ->
        val firebase = fakeFirebase()
        val drive = FakePersonalDrive()
        val dataStore = createDataStore(scope)
        val bobGroup = FlashGroup(id = "bob-group-1", name = "Bob's", ownerUid = "bob", isOwned = true)
        seedGroups(dataStore, "bob", listOf(bobGroup))
        val cloud = auth(scope, firebase, dataStore).apply { driveOverride = drive }
        cloud.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
        val groups = CloudGroupRepository(dataStore, tempFolder.newFolder("late-groups"), cloud, scope = scope)
        groups.sharedGroupsFetcherOverride = { emptyList() }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        drive.groupIndexGate = { uid ->
            if (uid == "alice") {
                entered.complete(Unit)
                release.await()
            }
        }

        val aliceFetch = async(Dispatchers.IO) { groups.fetchAllGroups() }
        withTimeout(5_000) { entered.await() }
        cloud.signInWithGoogle("bob-token", "Bob", null, null).getOrThrow()
        withTimeout(5_000) { groups.groups.first { it.map(FlashGroup::id) == listOf(bobGroup.id) } }
        release.complete(Unit)

        assertTrue(aliceFetch.await().isFailure)
        assertEquals(listOf(bobGroup.id), groups.groups.value.map { it.id })
        val prefs = dataStore.data.first()
        assertNull(prefs[stringPreferencesKey("cached_groups.alice")])
        assertTrue(prefs[stringPreferencesKey("cached_groups.bob")]!!.contains(bobGroup.id))
    }

    @Test
    fun lateInboxLoadAndUploadAfterAccountSwitchLeaveTheNewAccountUntouched() = withScope { scope ->
        val cloud = auth(scope, firebase = null)
        val alice = cloud.signInWithGoogle("alice-local", "Alice", "alice@example.com", null).getOrThrow()
        val root = tempFolder.newFolder("late-messages")
        val pkiBackend = InMemoryRemotePkiStoreBackend()
        val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { alice.uid }, remoteBackendOverride = pkiBackend)
        alicePki.ensureKeysBootstrapped().getOrThrow()
        val bobUid = "local-bob_example.com"
        CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = pkiBackend)
            .ensureKeysBootstrapped().getOrThrow()
        val delegate = InMemoryMessageStoreBackend()
        val refreshing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var uploads = 0
        val backend = object : RemoteMessageStoreBackend by delegate {
            override suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> {
                refreshing.complete(Unit)
                release.await()
                return setOf(bobUid)
            }

            override suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>) {
                uploads += 1
                delegate.uploadEncryptedMessages(messages)
            }

            override suspend fun uploadVideoEnvelope(record: RemoteVideoEnvelopeRecord, ciphertext: ByteArray) {
                uploads += 1
                delegate.uploadVideoEnvelope(record, ciphertext)
            }
        }
        val group = FlashGroup(
            id = "late-group-1",
            name = "Friends",
            ownerUid = alice.uid,
            isOwned = true,
            members = listOf(GroupMember(alice.uid, "Alice", isOwner = true), GroupMember(bobUid, "Bob")),
        )
        val messages = CloudMessageRepository(
            dataStore = createDataStore(scope),
            rootDir = root,
            authRepository = cloud,
            pkiRepository = alicePki,
            groupsProvider = { listOf(group) },
            remoteBackendOverride = backend,
            scope = scope,
        )
        val photo = File(root, "capture.jpg").apply {
            val image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        }
        val aliceInbox = MediaStoragePaths.inboxDirectory(root, alice.uid).apply { mkdirs() }
        File(aliceInbox, "20260101-000000-${UUID.randomUUID()}.jpg").writeBytes(photo.readBytes())
        assertEquals(1, messages.loadLocalInbox(alice.uid).size)

        val upload = async(Dispatchers.IO) {
            messages.sendMedia(photo, CaptureMediaType.PHOTO, group, PlaybackMetadata(senderName = "Alice"))
        }
        withTimeout(5_000) { refreshing.await() }
        val bob = cloud.signInWithGoogle("bob-local", "Bob", "bob@example.com", null).getOrThrow()
        assertEquals(bobUid, bob.uid)
        release.complete(Unit)

        assertTrue(upload.await().exceptionOrNull() is CloudSyncError.AccountUnavailable)
        assertEquals(0, uploads)
        assertTrue(delegate.allMessageIds().isEmpty())
        assertTrue(MediaStoragePaths.outboxDirectory(root, bobUid).listFiles().orEmpty().isEmpty())

        // A late local inbox load for the previous account never publishes its taps to the new one.
        messages.loadLocalInbox(alice.uid)
        assertTrue(messages.inboxTaps.value.none { it.filePath.startsWith(aliceInbox.absolutePath) })
    }
}
