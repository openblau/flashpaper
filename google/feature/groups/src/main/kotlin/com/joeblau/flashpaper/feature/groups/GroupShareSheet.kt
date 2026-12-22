package com.joeblau.flashpaper.feature.groups

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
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
import androidx.compose.material3.OutlinedButton
import com.joeblau.flashpaper.core.design.FlashpaperModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.addLastModifiedToFileCacheKey
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.visualizePopupTouches
import com.joeblau.flashpaper.core.haptics.confirm
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.pairing.PairingQrCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Pure-JVM share message formatter and validator for verified App Links and direct phone invitations.
 */
internal fun canonicalGroupInviteUrl(
    rawUrl: String,
    canonicalPhoneLink: ((String) -> String?)? = null,
): String? = canonicalPhoneLink?.invoke(rawUrl) ?: PairingQrCodec.parseScannedPayload(rawUrl)

/**
 * Validates a newly created invitation and returns it unchanged, so the group and admin
 * preview labels on direct phone links survive Copy and Share. Canonicalization is only a gate.
 */
internal fun validatedGroupInviteUrl(
    rawUrl: String,
    canonicalPhoneLink: ((String) -> String?)? = null,
): String? = rawUrl.takeIf { canonicalGroupInviteUrl(it, canonicalPhoneLink) != null }

object GroupShareLinkFormatter {

    fun isValidShareUrl(
        url: String?,
        canonicalPhoneLink: ((String) -> String?)? = null,
    ): Boolean = url != null && canonicalGroupInviteUrl(url, canonicalPhoneLink) != null

    fun formatShareSubject(groupName: String): String {
        val cleanName = groupName.trim().ifEmpty { "Flashpaper Group" }
        return "Join \"$cleanName\" on Flashpaper"
    }

    fun formatShareText(groupName: String, inviteUrl: String): String {
        val cleanName = groupName.trim().ifEmpty { "Flashpaper Group" }
        return "Join my Flashpaper group \"$cleanName\": $inviteUrl"
    }

    /** One message for a group chat, with a numbered single-use link for each person. */
    fun formatBatchShareText(groupName: String, inviteUrls: List<String>): String {
        val cleanName = groupName.trim().ifEmpty { "Flashpaper Group" }
        return "Join my Flashpaper group \"$cleanName\". Each link works for one person, so take one nobody else has used:\n\n" +
            inviteUrls.withIndex().joinToString("\n\n") { (index, url) -> "${index + 1}. $url" }
    }

    fun createShareChooserIntent(groupName: String, inviteUrl: String): Intent =
        createTextChooserIntent(groupName, formatShareText(groupName, inviteUrl))

    fun createTextChooserIntent(groupName: String, text: String): Intent {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, formatShareSubject(groupName))
            putExtra(Intent.EXTRA_TEXT, text)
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

/** The relay accepts 90 requests a minute from one phone. This leaves room for everything else it sends. */
internal const val MAX_BATCH_INVITE_LINKS = 20

/** Creates one single-use link for each person. A failure keeps and returns the links that already exist. */
internal suspend fun createInviteLinks(count: Int, create: suspend () -> String): List<String> {
    val links = mutableListOf<String>()
    repeat(count.coerceIn(1, MAX_BATCH_INVITE_LINKS)) {
        try {
            links += create()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (links.isEmpty()) throw error
            return links
        }
    }
    return links
}

/** Member management, nearby pairing and single-use group invitations. */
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
    val busy = remember(group.id) { mutableStateOf(false) }

