package com.joeblau.flashpaper.feature.messages

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.joeblau.flashpaper.core.camera.CameraState
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.model.CameraEditorTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Pack5MessagesInvariantsTest {

    @Test
    fun f123FinalizingRecordingLocksEditorShutterAndResizeAndDefersPresentationChanges() = runTest {
        val root = Files.createTempDirectory("pack5-msg-f123").toFile()
        try {
            val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.EXPANDED)
            val thread = FlashThread(local = UUID.randomUUID())
            coordinator.willBecomeActive(thread, FlashPresentationStyle.EXPANDED)
            coordinator.didBecomeActive(FlashPresentationStyle.EXPANDED)
            coordinator.onPreviewAvailabilityChanged(true)

            // Add a caption before recording.
            coordinator.showEditorTool(CameraEditorTool.TEXT)
            coordinator.updateCaption("Keep me")
            coordinator.showEditorTool(CameraEditorTool.NONE)
            assertEquals("Keep me", coordinator.uiState.value.editor.editState.text.text)

            // Start recording -> resize & editor must be locked.
            assertTrue(coordinator.onShutterPressed())
            coordinator.onRecordingStarted()
            assertFalse(coordinator.uiState.value.isResizeInteractive)
            assertFalse(coordinator.uiState.value.isEditorInteractive)

            // Tapping resize during recording is ignored; host style transitions defer.
            coordinator.togglePresentationSize()
            assertEquals(FlashPresentationStyle.EXPANDED, coordinator.uiState.value.presentationStyle)
            coordinator.didTransition(FlashPresentationStyle.COMPACT)
            assertEquals(FlashPresentationStyle.EXPANDED, coordinator.uiState.value.presentationStyle)

            // Stop recording enters finalizing state -> shutter, editor clears, mutations, and resize stay locked!
            coordinator.onRecordingStopping()
            assertTrue(coordinator.uiState.value.isFinalizingRecording)
            assertFalse(coordinator.uiState.value.isRecording)
            assertFalse(coordinator.uiState.value.isEditorInteractive)
            assertFalse(coordinator.uiState.value.isResizeInteractive)
            assertFalse(coordinator.onShutterPressed())

            coordinator.clearDrawingAndCaption()
            coordinator.resetEditor()
            coordinator.updateCaption("Clobbered")
            coordinator.togglePresentationSize()
            assertEquals("Keep me", coordinator.uiState.value.editor.editState.text.text)
            assertEquals(FlashPresentationStyle.EXPANDED, coordinator.uiState.value.presentationStyle)

            // Finalization hands off to insertCapture with the stop-time editor snapshot intact.
            val videoDraft = FlashDraftFiles.create(root)
            videoDraft.recordingFile.writeBytes(byteArrayOf(1, 2, 3, 4))
            val competingPhotoDraft = FlashDraftFiles.create(root)
            competingPhotoDraft.photoFile.writeBytes(byteArrayOf(9, 8, 7))

            val gate = CompletableDeferred<Unit>()
            var capturedEditorCaption: String? = null
            val insertJob = launch {
                coordinator.insertCapture(
                    media = FlashMedia.Video(videoDraft),
                    prepareMedia = { raw, editorSnapshot ->
                        capturedEditorCaption = editorSnapshot.editState.text.text
                        gate.await()
                        Result.success(raw)
                    },
                    deliveryHandler = { Result.success(Unit) },
                )
            }
            testScheduler.runCurrent()

            // Deferred presentation transition flushed once finalization ended, and competing capture's draftFiles are cleaned up.
            assertFalse(coordinator.uiState.value.isFinalizingRecording)
            assertEquals(FlashPresentationStyle.COMPACT, coordinator.uiState.value.presentationStyle)
            val droppedAccepted = coordinator.insertCapture(
                media = FlashMedia.Photo(competingPhotoDraft.photoFile, competingPhotoDraft),
                deliveryHandler = { Result.success(Unit) },
            )
            assertFalse(droppedAccepted)
            assertFalse("Dropped competing capture must clean up its draftFiles", competingPhotoDraft.directory.exists())
            assertTrue("In-flight video draftFiles must remain intact", videoDraft.directory.exists())

            gate.complete(Unit)
            insertJob.join()
            assertEquals("Keep me", capturedEditorCaption)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun f220StaleBoundSessionKeyFromPreviousCameraGenerationNeverMarksNewGenerationReady() {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive()
        val gen1 = coordinator.currentCameraGeneration
        assertNotNull(gen1)

        val stateGen1 = CameraState(isBound = true, boundSessionKey = gen1)
        assertTrue(stateGen1.isBound && stateGen1.boundSessionKey == gen1)
        coordinator.onPreviewAvailabilityChanged(available = true, generation = gen1)
        assertTrue(coordinator.uiState.value.cameraReady)

        // Restart camera -> rotates to gen2 while CameraX still temporarily reports gen1's binding.
        coordinator.stopCamera()
        val gen2 = coordinator.startCamera()
        assertNotNull(gen2)
        assertNotEquals(gen1, gen2)

        val stalePreviewAvailable = stateGen1.isBound && stateGen1.boundSessionKey == gen2
        assertFalse(stalePreviewAvailable)
        // Even if an out-of-date callback fires for gen1, coordinator ignores it.
        coordinator.onPreviewAvailabilityChanged(available = true, generation = gen1)
        assertFalse(coordinator.uiState.value.cameraReady)

        // Only gen2's own binding marks gen2 ready.
        val stateGen2 = CameraState(isBound = true, boundSessionKey = gen2)
        assertTrue(stateGen2.isBound && stateGen2.boundSessionKey == gen2)
        coordinator.onPreviewAvailabilityChanged(available = true, generation = gen2)
        assertTrue(coordinator.uiState.value.cameraReady)
    }

    @Test
    fun f124AndF237FullSensorCaptureSingleCropsToLivePreviewAspectWithoutDoubleCropping() = runBlocking {
        val dir = Files.createTempDirectory("pack5-msg-f124").toFile()
        try {
            // Simulate uncropped 9:16 sensor capture (1080 x 1920).
            val rawCapture = File(dir, "capture.jpg")
            val sensorBitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(20, 90, 180))
            }
            rawCapture.outputStream().use { sensorBitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            sensorBitmap.recycle()

            // Unedited Expanded (~1:1) preview: 402 x 420 -> single center crop from 1080x1920 -> 1080 x 1128.
            val expandedUnedited = FlashMediaCompositor.normalizePhotoFile(
                sourceFile = rawCapture,
                destination = File(dir, "expanded_unedited.jpg"),
                maxPixelSize = 1920,
                cropCanvasWidthPx = 402,
                cropCanvasHeightPx = 420,
            ).getOrThrow()
            val expBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(expandedUnedited.absolutePath, expBounds)
            assertEquals(1080, expBounds.outWidth)
            assertEquals(1128, expBounds.outHeight)

            // Edited Expanded photo: stays full 9:16 through normalizePhotoFile (cropCanvas = 0) and
            // applies a single center-crop in compositeCropMatchedPhoto -> exact 1080 x 1128 parity!
            val expandedFull = FlashMediaCompositor.normalizePhotoFile(
                sourceFile = rawCapture,
                destination = File(dir, "expanded_full.jpg"),
                maxPixelSize = 1920,
            ).getOrThrow()
            val sourceFull = BitmapFactory.decodeFile(expandedFull.absolutePath)
            val watermarkExpanded = Bitmap.createBitmap(402, 420, Bitmap.Config.ARGB_8888)
            val composited = FlashMediaCompositor.compositeCropMatchedPhoto(sourceFull, watermarkExpanded)
            assertEquals(1080, composited.width)
            assertEquals(1128, composited.height)
            sourceFull.recycle()
            watermarkExpanded.recycle()
            composited.recycle()

            // Compact (~9:19.5) preview: 402 x 871 -> single crop from 1080x1920 -> 886 x 1920.
            val compactNormalized = FlashMediaCompositor.normalizePhotoFile(
                sourceFile = rawCapture,
                destination = File(dir, "compact.jpg"),
                maxPixelSize = 1920,
                cropCanvasWidthPx = 402,
                cropCanvasHeightPx = 871,
            ).getOrThrow()
            val compactBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(compactNormalized.absolutePath, compactBounds)
            assertEquals(886, compactBounds.outWidth)
            assertEquals(1920, compactBounds.outHeight)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun f238FlashEditorDraftStateRetainsMaxCaptionLinesAcrossEditsAndClears() {
        val initial = FlashEditorDraftState()
        assertEquals(FlashEditorDraftState.MAX_CAPTION_LINES, initial.editState.text.maxLines)

        val edited = initial.updateCaption("Hello", renderedLineCount = 1, editRevision = 3L)
        assertEquals(FlashEditorDraftState.MAX_CAPTION_LINES, edited.editState.text.maxLines)
        assertEquals(3L, edited.editState.text.editRevision)

        val cleared = edited.clearDrawingAndCaption()
        assertEquals(FlashEditorDraftState.MAX_CAPTION_LINES, cleared.editState.text.maxLines)
        assertEquals(0L, cleared.editState.text.editRevision)

        val reset = edited.addStroke(
            InkStroke(listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.5f, 0.5f)), 0xFFFFFFFFL, 12f),
        ).reset()
        assertEquals(FlashEditorDraftState.MAX_CAPTION_LINES, reset.editState.text.maxLines)
    }
}
