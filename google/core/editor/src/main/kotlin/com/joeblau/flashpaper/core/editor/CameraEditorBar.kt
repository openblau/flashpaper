package com.joeblau.flashpaper.core.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GlassPillSurface
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

private val EditorBarSegmentShape = RoundedCornerShape(19.dp)

/**
 * Unified floating keyboard-accessory / docked tool-switching bar mirroring Apple's
 * `CameraEditorBar.swift`. Shared by both `:feature:camera` (`musicLabel = "Music Sync"`)
 * and `:feature:messages` (`musicLabel = "Music"`).
 *
 * - Displays tools left-to-right in canonical order: Draw, Music, Text.
 * - Keeps segmented tool icons permanently white regardless of selection state.
 * - Tap the selected Draw tab for brush options and undo controls.
 * - Prominent capsule "Done" button returns to capture mode (`CameraEditorTool.NONE`).
 */
@Composable
fun CameraEditorBar(
    activeTool: CameraEditorTool,
    onSelectTool: (CameraEditorTool) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
    onToggleBrushOptions: () -> Unit,
    brushOptionsVisible: Boolean,
    haptics: HapticsEngine? = null,
) {
    if (activeTool == CameraEditorTool.NONE) return

    val tools = remember(musicLabel) { CameraEditorToolOrdering.barTools(musicLabel) }
    val barHeight = CameraEditorPanelMetrics.EDITOR_BAR_HEIGHT_DP.dp

    Row(
        modifier = modifier
            .widthIn(max = CameraEditorPanelMetrics.EDITOR_BAR_MAX_WIDTH_DP.dp)
            .fillMaxWidth()
            .padding(horizontal = CameraEditorPanelMetrics.EDITOR_BAR_HORIZONTAL_MARGIN_DP.dp),
        horizontalArrangement = Arrangement.spacedBy(
            CameraEditorPanelMetrics.EDITOR_BAR_ITEM_SPACING_DP.dp,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left-to-right 3-segment tool picker (Draw, Music, Text) with always-white icons
        GlassPillSurface(
            modifier = Modifier
                .weight(1f)
                .height(barHeight),
            cornerRadius = 22.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tools.forEach { spec ->
                    val isSelected = spec.tool == activeTool
                    val showOptions = isSelected && spec.tool == CameraEditorTool.DRAW
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(EditorBarSegmentShape)
                            .background(
                                if (isSelected) Color.White.copy(alpha = 0.24f) else Color.Transparent,
                            )
                            .semantics {
                                contentDescription = spec.label
                                selected = isSelected
                            }
                            .clickable(
                                role = Role.Tab,
                                onClickLabel = if (showOptions) {
                                    if (brushOptionsVisible) "Hide brush options" else "Show brush options"
                                } else null,
                            ) {
                                if (showOptions) {
                                    haptics?.play(HapticCue.SELECTION)
                                    onToggleBrushOptions()
                                } else if (!isSelected) {
                                    haptics?.play(HapticCue.SELECTION)
                                    onSelectTool(spec.tool)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = spec.tool.editorBarIcon(),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                        if (showOptions) {
                            Icon(
                                imageVector = Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp)
                                    .size(16.dp).rotate(if (brushOptionsVisible) 180f else 0f),
                            )
                        }
                    }
                }
            }
        }

        // Prominent glass capsule "Done" button (height >= 44dp, non-wrapping)
        Surface(
            modifier = Modifier
                .heightIn(min = barHeight)
                .clip(CircleShape)
                .semantics { contentDescription = "Done" }
                .clickable(role = Role.Button) {
                    haptics?.play(HapticCue.TAP)
                    onDone()
                },
            shape = CircleShape,
            color = FlashpaperColors.SelectionBlue,
            border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.28f)),
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = barHeight)
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Done",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * Unified single-host docked editor container matching Apple's `CameraViewController` +
 * `CameraOverlayView` keyboard-height panel switching engine:
 *
 * - Measures a docked IME's usable bounds when Text editing is open and reuses that height for
 *   Draw and Music panels while the viewport is unchanged (falling back to Apple's `347dp`/`328dp`
 *   50%-capped formula if Draw or Music is opened directly before the IME appears).
 * - Sends drawing toolbar actions through [onDrawingAction] as `(DrawingState) -> DrawingState`
 *   transforms. Hosts must apply them to their CURRENT drawing inside one state update.
 * - Invokes [onLeaveMusicPanel] before leaving [CameraEditorTool.MUSIC] so any active song preview
 *   pauses cleanly.
 * - Keeps [CameraEditorBar] anchored `10dp` above the active IME or docked input panel with zero
 *   vertical jump across mode switches.
 */
