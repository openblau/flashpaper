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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.outlined.WbCloudy
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.FlipCameraIos
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.GlassCircleSurface
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting

/**
 * UI state for one per-group camera sensor (Motion, Weather or Location)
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
    fun isOnFor(group: FlashGroup): Boolean = isEnabled && isAllowed && group.id in enabledGroupIds

    val activeGroups: List<FlashGroup> = groups.filter(::isOnFor)

    val isActive: Boolean = activeGroups.isNotEmpty()

    val activeColorArgb: Long
        get() = CameraEditorToolOrdering.sensorActiveColorArgb(setting)

    val accessibilityValue: String
        get() = if (activeGroups.isEmpty()) "Off" else activeGroups.joinToString(", ") { it.name }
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
 * - One Sensors button at bottom left and a row of editor controls at bottom right.
 * - Conflict-free double-tap camera flip (`activeTool == NONE`) and single-tap dismiss
 *   (`activeTool == TEXT || MUSIC`), plus TalkBack custom actions ("Flip camera", "Cycle camera zoom").
 */
@Composable
fun CameraOverlayScaffold(
    editState: CameraEditState,
    onOpenSensors: () -> Unit,
    onOpenTool: (CameraEditorTool) -> Unit,
    onDismissEditor: () -> Unit,
    onFlipCamera: () -> Unit,
    onCycleZoomPreset: () -> Unit,
    onStrokeCompleted: (InkStroke) -> Unit,
    referenceWidthDp: Float,
    onTextChanged: (String, Int) -> Unit,
    onTextTransformChanged: (
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) -> Unit,
    modifier: Modifier = Modifier,
    onStrokeStarted: (() -> Unit)? = null,
    onStrokeCancelled: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
    isRecording: Boolean = false,
    onTextEdited: ((text: String, lineCount: Int, editRevision: Long) -> Unit)? = null,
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
                onStrokeCancelled = onStrokeCancelled,
                referenceWidthDp = referenceWidthDp,
            )

            TextOverlayCanvas(
                state = editState.text,
                isEditingText = editState.activeTool == CameraEditorTool.TEXT,
                onTextChanged = onTextChanged,
                onTextEdited = onTextEdited,
                onTransformChanged = onTextTransformChanged,
                captionResetRevision = editState.captionResetRevision,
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

        CameraFloatingControls(
            editState = editState,
            onOpenSensors = onOpenSensors,
            onOpenTool = onOpenTool,
            onFlipCamera = onFlipCamera,
            haptics = haptics,
            musicLabel = musicLabel,
            isRecording = isRecording,
        )
    }
}

@Composable
fun CameraFloatingControls(
    editState: CameraEditState,
    onOpenSensors: () -> Unit,
    onOpenTool: (CameraEditorTool) -> Unit,
    onFlipCamera: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
    isRecording: Boolean = false,
) {
    if (editState.isEditing) return
    val edgePadding = CameraEditorPanelMetrics.FLOATING_BUTTON_EDGE_PADDING_DP.dp
    val target = CameraEditorPanelMetrics.FLOATING_BUTTON_TAP_TARGET_DP.dp
    val overlayTools = remember(musicLabel) { CameraEditorToolOrdering.barTools(musicLabel) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val step = (maxWidth - edgePadding * 2 - target) / (overlayTools.size + 1)
        val stackSpacing = (step - target).coerceIn(0.dp, CameraEditorPanelMetrics.FLOATING_BUTTON_SPACING_DP.dp)
        if (!isRecording) {
            FloatingGlassControlButton(
                icon = Icons.Rounded.Sensors,
                contentDescription = "Sensors",
                isActive = false,
                activeColor = Color.White,
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    onOpenSensors()
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = edgePadding, bottom = edgePadding),
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = edgePadding, bottom = edgePadding),
            horizontalArrangement = Arrangement.spacedBy(stackSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isRecording) {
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
            FloatingGlassControlButton(
                icon = Icons.Rounded.FlipCameraIos,
                contentDescription = "Flip camera",
                isActive = false,
                activeColor = Color.White,
                onClick = onFlipCamera,
            )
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
fun SensorSetting.sensorIcon(active: Boolean): ImageVector = when (this) {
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
