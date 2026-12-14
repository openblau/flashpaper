package com.joeblau.flashpaper.core.editor

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GlassCircleSurface
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting

/**
 * UI state for one per-group camera control button (Motion, Weather, Location, or Lock)
 * mirroring Apple's `GroupSensorControls.swift`.
 */
@Immutable
data class CameraSensorControlState(
    val setting: SensorSetting,
    val isEnabled: Boolean = true,
    val isAllowed: Boolean = true,
    val groups: List<FlashGroup> = emptyList(),
    val enabledGroupIds: Set<String> = emptySet(),
) {
    val activeGroups: List<FlashGroup> =
        if (!isAllowed) emptyList() else groups.filter { it.id in enabledGroupIds }

    val isActive: Boolean = activeGroups.isNotEmpty()

    val usesDropdownMenu: Boolean
        get() = groups.size > 1

    val accessibilityLabel: String
        get() = CameraEditorToolOrdering.sensorAccessibilityLabel(setting)

    val menuTitle: String
        get() = CameraEditorToolOrdering.sensorMenuTitle(setting)

    val activeColorArgb: Long
        get() = CameraEditorToolOrdering.sensorActiveColorArgb(setting)

    val accessibilityValue: String
        get() = if (activeGroups.isEmpty()) "Off" else activeGroups.joinToString(", ") { it.name }

    val accessibilityHint: String?
        get() = when {
            !isEnabled && groups.isNotEmpty() -> "Review access in Menu, Sensors"
            groups.size > 1 -> "Choose groups"
            else -> groups.firstOrNull()?.name
        }
}

/**
 * Exact 1:1 floating circular glass control button mirroring Apple's `UIButton.floatButton()`
 * and `CameraOverlayView.setActive(_:on:color:)`:
 *
 * - Tap target: `48dp x 48dp`
 * - Visible glass disc: `40dp x 40dp` (`4dp` inset on all sides, zero scrim, zero shadow)
 * - Glass disc remains permanently untinted; only the symbol vector takes [activeColor] when active.
 * - Plays a `1.5x`-speed up/down icon bounce on state transitions (skipped when reduce motion is on).
 */
@Composable
fun FloatingGlassControlButton(
    icon: ImageVector,
    contentDescription: String,
    isActive: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    stateDescriptionText: String? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val reduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) <= 0f
        }.getOrDefault(false)
    }
    val bounceOffsetPx = remember { Animatable(0f) }
    var hasInitialized by remember { mutableStateOf(false) }

    LaunchedEffect(isActive) {
        if (!hasInitialized) {
            hasInitialized = true
            return@LaunchedEffect
        }
        if (reduceMotion) {
            bounceOffsetPx.snapTo(0f)
            return@LaunchedEffect
        }

        val peakDp = if (isActive) -4.dp else 3.5.dp
        val peakPx = with(density) { peakDp.toPx() }
        bounceOffsetPx.animateTo(
            targetValue = peakPx,
            animationSpec = tween(durationMillis = 100, easing = FastOutSlowInEasing),
        )
        bounceOffsetPx.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = 130, easing = FastOutSlowInEasing),
        )
    }

    val tapTargetSize = CameraEditorPanelMetrics.FLOATING_BUTTON_TAP_TARGET_DP.dp
    val glassDiscSize = CameraEditorPanelMetrics.FLOATING_BUTTON_GLASS_DISC_DP.dp

    Box(
        modifier = modifier
            .size(tapTargetSize)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else 0.42f)
            .semantics {
                this.contentDescription = contentDescription
                if (stateDescriptionText != null) {
                    this.stateDescription = stateDescriptionText
                }
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        GlassCircleSurface(size = glassDiscSize) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isActive) activeColor else Color.White,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer {
                        translationY = bounceOffsetPx.value
                    },
            )
        }
    }
}

