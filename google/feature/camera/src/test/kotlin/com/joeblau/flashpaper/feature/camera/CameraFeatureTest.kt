package com.joeblau.flashpaper.feature.camera

import android.graphics.Bitmap
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.joeblau.flashpaper.core.camera.CameraState
import com.joeblau.flashpaper.core.camera.CameraZoomCommand
import com.joeblau.flashpaper.core.camera.VideoCaptureController
import com.joeblau.flashpaper.core.camera.VideoRecordingResult
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.CameraSensorControlState
import com.joeblau.flashpaper.core.editor.EditorSwatchColors
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.captureCanvasHeightPx
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.ReachabilityMonitor
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.joeblau.flashpaper.core.sensors.CaptureSensorCoordinator
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.LocationBackend
import com.joeblau.flashpaper.core.sensors.LocationFix
import com.joeblau.flashpaper.core.sensors.LocationGeocoder
import com.joeblau.flashpaper.core.sensors.LocationSensor
import com.joeblau.flashpaper.core.sensors.MotionBackend
import com.joeblau.flashpaper.core.sensors.MotionSensor
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.math.PI
import kotlin.math.min

@OptIn(ExperimentalCoroutinesApi::class)
class CameraFeatureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val activeStores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        activeStores.forEach { it.clear() }
        activeStores.clear()
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // 1. 3-Second Cancel-Send State Machine & Concurrent Captures
    // -------------------------------------------------------------------------

    @Test
    fun pendingSendStateMachineHoldsReadyPayloadUntilCountdownElapsesAndHandlesLateReady() {
        val machine = PendingSendStateMachine<String>()
        val w1 = CancelSendWindow.start(sendId = "s1", nowMs = 1_000L, durationMs = 3_000L)

        machine.begin(w1)
        assertTrue(machine.contains("s1"))
        assertEquals(w1, machine.latestWindow)
        assertFalse(machine.isSending)

        // Payload ready BEFORE 3s countdown elapses must NOT dispatch early.
        assertNull(machine.markPayloadReady("asset-1", "s1"))
        assertFalse(machine.isSending)

        // When countdown elapses, ready payload is returned immediately and state becomes Uploading.
        assertEquals("asset-1", machine.markCountdownElapsed("s1"))
        assertNull(machine.latestWindow)
        assertTrue(machine.isSending)

        // Finish after upload returns null (assets are no longer unsent countdown assets).
        assertNull(machine.finish("s1"))
        assertFalse(machine.isSending)

        // Second send where countdown elapses BEFORE payload is ready enters Preparing,
        // then dispatches immediately when payload arrives.
        val w2 = CancelSendWindow.start(sendId = "s2", nowMs = 5_000L, durationMs = 3_000L)
        machine.begin(w2)
        assertNull(machine.markCountdownElapsed("s2"))
        assertTrue(machine.isSending)
        assertEquals("asset-2", machine.markPayloadReady("asset-2", "s2"))
        assertTrue(machine.isSending)
    }

    @Test
    fun cancelBeforeThreeSecondsAbortsSendCleansTempFileAndPlaysCancelHaptic() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()

        val capturedFiles = mutableListOf<File>()
        val sendId = env.viewModel.capturePhotoWithCaptureBlock(
            group = group,
            captureRawPhoto = { rawFile ->
                rawFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                capturedFiles.add(rawFile)
                Result.success(rawFile)
            },
        )
        assertNotNull(sendId)
        runCurrent()

        // Shutter haptic fired, cancel window active, nothing uploaded yet.
        assertEquals(1, env.haptics.countOf(HapticCue.SHUTTER))
        assertNotNull(env.viewModel.uiState.value.cancelSendWindow)
        assertTrue(env.messages.sentCalls.isEmpty())

        // Advance 1.5s (still inside the 3-second cancel window) and cancel.
        advanceTimeBy(1_500L)
        runCurrent()
        assertTrue(env.messages.sentCalls.isEmpty())

        val cancelled = env.viewModel.cancelLatestSend()
        assertTrue(cancelled)
        runCurrent()

        assertEquals(1, env.haptics.countOf(HapticCue.CANCEL))
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertNull(env.viewModel.uiState.value.activeFlight)

        // Advance well past 3s — send must NEVER dispatch!
        advanceTimeBy(5_000L)
        advanceUntilIdle()
        assertTrue(env.messages.sentCalls.isEmpty())
        assertEquals(0, env.haptics.countOf(HapticCue.SUCCESS))
        assertTrue(capturedFiles.all { !it.exists() })
    }

    @Test
    fun timeoutAtThreeSecondsDispatchesSendPlaysSuccessAndAutoSavesWhenEnabled() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Family")
        env.groups.setGroups(listOf(group))
        env.preferences.setAutoSave(true)
        advanceUntilIdle()

        env.viewModel.capturePhotoWithCaptureBlock(
            group = group,
            captureRawPhoto = { rawFile ->
                rawFile.writeBytes(byteArrayOf(9, 8, 7, 6))
                Result.success(rawFile)
            },
        )
        runCurrent()

        // At 2999ms, send must still be waiting in countdown.
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS - 1L)
        runCurrent()
        assertTrue(env.messages.sentCalls.isEmpty())
        assertNotNull(env.viewModel.uiState.value.cancelSendWindow)

        // Crossing 3000ms dispatches send, triggers SUCCESS haptic, and invokes auto-save.
        advanceTimeBy(1L)
        advanceUntilIdle()

        assertEquals(1, env.messages.sentCalls.size)
        val sent = env.messages.sentCalls.single()
        assertEquals("g1", sent.group.id)
        assertEquals(CaptureMediaType.PHOTO, sent.mediaType)
        assertEquals(1, env.haptics.countOf(HapticCue.SUCCESS))
        assertEquals(1, env.autoSaver.savedMediaTypes.size)
        assertEquals(CaptureMediaType.PHOTO, env.autoSaver.savedMediaTypes.single())
        assertTrue(env.autoSaver.savedFileNames.single().startsWith("1750000000.000000-photo_out_"))
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
    }

    @Test
    fun outboxFilenamesPreserveChronologicalOrderAcrossMediaPrefixes() {
        val olderPhoto = cameraOutboxFileName("photo_out", "jpg", 1_750_000_000_000L, "photo-id")
        val newerVideo = cameraOutboxFileName("video_out", "mp4", 1_750_000_001_000L, "video-id")

        assertTrue(olderPhoto < newerVideo)
        assertEquals(
            listOf(newerVideo, olderPhoto),
            listOf(olderPhoto, newerVideo).sortedDescending(),
        )
        assertTrue(olderPhoto.startsWith("1750000000.000000-photo_out_"))
        assertTrue(newerVideo.startsWith("1750000001.000000-video_out_"))
    }

    @Test
    fun overlappingCapturesKeepIndependentDeadlinesAndCancelOnlyLatest() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val groupA = sampleGroup("gA", "Alpha")
        val groupB = sampleGroup("gB", "Beta")
        env.groups.setGroups(listOf(groupA, groupB))
        advanceUntilIdle()

        // Capture A at t = 0ms
        val sendA = env.viewModel.capturePhotoWithCaptureBlock(group = groupA) { f ->
            f.writeBytes(byteArrayOf(1))
            Result.success(f)
        }
        runCurrent()
        assertEquals(sendA, env.viewModel.uiState.value.cancelSendWindow?.sendId)

        // Capture B at t = 1500ms
        advanceTimeBy(1_500L)
        val sendB = env.viewModel.capturePhotoWithCaptureBlock(group = groupB) { f ->
            f.writeBytes(byteArrayOf(2))
            Result.success(f)
        }
        runCurrent()
        assertEquals(sendB, env.viewModel.uiState.value.cancelSendWindow?.sendId)

        // Cancel latest at t = 2000ms -> cancels ONLY B; A's window stays active!
        advanceTimeBy(500L)
        assertTrue(env.viewModel.cancelLatestSend())
        runCurrent()
        assertEquals(sendA, env.viewModel.uiState.value.cancelSendWindow?.sendId)

        // Advance to t = 3000ms -> A dispatches, B never dispatches!
        advanceTimeBy(1_000L)
        advanceUntilIdle()

        assertEquals(1, env.messages.sentCalls.size)
        assertEquals("gA", env.messages.sentCalls.single().group.id)
    }

    @Test
    fun slowPreparationPastThreeSecondsShowsUploadingAndDispatchesWhenReady() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "SlowGroup")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()

        val slowCaptureGate = CompletableDeferred<Unit>()
        env.viewModel.capturePhotoWithCaptureBlock(group = group) { f ->
            slowCaptureGate.await()
            f.writeBytes(byteArrayOf(42))
            Result.success(f)
        }
        runCurrent()

        // Countdown expires at 3000ms while capture is still blocked -> enters Preparing (`isUploading == true`)
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
        runCurrent()
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertTrue(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())

        // Once raw photo completes, upload dispatches immediately!
        slowCaptureGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, env.messages.sentCalls.size)
        assertFalse(env.viewModel.uiState.value.isUploading)
    }

    // -------------------------------------------------------------------------
    // 2. Edits clear after each capture
    // -------------------------------------------------------------------------

    @Test
    fun cameraClearsEditsAfterEachCaptureEvenForAPreviouslyLockedGroup() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val groupA = sampleGroup("groupA", "Besties")
        val groupB = sampleGroup("groupB", "Coworkers")
        env.groups.setGroups(listOf(groupA, groupB))
        advanceUntilIdle()

        // Stale lock actions must not bring back edit retention.
        env.viewModel.onSensorControlTapped(SensorSetting.LOCK, groupA)
        runCurrent()
        assertFalse(env.viewModel.uiState.value.sensorPreferences.keepsEdits(groupA.id))

        // Add drawing stroke + caption text.
        val sampleStroke = InkStroke(
            points = listOf(NormalizedPoint(0.2f, 0.3f), NormalizedPoint(0.6f, 0.7f)),
            colorArgb = 0xFFFFFFFFL,
            widthDp = 12f,
        )
        env.viewModel.openEditorTool(CameraEditorTool.TEXT)
        env.viewModel.updateCaptionText("Secret A")
        env.viewModel.addDrawingStroke(sampleStroke)
        env.viewModel.dismissEditor()

        // The current capture includes the watermark.
        env.viewModel.capturePhotoWithCaptureBlock(group = groupA) { f ->
            f.writeBytes(byteArrayOf(1))
            Result.success(f)
        }
        runCurrent()

        assertEquals(1, env.mediaProcessor.preparedPhotoCalls.size)
        assertTrue(env.mediaProcessor.preparedPhotoCalls[0].hasWatermark)
        assertEquals("Secret A", env.mediaProcessor.preparedPhotoCalls[0].editState.text.text)
        assertTrue(env.viewModel.uiState.value.editState.isWatermarkClean)

        env.viewModel.capturePhotoWithCaptureBlock(group = groupB) { f ->
            f.writeBytes(byteArrayOf(2))
            Result.success(f)
        }
        runCurrent()

        assertEquals(2, env.mediaProcessor.preparedPhotoCalls.size)
        assertFalse(env.mediaProcessor.preparedPhotoCalls[1].hasWatermark)
        assertEquals("", env.mediaProcessor.preparedPhotoCalls[1].editState.text.text)
        assertTrue(env.mediaProcessor.preparedPhotoCalls[1].editState.drawing.isEmpty)
        // Canvas is now clean.
        assertTrue(env.viewModel.uiState.value.editState.isWatermarkClean)

        // Returning to the same group does not restore the previous caption.
        env.viewModel.capturePhotoWithCaptureBlock(group = groupA) { f ->
            f.writeBytes(byteArrayOf(3))
            Result.success(f)
        }
        runCurrent()

        assertEquals(3, env.mediaProcessor.preparedPhotoCalls.size)
        assertFalse(env.mediaProcessor.preparedPhotoCalls[2].hasWatermark)
        assertTrue(env.viewModel.uiState.value.editState.isWatermarkClean)
    }

    @Test
    fun drawingToolbarActionsApplyToTheCurrentDrawingInsideTheStateUpdate() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val stroke = InkStroke(
            points = listOf(NormalizedPoint(0.2f, 0.3f), NormalizedPoint(0.6f, 0.7f)),
            colorArgb = 0xFFFFFFFFL,
            widthDp = 12f,
        )
        val second = stroke.copy(colorArgb = 0xFFFF3B30L)
        val third = stroke.copy(colorArgb = 0xFF007AFFL)
        env.viewModel.openEditorTool(CameraEditorTool.DRAW)
        env.viewModel.addDrawingStroke(stroke)
        env.viewModel.addDrawingStroke(second)

        // Picks dispatched while a newer stroke commit already landed: the commit survives and both picks apply.
        env.viewModel.addDrawingStroke(third)
        env.viewModel.updateDrawing { it.selectColor(EditorSwatchColors.PURPLE) }
        env.viewModel.updateDrawing { it.selectWidth(25f) }
        val drawing = env.viewModel.uiState.value.editState.drawing
        assertEquals(listOf(stroke, second, third), drawing.strokes)
        assertEquals(EditorSwatchColors.PURPLE, drawing.selectedColorArgb)
        assertEquals(25f, drawing.strokeWidthDp)

        env.viewModel.updateDrawing { it.clear() }
        assertTrue(env.viewModel.uiState.value.editState.drawing.isEmpty)
        assertEquals(EditorSwatchColors.PURPLE, env.viewModel.uiState.value.editState.drawing.selectedColorArgb)
        env.viewModel.dismissEditor()
    }

    // -------------------------------------------------------------------------
    // 3. CaptureFlight Parabolic Arc Interpolation & Bounds
    // -------------------------------------------------------------------------

    @Test
    fun captureFlightParabolicArcHitsAllAppleKeyframesAndBounds() {
        val preview = FlightRect(left = 0f, top = 0f, width = 1080f, height = 1600f)
        // Rightmost tile on bottom row of 4x2 grid
        val targetRight = FlightRect(left = 810f, top = 1870f, width = 270f, height = 270f)
        val liftPx = 30f

        val startX = preview.centerX // 540
        val startY = preview.centerY // 800
        val endX = targetRight.centerX // 945
        val endY = targetRight.centerY // 2005
        val dx = endX - startX // +405
        val fit = min(targetRight.width / preview.width, targetRight.height / preview.height)
        val expectedTiltRad = (dx / preview.width) * CaptureFlightMath.TILT_COEFFICIENT_RAD

        // t = 0.00: preview center, full scale, zero rotation, fully opaque, no tile flash
        val f0 = CaptureFlightMath.evaluate(0.00f, preview, targetRight, liftPx)
        assertEquals(startX, f0.centerX, 0.01f)
        assertEquals(startY, f0.centerY, 0.01f)
        assertEquals(1.00f, f0.scale, 0.001f)
        assertEquals(0.0f, f0.rotationRadians, 0.001f)
        assertEquals(1.0f, f0.cardAlpha, 0.001f)
        assertEquals(0.0f, f0.tileFlashAlpha, 0.001f)

        // t = 0.22: lifted -liftPx vertically, drifted +5% dx, scale 0.86, tilted toward right tile
        val fLift = CaptureFlightMath.evaluate(0.22f, preview, targetRight, liftPx)
        assertEquals(startX + dx * 0.05f, fLift.centerX, 0.05f)
        assertEquals(startY - liftPx, fLift.centerY, 0.05f)
        assertTrue("Card should lift above preview center", fLift.centerY < startY)
        assertEquals(0.86f, fLift.scale, 0.005f)
        assertEquals(expectedTiltRad, fLift.rotationRadians, 0.001f)
        assertEquals((expectedTiltRad * 180.0 / PI).toFloat(), fLift.rotationDegrees, 0.05f)
        assertTrue("Tilt should be positive when flying right", fLift.rotationRadians > 0f)
        assertEquals(1.0f, fLift.cardAlpha, 0.001f)
        assertEquals(0.0f, fLift.tileFlashAlpha, 0.001f)

        // Left tile tilts in opposite (negative) direction
        val targetLeft = FlightRect(left = 0f, top = 1870f, width = 270f, height = 270f)
        val fLiftLeft = CaptureFlightMath.evaluate(0.22f, preview, targetLeft, liftPx)
        assertTrue("Tilt should be negative when flying left", fLiftLeft.rotationRadians < 0f)

        // t = 0.76: arrives above the landing tile before the downward drop, un-rotated
        val fHover = CaptureFlightMath.evaluate(0.76f, preview, targetRight, liftPx)
        assertEquals(endX - dx * 0.04f, fHover.centerX, 0.05f)
        assertEquals(endY - targetRight.height * 0.80f, fHover.centerY, 0.05f)
        assertTrue("Card must hover above landing tile before dropping", fHover.centerY < endY)
        assertEquals(fit * 1.55f, fHover.scale, 0.005f)
        assertEquals(0.0f, fHover.rotationRadians, 0.001f)
        assertEquals(1.0f, fHover.cardAlpha, 0.001f)

        // t = 0.93: drops squarely onto tile center, tile flash peaks at 0.24, card is fading
        val fImpact = CaptureFlightMath.evaluate(0.93f, preview, targetRight, liftPx)
        assertEquals(endX, fImpact.centerX, 0.05f)
        assertEquals(endY, fImpact.centerY, 0.05f)
        assertEquals(fit * 0.82f, fImpact.scale, 0.005f)
        assertEquals(CaptureFlightMath.TILE_FLASH_PEAK_ALPHA, fImpact.tileFlashAlpha, 0.005f)
        assertTrue(fImpact.cardAlpha in 0.1f..0.9f)

        // t = 1.00: settled on tile center, shrunk to fit * 0.55, invisible, flash gone
        val fEnd = CaptureFlightMath.evaluate(1.00f, preview, targetRight, liftPx)
        assertEquals(endX, fEnd.centerX, 0.05f)
        assertEquals(endY, fEnd.centerY, 0.05f)
        assertEquals(fit * 0.55f, fEnd.scale, 0.005f)
        assertEquals(0.0f, fEnd.cardAlpha, 0.001f)
        assertEquals(0.0f, fEnd.tileFlashAlpha, 0.001f)

        // Dense 100-step sweep sanity check: finite, bounded, no overshoot past vertical envelope
        for (step in 0..100) {
            val t = step / 100f
            val f = CaptureFlightMath.evaluate(t, preview, targetRight, liftPx)
            assertTrue(f.centerX.isFinite() && f.centerY.isFinite())
            assertTrue(f.scale > 0f && f.scale <= 1.05f)
            assertTrue(f.centerY >= startY - liftPx - 1f)
            assertTrue(f.centerY <= endY + 1f)
            assertTrue(f.cardAlpha in 0f..1f)
            assertTrue(f.tileFlashAlpha in 0f..CaptureFlightMath.TILE_FLASH_PEAK_ALPHA + 0.001f)
        }

        // Reduced-motion tile flash fallback (0.32 -> 0.0 over 180ms)
        assertEquals(0.32f, CaptureFlightMath.evaluateReducedMotionFlash(0f), 0.001f)
        assertEquals(0.16f, CaptureFlightMath.evaluateReducedMotionFlash(0.5f), 0.001f)
        assertEquals(0.00f, CaptureFlightMath.evaluateReducedMotionFlash(1f), 0.001f)

        // Thumbnail sample-size calculation targeting 896px max dimension
        assertEquals(4, CaptureFlightMath.computeThumbnailSampleSize(4032, 3024, 896))
        assertEquals(2, CaptureFlightMath.computeThumbnailSampleSize(1080, 1920, 896))
        assertEquals(1, CaptureFlightMath.computeThumbnailSampleSize(600, 800, 896))
    }

    // -------------------------------------------------------------------------
    // 4. Single-Group vs Multi-Group Sensor Toggle & Explicit Consent Prompt
    // -------------------------------------------------------------------------

    @Test
    fun groupIndicatorsRespectPermissions() {
        val family = sampleGroup("g1", "Family")
        val friends = sampleGroup("g2", "Friends")
        val control = CameraSensorControlState(
            setting = SensorSetting.WEATHER,
            groups = listOf(family, friends),
            enabledGroupIds = setOf(friends.id),
        )
        assertFalse(control.isOnFor(family))
        assertTrue(control.isOnFor(friends))
        assertFalse(control.copy(isAllowed = false).isOnFor(friends))
        assertFalse(control.copy(isEnabled = false).isOnFor(friends))
    }

    @Test
    fun removingAGroupCancelsPendingSensorConsentAndIgnoresStaleSwitches() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val family = sampleGroup("g1", "Family")
        val friends = sampleGroup("g2", "Friends")
        env.groups.setGroups(listOf(family, friends))
        advanceUntilIdle()
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, family)
        assertNotNull(env.viewModel.uiState.value.pendingSensorConsent)
        env.groups.setGroups(listOf(friends))
        advanceUntilIdle()
        env.viewModel.confirmSensorConsent()
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, family)
        advanceUntilIdle()
        assertNull(env.viewModel.uiState.value.pendingSensorConsent)
        assertTrue(env.viewModel.uiState.value.weatherControl.enabledGroupIds.isEmpty())
    }

    @Test
    fun firstTimeSensorToggleShowsExplicitConsentPromptAndAppliesPerGroupAfterConfirmation() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val g1 = sampleGroup("g1", "Close Friends")
        val g2 = sampleGroup("g2", "Hiking Club")
        env.groups.setGroups(listOf(g1))
        advanceUntilIdle()

        // The Weather switch still prompts for consent when there is just one group.
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, targetGroup = g1)
        runCurrent()

        val consent = env.viewModel.uiState.value.pendingSensorConsent
        assertNotNull(consent)
        assertEquals(SensorSetting.WEATHER, consent?.setting)
        assertEquals(g1, consent?.targetGroup)
        assertEquals(SensorSharingPrompt.WEATHER, consent?.prompt)
        assertFalse(env.viewModel.uiState.value.weatherControl.isActive)

        // Dismissing consent keeps Weather off.
        env.viewModel.dismissSensorConsent()
        runCurrent()
        assertNull(env.viewModel.uiState.value.pendingSensorConsent)
        assertFalse(env.viewModel.uiState.value.weatherControl.isActive)

        // Re-tap and confirm consent -> enables Weather for g1 and persists global consent.
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, targetGroup = g1)
        env.viewModel.confirmSensorConsent()
        advanceUntilIdle()

        assertNull(env.viewModel.uiState.value.pendingSensorConsent)
        assertTrue(env.preferences.globalSensorPauses.value.hasWeatherConsent)
        assertTrue(env.viewModel.uiState.value.weatherControl.isActive)
        assertEquals(setOf("g1"), env.viewModel.uiState.value.weatherControl.enabledGroupIds)

        // Adding a second group does not require a second consent prompt.
        env.groups.setGroups(listOf(g1, g2))
        advanceUntilIdle()

        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, targetGroup = g2)
        runCurrent()
        assertNull(env.viewModel.uiState.value.pendingSensorConsent)
        assertEquals(setOf("g1", "g2"), env.viewModel.uiState.value.weatherControl.enabledGroupIds)

        // Turning g1 OFF leaves g2 ON.
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, targetGroup = g1)
        runCurrent()
        assertEquals(setOf("g2"), env.viewModel.uiState.value.weatherControl.enabledGroupIds)
        assertTrue(env.viewModel.uiState.value.weatherControl.isActive)

        // Globally pausing Weather disables the control while preserving g2's underlying selection.
        env.preferences.updateGlobalSensorPauses { it.copy(weatherPaused = true) }
        advanceUntilIdle()
        assertFalse(env.viewModel.uiState.value.weatherControl.isActive)
        assertFalse(env.viewModel.uiState.value.weatherControl.isEnabled)
        assertEquals(setOf("g2"), env.viewModel.uiState.value.sensorPreferences.activeGroupsFor(SensorSetting.WEATHER))
    }

    @Test
    fun deniedSensorAccessIncludesSettingsHintInConsentPrompt() = runTest(testDispatcher) {
        val env = createEnvironment(
            scope = this,
            sensorAccessProvider = object : SensorAccessProvider {
                override fun accessFor(setting: SensorSetting): SensorAccess =
                    if (setting == SensorSetting.LOCK) SensorAccess.AUTHORIZED else SensorAccess.DENIED

                override fun isMotionHardwareAvailable(): Boolean = true
            },
        )
        val g1 = sampleGroup("g1", "Roadtrip")
        env.groups.setGroups(listOf(g1))
        advanceUntilIdle()

        env.viewModel.onSensorControlTapped(SensorSetting.LOCATION, g1)
        runCurrent()

        val consent = env.viewModel.uiState.value.pendingSensorConsent
        assertNotNull(consent)
        assertEquals(SensorAccess.DENIED, consent?.access)
        assertTrue(consent!!.prompt.formattedMessage(consent.access).contains("Android Settings"))
    }

    @Test
    fun undecidedPermissionQueuesRequestAndEnablesGroupOnlyAfterGrant() = runTest(testDispatcher) {
        var access = SensorAccess.NOT_DETERMINED
        val provider = object : SensorAccessProvider {
            override fun accessFor(setting: SensorSetting): SensorAccess =
                if (setting == SensorSetting.LOCK) SensorAccess.AUTHORIZED else access

            override fun isMotionHardwareAvailable(): Boolean = true
        }
        val env = createEnvironment(this, sensorAccessProvider = provider)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()

        env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
        assertNotNull(env.viewModel.uiState.value.pendingSensorConsent)
        env.viewModel.confirmSensorConsent()
        runCurrent()

        assertTrue(env.preferences.globalSensorPauses.value.hasMotionConsent)
        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
        assertEquals(
            CameraTransientEffect.RequestSensorPermission(SensorSetting.MOTION),
            withTimeoutOrNull(1_000L) { env.viewModel.effects.first() },
        )

        // Denying the OS prompt consumes the single-use pending enable so an unrelated later grant
        // never silently turns on sharing for the group (F033).
        access = SensorAccess.DENIED
        env.viewModel.onPermissionResultChanged()
        runCurrent()
        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        access = SensorAccess.AUTHORIZED
        env.viewModel.onPermissionResultChanged()
        runCurrent()
        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        // Re-tapping once authorized enables the group explicitly.
        env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
        runCurrent()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
    }

    @Test
    fun deniedConsentQueuesSettingsAndDoesNotEnableUntilAuthorization() = runTest(testDispatcher) {
        var access = SensorAccess.DENIED
        val provider = object : SensorAccessProvider {
            override fun accessFor(setting: SensorSetting): SensorAccess =
                if (setting == SensorSetting.LOCK) SensorAccess.AUTHORIZED else access

            override fun isMotionHardwareAvailable(): Boolean = true
        }
        val env = createEnvironment(this, sensorAccessProvider = provider)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()

        env.viewModel.onSensorControlTapped(SensorSetting.LOCATION, group)
        env.viewModel.confirmSensorConsent()
        runCurrent()

        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
        assertEquals(
            CameraTransientEffect.OpenAppSettings,
            withTimeoutOrNull(1_000L) { env.viewModel.effects.first() },
        )

        access = SensorAccess.AUTHORIZED
        env.viewModel.onPermissionResultChanged()
        runCurrent()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
    }

    @Test
    fun deniedAndUndecidedAccessRemainDistinct() {
        assertEquals(SensorAccess.NOT_DETERMINED, accessWithoutGrantedPermission(hasRequestedBefore = false))
        assertEquals(SensorAccess.DENIED, accessWithoutGrantedPermission(hasRequestedBefore = true))
    }

    @Test
    fun accountSwitchDropsPreviousAccountsSensorChoices() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        env.preferences.updateGlobalSensorPauses { it.copy(hasMotionConsent = true) }
        advanceUntilIdle()
        env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
        runCurrent()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        env.users.setCurrentUser(FlashUser(uid = "user-2", displayName = "Bob"))
        advanceUntilIdle()

        assertEquals("user-2", env.viewModel.uiState.value.sensorPreferences.accountUid)
        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
        assertTrue(env.viewModel.uiState.value.sensorPreferences.groupBitmasks.isEmpty())
    }

    @Test
    fun accountChangeDuringConsentConfirmationDropsDelayedEnable() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()
        env.viewModel.onSensorControlTapped(SensorSetting.WEATHER, group)
        assertNotNull(env.viewModel.uiState.value.pendingSensorConsent)

        env.viewModel.confirmSensorConsent()
        env.users.setCurrentUser(FlashUser(uid = "user-2", displayName = "Bob"))
        advanceUntilIdle()

        assertFalse(env.preferences.globalSensorPauses.value.hasWeatherConsent)
        assertFalse(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.WEATHER))
        assertTrue(env.viewModel.uiState.value.sensorPreferences.groupBitmasks.isEmpty())
    }

    @Test
    fun delayedPersistedReadDuringPendingToggleKeepsNewChoice() = runTest(testDispatcher) {
        // #101 C0529: the store's first emission is a snapshot taken before the toggle.
        val dataStore = ControlledPreferencesDataStore()
        val store = GroupCapturePreferencesStore(dataStore)
        val env = createEnvironment(this, sensorPreferencesStore = store)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        val delayedRead = CompletableDeferred<Unit>()
        dataStore.readHold = delayedRead
        env.preferences.updateGlobalSensorPauses { it.copy(hasMotionConsent = true) }
        advanceUntilIdle()

        val delayedWrite = CompletableDeferred<Unit>()
        dataStore.writeHold = delayedWrite
        env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
        runCurrent()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        delayedRead.complete(Unit)
        runCurrent()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        delayedWrite.complete(Unit)
        advanceUntilIdle()
        assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
        assertTrue(store.read("user-1").isEnabled(group.id, SensorSetting.MOTION))
    }

    @Test
    fun coordinatorReadBeforePendingToggleWriteDoesNotRevertChoice() = runTest(testDispatcher) {
        // #101 C0529: a monitoring sync starts after the toggle but reads before its write lands.
        val sensors = coordinatorSensors()
        val env = createEnvironment(
            this,
            sensorPreferencesStore = sensors.store,
            sensorCoordinator = sensors.coordinator,
            motionSensor = sensors.motion,
        )
        val group = sampleGroup("g1", "Friends")
        sensors.grantMotionConsent(env)
        env.groups.setGroups(listOf(group))
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()
        try {
            assertFalse(sensors.motion.isMonitoring.value)

            val delayedWrite = CompletableDeferred<Unit>()
            sensors.dataStore.writeHold = delayedWrite
            env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
            runCurrent()
            env.viewModel.onPermissionResultChanged()
            runCurrent()
            assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

            delayedWrite.complete(Unit)
            runCurrent()
            assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
            assertTrue(sensors.store.read("user-1").isEnabled(group.id, SensorSetting.MOTION))
            assertTrue(sensors.motion.isMonitoring.value)
        } finally {
            // Leave the foreground so the 15 s inbox loop stops before runTest drains.
            env.viewModel.onCameraForegroundChanged(false)
        }
    }

    @Test
    fun coordinatorReadOverlappingFinishedToggleResyncsMonitoring() = runTest(testDispatcher) {
        // #101 C0529: a sync reads before a toggle's write and decides monitoring after it lands.
        val sensors = coordinatorSensors()
        val env = createEnvironment(
            this,
            sensorPreferencesStore = sensors.store,
            sensorCoordinator = sensors.coordinator,
            motionSensor = sensors.motion,
        )
        val group = sampleGroup("g1", "Friends")
        sensors.grantMotionConsent(env)
        env.groups.setGroups(listOf(group))
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()
        try {
            assertFalse(sensors.motion.isMonitoring.value)

            val delayedRead = CompletableDeferred<Unit>()
            sensors.dataStore.readHold = delayedRead
            env.viewModel.onPermissionResultChanged()
            runCurrent()
            sensors.dataStore.readHold = null

            env.viewModel.onSensorControlTapped(SensorSetting.MOTION, group)
            runCurrent()
            assertTrue(sensors.motion.isMonitoring.value)

            delayedRead.complete(Unit)
            runCurrent()
            assertTrue(env.viewModel.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
            assertTrue(sensors.motion.isMonitoring.value)
        } finally {
            // Leave the foreground so the 15 s inbox loop stops before runTest drains.
            env.viewModel.onCameraForegroundChanged(false)
        }
    }

    private class CoordinatorSensors(
        val dataStore: ControlledPreferencesDataStore,
        val store: GroupCapturePreferencesStore,
        val motion: MotionSensor,
        val coordinator: CaptureSensorCoordinator,
    ) {
        suspend fun grantMotionConsent(env: TestEnvironment) {
            store.setGlobalSharing("user-1", SensorSetting.MOTION, enabled = true)
            env.preferences.updateGlobalSensorPauses { it.copy(hasMotionConsent = true) }
        }
    }

    private fun coordinatorSensors(): CoordinatorSensors {
        val dataStore = ControlledPreferencesDataStore()
        val store = GroupCapturePreferencesStore(dataStore)
        val motion = MotionSensor(ImmediateMotionBackend())
        val location = LocationSensor(
            backend = object : LocationBackend {
                override fun hasLocationPermission(): Boolean = false
                override fun hasFineLocationPermission(): Boolean = false
                override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix? = null
                override suspend fun getLastKnownLocation(): LocationFix? = null
            },
            geocoder = object : LocationGeocoder {
                override suspend fun reverseGeocode(latitude: Double, longitude: Double): String? = null
            },
        )
        return CoordinatorSensors(dataStore, store, motion, CaptureSensorCoordinator(store, motion, location))
    }

    /**
     * In-memory preferences DataStore. While [readHold] is set, a new collection emits the value
     * it saw when it started only after the hold completes (a delayed read). [writeHold] holds
     * the next update before it reads or writes anything.
     */
    private class ControlledPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val writeLock = Mutex()
        var readHold: CompletableDeferred<Unit>? = null
        var writeHold: CompletableDeferred<Unit>? = null

        override val data: Flow<Preferences> = flow {
            val snapshot = state.value
            readHold?.await()
            emit(snapshot)
            emitAll(state)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writeHold?.let { hold ->
                writeHold = null
                hold.await()
            }
            return writeLock.withLock {
                transform(state.value).also { state.value = it }
            }
        }
    }

    private class ImmediateMotionBackend : MotionBackend {
        override fun isAvailable(): Boolean = true
        override fun hasPermission(): Boolean = true
        override fun startMonitoring(
            onTransition: (activityType: Int, transitionType: Int) -> Unit,
            onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
            onRegistrationResult: (Boolean) -> Unit,
        ) = onRegistrationResult(true)

        override fun stopMonitoring() = Unit
    }

    // -------------------------------------------------------------------------
    // 5. Top-Left Nav Mode, Pagination, Flight Cancellation & Unread Badge
    // -------------------------------------------------------------------------

    @Test
    fun editorNavModePaginationScrubbingAndInboxUnreadBadgeMatchParity() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val tenGroups = (1..10).map { i -> sampleGroup("g$i", "Group $i") }
        env.groups.setGroups(tenGroups)
        env.groups.saveGroupOrder(listOf("g10", "g9"))
        advanceUntilIdle()

        // 10 groups paginate into 8 + 2 with saved order preserved first.
        val state = env.viewModel.uiState.value
        assertEquals(2, state.groupPages.size)
        assertEquals(GroupPages.CAPACITY, state.groupPages[0].size)
        assertEquals(2, state.groupPages[1].size)
        assertEquals("g10", state.groupPages[0][0].id)
        assertEquals("g9", state.groupPages[0][1].id)

        // Page dot scrubbing math
        assertEquals(0, CameraTileGestureConfig.resolveScrubbedPage(touchX = 0f, totalWidth = 100f, pageCount = 3))
        assertEquals(1, CameraTileGestureConfig.resolveScrubbedPage(touchX = 50f, totalWidth = 100f, pageCount = 3))
        assertEquals(2, CameraTileGestureConfig.resolveScrubbedPage(touchX = 99f, totalWidth = 100f, pageCount = 3))

        // Top-left nav mode transitions: MENU -> NONE (clean editing) -> CLEAR (stroke/text) -> NONE (cleared) -> MENU (done)
        assertEquals(TopLeftNavMode.MENU, env.viewModel.uiState.value.topLeftNavMode)
        env.viewModel.openEditorTool(CameraEditorTool.DRAW)
        assertEquals(TopLeftNavMode.NONE, env.viewModel.uiState.value.topLeftNavMode)
        env.viewModel.onDrawingStrokeStarted()
        assertEquals(TopLeftNavMode.CLEAR, env.viewModel.uiState.value.topLeftNavMode)
        env.viewModel.onDrawingStrokeCancelled()
        assertEquals(TopLeftNavMode.NONE, env.viewModel.uiState.value.topLeftNavMode)
        assertTrue(env.viewModel.uiState.value.editState.drawing.isEmpty)
        assertFalse(env.viewModel.uiState.value.editState.hasWatermark)
        env.viewModel.onDrawingStrokeStarted()
        env.viewModel.addDrawingStroke(
            InkStroke(
                points = listOf(NormalizedPoint(0.1f, 0.1f)),
                colorArgb = 0xFFFFFFFFL,
                widthDp = 12f,
            ),
        )
        assertEquals(TopLeftNavMode.CLEAR, env.viewModel.uiState.value.topLeftNavMode)

        // Music Sync stays enabled when Clear is tapped!
        env.viewModel.toggleMusicSync(true)
        env.viewModel.clearEdits()
        assertEquals(TopLeftNavMode.NONE, env.viewModel.uiState.value.topLeftNavMode)
        assertTrue(env.viewModel.uiState.value.editState.musicSyncEnabled)
        assertTrue(env.viewModel.uiState.value.editState.isWatermarkClean)

        env.viewModel.dismissEditor()
        assertEquals(TopLeftNavMode.MENU, env.viewModel.uiState.value.topLeftNavMode)

        // Unread inbox badge reflects inboxTaps and offline reachability.
        env.messages.isDownloadingMedia.value = true
        advanceUntilIdle()
        assertTrue(env.viewModel.uiState.value.isDownloadingMedia)
        env.messages.setInbox(
            listOf(
                InboxTap(id = "t1", filePath = "/tmp/1.jpg", mediaType = CaptureMediaType.PHOTO),
                InboxTap(id = "t2", filePath = "/tmp/2.mp4", mediaType = CaptureMediaType.VIDEO),
            ),
        )
        advanceUntilIdle()
        assertEquals(2, env.viewModel.uiState.value.unreadCount)
        env.messages.isDownloadingMedia.value = false
        advanceUntilIdle()
        assertFalse(env.viewModel.uiState.value.isDownloadingMedia)
        assertEquals(2, env.viewModel.uiState.value.unreadCount)
        assertTrue(env.viewModel.uiState.value.isOnline)

        env.reachability.setOnline(false)
        advanceUntilIdle()
        assertFalse(env.viewModel.uiState.value.isOnline)

        // Switching group pages plays selection haptic and updates currentPage.
        env.haptics.clear()
        env.viewModel.onGroupPageSelected(1, fromUserInteraction = true)
        assertEquals(1, env.viewModel.uiState.value.currentPage)
        assertEquals(1, env.haptics.countOf(HapticCue.SELECTION))
    }

    @Test
    fun photoCaptureExceptionClosesCountdownAndRemovesTemporaryFiles() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()
        lateinit var rawFile: File

        val sendId = env.viewModel.capturePhotoWithCaptureBlock(group = group) { file ->
            rawFile = file
            file.writeBytes(byteArrayOf(1, 2, 3))
            throw IOException("Synthetic capture failure")
        }
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        advanceUntilIdle()

        assertNotNull(sendId)
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertFalse(rawFile.exists())
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun photoPreparationExceptionClosesCountdownAndRemovesRawAndFinalFiles() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()
        env.mediaProcessor.photoPreparationFailure = IOException("Synthetic preparation failure")

        env.viewModel.capturePhotoWithCaptureBlock(group = group) { file ->
            file.writeBytes(byteArrayOf(4, 5, 6))
            Result.success(file)
        }
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        advanceUntilIdle()

        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun unavailableOutboxFailsCaptureBeforeInvokingCameraOrStartingSend() = runTest(testDispatcher) {
        val blockedOutbox = tempFolder.newFile("outbox-regular-file")
        val env = createEnvironment(this, outboxDirectory = blockedOutbox)
        val group = sampleGroup("g1", "Friends")
        var captureCalled = false
        advanceUntilIdle()

        env.viewModel.capturePhotoWithCaptureBlock(group = group) { file ->
            captureCalled = true
            Result.success(file)
        }
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        advanceUntilIdle()

        assertFalse(captureCalled)
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertTrue(blockedOutbox.isFile)
    }

    @Test
    fun fullResolutionPhotoAndWatermarkProcessingSharesOnePermitAcrossCaptures() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val groupA = sampleGroup("gA", "Alpha")
        val groupB = sampleGroup("gB", "Beta")
        env.groups.setGroups(listOf(groupA, groupB))
        advanceUntilIdle()
        val firstOperationStarted = CompletableDeferred<Unit>()
        val releaseFirstOperation = CompletableDeferred<Unit>()
        env.mediaProcessor.operationHook = {
            if (env.mediaProcessor.operationCalls == 1) {
                firstOperationStarted.complete(Unit)
                releaseFirstOperation.await()
            }
        }

        env.viewModel.updateCaptionText("First")
        env.viewModel.capturePhotoWithCaptureBlock(group = groupA) { file ->
            file.writeBytes(byteArrayOf(1))
            Result.success(file)
        }
        runCurrent()
        assertTrue(firstOperationStarted.isCompleted)

        env.viewModel.updateCaptionText("Second")
        env.viewModel.capturePhotoWithCaptureBlock(group = groupB) { file ->
            file.writeBytes(byteArrayOf(2))
            Result.success(file)
        }
        runCurrent()
        assertEquals(1, env.mediaProcessor.maxActiveOperations)

        releaseFirstOperation.complete(Unit)
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
        advanceUntilIdle()

        assertTrue(env.mediaProcessor.operationCalls >= 2)
        assertEquals(1, env.mediaProcessor.maxActiveOperations)
        assertEquals(2, env.messages.sentCalls.size)
    }

    @Test
    fun captureFlightResourceLeaseReleasesEachUniqueResourceExactlyOnce() {
        val thumbnail = Any()
        val watermark = Any()
        val recycled = mutableListOf<Any>()
        val lease = CaptureFlightResourceLease(thumbnail, watermark) { recycled += it }

        assertFalse(lease.isReleased)
        assertTrue(recycled.isEmpty())
        lease.release()
        lease.release()

        assertTrue(lease.isReleased)
        assertEquals(listOf(thumbnail, watermark), recycled)

        val shared = Any()
        val sharedRecycles = mutableListOf<Any>()
        val sharedLease = CaptureFlightResourceLease(shared, shared) { sharedRecycles += it }
        sharedLease.release()
        sharedLease.release()
        assertEquals(listOf(shared), sharedRecycles)
    }

    @Test
    fun renderingFlightKeepsResourcesUntilOverlayStopsRenderingThenReleasesOnce() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val group = sampleGroup("g1", "Friends")
        env.groups.setGroups(listOf(group))
        advanceUntilIdle()
        val captureFlight: () -> CaptureFlightEvent = {
            val sendId = env.viewModel.capturePhotoWithCaptureBlock(group = group) { rawFile ->
                rawFile.writeBytes(byteArrayOf(1, 2, 3))
                Result.success(rawFile)
            }
            runCurrent()
            val flight = requireNotNull(env.viewModel.uiState.value.activeFlight)
            assertEquals(sendId, flight.sendId)
            flight
        }

        // A new capture displaces a flight the overlay is still drawing: keep its bitmaps.
        val first = captureFlight()
        env.viewModel.onFlightRenderingChanged(first, true)
        val second = captureFlight()
        assertFalse(first.resourceLease.isReleased)
        assertFalse(second.resourceLease.isReleased)

        // Cancelling a flight that never started rendering releases it right away.
        env.viewModel.cancelActiveFlight()
        assertNull(env.viewModel.uiState.value.activeFlight)
        assertTrue(second.resourceLease.isReleased)
        assertFalse(first.resourceLease.isReleased)

        // Cancelling a flight that is rendering defers release to the overlay leaving.
        val third = captureFlight()
        env.viewModel.onFlightRenderingChanged(third, true)
        env.viewModel.cancelActiveFlight()
        assertNull(env.viewModel.uiState.value.activeFlight)
        assertFalse(third.resourceLease.isReleased)
        advanceTimeBy(10_000L)
        runCurrent()
        assertFalse(first.resourceLease.isReleased)
        assertFalse(third.resourceLease.isReleased)

        env.viewModel.onFlightRenderingChanged(first, false)
        env.viewModel.onFlightRenderingChanged(third, false)
        assertTrue(first.resourceLease.isReleased)
        assertTrue(third.resourceLease.isReleased)

        // Late cancels after the overlay left are no-ops on the already-released lease.
        env.viewModel.cancelActiveFlight(first.sendId)
        env.viewModel.cancelActiveFlight()
        assertTrue(first.resourceLease.isReleased)
        assertTrue(third.resourceLease.isReleased)
        env.viewModel.onCameraForegroundChanged(false)
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
        advanceUntilIdle()
    }

    @Test
    fun offscreenWatermarkSizingPreservesAspectRatioAndMinimumDimensions() {
        assertEquals(1080 to 1920, CameraViewModel.computeOffscreenWatermarkSize(720, 1280))
        assertEquals(1296 to 1920, CameraViewModel.computeOffscreenWatermarkSize(1080, 1600))
        assertEquals(1080 to 1920, CameraViewModel.computeOffscreenWatermarkSize(0, 1600))

        val originalWidth = 2400
        val originalHeight = 1400
        val (width, height) = CameraViewModel.computeOffscreenWatermarkSize(originalWidth, originalHeight)
        // The bitmap covers the whole 9:16 frame around the preview, so that is what must be big enough.
        assertTrue(width >= 1080 && captureCanvasHeightPx(width, height) >= 1920)
        assertEquals(originalWidth.toFloat() / originalHeight, width.toFloat() / height, 0.001f)
    }

    @Test
    fun mediaStorePublishesOnlyAfterSuccessfulWriteAndCleansFailures() {
        val events = mutableListOf<String>()
        publishMediaStoreAfterWrite(
            insert = { events += "insert"; "row" },
            write = { events += "write" },
            publish = { events += "publish" },
            cleanup = { events += "cleanup" },
        )
        assertEquals(listOf("insert", "write", "publish"), events)

        val failedEvents = mutableListOf<String>()
        val failed = runCatching {
            publishMediaStoreAfterWrite(
                insert = { failedEvents += "insert"; "row" },
                write = {
                    failedEvents += "write"
                    throw IOException("Synthetic stream failure")
                },
                publish = { failedEvents += "publish" },
                cleanup = { failedEvents += "cleanup" },
            )
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(listOf("insert", "write", "cleanup"), failedEvents)

        val rejected = runCatching {
            publishMediaStoreAfterWrite<String>(
                insert = { null },
                write = { error("Write must not run") },
                publish = { error("Publish must not run") },
                cleanup = { error("Cleanup has no row") },
            )
        }
        assertTrue(rejected.exceptionOrNull() is IOException)
    }

    @Test
    fun deferredRecordingStartAfterCameraIsCoveredIsCancelledAndCleaned() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val group = sampleGroup("g1", "Friends")
        env.viewModel.onCameraForegroundChanged(true)
        assertTrue(startVideo(env, group, controller))

        env.viewModel.onCameraForegroundChanged(false)
        runCurrent()

        assertTrue(controller.startedFiles.isEmpty())
        assertFalse(env.viewModel.uiState.value.isRecordingVideo)
        assertNull(env.viewModel.uiState.value.recordingGroupId)
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun stoppingDeferredRecordingResolvesCountdownWithoutAwaitingFinalize() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val group = sampleGroup("g1", "Friends")
        env.viewModel.updateCaptionText("Keep me")
        env.viewModel.onCameraForegroundChanged(true)
        assertTrue(startVideo(env, group, controller))

        // Stopping before outbox setup / hardware capture starts must abort cleanly without
        // clearing edits, starting a cancel-send countdown, or firing RECORDING_STOPPED (F247).
        env.viewModel.stopVideoRecording(controller)
        assertEquals("Keep me", env.viewModel.uiState.value.editState.text.text)
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(HapticCue.RECORDING_STOPPED in env.haptics.playedCues)

        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        runCurrent()
        env.viewModel.onCameraForegroundChanged(false)

        assertTrue(controller.startedFiles.isEmpty())
        assertEquals("Keep me", env.viewModel.uiState.value.editState.text.text)
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun automaticVideoTerminationStartsAndResolvesCountdown() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val group = sampleGroup("g1", "Friends")
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()
        assertTrue(startVideo(env, group, controller))

        controller.finalizeSuccess()
        runCurrent()
        assertFalse(env.viewModel.uiState.value.isRecordingVideo)
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
        runCurrent()
        env.viewModel.onCameraForegroundChanged(false)

        assertEquals(1, env.messages.sentCalls.size)
        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun videoFailureAfterStopResolvesCountdownAndCleansRecording() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val group = sampleGroup("g1", "Friends")
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()
        assertTrue(startVideo(env, group, controller))
        env.viewModel.stopVideoRecording(controller)

        controller.finalizeFailure()
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        runCurrent()
        env.viewModel.onCameraForegroundChanged(false)

        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun videoPreparationExceptionResolvesCountdownAndCleansAllOutputs() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val group = sampleGroup("g1", "Friends")
        env.mediaProcessor.videoPreparationFailure = IOException("Synthetic video preparation failure")
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()
        assertTrue(startVideo(env, group, controller))
        env.viewModel.stopVideoRecording(controller)
        controller.finalizeSuccess()
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 500L)
        runCurrent()
        env.viewModel.onCameraForegroundChanged(false)

        assertNull(env.viewModel.uiState.value.cancelSendWindow)
        assertFalse(env.viewModel.uiState.value.isUploading)
        assertTrue(env.messages.sentCalls.isEmpty())
        assertTrue(env.outboxDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun onlyAcceptedRecordingGestureCanDriveZoomAndSecondHoldIsRejected() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val controller = FakeVideoCaptureController()
        val groupA = sampleGroup("gA", "Alpha")
        val groupB = sampleGroup("gB", "Beta")
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()

        assertTrue(startVideo(env, groupA, controller))
        assertFalse(startVideo(env, groupB, controller))
        assertEquals(groupA.id, env.viewModel.uiState.value.recordingGroupId)
        env.viewModel.onVideoVerticalDragZoom(controller, -20f)
        assertEquals(1, controller.zoomCommands.size)

        env.viewModel.stopVideoRecording(controller)
        env.viewModel.onVideoVerticalDragZoom(controller, -20f)
        assertEquals(1, controller.zoomCommands.size)
        controller.finalizeSuccess()
        advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
        runCurrent()
        env.viewModel.onCameraForegroundChanged(false)
        assertEquals(1, env.messages.sentCalls.size)
    }

    @Test
    fun staleHoldAfterAutoStopCannotZoomOrStopTheNextTilesRecording() = runTest(testDispatcher) {
        val env = createEnvironment(this)
        val firstController = FakeVideoCaptureController()
        val secondController = FakeVideoCaptureController()
        val groupA = sampleGroup("gA", "Alpha")
        val groupB = sampleGroup("gB", "Beta")
        env.viewModel.onCameraForegroundChanged(true)
        runCurrent()

        try {
            // Finger A holds tile A; the recording hits the duration cap and finalizes on its own
            // while finger A is still down.
            assertTrue(startVideo(env, groupA, firstController))
            firstController.finalizeSuccess()
            runCurrent()
            assertFalse(env.viewModel.uiState.value.isRecordingVideo)

            // Finger B holds tile B and starts the next recording.
            assertTrue(startVideo(env, groupB, secondController))
            assertEquals(groupB.id, env.viewModel.uiState.value.recordingGroupId)

            // Finger A's stale hold moves and lifts: it must neither zoom nor stop B's recording.
            env.viewModel.onVideoVerticalDragZoom(secondController, -20f, groupId = groupA.id)
            env.viewModel.stopVideoRecording(secondController, groupId = groupA.id)
            assertTrue(secondController.zoomCommands.isEmpty())
            assertEquals(0, secondController.stopCalls)
            assertTrue(env.viewModel.uiState.value.isRecordingVideo)
            assertEquals(groupB.id, env.viewModel.uiState.value.recordingGroupId)

            // Finger B still drives and ends its own recording.
            env.viewModel.onVideoVerticalDragZoom(secondController, -20f, groupId = groupB.id)
            assertEquals(1, secondController.zoomCommands.size)
            env.viewModel.stopVideoRecording(secondController, groupId = groupB.id)
            assertEquals(1, secondController.stopCalls)
            assertFalse(env.viewModel.uiState.value.isRecordingVideo)
            secondController.finalizeSuccess()
            advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS)
            runCurrent()
            assertEquals(2, env.messages.sentCalls.size)
        } finally {
            // Stop the foreground inbox poll so a failed assertion cannot hang runTest.
            env.viewModel.onCameraForegroundChanged(false)
        }
    }

    // -------------------------------------------------------------------------
    // Test Harness & Fakes
    // -------------------------------------------------------------------------

    private data class TestEnvironment(
        val viewModel: CameraViewModel,
        val groups: FakeGroupRepository,
        val messages: FakeMessageRepository,
        val users: FakeUserRepository,
        val preferences: FakeAppPreferencesRepository,
        val reachability: FakeReachabilityMonitor,
        val haptics: RecordingHapticsEngine,
        val mediaProcessor: RecordingCaptureMediaProcessor,
        val autoSaver: RecordingAutoSaver,
        val outboxDirectory: File,
    )

    private fun createEnvironment(
        scope: TestScope,
        sensorAccessProvider: SensorAccessProvider = AlwaysAuthorizedSensorAccessProvider,
        outboxDirectory: File? = null,
        sensorPreferencesStore: GroupCapturePreferencesStore? = null,
        sensorCoordinator: CaptureSensorCoordinator? = null,
        motionSensor: MotionSensor? = null,
    ): TestEnvironment {
        val groups = FakeGroupRepository()
        val messages = FakeMessageRepository()
        val users = FakeUserRepository()
        val preferences = FakeAppPreferencesRepository()
        val reachability = FakeReachabilityMonitor()
        val haptics = RecordingHapticsEngine()
        val mediaProcessor = RecordingCaptureMediaProcessor()
        val autoSaver = RecordingAutoSaver()
        val outboxDir = outboxDirectory ?: tempFolder.newFolder("outbox_${System.nanoTime()}")

        val store = ViewModelStore()
        activeStores.add(store)

        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                return CameraViewModel(
                    groupRepository = groups,
                    messageRepository = messages,
                    userRepository = users,
                    appPreferencesRepository = preferences,
                    reachabilityMonitor = reachability,
                    haptics = haptics,
                    sensorPreferencesStore = sensorPreferencesStore,
                    sensorCoordinator = sensorCoordinator,
                    motionSensor = motionSensor,
                    sensorAccessProvider = sensorAccessProvider,
                    mediaProcessor = mediaProcessor,
                    autoSaver = autoSaver,
                    tempDirectory = outboxDir,
                    monotonicClockMs = { scope.testScheduler.currentTime },
                    epochClockMs = { 1_750_000_000_000L + scope.testScheduler.currentTime },
                    ioDispatcher = testDispatcher,
                ) as T
            }
        }
        val vm = ViewModelProvider(store, factory)[CameraViewModel::class.java]
        return TestEnvironment(
            viewModel = vm,
            groups = groups,
            messages = messages,
            users = users,
            preferences = preferences,
            reachability = reachability,
            haptics = haptics,
            mediaProcessor = mediaProcessor,
            autoSaver = autoSaver,
            outboxDirectory = outboxDir,
        )
    }

    private fun sampleGroup(id: String, name: String): FlashGroup = FlashGroup(
        id = id,
        name = name,
        ownerUid = "owner-1",
        isOwned = true,
        iconSpec = GroupIconSpec(),
    )

    private fun startVideo(
        env: TestEnvironment,
        group: FlashGroup,
        controller: VideoCaptureController,
    ): Boolean = env.viewModel.startVideoRecording(
        group = group,
        cameraController = controller,
        previewWidthPx = 1080,
        previewHeightPx = 1920,
        previewWidthDp = 390f,
        reduceMotion = false,
    )

    private data class SentMediaCall(
        val file: File,
        val mediaType: CaptureMediaType,
        val group: FlashGroup,
        val metadata: PlaybackMetadata,
    )

    private data class PreparedPhotoCall(
        val editState: CameraEditState,
        val hasWatermark: Boolean,
        val metadata: PlaybackMetadata,
    )

    private class RecordingCaptureMediaProcessor : CaptureMediaProcessor {
        val preparedPhotoCalls = mutableListOf<PreparedPhotoCall>()
        var operationHook: suspend () -> Unit = {}
        var photoPreparationFailure: Throwable? = null
        var videoPreparationFailure: Throwable? = null
        var activeOperations = 0
            private set
        var maxActiveOperations = 0
            private set
        var operationCalls = 0
            private set

        private suspend fun trackOperation() {
            activeOperations += 1
            operationCalls += 1
            maxActiveOperations = maxOf(maxActiveOperations, activeOperations)
            try {
                operationHook()
            } finally {
                activeOperations -= 1
            }
        }

        override suspend fun decodePhotoThumbnail(file: File, reduceMotion: Boolean): Bitmap? = null

        override suspend fun decodeVideoThumbnail(
            file: File,
            durationMs: Long,
            reduceMotion: Boolean,
        ): Bitmap? = null

        override suspend fun renderWatermarkBitmap(
            editState: CameraEditState,
            previewWidthPx: Int,
            previewHeightPx: Int,
            referenceWidthDp: Float,
        ): Bitmap? {
            trackOperation()
            return null
        }

        override suspend fun preparePhotoForSend(
            rawPhotoFile: File,
            outputFile: File,
            editState: CameraEditState,
            hasWatermark: Boolean,
            previewWidthPx: Int,
            previewHeightPx: Int,
            previewWidthDp: Float,
            metadata: PlaybackMetadata,
        ): Result<File> {
            preparedPhotoCalls.add(PreparedPhotoCall(editState, hasWatermark, metadata))
            trackOperation()
            photoPreparationFailure?.let { throw it }
            return runCatching {
                outputFile.parentFile?.mkdirs()
                rawPhotoFile.copyTo(outputFile, overwrite = true)
                outputFile
            }
        }

        override suspend fun prepareVideoForSend(
            rawVideoFile: File,
            outputFile: File,
            editState: CameraEditState,
            hasWatermark: Boolean,
            previewWidthPx: Int,
            previewHeightPx: Int,
            previewWidthDp: Float,
            metadata: PlaybackMetadata,
            musicTrack: MusicTrack?,
            soundtrack: VideoSoundtrack?,
        ): Result<File> {
            trackOperation()
            videoPreparationFailure?.let { throw it }
            return Result.success(rawVideoFile)
        }
    }

    private class RecordingAutoSaver : CaptureAutoSaver {
        val savedMediaTypes = mutableListOf<CaptureMediaType>()
        val savedFileNames = mutableListOf<String>()
        override suspend fun autoSave(file: File, mediaType: CaptureMediaType): Result<Unit> {
            savedMediaTypes.add(mediaType)
            savedFileNames.add(file.name)
            return Result.success(Unit)
        }
    }

    private class FakeVideoCaptureController : VideoCaptureController {
        private val _state = MutableStateFlow(CameraState(isBound = true))
        override val state: StateFlow<CameraState> = _state.asStateFlow()
        val startedFiles = mutableListOf<File>()
        val zoomCommands = mutableListOf<CameraZoomCommand>()
        var stopCalls = 0
            private set
        private var finalizeCallback: ((Result<VideoRecordingResult>) -> Unit)? = null

        override fun handleZoomCommand(command: CameraZoomCommand) {
            zoomCommands += command
        }

        override fun primeRecording(touchDownRealtimeMs: Long) = Unit

        override fun discardPrimedRecording() = Unit

        override fun startRecording(
            outputFile: File,
            withAudio: Boolean,
            resetZoomOnStopAnimated: Boolean,
            onWarningTick: ((thresholdMs: Long) -> Unit)?,
            onFinalized: (Result<VideoRecordingResult>) -> Unit,
        ): Boolean {
            outputFile.writeBytes(byteArrayOf(1, 2, 3))
            startedFiles += outputFile
            finalizeCallback = onFinalized
            return true
        }

        override fun stopRecording() {
            stopCalls += 1
        }

        fun finalizeSuccess() {
            val file = startedFiles.single()
            finalizeCallback?.invoke(
                Result.success(
                    VideoRecordingResult(
                        file = file,
                        durationMs = 1_000L,
                        segments = emptyList(),
                    ),
                ),
            )
        }

        fun finalizeFailure() {
            finalizeCallback?.invoke(Result.failure(IOException("Synthetic recording failure")))
        }
    }

    private class FakeGroupRepository : GroupRepository {
        private val _groups = MutableStateFlow<List<FlashGroup>>(emptyList())
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()

        private val _orderIds = MutableStateFlow<List<String>>(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = _orderIds.asStateFlow()

        override val orderedPages: Flow<List<List<FlashGroup>>> = combine(_groups, _orderIds) { g, o ->
            GroupPages.paginate(g, o)
        }

        fun setGroups(list: List<FlashGroup>) {
            _groups.value = list
        }

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(_groups.value)
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) {
            _orderIds.value = orderIds
        }
        override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.success("https://flashpaper.joeblau.com/invite/$groupId")
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }

    private class FakeMessageRepository : MessageRepository {
        private val _inbox = MutableStateFlow<List<InboxTap>>(emptyList())
        override val inboxTaps: StateFlow<List<InboxTap>> = _inbox.asStateFlow()

        private val _uploading = MutableStateFlow(false)
        override val isUploading: StateFlow<Boolean> = _uploading.asStateFlow()

        private val _syncing = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = _syncing.asStateFlow()
        override val isDownloadingMedia = MutableStateFlow(false)

        val sentCalls = mutableListOf<SentMediaCall>()

        fun setInbox(taps: List<InboxTap>) {
            _inbox.value = taps
        }

        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(_inbox.value)

        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> {
            sentCalls.add(SentMediaCall(file, mediaType, group, metadata))
            return Result.success(Unit)
        }

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }

    private class FakeUserRepository : UserRepository {
        private val _currentUser = MutableStateFlow<FlashUser?>(
            FlashUser(uid = "user-1", displayName = "Alex"),
        )
        override val currentUser: StateFlow<FlashUser?> = _currentUser.asStateFlow()

        private val _friends = MutableStateFlow<List<FlashUser>>(emptyList())
        override val friends: StateFlow<List<FlashUser>> = _friends.asStateFlow()

        fun setCurrentUser(user: FlashUser?) {
            _currentUser.value = user
        }

        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.success(_currentUser.value!!)

        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
    }

    private class FakeAppPreferencesRepository : AppPreferencesRepository {
        private val _autoSave = MutableStateFlow(false)
        override val autoSaveEnabled: StateFlow<Boolean> = _autoSave.asStateFlow()

        private val _visualizer = MutableStateFlow(false)
        override val visualizerEnabled: StateFlow<Boolean> = _visualizer.asStateFlow()

        private val _onboarding = MutableStateFlow(true)
        override val onboardingCompleted: StateFlow<Boolean> = _onboarding.asStateFlow()

        private val _musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val musicProvider: StateFlow<MusicProviderType> = _musicProvider.asStateFlow()

        private val _pauses = MutableStateFlow(GlobalSensorPauses())
        override val globalSensorPauses: StateFlow<GlobalSensorPauses> = _pauses.asStateFlow()

        override suspend fun setAutoSave(enabled: Boolean) {
            _autoSave.value = enabled
        }

        override suspend fun setVisualizerEnabled(enabled: Boolean) {
            _visualizer.value = enabled
        }

        override suspend fun setOnboardingCompleted(completed: Boolean) {
            _onboarding.value = completed
        }

        override suspend fun setMusicProvider(provider: MusicProviderType) {
            _musicProvider.value = provider
        }

        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) {
            _pauses.value = transform(_pauses.value)
        }
    }

    private class FakeReachabilityMonitor : ReachabilityMonitor {
        private val _online = MutableStateFlow(true)
        override val isOnline: StateFlow<Boolean> = _online.asStateFlow()

        fun setOnline(online: Boolean) {
            _online.value = online
        }
    }
}
