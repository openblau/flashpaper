package com.joeblau.flashpaper.feature.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.outlined.WbCloudy
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.CameraEditorPanelMetrics
import com.joeblau.flashpaper.core.editor.CameraEditorToolOrdering
import com.joeblau.flashpaper.core.editor.CameraSensorControlState
import com.joeblau.flashpaper.core.editor.FloatingGlassControlButton
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.SensorSettingsMetadata

/**
 * Pure interaction mode for a per-group camera sensor or lock control button.
 * Mirrors Apple `GroupSensorControls.swift`:
 * - 0 groups (or disabled) -> [Disabled]
 * - 1 group -> [DirectToggle] toggles that group directly on tap
 * - 2+ groups -> [OpenGroupMenu] opens per-group checklist dropdown menu
 */
sealed interface SensorControlInteraction {
    data object Disabled : SensorControlInteraction
    data class DirectToggle(val group: FlashGroup) : SensorControlInteraction
    data class OpenGroupMenu(val groups: List<FlashGroup>) : SensorControlInteraction
}

fun resolveSensorControlInteraction(control: CameraSensorControlState): SensorControlInteraction =
    when {
        !control.isEnabled || control.groups.isEmpty() -> SensorControlInteraction.Disabled
        control.groups.size == 1 -> SensorControlInteraction.DirectToggle(control.groups.first())
        else -> SensorControlInteraction.OpenGroupMenu(control.groups)
    }

/**
 * Camera floating control stacks mirroring `GroupSensorControls.swift` & `CameraOverlayView.swift` 1:1:
 *
 * - Bottom-left `settingsStack` (`12.dp` inset, `16.dp` spacing):
 *   1. Motion Activity (Yellow `#FFD60A`)
 *   2. Local Weather (Green `#30D158`, outline cloud icon in both states)
 *   3. Location (Mint `#63E6E2`)
 * - Bottom-right `editorStack` (`12.dp` inset, `16.dp` spacing, bottom-aligned row-for-row):
 *   1. Lock / Keep Edits (Purple `#BF5AF2`) — sits one row above the 3 aligned editor rows
 *   2. Text (Pink `#FF2EA3`) — aligned with Motion
 *   3. Music Sync (Red `#FF3B30`) — aligned with Weather
 *   4. Draw (Orange `#FF9500`) — aligned with Location
 *
 * Zero scrim, zero backdrop, untinted circular glass discs (`40.dp` disc inside `48.dp` tap target).
 * Hidden while any editor tool (`TEXT`, `MUSIC`, `DRAW`) is open.
 */
@Composable
fun GroupSensorControlsOverlay(
    editState: CameraEditState,
    motionControl: CameraSensorControlState,
    weatherControl: CameraSensorControlState,
    locationControl: CameraSensorControlState,
    lockControl: CameraSensorControlState,
    onToggleSensorGroup: (SensorSetting, FlashGroup?) -> Unit,
    onOpenTool: (CameraEditorTool) -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
) {
    if (editState.isEditing) return

    val edgePadding = CameraEditorPanelMetrics.FLOATING_BUTTON_EDGE_PADDING_DP.dp
    val stackSpacing = CameraEditorPanelMetrics.FLOATING_BUTTON_SPACING_DP.dp
    val overlayTools = remember(musicLabel) {
        CameraEditorToolOrdering.overlayStackTools(musicLabel)
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Bottom-left sensor stack: Motion, Weather, Location
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = edgePadding, bottom = edgePadding),
            verticalArrangement = Arrangement.spacedBy(stackSpacing),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CameraSensorControlButton(
                control = motionControl,
                onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.MOTION, group) },
            )
            CameraSensorControlButton(
                control = weatherControl,
                onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.WEATHER, group) },
            )
            CameraSensorControlButton(
                control = locationControl,
                onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.LOCATION, group) },
            )
        }

        // Bottom-right creative stack: Lock + [Text, Music Sync, Draw]
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = edgePadding, bottom = edgePadding),
            verticalArrangement = Arrangement.spacedBy(stackSpacing),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CameraSensorControlButton(
                control = lockControl,
                onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.LOCK, group) },
            )
            overlayTools.forEach { spec ->
                FloatingGlassControlButton(
                    icon = spec.tool.creativeControlIcon(),
                    contentDescription = spec.label,
                    isActive = editState.isToolActiveBadge(spec.tool),
                    activeColor = Color(spec.activeColorArgb),
                    onClick = {
                        haptics?.play(HapticCue.TAP)
                        onOpenTool(spec.tool)
                    },
                )
            }
        }
    }
}

