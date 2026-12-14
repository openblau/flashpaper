package com.joeblau.flashpaper.core.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.BorderColor
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine

private val InputPanelShape = RoundedCornerShape(
    topStart = CameraEditorPanelMetrics.PANEL_CORNER_RADIUS_DP.dp,
    topEnd = CameraEditorPanelMetrics.PANEL_CORNER_RADIUS_DP.dp,
    bottomStart = 0.dp,
    bottomEnd = 0.dp,
)
private val BrushStripShape = RoundedCornerShape(20.dp)
private val BrushSegmentShape = RoundedCornerShape(17.dp)

/**
 * Shared docked input panel container mirroring Apple's `CameraInputPanel` (`DrawingToolsView.swift`).
 * Used by both [DrawingToolsPanel] and Music Sync panels so switching across Text IME, Draw,
 * and Music keeps an identical keyboard-height silhouette with zero vertical jump.
 */
@Composable
fun CameraInputPanelContainer(
    panelHeightDp: Float,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(panelHeightDp.coerceAtLeast(160f).dp),
        shape = InputPanelShape,
        color = FlashpaperColors.SurfaceDark,
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.10f)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

/**
 * Five widths and eight colors. Tap the active Draw tab for brush and history controls.
 */
@Composable
fun DrawingToolsPanel(
    state: DrawingState,
    showBrushOptions: Boolean,
    panelHeightDp: Float,
    onSelectTool: (InkBrushTool) -> Unit,
    onSelectColor: (Long) -> Unit,
    onSelectWidth: (Float) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    swatches: List<SwatchColor> = EditorSwatchColors.ALL,
) {
    // Unpack only scalar fields so completing a stroke (`state.strokes` changing) never
    // recomposes the swatch canvases, width selector dots, or brush picker.
    DrawingToolsPanelContent(
        selectedTool = state.selectedTool,
        selectedColorArgb = state.selectedColorArgb,
        strokeWidthDp = state.strokeWidthDp,
        canUndo = state.canUndo,
        canRedo = state.canRedo,
        isEmpty = state.isEmpty,
        showBrushOptions = showBrushOptions,
        panelHeightDp = panelHeightDp,
        onSelectTool = onSelectTool,
        onSelectColor = onSelectColor,
        onSelectWidth = onSelectWidth,
        onUndo = onUndo,
        onRedo = onRedo,
        onClear = onClear,
        modifier = modifier,
        haptics = haptics,
        swatches = swatches,
    )
}

