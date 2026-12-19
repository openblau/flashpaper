package com.joeblau.flashpaper.feature.camera

import com.joeblau.flashpaper.core.editor.DEFAULT_DRAWING_REFERENCE_WIDTH_DP
import com.joeblau.flashpaper.core.editor.InkBrushTool
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.computeEffectiveStrokeWidthPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CameraEditorReferenceWidthTest {

    private val stroke = InkStroke(
        points = listOf(NormalizedPoint(0.2f, 0.3f), NormalizedPoint(0.6f, 0.7f)),
        colorArgb = 0xFFFFFFFFL,
        widthDp = 12f,
        tool = InkBrushTool.MARKER,
    )

    @Test
    fun previewAndExportStrokeThicknessMatchRelativeToImageWidth() {
        // 412dp phone (1080px at 2.625x) and an 800dp tablet (1600px at 2x).
        for ((previewWidthPx, density) in listOf(1081.5f to 2.625f, 1600f to 2f)) {
            val referenceWidthDp = cameraEditorReferenceWidthDp(previewWidthPx, density)
            assertEquals(previewWidthPx / density, referenceWidthDp, 0.001f)

            // The live preview draws strokes at their real dp size on screen...
            val previewPx = computeEffectiveStrokeWidthPx(stroke, previewWidthPx, referenceWidthDp)
            assertEquals(
                stroke.widthDp * stroke.tool.widthMultiplier * density,
                previewPx,
                0.01f,
            )

            // ...and the export (any output width) keeps the same thickness relative to the image.
            for (exportWidthPx in listOf(720f, 1080f, 2160f)) {
                val exportPx = computeEffectiveStrokeWidthPx(stroke, exportWidthPx, referenceWidthDp)
                assertEquals(previewPx / previewWidthPx, exportPx / exportWidthPx, 1e-5f)
            }
        }
    }

    @Test
    fun invalidPreviewMeasurementsFallBackToTheSharedDefault() {
        assertEquals(DEFAULT_DRAWING_REFERENCE_WIDTH_DP, cameraEditorReferenceWidthDp(0f, 2f), 0f)
        assertEquals(DEFAULT_DRAWING_REFERENCE_WIDTH_DP, cameraEditorReferenceWidthDp(1080f, 0f), 0f)
        assertEquals(DEFAULT_DRAWING_REFERENCE_WIDTH_DP, cameraEditorReferenceWidthDp(Float.NaN, 2f), 0f)
    }

    @Test
    fun sharedGeometryUsesOneReferenceWidthForPreviewAndExportIncludingBeforeMeasurement() {
        val measured = cameraEditorGeometry(FlightRect(0f, 0f, 1600f, 2400f), density = 2f)
        assertEquals(CameraEditorGeometry(1600, 2400, 800f), measured)

        // Unmeasured preview: the export image falls back to 1080x1920, and the reference width
        // falls back to the same default the preview canvas uses, so relative thickness matches.
        for (rect in listOf(FlightRect.ZERO, FlightRect(0f, 0f, Float.NaN, Float.NaN))) {
            val fallback = cameraEditorGeometry(rect, density = 2.625f)
            assertEquals(CameraEditorGeometry(1080, 1920, DEFAULT_DRAWING_REFERENCE_WIDTH_DP), fallback)
            val previewRelative = computeEffectiveStrokeWidthPx(stroke, 390f, fallback.referenceWidthDp) / 390f
            val exportRelative = computeEffectiveStrokeWidthPx(
                stroke,
                fallback.previewWidthPx.toFloat(),
                fallback.referenceWidthDp,
            ) / fallback.previewWidthPx
            assertEquals(previewRelative, exportRelative, 1e-6f)
        }
    }

    /**
     * CameraScreen has no test host (its view model needs the full repository graph), so this pins
     * the call-site wiring itself: the live DrawingCanvasView and every export entry point must read
     * the SAME hoisted [CameraEditorGeometry]. Dropping or changing the canvas argument fails here
     * (and dropping it entirely no longer compiles, because the parameter has no default).
     */
    @Test
    fun cameraScreenFeedsTheSameReferenceWidthToThePreviewCanvasAndEveryExport() {
        val source = File("src/main/kotlin/com/joeblau/flashpaper/feature/camera/CameraScreen.kt").readText()
        assertTrue(
            "CameraScreen must hoist one editor geometry from the measured preview rect",
            source.contains("val editorGeometry = cameraEditorGeometry(previewRectInRoot, density.density)"),
        )

        val canvasCalls = callArguments(source, "DrawingCanvasView(")
        assertEquals("CameraScreen composes exactly one live drawing canvas", 1, canvasCalls.size)
        assertTrue(
            "The live canvas must use the export reference width: ${canvasCalls.single()}",
            canvasCalls.single().contains("referenceWidthDp = editorGeometry.referenceWidthDp"),
        )

        val exportCalls = callArguments(source, "viewModel.capturePhoto(") +
            callArguments(source, "viewModel.startVideoRecording(")
        assertEquals(2, exportCalls.size)
        for (call in exportCalls) {
            assertTrue(call, call.contains("previewWidthDp = editorGeometry.referenceWidthDp"))
            assertTrue(call, call.contains("previewWidthPx = editorGeometry.previewWidthPx"))
            assertTrue(call, call.contains("previewHeightPx = editorGeometry.previewHeightPx"))
        }
    }

    /** Returns the balanced-parenthesis argument text of every call that starts with [callPrefix]. */
    private fun callArguments(source: String, callPrefix: String): List<String> {
        val calls = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = source.indexOf(callPrefix, from)
            if (start < 0) return calls
            var depth = 0
            var index = start + callPrefix.length - 1
            while (index < source.length) {
                when (source[index]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) break
                }
                index++
            }
            calls += source.substring(start + callPrefix.length, index)
            from = index
        }
    }
}
