package com.joeblau.flashpaper.core.cloud

import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.WriteBatch
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup

/** One document write in a Firestore batch, kept as data so the payloads can be checked off-device. */
internal sealed class GroupWrite {
    abstract val path: String

    data class Set(override val path: String, val data: Map<String, Any?>, val merge: Boolean = false) : GroupWrite()
    data class Update(override val path: String, val data: Map<String, Any?>) : GroupWrite()
    data class Delete(override val path: String) : GroupWrite()
}

/**
 * Builds the exact Firestore batches the Android group flows commit, matching `firestore.rules`:
 * - invitations carry only the server issue time (`createdAt` + `lifetimeMs`) and `inviteEpoch`,
 *   never a device-clock expiry;
 * - invitations are permanently tombstoned via one-way revocation (`revoked = true`), never deleted;
 * - metadata edits on existing groups update only the 8 rule-allowlisted metadata keys;
 * - join writes keep the invite bearer token only in the private `inviteProof/current` document;
 * - owned-group deletion atomically creates `deletedGroups/{groupId}` alongside `delete(groups/{groupId})`,
 *   tombstones any live unrevoked invitation, and lets the retried `onGroupDeleted` trigger cascade
 *   members, proofs, messages, envelopes and receipts with admin privileges.
 */
internal object GroupFirestoreWrites {
    fun groupPath(groupId: String) = "${CloudSchema.COLLECTION_GROUPS}/$groupId"
    fun deletedGroupPath(groupId: String) = "${CloudSchema.COLLECTION_DELETED_GROUPS}/$groupId"
    fun invitePath(token: String) = "${CloudSchema.COLLECTION_INVITES}/$token"
    fun memberPath(groupId: String, uid: String) = "${groupPath(groupId)}/members/$uid"
    fun inviteProofPath(groupId: String, uid: String) = "${memberPath(groupId, uid)}/inviteProof/current"

    /** One-way revocation tombstone matching `firestore.rules` `invites/{token}` update contract. */
    fun inviteRevocationPayload(nowEpochMs: Long): Map<String, Any?> = linkedMapOf(
        "revoked" to true,
        "updatedAtEpochMs" to nowEpochMs,
        "groupName" to FieldValue.delete(),
        "shareUrl" to FieldValue.delete(),
    )

    /** Invitation document issued against the server clock and bound to the group's current `inviteEpoch`. */
    fun invitePayload(
        token: String,
        group: FlashGroup,
        nowEpochMs: Long,
        inviteEpoch: Long = 0L,
    ): Map<String, Any?> = linkedMapOf(
        "token" to token,
        "groupId" to group.id,
        "groupName" to group.name,
        "ownerUid" to group.ownerUid,
        "shareUrl" to group.shareUrl,
        "revoked" to false,
        "inviteEpoch" to inviteEpoch,
        "createdAt" to FieldValue.serverTimestamp(),
        "lifetimeMs" to Constants.INVITE_LIFETIME_MS,
        "permission" to if (group.isReadOnly) "readOnly" else "readWrite",
        "updatedAtEpochMs" to nowEpochMs,
    )

    /**
     * Owner edit of name, icon, permission or invite flag: the group document only.
     * Existing server documents use `Update` with strictly allowlisted metadata keys; new documents
     * use a full `Set(merge = false)` creation payload.
     */
    fun metadataEdit(
        group: FlashGroup,
        groupPayload: Map<String, Any?>,
        groupExists: Boolean = true,
    ): List<GroupWrite> = listOf(
        if (groupExists) {
            GroupWrite.Update(groupPath(group.id), groupPayload)
        } else {
            GroupWrite.Set(groupPath(group.id), groupPayload, merge = false)
        },
    )

    /** Issuing or rotating an invitation: group write, new invitation, and one-way revocations for old tokens. */
    fun issueInvite(
        group: FlashGroup,
        groupPayload: Map<String, Any?>,
        inviteToken: String,
        invalidateTokens: List<String>,
        nowEpochMs: Long,
        groupExists: Boolean = true,
        inviteEpoch: Long = 0L,
    ): List<GroupWrite> = metadataEdit(group, groupPayload, groupExists = groupExists) +
        GroupWrite.Set(invitePath(inviteToken), invitePayload(inviteToken, group, nowEpochMs, inviteEpoch)) +
        invalidateTokens.filter { it.isNotBlank() && it != inviteToken }.distinct()
            .map { GroupWrite.Update(invitePath(it), inviteRevocationPayload(nowEpochMs)) }

    /** Member fields for a join. The bearer token is never stored in the member-readable row. */
    fun joinMemberFields(memberFields: Map<String, Any?>, role: String, driveEmail: String?): Map<String, Any?> =
        (memberFields - "inviteToken") + mapOf("permission" to role, "driveEmail" to driveEmail)

    fun join(
        groupId: String,
        uid: String,
        memberFields: Map<String, Any?>,
        role: String,
        driveEmail: String?,
        inviteToken: String,
        nowEpochMs: Long,
    ): List<GroupWrite> = listOf(
        GroupWrite.Set(memberPath(groupId, uid), joinMemberFields(memberFields, role, driveEmail)),
        GroupWrite.Set(inviteProofPath(groupId, uid), mapOf("inviteToken" to inviteToken)),
        GroupWrite.Update(
            groupPath(groupId),
            mapOf(
                "memberUids" to FieldValue.arrayUnion(uid),
                "members" to FieldValue.arrayUnion(memberFields - "inviteToken"),
                CloudSchema.GroupKey.USER_COUNT.rawValue to FieldValue.increment(1L),
                "rosterChangeUid" to uid,
                "updatedAtEpochMs" to nowEpochMs,
            ),
        ),
    )

    /**
     * One atomic batch for an owned group:
     * 1. Tombstones any live, unrevoked invitation owned by [ownerUid] via `revoked = true`.
     * 2. Creates `deletedGroups/{groupId}` tombstone alongside `delete(groups/{groupId})` so the
     *    group ID can never be recreated or collide with retrying `onGroupDeleted` cleanup.
     */
    fun ownedGroupDeletion(
        groupId: String,
        ownerUid: String,
        liveInviteToken: String?,
        groupExists: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): List<GroupWrite> = buildList {
        if (!liveInviteToken.isNullOrBlank()) {
            add(GroupWrite.Update(invitePath(liveInviteToken), inviteRevocationPayload(nowEpochMs)))
        }
        if (groupExists) {
            add(
                GroupWrite.Set(
                    path = deletedGroupPath(groupId),
                    data = mapOf("groupId" to groupId, "ownerUid" to ownerUid),
                    merge = false,
                ),
            )
            add(GroupWrite.Delete(groupPath(groupId)))
        }
    }

    fun apply(db: FirebaseFirestore, writes: List<GroupWrite>): WriteBatch {
        val batch = db.batch()
        for (write in writes) {
            val ref = db.document(write.path)
            when (write) {
                is GroupWrite.Set -> if (write.merge) batch.set(ref, write.data, SetOptions.merge()) else batch.set(ref, write.data)
                is GroupWrite.Update -> batch.update(ref, write.data)
                is GroupWrite.Delete -> batch.delete(ref)
            }
        }
        return batch
    }
}
