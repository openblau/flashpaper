package com.joeblau.flashpaper.feature.messages

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

/**
 * #104 (C0440): the captured-photo file path must land exactly on the requested pixel limit.
 * Decoding with a ceil-style sample size undershoots (2000px at a 640px limit decodes to 500px and
 * is never upscaled), so the file path is exercised end to end with real bitmap decoding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessagesPhotoNormalizationRobolectricTest {

    @Test
    fun photoFileNormalizationReachesRequestedLimit() = runBlocking {
        assertNormalized(sourceWidth = 2000, sourceHeight = 1000, limit = 640, expectedWidth = 640, expectedHeight = 320)
        assertNormalized(sourceWidth = 600, sourceHeight = 1300, limit = 640, expectedWidth = 295, expectedHeight = 640)
        assertNormalized(sourceWidth = 500, sourceHeight = 250, limit = 640, expectedWidth = 500, expectedHeight = 250)
    }

    private suspend fun assertNormalized(
        sourceWidth: Int,
        sourceHeight: Int,
        limit: Int,
        expectedWidth: Int,
        expectedHeight: Int,
    ) {
        val dir = Files.createTempDirectory("flash-normalize").toFile()
        try {
            val source = File(dir, "capture.jpg")
            val bitmap = Bitmap.createBitmap(sourceWidth, sourceHeight, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(40, 120, 200))
            }
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bitmap.recycle()

            val output = FlashMediaCompositor.normalizePhotoFile(
                sourceFile = source,
                destination = File(dir, "normalized.jpg"),
                maxPixelSize = limit,
            ).getOrThrow()

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(output.absolutePath, bounds)
            assertEquals("width for ${sourceWidth}x$sourceHeight @ $limit", expectedWidth, bounds.outWidth)
            assertEquals("height for ${sourceWidth}x$sourceHeight @ $limit", expectedHeight, bounds.outHeight)
        } finally {
            dir.deleteRecursively()
        }
    }
}
