package com.joeblau.flashpaper

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.camera.MediaOverlayCompositor
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

/** An app envelope already on a movie survives the remux and the Media3 overlay pass. */
class MovieMetadataPreservationTest {
    @Test
    fun envelopeSurvivesTheLensSwitchRemux() = verify(withOverlay = false)

    @Test
    fun envelopeSurvivesTheOverlayTransform() = verify(withOverlay = true)

    private fun verify(withOverlay: Boolean) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "FlashpaperDrafts/metadata-test").apply { mkdirs() }
        try {
            // The lens-switch fixture's audio outlasts its last picture, so it is remuxed.
            val input = File(directory, "tagged.mp4")
            instrumentation.context.assets.open("lens-switch.mp4").use { input.writeBytes(it.readBytes()) }
            FlashpaperMetadataCodec.writeVideoMetadata(
                input,
                PlaybackMetadata(senderName = "Synthetic Sender", groupName = "Synthetic Group", capturedAtEpochMs = 1_700_000_000_000L),
            )
            val output = File(directory, "out.mp4")
            val overlay = if (withOverlay) Bitmap.createBitmap(90, 160, Bitmap.Config.ARGB_8888) else null
            val result = withTimeout(30_000) {
                MediaOverlayCompositor.compositeVideoFile(
                    context = context,
                    inputVideoFile = input,
                    outputVideoFile = output,
                    drawingBitmap = overlay,
                ).getOrThrow()
            }
            assertNotEquals(input, result)
            val carried = FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(result)
            assertEquals("Synthetic Sender", carried?.senderName)
            assertEquals("Synthetic Group", carried?.groupName)
        } finally {
            directory.deleteRecursively()
        }
    }
}
