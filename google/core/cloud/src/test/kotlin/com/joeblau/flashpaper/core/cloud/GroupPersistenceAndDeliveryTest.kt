package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.firebase.firestore.FieldValue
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
                createdAtEpochMs = null,
                lifetimeMs = null,
                expiresAtEpochMs = 1_000L + 2 * InviteFreshness.REUSE_MARGIN_MS,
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
                createdAtEpochMs = null,
                lifetimeMs = null,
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
                createdAtEpochMs = null,
                lifetimeMs = null,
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
                createdAtEpochMs = null,
                lifetimeMs = null,
                expiresAtEpochMs = null,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = 1_000L,
            ),
        )
        // Current invites carry createdAt + lifetimeMs and no expiresAtEpochMs.
        fun current(createdAt: Long?, lifetime: Long?, legacyExpiry: Long?, now: Long) = InviteFreshness.isUsable(
            exists = true,
            revoked = false,
            groupId = "group-1",
            ownerUid = "owner",
            createdAtEpochMs = createdAt,
            lifetimeMs = lifetime,
            expiresAtEpochMs = legacyExpiry,
            expectedGroupId = "group-1",
            expectedOwnerUid = "owner",
            nowEpochMs = now,
        )
        val day = 86_400_000L
        // A link is reused only while more than REUSE_MARGIN_MS of server lifetime remains.
        val margin = InviteFreshness.REUSE_MARGIN_MS
        assertTrue(current(createdAt = 1_000L, lifetime = day, legacyExpiry = null, now = day - margin))
        assertFalse(current(createdAt = 1_000L, lifetime = day, legacyExpiry = null, now = day + 1_000L - margin))
        assertFalse(current(createdAt = 1_000L, lifetime = day, legacyExpiry = null, now = day + 1_000L))
        assertFalse(current(createdAt = 1_000L, lifetime = day, legacyExpiry = 10 * day, now = 2 * day))
        assertFalse(current(createdAt = 1_000L, lifetime = null, legacyExpiry = null, now = 2_000L))
        assertFalse(current(createdAt = null, lifetime = null, legacyExpiry = null, now = 2_000L))
        assertTrue(current(createdAt = null, lifetime = null, legacyExpiry = 2_000L + 2 * margin, now = 2_000L))

        assertEquals("readWrite", allowedInviteRole(null))
        assertEquals("readOnly", allowedInviteRole("readOnly"))
        assertEquals(listOf("readWrite", "readOnly"), allowedInviteRoles(null))
        assertEquals(listOf("readOnly"), allowedInviteRoles("readOnly"))
        assertTrue(runCatching { allowedInviteRole("owner") }.exceptionOrNull() is CloudSyncError.InviteInvalid)
    }

    @Test
    fun joinAndInvitePayloadsMatchFirestoreRuleShapes() {
        val membership = GroupFirestoreWrites.joinMemberFields(
            mapOf("uid" to "alice", "displayName" to "Alice", "isOwner" to false, "isAccepted" to true),
            role = "readOnly",
            driveEmail = "alice@example.invalid",
        )
        // Rules deny member creates that carry the bearer token; it belongs in inviteProof/current only.
        assertFalse("inviteToken" in membership)
        assertEquals("readOnly", membership["permission"])
        assertEquals("alice", membership["uid"])
        assertEquals(true, membership["isAccepted"])

        val group = ownedGroup().copy(shareUrl = InviteLinkParser.buildInviteUrl("InviteToken123"))
        val invite = GroupFirestoreWrites.invitePayload("InviteToken123", group, nowEpochMs = 5_000L)
        // Rules accept createdAt + lifetimeMs or legacy expiresAtEpochMs, never both.
        assertEquals(FieldValue.serverTimestamp(), invite["createdAt"])
        assertEquals(86_400_000L, invite["lifetimeMs"])
        assertFalse("expiresAtEpochMs" in invite)
        assertFalse("expiresAt" in invite)
        assertEquals(false, invite["revoked"])
        assertEquals(group.id, invite["groupId"])
        assertEquals("owner", invite["ownerUid"])
        assertEquals("readWrite", invite["permission"])
    }

    @Test
    fun cachedMembershipIsRevalidatedAgainstTheServerRow() {
        fun decide(exists: Boolean, memberUid: String?, isAccepted: Boolean?) = ExistingMembership.decide(
            uid = "alice",
            ownerUid = "owner",
            memberDocExists = exists,
            memberDocUid = memberUid,
            memberDocAccepted = isAccepted,
        )
        assertEquals(ExistingMembership.Decision.CONFIRMED, decide(exists = true, memberUid = "alice", isAccepted = true))
        // A locally cached membership whose server row is gone must re-join, not count as accepted.
        assertEquals(ExistingMembership.Decision.JOIN, decide(exists = false, memberUid = null, isAccepted = null))
        assertEquals(ExistingMembership.Decision.INVALID, decide(exists = true, memberUid = "alice", isAccepted = false))
        assertEquals(ExistingMembership.Decision.INVALID, decide(exists = true, memberUid = "mallory", isAccepted = true))
    }

    @Test
    fun groupDeletionLeavesRuleProtectedSubcollectionsToTheServer() {
        // Member, proof, envelope and receipt deletes are denied to clients; onGroupDeleted removes them.
        // Invites are permanently tombstoned via Update (allow delete: if false) and deletedGroups/{id}
        // tombstones the groupId against reuse in the same batch.
        val writes = GroupFirestoreWrites.ownedGroupDeletion(
            groupId = "group-1",
            ownerUid = "owner",
            liveInviteToken = "InviteToken123",
            nowEpochMs = 1_234L,
        )
        assertEquals(
            listOf(
                GroupFirestoreWrites.invitePath("InviteToken123"),
                GroupFirestoreWrites.deletedGroupPath("group-1"),
                GroupFirestoreWrites.groupPath("group-1"),
            ),
            writes.map { it.path },
        )
        assertTrue(writes[0] is GroupWrite.Update)
        assertTrue(writes[1] is GroupWrite.Set)
        assertTrue(writes[2] is GroupWrite.Delete)
        for (sub in listOf("members", "inviteProof", "videoEnvelopes", "videoReceipts")) {
            assertFalse(writes.any { "/$sub" in it.path })
        }
    }

    @Test
    fun accountDeletionRefreshDoesNotDropAConcurrentlyCreatedGroup() = runBlocking {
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
            val gated = GatedDataStore(dataStore)
            val repository = CloudGroupRepository(
                dataStore = gated,
                rootDir = tempFolder.newFolder("groups"),
                authRepository = auth,
                scope = CoroutineScope(SupervisorJob()).apply { cancel() },
            )
            repository.ensureCachedGroupsLoaded(user.uid)

            // Pause the deletion refresh after it starts reading the stale snapshot.
            val release = CompletableDeferred<Unit>()
            gated.gate = release
            val refresh = async(Dispatchers.IO) { repository.loadGroupsForAccountDeletion(user.uid) }
            withTimeout(5_000) { gated.reached.await() }
            gated.gate = null

            val create = async(Dispatchers.IO) { repository.createGroup("Concurrent", GroupIconSpec(), byteArrayOf(1)) }
            withTimeoutOrNull(1_000) { create.await() }
            release.complete(Unit)
            refresh.await()
            val created = create.await().getOrThrow()

            assertEquals(setOf(existing.id, created.id), repository.groups.value.map { it.id }.toSet())
        } finally {
            scope.cancel()
        }
    }

    private class GatedDataStore(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val reached = CompletableDeferred<Unit>()

        // Reads the current snapshot first, then holds it at the gate, so the caller sees stale data.
        override val data: Flow<Preferences> = flow {
            val snapshot = delegate.data.first()
            gate?.let {
                reached.complete(Unit)
                it.await()
            }
            emit(snapshot)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            delegate.updateData(transform)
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
        val staleCreated = now - (DeliveredMediaCleanup.ORPHAN_DELIVERY_GRACE_MS + 60_000L)
        val delivered = PersonalDrive.Entry(
            id = "delivered-file",
            name = "Flashpaper encrypted message",
            properties = mapOf(
                "sender" to "owner",
                "folder" to "groups/group-1/messages",
                "created" to staleCreated.toString(),
            ),
            createdTimeEpochMs = staleCreated,
        )
        val live = delivered.copy(id = "live-file")
        val withinGrace = delivered.copy(
            id = "within-grace-file",
            properties = delivered.properties + ("created" to (now - 120_000L).toString()),
            createdTimeEpochMs = now - 120_000L,
        )
        val recent = delivered.copy(
            id = "recent-file",
            properties = delivered.properties + ("created" to now.toString()),
            createdTimeEpochMs = now,
        )
        val deleted = mutableListOf<String>()
        var livePaths: Set<String>? = null

        collectOrphanedDriveDeliveries(
            deliveries = listOf(delivered, live, withinGrace, recent),
            currentUid = "owner",
            nowEpochMs = now,
            liveStoragePaths = { livePaths },
            delete = { deleted += it },
        )
        assertTrue(deleted.isEmpty())

        livePaths = setOf("drive:live-file")
        collectOrphanedDriveDeliveries(
            deliveries = listOf(delivered, live, withinGrace, recent),
            currentUid = "owner",
            nowEpochMs = now,
            liveStoragePaths = { livePaths },
            delete = { deleted += it },
        )
        assertEquals(listOf("delivered-file"), deleted)
    }

    @Test
    fun denormalizedMembersRefreshNamesAndAvatars() {
        val ownerAvatar = "https://lh3.googleusercontent.com/a/owner"
        val oldAvatar = "https://lh3.googleusercontent.com/a/old-bob"
        val carolAvatar = "https://lh3.googleusercontent.com/a/carol"
        val newAvatar = "https://firebasestorage.googleapis.com/v0/b/flashpaper/o/carol.jpg?alt=media"
        val members = listOf(
            GroupMember("owner", "Owner", ownerAvatar, isOwner = true),
            GroupMember("bob", "Old Bob", oldAvatar),
            GroupMember("carol", "Carol", carolAvatar),
        )
        val refreshed = mergeDenormalizedGroupMembers(
            members,
            mapOf(
                "bob" to GroupMemberProfile("New Bob", null),
                "carol" to GroupMemberProfile("Flashpaper User", newAvatar),
            ),
        )
        assertEquals("Owner", refreshed[0].displayName)
        assertEquals(ownerAvatar, refreshed[0].avatarUrl)
        assertEquals("New Bob", refreshed[1].displayName)
        assertNull(refreshed[1].avatarUrl)
        assertEquals("Carol", refreshed[2].displayName)
        assertEquals(newAvatar, refreshed[2].avatarUrl)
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
