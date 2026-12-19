package com.joeblau.flashpaper.core.editor

import androidx.compose.ui.text.PlatformParagraphStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorFidelityGapTest {

    @Test
    fun liveAndCompletedStrokeWidthsMatchForPreviewAndExportReferenceWidths() {
        val drawing = DrawingState().selectTool(InkBrushTool.MARKER).selectWidth(18f)
        val previewWidthPx = 1081.5f
        val previewWidthDp = 412f
        val buffer = LiveStrokeBuffer()
        buffer.begin(drawing, 100f, 200f, previewWidthPx, 1900f, 1f, 0L)
        buffer.append(400f, 600f, previewWidthPx, 1900f, 1f, 40L)
        val livePx = buffer.computeLiveWidthPx(previewWidthPx, previewWidthDp)
        val stroke = requireNotNull(buffer.finishAndReset(completed = true))

        // The committed stroke renders exactly as thick as it did while being drawn...
        assertEquals(livePx, computeEffectiveStrokeWidthPx(stroke, previewWidthPx, previewWidthDp), 0.001f)
        // ...and the export, sharing the preview reference width, keeps the same image-relative size.
        val exportWidthPx = 2160f
        assertEquals(
            livePx / previewWidthPx,
            computeEffectiveStrokeWidthPx(stroke, exportWidthPx, previewWidthDp) / exportWidthPx,
            1e-6f,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun exportedTextUsesTheSameFontPaddingAsComposePreviewText() {
        // Caption and song previews are Compose Text/BasicTextField with no PlatformTextStyle.
        assertEquals(PlatformParagraphStyle.Default.includeFontPadding, EXPORT_TEXT_INCLUDE_FONT_PADDING)
        assertFalse(EXPORT_TEXT_INCLUDE_FONT_PADDING)
    }

    @Test
    fun overflowingCaptionCanBeShortenedButNotGrown() {
        val current = "five rendered lines after the viewport narrowed"
        val currentLines = { 5 }

        // Deleting a character that still leaves 5 rendered lines is allowed.
        assertTrue(isCaptionEditAllowed(current.dropLast(1), 5, current, currentLines, maxLines = 4))
        // Within the limit is always allowed.
        assertTrue(isCaptionEditAllowed(current.dropLast(10), 4, current, currentLines, maxLines = 4))
        // Growing, same-length replacements, extra hard breaks, or more rendered lines stay rejected.
        assertFalse(isCaptionEditAllowed(current + "!", 5, current, currentLines, maxLines = 4))
        assertFalse(isCaptionEditAllowed(current.dropLast(1) + "W", 5, current, currentLines, maxLines = 4))
        assertFalse(isCaptionEditAllowed(current.dropLast(2) + "\n", 5, current, currentLines, maxLines = 4))
        assertFalse(isCaptionEditAllowed(current.dropLast(1), 6, current, currentLines, maxLines = 4))
        // A caption within the limit cannot be pushed past it by a deletion that rewraps.
        assertFalse(isCaptionEditAllowed(current.dropLast(1), 5, current, { 4 }, maxLines = 4))
    }

    @Test
    fun captionWithinLimitDoesNotMeasureTheCurrentText() {
        var measured = false
        assertTrue(
            isCaptionEditAllowed("short", 1, "shorter text", { measured = true; 1 }, maxLines = 4),
        )
        assertFalse(measured)
    }

    @Test
    fun penStrokeFullyCoveredByEraserConservativelyCountsAsInk() {
        val points = listOf(NormalizedPoint(0.2f, 0.5f), NormalizedPoint(0.8f, 0.5f))
        val pen = InkStroke(points = points, colorArgb = EditorSwatchColors.RED, widthDp = 6f)
        val eraser = InkStroke(
            points = points,
            colorArgb = EditorSwatchColors.WHITE,
            widthDp = 25f,
            tool = InkBrushTool.ERASER,
        )
        assertTrue(DrawingState().addStroke(eraser).isEmpty)
        // Documented approximation (DrawingState.isEmpty): coverage depends on the render-time
        // canvas aspect, so erased-over ink is kept rather than risk dropping visible ink.
        val erasedOver = DrawingState().addStroke(pen).addStroke(eraser)
        assertFalse(erasedOver.isEmpty)
        assertTrue(CameraEditState(drawing = erasedOver).hasWatermark)
    }
}
