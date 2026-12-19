package com.joeblau.flashpaper.feature.messages

import android.content.Intent
import com.joeblau.flashpaper.core.camera.VideoTrackLayout
import com.joeblau.flashpaper.core.model.CaptureMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class MessagesReliabilityTest {

    @Test
    fun receivedMediaUsesOneContentUriPolicyAndRequiresReadGrant() {
        val contentUri = "content://flashpaper.test/draft/video.mp4"

        assertEquals(contentUri, FlashIncomingIntentRouter.allowedLocalMediaUri(contentUri))
        assertTrue(FlashIncomingIntentRouter.isAllowedLocalMediaUri(contentUri))
        assertTrue(FlashVideoValidator.isAllowedLocalVideoUri(contentUri))
        assertFalse(FlashIncomingIntentRouter.isAllowedLocalMediaUri("file:///tmp/private.mp4"))
        assertFalse(FlashVideoValidator.isAllowedLocalVideoUri("file:///tmp/private.mp4"))
        assertFalse(FlashIncomingIntentRouter.isAllowedLocalMediaUri(" $contentUri"))
        assertFalse(FlashIncomingIntentRouter.isAllowedLocalMediaUri("content:///draft/video.mp4"))
        assertFalse(FlashIncomingIntentRouter.isAllowedLocalMediaUri("https://flashpaper.test/video.mp4"))

        assertTrue(FlashReceivedMediaAccess.hasReadGrantFlag(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        assertTrue(
            FlashReceivedMediaAccess.hasReadGrantFlag(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            ),
        )
        assertFalse(FlashReceivedMediaAccess.hasReadGrantFlag(0))
        assertFalse(FlashReceivedMediaAccess.hasReadGrantFlag(Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    }

    @Test
    fun anonymousHostIntentsHaveDistinctConversationThreads() {
        val firstIntent = UUID.randomUUID()
        val secondIntent = UUID.randomUUID()

        val first = FlashConversationIdentity.key("picker", "host.messages", null, firstIntent)
        val second = FlashConversationIdentity.key("picker", "host.messages", null, secondIntent)
        assertNotEquals(first, second)
        assertEquals(
            first,
            FlashConversationIdentity.key("picker", "host.messages", null, firstIntent),
        )

        val explicit = FlashConversationIdentity.key("picker", "host.messages", "conversation-a", firstIntent)
        assertEquals(
            explicit,
            FlashConversationIdentity.key("picker", "host.messages", "conversation-a", secondIntent),
        )
        assertNotEquals(
            explicit,
            FlashConversationIdentity.key("picker", "host.other", "conversation-a", firstIntent),
        )
    }

    @Test
    fun routeChangesReplacePickerMimeFilters() {
        val coordinator = MessagesCompanionCoordinator()
        assertEquals(PickerMediaFilter.ALL, coordinator.uiState.value.pickerFilter)
        val local = UUID.randomUUID()
        // An explicit host conversation key keeps the same thread across new intents, so the
        // filter must change even when the conversation does not.
        val thread = FlashThread(local = local, conversationKey = "host:conversation-a")

        fun pickerRoute(mimeType: String?) = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_GET_CONTENT,
            dataUriString = null,
            mimeType = mimeType,
            conversationKey = "conversation-a",
        )

        coordinator.applyIncomingRoute(pickerRoute("image/*"), thread)
        assertEquals(PickerMediaFilter.PHOTO_ONLY, coordinator.uiState.value.pickerFilter)

        coordinator.applyIncomingRoute(pickerRoute("video/*"), thread)
        assertEquals(PickerMediaFilter.VIDEO_ONLY, coordinator.uiState.value.pickerFilter)

        coordinator.applyIncomingRoute(
            pickerRoute("image/jpeg"),
            FlashThread(local = local, conversationKey = "host:conversation-b"),
        )
        assertEquals(PickerMediaFilter.PHOTO_ONLY, coordinator.uiState.value.pickerFilter)

        coordinator.applyIncomingRoute(
            FlashIncomingIntentRouter.resolve(action = null, dataUriString = null, mimeType = null),
            thread,
        )
        assertEquals(PickerMediaFilter.ALL, coordinator.uiState.value.pickerFilter)
    }

    @Test
    fun expirationChoiceSurvivesRoutingAndReceivedVideoPlayback() {
        val id = UUID.randomUUID()
        val route = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_VIEW,
            dataUriString = FlashMessageLink.encodeAppLink(id),
            mimeType = "video/mp4",
            extraMediaUriString = "content://flashpaper.test/received.mp4",
            extraShouldExpire = false,
        ) as FlashIncomingRoute.OpenReceivedFlash
        assertFalse(route.shouldExpire)

        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(
            thread = FlashThread(local = UUID.randomUUID()),
            selectedMessageLink = route.link?.canonicalAppLink,
            selectedMediaUri = route.mediaUriString,
            selectedMediaType = route.mediaTypeHint,
            selectedShouldExpire = route.shouldExpire,
        )
        assertFalse(coordinator.uiState.value.viewer!!.shouldExpire)

        coordinator.toggleViewerPlayback()
        assertTrue(coordinator.uiState.value.viewer!!.isPlaying)
        assertFalse(coordinator.uiState.value.viewer!!.shouldExpire)
        coordinator.onViewerPlaybackEnded()
        assertFalse(coordinator.uiState.value.viewer!!.isPlaying)
        assertFalse(coordinator.uiState.value.viewer!!.shouldExpire)
    }

    @Test
    fun restartingCameraChangesCaptureSessionAndRejectsOldCallbacks() {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive()
        coordinator.onPreviewAvailabilityChanged(true)

        val firstGeneration = coordinator.currentCameraGeneration
        val firstSession = coordinator.currentCaptureSession()
        assertNotNull(firstGeneration)
        assertNotNull(firstSession)
        assertTrue(coordinator.isCaptureSessionActive(firstSession!!))

        coordinator.stopCamera()
        coordinator.startCamera()
        val secondGeneration = coordinator.currentCameraGeneration
        val secondSession = coordinator.currentCaptureSession()
        assertNotNull(secondGeneration)
        assertNotEquals(firstGeneration, secondGeneration)
        assertFalse(coordinator.isCaptureSessionActive(firstSession))
        assertTrue(coordinator.isCaptureSessionActive(secondSession!!))

        coordinator.clearDraft()
        assertFalse(coordinator.isCaptureSessionActive(secondSession))
    }

    @Test
    fun cameraRestartPublishesNewGenerationThroughObservableState() {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive()

        val before = coordinator.uiState.value
        assertNotNull(before.cameraGeneration)
        assertEquals(coordinator.currentCameraGeneration, before.cameraGeneration)

        coordinator.stopCamera()
        assertNull(coordinator.uiState.value.cameraGeneration)
        coordinator.startCamera()
        val after = coordinator.uiState.value

        // The preview's rebind key lives in uiState, so a restart is observable even when every
        // other field ends up equal to the state before the restart.
        assertNotEquals(before.cameraGeneration, after.cameraGeneration)
        assertEquals(coordinator.currentCameraGeneration, after.cameraGeneration)
        assertEquals(before.copy(cameraGeneration = after.cameraGeneration), after)
        assertNotEquals(before, after)
    }

    @Test
    fun previewLossStopsRecordingWithoutDuplicateStopActions() {
        var stopCount = 0
        stopRecordingForPreviewLoss(previewAvailable = false, isRecording = true) { stopCount += 1 }
        stopRecordingForPreviewLoss(previewAvailable = true, isRecording = true) { stopCount += 1 }
        stopRecordingForPreviewLoss(previewAvailable = false, isRecording = false) { stopCount += 1 }
        assertEquals(1, stopCount)

        val coordinator = MessagesCompanionCoordinator()
        coordinator.startCamera()
        coordinator.onPreviewAvailabilityChanged(true)
        assertTrue(coordinator.onShutterPressed())
        coordinator.onRecordingStarted()
        coordinator.onPreviewAvailabilityChanged(false)
        assertFalse(coordinator.uiState.value.isRecording)
        assertFalse(coordinator.uiState.value.isShutterPressed)
    }

    @Test
    fun accessibilityActivationStopsRecordingInsteadOfTakingPhoto() {
        var pressCount = 0
        var photoCount = 0
        var stopCount = 0

        val handled = activateShutterAccessibility(
            isRecording = true,
            onPressDown = {
                pressCount += 1
                true
            },
            onTakePhoto = { photoCount += 1 },
            onStopRecording = { stopCount += 1 },
        )

        assertTrue(handled)
        assertEquals(0, pressCount)
        assertEquals(0, photoCount)
        assertEquals(1, stopCount)

        assertTrue(
            activateShutterAccessibility(
                isRecording = false,
                onPressDown = { true },
                onTakePhoto = { photoCount += 1 },
                onStopRecording = { stopCount += 1 },
            ),
        )
        assertEquals(1, photoCount)
        assertEquals(1, stopCount)
    }

    @Test
    fun cleanReleaseDuringDraftInitializationStartsThenStopsRecording() = runTest {
        val storageReady = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val press = ShutterPressSession(
            scope = this,
            holdThresholdMs = HOLD_MS,
            onHoldBeginVideo = {
                events += "beginRequested"
                storageReady.await()
                events += "recordingStarted"
                true
            },
        )

        advanceTimeBy(HOLD_MS + 1)
        assertEquals(listOf("beginRequested"), events)

        // Finger lifts while draft storage is still initializing.
        press.release(
            endedCleanly = true,
            onTapPhoto = { events += "photo" },
            onReleaseVideo = { events += "stop" },
            onCancelPress = { events += "cancel" },
        )
        runCurrent()
        assertEquals(listOf("beginRequested"), events)

        storageReady.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("beginRequested", "recordingStarted", "stop"), events)
    }

    @Test
    fun shutterReleaseDecisionsCoverTapCancelAndStartedVideo() = runTest {
        fun session(events: MutableList<String>, began: Boolean = true) = ShutterPressSession(
            scope = this,
            holdThresholdMs = HOLD_MS,
            onHoldBeginVideo = {
                events += "begin"
                began
            },
        )
        fun ShutterPressSession.releaseInto(events: MutableList<String>, cleanly: Boolean) = release(
            endedCleanly = cleanly,
            onTapPhoto = { events += "photo" },
            onReleaseVideo = { events += "stop" },
            onCancelPress = { events += "cancel" },
        )

        val tap = mutableListOf<String>()
        session(tap).also { advanceTimeBy(HOLD_MS / 2) }.releaseInto(tap, cleanly = true)
        advanceUntilIdle()
        assertEquals(listOf("photo"), tap)

        val cancelled = mutableListOf<String>()
        session(cancelled).also { advanceTimeBy(HOLD_MS / 2) }.releaseInto(cancelled, cleanly = false)
        advanceUntilIdle()
        assertEquals(listOf("cancel"), cancelled)

        val recorded = mutableListOf<String>()
        session(recorded).also { advanceTimeBy(HOLD_MS + 1) }.releaseInto(recorded, cleanly = true)
        advanceUntilIdle()
        assertEquals(listOf("begin", "stop"), recorded)

        val refused = mutableListOf<String>()
        session(refused, began = false).also { advanceTimeBy(HOLD_MS + 1) }.releaseInto(refused, cleanly = true)
        advanceUntilIdle()
        assertEquals(listOf("begin"), refused)
    }

    @Test
    fun keyboardHeightCommitsOnlyAfterAnimationSettles() = runTest {
        val viewport = 400f
        val commits = mutableListOf<Pair<Float, Float>>()
        flow {
            emit(KeyboardGeometrySample(imeWidthDp = viewport, imeHeightDp = 180f, navBarDp = 24f))
            delay(40)
            emit(KeyboardGeometrySample(imeWidthDp = viewport, imeHeightDp = 240f, navBarDp = 24f))
            delay(40)
            emit(KeyboardGeometrySample(imeWidthDp = viewport, imeHeightDp = 300f, navBarDp = 24f))
            delay(120)
            // Settled but floating (not full width): rejected by the docked filter.
            emit(KeyboardGeometrySample(imeWidthDp = 300f, imeHeightDp = 280f, navBarDp = 24f))
            delay(120)
            // Collapsed keyboard is not taller than the nav bar: rejected.
            emit(KeyboardGeometrySample(imeWidthDp = viewport, imeHeightDp = 0f, navBarDp = 24f))
            delay(120)
        }.collectSettledKeyboardMeasurements(viewportWidthDp = viewport, settleMs = 100) { width, height ->
            commits += width to height
        }

        assertEquals(listOf(viewport to 300f), commits)
    }

    @Test
    fun photoNormalizationUsesRequestedLimitForDecodeAndFinalDimensions() {
        val landscape = FlashMediaCompositor.computeNormalizationSize(4000, 2000, 640)
        assertEquals(640, landscape.width)
        assertEquals(320, landscape.height)
        val portrait = FlashMediaCompositor.computeNormalizationSize(2000, 4000, 640)
        assertEquals(320, portrait.width)
        assertEquals(640, portrait.height)
        assertEquals(4, FlashMediaCompositor.computePowerOfTwoSampleSize(4000, 2000, 640))

        val unchanged = FlashMediaCompositor.computeNormalizationSize(640, 320, 640)
        assertEquals(640, unchanged.width)
        assertEquals(320, unchanged.height)
        val onePixel = FlashMediaCompositor.computeNormalizationSize(4000, 1, 1)
        assertEquals(1, onePixel.width)
        assertEquals(1, onePixel.height)
    }

    @Test
    fun everyNewFlashPathReadsCurrentCameraCapabilities() {
        var capabilities = MessagesCameraCapabilities(
            hasCameraHardware = false,
            hasCameraPermission = false,
            cameraPermissionDeniedPermanently = true,
        )
        val coordinator = MessagesCompanionCoordinator(cameraCapabilities = { capabilities })
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.openReceivedFlash(
            linkUrl = FlashMessageLink.encodeAppLink(),
            mediaUriString = "content://flashpaper.test/received.jpg",
            mediaType = CaptureMediaType.PHOTO,
        )
        assertNotNull(coordinator.uiState.value.viewer)

        coordinator.onViewerFlashBack()
        assertFalse(coordinator.uiState.value.cameraSessionActive)
        assertEquals(
            CameraWelcomeState.noCameraHardware().message,
            (coordinator.uiState.value.welcomeState as CameraWelcomeState.Visible).message,
        )

        coordinator.replyInConversation()
        assertFalse(coordinator.uiState.value.cameraSessionActive)
        capabilities = MessagesCameraCapabilities()
        coordinator.dismissAlert()
        coordinator.newFlash()
        assertTrue(coordinator.uiState.value.cameraSessionActive)
    }

    @Test
    fun discardAndSuccessfulEditCleanOnlySupersededDrafts() = runTest {
        val root = Files.createTempDirectory("flashpaper-discard-cleanup").toFile()
        try {
            val coordinator = MessagesCompanionCoordinator()
            coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
            val discarded = FlashDraftFiles.create(root).apply {
                photoFile.writeBytes(byteArrayOf(1, 2, 3))
            }
            val failed = coordinator.insertCapture(
                media = FlashMedia.Photo(discarded.photoFile, discarded),
                deliveryHandler = { Result.failure(IOException("synthetic")) },
            )
            assertFalse(failed)
            assertTrue(discarded.directory.exists())

            coordinator.discardFailedInsert()
            assertFalse(discarded.directory.exists())
            assertNull(coordinator.uiState.value.alert)

            val original = FlashDraftFiles.create(root).apply {
                photoFile.writeBytes(byteArrayOf(4, 5, 6))
            }
            val edited = FlashDraftFiles.create(root).apply {
                editedPhotoFile.writeBytes(byteArrayOf(7, 8, 9))
            }
            val originalMedia = FlashMedia.Photo(original.photoFile, original)
            val editedMedia = FlashMedia.Photo(edited.editedPhotoFile, edited)
            val delivered = mutableListOf<FlashMessagePayload>()
            val inserted = coordinator.insertCapture(
                media = originalMedia,
                prepareMedia = { _, _ -> Result.success(editedMedia) },
                deliveryHandler = { payload ->
                    delivered.add(payload)
                    Result.success(Unit)
                },
            )

            assertTrue(inserted)
            assertFalse(original.directory.exists())
            assertTrue(edited.directory.exists())
            assertEquals(edited.editedPhotoFile, delivered.single().localFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun insertionExceptionsRecoverAndPreserveOriginalForRetry() = runTest {
        val root = Files.createTempDirectory("flashpaper-exception-retry").toFile()
        try {
            val coordinator = MessagesCompanionCoordinator()
            coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
            val files = FlashDraftFiles.create(root).apply {
                photoFile.writeBytes(byteArrayOf(10, 11))
            }
            val media = FlashMedia.Photo(files.photoFile, files)

            val inserted = coordinator.insertCapture(
                media = media,
                prepareMedia = { _, _ -> throw IOException("synthetic") },
                deliveryHandler = { Result.success(Unit) },
            )
            assertFalse(inserted)
            assertFalse(coordinator.uiState.value.isBusy)
            assertFalse(coordinator.uiState.value.isInserting)
            assertTrue(coordinator.uiState.value.alert is FlashAlertState.InsertFailed)
            assertTrue(files.photoFile.exists())

            coordinator.dismissAlert()
            val retry = coordinator.insertCapture(
                media = media,
                deliveryHandler = { Result.success(Unit) },
            )
            assertTrue(retry)
            assertFalse(coordinator.uiState.value.isBusy)
            assertFalse(coordinator.uiState.value.isInserting)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun insertionCancellationRestoresIdleStateAndCleansCancelledDraft() = runTest {
        val root = Files.createTempDirectory("flashpaper-cancel-recovery").toFile()
        try {
            val coordinator = MessagesCompanionCoordinator()
            coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
            val files = FlashDraftFiles.create(root).apply {
                photoFile.writeBytes(byteArrayOf(12, 13))
            }

            val cancellation = runCatching {
                coordinator.insertCapture(
                    media = FlashMedia.Photo(files.photoFile, files),
                    prepareMedia = { _, _ -> throw CancellationException("synthetic") },
                    deliveryHandler = { Result.success(Unit) },
                )
            }.exceptionOrNull()

            assertTrue(cancellation is CancellationException)
            assertFalse(coordinator.uiState.value.isBusy)
            assertFalse(coordinator.uiState.value.isInserting)
            assertNull(coordinator.uiState.value.alert)
            assertFalse(files.directory.exists())

            val retryFiles = FlashDraftFiles.create(root).apply {
                photoFile.writeBytes(byteArrayOf(14, 15))
            }
            val retry = coordinator.insertCapture(
                media = FlashMedia.Photo(retryFiles.photoFile, retryFiles),
                deliveryHandler = { Result.success(Unit) },
            )
            assertTrue(retry)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cropMatchedVideoSizeUsesEditorAspectAndCodecSafeDimensions() {
        val size = VideoTrackLayout.computeCropMatchedSize(
            canvasWidth = 402f,
            canvasHeight = 420f,
            sourceWidth = 180,
            sourceHeight = 320,
        )
        assertEquals(180, size.width)
        assertEquals(188, size.height)
        assertEquals(0, size.width % 2)
        assertEquals(0, size.height % 2)
    }

    private companion object {
        const val HOLD_MS: Long = MessagesCompanionCoordinator.HOLD_TO_RECORD_THRESHOLD_MS
    }
}
