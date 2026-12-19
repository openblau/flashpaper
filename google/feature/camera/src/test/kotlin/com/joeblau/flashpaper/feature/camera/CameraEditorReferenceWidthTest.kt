package com.joeblau.flashpaper.feature.camera

import com.joeblau.flashpaper.core.editor.DEFAULT_DRAWING_REFERENCE_WIDTH_DP
import com.joeblau.flashpaper.core.editor.InkBrushTool
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.computeEffectiveStrokeWidthPx
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
