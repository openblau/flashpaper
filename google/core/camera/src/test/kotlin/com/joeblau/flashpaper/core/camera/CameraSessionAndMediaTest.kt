package com.joeblau.flashpaper.core.camera

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.MonotonicFrameClock
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraSessionAndMediaTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun facingFallbackIsReconciledWithTheActualCamera() {
        assertEquals(
            CameraFacing.FRONT,
            resolveAvailableCameraFacing(CameraFacing.BACK) { it == CameraFacing.FRONT },
        )
        assertEquals(
            CameraFacing.BACK,
            resolveAvailableCameraFacing(CameraFacing.BACK) { true },
        )
        assertEquals(
            CameraFacing.FRONT,
            resolveAvailableCameraFacing(CameraFacing.FRONT) { false },
        )
    }

    @Test
    fun unbindWaitsForSessionMutexAndResetsEverySessionField() = runTest(testDispatcher) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = FlashCameraController(RuntimeEnvironment.getApplication(), scope = scope)
        val state = controller.mutableStateForTest()
        state.value = CameraState(
            isBound = true,
            isRecording = true,
            isFlipping = true,
            microphoneDetached = true,
            currentRawZoom = 4f,
            currentDisplayZoom = 4f,
            recordingStartedAtMs = 1234L,
        )
        val mutex = controller.sessionMutexForTest()
        assertTrue(mutex.tryLock())

        controller.unbind()
        runCurrent()
        assertTrue(state.value.isBound)

        mutex.unlock()
        advanceUntilIdle()
        assertEquals(CameraState(), state.value)
        controller.release()
        advanceUntilIdle()
    }

    @Test
    fun releaseAlsoWaitsForSessionMutex() = runTest(testDispatcher) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = FlashCameraController(RuntimeEnvironment.getApplication(), scope = scope)
        val state = controller.mutableStateForTest()
        state.value = CameraState(isBound = true, isRecording = true, recordingStartedAtMs = 99L)
        val mutex = controller.sessionMutexForTest()
        assertTrue(mutex.tryLock())

        controller.release()
        runCurrent()
        assertTrue(state.value.isBound)

        mutex.unlock()
        advanceUntilIdle()
        assertFalse(state.value.isBound)
        assertFalse(state.value.isRecording)
        assertNull(state.value.recordingStartedAtMs)
        assertFalse(controller.isControllerScopeActive)
        assertTrue(controller.isCaptureExecutorShutdown)
        // Controller owns its own scope and never cancels an externally passed scope.
        assertTrue(scope.isActive)
    }

    @Test
    fun unsuccessfulRecordingStartRestoresIdleWithoutLosingBinding() {
        val restored = CameraState(
            isBound = true,
            isRecording = true,
            recordingStartedAtMs = 50L,
        ).resetAfterRecordingStartFailure("start failed")

        assertTrue(restored.isBound)
        assertFalse(restored.isRecording)
        assertNull(restored.recordingStartedAtMs)
        assertEquals("start failed", restored.errorMessage)
        assertEquals(CameraFacing.FRONT, CameraState(facing = CameraFacing.FRONT).resetForUnbind(CameraFacing.FRONT).facing)
    }

    @Test
    fun minimumZoomAboveOneNeverRequestsAnInvalidRatio() {
        val profile = CameraZoomProfile.fromCameraX(minZoomRatio = 2f, maxZoomRatio = 8f)

        assertEquals(2f, profile.cameraXZoomRatio(profile.defaultZoomFactor), 1e-5f)
        assertEquals(2f, profile.cameraXZoomRatio(profile.minZoomFactor), 1e-5f)
        assertEquals(8f, profile.cameraXZoomRatio(profile.maxZoomFactor), 1e-5f)
        assertTrue(profile.supportsZoom)
    }

    @Test
    fun fullResolutionSampleSizeKeepsDecodedDimensionsWithinCap() {
        assertEquals(4, MediaOverlayCompositor.computeSampleSize(12_000, 9_000, 4_096))
        assertEquals(4, MediaOverlayCompositor.computeSampleSize(8_193, 4_096, 4_096))
        assertEquals(1, MediaOverlayCompositor.computeSampleSize(4_096, 4_096, 4_096))
        assertEquals(1, MediaOverlayCompositor.computeSampleSize(0, 9_000, 4_096))
    }

    @Test
    fun photoReplacementIsAtomicAndFailedEncodingPreservesPreviousOutput() {
        val output = tempFolder.newFile("photo.jpg").apply { writeText("previous") }
        replaceFileAtomically(output) { it.writeText("replacement") }
        assertEquals("replacement", output.readText())

        val failure = runCatching {
            replaceFileAtomically(output) { temp ->
                temp.writeText("incomplete")
                throw IllegalStateException("synthetic encoder failure")
            }
        }
        assertTrue(failure.isFailure)
        assertEquals("replacement", output.readText())
        assertEquals(listOf("photo.jpg"), tempFolder.root.listFiles()?.map { it.name })
    }

    @Test
    fun movieExportRejectsAliasedInputAndOutput() {
        val input = tempFolder.newFile("input.mp4").apply { writeText("source") }
        val output = File(tempFolder.root, "output.mp4")

        assertTrue(runCatching { validateMovieExportPaths(input, input) }.isFailure)
        validateMovieExportPaths(input, output)
        assertEquals("source", input.readText())
    }

    @Test
    fun soundtrackCompletionEvidenceRequiresFramesFromTheSongProcessor() {
        val tracker = SoundtrackProcessingTracker()
        val gain = SoundtrackGain(floatArrayOf(0.5f, 0.5f), tracker::recordFrames)
        gain.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        gain.flush()
        val input = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
            putShort(100)
            putShort(-100)
            putShort(200)
            putShort(-200)
            flip()
        }

        assertFalse(tracker.hasProcessedAudio)
        gain.queueInput(input)
        assertTrue(tracker.hasProcessedAudio)
    }

    @Test
    fun soundtrackSelectionRetainsReadAccessForLaterProcessing() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://synthetic.test/audio/1")
        registerPlayableAudio(context, uri)

        VideoSoundtrack.open(context, uri)

        val grants = context.contentResolver.persistedUriPermissions
        assertTrue(grants.any { it.uri == uri && it.isReadPermission })
        VideoSoundtrack.releaseAccess(context, uri)
        assertTrue(context.contentResolver.persistedUriPermissions.none { it.uri == uri })
    }

    @Test
    fun flipSnapshotIsCapturedBeforeBlurAndCancellationClearsIt() = runTest(testDispatcher) {
        // Production flips run in a composition scope that carries a MonotonicFrameClock.
        // Supply one that never ticks, so the blur-in animation suspends deterministically
        // regardless of when the off-main snapshot downscale finishes. Without it, the test
        // fails under load with "A MonotonicFrameClock is not available" whenever the
        // downscale completes before the second runCurrent().
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + PausedFrameClock)
        val preview = CameraPreviewState(scope = scope, haptics = null)
        var captureCount = 0
        preview.flipSnapshotProvider = {
            captureCount++
            assertEquals(0f, preview.flipBlurProgress, 0f)
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        }

        preview.animateCameraFlip(reduceMotion = false) { awaitCancellation() }
        runCurrent()
        withContext(Dispatchers.Default) { }
        runCurrent()
        assertEquals(1, captureCount)

        scope.cancel()
        advanceUntilIdle()
        assertEquals(0f, preview.flipBlurProgress, 0f)
        assertNull(preview.flipSnapshot)
    }

    @Test
    fun reducedMotionCancellationAlsoClearsFlipBlur() = runTest(testDispatcher) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val preview = CameraPreviewState(scope = scope, haptics = null)
        preview.animateCameraFlip(reduceMotion = true) { awaitCancellation() }
        runCurrent()
        assertEquals(1f, preview.flipBlurProgress, 0f)

        scope.cancel()
        advanceUntilIdle()
        assertEquals(0f, preview.flipBlurProgress, 0f)
        assertNull(preview.flipSnapshot)
    }

    private object PausedFrameClock : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R =
            awaitCancellation()
    }

    @Suppress("UNCHECKED_CAST")
    private fun FlashCameraController.mutableStateForTest(): MutableStateFlow<CameraState> =
        FlashCameraController::class.java.getDeclaredField("_state").apply { isAccessible = true }
            .get(this) as MutableStateFlow<CameraState>

    private fun FlashCameraController.sessionMutexForTest(): Mutex =
        FlashCameraController::class.java.getDeclaredField("sessionMutex").apply { isAccessible = true }
            .get(this) as Mutex
}