@Composable
private fun DrawingToolsPanelContent(
    selectedTool: InkBrushTool,
    selectedColorArgb: Long,
    strokeWidthDp: Float,
    canUndo: Boolean,
    canRedo: Boolean,
    isEmpty: Boolean,
    showBrushOptions: Boolean,
    panelHeightDp: Float,
    onSelectTool: (InkBrushTool) -> Unit,
    onSelectColor: (Long) -> Unit,
    onSelectWidth: (Float) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    swatches: List<SwatchColor> = EditorSwatchColors.ALL,
) {
    val latestSelectedTool by rememberUpdatedState(selectedTool)
    val latestSelectedColor by rememberUpdatedState(selectedColorArgb)
    val latestStrokeWidth by rememberUpdatedState(strokeWidthDp)
    val latestHaptics by rememberUpdatedState(haptics)
    val latestOnSelectTool by rememberUpdatedState(onSelectTool)
    val latestOnSelectColor by rememberUpdatedState(onSelectColor)
    val latestOnSelectWidth by rememberUpdatedState(onSelectWidth)
    val latestOnUndo by rememberUpdatedState(onUndo)
    val latestOnRedo by rememberUpdatedState(onRedo)
    val latestOnClear by rememberUpdatedState(onClear)

    val handleSelectTool = remember {
        { tool: InkBrushTool ->
            if (tool != latestSelectedTool) {
                latestHaptics?.play(HapticCue.SELECTION)
                latestOnSelectTool(tool)
            }
        }
    }
    val handleSelectWidth = remember {
        { width: Float ->
            if (width != latestStrokeWidth) {
                latestHaptics?.play(HapticCue.SELECTION)
                latestOnSelectWidth(width)
            }
        }
    }
    val handleSelectSwatch = remember {
        { swatch: SwatchColor ->
            if (latestSelectedTool == InkBrushTool.ERASER || swatch.argb != latestSelectedColor) {
                latestHaptics?.play(HapticCue.SELECTION)
                latestOnSelectColor(swatch.argb)
            }
        }
    }
    val handleUndo = remember {
        {
            latestHaptics?.play(HapticCue.SELECTION)
            latestOnUndo()
        }
    }
    val handleRedo = remember {
        {
            latestHaptics?.play(HapticCue.SELECTION)
            latestOnRedo()
        }
    }
    val handleClear = remember {
        {
            latestHaptics?.play(HapticCue.TAP)
            latestOnClear()
        }
    }

    val (topRow, bottomRow) = remember(swatches) {
        val splitIndex = (swatches.size + 1) / 2
        swatches.take(splitIndex) to swatches.drop(splitIndex)
    }

    val compact = panelHeightDp < 250f || showBrushOptions
    val rowSpacing = if (compact) 8.dp else 24.dp
    val widthBarHeight = if (compact) 44.dp else 52.dp
    val isEraserActive = selectedTool == InkBrushTool.ERASER

    CameraInputPanelContainer(
        panelHeightDp = panelHeightDp,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = CameraEditorPanelMetrics.PANEL_HORIZONTAL_INSET_DP.dp,
                    vertical = 8.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = CameraEditorPanelMetrics.PANEL_CONTENT_MAX_WIDTH_DP.dp)
                    .fillMaxWidth()
                    .heightIn(max = if (showBrushOptions) 280.dp else 232.dp)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(rowSpacing, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (showBrushOptions) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BrushPickerStrip(
                            selectedTool = selectedTool,
                            onSelectTool = handleSelectTool,
                            modifier = Modifier.weight(1f),
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PanelActionIconButton(
                                icon = Icons.AutoMirrored.Rounded.Undo,
                                contentDescription = "Undo stroke",
                                enabled = canUndo,
                                onClick = handleUndo,
                            )
                            PanelActionIconButton(
                                icon = Icons.AutoMirrored.Rounded.Redo,
                                contentDescription = "Redo stroke",
                                enabled = canRedo,
                                onClick = handleRedo,
                            )
                            PanelActionIconButton(
                                icon = Icons.Rounded.DeleteOutline,
                                contentDescription = "Clear drawing",
                                enabled = !isEmpty,
                                onClick = handleClear,
                            )
                        }
                    }
                }

                // Pen widths ([1, 6, 12, 18, 25] dp)
                StrokeWidthSegmentedBar(
                    selectedWidthDp = strokeWidthDp,
                    onSelectWidth = handleSelectWidth,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(widthBarHeight),
                )

                // Two equal-height color rows
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = true),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 10.dp),
                ) {
                    SwatchRow(
                        swatches = topRow,
                        selectedColorArgb = selectedColorArgb,
                        isEraserActive = isEraserActive,
                        onSelectSwatch = handleSelectSwatch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    if (bottomRow.isNotEmpty()) {
                        SwatchRow(
                            swatches = bottomRow,
                            selectedColorArgb = selectedColorArgb,
                            isEraserActive = isEraserActive,
                            onSelectSwatch = handleSelectSwatch,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BrushPickerStrip(
    selectedTool: InkBrushTool,
    onSelectTool: (InkBrushTool) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(BrushStripShape)
            .background(Color(EditorColors.PANEL_SURFACE_ELEVATED))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        InkBrushTool.entries.forEach { tool ->
            val isSelected = tool == selectedTool
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(BrushSegmentShape)
                    .background(
                        if (isSelected) Color(EditorColors.PANEL_SEGMENT_SELECTED) else Color.Transparent,
                    )
                    .semantics {
                        contentDescription = tool.label
                        selected = isSelected
                    }
                    .clickable(role = Role.RadioButton) { onSelectTool(tool) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = tool.iconVector(),
                    contentDescription = null,
                    tint = if (isSelected) Color.White else Color.White.copy(alpha = 0.65f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun PanelActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(Color(EditorColors.PANEL_SURFACE_ELEVATED))
            .alpha(if (enabled) 1f else 0.35f)
            .semantics {
                this.contentDescription = contentDescription
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun StrokeWidthSegmentedBar(
    selectedWidthDp: Float,
    onSelectWidth: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color(EditorColors.PANEL_SURFACE_ELEVATED))
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DrawingState.STROKE_WIDTHS_DP.forEach { widthDp ->
            val isSelected = widthDp == selectedWidthDp
            val dotDiameter = DrawingState.dotDiameterDp(widthDp).dp
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(
                        if (isSelected) Color.White.copy(alpha = 0.28f) else Color.Transparent,
                    )
                    .semantics {
                        contentDescription = "Pen, ${widthDp.toInt()} points"
                        selected = isSelected
                    }
                    .clickable(role = Role.RadioButton) { onSelectWidth(widthDp) },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(dotDiameter)) {
                    drawCircle(
                        color = Color.White,
                        radius = size.minDimension * 0.5f,
                    )
                }
            }
        }
    }
}

@Composable
private fun SwatchRow(
    swatches: List<SwatchColor>,
    selectedColorArgb: Long,
    isEraserActive: Boolean,
    onSelectSwatch: (SwatchColor) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        swatches.forEach { swatch ->
            val isSelected = !isEraserActive && swatch.argb == selectedColorArgb
            ColorSwatchButton(
                swatch = swatch,
                isSelected = isSelected,
                dimmed = isEraserActive,
                onClick = { onSelectSwatch(swatch) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun ColorSwatchButton(
    swatch: SwatchColor,
    isSelected: Boolean,
    dimmed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val buttonAlpha = when {
        isPressed -> 0.6f
        dimmed -> 0.55f
        else -> 1.0f
    }

    Box(
        modifier = modifier
            .alpha(buttonAlpha)
            .semantics {
                contentDescription = swatch.name
                selected = isSelected
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Exact Apple Swatch.draw(_:) geometry: centered disk + 16% outline + 2.5dp selection ring.
            val ringOutset = 5.dp.toPx()
            val ringStroke = 2.5.dp.toPx()
            val maxRadius = 25.dp.toPx()
            val availableRadius = (minOf(size.width, size.height) * 0.5f) - ringOutset - ringStroke
            val radius = maxOf(0f, minOf(maxRadius, availableRadius))
            if (radius <= 0f) return@Canvas

            drawCircle(
                color = Color(swatch.argb),
                radius = radius,
                center = center,
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.16f),
                radius = radius,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )
            if (isSelected) {
                drawCircle(
                    color = Color.White,
                    radius = radius + ringOutset,
                    center = center,
                    style = Stroke(width = ringStroke),
                )
            }
        }
    }
}

private fun InkBrushTool.iconVector(): ImageVector = when (this) {
    InkBrushTool.PEN -> Icons.Rounded.Draw
    InkBrushTool.MARKER -> Icons.Rounded.Brush
    InkBrushTool.HIGHLIGHTER -> Icons.Rounded.BorderColor
    InkBrushTool.ERASER -> Icons.Rounded.CleaningServices
}
