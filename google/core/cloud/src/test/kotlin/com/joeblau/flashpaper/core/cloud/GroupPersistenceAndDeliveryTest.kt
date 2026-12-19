package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.firebase.firestore.FirebaseFirestoreException
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.IOException
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroupPersistenceAndDeliveryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun ownedGroup(
        id: String = "group-1",
        owner: String = "owner",
        name: String = "Friends",
    ) = FlashGroup(
        id = id,
        name = name,
        ownerUid = owner,
        isOwned = true,
        members = listOf(
            GroupMember(owner, "Owner", isOwner = true, isAccepted = true),
            GroupMember("member", "Member", isAccepted = true),
        ),
        createdAtEpochMs = 10L,
        updatedAtEpochMs = 20L,
    )

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "${UUID.randomUUID()}.preferences_pb") },
        )

    @Test
    fun storedGroupSnapshotsValidateMemberShapesAndIdentities() {
        val decoded = GroupSnapshotDecoder.decode(
            id = "group-1",
            currentUid = "owner",
            fields = mapOf(
                "ownerUid" to "owner",
                "name" to "Friends",
                "members" to listOf(
                    "not-a-member",
                    mapOf("uid" to "", "displayName" to "Blank"),
                    mapOf("uid" to "bad/slash", "displayName" to "Bad"),
                    mapOf("uid" to "member", "displayName" to "Valid", "isOwner" to true),
                ),
            ),
        )

        assertEquals(listOf("member"), decoded?.members?.map { it.uid })
        assertFalse(decoded?.members?.single()?.isOwner ?: true)
        assertNull(GroupSnapshotDecoder.decode("bad/slash", emptyMap(), "owner"))

        val cached = ownedGroup().copy(
            isOwned = false,
            members = ownedGroup().members + GroupMember("", "Invalid"),
        )
        val restored = CloudGroupRepository.decodePersistedGroups(
            json.encodeToString(ListSerializer(FlashGroup.serializer()), listOf(cached)),
            currentUid = "owner",
        ).single()
        assertTrue(restored.isOwned)
        assertEquals(listOf("owner", "member"), restored.members.map { it.uid })
    }

    @Test
    fun privateGroupArchivesEnforceSizeIdentityAndMemberConstraints() {
        val valid = ownedGroup().copy(iconUrl = "file:///private/icon.png")
        val archive = PrivateGroupFile.encode(valid, byteArrayOf(1, 3, 7))
        assertNull(PrivateGroupFile.decode("owner", archive).group.iconUrl)
        assertTrue(runCatching { PrivateGroupFile.decode("other", archive) }.isFailure)
        assertTrue(runCatching {
            PrivateGroupFile.decode("owner", ByteArray(PrivateGroupFile.MAX_ARCHIVE_BYTES + 1))
        }.isFailure)
        assertTrue(runCatching {
            PrivateGroupFile.encode(ownedGroup(name = "x".repeat(121)), null)
        }.isFailure)
        assertTrue(runCatching {
            PrivateGroupFile.encode(ownedGroup(id = "g".repeat(129)), null)
        }.isFailure)
        assertTrue(runCatching {
            PrivateGroupFile.encode(valid, ByteArray(PrivateGroupFile.MAX_ICON_BYTES + 1))
        }.isFailure)

        val invalidMember = PrivateGroupFile(
            ownedGroup().copy(members = listOf(GroupMember("", "Invalid"))),
        )
        val invalidBytes = json.encodeToString(PrivateGroupFile.serializer(), invalidMember).encodeToByteArray()
        assertTrue(runCatching { PrivateGroupFile.decode("owner", invalidBytes) }.isFailure)

        val oversizedIcon = PrivateGroupFile(
            ownedGroup().copy(iconUrl = null),
            Base64.getEncoder().encodeToString(ByteArray(PrivateGroupFile.MAX_ICON_BYTES + 1)),
        )
        val oversizedBytes = json.encodeToString(PrivateGroupFile.serializer(), oversizedIcon).encodeToByteArray()
        assertTrue(oversizedBytes.size <= PrivateGroupFile.MAX_ARCHIVE_BYTES)
        assertTrue(runCatching { PrivateGroupFile.decode("owner", oversizedBytes) }.isFailure)

        val injectedPath = PrivateGroupFile(ownedGroup().copy(iconUrl = "file:///injected"))
        val injectedBytes = json.encodeToString(PrivateGroupFile.serializer(), injectedPath).encodeToByteArray()
        assertTrue(runCatching { PrivateGroupFile.decode("owner", injectedBytes) }.isFailure)
    }

    @Test
    fun refreshReconcilesCloudMembershipMetadataAndDriveMarkers() {
        val invite = InviteLinkParser.buildInviteUrl("InviteToken123")
        val personal = ownedGroup().copy(
            name = "Drive name",
            iconUrl = "file:///local/icon.png",
            shareUrl = invite,
            createdAtEpochMs = 5L,
        )
        val cloud = ownedGroup().copy(
            name = "Cloud name",
            iconUrl = "https://example.invalid/icon.png",
            shareUrl = null,
            createdAtEpochMs = 0L,
            updatedAtEpochMs = 30L,
        )
        val joined = FlashGroup(
            id = "joined-group",
            name = "Joined",
            ownerUid = "other-owner",
            isOwned = false,
            members = listOf(GroupMember("owner", "Owner", isAccepted = true)),
        )
        val staleShared = ownedGroup(id = "stale-shared", name = "Stale").copy(shareUrl = invite)
        val private = ownedGroup(id = "private", name = "Private").copy(
            members = emptyList(),
            shareUrl = null,
        )

        val result = reconcilePersonalGroups(
            personalGroups = listOf(personal, staleShared, private),
            cloudGroups = listOf(cloud, joined),
            joinedMarkerIds = setOf("obsolete-group"),
            currentUid = "owner",
            authoritativeCloudMembership = true,
        )

        val merged = result.groups.single { it.id == cloud.id }
        assertEquals("Cloud name", merged.name)
        assertEquals("file:///local/icon.png", merged.iconUrl)
        assertEquals(invite, merged.shareUrl)
        assertEquals(5L, merged.createdAtEpochMs)
        assertEquals(cloud.members, merged.members)
        assertEquals(setOf("joined-group"), result.joinedMarkersToAdd)
        assertEquals(setOf("obsolete-group"), result.joinedMarkersToRemove)
        assertEquals(listOf("stale-shared"), result.personalGroupsToSave.map { it.id })
        val sanitized = result.groups.single { it.id == "stale-shared" }
        assertNull(sanitized.shareUrl)
        assertEquals(listOf("owner"), sanitized.members.map { it.uid })
        assertTrue(result.groups.any { it.id == "private" })
        assertFalse(result.groups.any { it.id == "obsolete-group" })

        val fallback = reconcilePersonalGroups(
            personalGroups = listOf(staleShared),
            cloudGroups = emptyList(),
            joinedMarkerIds = setOf("obsolete-group"),
            currentUid = "owner",
            authoritativeCloudMembership = false,
        )
        assertEquals(invite, fallback.groups.single().shareUrl)
        assertTrue(fallback.personalGroupsToSave.isEmpty())
        assertTrue(fallback.joinedMarkersToAdd.isEmpty())
        assertTrue(fallback.joinedMarkersToRemove.isEmpty())
    }

    @Test
    fun perAccountLocksSerializeOnlyTheSameAccount() = runBlocking {
        val locks = PerAccountGroupLocks()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = async {
            locks.withLock("one") {
                events += "first-start"
                started.complete(Unit)
                release.await()
                events += "first-end"
            }
        }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("one") { events += "second" }
        }
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            locks.withLock("two") { events += "other" }
        }
        withTimeout(1_000) { other.await() }
        assertEquals(listOf("first-start", "other"), events)
        release.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("first-start", "other", "first-end", "second"), events)
    }

    @Test
    fun createGroupHydratesBeforeMutationAndBoundsCustomImages() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = createDataStore(scope)
            val auth = GoogleAuthRepository(dataStore = dataStore, scope = scope)
            val user = auth.signInDemoOffline("Owner").getOrThrow()
            val existing = ownedGroup(owner = user.uid)
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("cached_groups.${user.uid}")] = json.encodeToString(
                    ListSerializer(FlashGroup.serializer()),
                    listOf(existing),
                )
            }
            val repository = CloudGroupRepository(
                dataStore = dataStore,
                rootDir = tempFolder.newFolder("groups"),
                authRepository = auth,
                scope = CoroutineScope(SupervisorJob()).apply { cancel() },
            )

            val created = repository.createGroup("New group", GroupIconSpec(), byteArrayOf(1)).getOrThrow()
            assertEquals(setOf(existing.id, created.id), repository.groups.value.map { it.id }.toSet())
            assertEquals(
                setOf(existing.id, created.id),
                repository.fetchAllGroups().getOrThrow().map { it.id }.toSet(),
            )

            val oversized = repository.createGroup(
                "Too large",
                GroupIconSpec(),
                ByteArray(PrivateGroupFile.MAX_ICON_BYTES + 1),
            )
            assertTrue(oversized.exceptionOrNull() is CloudSyncError.ValidationError)
            assertEquals(setOf(existing.id, created.id), repository.groups.value.map { it.id }.toSet())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cachedInviteChecksFreshnessAndAllowedRole() {
        assertTrue(
            InviteFreshness.isUsable(
                exists = true,
                revoked = false,
                groupId = "group-1",
                ownerUid = "owner",
                expiresAtEpochMs = 2_000L,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = 1_000L,
            ),
        )
        assertFalse(
            InviteFreshness.isUsable(
                exists = true,
                revoked = true,
                groupId = "group-1",
                ownerUid = "owner",
                expiresAtEpochMs = 2_000L,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = 1_000L,
            ),
        )
        assertFalse(
            InviteFreshness.isUsable(
                exists = true,
                revoked = false,
                groupId = "group-1",
                ownerUid = "owner",
                expiresAtEpochMs = 1_000L,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = 1_000L,
            ),
        )
        assertFalse(
            InviteFreshness.isUsable(
                exists = true,
                revoked = false,
                groupId = "other-group",
                ownerUid = "owner",
                expiresAtEpochMs = null,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = 1_000L,
            ),
        )
        assertEquals("readWrite", allowedInviteRole(null))
        assertEquals("readOnly", allowedInviteRole("readOnly"))
        assertEquals(listOf("readWrite", "readOnly"), allowedInviteRoles(null))
        assertEquals(listOf("readOnly"), allowedInviteRoles("readOnly"))
        assertTrue(runCatching { allowedInviteRole("owner") }.exceptionOrNull() is CloudSyncError.InviteInvalid)
    }

    @Test
    fun temporaryFirestoreInviteFailuresRemainRetryable() {
        for (code in listOf(
            FirebaseFirestoreException.Code.CANCELLED,
            FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
            FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED,
            FirebaseFirestoreException.Code.ABORTED,
            FirebaseFirestoreException.Code.INTERNAL,
            FirebaseFirestoreException.Code.UNAVAILABLE,
            FirebaseFirestoreException.Code.UNAUTHENTICATED,
        )) {
            assertTrue(GroupInvitationInbox.shouldRetry(FirebaseFirestoreException("temporary", code)))
        }
        assertFalse(
            GroupInvitationInbox.shouldRetry(
                FirebaseFirestoreException("denied", FirebaseFirestoreException.Code.PERMISSION_DENIED),
            ),
        )
        assertFalse(GroupInvitationInbox.shouldRetry(CloudSyncError.InviteInvalid()))
    }

    @Test
    fun groupCleanupPreservesOtherRecipientsMoviesAndUsesAllBatches() {
        assertFalse(
            GroupCleanup.shouldDelete(
                CloudSchema.SUBCOLLECTION_MESSAGES,
                "movie-one",
                "other-recipient",
                "owner",
            ),
        )
        assertTrue(
            GroupCleanup.shouldDelete(
                CloudSchema.SUBCOLLECTION_MESSAGES,
                "movie-one",
                "owner",
                "owner",
            ),
        )
        assertTrue(
            GroupCleanup.shouldDelete(
                CloudSchema.SUBCOLLECTION_MESSAGES,
                "photo-one",
                "other-recipient",
                "owner",
            ),
        )
        assertTrue(
            GroupCleanup.shouldDelete(
                CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES,
                "movie-one",
                "other-recipient",
                "owner",
            ),
        )
        assertEquals(
            listOf(400, 400, 51),
            GroupCleanup.deletionBatches((1..851).toList()).map { it.size },
        )
    }

    @Test
    fun receiptBatchesRetryAmbiguousCommitsWithoutMutatingReceipts() = runBlocking {
        val receipts = (1..3).map { index ->
            RemoteVideoReceiptRecord(
                receiptId = "receipt-$index",
                envelopeId = "video-envelope",
                groupId = "group-1",
                scope = CloudDatabaseScope.PRIVATE,
                createdAtEpochMs = 100L + index,
            )
        }
        val stored = mutableMapOf<Pair<String, String>, RemoteVideoReceiptRecord>()
        var writes = 0
        var ambiguous = true
        val exists: suspend (RemoteVideoReceiptRecord) -> Boolean = {
            stored.containsKey(it.groupId to it.receiptId)
        }
        val write: suspend (List<RemoteVideoReceiptRecord>) -> Unit = { batch ->
            writes += 1
            for (receipt in batch) {
                val key = receipt.groupId to receipt.receiptId
                check(!stored.containsKey(key)) { "Immutable receipt update" }
                stored[key] = receipt
            }
            if (ambiguous) {
                ambiguous = false
                throw IOException("Ambiguous commit result")
            }
        }

        persistVideoReceiptBatches(receipts, exists, write)
        assertEquals(receipts.toSet(), stored.values.toSet())
        persistVideoReceiptBatches(receipts, exists, write)
        assertEquals(1, writes)

        val payload = remoteVideoReceiptPayload(receipts.first())
        assertEquals("video-envelope", payload["envelopeId"])
        assertEquals("video-envelope", payload[CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue])
    }

    @Test
    fun deliveredFileCleanupRetriesAfterAccessChanges() = runBlocking {
        val now = 10_000_000L
        val delivered = PersonalDrive.Entry(
            id = "delivered-file",
            name = "Flashpaper encrypted message",
            properties = mapOf(
                "sender" to "owner",
                "folder" to "groups/group-1/messages",
                "created" to (now - 120_000L).toString(),
            ),
        )
        val live = delivered.copy(id = "live-file")
        val recent = delivered.copy(
            id = "recent-file",
            properties = delivered.properties + ("created" to now.toString()),
        )
        val deleted = mutableListOf<String>()
        var livePaths: Set<String>? = null

        collectOrphanedDriveDeliveries(
            deliveries = listOf(delivered, live, recent),
            currentUid = "owner",
            nowEpochMs = now,
            liveStoragePaths = { livePaths },
            delete = { deleted += it },
        )
        assertTrue(deleted.isEmpty())

        livePaths = setOf("drive:live-file")
        collectOrphanedDriveDeliveries(
            deliveries = listOf(delivered, live, recent),
            currentUid = "owner",
            nowEpochMs = now,
            liveStoragePaths = { livePaths },
            delete = { deleted += it },
        )
        assertEquals(listOf("delivered-file"), deleted)
    }

    @Test
    fun denormalizedMembersRefreshNamesAndAvatars() {
        val members = listOf(
            GroupMember("owner", "Owner", "owner-avatar", isOwner = true),
            GroupMember("bob", "Old Bob", "old-avatar"),
            GroupMember("carol", "Carol", "carol-avatar"),
        )
        val refreshed = mergeDenormalizedGroupMembers(
            members,
            mapOf(
                "bob" to GroupMemberProfile("New Bob", null),
                "carol" to GroupMemberProfile("Flashpaper User", "new-avatar"),
            ),
        )
        assertEquals("Owner", refreshed[0].displayName)
        assertEquals("owner-avatar", refreshed[0].avatarUrl)
        assertEquals("New Bob", refreshed[1].displayName)
        assertNull(refreshed[1].avatarUrl)
        assertEquals("Carol", refreshed[2].displayName)
        assertEquals("new-avatar", refreshed[2].avatarUrl)
    }

    @Test
    fun memberProfileRefreshSendsOnlyValidDistinctUidsSoOneBadMemberCannotFailTheBatch() = runBlocking {
        val group = FlashGroup(
            id = "group-1",
            name = "Group",
            ownerUid = "owner",
            isOwned = true,
            members = listOf(
                GroupMember("owner", "Owner", null, isOwner = true),
                GroupMember("bob", "Old Bob", null),
                GroupMember("", "Blank", null),
                GroupMember("bad/id", "Slash", null),
                GroupMember("bob", "Duplicate Bob", null),
            ),
        )
        val requested = mutableListOf<List<String>>()
        val refreshed = refreshDenormalizedGroupMembers(listOf(group)) { chunk ->
            requested += chunk
            // Firestore rejects a whole whereIn query when any document id is blank or contains '/'.
            require(chunk.all { it.isNotBlank() && '/' !in it }) { "Invalid document id in $chunk" }
            chunk.associateWith { GroupMemberProfile("New $it", "avatar-$it") }
        }
        assertEquals(listOf(listOf("owner", "bob")), requested)
        val byName = refreshed.single().members.associateBy { it.uid to it.displayName }
        assertTrue(("owner" to "New owner") in byName)
        assertTrue(("bob" to "New bob") in byName)

        val many = group.copy(members = (1..61).map { GroupMember("member-$it", "Member", null) })
        requested.clear()
        refreshDenormalizedGroupMembers(listOf(many)) { chunk -> requested += chunk; emptyMap() }
        assertEquals(listOf(30, 30, 1), requested.map { it.size })
    }

    @Test
    fun groupIdsHaveConsistentStorageAndDeliveryLimits() {
        val longest = "g".repeat(CloudSchema.MAX_GROUP_ID_LENGTH)
        assertTrue(CloudSchema.isValidGroupId(longest))
        assertFalse(CloudSchema.isValidGroupId(longest + "x"))
        assertEquals(
            "groups/$longest/messages",
            CloudSchema.deliveryFolderForDocumentPath("groups/$longest/messages/message-1"),
        )
        assertNull(CloudSchema.deliveryFolderForDocumentPath("groups/${longest}x/messages/message-1"))
        assertEquals(
            CloudSchema.COLLECTION_PUBLIC_MESSAGES,
            CloudSchema.deliveryFolderForDocumentPath("publicMessages/message-1"),
        )
        assertNull(CloudSchema.deliveryFolderForDocumentPath("publicMessages/nested/message-1"))
        assertTrue(runCatching { PrivateGroupFile.encode(ownedGroup(id = longest), null) }.isSuccess)
        assertTrue(runCatching { PrivateGroupFile.encode(ownedGroup(id = longest + "x"), null) }.isFailure)
    }
}
