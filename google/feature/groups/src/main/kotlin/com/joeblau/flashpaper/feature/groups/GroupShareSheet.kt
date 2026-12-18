package com.joeblau.flashpaper.feature.groups

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.haptics.confirm
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.pairing.PairingQrCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure-JVM share message formatter & App Link validator for group invitations
 * (`https://flashpaper.app/invite/{token}`).
 */
object GroupShareLinkFormatter {

    fun isValidShareUrl(url: String?): Boolean =
        !url.isNullOrBlank() && PairingQrCodec.isValidInviteUrl(url)

    fun formatShareSubject(groupName: String): String {
        val cleanName = groupName.trim().ifEmpty { "Flashpaper Group" }
        return "Join \"$cleanName\" on Flashpaper"
    }

    fun formatShareText(groupName: String, inviteUrl: String): String {
        val cleanName = groupName.trim().ifEmpty { "Flashpaper Group" }
        return "Join my Flashpaper group \"$cleanName\": $inviteUrl"
    }

    fun createShareChooserIntent(groupName: String, inviteUrl: String): Intent {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, formatShareSubject(groupName))
            putExtra(Intent.EXTRA_TEXT, formatShareText(groupName, inviteUrl))
        }
        return Intent.createChooser(sendIntent, "Share Group Invite").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun sortParticipants(members: List<GroupMember>): List<GroupMember> =
        members.sortedWith(
            compareByDescending<GroupMember> { it.isOwner }
                .thenByDescending { it.isAccepted }
                .thenBy { it.displayName.lowercase() },
        )
}

