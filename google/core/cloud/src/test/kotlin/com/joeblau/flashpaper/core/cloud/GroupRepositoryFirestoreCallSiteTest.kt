package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * Drives the [CloudGroupRepository] call sites (not just the [GroupFirestoreWrites] helpers) and records
 * the exact Firestore batches they commit (#79).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroupRepositoryFirestoreCallSiteTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val token = "invite_token_ABCDEFGH"

    private class Harness(
        val groups: CloudGroupRepository,
        val drive: FakePersonalDrive,
        val batches: MutableList<List<GroupWrite>>,
    )

    private fun withRepository(seed: FlashGroup, block: suspend (Harness) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb") },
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
            val drive = FakePersonalDrive().apply { files["alice-group-${seed.id}"] = byteArrayOf(1) }
            val auth = GoogleAuthRepository(dataStore = dataStore, scope = scope, firebaseIdentityBackend = firebase)
                .apply { driveOverride = drive }
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
            val batches = CopyOnWriteArrayList<List<GroupWrite>>()
            val groups = CloudGroupRepository(dataStore, tempFolder.newFolder(), auth, scope = scope).apply {
                groupBatchCommitter = { writes -> batches += writes }
                ownerDriveEmailLookup = { "alice@example.com" }
                serverGroupOwnerLookup = { ServerGroupOwner("alice", 0L) }
            }
            block(Harness(groups, drive, batches))
        } finally {
            scope.cancel()
        }
    }

    // G1_009: a rename or icon edit through updateGroup commits only groups/{id}, never invites/*.
    @Test
    fun updateGroupNeverRewritesTheInvitation() {
        val shared = FlashGroup(
            id = "shared-group-1",
            name = "Weekend",
            ownerUid = "alice",
            isOwned = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true), GroupMember("bob", "Bob")),
            shareUrl = "https://flashpaper.joeblau.com/invite/$token",
        )
        withRepository(shared) { h ->
            val updated = h.groups.updateGroup(shared.id, "Renamed", shared.iconSpec, null).getOrThrow()
            assertEquals("Renamed", updated.name)

            val batch = h.batches.single()
            assertEquals(listOf("groups/${shared.id}"), batch.map { it.path })
            assertTrue("Every write must stay off invites/*: $batch", batch.none { it.path.startsWith("invites/") })
            val groupWrite = batch.single() as GroupWrite.Update
            assertEquals("Renamed", groupWrite.data[CloudSchema.GroupKey.NAME.rawValue])
            val allowedMetadataKeys = setOf(
                "name",
                "avatar",
                "iconSpecJson",
                "isReadOnly",
                "publicPermission",
                "ownerDriveEmail",
                "updatedAtEpochMs",
                "hasActiveInvite",
            )
            assertTrue(
                "Metadata update keys must stay within firestore.rules allowlist: ${groupWrite.data.keys}",
                groupWrite.data.keys.all { it in allowedMetadataKeys },
            )
            for (key in listOf("id", "creator", "ownerUid", "createdAtEpochMs", "members", "memberUids", "userCount", "shareUrl", "activeInviteToken", "inviteToken", "expiresAtEpochMs", "createdAt")) {
                assertFalse("The group edit must not carry non-metadata field $key.", key in groupWrite.data)
            }
        }
    }

    // C0032: after the owner removes the last joined member, the share link is cleared but groups/{id}
    // remains. Deleting the group must still delete that document so onGroupDeleted cleans up.
    @Test
    fun deletingAGroupEmptiedByMemberRemovalStillDeletesTheServerRecord() {
        val emptied = FlashGroup(
            id = "shared-group-2",
            name = "Weekend",
            ownerUid = "alice",
            isOwned = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true)),
            shareUrl = null,
        )
        withRepository(emptied) { h ->
            val lookups = CopyOnWriteArrayList<String>()
            h.groups.serverGroupOwnerLookup = { id ->
                lookups += id
                ServerGroupOwner("alice")
            }

            h.groups.deleteGroup(emptied.id).getOrThrow()

            assertEquals(listOf(emptied.id), lookups)
            assertEquals(
                listOf(
                    listOf<GroupWrite>(
                        GroupWrite.Set(
                            path = "deletedGroups/${emptied.id}",
                            data = mapOf("groupId" to emptied.id, "ownerUid" to "alice"),
                            merge = false,
                        ),
                        GroupWrite.Delete("groups/${emptied.id}"),
                    ),
                ),
                h.batches.toList(),
            )
            assertTrue(h.groups.groups.value.isEmpty())
            assertNull(h.drive.files["alice-group-${emptied.id}"])
        }
    }

    // A never-published group has no server record, and the rules deny reads of a missing group, so a
    // denied lookup for an unshared local group means there is nothing on the server to delete.
    @Test
    fun deletingANeverPublishedGroupTreatsADeniedLookupAsNoServerRecord() {
        val local = FlashGroup(
            id = "private-group-3",
            name = "Solo",
            ownerUid = "alice",
            isOwned = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true)),
        )
        withRepository(local) { h ->
            h.groups.serverGroupOwnerLookup = {
                throw FirebaseFirestoreException("Missing", FirebaseFirestoreException.Code.PERMISSION_DENIED)
            }

            h.groups.deleteGroup(local.id).getOrThrow()

            assertTrue(h.batches.isEmpty())
            assertTrue(h.groups.groups.value.isEmpty())
        }
    }

    // A denied lookup for a group the local copy says is shared is not proof the record is gone.
    @Test
    fun aDeniedLookupForASharedGroupStopsDeletion() {
        val shared = FlashGroup(
            id = "shared-group-4",
            name = "Weekend",
            ownerUid = "alice",
            isOwned = true,
            members = listOf(GroupMember("alice", "Alice", isOwner = true), GroupMember("bob", "Bob")),
        )
        withRepository(shared) { h ->
            h.groups.serverGroupOwnerLookup = {
                throw FirebaseFirestoreException("Denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
            }

            assertTrue(h.groups.deleteGroup(shared.id).isFailure)
            assertTrue(h.batches.isEmpty())
            assertEquals(listOf(shared.id), h.groups.groups.value.map { it.id })
        }
    }
}
