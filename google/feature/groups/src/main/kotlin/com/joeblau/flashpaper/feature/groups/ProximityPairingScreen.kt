package com.joeblau.flashpaper.feature.groups

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.nfc.NfcAdapter
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.StartOffsetType
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Nfc
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.FlashpaperDialog
import com.joeblau.flashpaper.core.design.FlashpaperModalBottomSheet
import com.joeblau.flashpaper.core.design.findActivity
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.pairing.NfcPairingReader
import com.joeblau.flashpaper.core.pairing.PairedMemberEvent
import com.joeblau.flashpaper.core.pairing.PairingJoinResult
import com.joeblau.flashpaper.core.pairing.PairingMode
import com.joeblau.flashpaper.core.pairing.PairingQrCodec
import com.joeblau.flashpaper.core.pairing.PairingState
import com.joeblau.flashpaper.core.pairing.PairingUiSnapshot
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhonePairingIdentity
import com.joeblau.flashpaper.core.pairing.NfcInvitePayload
import com.joeblau.flashpaper.core.pairing.PhonePairingDevice
import com.joeblau.flashpaper.core.pairing.PhonePairingDeviceFactory
import com.joeblau.flashpaper.core.pairing.PhonePairingSession
import com.joeblau.flashpaper.core.pairing.PhonePairingState
import com.joeblau.flashpaper.core.pairing.ProximityPairingCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun requiredPairingPermissions(sdk: Int): List<String> = buildList {
    if (sdk >= 31) {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
        add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    if (sdk >= 33) {
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
        // Android 12 needs coarse and fine location requested together for discovery.
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

enum class PairingPrimaryAction {
    CONFIRM_PHONE,
    JOIN_GROUP,
    OPEN_SETTINGS,
    NONE,
    SEND_INVITE_NOW,
    CREATE_GROUP,
    RETRY,
    DONE,
}

enum class PairingAccent {
    BLUE,
    GREEN,
    ORANGE,
}

enum class PairingIconKind {
    RADAR,
    CLOUD_UPLOAD,
    SEND,
    CLOUD_DOWNLOAD,
    CHECKMARK,
    WARNING,
    CREATE_GROUP,
}

/**
 * Pure-JVM presentation model mirroring every render branch in Apple's
 * `ProximityPairingViewController.swift`.
 */
data class ProximityPairingPresentation(
    val title: String,
    val subtitle: String,
    val distancePill: String? = null,
    val showSpinner: Boolean = false,
    val shouldPulseRadar: Boolean = false,
    val accent: PairingAccent = PairingAccent.BLUE,
    val icon: PairingIconKind = PairingIconKind.RADAR,
    val primaryAction: PairingPrimaryAction = PairingPrimaryAction.NONE,
    val primaryActionLabel: String? = null,
    val pairedSummaryLines: List<String> = emptyList(),
    val showShareQrAction: Boolean = false,
    val showJoinQrAction: Boolean = false,
    val nfcHintText: String? = null,
)

object ProximityPairingPresenter {

    fun formatPairedMemberLines(members: List<PairedMemberEvent>): List<String> =
        members.take(4).map { event ->
            when (val outcome = event.outcome) {
                is PairingJoinResult.Joined -> "\u2713 ${event.displayName} joined"
                is PairingJoinResult.AlreadyMember -> "\u2713 ${event.displayName} is already in this group"
                is PairingJoinResult.Failed -> "\u2715 ${event.displayName}: ${outcome.reason}"
            }
        }

    fun phone(
        state: PhonePairingState,
        hasShareQrFallback: Boolean = false,
    ): ProximityPairingPresentation = when (state) {
        PhonePairingState.Searching -> ProximityPairingPresentation(
            title = "Sharing nearby",
            subtitle = "Open Join Group on the other phone.",
            shouldPulseRadar = true,
            showShareQrAction = hasShareQrFallback,
        )
        PhonePairingState.Discovering -> ProximityPairingPresentation(
            title = "Looking for a group",
            subtitle = "Open Share Group on the other phone and select a group.",
            showJoinQrAction = true,
            shouldPulseRadar = true,
        )
        is PhonePairingState.Verify -> ProximityPairingPresentation(
            title = state.code,
            subtitle = "Check that the codes match on both phones before you pair. Close if they differ.",
            primaryAction = PairingPrimaryAction.CONFIRM_PHONE,
            primaryActionLabel = "Codes Match",
        )
        PhonePairingState.Exchanging -> ProximityPairingPresentation(
            title = "Pairing phones",
            subtitle = "Confirm the code on the other phone to exchange public keys.",
            showSpinner = true,
        )
        is PhonePairingState.Paired -> {
            val row = state.membership
            val done = row == null || row.state == PhoneMembership.State.MEMBER
            val waitingForConfirmation = !done && (state.connecting || (row?.state == PhoneMembership.State.JOINING && !state.failed))
            ProximityPairingPresentation(
                title = row?.title ?: "Invitation sent",
                subtitle = when {
                    row == null -> "Keep Flashpaper open while the other person joins."
                    done -> "You’ve joined this group."
                    state.connecting -> "Connecting to the group owner for confirmation…"
                    state.failed -> "Still connecting — keep Flashpaper open on both phones and try again."
                    row.state == PhoneMembership.State.JOINING -> "Connecting — waiting for confirmation from the group owner."
                    else -> "Join this group to send and receive photos and videos."
                },
                distancePill = when {
                    waitingForConfirmation -> "Connecting…"
                    !done && state.failed -> "Waiting to connect"
                    else -> null
                },
                icon = if (done) PairingIconKind.CHECKMARK else PairingIconKind.RADAR,
                accent = if (done) PairingAccent.GREEN else PairingAccent.BLUE,
                showSpinner = waitingForConfirmation,
                shouldPulseRadar = waitingForConfirmation,
                primaryAction = when {
                    done -> PairingPrimaryAction.DONE
                    state.connecting -> PairingPrimaryAction.NONE
                    else -> PairingPrimaryAction.JOIN_GROUP
                },
                primaryActionLabel = when {
                    done -> "Done"
                    state.connecting -> null
                    row?.state == PhoneMembership.State.JOINING || state.failed -> "Retry"
                    else -> "Join Group"
                },
            )
        }
        is PhonePairingState.Failed -> ProximityPairingPresentation(
            title = "Pairing interrupted",
            subtitle = state.reason,
            icon = PairingIconKind.WARNING,
            accent = PairingAccent.ORANGE,
            primaryAction = PairingPrimaryAction.RETRY,
            primaryActionLabel = "Try Again",
        )
    }

    /**
     * Chooses between the phone-pairing and cloud-pairing presentations. With Nearby denied the phone
     * session never starts, so Exchanging and Paired can only come from a QR or pasted phone-link
     * join; those must stay visible instead of the "Nearby pairing is off" prompt.
     */
    fun screen(
        phone: PhonePairingState,
        snapshot: PairingUiSnapshot,
        selectedMode: PairingMode,
        hasSelectedGroup: Boolean,
        hasAvailableGroups: Boolean,
        isNfcEnabled: Boolean = false,
        nearbyDenied: Boolean = false,
        hasPhoneShareQrFallback: Boolean = false,
    ): ProximityPairingPresentation {
        val phoneOutlivesDenial = phone is PhonePairingState.Failed ||
            phone is PhonePairingState.Exchanging ||
            phone is PhonePairingState.Paired
        if ((!nearbyDenied || phoneOutlivesDenial) && snapshot.state == PairingState.IDLE &&
            (selectedMode == PairingMode.JOIN || hasSelectedGroup)) {
            return this.phone(phone, hasShareQrFallback = hasPhoneShareQrFallback)
        }
        return present(
            snapshot = snapshot,
            selectedMode = selectedMode,
            hasAvailableGroups = hasAvailableGroups,
            isNfcEnabled = isNfcEnabled,
            nearbyDenied = nearbyDenied,
            hasPhoneShareQrFallback = hasPhoneShareQrFallback,
        )
    }

    fun present(
        snapshot: PairingUiSnapshot,
        selectedMode: PairingMode,
        hasAvailableGroups: Boolean,
        isNfcEnabled: Boolean = false,
        nearbyDenied: Boolean = false,
        hasPhoneShareQrFallback: Boolean = false,
    ): ProximityPairingPresentation {
        val summaryLines = formatPairedMemberLines(snapshot.pairedMembers)
        val currentShareUrl = snapshot.shareUrl
        val hasValidShareUrl = hasPhoneShareQrFallback ||
            (!currentShareUrl.isNullOrBlank() && PairingQrCodec.isValidInviteUrl(currentShareUrl))

        if (selectedMode == PairingMode.SHARE && !hasAvailableGroups && snapshot.state == PairingState.IDLE) {
            return ProximityPairingPresentation(
                title = "Create a Group to Share",
                subtitle = "You don't have any groups yet. Create one now and tap two phones together to invite friends.",
                accent = PairingAccent.BLUE,
                icon = PairingIconKind.CREATE_GROUP,
                primaryAction = PairingPrimaryAction.CREATE_GROUP,
                primaryActionLabel = "Create Group",
                pairedSummaryLines = summaryLines,
            )
        }

        if (nearbyDenied && snapshot.state in setOf(PairingState.IDLE, PairingState.SEARCHING)) {
            return ProximityPairingPresentation(
                title = "Nearby pairing is off",
                subtitle = "Allow nearby discovery in Flashpaper’s app permissions, or use a QR code.",
                primaryAction = PairingPrimaryAction.OPEN_SETTINGS,
                primaryActionLabel = "Open Settings",
                icon = PairingIconKind.WARNING,
                accent = PairingAccent.ORANGE,
                showJoinQrAction = selectedMode == PairingMode.JOIN,
                showShareQrAction = selectedMode == PairingMode.SHARE && hasValidShareUrl,
            )
        }

        return when (snapshot.state) {
            PairingState.IDLE -> ProximityPairingPresentation(
                title = if (selectedMode == PairingMode.SHARE) "Sharing \"${snapshot.groupName ?: "Group"}\"" else "Hold Near a Friend's Phone",
                subtitle = if (selectedMode == PairingMode.SHARE) {
                    "Open Join Group on the other phone."
                } else {
                    "Open Share Group on the other phone."
                },
                shouldPulseRadar = true,
                accent = PairingAccent.BLUE,
                icon = PairingIconKind.RADAR,
                pairedSummaryLines = summaryLines,
                showShareQrAction = selectedMode == PairingMode.SHARE && hasValidShareUrl,
                showJoinQrAction = selectedMode == PairingMode.JOIN,
            )

            PairingState.PREPARING_SHARE -> ProximityPairingPresentation(
                title = "Preparing ${snapshot.groupName ?: "Group"}...",
                subtitle = "Setting up Flashpaper share link for nearby pairing.",
                showSpinner = true,
                shouldPulseRadar = true,
                accent = PairingAccent.BLUE,
                icon = PairingIconKind.CLOUD_UPLOAD,
                pairedSummaryLines = summaryLines,
            )

            PairingState.SEARCHING -> {
                val nfcHint = if (isNfcEnabled && !snapshot.uwbAvailable) {
                    if (selectedMode == PairingMode.SHARE) {
                        "NFC tap active \u2014 hold the backs of both phones together"
                    } else {
                        "NFC ready \u2014 tap the back of your friend's phone"
                    }
                } else {
                    null
                }
                if (selectedMode == PairingMode.SHARE) {
                    val title = snapshot.groupName ?: "Group"
                    ProximityPairingPresentation(
                        title = "Sharing \"$title\"",
                        subtitle = "Open Join Group on the other phone.",
                        shouldPulseRadar = true,
                        accent = PairingAccent.BLUE,
                        icon = PairingIconKind.RADAR,
                        pairedSummaryLines = summaryLines,
                        showShareQrAction = hasValidShareUrl,
                        nfcHintText = nfcHint,
                    )
                } else {
                    ProximityPairingPresentation(
                        title = "Hold Near a Friend's Phone",
                        subtitle = "Open Share Group on the other phone.",
                        shouldPulseRadar = true,
                        accent = PairingAccent.BLUE,
                        icon = PairingIconKind.RADAR,
                        pairedSummaryLines = summaryLines,
                        showJoinQrAction = true,
                        nfcHintText = nfcHint,
                    )
                }
            }

            PairingState.NEARBY -> {
                val peerName = snapshot.peer?.displayName ?: snapshot.peerName ?: "Nearby Phone"
                if (!snapshot.isPeerConnected) {
                    val subtitle = if (selectedMode == PairingMode.JOIN && !snapshot.groupName.isNullOrBlank()) {
                        "Found \"${snapshot.groupName}\". Bring the tops of both phones closer."
                    } else {
                        "Hold both phones close together."
                    }
                    ProximityPairingPresentation(
                        title = "Connecting to $peerName...",
                        subtitle = subtitle,
                        showSpinner = true,
                        shouldPulseRadar = true,
                        accent = PairingAccent.BLUE,
                        icon = PairingIconKind.RADAR,
                        pairedSummaryLines = summaryLines,
                        showShareQrAction = selectedMode == PairingMode.SHARE && hasValidShareUrl,
                        showJoinQrAction = selectedMode == PairingMode.JOIN,
                    )
                } else if (selectedMode == PairingMode.SHARE) {
                    val groupTitle = snapshot.groupName ?: "Group"
                    val subtitle = if (snapshot.uwbAvailable) {
                        "Touch the tops of both phones together to add $peerName to \"$groupTitle\"."
                    } else {
                        "Tap below to send the \"$groupTitle\" invite to $peerName."
                    }
                    ProximityPairingPresentation(
                        title = "Connected to $peerName",
                        subtitle = subtitle,
                        distancePill = snapshot.distancePillText,
                        shouldPulseRadar = true,
                        accent = PairingAccent.BLUE,
                        icon = PairingIconKind.RADAR,
                        primaryAction = PairingPrimaryAction.SEND_INVITE_NOW,
                        primaryActionLabel = "Send Invite Now",
                        pairedSummaryLines = summaryLines,
                        showShareQrAction = hasValidShareUrl,
                        nfcHintText = if (isNfcEnabled && !snapshot.uwbAvailable) {
                            "Or tap backs of both phones together with NFC"
                        } else {
                            null
                        },
                    )
                } else {
                    val groupTitle = snapshot.groupName ?: "their group"
                    val subtitle = if (snapshot.uwbAvailable) {
                        "Touch the tops of both phones together to join \"$groupTitle\"."
                    } else {
                        "Waiting for $peerName to send the invite to \"$groupTitle\"."
                    }
                    ProximityPairingPresentation(
                        title = "Connected to $peerName",
                        subtitle = subtitle,
                        distancePill = snapshot.distancePillText,
                        shouldPulseRadar = true,
                        accent = PairingAccent.BLUE,
                        icon = PairingIconKind.RADAR,
                        pairedSummaryLines = summaryLines,
                        showJoinQrAction = true,
                        nfcHintText = if (isNfcEnabled && !snapshot.uwbAvailable) {
                            "Or tap backs of both phones together with NFC"
                        } else {
                            null
                        },
                    )
                }
            }

            PairingState.TAPPED,
            PairingState.EXCHANGING,
            -> {
                if (selectedMode == PairingMode.SHARE) {
                    val peerName = snapshot.peerName ?: "Friend"
                    val groupTitle = snapshot.groupName ?: "Group"
                    ProximityPairingPresentation(
                        title = "Invited $peerName",
                        subtitle = "Sending \"$groupTitle\" over encrypted local pairing...",
                        showSpinner = true,
                        shouldPulseRadar = false,
                        accent = PairingAccent.GREEN,
                        icon = PairingIconKind.SEND,
                        pairedSummaryLines = summaryLines,
                    )
                } else {
                    val groupTitle = snapshot.groupName ?: "Group"
                    val hostName = snapshot.peerName ?: "Friend"
                    ProximityPairingPresentation(
                        title = "Joining \"$groupTitle\"...",
                        subtitle = "Accepting group invite from $hostName.",
                        showSpinner = true,
                        shouldPulseRadar = false,
                        accent = PairingAccent.GREEN,
                        icon = PairingIconKind.CLOUD_DOWNLOAD,
                        pairedSummaryLines = summaryLines,
                    )
                }
            }

            PairingState.JOINED -> {
                val groupTitle = snapshot.groupName ?: "Group"
                val hostName = snapshot.peerName ?: "Friend"
                ProximityPairingPresentation(
                    title = if (snapshot.alreadyMember) "Already in \"$groupTitle\"" else "Joined \"$groupTitle\"!",
                    subtitle = if (snapshot.alreadyMember) {
                        "You're already a member of this group with $hostName."
                    } else {
                        "You're now paired with $hostName and ready to send encrypted taps."
                    },
                    accent = PairingAccent.GREEN,
                    icon = PairingIconKind.CHECKMARK,
                    primaryAction = PairingPrimaryAction.DONE,
                    primaryActionLabel = "Done",
                    pairedSummaryLines = summaryLines,
                )
            }

            PairingState.FAILED -> ProximityPairingPresentation(
                title = "Pairing Interrupted",
                subtitle = snapshot.errorMessage ?: "Unable to complete nearby pairing.",
                accent = PairingAccent.ORANGE,
                icon = PairingIconKind.WARNING,
                primaryAction = PairingPrimaryAction.RETRY,
                primaryActionLabel = "Try Again",
                pairedSummaryLines = summaryLines,
                showShareQrAction = selectedMode == PairingMode.SHARE && hasValidShareUrl,
                showJoinQrAction = selectedMode == PairingMode.JOIN,
            )
        }
    }
}

data class ProximityPairingScreenState(
    val selectedMode: PairingMode = PairingMode.JOIN,
    val selectedGroup: FlashGroup? = null,
    val availableGroups: List<FlashGroup> = emptyList(),
)

internal data class PhonePairingPreparation(
    val publicKey: ByteArray,
    val shareUrl: String?,
)

internal class PhonePairingPreparationException(message: String) : Exception(message)

internal suspend fun preparePhonePairing(
    peerNotifications: PeerNotifications,
    pkiRepository: PkiRepository?,
    sharedGroup: FlashGroup?,
): PhonePairingPreparation {
    try {
        peerNotifications.refresh()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw PhonePairingPreparationException(
            "Couldn’t initialize phone invitations. Check your connection and try again.",
        )
    }

    val publicKey = try {
        pkiRepository?.pairingPublicKey()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (publicKey == null || !PhonePairingIdentity.isValidPublicKey(publicKey)) {
        throw PhonePairingPreparationException(
            "Unlock your account to load your encryption key, then try again.",
        )
    }

    val pairingIdentityReady = try {
        peerNotifications.hasPairingIdentity()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    if (!pairingIdentityReady) {
        throw PhonePairingPreparationException(
            "Sign in with your Google account to pair phones, then try again.",
        )
    }

    val shareUrl = if (sharedGroup == null) {
        null
    } else {
        try {
            validatedGroupInviteUrl(
                peerNotifications.createPhoneLink(sharedGroup),
                peerNotifications::canonicalPhoneLink,
            ) ?: throw PhonePairingPreparationException("The group invitation could not be validated.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: PhonePairingPreparationException) {
            throw error
        } catch (_: Exception) {
            throw PhonePairingPreparationException(
                "Couldn’t prepare this group invitation. Check your connection and try again.",
            )
        }
    }
    return PhonePairingPreparation(publicKey, shareUrl)
}

internal class PairedSessionJoinGate {
    private var activeSession: Any? = null

    fun tryStart(session: Any): Boolean {
        if (activeSession === session) return false
        activeSession = session
        return true
    }

    fun finish(session: Any) {
        if (activeSession === session) activeSession = null
    }
}

internal fun PhonePairingState.Paired.withUpdatedMembership(
    membership: PhoneMembership?,
): PhonePairingState = if (membership == null) {
    PhonePairingState.Failed("This invitation is no longer available. Ask the group owner for a new invitation.")
} else {
    val joined = membership.state == PhoneMembership.State.MEMBER
    PhonePairingState.Paired(
        membership = membership,
        failed = failed && !joined,
        connecting = connecting && !joined,
    )
}

class ProximityPairingViewModel(
    val coordinator: ProximityPairingCoordinator,
    private val ownsCoordinator: Boolean,
    private val groupRepository: GroupRepository,
    private val haptics: HapticsEngine? = null,
    initialGroup: FlashGroup? = null,
    private val appContext: Context,
    private val pkiRepository: PkiRepository?,
    private val peerNotifications: PeerNotifications? = null,
    private val phoneSessionFactory: PhonePairingDeviceFactory? = null,
    initialGroupId: String? = initialGroup?.id,
) : ViewModel() {
    private val _phone = MutableStateFlow<PhonePairingState>(PhonePairingState.Searching)
    val phone = _phone.asStateFlow()
    private val _shareUrl = MutableStateFlow<String?>(null)
    val shareUrl = _shareUrl.asStateFlow()
    private var device: PhonePairingDevice? = null
    // Stands in for [device] after a QR or pasted phone-link join, which never opens a Nearby session,
    // so Retry on that membership can still resend the join request.
    private var linkSession: Any? = null
    private var preparation: Job? = null
    private var joinJob: Job? = null
    private val joinGate = PairedSessionJoinGate()
    private val sessionCommandMutex = Mutex()
    private var commandGeneration = 0L
    private var externalJoinUrl: String? = null
    private var phoneLinkJoinUrl: String? = null

    fun confirmPhone() = device?.confirm()

    private fun currentJoinSession(): Any? = device ?: linkSession

    fun joinGroup() {
        val session = currentJoinSession() ?: return
        val previous = _phone.value as? PhonePairingState.Paired ?: return
        val row = previous.membership ?: return
        val push = peerNotifications
        if (push == null) {
            _phone.value = PhonePairingState.Failed(
                "Phone invitations aren’t available. Sign in again, then try pairing.",
            )
            return
        }
        if (!joinGate.tryStart(session)) return
        val started = run {
            var transitioned = false
            _phone.update { live ->
                val livePaired = live as? PhonePairingState.Paired ?: return@update live
                val liveRow = livePaired.membership ?: return@update live
                if (liveRow.group != row.group || liveRow.peer != row.peer || liveRow.generation != row.generation) {
                    return@update live
                }
                if (liveRow.state == PhoneMembership.State.MEMBER) {
                    return@update PhonePairingState.Paired(membership = liveRow, failed = false, connecting = false)
                }
                transitioned = true
                PhonePairingState.Paired(
                    membership = liveRow.copy(state = PhoneMembership.State.JOINING),
                    failed = false,
                    connecting = true,
                )
            }
            transitioned
        }
        if (!started) {
            joinGate.finish(session)
            return
        }
        joinJob = viewModelScope.launch {
            try {
                val failed = try {
                    push.joinGroup(row)
                    false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    true
                }
                val latest = push.memberships().firstOrNull {
                    it.peer == row.peer && it.group == row.group && !it.owned && it.generation == row.generation
                }
                if (currentJoinSession() === session) {
                    _phone.update { live ->
                        if (currentJoinSession() !== session) return@update live
                        val liveRow = (live as? PhonePairingState.Paired)?.membership
                        if (liveRow != null &&
                            liveRow.peer == row.peer &&
                            liveRow.group == row.group &&
                            liveRow.generation == row.generation &&
                            liveRow.state == PhoneMembership.State.MEMBER
                        ) {
                            return@update PhonePairingState.Paired(
                                membership = liveRow,
                                failed = false,
                                connecting = false,
                            )
                        }
                        when {
                            latest != null -> PhonePairingState.Paired(
                                membership = latest,
                                failed = failed && latest.state != PhoneMembership.State.MEMBER,
                                connecting = false,
                            )
                            failed -> PhonePairingState.Paired(
                                membership = row.copy(state = PhoneMembership.State.JOINING),
                                failed = true,
                                connecting = false,
                            )
                            else -> PhonePairingState.Failed(
                                "This invitation is no longer available. Ask the group owner for a new invitation.",
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (currentJoinSession() === session) {
                    _phone.update { live ->
                        if (currentJoinSession() !== session) return@update live
                        val liveRow = (live as? PhonePairingState.Paired)?.membership
                        if (liveRow != null &&
                            liveRow.peer == row.peer &&
                            liveRow.group == row.group &&
                            liveRow.generation == row.generation &&
                            liveRow.state == PhoneMembership.State.MEMBER
                        ) {
                            PhonePairingState.Paired(membership = liveRow, failed = false, connecting = false)
                        } else {
                            PhonePairingState.Paired(row.copy(state = PhoneMembership.State.JOINING), failed = true, connecting = false)
                        }
                    }
                }
            } finally {
                joinGate.finish(session)
            }
        }
    }

    private fun stopPhone() {
        commandGeneration += 1L
        preparation?.cancel()
        preparation = null
        joinJob?.cancel()
        joinJob = null
        phoneLinkJoinUrl = null
        device?.stop()
        device = null
        linkSession = null
        _shareUrl.value = null
    }


    private var pendingInitialGroupId: String? = initialGroupId?.takeIf { it.isNotBlank() }

    private val resolvedInitialGroup: FlashGroup? = initialGroup
        ?: pendingInitialGroupId?.let { targetId ->
            groupRepository.groups.value.firstOrNull { it.id == targetId && it.isOwned }
        }

    private val _screenState = MutableStateFlow(
        ProximityPairingScreenState(
            selectedMode = if (resolvedInitialGroup != null || pendingInitialGroupId != null) {
                PairingMode.SHARE
            } else {
                PairingMode.JOIN
            },
            selectedGroup = resolvedInitialGroup,
            availableGroups = groupRepository.groups.value,
        ),
    )
    val screenState: StateFlow<ProximityPairingScreenState> = _screenState.asStateFlow()
    val pairingState: StateFlow<PairingUiSnapshot> = coordinator.uiState

    private var nearbyAllowed: Boolean? = null

    fun updateNearbyAccess(granted: Boolean) {
        if (nearbyAllowed == granted) return
        nearbyAllowed = granted
        startActiveMode()
    }

    init {
        syncAvailableGroups(groupRepository.groups.value)

        viewModelScope.launch {
            groupRepository.groups.collect { groups ->
                syncAvailableGroups(groups)
            }
        }
        viewModelScope.launch {
            groupRepository.fetchAllGroups()
        }
    }

    fun selectMode(mode: PairingMode) {
        if (_screenState.value.selectedMode == mode) return
        haptics?.play(HapticCue.SELECTION)
        _screenState.update { it.copy(selectedMode = mode) }
        startActiveMode()
    }

    fun selectGroup(group: FlashGroup) {
        val current = _screenState.value
        if (current.selectedGroup?.id == group.id && current.selectedMode == PairingMode.SHARE) {
            return
        }
        haptics?.play(HapticCue.SELECTION)
        _screenState.update { it.copy(selectedMode = PairingMode.SHARE, selectedGroup = group) }
        startActiveMode()
    }

    fun onNewGroupCreated(group: FlashGroup) {
        _screenState.update { state ->
            val updated = if (state.availableGroups.any { it.id == group.id }) {
                state.availableGroups
            } else {
                state.availableGroups + group
            }
            state.copy(
                selectedMode = PairingMode.SHARE,
                selectedGroup = group,
                availableGroups = updated,
            )
        }
        startActiveMode()
    }

    fun startActiveMode() {
        val canDiscover = nearbyAllowed ?: return
        stopPhone()
        externalJoinUrl = null
        val generation = commandGeneration
        val current = _screenState.value
        val discoverPhone = current.selectedMode == PairingMode.JOIN
        val sharedGroup = current.selectedGroup.takeIf { !discoverPhone && it?.isOwned == true }
        if (!discoverPhone && sharedGroup == null) {
            stopCoordinatorForGeneration(generation)
            return
        }
        val push = peerNotifications
        if (push == null) {
            _phone.value = PhonePairingState.Failed(
                "Phone invitations aren’t available. Sign in again, then try pairing.",
            )
            stopCoordinatorForGeneration(generation)
            return
        }
        _phone.value = if (discoverPhone) PhonePairingState.Discovering else PhonePairingState.Searching
        preparation = viewModelScope.launch {
            try {
                sessionCommandMutex.withLock {
                    if (generation != commandGeneration) return@launch
                    coordinator.stopAndAwait()
                    if ((!canDiscover && discoverPhone) || generation != commandGeneration) return@launch
                    val prepared = preparePhonePairing(push, pkiRepository, sharedGroup)
                    if (generation != commandGeneration) return@launch
                    _shareUrl.value = prepared.shareUrl
                    if (!canDiscover) return@launch
                    val onState: (PhonePairingState) -> Unit = { state ->
                        if (generation == commandGeneration) {
                            _phone.value = state
                            if (state is PhonePairingState.Paired) {
                                viewModelScope.launch { runCatching { push.refresh() } }
                            }
                        }
                    }
                    val newDevice = phoneSessionFactory?.create(
                        viewModelScope,
                        prepared.publicKey,
                        discoverPhone,
                        { push.nearbyOffer(requireNotNull(sharedGroup), it) },
                        push::receiveOffer,
                        push::withdrawNearbyOffer,
                        onState,
                    ) ?: PhonePairingSession(
                        appContext,
                        viewModelScope,
                        prepared.publicKey,
                        discoverPhone,
                        offer = { push.nearbyOffer(requireNotNull(sharedGroup), it) },
                        receiveOffer = push::receiveOffer,
                        withdrawOffer = push::withdrawNearbyOffer,
                        receiveNearbyOffer = push::receiveNearbyOffer,
                        discardJoinerOffer = push::discardProvisionalOffer,
                    ) { state -> onState(state) }
                    if (generation != commandGeneration) {
                        newDevice.stop()
                        return@launch
                    }
                    device = newDevice
                    newDevice.start()
                }
                if (generation != commandGeneration) return@launch
                collectPhoneMembershipUpdates(push, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PhonePairingPreparationException) {
                if (generation != commandGeneration) return@launch
                _shareUrl.value = null
                _phone.value = PhonePairingState.Failed(
                    error.localizedMessage ?: "Couldn’t prepare phone pairing. Try again.",
                )
            } catch (_: Exception) {
                if (generation != commandGeneration) return@launch
                _shareUrl.value = null
                device?.stop()
                device = null
                _phone.value = PhonePairingState.Failed(
                    "Couldn’t start phone pairing. Check your connection and try again.",
                )
            }
        }
    }

    private fun stopCoordinatorForGeneration(generation: Long) {
        preparation = viewModelScope.launch {
            sessionCommandMutex.withLock {
                if (generation == commandGeneration) coordinator.stopAndAwait()
            }
        }
    }

    private suspend fun collectPhoneMembershipUpdates(push: PeerNotifications, generation: Long) {
        push.groupChanges.collect {
            if (generation != commandGeneration) return@collect
            val snapshotPhone = _phone.value as? PhonePairingState.Paired ?: return@collect
            val row = snapshotPhone.membership ?: return@collect
            val next = push.memberships().firstOrNull {
                !it.owned && it.group == row.group && it.peer == row.peer && it.generation == row.generation
            }
            if (generation != commandGeneration) return@collect
            _phone.update { live ->
                if (generation != commandGeneration) return@update live
                val livePaired = live as? PhonePairingState.Paired ?: return@update live
                val liveRow = livePaired.membership ?: return@update live
                if (liveRow.group != row.group || liveRow.peer != row.peer || liveRow.generation != row.generation) {
                    return@update live
                }
                if (liveRow.state == PhoneMembership.State.MEMBER &&
                    next != null &&
                    next.state != PhoneMembership.State.MEMBER
                ) {
                    return@update livePaired
                }
                livePaired.withUpdatedMembership(next)
            }
        }
    }

    fun sendInviteManually() {
        coordinator.sendInviteManually()
    }

    fun canonicalInviteUrl(rawUrl: String): String? =
        canonicalGroupInviteUrl(rawUrl, peerNotifications?.let { it::canonicalPhoneLink })

    fun acceptScannedInvite(rawUrl: String): Boolean {
        val phoneLink = peerNotifications?.canonicalPhoneLink(rawUrl)
        if (phoneLink != null) {
            val push = requireNotNull(peerNotifications)
            // Deduplicate only an in-flight exchange/retry or an already confirmed membership;
            // re-scanning a link while idle in JOINING/INVITED (e.g. after a dropped push) retries it (F084).
            val currentPhone = _phone.value
            val alreadyInFlightOrMember = currentPhone is PhonePairingState.Exchanging ||
                (currentPhone as? PhonePairingState.Paired)?.let {
                    it.connecting || it.membership?.state == PhoneMembership.State.MEMBER
                } == true
            if (phoneLinkJoinUrl == phoneLink && alreadyInFlightOrMember) {
                return true
            }
            stopPhone()
            externalJoinUrl = null
            phoneLinkJoinUrl = phoneLink
            val generation = commandGeneration
            haptics?.play(HapticCue.TAP)
            _screenState.update { it.copy(selectedMode = PairingMode.JOIN) }
            _phone.value = PhonePairingState.Exchanging
            preparation = viewModelScope.launch {
                try {
                    // Retire any QR/NFC coordinator join the same way startExternalJoin does.
                    sessionCommandMutex.withLock {
                        if (generation != commandGeneration) return@launch
                        coordinator.stopAndAwait()
                    }
                    if (generation != commandGeneration) return@launch
                    val joined = push.joinPhoneLink(phoneLink)
                    if (generation != commandGeneration) return@launch
                    linkSession = Any()
                    _phone.value = PhonePairingState.Paired(joined)
                    collectPhoneMembershipUpdates(push, generation)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (generation != commandGeneration) return@launch
                    haptics?.play(HapticCue.ERROR)
                    _phone.value = PhonePairingState.Failed(
                        "This invitation couldn’t be used. Ask for a new invitation, then scan it again.",
                    )
                }
            }
            return true
        }
        val normalized = PairingQrCodec.parseScannedPayload(rawUrl)
        if (normalized == null) {
            haptics?.play(HapticCue.ERROR)
            return false
        }
        _screenState.update { it.copy(selectedMode = PairingMode.JOIN) }
        startExternalJoin(normalized)
        return true
    }

    fun acceptNfcPayload(payload: NfcInvitePayload) {
        val normalized = PairingQrCodec.parseScannedPayload(payload.inviteUrl) ?: run {
            haptics?.play(HapticCue.ERROR)
            return
        }
        _screenState.update { it.copy(selectedMode = PairingMode.JOIN) }
        startExternalJoin(normalized, payload.groupName, payload.hostName)
    }

    private fun startExternalJoin(
        inviteUrl: String,
        groupNameHint: String? = null,
        hostNameHint: String? = null,
    ) {
        if (externalJoinUrl == inviteUrl && coordinator.uiState.value.state in setOf(PairingState.EXCHANGING, PairingState.JOINED)) {
            return
        }
        stopPhone()
        externalJoinUrl = inviteUrl
        val generation = commandGeneration
        preparation = viewModelScope.launch {
            sessionCommandMutex.withLock {
                if (generation != commandGeneration) return@launch
                coordinator.stopAndAwait()
                if (generation != commandGeneration) return@launch
                coordinator.acceptExternalInvite(inviteUrl, groupNameHint, hostNameHint)
            }
        }
    }

    fun stopSession() {
        stopPhone()
        externalJoinUrl = null
        nearbyAllowed = null
        val generation = commandGeneration
        preparation = viewModelScope.launch {
            sessionCommandMutex.withLock {
                if (generation == commandGeneration) coordinator.stopAndAwait()
            }
        }
    }

    private fun syncAvailableGroups(all: List<FlashGroup>) {
        val groups = all.filter { it.isOwned }
        val prev = _screenState.value
        val pendingTarget = pendingInitialGroupId?.let { targetId ->
            groups.firstOrNull { it.id == targetId }?.also { pendingInitialGroupId = null }
        }
        val refreshedSelected = pendingTarget
            ?: prev.selectedGroup?.let { sel ->
                groups.firstOrNull { it.id == sel.id }
            }
            ?: groups.firstOrNull()

        _screenState.update {
            it.copy(
                availableGroups = groups,
                selectedGroup = refreshedSelected,
            )
        }

        if (_screenState.value.selectedMode == PairingMode.SHARE &&
            prev.selectedGroup?.id != refreshedSelected?.id
        ) {
            startActiveMode()
        }
    }

    override fun onCleared() {
        stopPhone()
        if (ownsCoordinator) {
            coordinator.close()
        } else {
            coordinator.stop()
        }
    }

    class Factory(
        private val context: Context,
        private val pairingCloudRepository: PairingCloudRepository,
        private val groupRepository: GroupRepository,
        private val haptics: HapticsEngine? = null,
        private val pkiRepository: PkiRepository? = null,
        private val peerNotifications: PeerNotifications? = null,
        private val userRepository: UserRepository? = null,
        private val messageRepository: MessageRepository? = null,
        private val initialGroup: FlashGroup? = null,
        private val externalCoordinator: ProximityPairingCoordinator? = null,
        private val initialGroupId: String? = initialGroup?.id,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val coordinator = externalCoordinator ?: ProximityPairingCoordinator(
                context = context.applicationContext,
                pairingCloudRepository = pairingCloudRepository,
                haptics = haptics,
                pkiRepository = pkiRepository,
                groupRepository = groupRepository,
                userRepository = userRepository,
                messageRepository = messageRepository,
            )
            return ProximityPairingViewModel(
                coordinator = coordinator,
                ownsCoordinator = externalCoordinator == null,
                groupRepository = groupRepository,
                haptics = haptics,
                initialGroup = initialGroup,
                appContext = context.applicationContext,
                pkiRepository = pkiRepository,
                peerNotifications = peerNotifications,
                initialGroupId = initialGroupId,
            ) as T
        }
    }
}

/**
 * Dedicated Tap-to-Pair modal screen mirroring Apple's `ProximityPairingViewController.swift`:
 * - Top-edge radial proximity bloom (`TopProximityGlow`) animated by critically damped spring.
 * - `Join Group` / `Share Group` segmented switcher + horizontal group selector pills & inline `+ New` creation.
 * - Concentric dual-ring radar pulse waves (`1800ms`, `450ms` inner phase offset, Reduce Motion safe).
 * - Live UWB distance readout pill, multi-zone haptics, and non-UWB manual send.
 * - Android-native **NFC HCE / ISO-DEP Tap** (automatic Reader Mode in Join, HCE active in Share)
 *   and one-tap **QR Code** show/scan fallback modal sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProximityPairingScreen(
    pairingCloudRepository: PairingCloudRepository,
    groupRepository: GroupRepository,
    haptics: HapticsEngine? = null,
    pkiRepository: PkiRepository? = null,
    peerNotifications: PeerNotifications? = null,
    userRepository: UserRepository? = null,
    messageRepository: MessageRepository? = null,
    currentUserUid: String? = null,
    initialGroup: FlashGroup? = null,
    externalCoordinator: ProximityPairingCoordinator? = null,
    onRequestCameraQrScan: (((String) -> Unit) -> Unit)? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    initialGroupId: String? = initialGroup?.id,
) {
    val context = LocalContext.current
    // Freeze the initial group identifier for the lifetime of this destination so NavHost exit
    // transitions or parent recompositions can never allocate a second ViewModel in JOIN mode (F182).
    val frozenInitialGroupId = remember { initialGroupId?.takeIf { it.isNotBlank() } ?: initialGroup?.id }
    val viewModelKey = "proximity_pairing_${frozenInitialGroupId ?: "join"}"
    val viewModel: ProximityPairingViewModel = viewModel(
        key = viewModelKey,
        factory = remember(
            pairingCloudRepository,
            groupRepository,
            haptics,
            peerNotifications,
            pkiRepository,
            userRepository,
            messageRepository,
            frozenInitialGroupId,
            externalCoordinator,
        ) {
            ProximityPairingViewModel.Factory(
                context = context,
                peerNotifications = peerNotifications,
                pairingCloudRepository = pairingCloudRepository,
                groupRepository = groupRepository,
                haptics = haptics,
                pkiRepository = pkiRepository,
                userRepository = userRepository,
                messageRepository = messageRepository,
                initialGroup = initialGroup,
                externalCoordinator = externalCoordinator,
                initialGroupId = frozenInitialGroupId,
            )
        },
    )

    val screenState by viewModel.screenState.collectAsStateWithLifecycle()
    val snapshot by viewModel.pairingState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val required = remember { requiredPairingPermissions(Build.VERSION.SDK_INT) }
    fun hasNearbyAccess() = required.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    var nearbyDenied by remember { mutableStateOf(false) }
    var checkedNearby by remember { mutableStateOf(false) }
    fun refreshAccess() {
        val granted = hasNearbyAccess()
        nearbyDenied = !granted
        checkedNearby = true
        viewModel.updateNearbyAccess(granted)
    }

    val requestNearby = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshAccess() }

    LaunchedEffect(viewModel) {
        if (hasNearbyAccess()) {
            refreshAccess()
        } else {
            val permissions = required.toMutableList()
            if (Build.VERSION.SDK_INT >= 31 && context.packageManager.hasSystemFeature(PackageManager.FEATURE_UWB)) {
                // Optional. Manual pairing remains available if ranging is denied.
                permissions.add(Manifest.permission.UWB_RANGING)
            }
            requestNearby.launch(permissions.toTypedArray())
        }
    }
    LifecycleResumeEffect(viewModel) {
        if (checkedNearby || hasNearbyAccess()) refreshAccess()
        onPauseOrDispose { }
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.stopSession() }
    }

    val nfcAdapter = remember(context) {
        runCatching { NfcAdapter.getDefaultAdapter(context) }.getOrNull()
    }
    val isNfcEnabled = remember(nfcAdapter) {
        runCatching { nfcAdapter?.isEnabled == true }.getOrDefault(false)
    }
    val reduceMotion = remember(context) { isReduceMotionEnabled(context) }

    var showInlineGroupEditor by remember { mutableStateOf(false) }
    var showShareQrSheet by remember { mutableStateOf(false) }
    var showJoinQrSheet by remember { mutableStateOf(false) }

    // Enable Android NFC Reader Mode automatically while in Join mode for non-UWB tap-to-pair.
    DisposableEffect(nfcAdapter, isNfcEnabled, screenState.selectedMode) {
        val activity = context.findActivity()
        if (nfcAdapter != null && isNfcEnabled && activity != null && screenState.selectedMode == PairingMode.JOIN) {
            val callback = NfcAdapter.ReaderCallback { tag ->
                scope.launch(Dispatchers.IO) {
                    val result = NfcPairingReader.readInvite(tag)
                    withContext(Dispatchers.Main) {
                        result.onSuccess { payload ->
                            viewModel.acceptNfcPayload(payload)
                        }.onFailure {
                            haptics?.play(HapticCue.ERROR)
                        }
                    }
                }
            }
            val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
            runCatching { nfcAdapter.enableReaderMode(activity, callback, flags, null) }
            onDispose {
                runCatching { nfcAdapter.disableReaderMode(activity) }
            }
        } else {
            onDispose { }
        }
    }

    val phone by viewModel.phone.collectAsStateWithLifecycle()
    val phoneShareUrl by viewModel.shareUrl.collectAsStateWithLifecycle()
    val presentation = remember(
        phone,
        phoneShareUrl,
        snapshot,
        screenState.selectedMode,
        screenState.availableGroups.size,
        isNfcEnabled,
        nearbyDenied,
    ) {
        ProximityPairingPresenter.screen(
            phone = phone,
            snapshot = snapshot,
            selectedMode = screenState.selectedMode,
            hasSelectedGroup = screenState.selectedGroup != null,
            hasAvailableGroups = screenState.availableGroups.isNotEmpty(),
            isNfcEnabled = isNfcEnabled,
            nearbyDenied = nearbyDenied,
            hasPhoneShareQrFallback = phoneShareUrl != null,
        )
    }

    val targetAccentColor = when (presentation.accent) {
        PairingAccent.BLUE -> FlashpaperColors.SelectionBlue
        PairingAccent.GREEN -> FlashpaperColors.ExportSuccessGreen
        PairingAccent.ORANGE -> Color(0xFFFF9500)
    }
    val accentColorState = animateColorAsState(
        targetValue = targetAccentColor,
        animationSpec = tween(220),
        label = "pairingAccentColor",
    )

    val proximityBloom = when (snapshot.state) {
        PairingState.TAPPED,
        PairingState.EXCHANGING,
        PairingState.JOINED,
        -> 1.0f
        PairingState.NEARBY -> if (snapshot.isPeerConnected) snapshot.proximityBloom.coerceIn(0f, 1f) else 0f
        else -> 0f
    }

    val targetGlowAlpha = 0.20f + (0.80f * proximityBloom)
    val targetGlowScale = if (reduceMotion) 1.0f else 1.0f + (0.35f * proximityBloom)
    val targetBadgeScale = if (reduceMotion) 1.0f else 1.0f + (0.14f * proximityBloom)

    val animatedGlowAlphaState = animateFloatAsState(
        targetValue = targetGlowAlpha,
        animationSpec = if (reduceMotion) tween(200) else spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "topGlowAlpha",
    )
    val animatedGlowScaleState = animateFloatAsState(
        targetValue = targetGlowScale,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "topGlowScale",
    )
    val animatedBadgeScaleState = animateFloatAsState(
        targetValue = targetBadgeScale,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "iconBadgeScale",
    )

    val handleClose: () -> Unit = {
        haptics?.play(HapticCue.CANCEL)
        onDismiss()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark),
    ) {
        // Top-Edge Radial Proximity Bloom (exact Apple TopProximityGlowView geometry & stops)
        TopProximityGlow(
            tintColorState = accentColorState,
            glowAlphaState = animatedGlowAlphaState,
            glowScaleState = animatedGlowScaleState,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            text = "Tap to Pair",
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = handleClose) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Close",
                                tint = Color.White,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = Color.Transparent,
                    ),
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .navigationBarsPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
                ) {
                    PairingMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = screenState.selectedMode == mode,
                            onClick = { viewModel.selectMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index, PairingMode.entries.size),
                            icon = {},
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = FlashpaperColors.SelectionBlue,
                                activeContentColor = Color.White,
                                inactiveContainerColor = FlashpaperColors.SurfaceDark,
                                inactiveContentColor = Color.White.copy(alpha = 0.78f),
                            ),
                        ) {
                            Text(when (mode) {
                                PairingMode.JOIN -> "Join Group"
                                PairingMode.SHARE -> "Share Group"
                            })
                        }
                    }
                }

                // Horizontal Group Selector Pills (visible only in Share Group mode)
                AnimatedVisibility(visible = screenState.selectedMode == PairingMode.SHARE) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 14.dp)
                            .height(40.dp),
                        contentPadding = PaddingValues(horizontal = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items(screenState.availableGroups, key = { it.id }) { group ->
                            val isSelected = group.id == screenState.selectedGroup?.id
                            val label = group.name.ifBlank { "Group" }
                            Surface(
                                onClick = { viewModel.selectGroup(group) },
                                shape = CircleShape,
                                color = if (isSelected) {
                                    FlashpaperColors.SelectionBlue
                                } else {
                                    FlashpaperColors.SurfaceElevatedDark
                                },
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                )
                            }
                        }

                        item(key = "new_group_pill") {
                            Surface(
                                onClick = {
                                    haptics?.play(HapticCue.TAP)
                                    showInlineGroupEditor = true
                                },
                                shape = CircleShape,
                                color = FlashpaperColors.SurfaceDark,
                                border = BorderStroke(1.dp, FlashpaperColors.SelectionBlue.copy(alpha = 0.45f)),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Add,
                                        contentDescription = null,
                                        tint = FlashpaperColors.SelectionBlue,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "New",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = FlashpaperColors.SelectionBlue,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                // Concentric Dual-Ring Radar Stage (210dp x 210dp)
                PairingRadarStage(
                    accentColorState = accentColorState,
                    icon = resolvePairingIcon(presentation.icon),
                    badgeScaleState = animatedBadgeScaleState,
                    shouldPulse = presentation.shouldPulseRadar && !reduceMotion,
                )

                Spacer(Modifier.height(24.dp))

                // Status Readout Stack (distance pill, spinner, title, subtitle, NFC hint, paired history)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!presentation.distancePill.isNullOrBlank()) {
                        PairingDistancePill(
                            text = presentation.distancePill,
                            accentColorState = accentColorState,
                        )
                    }

                    if (presentation.showSpinner) {
                        PairingAccentSpinner(accentColorState = accentColorState)
                    }

                    Text(
                        text = presentation.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )

                    Text(
                        text = presentation.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    if (!presentation.nfcHintText.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(FlashpaperColors.SurfaceDark)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Nfc,
                                contentDescription = null,
                                tint = FlashpaperColors.SelectionBlue,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = presentation.nfcHintText,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.85f),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    if (presentation.pairedSummaryLines.isNotEmpty()) {
                        Text(
                            text = presentation.pairedSummaryLines.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = FlashpaperColors.ExportSuccessGreen,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                // Non-UWB QR Fallback Trigger Strip
                if (presentation.showShareQrAction || presentation.showJoinQrAction) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 28.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (presentation.showShareQrAction) {
                            OutlinedButton(
                                onClick = {
                                    haptics?.play(HapticCue.TAP)
                                    showShareQrSheet = true
                                },
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.QrCode2,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Show QR Code")
                            }
                        } else if (presentation.showJoinQrAction) {
                            OutlinedButton(
                                onClick = {
                                    haptics?.play(HapticCue.TAP)
                                    showJoinQrSheet = true
                                },
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.QrCodeScanner,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Scan QR Code")
                            }
                        }
                    }
                }

                // Primary Bottom Action Button (52dp height, exact Apple layout)
                if (presentation.primaryAction != PairingPrimaryAction.NONE &&
                    !presentation.primaryActionLabel.isNullOrBlank()
                ) {
                    val buttonBg = if (presentation.primaryAction == PairingPrimaryAction.DONE) {
                        FlashpaperColors.ExportSuccessGreen
                    } else {
                        FlashpaperColors.SelectionBlue
                    }
                    Button(
                        onClick = {
                            when (presentation.primaryAction) {
                                PairingPrimaryAction.NONE -> Unit
                                PairingPrimaryAction.CONFIRM_PHONE -> viewModel.confirmPhone()
                                PairingPrimaryAction.JOIN_GROUP -> viewModel.joinGroup()
                                PairingPrimaryAction.OPEN_SETTINGS -> context.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                                )
                                PairingPrimaryAction.SEND_INVITE_NOW -> viewModel.sendInviteManually()
                                PairingPrimaryAction.CREATE_GROUP -> {
                                    haptics?.play(HapticCue.TAP)
                                    showInlineGroupEditor = true
                                }
                                PairingPrimaryAction.RETRY -> {
                                    haptics?.play(HapticCue.TAP)
                                    viewModel.startActiveMode()
                                }
                                PairingPrimaryAction.DONE -> handleClose()
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = buttonBg,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 28.dp, end = 28.dp, bottom = 20.dp)
                            .height(52.dp),
                    ) {
                        Text(
                            text = presentation.primaryActionLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                } else {
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

    // Inline Group Editor modal (preserves active coordinator session underneath)
    if (showInlineGroupEditor) {
        FlashpaperDialog(
            onDismissRequest = { showInlineGroupEditor = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            GroupEditorScreen(
                groupRepository = groupRepository,
                existingGroup = null,
                haptics = haptics,
                currentUserUid = currentUserUid,
                onDismiss = { showInlineGroupEditor = false },
                onSaved = { createdGroup ->
                    showInlineGroupEditor = false
                    viewModel.onNewGroupCreated(createdGroup)
                },
            )
        }
    }

    // Host Share QR Code Modal Sheet
    if (showShareQrSheet) {
        val shareUrl = (phoneShareUrl ?: snapshot.shareUrl)?.takeIf { viewModel.canonicalInviteUrl(it) != null }
        if (shareUrl != null) {
            ShareQrFallbackSheet(
                groupName = snapshot.groupName ?: screenState.selectedGroup?.name ?: "Flashpaper Group",
                inviteUrl = shareUrl,
                haptics = haptics,
                normalizePayload = viewModel::canonicalInviteUrl,
                onDismiss = { showShareQrSheet = false },
            )
        } else {
            showShareQrSheet = false
        }
    }

    // Joiner QR Scan / Photo Decode / Paste Modal Sheet
    if (showJoinQrSheet) {
        JoinQrFallbackSheet(
            haptics = haptics,
            onRequestCameraQrScan = onRequestCameraQrScan,
            normalizePayload = viewModel::canonicalInviteUrl,
            onInviteSubmitted = { rawUrl ->
                viewModel.acceptScannedInvite(rawUrl)
            },
            onDismiss = { showJoinQrSheet = false },
        )
    }
}

@Composable
private fun PairingDistancePill(
    text: String,
    accentColorState: State<Color>,
) {
    val accentColor = accentColorState.value
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = accentColor.copy(alpha = 0.14f),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = accentColor,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun PairingAccentSpinner(
    accentColorState: State<Color>,
) {
    CircularProgressIndicator(
        modifier = Modifier.size(22.dp),
        strokeWidth = 2.5.dp,
        color = accentColorState.value,
    )
}

@Composable
private fun TopProximityGlow(
    tintColorState: State<Color>,
    glowAlphaState: State<Float>,
    glowScaleState: State<Float>,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(240.dp)
            .offset(y = (-90).dp)
            .graphicsLayer {
                val scale = glowScaleState.value
                scaleX = scale * 1.1f
                scaleY = scale
                alpha = glowAlphaState.value.coerceIn(0f, 1f)
            }
            .drawBehind {
                val tintColor = tintColorState.value
                val radius = maxOf(size.width * 1.1f, size.height) * 0.65f
                drawRect(
                    brush = Brush.radialGradient(
                        0.0f to tintColor.copy(alpha = 0.65f),
                        0.48f to tintColor.copy(alpha = 0.22f),
                        1.0f to Color.Transparent,
                        center = Offset(size.width * 0.5f, size.height * 0.25f),
                        radius = radius.coerceAtLeast(1f),
                    ),
                )
            },
    )
}

@Composable
private fun PairingRadarStage(
    accentColorState: State<Color>,
    icon: ImageVector,
    badgeScaleState: State<Float>,
    shouldPulse: Boolean,
) {
    val easeOut = remember { Easing { fraction -> FastOutSlowInEasing.transform(fraction) } }

    val outerScaleState: State<Float>
    val outerAlphaState: State<Float>
    val innerScaleState: State<Float>
    val innerAlphaState: State<Float>

    if (shouldPulse) {
        val transition = rememberInfiniteTransition(label = "pairingRadarPulse")
        outerScaleState = transition.animateFloat(
            initialValue = 0.92f,
            targetValue = 1.24f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1800, easing = easeOut),
                repeatMode = RepeatMode.Restart,
            ),
            label = "outerRingScale",
        )
        outerAlphaState = transition.animateFloat(
            initialValue = 0.75f,
            targetValue = 0.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1800, easing = easeOut),
                repeatMode = RepeatMode.Restart,
            ),
            label = "outerRingAlpha",
        )
        innerScaleState = transition.animateFloat(
            initialValue = 0.96f,
            targetValue = 1.16f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1800, easing = easeOut),
                repeatMode = RepeatMode.Restart,
                initialStartOffset = StartOffset(offsetMillis = 450, offsetType = StartOffsetType.FastForward),
            ),
            label = "innerRingScale",
        )
        innerAlphaState = transition.animateFloat(
            initialValue = 0.85f,
            targetValue = 0.15f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1800, easing = easeOut),
                repeatMode = RepeatMode.Restart,
                initialStartOffset = StartOffset(offsetMillis = 450, offsetType = StartOffsetType.FastForward),
            ),
            label = "innerRingAlpha",
        )
    } else {
        outerScaleState = remember { mutableFloatStateOf(1.0f) }
        outerAlphaState = remember { mutableFloatStateOf(0.40f) }
        innerScaleState = remember { mutableFloatStateOf(1.0f) }
        innerAlphaState = remember { mutableFloatStateOf(0.70f) }
    }

    Box(
        modifier = Modifier.size(210.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Outer Pulse Ring (196dp) — runs 100% in graphicsLayer + drawBehind with zero recompositions
        Box(
            modifier = Modifier
                .size(196.dp)
                .graphicsLayer {
                    val s = outerScaleState.value
                    scaleX = s
                    scaleY = s
                    alpha = outerAlphaState.value
                }
                .drawBehind {
                    val accent = accentColorState.value
                    val strokePx = 2.dp.toPx()
                    drawCircle(color = accent.copy(alpha = 0.06f))
                    drawCircle(
                        color = accent.copy(alpha = 0.35f),
                        radius = (size.minDimension - strokePx) * 0.5f,
                        style = Stroke(width = strokePx),
                    )
                },
        )

        // Inner Pulse Ring (148dp)
        Box(
            modifier = Modifier
                .size(148.dp)
                .graphicsLayer {
                    val s = innerScaleState.value
                    scaleX = s
                    scaleY = s
                    alpha = innerAlphaState.value
                }
                .drawBehind {
                    val accent = accentColorState.value
                    val strokePx = 2.dp.toPx()
                    drawCircle(color = accent.copy(alpha = 0.12f))
                    drawCircle(
                        color = accent.copy(alpha = 0.55f),
                        radius = (size.minDimension - strokePx) * 0.5f,
                        style = Stroke(width = strokePx),
                    )
                },
        )

        // Center Icon Badge (104dp)
        Box(
            modifier = Modifier
                .size(104.dp)
                .graphicsLayer {
                    val s = badgeScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .drawBehind {
                    val accent = accentColorState.value
                    val strokePx = 1.5.dp.toPx()
                    drawCircle(color = accent.copy(alpha = 0.18f))
                    drawCircle(
                        color = accent.copy(alpha = 0.55f),
                        radius = (size.minDimension - strokePx) * 0.5f,
                        style = Stroke(width = strokePx),
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            PairingBadgeIcon(
                icon = icon,
                accentColorState = accentColorState,
            )
        }
    }
}

@Composable
private fun PairingBadgeIcon(
    icon: ImageVector,
    accentColorState: State<Color>,
) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = accentColorState.value,
        modifier = Modifier.size(48.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareQrFallbackSheet(
    groupName: String,
    inviteUrl: String,
    haptics: HapticsEngine?,
    normalizePayload: (String) -> String?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var copied by remember { mutableStateOf(false) }

    val qrImageBitmap by produceState<ImageBitmap?>(initialValue = null, inviteUrl) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                PairingQrCodec.encodeBitmap(
                    inviteUrl,
                    sizePx = 512,
                    normalizePayload = normalizePayload,
                ).asImageBitmap()
            }.getOrNull()
        }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000L)
            copied = false
        }
    }

    FlashpaperModalBottomSheet(
        onDismissRequest = {
            haptics?.play(HapticCue.CANCEL)
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Join \"$groupName\"",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "Have your friend scan this QR code or open the invite link.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.White,
                modifier = Modifier.size(236.dp),
            ) {
                val readyQr = qrImageBitmap
                if (readyQr != null) {
                    Image(
                        bitmap = readyQr,
                        contentDescription = "Group Invite QR Code",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.5.dp,
                            color = FlashpaperColors.SelectionBlue,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = android.content.ClipData.newPlainText("Group Invite", inviteUrl)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                        clipboard?.setPrimaryClip(clip)
                        haptics?.play(HapticCue.SUCCESS)
                        copied = true
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (copied) FlashpaperColors.ExportSuccessGreen else Color.White,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (copied) "Copied" else "Copy Link")
                }

                Button(
                    onClick = {
                        haptics?.play(HapticCue.TAP)
                        runCatching {
                            context.startActivity(
                                GroupShareLinkFormatter.createShareChooserIntent(groupName, inviteUrl),
                            )
                        }.onFailure { haptics?.play(HapticCue.ERROR) }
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
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Share Link")
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JoinQrFallbackSheet(
    haptics: HapticsEngine?,
    onRequestCameraQrScan: (((String) -> Unit) -> Unit)?,
    normalizePayload: (String) -> String?,
    onInviteSubmitted: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var linkInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun submitAndDismissIfValid(rawUrl: String, failureMessage: String) {
        if (onInviteSubmitted(rawUrl)) {
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        } else {
            errorMessage = failureMessage
        }
    }

    val qrPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeQrInviteFromUri(context, uri, normalizePayload)
            }
            if (decoded != null) {
                submitAndDismissIfValid(decoded, "Invalid Flashpaper invite QR code.")
            } else {
                haptics?.play(HapticCue.ERROR)
                errorMessage = "No valid Flashpaper invite QR code found in this image."
            }
        }
    }

    FlashpaperModalBottomSheet(
        onDismissRequest = {
            haptics?.play(HapticCue.CANCEL)
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Join via QR or Invite Link",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Text(
                text = "Scan a friend's group QR code or paste a Flashpaper invite link.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (onRequestCameraQrScan != null) {
                Button(
                    onClick = {
                        haptics?.play(HapticCue.TAP)
                        onRequestCameraQrScan { scanned ->
                            submitAndDismissIfValid(
                                scanned,
                                "Scanned QR code is not a valid Flashpaper group invite.",
                            )
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.SelectionBlue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Filled.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Scan QR with Camera")
                }
            }

            OutlinedButton(
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    errorMessage = null
                    qrPhotoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Filled.Photo,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Decode QR from Photo")
            }

            OutlinedTextField(
                value = linkInput,
                onValueChange = {
                    linkInput = it
                    errorMessage = null
                },
                placeholder = { Text("https://flashpaper.joeblau.com/invite/...") },
                singleLine = true,
                isError = errorMessage != null,
                supportingText = errorMessage?.let { msg ->
                    { Text(msg, color = FlashpaperColors.RecordCrimson) }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = FlashpaperColors.SelectionBlue,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.24f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val primaryClip = clipboard?.primaryClip
                        val clipText = if (primaryClip != null && primaryClip.itemCount > 0) {
                            primaryClip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        } else {
                            ""
                        }
                        if (clipText.isNotBlank()) {
                            haptics?.play(HapticCue.TAP)
                            linkInput = clipText.trim()
                            errorMessage = null
                        } else {
                            haptics?.play(HapticCue.WARNING)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Paste")
                }

                Button(
                    onClick = {
                        submitAndDismissIfValid(
                            linkInput,
                            "Enter a valid Flashpaper group invite link.",
                        )
                    },
                    enabled = linkInput.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.SelectionBlue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Join Group")
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

private fun resolvePairingIcon(kind: PairingIconKind): ImageVector = when (kind) {
    PairingIconKind.RADAR -> Icons.Filled.Sensors
    PairingIconKind.CLOUD_UPLOAD -> Icons.Filled.CloudUpload
    PairingIconKind.SEND -> Icons.AutoMirrored.Filled.Send
    PairingIconKind.CLOUD_DOWNLOAD -> Icons.Filled.CloudDownload
    PairingIconKind.CHECKMARK -> Icons.Filled.CheckCircle
    PairingIconKind.WARNING -> Icons.Filled.Warning
    PairingIconKind.CREATE_GROUP -> Icons.Filled.Groups
}

private fun isReduceMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f) == 0f
}.getOrDefault(false)

private fun decodeQrInviteFromUri(
    context: Context,
    uri: Uri,
    normalizePayload: (String) -> String?,
): String? = runCatching {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sampleSize = 1
    while (bounds.outWidth / (sampleSize * 2) >= 1024 && bounds.outHeight / (sampleSize * 2) >= 1024) {
        sampleSize *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val bitmap = resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, opts)
    } ?: return@runCatching null
    try {
        PairingQrCodec.decodeBitmap(bitmap, normalizePayload)
    } finally {
        bitmap.recycle()
    }
}.getOrNull()
