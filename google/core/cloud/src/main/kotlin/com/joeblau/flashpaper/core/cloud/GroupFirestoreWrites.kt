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
 * - invitations carry only the server issue time (`createdAt` + `lifetimeMs`), never a device-clock expiry;
 * - metadata edits never touch `invites/{token}` (invitations are one-way revocable);
 * - join writes keep the invite bearer token only in the private `inviteProof/current` document;
 * - owned-group deletion removes the invitation and the group, and the retried `onGroupDeleted`
 *   trigger cascades members, proofs, messages, envelopes and receipts with admin privileges.
 */
internal object GroupFirestoreWrites {
    fun groupPath(groupId: String) = "${CloudSchema.COLLECTION_GROUPS}/$groupId"
    fun invitePath(token: String) = "${CloudSchema.COLLECTION_INVITES}/$token"
    fun memberPath(groupId: String, uid: String) = "${groupPath(groupId)}/members/$uid"
    fun inviteProofPath(groupId: String, uid: String) = "${memberPath(groupId, uid)}/inviteProof/current"

    /** Invitation document issued against the server clock only. */
    fun invitePayload(token: String, group: FlashGroup, nowEpochMs: Long): Map<String, Any?> = linkedMapOf(
        "token" to token,
        "groupId" to group.id,
        "groupName" to group.name,
        "ownerUid" to group.ownerUid,
        "shareUrl" to group.shareUrl,
        "revoked" to false,
        "createdAt" to FieldValue.serverTimestamp(),
        "lifetimeMs" to Constants.INVITE_LIFETIME_MS,
        "permission" to if (group.isReadOnly) "readOnly" else "readWrite",
        "updatedAtEpochMs" to nowEpochMs,
    )

    /** Owner edit of name, icon or permission: the group document only. */
    fun metadataEdit(group: FlashGroup, groupPayload: Map<String, Any?>): List<GroupWrite> =
        listOf(GroupWrite.Set(groupPath(group.id), groupPayload, merge = true))

    /** Issuing or rotating an invitation: group metadata, the new invitation, and deletes for old tokens. */
    fun issueInvite(
        group: FlashGroup,
        groupPayload: Map<String, Any?>,
        inviteToken: String,
        invalidateTokens: List<String>,
        nowEpochMs: Long,
    ): List<GroupWrite> = metadataEdit(group, groupPayload) +
        GroupWrite.Set(invitePath(inviteToken), invitePayload(inviteToken, group, nowEpochMs)) +
        invalidateTokens.filter { it.isNotBlank() && it != inviteToken }.distinct()
            .map { GroupWrite.Delete(invitePath(it)) }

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
     * One batch for an owned group: the live invitation (only when it still exists and belongs to the owner,
     * since a delete of a missing or foreign invite is denied and would fail the batch) and the group.
     * Member rows are never deleted here: the member delete rule requires a same-write roster update,
     * and the server-side `onGroupDeleted` cleanup removes them once the group is gone.
     */
    fun ownedGroupDeletion(groupId: String, liveInviteToken: String?, groupExists: Boolean = true): List<GroupWrite> =
        listOfNotNull(
            liveInviteToken?.let { GroupWrite.Delete(invitePath(it)) },
            GroupWrite.Delete(groupPath(groupId)).takeIf { groupExists },
        )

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
