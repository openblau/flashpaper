package com.joeblau.flashpaper.core.editor

import com.joeblau.flashpaper.core.model.CameraEditorTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The iOS drawing tools, copied from
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Camera/Views/DrawingToolsView.swift`
 * (shared by the Messages editor, `apple/FlashpaperMessages/FlashEditor.swift`):
 *
 * - `widths: [CGFloat] = [1, 6, 12, 18, 25]`, `sizePicker.selectedSegmentIndex = 2`.
 * - `colors`: White `.white`, Red `.systemRed`, Orange `.systemOrange`, Yellow `.systemYellow`,
 *   Black `.black`, Green `.systemGreen`, Blue `.systemBlue`, Purple `.systemPurple`; White first.
 * - `pen`: `PKInkingTool(.pen, color: color.resolvedColor(with: traitCollection)
 *   .withAlphaComponent(0.8), width: widths[index])`. It is the only tool: no eraser.
 * - Colors resolve with the panel's traits. `AppDelegate` sets
 *   `UIView.appearance().overrideUserInterfaceStyle = .dark`, so these are the dark variants,
 *   read from `UIColor.resolvedColor(with: UITraitCollection(userInterfaceStyle: .dark))` on the
 *   iOS 27.2 simulator (iOS 26 changed the system color values).
 * - Clearing: the Camera's xmark ("Clear text and drawing", `CameraOverlayView.clearEdits()`)
 *   and the Messages trash (`FlashEditor.reset()`) set `canvas.drawing = PKDrawing()` with no
 *   confirmation. Nothing else removes ink.
 */
internal object IosDrawingToolsFixture {
    val WIDTHS_PT: List<Float> = listOf(1f, 6f, 12f, 18f, 25f)
    const val DEFAULT_WIDTH_INDEX: Int = 2
    const val PEN_ALPHA: Float = 0.8f
    val SWATCHES: List<Pair<String, Long>> = listOf(
        "White" to 0xFFFFFFFFL,
        "Red" to 0xFFFF4245L,
        "Orange" to 0xFFFF9230L,
        "Yellow" to 0xFFFFD600L,
        "Black" to 0xFF000000L,
        "Green" to 0xFF30D158L,
        "Blue" to 0xFF0091FFL,
        "Purple" to 0xFFDB34F2L,
    )
}

class DrawingIosParityTest {

    private fun penStroke(widthDp: Float = 12f, colorArgb: Long = EditorSwatchColors.RED) = InkStroke(
        points = listOf(
            NormalizedPoint(0.2f, 0.5f, pressure = 1f, timestampMs = 0L),
            NormalizedPoint(0.8f, 0.5f, pressure = 1f, timestampMs = 0L),
        ),
        colorArgb = colorArgb,
        widthDp = widthDp,
    )

    @Test
    fun paletteMatchesIosColorsOrderAndPenAlpha() {
        assertEquals(
            IosDrawingToolsFixture.SWATCHES,
            EditorSwatchColors.ALL.map { it.name to it.argb },
        )
        assertEquals(IosDrawingToolsFixture.SWATCHES.first().second, DrawingState().selectedColorArgb)
        assertEquals(IosDrawingToolsFixture.PEN_ALPHA, DrawingState.PEN_ALPHA, 0f)
        assertEquals(IosDrawingToolsFixture.PEN_ALPHA, penStroke().alpha, 0f)

        // The live stroke, which becomes the committed stroke, always uses the pen alpha.
        val buffer = LiveStrokeBuffer()
        buffer.begin(DrawingState().selectColor(EditorSwatchColors.BLUE), 10f, 10f, 100f, 100f, 1f, 0L)
        val stroke = requireNotNull(buffer.finishAndReset(completed = true))
        assertEquals(EditorSwatchColors.BLUE, stroke.colorArgb)
        assertEquals(IosDrawingToolsFixture.PEN_ALPHA, stroke.alpha, 0f)
    }

    @Test
    fun widthsAndDefaultMatchIos() {
        assertEquals(IosDrawingToolsFixture.WIDTHS_PT, DrawingState.STROKE_WIDTHS_DP)
        assertEquals(IosDrawingToolsFixture.DEFAULT_WIDTH_INDEX, DrawingState.DEFAULT_STROKE_WIDTH_INDEX)
        assertEquals(
            IosDrawingToolsFixture.WIDTHS_PT[IosDrawingToolsFixture.DEFAULT_WIDTH_INDEX],
            DrawingState().strokeWidthDp,
            0f,
        )
    }

    @Test
    fun widthsScaleLikeIosPointsOnTheCanvas() {
        // iOS widths are points on the full-size canvas. Android renders with the canvas width in
        // dp as the reference, so a width in dp maps to the same physical size: widthDp * density.
        val density = 2.625f
        val canvasWidthDp = 412f
        for (width in IosDrawingToolsFixture.WIDTHS_PT) {
            assertEquals(
                width * density,
                computeEffectiveStrokeWidthPx(penStroke(widthDp = width), canvasWidthDp * density, canvasWidthDp),
                0.001f,
            )
        }
    }

    @Test
    fun noEraserOrOtherBrushExists() {
        try {
            Class.forName("com.joeblau.flashpaper.core.editor.InkBrushTool")
            fail("The eraser/brush tool enum must not exist: iOS has only the pen")
        } catch (_: ClassNotFoundException) {
            // Expected.
        }
        val strokeFields = InkStroke::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(setOf("points", "colorArgb", "widthDp", "alpha"), strokeFields)
        val drawingFields = DrawingState::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(setOf("strokes", "selectedColorArgb", "strokeWidthDp"), drawingFields)
    }

    @Test
    fun clearAllLeavesAnEmptyDrawingAndNoWatermark() {
        val inked = CameraEditState(
            drawing = DrawingState()
                .selectColor(EditorSwatchColors.YELLOW)
                .selectWidth(25f)
                .addStroke(penStroke())
                .addStroke(penStroke(widthDp = 25f, colorArgb = EditorSwatchColors.BLACK)),
        ).openTool(CameraEditorTool.DRAW)
        assertFalse(inked.drawing.isEmpty)
        assertTrue(inked.hasWatermark)
        assertTrue(inked.showClearButton)
        assertTrue(inked.isToolActiveBadge(CameraEditorTool.DRAW))

        val cleared = inked.clearEdits()
        assertTrue(cleared.drawing.isEmpty)
        assertTrue(cleared.drawing.strokes.isEmpty())
        assertFalse(cleared.hasWatermark)
        assertTrue(cleared.isWatermarkClean)
        assertFalse(cleared.showClearButton)
        assertFalse(cleared.isToolActiveBadge(CameraEditorTool.DRAW))
        // Like iOS, clearing keeps the pen the user picked and the open tool.
        assertEquals(EditorSwatchColors.YELLOW, cleared.drawing.selectedColorArgb)
        assertEquals(25f, cleared.drawing.strokeWidthDp, 0f)
        assertEquals(CameraEditorTool.DRAW, cleared.activeTool)
    }

    @Test
    fun emptyAndWatermarkFlagsAreExact() {
        // With no eraser, every valid stroke is visible ink, and only clearing removes it.
        var drawing = DrawingState()
        assertTrue(drawing.isEmpty)
        assertFalse(CameraEditState(drawing = drawing).hasWatermark)
        for (width in IosDrawingToolsFixture.WIDTHS_PT) {
            for ((_, argb) in IosDrawingToolsFixture.SWATCHES) {
                val single = DrawingState().addStroke(penStroke(widthDp = width, colorArgb = argb))
                assertFalse(single.isEmpty)
                assertTrue(CameraEditState(drawing = single).hasWatermark)
            }
            drawing = drawing.addStroke(penStroke(widthDp = width))
        }
        assertFalse(drawing.isEmpty)
        assertTrue(drawing.clear().isEmpty)
        assertFalse(CameraEditState(drawing = drawing.clear()).hasWatermark)
    }
}
