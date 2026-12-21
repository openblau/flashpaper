package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.groupIconCacheKey
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pack 6 Cloud invariants covering:
 * - F031: CloudGroupRepository.deleteGroup / leaveGroup / removeMember execute non-cancellably so
 *   UI scope cancellation after Firestore commit never tears Drive/local/PeerPush cleanup in half.
 * - F154: DataStoreAppPreferencesRepository.readGlobalSensorPausesForAccount returns each account's
 *   hydrated snapshot cleanly without waiting on background authState collection.
 * - F214: CloudGroupRepository.updateGroup strictly advances updatedAtEpochMs when replacing custom
 *   icon bytes so groupIconCacheKey invalidates Coil cache even under a fixed clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack6CloudGroupInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "pack6_${UUID.randomUUID()}.preferences_pb") },
        )

    // F031: Cancelling caller coroutine mid-deleteGroup still completes Firestore tombstone batch,
    // Drive removal, local cache cleanup, and onGroupDeleted (PeerPush) cleanup.
    @Test
    fun f031_deleteGroupCompletesDriveLocalAndPeerPushCleanupWhenCallerCancels() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val seed = FlashGroup(
                id = "group-f031",
                name = "Weekend Crew",
                ownerUid = "alice",
                isOwned = true,
                members = listOf(
                    GroupMember("alice", "Alice", isOwner = true, isAccepted = true),
                    GroupMember("bob", "Bob", isOwner = false, isAccepted = true),
                ),
                hasCloudDocument = true,
            )
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("cached_groups.alice")] =
                    Json.encodeToString(ListSerializer(FlashGroup.serializer()), listOf(seed))
            }
            val firebase = FakeFirebaseIdentityBackend().apply {
                accounts["alice-token"] = FirebaseIdentity("alice", "alice@example.com")
                profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
                recentSignInMs = System.currentTimeMillis()
            }
            val drive = FakePersonalDrive().apply {
                files["alice-group-${seed.id}"] = byteArrayOf(1, 2, 3)
            }
            val auth = GoogleAuthRepository(
                dataStore = dataStore,
                scope = scope,
                firebaseIdentityBackend = firebase,
            ).apply {
                driveOverride = drive
            }
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()

            val batchStarted = CompletableDeferred<Unit>()
            val batchGate = CompletableDeferred<Unit>()
            val recordedWrites = CopyOnWriteArrayList<GroupWrite>()
            val deletedEvents = CopyOnWriteArrayList<Pair<String, String>>()

            val repo = CloudGroupRepository(
                dataStore = dataStore,
                rootDir = tempFolder.newFolder("files_f031"),
                authRepository = auth,
                onGroupDeleted = { uid, groupId -> deletedEvents += uid to groupId },
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            ).apply {
                serverGroupOwnerLookup = { ServerGroupOwner(ownerUid = "alice", inviteEpoch = 0L) }
                serverInviteLookup = { null }
                groupBatchCommitter = { writes ->
                    recordedWrites += writes
                    batchStarted.complete(Unit)
                    batchGate.await()
                }
            }

            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val deleteJob = callerScope.launch {
                repo.deleteGroup(seed.id)
            }
            batchStarted.await()

            // Cancel the UI caller scope mid-flight (mirroring CameraMenuSheet swipe-away).
            callerScope.cancel()
            batchGate.complete(Unit)
            deleteJob.join()

            assertTrue(
                "Batch must atomically write deletedGroups tombstone and delete groups/{id}",
                recordedWrites.any { it is GroupWrite.Set && it.path == "deletedGroups/${seed.id}" } &&
                    recordedWrites.any { it is GroupWrite.Delete && it.path == "groups/${seed.id}" },
            )
            assertFalse(
                "Google Drive backup group-${seed.id} must be removed despite caller cancellation",
                drive.files.containsKey("alice-group-${seed.id}"),
            )
            assertTrue(
                "Local group cache must be cleaned up despite caller cancellation",
                repo.groups.value.none { it.id == seed.id },
            )
            assertTrue(
                "onGroupDeleted (PeerPush cleanup) must run despite caller cancellation",
                ("alice" to seed.id) in deletedEvents,
            )
        } finally {
            scope.cancel()
        }
    }

    // F031: removeMember also completes Drive + local cache update non-cancellably when caller cancels mid-flight.
    @Test
    fun f031_removeMemberCompletesWhenCallerCancelsMidFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val seed = FlashGroup(
                id = "group-remove-f031",
                name = "Team",
                ownerUid = "alice",
                isOwned = true,
                members = listOf(
                    GroupMember("alice", "Alice", isOwner = true, isAccepted = true),
                    GroupMember("bob", "Bob", isOwner = false, isAccepted = true),
                ),
                hasCloudDocument = true,
            )
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("cached_groups.alice")] =
                    Json.encodeToString(ListSerializer(FlashGroup.serializer()), listOf(seed))
            }
            val firebase = FakeFirebaseIdentityBackend().apply {
                accounts["alice-token"] = FirebaseIdentity("alice", "alice@example.com")
                profiles["alice"] = mutableMapOf(CloudSchema.UserAliasKey.NAME.rawValue to "Alice")
                recentSignInMs = System.currentTimeMillis()
            }
            val drive = FakePersonalDrive()
            val auth = GoogleAuthRepository(
                dataStore = dataStore,
                scope = scope,
                firebaseIdentityBackend = firebase,
            ).apply {
                driveOverride = drive
            }
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()

            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val repo = CloudGroupRepository(
                dataStore = dataStore,
                rootDir = tempFolder.newFolder("files_f031_remove"),
                authRepository = auth,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            ).apply {
                sharedMembershipRemover = { _, _, memberUid, _ ->
                    started.complete(Unit)
                    gate.await()
                    seed.members.filterNot { it.uid == memberUid }
                }
            }

            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val job = callerScope.launch {
                repo.removeMember(seed.id, "bob")
            }
            started.await()
            callerScope.cancel()
            gate.complete(Unit)
            job.join()

            val updated = repo.groups.value.first { it.id == seed.id }
            assertTrue(
                "Removed member must be pruned from local cache despite caller cancellation",
                updated.members.none { it.uid == "bob" },
            )
            assertTrue(
                "Updated Drive backup must be saved despite caller cancellation",
                drive.files.containsKey("alice-group-${seed.id}"),
            )
        } finally {
            scope.cancel()
        }
    }

    // F214: Replacing a group's custom icon strictly bumps updatedAtEpochMs even with a constant clock.
    @Test
    fun f214_updateGroupWithNewIconStrictlyAdvancesCacheKeyEvenUnderConstantClock() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(dataStore = createDataStore(scope), scope = scope)
            auth.signInDemoOffline("Alice").getOrThrow()
            val fixedClock = { 1_700_000_000_000L }
            val repo = CloudGroupRepository(
                dataStore = createDataStore(scope),
                rootDir = tempFolder.newFolder("files_f214"),
                authRepository = auth,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                clockMs = fixedClock,
            )

            val created = repo.createGroup(
                name = "Crew",
                iconSpec = GroupIconSpec(GroupIconMark.CustomPhoto, GroupIconTint.BLUE),
                iconPngBytes = byteArrayOf(1, 2, 3, 4),
            ).getOrThrow()

            val updated = repo.updateGroup(
                groupId = created.id,
                name = "Crew",
                iconSpec = GroupIconSpec(GroupIconMark.CustomPhoto, GroupIconTint.BLUE),
                iconPngBytes = byteArrayOf(5, 6, 7, 8),
            ).getOrThrow()

            assertEquals(created.iconUrl, updated.iconUrl)
            assertTrue(
                "updatedAtEpochMs must strictly advance when custom photo bytes change",
                updated.updatedAtEpochMs > created.updatedAtEpochMs,
            )
            assertNotEquals(groupIconCacheKey(created), groupIconCacheKey(updated))
        } finally {
            scope.cancel()
        }
    }

    // F154: DataStoreAppPreferencesRepository.readGlobalSensorPausesForAccount returns exact per-account state.
    @Test
    fun f154_readGlobalSensorPausesForAccountIsolatesAccountsWithoutRace() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sensorStore = GroupCapturePreferencesStore(createDataStore(scope))
            sensorStore.setGlobalSharing("account-a", SensorSetting.LOCATION, enabled = true)
            sensorStore.setGlobalSharing("account-a", SensorSetting.MOTION, enabled = false)
            sensorStore.setGlobalSharing("account-a", SensorSetting.WEATHER, enabled = true)

            val authState = MutableStateFlow<AuthState>(
                AuthState.SignedIn(FlashUser(uid = "account-a", displayName = "Alice"), needsProfileSetup = false),
            )
            val prefs = DataStoreAppPreferencesRepository(
                dataStore = createDataStore(scope),
                sensorPreferencesStore = sensorStore,
                scope = scope,
                authState = authState,
            )

            val pausesA = prefs.readGlobalSensorPausesForAccount("account-a")
            assertTrue(pausesA.hasLocationConsent)
            assertTrue(pausesA.motionPaused)
            assertTrue(pausesA.hasWeatherConsent)

            // Switch immediately to Account B without waiting for background IO collection.
            authState.value = AuthState.SignedIn(
                FlashUser(uid = "account-b", displayName = "Bob"),
                needsProfileSetup = false,
            )
            val pausesB = prefs.readGlobalSensorPausesForAccount("account-b")
            assertEquals(GlobalSensorPauses(), pausesB)
            assertFalse(pausesB.hasWeatherConsent)
            assertFalse(pausesB.weatherPaused)

            // Signed-out read returns clean defaults.
            authState.value = AuthState.SignedOut
            assertEquals(GlobalSensorPauses(), prefs.readGlobalSensorPausesForAccount(null))
        } finally {
            scope.cancel()
        }
    }
}
