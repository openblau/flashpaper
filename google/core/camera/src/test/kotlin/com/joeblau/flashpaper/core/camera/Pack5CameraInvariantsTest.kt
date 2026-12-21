package com.joeblau.flashpaper.core.camera

import android.graphics.Bitmap
import android.net.Uri
import androidx.camera.core.Camera
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.HapticCue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack5CameraInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlashCameraController.clearFocalLengthCacheForTest()
        VideoSoundtrack.resetExportTrackingForTest()
    }

    @After
    fun tearDown() {
        FlashCameraController.clearFocalLengthCacheForTest()
        VideoSoundtrack.resetExportTrackingForTest()
        Dispatchers.resetMain()
    }

    @Test
    fun f130CancellingSetCameraDuringBindRethrowsAndResetsIsFlippingWithoutStoppingRecording() = runTest(testDispatcher) {
        val haptics = RecordingHapticsEngine()
        val bindEntered = CompletableDeferred<Unit>()
        val bindCalls = AtomicInteger(0)
        val controller = FlashCameraController(
            context = RuntimeEnvironment.getApplication(),
            haptics = haptics,
        )
        controller.switchBackend = object : CameraSwitchBackend {
            override suspend fun hasCamera(facing: CameraFacing): Boolean = true
            override suspend fun bind(
                owner: LifecycleOwner,
                view: PreviewView,
                facing: CameraFacing,
                reuseVideoCapture: Boolean,
            ) {
                bindCalls.incrementAndGet()
                bindEntered.complete(Unit)
                awaitCancellation()
            }
        }
        seedBoundController(controller)
        val recordingStub = fakeRecording()
        controller.setPrivate("activeRecording", recordingStub)
        controller.mutableState().value = controller.mutableState().value.copy(isRecording = true)

        val flipJob = launch {
            controller.setCamera(CameraFacing.FRONT)
        }
        bindEntered.await()
        assertTrue(controller.state.value.isFlipping)

        flipJob.cancelAndJoin()
        assertTrue(flipJob.isCancelled)
        assertFalse(controller.state.value.isFlipping)
        assertTrue(controller.state.value.isBound)
        assertTrue(controller.state.value.isRecording)
        assertTrue(controller.getPrivate("activeRecording") === recordingStub)
        assertNull(controller.state.value.errorMessage)
        assertEquals(1, bindCalls.get())
        assertFalse(HapticCue.WARNING in haptics.playedCues)

        controller.release()
        advanceUntilIdle()
    }

    @Test
    fun f234UnbindAndReleasePreventStaleSetCameraRebind() = runTest(testDispatcher) {
        val bindCalls = AtomicInteger(0)
        val controller = FlashCameraController(RuntimeEnvironment.getApplication())
        controller.switchBackend = object : CameraSwitchBackend {
            override suspend fun hasCamera(facing: CameraFacing): Boolean = true
            override suspend fun bind(
                owner: LifecycleOwner,
                view: PreviewView,
                facing: CameraFacing,
                reuseVideoCapture: Boolean,
            ) {
                bindCalls.incrementAndGet()
            }
        }
        seedBoundController(controller)

        // Suspend prevents setCamera from binding.
        controller.suspendSession()
        controller.setCamera(CameraFacing.FRONT)
        assertEquals(0, bindCalls.get())
        controller.resumeSession()

        // Unbind nulls lifecycleOwner & previewView and prevents stale setCamera bind.
        controller.unbind()
        advanceUntilIdle()
        assertNull(controller.getPrivate("lifecycleOwner"))
        assertNull(controller.getPrivate("previewView"))
        assertNull(controller.state.value.boundSessionKey)
        controller.setCamera(CameraFacing.FRONT)
        assertEquals(0, bindCalls.get())

        // Release permanently prevents setCamera and bind.
        controller.release()
        advanceUntilIdle()
        controller.setCamera(CameraFacing.BACK)
        assertEquals(0, bindCalls.get())
    }

    @Test
    fun f235ExternalScopeCancellationNeverAbortsControllerReleaseCleanup() = runTest(testDispatcher) {
        val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = FlashCameraController(RuntimeEnvironment.getApplication(), scope = externalScope)
        seedBoundController(controller)
        val mutex = controller.getPrivate("sessionMutex") as Mutex
        assertTrue(mutex.tryLock())

        controller.release()
        runCurrent()
        // Simulate Activity super.onDestroy() cancelling external lifecycleScope before sessionMutex frees.
        externalScope.cancel()
        assertFalse(externalScope.isActive)

        mutex.unlock()
        advanceUntilIdle()

        assertFalse(controller.state.value.isBound)
        assertNull(controller.getPrivate("lifecycleOwner"))
        assertNull(controller.getPrivate("previewView"))
        assertTrue(controller.isCaptureExecutorShutdown)
        assertFalse(controller.isControllerScopeActive)
    }

    @Test
    fun f131AndF242AndF246ReleaseDrainsFinalizationAndStartRecordingHooksAndCreatesParentDirs() = runTest(testDispatcher) {
        var beforeStartCalls = 0
        val controller = FlashCameraController(
            context = RuntimeEnvironment.getApplication(),
            onBeforeStartRecording = { beforeStartCalls += 1 },
        )
        controller.setPrivate("videoCaptureUseCase", VideoCapture.withOutput(Recorder.Builder().build()))
        controller.mutableState().value = CameraState(isBound = true)

        var capturedListener: Consumer<VideoRecordEvent>? = null
        controller.recordingLauncher = RecordingLauncher { _, _, _, _, listener ->
            capturedListener = listener
            fakeRecording()
        }

        val nestedOutput = File(tempFolder.root, "missing_nested/dir/video.mp4")
        assertFalse(nestedOutput.parentFile!!.exists())

        var finalizedResult: Result<VideoRecordingResult>? = null
        val started = controller.startRecording(
            outputFile = nestedOutput,
            withAudio = false,
            onFinalized = { finalizedResult = it },
        )
        assertTrue(started)
        assertEquals(1, beforeStartCalls)
        assertTrue("startRecording must create missing parent directories", nestedOutput.parentFile!!.isDirectory)
        assertNotNull(capturedListener)

        // Release while recording is still finalizing: executor must stay open until Finalize arrives.
        controller.release()
        runCurrent()
        assertFalse(controller.isCaptureExecutorShutdown)

        // New takePhoto after release is rejected immediately without throwing RejectedExecutionException.
        val rejectedPhoto = controller.takePhoto(File(tempFolder.root, "after_release.jpg"))
        assertTrue(rejectedPhoto.isFailure)

        // Deliver Finalize error event -> unblocks release drain and invokes onFinalized cleanly.
        val audioStatsClass = Class.forName("androidx.camera.video.AudioStats")
        val audioStats = audioStatsClass
            .getDeclaredMethod("of", Int::class.javaPrimitiveType, Throwable::class.java, Double::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(null, 0, null, 0.0)
        val recordingStatsClass = Class.forName("androidx.camera.video.RecordingStats")
        val recordingStats = recordingStatsClass
            .getDeclaredMethod("of", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, audioStatsClass)
            .apply { isAccessible = true }
            .invoke(null, 0L, 0L, audioStats)
        val outputResultsClass = Class.forName("androidx.camera.video.OutputResults")
        val outputResults = outputResultsClass
            .getDeclaredMethod("of", Uri::class.java)
            .apply { isAccessible = true }
            .invoke(null, Uri.fromFile(nestedOutput))
        val finalizeEvent = VideoRecordEvent::class.java
            .getDeclaredMethod(
                "finalizeWithError",
                androidx.camera.video.OutputOptions::class.java,
                recordingStatsClass,
                outputResultsClass,
                Int::class.javaPrimitiveType,
                Throwable::class.java,
            )
            .apply { isAccessible = true }
            .invoke(
                null,
                androidx.camera.video.FileOutputOptions.Builder(nestedOutput).build(),
                recordingStats,
                outputResults,
                VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                IllegalStateException("stopped during release"),
            ) as VideoRecordEvent
        capturedListener!!.accept(finalizeEvent)
        advanceUntilIdle()

        assertNotNull(finalizedResult)
        assertTrue(finalizedResult!!.isFailure)
        assertTrue(controller.isCaptureExecutorShutdown)
        assertFalse(controller.isControllerScopeActive)
    }

    @Test
    fun f239TransientCameraAccessFailureNeverNegativeCachesFocalLengths() {
        val failedLogical = resolvePhysicalFocalLengthsOrNull(
            getLogicalPhysicalIds = { throw SecurityException("transient CameraAccessException") },
            getPhysicalLens = { null },
            getLogicalFocalLengths = { floatArrayOf(4.2f) },
        )
        assertNull(failedLogical)
        assertNull(FlashCameraController.cacheDiscoveredFocalLengths("0", failedLogical))
        assertNull(FlashCameraController.cachedFocalLengthsForTest("0"))

        val failedSubCamera = resolvePhysicalFocalLengthsOrNull(
            getLogicalPhysicalIds = { setOf("2", "3") },
            getPhysicalLens = { id ->
                if (id == "3") throw IllegalStateException("sub-camera Binder IPC error")
                PhysicalLensCharacteristics(6.9f, 9.8f, 7.4f)
            },
            getLogicalFocalLengths = { floatArrayOf(6.9f) },
        )
        assertNull(failedSubCamera)
        assertNull(FlashCameraController.cacheDiscoveredFocalLengths("0", failedSubCamera))
        assertNull(FlashCameraController.cachedFocalLengthsForTest("0"))

        val empty = resolvePhysicalFocalLengthsOrNull(
            getLogicalPhysicalIds = { emptySet() },
            getPhysicalLens = { null },
            getLogicalFocalLengths = { floatArrayOf() },
        )
        assertNull(empty)
        assertNull(FlashCameraController.cacheDiscoveredFocalLengths("0", emptyList()))
        assertNull(FlashCameraController.cachedFocalLengthsForTest("0"))

        val succeeded = resolvePhysicalFocalLengthsOrNull(
            getLogicalPhysicalIds = { setOf("2", "3") },
            getPhysicalLens = { id ->
                if (id == "2") PhysicalLensCharacteristics(6.9f, 9.8f, 7.4f)
                else PhysicalLensCharacteristics(18f, 5.2f, 3.9f)
            },
            getLogicalFocalLengths = { null },
        )
        assertNotNull(succeeded)
        assertEquals(2, succeeded!!.size)
        assertEquals(succeeded, FlashCameraController.cacheDiscoveredFocalLengths("0", succeeded))
        assertEquals(succeeded, FlashCameraController.cachedFocalLengthsForTest("0"))
    }

    @Test
    fun f132AudioTimelineUsesActualSamplePtsAndCompositorFallsBackCleanly() = runTest(testDispatcher) {
        // Case 1: Video has +120ms elst start delay (audio 0..5000ms, video 120..5020ms).
        val videoDelayed = TrackSampleEndTracker().apply {
            record(120_000L)
            record(4_986_667L)
            record(5_020_000L)
        }
        val audioZero = TrackSampleEndTracker().apply {
            record(0L)
            record(4_957_334L)
            record(4_978_667L)
        }
        assertFalse(shouldExtendVideoToAudioEnd(videoDelayed.estimatedEndUs(), audioZero.estimatedEndUs()))
        assertFalse(shouldEmitVideoEndOfStreamHold(targetEndUs = 5_000_000L, maxWrittenVideoSampleTimeUs = videoDelayed.maxSampleTimeUs))

        // Case 2: Audio starts +150ms after video and runs +150ms past video (video 0..4800ms, audio 150..4950ms).
        val videoNormal = TrackSampleEndTracker().apply {
            record(0L)
            record(4_733_334L)
            record(4_766_667L)
        }
        val audioDelayed = TrackSampleEndTracker().apply {
            record(150_000L)
            record(4_907_334L)
            record(4_928_667L)
        }
        assertTrue(shouldExtendVideoToAudioEnd(videoNormal.estimatedEndUs(), audioDelayed.estimatedEndUs()))
        assertTrue(shouldEmitVideoEndOfStreamHold(audioDelayed.estimatedEndUs(), videoNormal.maxSampleTimeUs))

        // Case 3: Unedited fast path in MediaOverlayCompositor falls back to valid input when
        // optional holdPictureThroughAudio fails on non-MediaExtractor synthetic files.
        val input = tempFolder.newFile("unedited.mp4").apply { writeBytes(minimalMp4Bytes()) }
        val output = File(tempFolder.root, "out.mp4")
        val fastPathResult = MediaOverlayCompositor.compositeVideoFile(
            context = RuntimeEnvironment.getApplication(),
            inputVideoFile = input,
            outputVideoFile = output,
            drawingBitmap = null,
            textBitmap = null,
            musicBadgeBitmap = null,
            musicTrack = null,
            soundtrack = null,
            cropToOverlay = false,
            transform = { _, _, _, _, _, _, _, _ -> error("fast path must not run transform") },
        )
        assertTrue(fastPathResult.isSuccess)
        assertEquals(input, fastPathResult.getOrThrow())
    }

    @Test
    fun f259SoundtrackOnlyReleasesOwnedGrantsAndDefersReleaseDuringActiveExport() {
        val context = RuntimeEnvironment.getApplication()
        val foreignDoc = Uri.parse("content://synthetic.test/tree/other-feature-export-dir")
        val songA = Uri.parse("content://synthetic.test/audio/songA")
        val songB = Uri.parse("content://synthetic.test/audio/songB")
        registerPlayableAudio(context, songA)
        registerPlayableAudio(context, songB)

        val grants = mutableListOf(foreignDoc)
        val released = mutableListOf<Uri>()
        val access = object : SoundtrackDocumentAccess {
            override fun persisted(): List<Uri> = grants.toList()
            override fun take(uri: Uri) {
                if (uri !in grants) grants += uri
            }
            override fun release(uri: Uri) {
                released += uri
                grants.remove(uri)
            }
        }
        val owned = mutableSetOf<String>()
        val store = object : SoundtrackGrantStore {
            override fun ownedUris(): Set<String> = owned.toSet()
            override fun add(uriString: String) { owned += uriString }
            override fun remove(uriString: String) { owned -= uriString }
        }

        // Open songA -> songA persisted & owned, foreignDoc untouched.
        VideoSoundtrack.open(context, songA, access, store)
        assertEquals(listOf(foreignDoc, songA), grants)
        assertTrue(released.isEmpty())

        // Start exporting a video using songA, then replace selected soundtrack with songB mid-export.
        VideoSoundtrack.acquireExportUse(songA)
        VideoSoundtrack.open(context, songB, access, store)
        // songA must NOT be revoked yet while export holds a reference, and foreignDoc must NEVER be revoked.
        assertTrue(songA in grants)
        assertTrue(songB in grants)
        assertTrue(foreignDoc in grants)
        assertTrue(released.isEmpty())

        // Once export completes, songA's deferred revocation executes immediately; songB & foreignDoc stay.
        VideoSoundtrack.releaseExportUse(songA, access, store)
        assertEquals(listOf(songA), released)
        assertEquals(listOf(foreignDoc, songB), grants)

        // Explicit releaseAccess on songB revokes songB while keeping foreignDoc intact.
        VideoSoundtrack.releaseAccess(songB, access, store)
        assertEquals(listOf(songA, songB), released)
        assertEquals(listOf(foreignDoc), grants)
    }

    private fun seedBoundController(controller: FlashCameraController) {
        val app = RuntimeEnvironment.getApplication()
        val owner = object : LifecycleOwner {
            override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val camera = Proxy.newProxyInstance(Camera::class.java.classLoader, arrayOf(Camera::class.java)) { _, _, _ -> null }
        controller.setPrivate("lifecycleOwner", owner)
        controller.setPrivate("previewView", PreviewView(app))
        controller.setPrivate("boundCamera", camera)
        controller.setPrivate("activeSessionKey", "session-1")
        controller.mutableState().value = CameraState(
            facing = CameraFacing.BACK,
            isBound = true,
            boundSessionKey = "session-1",
        )
    }

    private fun fakeRecording(): Recording {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val rec = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Recording::class.java) as Recording
        val closeGuardClass = Class.forName("androidx.camera.core.impl.utils.CloseGuardHelper")
        val closeGuard = closeGuardClass.getDeclaredMethod("create").apply { isAccessible = true }.invoke(null)
        Recording::class.java.getDeclaredField("mCloseGuard").apply { isAccessible = true }.set(rec, closeGuard)
        Recording::class.java.getDeclaredField("mIsClosed").apply { isAccessible = true }
            .set(rec, java.util.concurrent.atomic.AtomicBoolean(true))
        return rec
    }

    private fun minimalMp4Bytes(): ByteArray {
        fun box(type: String, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray()).put(payload).array()
        return box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp41".toByteArray()) +
            box("moov", box("mvhd", ByteArray(24))) +
            box("mdat", ByteArray(16) { it.toByte() })
    }

    @Suppress("UNCHECKED_CAST")
    private fun FlashCameraController.mutableState(): MutableStateFlow<CameraState> =
        getPrivate("_state") as MutableStateFlow<CameraState>

    private fun FlashCameraController.getPrivate(name: String): Any? =
        FlashCameraController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun FlashCameraController.setPrivate(name: String, value: Any?) {
        FlashCameraController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }
}
