package com.joeblau.flashpaper.core.cloud

/**
 * Delivery addresses come only from the live, self-consistent server roster of the target group:
 * the owner's address from the group document, and every other participant's from that participant's
 * own accepted member document. A uid outside the roster never resolves to an address.
 */
internal object DeliveryRoster {
    /** Returns the participant uids of a group document, or throws when the roster is inconsistent. */
    fun participants(groupData: Map<String, Any?>): Set<String> {
        val ownerUid = (groupData["ownerUid"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw CloudSyncError.PermissionDenied("The group owner is unavailable.")
        val memberUids = (groupData["memberUids"] as? List<*>)?.map {
            it as? String ?: throw rosterUnavailable()
        } ?: throw rosterUnavailable()
        val rawMembers = groupData["members"] as? List<*> ?: throw rosterUnavailable()
        val rosterUids = rawMembers.map { entry ->
            val member = entry as? Map<*, *> ?: throw rosterUnavailable()
            val uid = member["uid"] as? String ?: throw rosterUnavailable()
            val accepted = member["isAccepted"] == true || member["isOwner"] == true
            if (!accepted || (uid == ownerUid) != (member["isOwner"] == true)) throw rosterUnavailable()
            uid
        }
        val userCount = (groupData["userCount"] as? Number)?.toInt()
        if (ownerUid !in memberUids || memberUids.size != memberUids.toSet().size ||
            rosterUids.size != rosterUids.toSet().size || memberUids.toSet() != rosterUids.toSet() ||
            (userCount != null && userCount != memberUids.size)
        ) {
            throw CloudSyncError.PermissionDenied("The group membership changed. Refresh the group and try again.")
        }
        return memberUids.toSet()
    }

    /** Throws unless [uid] is a participant of the live roster. */
    fun requireParticipant(uid: String, participants: Set<String>) {
        if (uid !in participants) {
            throw CloudSyncError.PermissionDenied("The group membership changed. Refresh the group and try again.")
        }
    }

    /** The owner's address from the group document, when [uid] is the owner. */
    fun ownerAddress(uid: String, groupData: Map<String, Any?>): String? =
        (groupData["ownerDriveEmail"] as? String)?.takeIf { groupData["ownerUid"] == uid }

    /** A participant's address, read only from that participant's own accepted member document. */
    fun memberAddress(uid: String, memberData: Map<String, Any?>?): String? =
        memberData?.takeIf { it["isAccepted"] == true && it["uid"] == uid }?.get("driveEmail") as? String

    fun usable(address: String?): String = address?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw CloudSyncError.PermissionDenied("A recipient needs to reconnect their Google account.")

    private fun rosterUnavailable() = CloudSyncError.PermissionDenied("The group roster is unavailable.")
}