@Composable
private fun CameraSensorControlButton(
    control: CameraSensorControlState,
    onToggleGroup: (FlashGroup?) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val interaction = remember(control.isEnabled, control.groups) {
        resolveSensorControlInteraction(control)
    }
    val activeColor = Color(control.activeColorArgb)

    Box {
        FloatingGlassControlButton(
            icon = control.setting.cameraSensorIcon(active = control.isActive),
            contentDescription = control.accessibilityLabel,
            stateDescriptionText = control.accessibilityValue,
            isActive = control.isActive,
            activeColor = activeColor,
            enabled = control.isEnabled,
            onClick = {
                when (interaction) {
                    SensorControlInteraction.Disabled -> Unit
                    is SensorControlInteraction.DirectToggle -> onToggleGroup(interaction.group)
                    is SensorControlInteraction.OpenGroupMenu -> menuExpanded = true
                }
            },
        )

        if (interaction is SensorControlInteraction.OpenGroupMenu) {
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = FlashpaperColors.SurfaceDark,
            ) {
                Text(
                    text = SensorSettingsMetadata.menuTitle(control.setting),
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                interaction.groups.forEach { group ->
                    key(group.id) {
                        val isChecked = control.isAllowed && group.id in control.enabledGroupIds
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = group.name,
                                    color = Color.White,
                                    fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (isChecked) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = "Enabled",
                                        tint = activeColor,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleGroup(group)
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Explicit first-time sharing consent dialog for Motion, Weather, and Location sensors,
 * matching Apple's `SensorSharingPrompt` copy 1:1.
 */
@Composable
fun SensorConsentDialog(
    consent: PendingSensorConsent?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (consent == null) return
    val accentColor = Color(CameraEditorToolOrdering.sensorActiveColorArgb(consent.setting))

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = Color.White.copy(alpha = 0.82f),
        icon = {
            Icon(
                imageVector = consent.setting.cameraSensorIcon(active = true),
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = consent.prompt.title,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Text(
                text = consent.prompt.formattedMessage(consent.access),
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = consent.prompt.actionLabel,
                    color = accentColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = consent.prompt.cancelLabel,
                    color = Color.White.copy(alpha = 0.72f),
                )
            }
        },
    )
}

internal fun SensorSetting.cameraSensorIcon(active: Boolean): ImageVector = when (this) {
    SensorSetting.MOTION -> if (active) {
        Icons.AutoMirrored.Rounded.DirectionsRun
    } else {
        Icons.AutoMirrored.Rounded.DirectionsWalk
    }

    // Apple parity: Weather ALWAYS renders the outline cloud symbol for both off and on states.
    SensorSetting.WEATHER -> Icons.Outlined.WbCloudy

    SensorSetting.LOCATION -> if (active) {
        Icons.Rounded.LocationOn
    } else {
        Icons.Rounded.LocationOff
    }

    SensorSetting.LOCK -> if (active) {
        Icons.Rounded.Lock
    } else {
        Icons.Rounded.LockOpen
    }
}

private fun CameraEditorTool.creativeControlIcon(): ImageVector = when (this) {
    CameraEditorTool.TEXT -> Icons.Rounded.TextFields
    CameraEditorTool.MUSIC -> Icons.Rounded.MusicNote
    CameraEditorTool.DRAW -> Icons.Rounded.Draw
    CameraEditorTool.NONE -> Icons.Rounded.Draw
}