    BusyModalBottomSheet(
        busy = busy.value,
        onDismiss = {
            haptics?.play(HapticCue.CANCEL)
            onDismiss()
        },
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) { hideAndThen ->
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

/**
 * Shared busy-guarded [FlashpaperModalBottomSheet] wrapper (F095).
 * Always pairs:
 * 1. `confirmValueChange = { !isBusy }` to block drag-to-dismiss while a mutation is in flight.
 * 2. [BlockBackWhile]`(isBusy)` inside the sheet dialog window so Android 13+ predictive Back
 *    (`PRIORITY_OVERLAY`) intercepts Back before Material3's sheet callback can slide it hidden.
 * 3. Re-showing the sheet via `sheetState.show()` if `onDismissRequest` fires while busy so an
 *    invisible full-screen dialog window can never stay mounted swallowing touches.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BusyModalBottomSheet(
    busy: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    contentColor: Color = contentColorFor(containerColor),
    content: @Composable ColumnScope.(hideAndThen: (() -> Unit) -> Unit) -> Unit,
) {
    val isBusy by rememberUpdatedState(busy)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !isBusy },
    )
    val hideAndThen: (() -> Unit) -> Unit = { action ->
        if (!isBusy) {
            scope.launch {
                sheetState.hide()
                if (!sheetState.isVisible) action()
            }
        }
    }

    FlashpaperModalBottomSheet(
        onDismissRequest = {
            if (!isBusy) {
                latestOnDismiss()
            } else {
                // Material may already have animated the sheet away (e.g. its own API 33+ back
                // callback ignores confirmValueChange). Bring it back rather than leaving an
                // invisible dialog window that swallows touches.
                scope.launch { sheetState.show() }
            }
        },
        modifier = modifier,
        sheetState = sheetState,
        containerColor = containerColor,
        contentColor = contentColor,
    ) {
        BlockBackWhile(isBusy)
        content(hideAndThen)
    }
}

/**
 * Swallows Back while [enabled]. Inside a Material3 ModalBottomSheet on API 33+, the sheet's own
 * OnBackInvokedCallback is registered after the dialog's OnBackPressedDispatcher, so a plain
 * BackHandler never sees Back there; an overlay-priority callback runs before both.
 */
@Composable
internal fun BlockBackWhile(enabled: Boolean) {
    BackHandler(enabled = enabled) { }
    if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val view = LocalView.current
        DisposableEffect(view) {
            val dispatcher = view.findOnBackInvokedDispatcher()
            val callback = OnBackInvokedCallback { }
            dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
            onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
        }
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

    BlockBackWhile(isMutating)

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
                completeMembershipOperation(action)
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

    fun invite(peers: List<String>) {
        if (phones == null || isMutating) return
        peers.singleOrNull()?.let { return invite(it) }
        pickingPhone = false
        isMutating = true
        feedback = null
        actionError = null
        scope.launch {
            try {
                var failed = emptyList<String>()
                completeMembershipOperation { failed = invitePhones(peers) { phones.invitePhone(group, it) } }
                haptics?.play(if (failed.isEmpty()) HapticCue.SUCCESS else HapticCue.ERROR)
                if (failed.isEmpty()) {
                    feedback = "${peers.size} invitations sent."
                } else {
                    val missed = failed.joinToString { names[it] ?: "Paired phone" }
                    actionError = "Sent ${peers.size - failed.size} of ${peers.size}. Couldn’t reach $missed. Try again."
                }
            } finally {
                isMutating = false
            }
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
            ) { Text("Invite Paired Phones") }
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

        if (phones != null) {
            GroupInviteLink(
                group = group,
                haptics = haptics,
                enabled = !isMutating,
                onLoading = { isMutating = it },
                createInviteLink = phones::createPhoneLink,
                canonicalPhoneLink = phones::canonicalPhoneLink,
            )
        }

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
                        if (isMutating) return@Button
                        showLeaveConfirmation = false
                        haptics?.play(HapticCue.TAP)
                        isMutating = true
                        actionError = null
                        scope.launch {
                            try {
                                val result = leaveGroupFromSheet(groupRepository, group.id)
                                haptics?.confirm(result.isSuccess)
                                result.onSuccess {
                                    // Clear busy first so the sheet is allowed to close before the callback runs.
                                    isMutating = false
                                    onLeftGroup(group)
                                }.onFailure { err ->
                                    actionError = err.localizedMessage ?: "Couldn't leave group."
                                }
                            } finally {
                                isMutating = false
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
                if (isMutating || !DeleteGroupValidator.isConfirmationValid(confirmation)) return@DeleteGroupDialog
                showDeleteDialog = false
                haptics?.play(HapticCue.TAP)
                isMutating = true
                actionError = null
                scope.launch {
                    try {
                        val result = deleteGroupFromSheet(groupRepository, group.id)
                        haptics?.confirm(result.isSuccess)
                        result.onSuccess {
                            // Clear busy first so the sheet is allowed to close before the callback runs.
                            isMutating = false
                            onDeletedGroup(group)
                        }.onFailure { err ->
                            actionError = err.localizedMessage ?: "Couldn't delete group."
                        }
                    } finally {
                        isMutating = false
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
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.visualizePopupTouches(),
        ) {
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
            val memberAvatarUrl = AvatarUrlSecurity.sanitizeRemoteOrInlineAvatarUrl(member.avatarUrl)
            if (!memberAvatarUrl.isNullOrBlank()) {
                val context = LocalContext.current
                val avatarRequest = remember(context, memberAvatarUrl) {
                    ImageRequest.Builder(context)
                        .data(memberAvatarUrl)
                        .addLastModifiedToFileCacheKey(true)
                        .build()
                }
                AsyncImage(
                    model = avatarRequest,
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
    haptics: HapticsEngine?,
    enabled: Boolean,
    onLoading: (Boolean) -> Unit,
    createInviteLink: suspend (FlashGroup) -> String,
    canonicalPhoneLink: ((String) -> String?)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember(group.id) { mutableStateOf(false) }
    var error by remember(group.id) { mutableStateOf<String?>(null) }
    var invitation by remember(group.id) { mutableStateOf<String?>(null) }
    var batch by remember(group.id) { mutableStateOf(emptyList<String>()) }
    var opened by remember(group.id) { mutableStateOf(emptySet<String>()) }
    var choosingCount by remember(group.id) { mutableStateOf(false) }

    fun share(text: String) {
        haptics?.play(HapticCue.TAP)
        runCatching {
            context.startActivity(GroupShareLinkFormatter.createTextChooserIntent(group.name, text))
        }.onFailure {
            haptics?.play(HapticCue.ERROR)
            error = "Unable to open Android share sheet."
        }
    }

    fun create(count: Int) {
        if (loading) return
        loading = true
        onLoading(true)
        error = null
        scope.launch {
            try {
                val links = createInviteLinks(count) {
                    validatedGroupInviteUrl(createInviteLink(group), canonicalPhoneLink)
                        ?: error("The invitation could not be validated.")
                }
                opened = emptySet()
                if (count == 1) invitation = links.single() else batch = links
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                haptics?.play(HapticCue.ERROR)
                error = if (count == 1) "Couldn’t create the link. Check your connection and try again."
                    else "Couldn’t create the links. Check your connection and try again."
            } finally {
                loading = false
                onLoading(false)
            }
        }
    }

    if (batch.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { batch = emptyList() },
            title = { Text("${batch.size} one-time invites") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Send a different link to each person. A checkmark shows the links you’ve opened.")
                    batch.forEachIndexed { index, url ->
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                opened = opened + url
                                share(GroupShareLinkFormatter.formatShareText(group.name, url))
                            },
                        ) {
                            Icon(
                                if (url in opened) Icons.Filled.Check else Icons.Filled.Share,
                                contentDescription = if (url in opened) "Opened" else null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Link ${index + 1}", modifier = Modifier.weight(1f))
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { share(GroupShareLinkFormatter.formatBatchShareText(group.name, batch)) }) {
                    Text("Share All")
                }
            },
            confirmButton = { TextButton(onClick = { batch = emptyList() }) { Text("Done") } },
        )
    }

    invitation?.let { url ->
        AlertDialog(
            onDismissRequest = { invitation = null },
            title = { Text("One-time invite") },
            text = { Text(url, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            dismissButton = {
                TextButton(onClick = {
                    copyToClipboard(context, url)
                    haptics?.play(HapticCue.SUCCESS)
                    invitation = null
                }) { Text("Copy Link") }
            },
            confirmButton = {
                TextButton(onClick = {
                    invitation = null
                    haptics?.play(HapticCue.TAP)
                    runCatching {
                        context.startActivity(GroupShareLinkFormatter.createShareChooserIntent(group.name, url))
                    }.onFailure {
                        haptics?.play(HapticCue.ERROR)
                        error = "Unable to open Android share sheet."
                    }
                }) { Text("Share") }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Button(
            enabled = enabled && !loading,
            modifier = Modifier.fillMaxWidth(),
            onClick = { create(1) },
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(if (loading) "Creating link…" else "Invite Link")
        }
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(
                enabled = enabled && !loading,
                modifier = Modifier.fillMaxWidth(),
                onClick = { choosingCount = true },
            ) { Text("Invite Several People") }
            DropdownMenu(
                expanded = choosingCount,
                onDismissRequest = { choosingCount = false },
                modifier = Modifier.visualizePopupTouches(),
            ) {
                for (count in listOf(2, 3, 5, 10, MAX_BATCH_INVITE_LINKS)) {
                    DropdownMenuItem(
                        text = { Text("$count people") },
                        onClick = {
                            choosingCount = false
                            create(count)
                        },
                    )
                }
            }
        }
        Text(
            "Each link works once on iPhone or Android and expires in 24 hours. Invite Several People creates a separate link for each person. Encrypted flashes use iCloud or Google Drive. Anyone with the storage link can download ciphertext. Only members receive the key.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.7f),
        )
        error?.let { Text(it, color = FlashpaperColors.RecordCrimson, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("Flashpaper Group Invite", text)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}
