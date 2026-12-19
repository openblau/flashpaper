package com.joeblau.flashpaper.feature.auth

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AvatarCompressorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun decodeAndCompressUsesSuccessfulBoundsPassAndProducesBoundedJpeg() {
        val source = tempFolder.newFile("synthetic-avatar.png")
        val bitmap = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(32, 128, 192))
        }
        source.outputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        bitmap.recycle()

        val encoded = AvatarCompressor.decodeAndCompress(
            contentResolver = RuntimeEnvironment.getApplication().contentResolver,
            uri = Uri.fromFile(source),
        )

        assertNotNull(encoded)
        assertTrue(encoded!!.size <= AvatarCompressor.MAX_BYTES)
        val decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size)
        assertNotNull(decoded)
        assertEquals(AvatarCompressor.MAX_DIMENSION_PX, decoded.width)
        assertEquals(AvatarCompressor.MAX_DIMENSION_PX, decoded.height)
        decoded.recycle()
    }

    @Test
    fun decodeAndCompressRejectsBytesWithoutDecodedImageBounds() {
        val source = tempFolder.newFile("not-an-image.bin").apply {
            writeBytes(byteArrayOf(0, 1, 2, 3, 4, 5))
        }

        assertNull(
            AvatarCompressor.decodeAndCompress(
                contentResolver = RuntimeEnvironment.getApplication().contentResolver,
                uri = Uri.fromFile(source),
            ),
        )
    }
}
