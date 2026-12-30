package com.joeblau.flashpaper.feature.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.joeblau.flashpaper.core.camera.OverlayFitMode
import com.joeblau.flashpaper.core.camera.VideoTrackLayout
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.TextOverlayState
import com.joeblau.flashpaper.core.editor.captureCanvasHeightPx
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Saved photos and videos are 9:16. This preview shows only the middle 1080 x 1585 of the frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureOverlayCoverageTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun captionLargerThanThePreviewReachesTheTopAndBottomOfTheSavedPhoto() {
        val rows = paintedRows(scale = 60f)
        assertTrue("Caption cut off at rows $rows", rows.first < 10 && rows.last > 1909)
    }

    @Test
    fun captionInsideThePreviewKeepsItsSizeAndStaysCentered() {
        val rows = paintedRows(scale = 1f)
        assertEquals("Caption moved to rows $rows", 960f, (rows.first + rows.last) / 2f, 25f)
        assertTrue("Caption resized to rows $rows", rows.last - rows.first in 25..110)
    }

    @Test
    fun videoOverlayFillsTheWholeFrame() {
        val (width, height) = CameraViewModel.computeOffscreenWatermarkSize(1080, 1585)
        val rect = VideoTrackLayout.computeCenteredOverlayRect(
            canvasWidth = 1080,
            canvasHeight = 1920,
            overlayWidth = width,
            overlayHeight = captureCanvasHeightPx(width, height),
            fitMode = OverlayFitMode.FIT_INSIDE_CENTER,
        )
        assertEquals(0f, rect.left, 1f)
        assertEquals(0f, rect.top, 1f)
        assertEquals(1080f, rect.right, 1f)
        assertEquals(1920f, rect.bottom, 1f)
    }

    /** Sends a black 1080 x 1920 photo with a white caption and returns the first and last caption rows. */
    private fun paintedRows(scale: Float): IntRange = runBlocking {
        val raw = folder.newFile("raw.jpg")
        val black = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        raw.outputStream().use { black.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val sent = AndroidCaptureMediaProcessor(RuntimeEnvironment.getApplication()).preparePhotoForSend(
            rawPhotoFile = raw,
            outputFile = File(folder.root, "sent.jpg"),
            editState = CameraEditState(text = TextOverlayState(text = "I").withTransform(scaleFactor = scale)),
            hasWatermark = true,
            previewWidthPx = 1080,
            previewHeightPx = 1585,
            previewWidthDp = 412f,
            metadata = PlaybackMetadata(),
        ).getOrThrow()
        val photo = BitmapFactory.decodeFile(sent.path)
        assertEquals(1080 to 1920, photo.width to photo.height)
        val row = IntArray(photo.width)
        val painted = (0 until photo.height).filter { y ->
            photo.getPixels(row, 0, photo.width, 0, y, photo.width, 1)
            row.any { Color.red(it) > 150 }
        }
        painted.first()..painted.last()
    }
}