/**
 * Native Android share sheet & participant overview replacing iOS's `UICloudSharingController`.
 *
 * Generates and displays canonical App Links (`https://flashpaper.app/invite/{token}`),
 * supports one-tap Copy Link, native `Intent.ACTION_SEND` sharing, Tap-to-Pair handoff,
 * participant roster inspection, owner Edit/Delete (`CONFIRM`), and member Leave Group.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupShareSheet(
    group: FlashGroup,
    groupRepository: GroupRepository,
    haptics: HapticsEngine? = null,
    currentUserUid: String? = null,
    onDismiss: () -> Unit,
    peerNotifications: PeerNotifications? = null,
    onTapToPair: ((FlashGroup) -> Unit)? = null,
    onEditGroup: ((FlashGroup) -> Unit)? = null,
    onDeletedGroup: (FlashGroup) -> Unit = { onDismiss() },
    onLeftGroup: (FlashGroup) -> Unit = { onDismiss() },
) {
    val scope = rememberCoroutineScope()
    val busy = remember(group.id) { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !busy.value },
    )
    fun hideAndThen(action: () -> Unit) {
        if (busy.value) return
        scope.launch {
            sheetState.hide()
            if (!sheetState.isVisible) action()
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            haptics?.play(HapticCue.CANCEL)
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) {
        GroupShareSheetContent(
            group = group,
            groupRepository = groupRepository,
            haptics = haptics,
            currentUserUid = currentUserUid,
            peerNotifications = peerNotifications,
            busy = busy,
            onTapToPair = onTapToPair?.let { cb -> { target -> hideAndThen { cb(target) } } },
            onEditGroup = onEditGroup?.let { cb -> { target -> hideAndThen { cb(target) } } },
            onDeletedGroup = { target -> hideAndThen { onDeletedGroup(target) } },
            onLeftGroup = { target -> hideAndThen { onLeftGroup(target) } },
        )
    }
}

@Composable
fun GroupShareSheetContent(
    group: FlashGroup,
    groupRepository: GroupRepository,
    haptics: HapticsEngine? = null,
    currentUserUid: String? = null,
    onTapToPair: ((FlashGroup) -> Unit)? = null,
    onEditGroup: ((FlashGroup) -> Unit)? = null,
    peerNotifications: PeerNotifications? = null,
    onDeletedGroup: (FlashGroup) -> Unit = {},
    onLeftGroup: (FlashGroup) -> Unit = {},
    modifier: Modifier = Modifier,
    busy: MutableState<Boolean> = remember(group.id) { mutableStateOf(false) },
) {
    val scope = rememberCoroutineScope()
    var isMutating by busy
    var actionError by remember { mutableStateOf<String?>(null) }
    var showLeaveConfirmation by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    val displayTitle = group.name.ifBlank { "Group Name" }
    val canManage = group.isOwned && currentUserUid == group.ownerUid
    val phones = peerNotifications?.takeIf { canManage }
    var memberships by remember(phones, group.id) { mutableStateOf(emptyList<PhoneMembership>()) }
    var names by remember(phones, group.id) { mutableStateOf(emptyMap<String, String>()) }
    var pickingPhone by remember(group.id) { mutableStateOf(false) }
    var removing by remember(group.id) { mutableStateOf<GroupParticipant?>(null) }
    var feedback by remember(group.id) { mutableStateOf<String?>(null) }
    if (phones != null) {
        val revision by phones.groupChanges.collectAsStateWithLifecycle()
        LaunchedEffect(phones, group.id, revision) {
            memberships = phones.memberships()
            names = phones.contacts().names
        }
    }
    val roster = remember(group, memberships, names) { groupRoster(group, memberships, names) }
    val acceptedCount = roster.acceptedCount

    fun changeMembers(success: String, failure: String, action: suspend () -> Unit) {
        if (isMutating) return
        isMutating = true
        feedback = null
        actionError = null
        scope.launch {
            try {
                action()
                haptics?.play(HapticCue.SUCCESS)
                feedback = success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                haptics?.play(HapticCue.ERROR)
                actionError = failure
            } finally {
                isMutating = false
            }
        }
    }

    fun invite(peer: String) {
        if (phones == null) return
        pickingPhone = false
        changeMembers("Invitation sent.", "Couldn’t send the invitation. Try again.") {
            phones.invitePhone(group, peer)
        }
    }

    if (pickingPhone && phones != null) {
        PhoneInviteDialog(displayTitle, roster.invitees, onInvite = ::invite, onDismiss = { pickingPhone = false })
    }
    removing?.takeIf { canManage && it in roster.participants }?.let { target ->
        val label = if (target.member.isAccepted) "Remove Member" else "Cancel Invitation"
        val name = target.member.displayName.ifBlank { "this person" }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("$label?") },
            text = {
                Text(if (target.member.isAccepted) "Remove $name from $displayTitle?"
                    else "Cancel the invitation for $name to join $displayTitle?")
            },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    val phone = target.phone
                    val failure = if (phone != null) "Couldn’t confirm the change on the other phone."
                        else "Couldn’t update this group. Refresh and try again."
                    changeMembers(if (target.member.isAccepted) "Member removed." else "Invitation canceled.", failure) {
                        if (phone != null) requireNotNull(phones).endMembership(phone)
                        else groupRepository.removeMember(group.id, target.member.uid).getOrThrow()
                    }
                }) { Text(label, color = FlashpaperColors.RecordCrimson) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header: Group Avatar + Name + Role
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GroupAvatarTile(
                group = group,
                currentUserUid = currentUserUid,
                isThumbnail = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                val roleText = if (group.isOwned) "Owner" else "Member"
                val countText = if (acceptedCount == 1) "1 member" else "$acceptedCount members"
                Text(
                    text = "$roleText \u00B7 $countText",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (group.isOwned && onEditGroup != null) {
                IconButton(
                    onClick = {
                        haptics?.play(HapticCue.TAP)
                        onEditGroup(group)
                    },
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = "Edit $displayTitle",
                        tint = FlashpaperColors.SelectionBlue,
                    )
                }
            }
        }

        if (group.isOwned && onTapToPair != null) {
            OutlinedButton(
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    onTapToPair(group)
                },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, FlashpaperColors.SelectionBlue.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = FlashpaperColors.SelectionBlue,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Filled.Sensors,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Tap to Pair Nearby",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (phones != null) {
            Button(
                onClick = { pickingPhone = true },
                enabled = !isMutating,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Invite a Paired Phone") }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Members", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (isMutating) LinearProgressIndicator(Modifier.fillMaxWidth())
            feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = FlashpaperColors.SurfaceElevatedDark,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    roster.participants.forEachIndexed { index, participant ->
                        val member = participant.member
                        key(participant.phone != null, member.uid) {
                            if (index > 0) {
                                HorizontalDivider(
                                    color = Color.White.copy(alpha = 0.08f),
                                    modifier = Modifier.padding(start = 64.dp),
                                )
                            }
                            ParticipantRow(
                                member = member,
                                isSelf = participant.phone == null && member.uid == currentUserUid,
                                isPairedPhone = participant.phone != null,
                            ) {
                                if (canManage && !member.isOwner && member.uid != group.ownerUid) {
                                    MemberOptions(
                                        participant = participant,
                                        enabled = !isMutating,
                                        onResend = ::invite,
                                        onRemove = { removing = participant },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val target = roster.tapTarget
            if (phones != null && target != null) {
                OutlinedButton(
                    onClick = {
                        changeMembers("Group tap sent.", "Couldn’t reach every member.") { phones.tapGroup(target) }
                    },
                    enabled = !isMutating,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Send Group Tap") }
            }
        }

        GroupInviteLink(
            group = group,
            groupRepository = groupRepository,
            haptics = haptics,
            canCreate = canManage,
            peerNotifications = phones,
            enabled = !isMutating,
            onLoading = { isMutating = it },
        )

        if (actionError != null) {
            Text(
                text = actionError.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = FlashpaperColors.RecordCrimson,
            )
        }

        // Destructive Footer Action (Owner: Delete Group, Member: Leave Group)
        if (group.isOwned) {
            OutlinedButton(
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    showDeleteDialog = true
                },
                enabled = !isMutating,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, FlashpaperColors.RecordCrimson.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = FlashpaperColors.RecordCrimson,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Delete Group", fontWeight = FontWeight.SemiBold)
            }
        } else {
            OutlinedButton(
                onClick = {
                    haptics?.play(HapticCue.WARNING)
                    showLeaveConfirmation = true
                },
                enabled = !isMutating,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, FlashpaperColors.RecordCrimson.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = FlashpaperColors.RecordCrimson,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                if (isMutating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = FlashpaperColors.RecordCrimson,
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Leave Group", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showLeaveConfirmation) {
        AlertDialog(
            onDismissRequest = {
                haptics?.play(HapticCue.CANCEL)
                showLeaveConfirmation = false
            },
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.85f),
            title = { Text("Leave Group", fontWeight = FontWeight.SemiBold) },
            text = {
                Text("Are you sure you want to leave \"$displayTitle\"? You will need a new invite to rejoin.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showLeaveConfirmation = false
                        haptics?.play(HapticCue.TAP)
                        isMutating = true
                        actionError = null
                        scope.launch {
                            val result = groupRepository.leaveGroup(group.id)
                            haptics?.confirm(result.isSuccess)
                            isMutating = false
                            result.onSuccess {
                                onLeftGroup(group)
                            }.onFailure { err ->
                                actionError = err.localizedMessage ?: "Couldn't leave group."
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.RecordCrimson,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("Leave Group")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        haptics?.play(HapticCue.CANCEL)
                        showLeaveConfirmation = false
                    },
                ) {
                    Text("Cancel", color = Color.White.copy(alpha = 0.8f))
                }
            },
        )
    }

    if (showDeleteDialog) {
        DeleteGroupDialog(
            groupName = displayTitle,
            haptics = haptics,
            onDismiss = { showDeleteDialog = false },
            onConfirmDelete = { confirmation ->
                if (!DeleteGroupValidator.isConfirmationValid(confirmation)) return@DeleteGroupDialog
                showDeleteDialog = false
                haptics?.play(HapticCue.TAP)
                isMutating = true
                actionError = null
                scope.launch {
                    val result = groupRepository.deleteGroup(group.id)
                    haptics?.confirm(result.isSuccess)
                    isMutating = false
                    result.onSuccess {
                        onDeletedGroup(group)
                    }.onFailure { err ->
                        actionError = err.localizedMessage ?: "Couldn't delete group."
                    }
                }
            },
        )
    }
}

@Composable
private fun MemberOptions(
    participant: GroupParticipant,
    enabled: Boolean,
    onResend: (String) -> Unit,
    onRemove: () -> Unit,
) {
    var expanded by remember(participant) { mutableStateOf(false) }
    val member = participant.member
    Box {
        IconButton(enabled = enabled, onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Options for ${member.displayName}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (participant.phone != null && !member.isAccepted) {
                DropdownMenuItem(
                    text = { Text("Resend Invitation") },
                    onClick = {
                        expanded = false
                        onResend(participant.phone.peer)
                    },
                )
            }
            DropdownMenuItem(
                text = {
                    Text(if (member.isAccepted) "Remove Member" else "Cancel Invitation",
                        color = FlashpaperColors.RecordCrimson)
                },
                onClick = {
                    expanded = false
                    onRemove()
                },
            )
        }
    }
}

@Composable
internal fun ParticipantRow(
    member: GroupMember,
    isSelf: Boolean,
    isPairedPhone: Boolean,
    actions: @Composable () -> Unit,
) {
    val initials = remember(member.displayName) {
        GroupMemberGridLayout.initials(member.displayName)
    }
    val displayName = buildString {
        append(member.displayName.ifBlank { "Flashpaper Member" })
        if (isSelf) append(" (You)")
    }
    val badgeText = when {
        member.isOwner -> "Owner"
        isPairedPhone && member.isAccepted -> "Paired phone"
        member.isAccepted -> "Member"
        else -> "Invited"
    }
    val badgeColor = when {
        member.isOwner -> FlashpaperColors.SelectionBlue
        member.isAccepted -> Color.White.copy(alpha = 0.65f)
        else -> FlashpaperColors.EmberGold
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(Color(0xFF47546B)),
            contentAlignment = Alignment.Center,
        ) {
            if (initials.isNotEmpty()) {
                Text(
                    text = initials,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (!member.avatarUrl.isNullOrBlank()) {
                AsyncImage(
                    model = member.avatarUrl,
                    contentDescription = member.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Text(
            text = displayName,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        Spacer(Modifier.width(8.dp))

        Text(
            text = badgeText,
            style = MaterialTheme.typography.labelMedium,
            color = badgeColor,
            fontWeight = FontWeight.Medium,
        )
        actions()
    }
}

@Composable
internal fun GroupInviteLink(
    group: FlashGroup,
    groupRepository: GroupRepository,
    haptics: HapticsEngine?,
    canCreate: Boolean,
    enabled: Boolean,
    onLoading: (Boolean) -> Unit,
    peerNotifications: PeerNotifications? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var shareUrl by remember(group.id, group.shareUrl, group.isReadOnly) {
        mutableStateOf(group.shareUrl?.takeUnless { group.isOwned && group.isReadOnly }?.takeIf { GroupShareLinkFormatter.isValidShareUrl(it) })
    }
    var isLoadingLink by remember(group.id) { mutableStateOf(false) }
    var linkError by remember(group.id) { mutableStateOf<String?>(null) }
    var copiedFeedback by remember(group.id) { mutableStateOf(false) }

    var shareError by remember(group.id) { mutableStateOf<String?>(null) }

    var crossPlatform by remember(group.id) { mutableStateOf(false) }
    var retryPhoneLink by remember(group.id) { mutableStateOf(false) }
    fun loadShareUrl(phoneLink: Boolean) {
        if (canCreate && enabled && !isLoadingLink) {
            retryPhoneLink = phoneLink
            isLoadingLink = true
            onLoading(true)
            linkError = null
            scope.launch {
                try {
                    shareUrl = if (phoneLink) {
                        requireNotNull(peerNotifications).createPhoneLink(group)
                    } else {
                        groupRepository.ensureShareUrl(group.id).getOrThrow()
                    }
                    crossPlatform = phoneLink
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    haptics?.play(HapticCue.ERROR)
                    linkError = if (phoneLink) "Couldn’t create the link. Check your connection and try again."
                        else err.localizedMessage ?: "Couldn't generate group invite link."
                } finally {
                    isLoadingLink = false
                    onLoading(false)
                }
            }
        }
    }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(2_000L)
            copiedFeedback = false
        }
    }

    // A phone invitation should never publish the private group to Firestore.
    // Only generate an Android link when its owner requests one.
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = FlashpaperColors.SurfaceElevatedDark,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Link,
                    contentDescription = null,
                    tint = FlashpaperColors.SelectionBlue,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Invite Link",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }

            if (canCreate && peerNotifications != null) {
                Text(
                    "One person can join from iPhone or Android within 24 hours.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
                Button(onClick = { loadShareUrl(true) }, enabled = enabled && !isLoadingLink) {
                    Text(if (crossPlatform) "Create Another Link" else "Invite iPhone or Android")
                }
                if (crossPlatform) {
                    TextButton(onClick = { loadShareUrl(false) }, enabled = enabled && !isLoadingLink) {
                        Text("Use Android Invite Link")
                    }
                }
            }
            when {
                shareUrl == null && !isLoadingLink && linkError == null -> {
                    if (canCreate) {
                        Text(
                            "Anyone with the link can join on Android.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                        OutlinedButton(onClick = { loadShareUrl(false) }, enabled = enabled) { Text("Create Invite Link") }
                    } else {
                        Text("Ask the owner for an invitation.")
                    }
                }
                isLoadingLink -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(vertical = 4.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = FlashpaperColors.SelectionBlue,
                        )
                        Text(
                            text = "Generating invite link...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                linkError != null -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = linkError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = FlashpaperColors.RecordCrimson,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            enabled = enabled && canCreate,
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                loadShareUrl(retryPhoneLink)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Retry link generation",
                                tint = FlashpaperColors.SelectionBlue,
                            )
                        }
                    }
                }

                shareUrl != null -> {
                    val activeUrl = shareUrl!!
                    Text(
                        text = activeUrl,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = Color.White.copy(alpha = 0.85f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                copyToClipboard(context, activeUrl)
                                haptics?.play(HapticCue.SUCCESS)
                                copiedFeedback = true
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (copiedFeedback) {
                                    FlashpaperColors.ExportSuccessGreen
                                } else {
                                    Color.White
                                },
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = if (copiedFeedback) Icons.Filled.Check else Icons.Filled.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (copiedFeedback) "Copied" else "Copy Link")
                        }

                        Button(
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                shareError = null
                                runCatching {
                                    context.startActivity(
                                        GroupShareLinkFormatter.createShareChooserIntent(group.name, activeUrl),
                                    )
                                }.onFailure {
                                    haptics?.play(HapticCue.ERROR)
                                    shareError = "Unable to open Android share sheet."
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlashpaperColors.SelectionBlue,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Share")
                        }
                    }
                }
            }
        }
    }

    shareError?.let { Text(it, color = FlashpaperColors.RecordCrimson, style = MaterialTheme.typography.bodySmall) }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("Flashpaper Group Invite", text))
}
