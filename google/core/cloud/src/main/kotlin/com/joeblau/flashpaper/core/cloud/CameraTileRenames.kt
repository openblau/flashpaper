package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore

/**
 * Moves locally saved camera state from one camera tile id to another (#85 C0123).
 *
 * Phone-member tile ids embed the remote peer's key (`phone.<peer>.<group>`), so a remote FPK1 key
 * rotation renames the tile. [PeerPush] journals the renames and calls every registered listener;
 * the layers that key state on tile ids (sensor bitmasks, saved group order) register one, so
 * core:cloud never needs to know about the camera or sensor UI.
 *
 * Implementations must be idempotent, must keep state already saved under a new id, and must
 * remove the old id. A listener that throws leaves the journal in place for the next retry.
 */
fun interface CameraTileRenameListener {
    suspend fun renameCameraTiles(accountUid: String, renames: Map<String, String>)
}

/** Old tile id → new tile id for every phone-member row moved from [oldPeerId] to [newPeerId]. */
internal fun phoneTileRenames(rows: List<PhoneMembership>, oldPeerId: String, newPeerId: String): Map<String, String> =
    rows.filter { it.peer == oldPeerId && oldPeerId != newPeerId }
        .associate { it.cameraId to it.copy(peer = newPeerId).cameraId }
        .filter { (old, new) -> old != new }

/**
 * Adds [next] to an already journaled [pending] rename map, collapsing chains (`a→b` then `b→c`
 * becomes `a→c` and `b→c`) so a rotation that lands before the previous one was applied still
 * reaches the final id.
 */
internal fun mergeTileRenames(pending: Map<String, String>, next: Map<String, String>): Map<String, String> =
    pending.mapValues { (_, target) -> next[target] ?: target }.filter { (old, new) -> old != new } + next

/**
 * Renames ids in a saved group order: an old id takes the new id's place unless the new id is
 * already saved, in which case the old entry is dropped. Order is otherwise preserved.
 */
internal fun renameGroupOrder(order: List<String>, renames: Map<String, String>): List<String> {
    val present = order.toSet()
    return order.mapNotNull { id ->
        val target = renames[id] ?: return@mapNotNull id
        if (target in present) null else target
    }.distinct()
}

/** Registers the sensor-preference and group-order migrations on [peerPush]. */
internal fun wireCameraTileRenames(
    peerPush: PeerPush,
    sensorPreferencesStore: GroupCapturePreferencesStore?,
    groupRepository: CloudGroupRepository,
) {
    peerPush.addCameraTileRenameListener { accountUid, renames ->
        sensorPreferencesStore?.renameGroups(accountUid, renames)
        groupRepository.renameGroupOrderIds(accountUid, renames)
    }
}