@Composable
fun CameraEditorDock(
    editState: CameraEditState,
    onSelectTool: (CameraEditorTool) -> Unit,
    onDone: () -> Unit,
    onDrawingAction: (transform: (DrawingState) -> DrawingState) -> Unit,
    musicPanelContent: @Composable (panelHeightDp: Float) -> Unit,
    modifier: Modifier = Modifier,
    musicLabel: String = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
    haptics: HapticsEngine? = null,
    onLeaveMusicPanel: (() -> Unit)? = null,
    swatches: List<SwatchColor> = EditorSwatchColors.ALL,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val currentOnLeaveMusicPanel by rememberUpdatedState(onLeaveMusicPanel)

    var measuredImeHeightDp by remember { mutableStateOf<Float?>(null) }
    var measuredImeWidthDp by remember { mutableStateOf<Float?>(null) }
    var measuredImeViewportHeightDp by remember { mutableStateOf<Float?>(null) }
    var previousTool by remember { mutableStateOf(editState.activeTool) }
    var brushOptionsVisible by remember(editState.activeTool) { mutableStateOf(false) }

    LaunchedEffect(editState.activeTool) {
        if (previousTool == CameraEditorTool.MUSIC && editState.activeTool != CameraEditorTool.MUSIC) {
            currentOnLeaveMusicPanel?.invoke()
        }
        if (editState.activeTool != CameraEditorTool.TEXT) {
            keyboardController?.hide()
        }
        previousTool = editState.activeTool
    }

    if (!editState.isEditing) return

    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val imeInsets = WindowInsets.ime
    val navBarInsets = WindowInsets.navigationBars

    // Toolbar actions are dispatched as transforms the host applies inside its own state update,
    // never as a whole DrawingState computed from the last composed snapshot. Two actions before
    // the next recomposition (a double Undo, or Undo racing a stroke commit) then compose instead
    // of the second overwriting the first.
    val latestOnDrawingAction by rememberUpdatedState(onDrawingAction)
    val onSelectBrushTool = remember {
        { tool: InkBrushTool -> latestOnDrawingAction { it.selectTool(tool) } }
    }
    val onSelectBrushColor = remember {
        { argb: Long -> latestOnDrawingAction { it.selectColor(argb) } }
    }
    val onSelectBrushWidth = remember {
        { width: Float -> latestOnDrawingAction { it.selectWidth(width) } }
    }
    val onUndoDrawing = remember {
        { latestOnDrawingAction { it.undo() } }
    }
    val onRedoDrawing = remember {
        { latestOnDrawingAction { it.redo() } }
    }
    val onClearDrawing = remember {
        { latestOnDrawingAction { it.clear() } }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val viewportWidthDp = maxWidth.value
        val viewportHeightDp = maxHeight.value

        // Observe settled IME height via snapshotFlow off composition so keyboard animations
        // never recompose CameraEditorDock per frame.
        LaunchedEffect(editState.activeTool, viewportWidthDp, viewportHeightDp, density, layoutDirection) {
            if (editState.activeTool != CameraEditorTool.TEXT) return@LaunchedEffect
            snapshotFlow {
                with(density) {
                    val imeLeftDp = imeInsets.getLeft(this, layoutDirection).toDp().value
                    val imeRightDp = imeInsets.getRight(this, layoutDirection).toDp().value
                    Triple(
                        CameraEditorPanelMetrics.usableKeyboardWidthDp(
                            viewportWidthDp = viewportWidthDp,
                            imeLeftDp = imeLeftDp,
                            imeRightDp = imeRightDp,
                        ),
                        imeInsets.getBottom(this).toDp().value,
                        navBarInsets.getBottom(this).toDp().value,
                    )
                }
            }
                .distinctUntilChanged()
                .collectLatest { (imeWidthDp, imeHeightDp, navDp) ->
                    if (imeWidthDp != null && CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                            viewportWidthDp = viewportWidthDp,
                            imeWidthDp = imeWidthDp,
                            imeHeightDp = imeHeightDp,
                            bottomInsetDp = navDp,
                        )
                    ) {
                        delay(80L)
                        measuredImeHeightDp = imeHeightDp
                        measuredImeWidthDp = imeWidthDp
                        measuredImeViewportHeightDp = viewportHeightDp
                    }
                }
        }

        val resolvedPanelHeightDp = CameraEditorPanelMetrics.panelHeightDp(
            viewportWidthDp = viewportWidthDp,
            viewportHeightDp = viewportHeightDp,
            measuredImeHeightDp = measuredImeHeightDp,
            measuredImeWidthDp = measuredImeWidthDp,
            measuredImeViewportHeightDp = measuredImeViewportHeightDp,
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CameraEditorBar(
                activeTool = editState.activeTool,
                onSelectTool = onSelectTool,
                onDone = onDone,
                musicLabel = musicLabel,
                onToggleBrushOptions = { brushOptionsVisible = !brushOptionsVisible },
                brushOptionsVisible = brushOptionsVisible,
                haptics = haptics,
            )

            Spacer(modifier = Modifier.height(CameraEditorPanelMetrics.EDITOR_BAR_BOTTOM_GAP_DP.dp))

            when (editState.activeTool) {
                CameraEditorTool.DRAW -> {
                    DrawingToolsPanel(
                        state = editState.drawing,
                        showBrushOptions = brushOptionsVisible,
                        panelHeightDp = resolvedPanelHeightDp,
                        onSelectTool = onSelectBrushTool,
                        onSelectColor = onSelectBrushColor,
                        onSelectWidth = onSelectBrushWidth,
                        onUndo = onUndoDrawing,
                        onRedo = onRedoDrawing,
                        onClear = onClearDrawing,
                        haptics = haptics,
                        swatches = swatches,
                    )
                }

                CameraEditorTool.MUSIC -> {
                    musicPanelContent(resolvedPanelHeightDp)
                }

                CameraEditorTool.TEXT -> {
                    // Layout-phase IME + nav-bar padding so the editor bar rides cleanly above
                    // the keyboard at 120Hz with zero recompositions.
                    Spacer(
                        modifier = Modifier
                            .imePadding()
                            .navigationBarsPadding(),
                    )
                }

                CameraEditorTool.NONE -> Unit
            }
        }
    }
}

private fun CameraEditorTool.editorBarIcon(): ImageVector = when (this) {
    CameraEditorTool.DRAW -> Icons.Rounded.Draw
    CameraEditorTool.MUSIC -> Icons.Rounded.MusicNote
    CameraEditorTool.TEXT -> Icons.Rounded.TextFields
    CameraEditorTool.NONE -> Icons.Rounded.Draw
}
