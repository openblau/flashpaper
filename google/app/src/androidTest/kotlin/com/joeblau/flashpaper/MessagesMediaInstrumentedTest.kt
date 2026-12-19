package com.joeblau.flashpaper

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.camera.VideoTrackLayout
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.feature.messages.FlashDraftFiles
import com.joeblau.flashpaper.feature.messages.FlashIncomingIntentRouter
import com.joeblau.flashpaper.feature.messages.FlashIncomingRoute
import com.joeblau.flashpaper.feature.messages.FlashMedia
import com.joeblau.flashpaper.feature.messages.FlashMediaCompositor
import com.joeblau.flashpaper.feature.messages.FlashMediaGeometry
import com.joeblau.flashpaper.feature.messages.FlashMessageLink
import com.joeblau.flashpaper.feature.messages.FlashMessagesActivity
import com.joeblau.flashpaper.feature.messages.FlashMessagesFileProvider
import com.joeblau.flashpaper.feature.messages.FlashReceivedMediaAccess
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagesMediaInstrumentedTest {
    @Test
    fun editedVideoUsesPreviewCropAndFullFrameWatermark() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val original = FlashDraftFiles.create(context)
        var edited: FlashDraftFiles? = null
        val watermark = Bitmap.createBitmap(402, 420, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
        }
        try {
            instrumentation.context.assets.open("microphone-600hz.mp4").use { input ->
                original.recordingFile.writeBytes(input.readBytes())
            }
            val output = withTimeout(30_000) {
                FlashMediaCompositor.applyWatermark(
                    context = context,
                    media = FlashMedia.Video(original),
                    watermarkBitmap = watermark,
                ).getOrThrow()
            } as FlashMedia.Video
            edited = output.files

            val expected = expectedCrop(original, watermark.width, watermark.height)
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(output.file.absolutePath)
                val outputLayout = VideoTrackLayout.computeUprightLayout(
                    naturalWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt(),
                    naturalHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt(),
                    rotationDegrees = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0,
                )
                assertEquals(expected.width, outputLayout.renderWidth)
                assertEquals(expected.height, outputLayout.renderHeight)
                val frame = retriever.getFrameAtTime(0)
                assertNotNull(frame)
                frame!!
                val pixel = frame.getPixel(1, 1)
                assertTrue(Color.red(pixel) > 150)
                assertTrue(Color.green(pixel) < 100)
                assertTrue(Color.blue(pixel) > 150)
                frame.recycle()
            }
            assertTrue(original.recordingFile.exists())
        } finally {
            watermark.recycle()
            original.cleanup()
            edited?.cleanup()
        }
    }

    @Test
    fun photoNormalizationAppliesCustomPixelLimit() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val draft = FlashDraftFiles.create(context)
        val source = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(20, 80, 120))
        }
        try {
            draft.photoFile.outputStream().use { output ->
                assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, output))
            }
            val normalized = FlashMediaCompositor.normalizePhotoFile(
                sourceFile = draft.photoFile,
                destination = draft.photoFile,
                maxPixelSize = 640,
            ).getOrThrow()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(normalized.absolutePath, bounds)
            assertEquals(640, bounds.outWidth)
            assertEquals(320, bounds.outHeight)
        } finally {
            source.recycle()
            draft.cleanup()
        }
    }

    @Test
    fun viewerRequiresReadableContentGrantAndKeepsExpirationChoice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val draft = FlashDraftFiles.create(context)
        try {
            draft.photoFile.writeBytes(byteArrayOf(1, 2, 3))
            val uri = FlashMessagesFileProvider.getUriForDraftFile(context, draft.photoFile)
            val noGrant = Intent(Intent.ACTION_VIEW, uri)
            assertFalse(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, noGrant, uri.toString()))

            val viewer = FlashMessagesActivity.createViewerIntent(
                context = context,
                mediaUri = uri,
                mediaType = CaptureMediaType.PHOTO,
                flashLink = FlashMessageLink.encodeAppLink(),
                shouldExpire = false,
            )
            // Private drafts are only readable through the viewer for Flashpaper's own launches.
            assertFalse(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, viewer, uri.toString()))
            assertTrue(
                FlashReceivedMediaAccess.hasAuthorizedReadAccess(
                    context,
                    viewer,
                    uri.toString(),
                    trustedInternalLaunch = true,
                ),
            )
            val forgedExtraOnly = Intent(Intent.ACTION_VIEW, Uri.parse(FlashMessageLink.encodeAppLink())).apply {
                putExtra(FlashMessageLink.EXTRA_MEDIA_URI, uri.toString())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            assertFalse(
                FlashReceivedMediaAccess.hasAuthorizedReadAccess(
                    context,
                    forgedExtraOnly,
                    uri.toString(),
                    trustedInternalLaunch = true,
                ),
            )
            assertNotNull(viewer.clipData)
            val route = FlashIncomingIntentRouter.resolve(viewer, context.packageName)
            assertTrue(route is FlashIncomingRoute.OpenReceivedFlash)
            assertFalse((route as FlashIncomingRoute.OpenReceivedFlash).shouldExpire)

            val fileIntent = Intent(Intent.ACTION_VIEW, Uri.fromFile(draft.photoFile)).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            assertFalse(
                FlashReceivedMediaAccess.hasAuthorizedReadAccess(
                    context,
                    fileIntent,
                    Uri.fromFile(draft.photoFile).toString(),
                ),
            )
        } finally {
            draft.cleanup()
        }
    }

    private fun expectedCrop(
        original: FlashDraftFiles,
        watermarkWidth: Int,
        watermarkHeight: Int,
    ): FlashMediaGeometry.PixelSize {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(original.recordingFile.absolutePath)
            val layout = VideoTrackLayout.computeUprightLayout(
                naturalWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt(),
                naturalHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt(),
                rotationDegrees = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0,
            )
            return FlashMediaGeometry.computeCropMatchedSize(
                canvasWidth = watermarkWidth.toFloat(),
                canvasHeight = watermarkHeight.toFloat(),
                sourceWidth = layout.renderWidth,
                sourceHeight = layout.renderHeight,
            )
        }
    }
}
