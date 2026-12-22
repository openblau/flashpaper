package com.joeblau.flashpaper.core.cloud

import com.google.firebase.firestore.FieldValue
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks the exact Firestore batches the Android group flows commit against the shape `firestore.rules`
 * accepts (#79): invitation issue time, metadata edits, join payloads, owned-group deletion, existing
 * membership confirmation, and delivery address resolution.
 */
class GroupInviteAndMembershipWritesTest {
    private val token = "invite_token_ABCDEFGH"
    private val group = FlashGroup(
        id = "group-1",
        name = "Friends",
        ownerUid = "owner",
        isOwned = true,
        members = listOf(
            GroupMember("owner", "Owner", isOwner = true, isAccepted = true),
            GroupMember("alice", "Alice", isAccepted = true),
        ),
        shareUrl = "https://flashpaper.joeblau.com/invite/$token",
        hasActiveInvite = true,
    )
    private val groupPayload = mapOf<String, Any?>("name" to "Renamed", "ownerUid" to "owner")

    /** Mirrors the two `invites/{token}` create branches in firestore.rules. */
    private fun createBranches(invite: Map<String, Any?>): List<String> = buildList {
        val notRevoked = invite["revoked"] != true
        if (notRevoked && invite["createdAt"] == FieldValue.serverTimestamp() &&
            invite["lifetimeMs"] == 86_400_000L && "expiresAtEpochMs" !in invite && "expiresAt" !in invite
        ) {
            add("server-clock")
        }
        if (notRevoked && "createdAt" !in invite && invite["expiresAtEpochMs"] is Long) add("legacy")
    }

    @Test
    fun issuedInvitesCarryOnlyServerClockFieldsAndMatchExactlyOneCreateBranch() {
        val writes = GroupFirestoreWrites.issueInvite(
            group = group,
            groupPayload = groupPayload,
            inviteToken = token,
            invalidateTokens = listOf("old_token_123456", token, "old_token_123456"),
            nowEpochMs = 5_000L,
            groupExists = true,
            inviteEpoch = 3L,
        )
        val invite = writes.filterIsInstance<GroupWrite.Set>().single { it.path == "invites/$token" }
        assertFalse("A new invitation is a full create, never a merge.", invite.merge)
        assertEquals(listOf("server-clock"), createBranches(invite.data))
        assertFalse("expiresAtEpochMs" in invite.data)
        assertFalse("expiresAt" in invite.data)
        assertFalse("Issue time comes from the server, not the device.", "createdAtEpochMs" in invite.data)
        assertEquals(Constants.INVITE_LIFETIME_MS, invite.data["lifetimeMs"])
        assertEquals("owner", invite.data["ownerUid"])
        assertEquals("group-1", invite.data["groupId"])
        assertEquals(false, invite.data["revoked"])
        assertEquals(3L, invite.data["inviteEpoch"])
        assertTrue("Invites are permanently tombstoned via Update, never deleted.", writes.none { it is GroupWrite.Delete })
        val revoked = writes.filterIsInstance<GroupWrite.Update>().single { it.path == "invites/old_token_123456" }
        assertEquals(true, revoked.data["revoked"])
        assertEquals(5_000L, revoked.data["updatedAtEpochMs"])
        assertEquals(FieldValue.delete(), revoked.data["groupName"])
        assertEquals(FieldValue.delete(), revoked.data["shareUrl"])
    }

    @Test
    fun metadataEditsNeverWriteInvitations() {
        val writes = GroupFirestoreWrites.metadataEdit(group, groupPayload, groupExists = true)
        assertEquals(listOf("groups/group-1"), writes.map { it.path })
        assertTrue(writes.none { it.path.startsWith("invites/") })
        assertTrue(writes.single() is GroupWrite.Update)
    }

    @Test
    fun joinWritesKeepTheBearerTokenOnlyInThePrivateProof() {
        val memberFields = mapOf<String, Any?>(
            "uid" to "bob",
            "displayName" to "Bob",
            "avatarUrl" to null,
            "isOwner" to false,
            "isAccepted" to true,
            "inviteToken" to token,
        )
        val writes = GroupFirestoreWrites.join("group-1", "bob", memberFields, "readWrite", "bob@example.invalid", token, 9L)

        val member = writes.filterIsInstance<GroupWrite.Set>().single { it.path == "groups/group-1/members/bob" }
        assertFalse("inviteToken" in member.data)
        assertEquals("readWrite", member.data["permission"])
        assertEquals("bob@example.invalid", member.data["driveEmail"])
        assertEquals(false, member.data["isOwner"])
        assertEquals(true, member.data["isAccepted"])

        val proof = writes.filterIsInstance<GroupWrite.Set>()
            .single { it.path == "groups/group-1/members/bob/inviteProof/current" }
        assertEquals(mapOf("inviteToken" to token), proof.data)

        val roster = writes.filterIsInstance<GroupWrite.Update>().single { it.path == "groups/group-1" }
        assertEquals("bob", roster.data["rosterChangeUid"])
        assertTrue(writes.none { it !== proof && it is GroupWrite.Set && token in it.data.values })
        assertTrue(writes.none { it.path.startsWith("invites/") })
    }

    /**
     * Applies the member delete rule (firestore.rules `members/{memberUid}` delete): a member row may only
     * be deleted when the same write keeps the group, names the member in `rosterChangeUid`, and drops it
     * from `memberUids`. Returns the denied member deletes.
     */
    private fun deniedMemberDeletes(writes: List<GroupWrite>): List<String> {
        val groupDeleted = writes.any { it is GroupWrite.Delete && it.path.count { c -> c == '/' } == 1 }
        return writes.filterIsInstance<GroupWrite.Delete>()
            .filter { it.path.matches(Regex("groups/[^/]+/members/[^/]+")) }
            .filterNot { delete ->
                val memberUid = delete.path.substringAfterLast('/')
                val groupPath = delete.path.substringBefore("/members/")
                !groupDeleted && writes.any {
                    it.path == groupPath && it is GroupWrite.Update && it.data["rosterChangeUid"] == memberUid &&
                        (it.data["memberUids"] as? List<*>)?.contains(memberUid) == false
                }
            }
            .map { it.path }
    }

    @Test
    fun deletingAnOwnedGroupWithJoinedMembersIsOneRulePassingBatch() {
        val writes = GroupFirestoreWrites.ownedGroupDeletion(
            groupId = "group-1",
            ownerUid = "owner",
            liveInviteToken = token,
            nowEpochMs = 9_000L,
        )
        assertEquals(
            listOf(
                GroupWrite.Update("invites/$token", GroupFirestoreWrites.inviteRevocationPayload(9_000L)),
                GroupWrite.Set(
                    path = "deletedGroups/group-1",
                    data = mapOf("groupId" to "group-1", "ownerUid" to "owner"),
                    merge = false,
                ),
                GroupWrite.Delete("groups/group-1"),
            ),
            writes,
        )
        assertEquals(emptyList<String>(), deniedMemberDeletes(writes))

        // The client-side cascade this replaces deleted a joined member's row without a roster update.
        val clientCascade = listOf(
            GroupWrite.Delete("groups/group-1/members/alice/inviteProof/current"),
            GroupWrite.Delete("groups/group-1/members/alice"),
        )
        assertEquals(listOf("groups/group-1/members/alice"), deniedMemberDeletes(clientCascade))

        // A stale or foreign token is left to the server cleanup instead of failing the batch.
        assertEquals(
            listOf(
                GroupWrite.Set(
                    path = "deletedGroups/group-1",
                    data = mapOf("groupId" to "group-1", "ownerUid" to "owner"),
                    merge = false,
                ),
                GroupWrite.Delete("groups/group-1"),
            ),
            GroupFirestoreWrites.ownedGroupDeletion("group-1", ownerUid = "owner", liveInviteToken = null),
        )
        assertEquals(
            listOf(GroupWrite.Update("invites/$token", GroupFirestoreWrites.inviteRevocationPayload(9_000L))),
            GroupFirestoreWrites.ownedGroupDeletion(
                groupId = "group-1",
                ownerUid = "owner",
                liveInviteToken = token,
                groupExists = false,
                nowEpochMs = 9_000L,
            ),
        )
    }

    @Test
    fun inviteFreshnessUsesTheServerIssueTimeAndLifetime() {
        val issued = 1_000_000L
        val lifetime = Constants.INVITE_LIFETIME_MS
        fun usable(now: Long, createdAt: Long? = issued, lifetimeMs: Long? = lifetime, legacy: Long? = null) =
            InviteFreshness.isUsable(
                exists = true,
                revoked = false,
                groupId = "group-1",
                ownerUid = "owner",
                expiresAtEpochMs = legacy,
                expectedGroupId = "group-1",
                expectedOwnerUid = "owner",
                nowEpochMs = now,
                createdAtEpochMs = createdAt,
                lifetimeMs = lifetimeMs,
            )

        assertTrue(usable(now = issued + 1_000L))
        // Server-clock invitations expire: they are not treated as never expiring.
        assertFalse(usable(now = issued + lifetime + 1L))
        // Close to the server expiry, rotate instead of handing out a link device clock skew could kill.
        assertFalse(usable(now = issued + lifetime - InviteFreshness.REUSE_MARGIN_MS))
        // A device-clock expiry can't extend a server-issued invitation.
        assertFalse(usable(now = issued + lifetime + 1L, legacy = issued + 10 * lifetime))
        // Unsupported lifetimes and invitations with no expiry are inactive under the rules.
        assertFalse(usable(now = issued + 1_000L, lifetimeMs = 7 * lifetime))
        assertFalse(usable(now = issued, createdAt = null, lifetimeMs = null, legacy = null))
        // Legacy invitations still use their stored expiry.
        assertTrue(usable(now = issued, createdAt = null, lifetimeMs = null, legacy = issued + lifetime))
        assertNull(InviteFreshness.expiryEpochMs(null, null, null, null))
        assertEquals(issued + lifetime, InviteFreshness.expiryEpochMs(issued, lifetime, issued + 7 * lifetime, null))
    }

    @Test
    fun existingMembershipIsConfirmedOnlyByAnAcceptedOwnRowAndTheRoster() {
        fun decide(exists: Boolean, uid: String? = "bob", accepted: Boolean? = true, owner: String = "owner") =
            ExistingMembership.decide("bob", owner, exists, uid, accepted)

        assertEquals(ExistingMembership.Decision.CONFIRMED, decide(exists = false, owner = "bob"))
        assertEquals(ExistingMembership.Decision.CONFIRMED, decide(exists = true))
        assertEquals(ExistingMembership.Decision.JOIN, decide(exists = false, uid = null, accepted = null))
        assertEquals(ExistingMembership.Decision.INVALID, decide(exists = true, accepted = false))
        assertEquals(ExistingMembership.Decision.INVALID, decide(exists = true, accepted = null))
        assertEquals(ExistingMembership.Decision.INVALID, decide(exists = true, uid = "mallory"))

        val shared = group.copy(isOwned = false)
        assertTrue(ExistingMembership.rosterConfirms(shared, "alice"))
        assertFalse(ExistingMembership.rosterConfirms(shared, "bob"))
        assertFalse(
            ExistingMembership.rosterConfirms(
                shared.copy(members = shared.members + GroupMember("bob", "Bob", isAccepted = false)),
                "bob",
            ),
        )
        assertTrue(ExistingMembership.rosterConfirms(group, "owner"))
    }

    private fun groupData(
        memberUids: List<Any?> = listOf("owner", "alice"),
        members: List<Any?> = listOf(
            mapOf("uid" to "owner", "isOwner" to true, "isAccepted" to true),
            mapOf("uid" to "alice", "isOwner" to false, "isAccepted" to true),
        ),
        userCount: Long? = 2L,
    ) = mapOf(
        "ownerUid" to "owner",
        "ownerDriveEmail" to "owner@example.invalid",
        "memberUids" to memberUids,
        "members" to members,
        "userCount" to userCount,
    )

    private fun denied(block: () -> Unit): Boolean =
        runCatching(block).exceptionOrNull() is CloudSyncError.PermissionDenied

    @Test
    fun deliveryAddressesResolveOnlyForConsistentRosterParticipants() {
        assertEquals(setOf("owner", "alice"), DeliveryRoster.participants(groupData()))
        assertEquals(setOf("owner", "alice"), DeliveryRoster.participants(groupData(userCount = null)))

        // Rosters that disagree with memberUids, count or acceptance are rejected outright.
        assertTrue(denied { DeliveryRoster.participants(groupData(memberUids = listOf("owner", "alice", "mallory"))) })
        assertTrue(denied { DeliveryRoster.participants(groupData(userCount = 3L)) })
        assertTrue(denied { DeliveryRoster.participants(groupData(memberUids = listOf("alice"))) })
        assertTrue(denied { DeliveryRoster.participants(groupData(memberUids = listOf("owner", "alice", "alice"))) })
        assertTrue(
            denied {
                DeliveryRoster.participants(
                    groupData(
                        members = listOf(
                            mapOf("uid" to "owner", "isOwner" to true, "isAccepted" to true),
                            mapOf("uid" to "alice", "isOwner" to false, "isAccepted" to false),
                        ),
                    ),
                )
            },
        )
        assertTrue(
            denied {
                DeliveryRoster.participants(
                    groupData(
                        members = listOf(
                            mapOf("uid" to "owner", "isOwner" to true, "isAccepted" to true),
                            mapOf("uid" to "alice", "isOwner" to true, "isAccepted" to true),
                        ),
                    ),
                )
            },
        )
        assertTrue(denied { DeliveryRoster.participants(groupData() - "ownerUid") })

        val participants = DeliveryRoster.participants(groupData())
        assertTrue(denied { DeliveryRoster.requireParticipant("mallory", participants) })
        DeliveryRoster.requireParticipant("alice", participants)

        // The owner address comes from the group document only for the owner.
        assertEquals("owner@example.invalid", DeliveryRoster.ownerAddress("owner", groupData()))
        assertNull(DeliveryRoster.ownerAddress("alice", groupData()))

        // A member address comes only from that member's own accepted row.
        val aliceRow = mapOf("uid" to "alice", "isAccepted" to true, "driveEmail" to "alice@example.invalid")
        assertEquals("alice@example.invalid", DeliveryRoster.memberAddress("alice", aliceRow))
        assertNull(DeliveryRoster.memberAddress("alice", aliceRow + ("isAccepted" to false)))
        assertNull(DeliveryRoster.memberAddress("alice", aliceRow + ("uid" to "mallory")))
        assertNull(DeliveryRoster.memberAddress("alice", null))

        assertEquals("alice@example.invalid", DeliveryRoster.usable("  alice@example.invalid "))
        assertTrue(denied { DeliveryRoster.usable("   ") })
        assertTrue(denied { DeliveryRoster.usable(null) })
    }
}
