package com.joeblau.flashpaper.feature.groups

import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneRoster
import kotlinx.coroutines.flow.collectLatest
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun <T> completeMembershipOperation(action: suspend () -> T): T =
    withContext(NonCancellable) { action() }

// The group sheet leaves composition as soon as the group disappears from state, which cancels its
// scope while the repository call is still running. Confirmed leave/delete must still finish.
internal suspend fun leaveGroupFromSheet(groupRepository: GroupRepository, groupId: String): Result<Unit> =
    completeMembershipOperation { groupRepository.leaveGroup(groupId) }

internal suspend fun deleteGroupFromSheet(groupRepository: GroupRepository, groupId: String): Result<Unit> =
    completeMembershipOperation { groupRepository.deleteGroup(groupId) }

// Keep the original membership, including its invitation generation, for each phone action.
// A paired phone can be a member of several different groups.
internal data class GroupParticipant(val member: GroupMember, val phone: PhoneMembership? = null)

internal data class GroupRoster(
    val participants: List<GroupParticipant>,
    val invitees: Map<String, String>,
) {
    val acceptedCount = participants.count { it.member.isAccepted || it.member.isOwner }
    val tapTarget = participants.firstNotNullOfOrNull { it.phone?.takeIf { row -> row.state == State.MEMBER } }
}

internal fun groupRoster(
    group: FlashGroup,
    memberships: List<PhoneMembership>,
    names: Map<String, String>,
): GroupRoster {
    val native = GroupShareLinkFormatter.sortParticipants(group.members).map { GroupParticipant(it) }
    if (!group.isOwned) return GroupRoster(native, emptyMap())

    val phones = memberships.filter {
        it.owned && group.id.equals(it.group, ignoreCase = true) && it.state != State.CLOSED
    }.associateBy { it.peer }
    val paired = phones.values.map { row ->
        GroupParticipant(
            GroupMember(
                uid = row.peer,
                displayName = names[row.peer] ?: "Paired phone",
                isAccepted = row.state == State.MEMBER,
            ),
            phone = row,
        )
    }.sortedBy { it.member.displayName.lowercase() }
    return GroupRoster(native + paired, names - phones.keys)
}

@Composable
internal fun PhoneInviteDialog(
    groupName: String,
    invitees: Map<String, String>,
    onInvite: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val people = invitees.entries.sortedBy { it.value.lowercase() }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    val selected = people.map { it.key }.filter { it in chosen }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Invite to $groupName") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (invitees.isEmpty()) {
                    Text("No more paired phones to invite. Use Tap to Pair Nearby to add someone new.")
                }
                if (people.size > 1) {
                    val all = selected.size == people.size
                    TextButton(onClick = { chosen = if (all) emptySet() else invitees.keys.toSet() }) {
                        Text(if (all) "Deselect All" else "Select All")
                    }
                }
                for ((peer, name) in people) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(value = peer in chosen, role = Role.Checkbox) { on ->
                            chosen = if (on) chosen + peer else chosen - peer
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = peer in chosen, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                        Text(name, modifier = Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = { onInvite(selected) }) {
                Text(if (selected.size > 1) "Invite ${selected.size}" else "Invite")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Invites every phone and returns those that could not be reached, so one failure never blocks the rest. */
internal suspend fun invitePhones(peers: List<String>, invite: suspend (String) -> Unit): List<String> =
    peers.filter { peer ->
        try {
            invite(peer)
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true
        }
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneGroupRows(push: PeerNotifications, rows: List<PhoneMembership>) {
    val scope = rememberCoroutineScope()
    var selected by remember(push) { mutableStateOf<PhoneMembership?>(null) }
    var names by remember(push) { mutableStateOf(emptyMap<String, String>()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf<PhoneMembership?>(null) }
    var rosters by remember(push) { mutableStateOf(emptyMap<PhoneMembership, PhoneRoster?>()) }
    LaunchedEffect(push, rows) {
        push.groupChanges.collectLatest {
            names = push.contacts().names
            rosters = rows.filter { it.state == State.MEMBER }.associateWith { push.phoneRoster(it) }
        }
    }
    fun ownerName(row: PhoneMembership) = rosters[row]?.people?.firstOrNull()?.displayName
        ?: names[row.peer] ?: "Paired phone"

    fun perform(
        success: String,
        failure: String = "Couldn’t reach the other phone. Check your connection and try again.",
        action: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        status = ""
        scope.launch {
            try {
                completeMembershipOperation(action)
                status = success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = failure
            } finally {
                busy = false
            }
        }
    }

    fun join(row: PhoneMembership) = perform(
        success = "",
        failure = "Still connecting — keep Flashpaper open on both phones and try again.",
    ) { push.joinGroup(row) }
    fun open(row: PhoneMembership) {
        status = ""
        selected = row
    }

    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
        items(rows, key = { "phone_row:${it.peer}:${it.group}:${it.generation}" }) { row ->
            val label = when (row.state) {
                State.MEMBER -> "Joined"
                State.JOINING -> "Connecting…"
                else -> "Invitation"
            }
            ListItem(
                modifier = Modifier.clickable(enabled = !busy) { open(row) },
                headlineContent = { Text(row.title, maxLines = 1) },
                supportingContent = { Text("$label · ${ownerName(row)}") },
                trailingContent = {
                    if (row.state == State.MEMBER) {
                        TextButton(enabled = !busy, onClick = { open(row) }) { Text("Manage") }
                    } else {
                        Button(enabled = !busy, onClick = { join(row) }) {
                            Text(if (row.state == State.JOINING) "Retry" else "Join")
                        }
                    }
                },
            )
        }
    }

    val current = selected?.let { target ->
        rows.singleOrNull { it.peer == target.peer && it.group == target.group && it.generation == target.generation }
    }
    if (current == null) {
        if (status.isNotEmpty()) Text(status, Modifier.padding(horizontal = 16.dp))
        return
    }
    fun close() {
        selected = null
        status = ""
    }
    val joined = current.state == State.MEMBER
    LaunchedEffect(push, current) {
        if (joined) push.requestPhoneRoster(current)
    }
    val endAction = if (joined) "Leave Group" else "Decline Invitation"
    BusyModalBottomSheet(busy = busy, onDismiss = ::close) { hideAndThen ->
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(current.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(enabled = !busy, onClick = { hideAndThen { close() } }) { Text("Done") }
            }
            val people = rosters[current]?.people.orEmpty()
            if (joined && people.isNotEmpty()) {
                Text("Members", style = MaterialTheme.typography.titleSmall)
                for (member in people) {
                    ParticipantRow(member, isSelf = false, isPairedPhone = false) {}
                }
            } else {
                Text("Owner · ${ownerName(current)}")
            }
            if (joined) Text("You · Member")
            if (current.state == State.JOINING) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = FlashpaperColors.SelectionBlue,
                    )
                    Text(
                        text = "Connecting — waiting for confirmation from the owner.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status)
            if (joined) {
                OutlinedButton(
                    onClick = { perform("Group tap sent.") { push.tapGroup(current) } },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Send Group Tap") }
            } else {
                Button(onClick = { join(current) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (current.state == State.JOINING) "Retry" else "Join Group")
                }
            }
            TextButton(onClick = { confirming = current }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(endAction, color = FlashpaperColors.RecordCrimson)
            }
        }
    }
    if (confirming == current) {
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("$endAction?") },
            text = { Text(current.title) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    perform("") { push.endMembership(current) }
                }) { Text(endAction, color = FlashpaperColors.RecordCrimson) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text("Cancel") } },
        )
    }
}
