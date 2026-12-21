package com.joeblau.flashpaper.core.camera

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.camera.core.Camera
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Media files the Robolectric MediaMetadataRetriever shadow reports as playable audio. */
internal fun registerPlayableAudio(context: Context, uri: Uri, durationMs: Long = 30_000L) {
    val source = DataSource.toDataSource(context, uri)
    ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO, "yes")
    ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_DURATION, durationMs.toString())
    ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_TITLE, "Song")
}

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraReliabilityGapTest {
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

    // MARK: - C0376 recording start failure

    @Test
    fun recordingThatFailsToStartRestoresIdleStateAndReportsFailure() = runTest(testDispatcher) {
        val controller = FlashCameraController(
            RuntimeEnvironment.getApplication(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
        controller.setPrivate("videoCaptureUseCase", VideoCapture.withOutput(Recorder.Builder().build()))
        val state = controller.mutableState()
        state.value = CameraState(isBound = true, microphoneDetached = true)
        var launchedWithRecordingState = false
        controller.recordingLauncher = RecordingLauncher { _, _, _, _, _ ->
            launchedWithRecordingState = state.value.isRecording
            throw IllegalStateException("encoder unavailable")
        }

        var finalized: Result<VideoRecordingResult>? = null
        val started = controller.startRecording(
            outputFile = File(tempFolder.root, "movie.mp4"),
            withAudio = true,
            onFinalized = { finalized = it },
        )

        assertTrue(launchedWithRecordingState)
        assertFalse(started)
        assertFalse(state.value.isRecording)
        assertNull(state.value.recordingStartedAtMs)
        assertTrue(state.value.isBound)
        assertTrue(state.value.microphoneDetached)
        assertEquals("encoder unavailable", state.value.errorMessage)
        assertEquals("encoder unavailable", finalized?.exceptionOrNull()?.message)
        assertNull(controller.getPrivate("activeRecording"))
    }

    // MARK: - C0375 requested vs actual facing

    @Test
    fun switchingToAMissingLensKeepsRequestedFacingOnTheActualCamera() = runTest(testDispatcher) {
        val backend = FakeSwitchBackend(available = setOf(CameraFacing.BACK))
        val controller = controllerForSwitching(backend)

        val result = controller.setCamera(CameraFacing.FRONT)
        advanceUntilIdle()

        assertEquals(CameraFacing.BACK, result)
        assertEquals(CameraFacing.BACK, controller.requestedFacing())
        assertEquals(CameraFacing.BACK, controller.mutableState().value.facing)
        assertTrue(backend.binds.isEmpty())

        // The next toggle targets FRONT again instead of silently no-oping on BACK.
        controller.toggleCamera()
        advanceUntilIdle()
        assertEquals(listOf(CameraFacing.FRONT, CameraFacing.FRONT), backend.availabilityQueries)

        controller.unbind()
        advanceUntilIdle()
        assertEquals(CameraFacing.BACK, controller.mutableState().value.facing)
    }

    @Test
    fun failedLensBindRestoresThePreviousLens() = runTest(testDispatcher) {
        val backend = FakeSwitchBackend(available = CameraFacing.entries.toSet(), failingBinds = setOf(CameraFacing.FRONT))
        val controller = controllerForSwitching(backend)
        backend.state = controller.mutableState()

        val result = controller.setCamera(CameraFacing.FRONT)
        advanceUntilIdle()

        assertEquals(CameraFacing.BACK, result)
        assertEquals(listOf(CameraFacing.FRONT, CameraFacing.BACK), backend.binds)
        assertEquals(CameraFacing.BACK, controller.requestedFacing())
        val state = controller.mutableState().value
        assertEquals(CameraFacing.BACK, state.facing)
        assertTrue(state.isBound)
        assertFalse(state.isFlipping)
        assertNotNull(state.errorMessage)
    }

    @Test
    fun failedLensBindThatCannotRestorePublishesAnUnboundSession() = runTest(testDispatcher) {
        val backend = FakeSwitchBackend(available = CameraFacing.entries.toSet(), failingBinds = CameraFacing.entries.toSet())
        val controller = controllerForSwitching(backend)

        val result = controller.setCamera(CameraFacing.FRONT)
        advanceUntilIdle()

        assertEquals(CameraFacing.BACK, result)
        assertEquals(CameraFacing.BACK, controller.requestedFacing())
        val state = controller.mutableState().value
        assertFalse(state.isBound)
        assertFalse(state.isFlipping)
        assertEquals(CameraFacing.BACK, state.facing)
        assertNull(controller.getPrivate("boundCamera"))
    }

    // MARK: - C0379 per-lens characteristics

    @Test
    fun lensPresetsComeFromEachLensFieldOfViewNotRawFocalLengths() {
        // Realistic triple camera: each lens has its own sensor size.
        val ultraWide = PhysicalLensCharacteristics(1.95f, 5.6f, 4.2f) // ~12 mm equivalent
        val wide = PhysicalLensCharacteristics(6.9f, 9.8f, 7.4f) // ~24 mm equivalent
        val tele = PhysicalLensCharacteristics(18f, 5.2f, 3.9f) // ~120 mm equivalent (5x)

        val equivalents = equivalentFocalLengthsMm(listOf(ultraWide, wide, tele))
        assertEquals(12.05f, equivalents[0], 0.1f)
        assertEquals(24.3f, equivalents[1], 0.2f)
        assertEquals(119.8f, equivalents[2], 0.5f)

        val profile = CameraZoomProfile.fromCameraX(
            minZoomRatio = 0.5f,
            maxZoomRatio = 30f,
            physicalFocalLengthsMm = equivalents,
        )
        val displayPresets = profile.opticalPresetFactors.map(profile::displayZoom)
        assertTrue("$displayPresets", displayPresets.any { abs(it - 5f) < 0.1f })
        // Raw focal ratios produced a phantom ~1.8x preset and a ~4.6x tele preset.
        assertTrue("$displayPresets", displayPresets.none { abs(it - 1.77f) < 0.1f })
        assertTrue("$displayPresets", displayPresets.none { abs(it - 4.6f) < 0.1f })

        // Without sensor geometry for every lens, raw focals are never mixed in.
        assertTrue(equivalentFocalLengthsMm(listOf(ultraWide, wide.copy(activeSensorWidthMm = 0f, activeSensorHeightMm = 0f))).isEmpty())
    }

    // MARK: - C0383 cancellation of a Media3 export

    @Test
    fun cancellingAnExportWhoseCancelFiresNoCallbackStillFinishes() = runTest(testDispatcher) {
        val result = CompletableDeferred<Result<File>>()
        var cancels = 0
        // Not a child of runTest: a regression that hangs must fail the assertion, not the runner.
        val job = CoroutineScope(testDispatcher).launch {
            awaitCancellableExport(result, start = {}, cancel = { cancels++ })
        }
        runCurrent()
        job.cancel()
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        assertEquals(1, cancels)
        assertFalse(result.isCompleted)
    }

    // MARK: - C0382 / C0381 / C0392 movie composition

    @Test
    fun failedTransformReturnsFailureAndRemovesPartialOutput() = runTest(testDispatcher) {
        val input = tempFolder.newFile("input.mp4").apply { writeBytes(minimalMovie()) }
        val output = File(tempFolder.root, "out/output.mp4")
        var overlay: Bitmap? = null

        val result = composite(input, output) { _, _, out, combined, _, _, _, _ ->
            overlay = combined
            out.writeText("partial")
            Result.failure(IllegalStateException("onError"))
        }

        assertEquals("onError", result.exceptionOrNull()?.message)
        assertFalse(output.exists())
        assertTrue(overlay!!.isRecycled)
        assertTrue(input.exists())
    }

    @Test
    fun throwingTransformReturnsFailureAndRemovesPartialOutput() = runTest(testDispatcher) {
        val input = tempFolder.newFile("input.mp4").apply { writeBytes(minimalMovie()) }
        val output = File(tempFolder.root, "output.mp4").apply { writeText("stale") }

        val result = composite(input, output) { _, _, out, _, _, _, _, _ ->
            out.writeText("partial")
            throw IllegalStateException("setup failed")
        }

        assertEquals("setup failed", result.exceptionOrNull()?.message)
        assertFalse(output.exists())
    }

    @Test
    fun cancelledCompositionRemovesPartialOutputAndRecyclesOverlay() = runTest(testDispatcher) {
        val input = tempFolder.newFile("input.mp4").apply { writeBytes(minimalMovie()) }
        val output = File(tempFolder.root, "output.mp4")
        val entered = CompletableDeferred<Unit>()
        val overlay = AtomicReference<Bitmap>()

        val job = launch {
            composite(input, output) { _, _, out, combined, _, _, _, _ ->
                overlay.set(combined)
                out.writeText("partial")
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertFalse(output.exists())
        assertTrue(overlay.get().isRecycled)
    }

    @Test
    fun aliasedOutputIsRejectedBeforeTheInputIsTouched() = runTest(testDispatcher) {
        val bytes = minimalMovie()
        val input = tempFolder.newFile("input.mp4").apply { writeBytes(bytes) }
        File(tempFolder.root, "x").mkdirs()
        val aliasedOutput = File(tempFolder.root, "x/../input.mp4")
        var transformed = false

        val result = composite(input, aliasedOutput) { _, _, _, _, _, _, _, _ ->
            transformed = true
            Result.failure(IllegalStateException("should not run"))
        }

        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertFalse(transformed)
        assertTrue(input.readBytes().contentEquals(bytes))
    }

    @Test
    fun compositionKeepsAnAppEnvelopeAlreadyOnTheInputMovie() = runTest(testDispatcher) {
        val input = tempFolder.newFile("input.mp4").apply { writeBytes(minimalMovie()) }
        FlashpaperMetadataCodec.writeVideoMetadata(
            input,
            PlaybackMetadata(senderName = "Sender", groupName = "Group", capturedAtEpochMs = 1_700_000_000_000L),
        )
        val output = File(tempFolder.root, "output.mp4")

        val result = composite(input, output) { _, _, out, _, _, _, _, _ ->
            // Media3 writes a fresh container without the input's uuid box.
            out.writeBytes(minimalMovie())
            Result.success(out)
        }

        assertEquals(output, result.getOrThrow())
        val carried = FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(output)
        assertEquals("Sender", carried?.senderName)
        assertEquals("Group", carried?.groupName)
    }

    // MARK: - C0389 soundtrack export evidence

    @Test
    fun soundtrackExportRequiresTheRequestedRangeToReachTheMix() {
        val song = VideoSoundtrack(Uri.parse("content://synthetic.test/audio/9"), durationMs = 30_000L, startMs = 1_000L)
        assertNull(soundtrackExportFailure(null, 2_000L, null, 0L))
        assertNotNull(soundtrackExportFailure(song, 2_000L, audioMimeType = null, processedSoundtrackMs = 2_000L))
        assertNotNull(soundtrackExportFailure(song, 2_000L, "audio/mp4a-latm", processedSoundtrackMs = 0L))
        assertNotNull(soundtrackExportFailure(song, 2_000L, "audio/mp4a-latm", processedSoundtrackMs = 20L))
        assertNull(soundtrackExportFailure(song, 2_000L, "audio/mp4a-latm", processedSoundtrackMs = 1_990L))
        // Near the song's end only the remaining audio is requested.
        val tail = song.copy(startMs = 29_500L)
        assertEquals(500L, tail.requestedRangeMs(2_000L))
        assertNull(soundtrackExportFailure(tail, 2_000L, "audio/mp4a-latm", processedSoundtrackMs = 480L))
    }

    @Test
    fun mixedSongReportsProcessedAudioThroughItsOwnProcessor() {
        val song = VideoSoundtrack(Uri.parse("content://synthetic.test/audio/9"), durationMs = 30_000L, startMs = 1_000L)
        val tracker = SoundtrackProcessingTracker()
        val camera = EditedMediaItem.Builder(MediaItem.fromUri("file:///camera.mp4")).build()

        val composition = song.mixWith(camera, movieDurationMs = 2_000L, gains = floatArrayOf(1f, 1f), onFramesProcessed = tracker::recordFrames)

        val songItem = composition.sequences[1].editedMediaItems.single()
        assertEquals(1_000L, songItem.mediaItem.clippingConfiguration.startPositionMs)
        assertEquals(3_000L, songItem.mediaItem.clippingConfiguration.endPositionMs)
        val processor = songItem.effects.audioProcessors.single() as SoundtrackGain
        processor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        val frames = 441
        val input = ByteBuffer.allocate(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames * 2) { input.putShort(100) }
        input.flip()
        assertFalse(tracker.hasProcessedAudio)
        processor.queueInput(input)
        assertEquals(10L, tracker.processedDurationMs)
        assertTrue(composition.sequences[0].editedMediaItems.single() === camera)
    }

    // MARK: - C0388 soundtrack document access

    @Test
    fun soundtrackWithoutAPersistableGrantStillOpensOnItsTransientGrant() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://com.joeblau.flashpaper.files/drafts/song.wav")
        registerPlayableAudio(context, uri)
        val access = FakeDocumentAccess(persistable = false)

        val soundtrack = VideoSoundtrack.open(context, uri, access)

        assertEquals(30_000L, soundtrack.durationMs)
        assertEquals(listOf(uri), access.takeAttempts)
        assertTrue(access.released.isEmpty())
    }

    @Test
    fun replacingASoundtrackReleasesTheStaleGrantAndFailedOpensReleaseTheirOwn() {
        val context = RuntimeEnvironment.getApplication()
        VideoSoundtrack.resetExportTrackingForTest()
        val foreign = Uri.parse("content://synthetic.test/documents/unrelated-folder")
        val old = Uri.parse("content://synthetic.test/audio/old")
        val new = Uri.parse("content://synthetic.test/audio/new")
        val broken = Uri.parse("content://synthetic.test/audio/broken")
        registerPlayableAudio(context, old)
        registerPlayableAudio(context, new)
        val access = FakeDocumentAccess(persistable = true, initiallyPersisted = listOf(foreign))

        VideoSoundtrack.open(context, old, access)
        assertTrue(access.released.isEmpty())
        assertEquals(listOf(foreign, old), access.persisted())

        VideoSoundtrack.open(context, new, access)
        assertEquals(listOf(old), access.released)
        assertEquals(listOf(foreign, new), access.persisted())

        assertTrue(runCatching { VideoSoundtrack.open(context, broken, access) }.isFailure)
        assertEquals(listOf(old, broken), access.released)
        assertEquals(listOf(foreign, new), access.persisted())
    }

    // MARK: - Helpers

    private suspend fun composite(input: File, output: File, transform: VideoOverlayTransform): Result<File> =
        MediaOverlayCompositor.compositeVideoFile(
            context = RuntimeEnvironment.getApplication(),
            inputVideoFile = input,
            outputVideoFile = output,
            drawingBitmap = Bitmap.createBitmap(9, 16, Bitmap.Config.ARGB_8888),
            textBitmap = null,
            musicBadgeBitmap = null,
            musicTrack = null,
            soundtrack = null,
            cropToOverlay = false,
            transform = transform,
        )

    private fun minimalMovie(): ByteArray {
        fun box(type: String, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray()).put(payload).array()
        return box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp41".toByteArray()) +
            box("moov", box("mvhd", ByteArray(24))) +
            box("mdat", ByteArray(16) { it.toByte() })
    }

    private fun controllerForSwitching(backend: FakeSwitchBackend): FlashCameraController {
        val app = RuntimeEnvironment.getApplication()
        val controller = FlashCameraController(app, scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        controller.switchBackend = backend
        controller.setPrivate("lifecycleOwner", TestLifecycleOwner())
        controller.setPrivate("previewView", PreviewView(app))
        val camera = Proxy.newProxyInstance(Camera::class.java.classLoader, arrayOf(Camera::class.java)) { _, _, _ -> null }
        controller.setPrivate("boundCamera", camera)
        controller.mutableState().value = CameraState(facing = CameraFacing.BACK, isBound = true)
        return controller
    }

    private class TestLifecycleOwner : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    private class FakeSwitchBackend(
        private val available: Set<CameraFacing>,
        private val failingBinds: Set<CameraFacing> = emptySet(),
    ) : CameraSwitchBackend {
        val binds = mutableListOf<CameraFacing>()
        val availabilityQueries = mutableListOf<CameraFacing>()
        var state: MutableStateFlow<CameraState>? = null

        override suspend fun hasCamera(facing: CameraFacing): Boolean {
            availabilityQueries += facing
            return facing in available
        }

        override suspend fun bind(owner: LifecycleOwner, view: PreviewView, facing: CameraFacing, reuseVideoCapture: Boolean) {
            binds += facing
            if (facing in failingBinds) throw IllegalStateException("bind $facing failed")
            state?.let { it.value = it.value.copy(facing = facing, isBound = true) }
        }
    }

    private class FakeDocumentAccess(
        private val persistable: Boolean,
        initiallyPersisted: List<Uri> = emptyList(),
    ) : SoundtrackDocumentAccess {
        private val grants = initiallyPersisted.toMutableList()
        val takeAttempts = mutableListOf<Uri>()
        val released = mutableListOf<Uri>()

        override fun persisted(): List<Uri> = grants.toList()

        override fun take(uri: Uri) {
            takeAttempts += uri
            if (!persistable) throw SecurityException("No persistable permission grants found for $uri")
            if (uri !in grants) grants += uri
        }

        override fun release(uri: Uri) {
            released += uri
            grants.remove(uri)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun FlashCameraController.mutableState(): MutableStateFlow<CameraState> =
        getPrivate("_state") as MutableStateFlow<CameraState>

    private fun FlashCameraController.requestedFacing(): CameraFacing =
        (getPrivate("requestedFacing") as AtomicReference<*>).get() as CameraFacing

    private fun FlashCameraController.getPrivate(name: String): Any? =
        FlashCameraController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun FlashCameraController.setPrivate(name: String, value: Any?) {
        FlashCameraController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }
}
