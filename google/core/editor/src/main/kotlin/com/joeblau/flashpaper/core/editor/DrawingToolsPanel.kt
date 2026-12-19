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
 * Five pen widths and eight colors, exactly like Apple's `DrawingToolsView`. There is no eraser,
 * brush picker or undo: ink is removed only by the Clear text and drawing action.
 */
@Composable
fun DrawingToolsPanel(
    state: DrawingState,
    panelHeightDp: Float,
    onSelectColor: (Long) -> Unit,
    onSelectWidth: (Float) -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    swatches: List<SwatchColor> = EditorSwatchColors.ALL,
) {
    // Unpack only scalar fields so completing a stroke (`state.strokes` changing) never
    // recomposes the swatch canvases or width selector dots.
    DrawingToolsPanelContent(
        selectedColorArgb = state.selectedColorArgb,
        strokeWidthDp = state.strokeWidthDp,
        panelHeightDp = panelHeightDp,
        onSelectColor = onSelectColor,
        onSelectWidth = onSelectWidth,
        modifier = modifier,
        haptics = haptics,
        swatches = swatches,
    )
}

@Composable
private fun DrawingToolsPanelContent(
    selectedColorArgb: Long,
    strokeWidthDp: Float,
    panelHeightDp: Float,
    onSelectColor: (Long) -> Unit,
    onSelectWidth: (Float) -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    swatches: List<SwatchColor> = EditorSwatchColors.ALL,
) {
    val latestSelectedColor by rememberUpdatedState(selectedColorArgb)
    val latestStrokeWidth by rememberUpdatedState(strokeWidthDp)
    val latestHaptics by rememberUpdatedState(haptics)
    val latestOnSelectColor by rememberUpdatedState(onSelectColor)
    val latestOnSelectWidth by rememberUpdatedState(onSelectWidth)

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
            if (swatch.argb != latestSelectedColor) {
                latestHaptics?.play(HapticCue.SELECTION)
                latestOnSelectColor(swatch.argb)
            }
        }
    }

    val (topRow, bottomRow) = remember(swatches) {
        val splitIndex = (swatches.size + 1) / 2
        swatches.take(splitIndex) to swatches.drop(splitIndex)
    }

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
            // Apple layout: 52pt size picker, 24pt gap, then two equal color rows 12pt apart,
            // 232pt tall at most and up to 420pt wide.
            Column(
                modifier = Modifier
                    .widthIn(max = CameraEditorPanelMetrics.PANEL_CONTENT_MAX_WIDTH_DP.dp)
                    .fillMaxWidth()
                    .heightIn(max = DRAWING_PANEL_CONTENT_HEIGHT_DP.dp)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Pen widths ([1, 6, 12, 18, 25] dp)
                StrokeWidthSegmentedBar(
                    selectedWidthDp = strokeWidthDp,
                    onSelectWidth = handleSelectWidth,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                )

                // Two equal-height color rows
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = true),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SwatchRow(
                        swatches = topRow,
                        selectedColorArgb = selectedColorArgb,
                        onSelectSwatch = handleSelectSwatch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    if (bottomRow.isNotEmpty()) {
                        SwatchRow(
                            swatches = bottomRow,
                            selectedColorArgb = selectedColorArgb,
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

private const val DRAWING_PANEL_CONTENT_HEIGHT_DP: Float = 232f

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
    onSelectSwatch: (SwatchColor) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        swatches.forEach { swatch ->
            val isSelected = swatch.argb == selectedColorArgb
            ColorSwatchButton(
                swatch = swatch,
                isSelected = isSelected,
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
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val buttonAlpha = if (isPressed) 0.6f else 1.0f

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