/**
 * Full-bleed transparent camera overlay hierarchy mirroring Apple's `CameraOverlayView.swift` (#33):
 *
 * - Isolated `watermarkContainer` holding ONLY [DrawingCanvasView] and [TextOverlayCanvas] so UI
 *   controls and recording progress meters are never rendered into captured watermarks.
 * - Zero-scrim bottom-left `settingsStack` (Motion, Weather, Location) aligned row-for-row with
 *   bottom-right `editorStack` (Lock one row above Text, Music Sync, Draw).
 * - Multi-group dropdown menus on sensor/lock controls when more than 1 group exists.
 * - Conflict-free double-tap camera flip (`activeTool == NONE`) and single-tap dismiss
 *   (`activeTool == TEXT || MUSIC`), plus TalkBack custom actions ("Flip camera", "Cycle camera zoom").
 */
@Composable
fun CameraOverlayScaffold(
    editState: CameraEditState,
    motionControl: CameraSensorControlState,
    weatherControl: CameraSensorControlState,
    locationControl: CameraSensorControlState,
    lockControl: CameraSensorControlState,
    onToggleSensorGroup: (SensorSetting, FlashGroup?) -> Unit,
    onOpenTool: (CameraEditorTool) -> Unit,
    onDismissEditor: () -> Unit,
    onFlipCamera: () -> Unit,
    onCycleZoomPreset: () -> Unit,
    onStrokeCompleted: (InkStroke) -> Unit,
    onTextChanged: (String) -> Unit,
    onTextTransformChanged: (
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) -> Unit,
    modifier: Modifier = Modifier,
    onStrokeStarted: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
    recordingProgressContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val currentOnFlip by rememberUpdatedState(onFlipCamera)
    val currentOnDismiss by rememberUpdatedState(onDismissEditor)
    val currentOnCycleZoom by rememberUpdatedState(onCycleZoomPreset)

    val previewGestureModifier = when (editState.activeTool) {
        CameraEditorTool.NONE -> Modifier.pointerInput(Unit) {
            detectTapGestures(
                onDoubleTap = { currentOnFlip() },
            )
        }

        CameraEditorTool.MUSIC -> Modifier.pointerInput(Unit) {
            detectTapGestures(
                onTap = {
                    haptics?.play(HapticCue.TAP)
                    currentOnDismiss()
                },
            )
        }

        // In TEXT mode single-tap dismiss is wired cleanly alongside transform gestures in TextOverlayCanvas.
        // In DRAW mode touches belong exclusively to DrawingCanvasView.
        CameraEditorTool.TEXT,
        CameraEditorTool.DRAW,
        -> Modifier
    }

    val previewAccessibilityModifier = if (!editState.isEditing) {
        Modifier.semantics {
            contentDescription = "Camera preview"
            customActions = listOf(
                CustomAccessibilityAction(label = "Flip camera") {
                    currentOnFlip()
                    true
                },
                CustomAccessibilityAction(label = "Cycle camera zoom") {
                    currentOnCycleZoom()
                    true
                },
            )
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(previewGestureModifier),
    ) {
        // Dedicated isolated watermark container (drawing ink + text caption ONLY)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(previewAccessibilityModifier),
        ) {
            DrawingCanvasView(
                state = editState.drawing,
                isDrawingEnabled = editState.activeTool == CameraEditorTool.DRAW,
                onStrokeCompleted = onStrokeCompleted,
                onStrokeStarted = onStrokeStarted,
            )

            TextOverlayCanvas(
                state = editState.text,
                isEditingText = editState.activeTool == CameraEditorTool.TEXT,
                onTextChanged = onTextChanged,
                onTransformChanged = onTextTransformChanged,
                onBackgroundTap = if (editState.activeTool == CameraEditorTool.TEXT) {
                    {
                        haptics?.play(HapticCue.TAP)
                        onDismissEditor()
                    }
                } else {
                    null
                },
            )
        }

        // Recording progress bar slot (hidden while editing)
        if (!editState.isEditing && recordingProgressContent != null) {
            recordingProgressContent()
        }

        // Floating glass control stacks (hidden while editing, zero scrim/backdrop)
        if (!editState.isEditing) {
            val edgePadding = CameraEditorPanelMetrics.FLOATING_BUTTON_EDGE_PADDING_DP.dp
            val stackSpacing = CameraEditorPanelMetrics.FLOATING_BUTTON_SPACING_DP.dp

            // Bottom-left settingsStack: Motion, Weather, Location
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = edgePadding, bottom = edgePadding),
                verticalArrangement = Arrangement.spacedBy(stackSpacing),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SensorGlassControlSlot(
                    control = motionControl,
                    onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.MOTION, group) },
                    haptics = haptics,
                )
                SensorGlassControlSlot(
                    control = weatherControl,
                    onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.WEATHER, group) },
                    haptics = haptics,
                )
                SensorGlassControlSlot(
                    control = locationControl,
                    onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.LOCATION, group) },
                    haptics = haptics,
                )
            }

            // Bottom-right editorStack: Lock + [Text, Music Sync, Draw] aligned horizontally with left stack
            val overlayTools = remember(musicLabel) {
                CameraEditorToolOrdering.overlayStackTools(musicLabel)
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = edgePadding, bottom = edgePadding),
                verticalArrangement = Arrangement.spacedBy(stackSpacing),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SensorGlassControlSlot(
                    control = lockControl,
                    onToggleGroup = { group -> onToggleSensorGroup(SensorSetting.LOCK, group) },
                    haptics = haptics,
                )
                overlayTools.forEach { spec ->
                    FloatingGlassControlButton(
                        icon = spec.tool.overlayIcon(),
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
}

@Composable
private fun SensorGlassControlSlot(
    control: CameraSensorControlState,
    onToggleGroup: (FlashGroup?) -> Unit,
    haptics: HapticsEngine?,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Box {
        FloatingGlassControlButton(
            icon = control.setting.sensorIcon(control.isActive),
            contentDescription = control.accessibilityLabel,
            stateDescriptionText = control.accessibilityValue,
            isActive = control.isActive,
            activeColor = Color(control.activeColorArgb),
            enabled = control.isEnabled,
            onClick = {
                if (control.usesDropdownMenu) {
                    menuExpanded = true
                } else {
                    haptics?.play(HapticCue.SELECTION)
                    onToggleGroup(control.groups.firstOrNull())
                }
            },
        )

        if (control.usesDropdownMenu) {
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = FlashpaperColors.SurfaceDark,
            ) {
                Text(
                    text = control.menuTitle,
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                control.groups.forEach { group ->
                    key(group.id) {
                        val checked = control.isAllowed && group.id in control.enabledGroupIds
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = group.name,
                                    color = Color.White,
                                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (checked) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = "Enabled",
                                        tint = Color(control.activeColorArgb),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                menuExpanded = false
                                haptics?.play(HapticCue.SELECTION)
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
 * Exact icon parity with Apple GroupSensorControls.swift:
 * - Weather ALWAYS uses the outline cloud symbol for both off and on states.
 * - Motion switches between walk and running/motion figure.
 * - Location switches between slashed/off pin and solid pin.
 * - Lock switches between unlocked and locked.
 */
internal fun SensorSetting.sensorIcon(active: Boolean): ImageVector = when (this) {
    SensorSetting.MOTION -> if (active) {
        Icons.AutoMirrored.Rounded.DirectionsRun
    } else {
        Icons.AutoMirrored.Rounded.DirectionsWalk
    }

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

private fun CameraEditorTool.overlayIcon(): ImageVector = when (this) {
    CameraEditorTool.TEXT -> Icons.Rounded.TextFields
    CameraEditorTool.MUSIC -> Icons.Rounded.MusicNote
    CameraEditorTool.DRAW -> Icons.Rounded.Draw
    CameraEditorTool.NONE -> Icons.Rounded.Draw
}
