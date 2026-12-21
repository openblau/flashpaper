package com.joeblau.flashpaper.core.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MonotonicFrameClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.google.common.util.concurrent.ListenableFuture
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/**
 * Active camera lens facing.
 */
enum class CameraFacing(val lensFacing: Int) {
    BACK(CameraSelector.LENS_FACING_BACK),
    FRONT(CameraSelector.LENS_FACING_FRONT),
    ;

    val opposite: CameraFacing
        get() = if (this == BACK) FRONT else BACK

    fun toCameraSelector(): CameraSelector =
        CameraSelector.Builder().requireLensFacing(lensFacing).build()
}

internal fun resolveAvailableCameraFacing(
    preferred: CameraFacing,
    hasCamera: (CameraFacing) -> Boolean,
): CameraFacing = when {
    hasCamera(preferred) -> preferred
    hasCamera(preferred.opposite) -> preferred.opposite
    else -> preferred
}

/**
 * Capture framing policy for CameraX [UseCaseGroup] binding.
 *
 * - [FULL_SENSOR_9_16]: omits [UseCaseGroup.Builder.setViewPort] so photos and videos always capture
 *   full uncropped 9:16 sensor frames deterministically regardless of pre-layout bind timing,
 *   Compact/Expanded toggles, or IME-height preview resizes.
 * - [MATCH_PREVIEW_VIEWPORT]: binds [PreviewView.getViewPort] only when the view is already laid out
 *   with a live display.
 */
enum class CaptureFraming {
    FULL_SENSOR_9_16,
    MATCH_PREVIEW_VIEWPORT,
}

/**
 * Observable camera session, zoom, and recording state consumed by Compose UI layers.
 */
@Immutable
data class CameraState(
    val facing: CameraFacing = CameraFacing.BACK,
    val isBound: Boolean = false,
    val boundSessionKey: Any? = null,
    val isRecording: Boolean = false,
    val isFlipping: Boolean = false,
    val microphoneDetached: Boolean = false,
    val zoomProfile: CameraZoomProfile = CameraZoomProfile.IDENTITY,
    val currentRawZoom: Float = 1f,
    val currentDisplayZoom: Float = 1f,
    val recordingStartedAtMs: Long? = null,
    val errorMessage: String? = null,
)

/** Prepares and starts a CameraX recording into [outputOptions]. */
internal fun interface RecordingLauncher {
    fun launch(
        videoCapture: VideoCapture<Recorder>,
        outputOptions: FileOutputOptions,
        withAudio: Boolean,
        executor: Executor,
        listener: androidx.core.util.Consumer<VideoRecordEvent>,
    ): Recording
}

/** Camera availability and binding behind [FlashCameraController.setCamera]. */
internal interface CameraSwitchBackend {
    /** Whether [facing] exists, or null when the camera provider is unavailable. */
    suspend fun hasCamera(facing: CameraFacing): Boolean?

    /** Binds every use case to [facing]; throws when binding fails. */
    suspend fun bind(owner: LifecycleOwner, view: PreviewView, facing: CameraFacing, reuseVideoCapture: Boolean)
}

internal fun CameraState.resetForUnbind(facing: CameraFacing): CameraState = CameraState(facing = facing)

internal fun CameraState.resetAfterRecordingStartFailure(message: String): CameraState = copy(
    isRecording = false,
    recordingStartedAtMs = null,
    errorMessage = message,
)

/**
 * Completed video capture output with exact continuous timeline segments for Music Sync alignment.
 */
data class VideoRecordingResult(
    val file: File,
    val durationMs: Long,
    val segments: List<RecordedTimelineSegment>,
    val reachedDurationCap: Boolean = false,
)

/**
 * Serialized Android CameraX + Camera2 Interop session controller matching iOS `CameraSessionController`
 * (`apple/Flashpaper/Types/World/Extensions/AVCaptureSession+Extensions.swift`) 1:1.
 *
 * Parity invariants enforced here:
 * - NO hardware LED flash or torch (`FLASH_MODE_OFF` everywhere).
 * - NO tap-to-focus or tap-to-expose (`CONTROL_AF_MODE_CONTINUOUS_*` and `CONTROL_AE_MODE_ON` only).
 * - Fixed portrait orientation (`Surface.ROTATION_0`) with automatic front-camera horizontal mirroring.
 * - Full HD (1080p) 9:16 5 Mbps delivery-budgeted video recording with persistent mid-recording lens flip.
 * - Multi-lens logarithmic zoom with Camera2 focal-length preset discovery, 8x/sec exponential ramps,
 *   delta coalescing, and switchover detent haptics (`HapticCue.ZOOM_PRESET`).
 * - 10-second hard video duration cap with `HapticCue.RECORDING_ENDING` ticks at 7s, 8s, and 9s.
 * - Music Sync–safe microphone detach/restore lifecycle without stealing playback audio focus.
 */
interface VideoCaptureController {
    val state: StateFlow<CameraState>

    fun handleZoomCommand(command: CameraZoomCommand)

    fun primeRecording(touchDownRealtimeMs: Long = SystemClock.elapsedRealtime())

    fun discardPrimedRecording()

    fun startRecording(
        outputFile: File,
        withAudio: Boolean = true,
        resetZoomOnStopAnimated: Boolean = true,
        onWarningTick: ((thresholdMs: Long) -> Unit)? = null,
        onFinalized: (Result<VideoRecordingResult>) -> Unit,
    ): Boolean

    fun stopRecording()
}

class FlashCameraController(
    context: Context,
    private val haptics: HapticsEngine? = null,
    scope: CoroutineScope? = null,
    private val onBeforeStartRecording: () -> Unit = {},
) : VideoCaptureController {
    private val appContext: Context = context.applicationContext
    private val controllerDispatcher = scope?.coroutineContext?.get(ContinuationInterceptor) ?: Dispatchers.Main.immediate
    private val controllerScope: CoroutineScope = CoroutineScope(SupervisorJob() + controllerDispatcher)
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "flashpaper-camera-io").apply { isDaemon = true }
    }

    private val _state = MutableStateFlow(CameraState())
    override val state: StateFlow<CameraState> = _state.asStateFlow()

    private val sessionMutex = Mutex()
    private val captureLock = Any()
    private val zoomCoalescer = ZoomDeltaCoalescer()
    private val requestedFacing = AtomicReference(CameraFacing.BACK)
    private val flipGeneration = AtomicLong(0L)
    private val executorShutdown = AtomicBoolean(false)

    @Volatile
    private var isReleased: Boolean = false

    private var cameraProvider: ProcessCameraProvider? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var activeSessionKey: Any? = null
    private var activeCaptureFraming: CaptureFraming = CaptureFraming.FULL_SENSOR_9_16
    private var boundCamera: Camera? = null
    private var previewUseCase: Preview? = null
    private var imageCaptureUseCase: ImageCapture? = null
    private var videoCaptureUseCase: VideoCapture<Recorder>? = null

    private var activeRecording: Recording? = null
    private var pendingPhotoCaptures: Int = 0
    private var photoDrainDeferred: CompletableDeferred<Unit>? = null
    private var activeRecordingFinalizeDeferred: CompletableDeferred<Unit>? = null

    internal val isControllerScopeActive: Boolean
        get() = controllerScope.isActive

    internal val isCaptureExecutorShutdown: Boolean
        get() = captureExecutor.isShutdown

    /** Prepares and starts a CameraX recording; tests substitute a launcher that fails. */
    @SuppressLint("MissingPermission")
    @OptIn(ExperimentalPersistentRecording::class)
    internal var recordingLauncher: RecordingLauncher = RecordingLauncher { videoCapture, outputOptions, withAudio, executor, listener ->
        var pending = videoCapture.output.prepareRecording(appContext, outputOptions)
        if (withAudio) pending = pending.withAudioEnabled()
        pending.asPersistentRecording().start(executor, listener)
    }

    /** Camera availability and binding used by [setCamera]; tests substitute a fake. */
    internal var switchBackend: CameraSwitchBackend = object : CameraSwitchBackend {
        override suspend fun hasCamera(facing: CameraFacing): Boolean? =
            runCatching { ensureCameraProvider() }.getOrNull()?.let { hasCamera(it, facing) }

        override suspend fun bind(owner: LifecycleOwner, view: PreviewView, facing: CameraFacing, reuseVideoCapture: Boolean) {
            val provider = ensureCameraProvider()
            withContext(Dispatchers.Main.immediate) {
                bindInternal(provider, owner, view, facing, reuseVideoCapture)
            }
        }
    }
    private var recordingCountdownJob: Job? = null
    private var zoomRampJob: Job? = null
    private var isSuspended: Boolean = false
    private var primedAtMs: Long? = null

    /**
     * Suspends new camera bind/switch transitions (e.g. while launch choreography or permission dialog runs).
     */
    fun suspendSession() {
        isSuspended = true
    }

    /**
     * Resumes session operations after [suspendSession].
     */
    fun resumeSession() {
        isSuspended = false
    }

    /**
     * Binds CameraX `Preview`, `ImageCapture`, and `VideoCapture<Recorder>` to [lifecycleOwner]
     * and [previewView]. Defaults to back camera first, falling back to front if unavailable.
     */
    suspend fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        initialFacing: CameraFacing = requestedFacing.get(),
        sessionKey: Any? = null,
        captureFraming: CaptureFraming = CaptureFraming.FULL_SENSOR_9_16,
    ): Result<CameraFacing> = sessionMutex.withLock {
        if (isReleased) {
            return@withLock Result.failure(IllegalStateException("Camera controller has been released."))
        }
        this.lifecycleOwner = lifecycleOwner
        this.previewView = previewView
        this.activeSessionKey = sessionKey
        this.activeCaptureFraming = captureFraming
        requestedFacing.set(initialFacing)
        if (isSuspended) {
            return@withLock Result.success(initialFacing)
        }
        runCatching {
            val provider = ensureCameraProvider()
            val chosen = resolveAvailableFacing(provider, initialFacing)
            requestedFacing.set(chosen)
            withContext(Dispatchers.Main.immediate) {
                bindInternal(provider, lifecycleOwner, previewView, chosen, reuseVideoCapture = false)
            }
            chosen
        }.onFailure { error ->
            if (error is CancellationException) throw error
            _state.update { it.copy(errorMessage = error.message ?: "Camera unavailable") }
        }
    }

    /**
     * Unbinds all CameraX use cases cleanly without destroying the controller.
     */
    fun unbind() {
        stopRecording()
        zoomRampJob?.cancel()
        zoomRampJob = null
        zoomCoalescer.clear()
        if (!controllerScope.isActive) return
        controllerScope.launch {
            sessionMutex.withLock {
                withContext(Dispatchers.Main.immediate) {
                    unbindInternal()
                }
            }
        }
    }

    /**
     * Toggles between back and front cameras. Coalesces rapid flip taps and waits up to 300ms
     * for the first live preview frame before returning (mirroring Apple's 300ms first-frame gate).
     *
     * Rebind the same persistent VideoCapture without touching its microphone or recording clock.
     */
    suspend fun toggleCamera(playHaptic: Boolean = false): CameraFacing =
        setCamera(requestedFacing.get().opposite, playHaptic = playHaptic)

    /**
     * Switches to [targetFacing] with coalescing, optional mid-recording persistence,
     * and a bounded 300ms live-frame reveal gate.
     */
    suspend fun setCamera(
        targetFacing: CameraFacing,
        playHaptic: Boolean = false,
    ): CameraFacing {
        if (isReleased) return _state.value.facing
        requestedFacing.set(targetFacing)
        if (playHaptic) {
            haptics?.play(HapticCue.CAMERA_FLIP)
        }

        var myFlipGeneration = 0L
        var didEnterFlipping = false
        var gateView: PreviewView? = null

        return try {
            val switchedFacing = sessionMutex.withLock {
                if (isReleased || isSuspended) {
                    return@withLock _state.value.facing
                }
                val owner = lifecycleOwner ?: return@withLock _state.value.facing
                val view = previewView ?: return@withLock _state.value.facing
                if (boundCamera == null) {
                    return@withLock _state.value.facing
                }

                val desired = requestedFacing.get()
                val actual = _state.value.facing
                if (actual == desired) {
                    return@withLock desired
                }
                val available = switchBackend.hasCamera(desired)
                if (available != true) {
                    if (available == false) haptics?.play(HapticCue.WARNING)
                    // Keep the request in step with the lens actually in use, so the next toggle
                    // targets the opposite of what is on screen. A newer request wins.
                    requestedFacing.compareAndSet(desired, actual)
                    return@withLock actual
                }

                myFlipGeneration = flipGeneration.incrementAndGet()
                didEnterFlipping = true
                _state.update { it.copy(isFlipping = true) }
                val recordingActive = activeRecording != null

                try {
                    switchBackend.bind(owner, view, desired, reuseVideoCapture = recordingActive)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    haptics?.play(HapticCue.WARNING)
                    requestedFacing.compareAndSet(desired, actual)
                    // The failed bind may already have unbound the old session. Rebind the previous
                    // lens; if that fails too, publish an unbound state instead of a stale bound one.
                    val restored = !isReleased && boundCamera != null && try {
                        switchBackend.bind(owner, view, actual, reuseVideoCapture = recordingActive)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        false
                    }
                    if (!restored) {
                        stopRecording()
                        withContext(Dispatchers.Main.immediate) { unbindInternal() }
                    }
                    _state.update {
                        it.copy(
                            isFlipping = false,
                            errorMessage = error.message ?: "Failed to flip camera",
                        )
                    }
                    didEnterFlipping = false
                    return@withLock _state.value.facing
                }

                gateView = view
                desired
            }

            // Wait for the first live streaming frame from the new lens, bounded at 300ms (Apple parity).
            gateView?.let { view ->
                awaitFirstPreviewFrame(view, timeoutMs = FIRST_FRAME_GATE_TIMEOUT_MS)
            }

            switchedFacing
        } finally {
            if (didEnterFlipping && flipGeneration.get() == myFlipGeneration) {
                _state.update { it.copy(isFlipping = false) }
            }
        }
    }

    /**
     * Dispatches any zoom command (vertical drag, pinch, optical preset cycle, ramp, or reset).
     * Mirrors `CameraSessionController.handleZoomCommand` in `AVCaptureSession+Extensions.swift`.
     */
    override fun handleZoomCommand(command: CameraZoomCommand) {
        if (isReleased || !controllerScope.isActive) return
        when (command) {
            is CameraZoomCommand.VerticalDrag -> {
                if (zoomCoalescer.enqueueVerticalDrag(command.deltaYDp)) {
                    controllerScope.launch { drainPendingZoom() }
                }
            }
            is CameraZoomCommand.Pinch -> {
                if (zoomCoalescer.enqueuePinch(command.scaleDelta)) {
                    controllerScope.launch { drainPendingZoom() }
                }
            }
            CameraZoomCommand.CyclePreset -> {
                controllerScope.launch {
                    val profile = _state.value.zoomProfile
                    if (!profile.supportsZoom) return@launch
                    val nextRaw = profile.nextOpticalPreset(_state.value.currentRawZoom)
                    applyZoom(rawTarget = nextRaw, animated = true, interactive = false)
                    haptics?.play(HapticCue.ZOOM_PRESET)
                }
            }
            is CameraZoomCommand.RampTo -> {
                controllerScope.launch {
                    applyZoom(rawTarget = command.rawFactor, animated = true, interactive = false)
                }
            }
            is CameraZoomCommand.Reset -> {
                controllerScope.launch {
                    resetZoomToDefault(animated = command.animated)
                }
            }
        }
    }

    /** Resets zoom back to canonical `1x` Wide (`zoomProfile.defaultZoomFactor`). */
    fun resetZoomToDefault(animated: Boolean = false) {
        val profile = _state.value.zoomProfile
        applyZoom(rawTarget = profile.defaultZoomFactor, animated = animated, interactive = false)
    }

    /**
     * Records touch-down timestamp while gesture recognizer disambiguates tap vs hold-to-record.
     */
    override fun primeRecording(touchDownRealtimeMs: Long) {
        primedAtMs = touchDownRealtimeMs
    }

    /** Discards primed touch-down timestamp when a tap resolves to photo capture or cancellation. */
    override fun discardPrimedRecording() {
        primedAtMs = null
    }

    /**
     * Detaches microphone capture state while the user watches incoming taps in Playback,
     * keeping speaker / Bluetooth A2DP playback route untouched for Music Sync.
     */
    fun detachMicrophoneForPlayback() {
        _state.update { it.copy(microphoneDetached = true) }
    }

    /**
     * Restores microphone availability for video capture without seizing exclusive audio focus
     * from Spotify / YouTube Music.
     */
    fun restoreMicrophone() {
        configureMusicSyncSafeAudioRoute()
        _state.update { it.copy(microphoneDetached = false) }
    }

    /**
     * Captures a clean upright 9:16 portrait photo into [outputFile].
     * Enforces `FLASH_MODE_OFF`, automatic front-camera horizontal mirroring, and post-shutter zoom reset.
     */
    suspend fun takePhoto(
        outputFile: File,
        resetZoomAnimated: Boolean = true,
    ): Result<File> {
        discardPrimedRecording()
        if (isReleased) {
            return Result.failure(IllegalStateException("Camera controller has been released."))
        }
        val imageCapture = imageCaptureUseCase
            ?: return Result.failure(IllegalStateException("Camera is not bound for photo capture."))

        outputFile.parentFile?.let { parent ->
            if (!parent.isDirectory) {
                parent.mkdirs()
            }
        }

        val acquiredSlot = synchronized(captureLock) {
            if (isReleased || executorShutdown.get() || captureExecutor.isShutdown) {
                false
            } else {
                pendingPhotoCaptures += 1
                true
            }
        }
        if (!acquiredSlot) {
            return Result.failure(IllegalStateException("Camera controller has been released."))
        }

        val slotReleased = AtomicBoolean(false)
        fun releasePhotoSlot() {
            if (!slotReleased.compareAndSet(false, true)) return
            synchronized(captureLock) {
                pendingPhotoCaptures = (pendingPhotoCaptures - 1).coerceAtLeast(0)
                if (pendingPhotoCaptures == 0) {
                    photoDrainDeferred?.complete(Unit)
                    photoDrainDeferred = null
                }
            }
        }

        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = (_state.value.facing == CameraFacing.FRONT)
        }
        val outputOptions = ImageCapture.OutputFileOptions.Builder(outputFile)
            .setMetadata(metadata)
            .build()

        return suspendCancellableCoroutine { continuation ->
            try {
                imageCapture.takePicture(
                    outputOptions,
                    captureExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            releasePhotoSlot()
                            if (!isReleased && controllerScope.isActive) {
                                controllerScope.launch {
                                    resetZoomToDefault(animated = resetZoomAnimated)
                                }
                            }
                            if (continuation.isActive) {
                                continuation.resume(Result.success(outputFile))
                            } else {
                                outputFile.delete()
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            releasePhotoSlot()
                            if (continuation.isActive) {
                                continuation.resume(Result.failure(exception))
                            } else {
                                outputFile.delete()
                            }
                        }
                    },
                )
            } catch (error: RejectedExecutionException) {
                releasePhotoSlot()
                outputFile.delete()
                if (continuation.isActive) {
                    continuation.resume(Result.failure(error))
                }
            } catch (error: Throwable) {
                releasePhotoSlot()
                outputFile.delete()
                if (continuation.isActive) {
                    continuation.resume(Result.failure(error))
                }
            }
        }
    }

    /**
     * Starts a 10-second capped 1080p 9:16 portrait video recording into [outputFile].
     *
     * Features:
     * - Persistent across mid-recording front/back camera flips (`asPersistentRecording()`).
     * - Emits `HapticCue.RECORDING_ENDING` at 7s, 8s, and 9s via [RecordingCountdownTracker].
     * - Automatically stops at `10_000ms` (`Constants.MAX_VIDEO_DURATION_MS`).
     * - Treats CameraX `ERROR_DURATION_LIMIT_REACHED` as a valid full-duration completion.
     */
    @SuppressLint("MissingPermission")
    @OptIn(ExperimentalPersistentRecording::class)
    override fun startRecording(
        outputFile: File,
        withAudio: Boolean,
        resetZoomOnStopAnimated: Boolean,
        onWarningTick: ((thresholdMs: Long) -> Unit)?,
        onFinalized: (Result<VideoRecordingResult>) -> Unit,
    ): Boolean {
        val videoCapture = videoCaptureUseCase
        if (isReleased || videoCapture == null || activeRecording != null) {
            onFinalized(Result.failure(IllegalStateException("Video recorder unavailable or already recording.")))
            return false
        }

        // Defensively stop any lingering cold-launch audio before opening the microphone.
        runCatching { onBeforeStartRecording() }

        outputFile.parentFile?.let { parent ->
            if (!parent.isDirectory) {
                parent.mkdirs()
            }
        }

        val microphoneWasDetached = _state.value.microphoneDetached
        if (withAudio && microphoneWasDetached) {
            restoreMicrophone()
        } else if (withAudio) {
            configureMusicSyncSafeAudioRoute()
        }

        val startMs = SystemClock.elapsedRealtime()
        primedAtMs = null

        val finalizeDeferred = CompletableDeferred<Unit>()
        synchronized(captureLock) {
            activeRecordingFinalizeDeferred = finalizeDeferred
        }
        fun completeFinalizeDeferred() {
            synchronized(captureLock) {
                if (activeRecordingFinalizeDeferred === finalizeDeferred) {
                    activeRecordingFinalizeDeferred = null
                }
            }
            finalizeDeferred.complete(Unit)
        }

        try {
            val outputOptions = FileOutputOptions.Builder(outputFile)
                .setDurationLimitMillis(Constants.MAX_VIDEO_DURATION_MS)
                .build()

            val hasRecordAudioPermission = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

            val countdownTracker = RecordingCountdownTracker(startedAtMs = startMs)

            _state.update {
                it.copy(
                    isRecording = true,
                    recordingStartedAtMs = startMs,
                    errorMessage = null,
                )
            }

            var launchedRecording: Recording? = null
            var finalizedSynchronously = false
            val recording = recordingLauncher.launch(
                videoCapture = videoCapture,
                outputOptions = outputOptions,
                withAudio = withAudio && hasRecordAudioPermission,
                executor = mainExecutor,
            ) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        if (launchedRecording == null || activeRecording === launchedRecording) {
                            startCountdownLoop(countdownTracker, onWarningTick)
                        }
                    }
                    // CameraX reports encoded duration in batches. The meter uses the same
                    // monotonic start time as the warning cues and recording cutoff.
                    is VideoRecordEvent.Status -> Unit
                    is VideoRecordEvent.Finalize -> {
                        val isCurrentRecording = launchedRecording == null || activeRecording === launchedRecording
                        if (launchedRecording == null) {
                            finalizedSynchronously = true
                        }
                        if (isCurrentRecording) {
                            recordingCountdownJob?.cancel()
                            recordingCountdownJob = null
                            activeRecording = null

                            _state.update {
                                it.copy(
                                    isRecording = false,
                                    recordingStartedAtMs = null,
                                )
                            }
                            if (!isReleased) {
                                resetZoomToDefault(animated = resetZoomOnStopAnimated)
                            }
                        }

                        val reachedCap = event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                        val isSuccess = !event.hasError() || reachedCap
                        if (isSuccess && outputFile.exists() && outputFile.length() > 0L) {
                            if (controllerScope.isActive) {
                                controllerScope.launch {
                                    try {
                                        val durationMs = withContext(Dispatchers.IO) {
                                            runCatching { movieDurationMs(outputFile) }.getOrNull()?.takeIf { it > 0 }
                                                ?: (event.recordingStats.recordedDurationNanos / 1_000_000L)
                                        }.coerceIn(0L, Constants.MAX_VIDEO_DURATION_MS)
                                        val movie = VideoRecordingResult(
                                            file = outputFile,
                                            durationMs = durationMs,
                                            segments = continuousRecordingSegments(durationMs * 1_000L),
                                            reachedDurationCap = reachedCap,
                                        )
                                        onFinalized(Result.success(movie))
                                    } catch (cancelled: CancellationException) {
                                        onFinalized(Result.failure(cancelled))
                                        throw cancelled
                                    } catch (error: Throwable) {
                                        onFinalized(Result.failure(error))
                                    } finally {
                                        completeFinalizeDeferred()
                                    }
                                }
                            } else {
                                // Controller scope was already cancelled past the release grace window;
                                // always invoke onFinalized so callers delete outputFile cleanly.
                                try {
                                    onFinalized(
                                        Result.failure(
                                            CancellationException("Camera controller released during finalization."),
                                        ),
                                    )
                                } finally {
                                    completeFinalizeDeferred()
                                }
                            }
                        } else {
                            val cause = event.cause
                                ?: IllegalStateException("Video recording failed with code ${event.error}")
                            try {
                                onFinalized(Result.failure(cause))
                            } finally {
                                completeFinalizeDeferred()
                            }
                        }
                    }
                }
            }

            launchedRecording = recording
            if (!finalizedSynchronously) {
                activeRecording = recording
            }
            return true
        } catch (error: Throwable) {
            recordingCountdownJob?.cancel()
            recordingCountdownJob = null
            activeRecording = null
            completeFinalizeDeferred()
            _state.update {
                it.resetAfterRecordingStartFailure(error.message ?: "Failed to start recording")
                    .copy(microphoneDetached = microphoneWasDetached)
            }
            onFinalized(Result.failure(error))
            return false
        }
    }

    /** Stops the currently active video recording cleanly. */
    override fun stopRecording() {
        recordingCountdownJob?.cancel()
        recordingCountdownJob = null
        activeRecording?.stop()
    }

    /** Releases all camera resources, active recordings, and background executors. */
    fun release() {
        isReleased = true
        stopRecording()
        zoomRampJob?.cancel()
        zoomRampJob = null
        zoomCoalescer.clear()

        val pendingPhotosToAwait: CompletableDeferred<Unit>?
        val pendingRecordingToAwait: CompletableDeferred<Unit>?
        synchronized(captureLock) {
            pendingPhotosToAwait = if (pendingPhotoCaptures > 0) {
                photoDrainDeferred ?: CompletableDeferred<Unit>().also { photoDrainDeferred = it }
            } else {
                null
            }
            pendingRecordingToAwait = activeRecordingFinalizeDeferred
        }

        if (!controllerScope.isActive) {
            executorShutdown.set(true)
            captureExecutor.shutdown()
            return
        }

        controllerScope.launch {
            withContext(NonCancellable) {
                try {
                    if (pendingRecordingToAwait != null || pendingPhotosToAwait != null) {
                        withTimeoutOrNull(RELEASE_DRAIN_TIMEOUT_MS) {
                            pendingRecordingToAwait?.await()
                            pendingPhotosToAwait?.await()
                        }
                    }
                    sessionMutex.withLock {
                        withContext(Dispatchers.Main.immediate) {
                            unbindInternal()
                            cameraProvider = null
                        }
                    }
                } finally {
                    synchronized(captureLock) {
                        executorShutdown.set(true)
                        photoDrainDeferred?.complete(Unit)
                        photoDrainDeferred = null
                        activeRecordingFinalizeDeferred?.complete(Unit)
                        activeRecordingFinalizeDeferred = null
                    }
                    captureExecutor.shutdown()
                    controllerScope.cancel()
                }
            }
        }
    }

    private fun unbindInternal() {
        cameraProvider?.unbindAll()
        boundCamera = null
        previewUseCase = null
        imageCaptureUseCase = null
        videoCaptureUseCase = null
        lifecycleOwner = null
        previewView = null
        activeSessionKey = null
        activeRecording = null
        recordingCountdownJob?.cancel()
        recordingCountdownJob = null
        primedAtMs = null
        _state.value = _state.value.resetForUnbind(requestedFacing.get())
    }

    // MARK: - Internal Binding & Camera2 Interop

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindInternal(
        provider: ProcessCameraProvider,
        owner: LifecycleOwner,
        view: PreviewView,
        facing: CameraFacing,
        reuseVideoCapture: Boolean,
    ) {
        val portraitSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()

        val previewBuilder = Preview.Builder()
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(portraitSelector)
        applyContinuousCamera2Defaults(
            extender = Camera2Interop.Extender(previewBuilder),
            afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            enableVideoStabilization = true,
        )
        val preview = previewBuilder.build().also {
            it.surfaceProvider = view.surfaceProvider
        }

        val imageCaptureBuilder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(portraitSelector)
        applyContinuousCamera2Defaults(
            extender = Camera2Interop.Extender(imageCaptureBuilder),
            afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            enableVideoStabilization = false,
        )
        val imageCapture = imageCaptureBuilder.build()

        val videoCapture = if (reuseVideoCapture && videoCaptureUseCase != null) {
            videoCaptureUseCase!!
        } else {
            val qualitySelector = QualitySelector.from(
                Quality.FHD,
                FallbackStrategy.higherQualityOrLowerThan(Quality.FHD),
            )
            val recorder = Recorder.Builder()
                .setQualitySelector(qualitySelector)
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .setTargetVideoEncodingBitRate(CameraOrientationPolicy.DELIVERY_BITRATE_CAP_BPS)
                .build()
            val videoBuilder = VideoCapture.Builder(recorder)
                .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .setTargetRotation(Surface.ROTATION_0)
            applyContinuousCamera2Defaults(
                extender = Camera2Interop.Extender(videoBuilder),
                afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                enableVideoStabilization = true,
            )
            videoBuilder.build()
        }

        val useCaseGroupBuilder = UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(imageCapture)
            .addUseCase(videoCapture)
        if (activeCaptureFraming == CaptureFraming.MATCH_PREVIEW_VIEWPORT &&
            view.width > 0 && view.height > 0 && view.display != null
        ) {
            view.viewPort?.let { useCaseGroupBuilder.setViewPort(it) }
        }

        provider.unbindAll()
        val camera = provider.bindToLifecycle(
            owner,
            facing.toCameraSelector(),
            useCaseGroupBuilder.build(),
        )

        previewUseCase = preview
        imageCaptureUseCase = imageCapture
        videoCaptureUseCase = videoCapture
        boundCamera = camera

        val zoomState = camera.cameraInfo.zoomState.value
        val minRatio = zoomState?.minZoomRatio ?: 1.0f
        val maxRatio = zoomState?.maxZoomRatio ?: 1.0f
        val logicalId = runCatching { Camera2CameraInfo.from(camera.cameraInfo).cameraId }.getOrNull()
        val cachedFocals = logicalId?.let { focalLengthsByCameraId[it] }

        val zoomProfile = CameraZoomProfile.fromCameraX(
            minZoomRatio = minRatio,
            maxZoomRatio = maxRatio,
            physicalFocalLengthsMm = cachedFocals.orEmpty(),
        )
        val defaultRaw = zoomProfile.defaultZoomFactor
        val defaultDisplay = zoomProfile.displayZoom(defaultRaw)
        zoomRampJob?.cancel()
        zoomCoalescer.clear()
        camera.cameraControl.setZoomRatio(zoomProfile.cameraXZoomRatio(defaultRaw))

        _state.update {
            it.copy(
                facing = facing,
                isBound = true,
                boundSessionKey = activeSessionKey,
                zoomProfile = zoomProfile,
                currentRawZoom = defaultRaw,
                currentDisplayZoom = defaultDisplay,
                errorMessage = null,
            )
        }

        // Populate physical camera focal lengths off the main thread on cache miss so camera
        // open and front/back flips never stall on CameraManager Binder IPCs.
        if (logicalId != null && cachedFocals == null) {
            controllerScope.launch {
                val discovered = withContext(Dispatchers.IO) {
                    queryPhysicalFocalLengths(camera, logicalId)
                }
                val cached = cacheDiscoveredFocalLengths(logicalId, discovered)
                if (cached != null) {
                    if (boundCamera === camera) {
                        val enrichedProfile = CameraZoomProfile.fromCameraX(
                            minZoomRatio = minRatio,
                            maxZoomRatio = maxRatio,
                            physicalFocalLengthsMm = cached,
                        )
                        _state.update { cur ->
                            if (boundCamera === camera) {
                                val clampedRaw = enrichedProfile.clamp(cur.currentRawZoom)
                                cur.copy(
                                    zoomProfile = enrichedProfile,
                                    currentRawZoom = clampedRaw,
                                    currentDisplayZoom = enrichedProfile.displayZoom(clampedRaw),
                                )
                            } else {
                                cur
                            }
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun <T> applyContinuousCamera2Defaults(
        extender: Camera2Interop.Extender<T>,
        afMode: Int,
        enableVideoStabilization: Boolean,
    ) {
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, afMode)
        extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        extender.setCaptureRequestOption(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        extender.setCaptureRequestOption(
            CaptureRequest.DISTORTION_CORRECTION_MODE,
            CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY,
        )
        if (enableVideoStabilization) {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun queryPhysicalFocalLengths(
        camera: Camera,
        logicalId: String,
    ): List<Float>? {
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val camera2Info = runCatching { Camera2CameraInfo.from(camera.cameraInfo) }.getOrNull() ?: return null
        return resolvePhysicalFocalLengthsOrNull(
            getLogicalPhysicalIds = {
                if (cameraManager == null) {
                    emptySet()
                } else {
                    cameraManager.getCameraCharacteristics(logicalId).physicalCameraIds
                }
            },
            getPhysicalLens = { physicalId ->
                val chars = requireNotNull(cameraManager).getCameraCharacteristics(physicalId)
                physicalLensCharacteristics(chars)
            },
            getLogicalFocalLengths = {
                camera2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            },
        )
    }

    private fun physicalLensCharacteristics(chars: CameraCharacteristics): PhysicalLensCharacteristics? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val widthFraction = if (pixels != null && active != null && pixels.width > 0) {
            (active.width().toFloat() / pixels.width).coerceIn(0f, 1f)
        } else {
            1f
        }
        val heightFraction = if (pixels != null && active != null && pixels.height > 0) {
            (active.height().toFloat() / pixels.height).coerceIn(0f, 1f)
        } else {
            1f
        }
        return PhysicalLensCharacteristics(
            focalLengthMm = focal,
            activeSensorWidthMm = physical.width * widthFraction,
            activeSensorHeightMm = physical.height * heightFraction,
        )
    }

    // MARK: - Smooth Multi-Lens Zoom Application

    private fun drainPendingZoom() {
        val delta = zoomCoalescer.drain()
        if (delta.isEmpty) return
        val profile = _state.value.zoomProfile
        if (!profile.supportsZoom) return

        var nextRaw = _state.value.currentRawZoom
        if (delta.verticalDeltaDp != 0f) {
            nextRaw = profile.zoomFactor(from = nextRaw, verticalDeltaDp = delta.verticalDeltaDp)
        }
        if (delta.pinchScale != 1f) {
            nextRaw = profile.zoomFactor(from = nextRaw, pinchScaleDelta = delta.pinchScale)
        }
        applyZoom(rawTarget = nextRaw, animated = false, interactive = true)
    }

    private fun applyZoom(
        rawTarget: Float,
        animated: Boolean,
        interactive: Boolean,
    ) {
        val camera = boundCamera ?: return
        val profile = _state.value.zoomProfile
        val target = profile.clamp(rawTarget)
        val previous = _state.value.currentRawZoom

        if (abs(previous - target) <= CameraZoomProfile.APPLY_ZOOM_EPSILON) return

        zoomRampJob?.cancel()
        zoomRampJob = null

        if (!animated) {
            val crossedSwitchOver = interactive && profile.didCrossSwitchOver(from = previous, to = target)
            applyHardwareZoomImmediate(camera, profile, target)
            if (crossedSwitchOver) {
                haptics?.play(HapticCue.ZOOM_PRESET)
            }
            return
        }

        val durationMs = ExponentialZoomRamp.durationMs(fromRaw = previous, toRaw = target)
        if (durationMs <= 16L) {
            applyHardwareZoomImmediate(camera, profile, target)
            return
        }

        zoomRampJob = controllerScope.launch {
            val startMs = SystemClock.elapsedRealtime()
            while (isActive) {
                val elapsedMs = SystemClock.elapsedRealtime() - startMs
                val value = ExponentialZoomRamp.valueAt(
                    fromRaw = previous,
                    toRaw = target,
                    elapsedMs = elapsedMs,
                )
                applyHardwareZoomImmediate(camera, profile, value)
                if (elapsedMs >= durationMs || abs(value - target) <= CameraZoomProfile.APPLY_ZOOM_EPSILON) {
                    applyHardwareZoomImmediate(camera, profile, target)
                    break
                }
                awaitNextZoomFrame()
            }
        }
    }

    private suspend fun awaitNextZoomFrame() {
        val frameClock = coroutineContext[MonotonicFrameClock]
        if (frameClock != null) {
            frameClock.withFrameNanos { }
            return
        }
        val choreographer = runCatching {
            if (Looper.myLooper() != null) Choreographer.getInstance() else null
        }.getOrNull()
        if (choreographer != null) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val callback = Choreographer.FrameCallback {
                    if (continuation.isActive) {
                        continuation.resume(Unit)
                    }
                }
                choreographer.postFrameCallback(callback)
                continuation.invokeOnCancellation {
                    choreographer.removeFrameCallback(callback)
                }
            }
        } else {
            delay(16L)
        }
    }

    private fun applyHardwareZoomImmediate(
        camera: Camera,
        profile: CameraZoomProfile,
        rawFactor: Float,
    ) {
        val clamped = profile.clamp(rawFactor)
        val display = profile.displayZoom(clamped)
        camera.cameraControl.setZoomRatio(profile.cameraXZoomRatio(clamped))
        _state.update {
            it.copy(
                currentRawZoom = clamped,
                currentDisplayZoom = display,
            )
        }
    }

    // MARK: - Countdown & Helpers

    private fun startCountdownLoop(
        tracker: RecordingCountdownTracker,
        onWarningTick: ((Long) -> Unit)?,
    ) {
        recordingCountdownJob?.cancel()
        recordingCountdownJob = controllerScope.launch {
            while (isActive && activeRecording != null) {
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedMs = tracker.elapsedMs(nowMs)
                val crossedTicks = tracker.consumeWarningTicks(elapsedMs)
                for (threshold in crossedTicks) {
                    haptics?.play(HapticCue.RECORDING_ENDING)
                    onWarningTick?.invoke(threshold)
                }

                if (tracker.isExpired(nowMs)) {
                    stopRecording()
                    break
                }
                delay(tracker.nextTickDelayMs(elapsedMs) ?: break)
            }
        }
    }

    private fun configureMusicSyncSafeAudioRoute() {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // Keep MODE_NORMAL so Spotify/YouTube Music continue playing at full speaker/A2DP fidelity
        // without ducking or forcing low-bandwidth voice-call SCO routing.
        if (audioManager.mode != AudioManager.MODE_NORMAL) {
            runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
        }
    }

    private suspend fun ensureCameraProvider(): ProcessCameraProvider {
        if (isReleased) {
            throw IllegalStateException("Camera controller has been released.")
        }
        cameraProvider?.let { return it }
        val resolved = ProcessCameraProvider.getInstance(appContext).awaitSharedProvider(mainExecutor)
        if (isReleased) {
            throw IllegalStateException("Camera controller has been released.")
        }
        cameraProvider = resolved
        return resolved
    }

    private fun resolveAvailableFacing(
        provider: ProcessCameraProvider,
        preferred: CameraFacing,
    ): CameraFacing = resolveAvailableCameraFacing(preferred) { hasCamera(provider, it) }

    private fun hasCamera(provider: ProcessCameraProvider, facing: CameraFacing): Boolean =
        runCatching { provider.hasCamera(facing.toCameraSelector()) }.getOrDefault(false)

    private suspend fun awaitFirstPreviewFrame(
        previewView: PreviewView,
        timeoutMs: Long,
    ) {
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                val streamState = previewView.previewStreamState
                if (streamState.value == PreviewView.StreamState.STREAMING) {
                    // Observe transition through IDLE -> STREAMING if flip hasn't triggered IDLE yet,
                    // bounded cleanly by timeoutMs.
                    val deferred = CompletableDeferred<Unit>()
                    var sawIdle = false
                    val observer = Observer<PreviewView.StreamState> { state ->
                        if (state == PreviewView.StreamState.IDLE) {
                            sawIdle = true
                        } else if (sawIdle && state == PreviewView.StreamState.STREAMING) {
                            deferred.complete(Unit)
                        }
                    }
                    streamState.observeForever(observer)
                    try {
                        deferred.await()
                    } finally {
                        streamState.removeObserver(observer)
                    }
                } else {
                    val deferred = CompletableDeferred<Unit>()
                    val observer = Observer<PreviewView.StreamState> { state ->
                        if (state == PreviewView.StreamState.STREAMING) {
                            deferred.complete(Unit)
                        }
                    }
                    streamState.observeForever(observer)
                    try {
                        deferred.await()
                    } finally {
                        streamState.removeObserver(observer)
                    }
                }
            }
        }
    }

    companion object {
        const val FIRST_FRAME_GATE_TIMEOUT_MS: Long = 300L
        const val RELEASE_DRAIN_TIMEOUT_MS: Long = 2_000L
        private val focalLengthsByCameraId = ConcurrentHashMap<String, List<Float>>()

        internal fun cachedFocalLengthsForTest(logicalId: String): List<Float>? =
            focalLengthsByCameraId[logicalId]

        internal fun clearFocalLengthCacheForTest() {
            focalLengthsByCameraId.clear()
        }

        internal fun cacheDiscoveredFocalLengths(
            logicalId: String,
            discovered: List<Float>?,
        ): List<Float>? {
            if (discovered.isNullOrEmpty()) return null
            focalLengthsByCameraId[logicalId] = discovered
            return discovered
        }
    }
}

/**
 * Resolves 35mm-equivalent physical lens focal lengths (or single-sensor logical focal lengths).
 * Returns `null` on any Camera2/Binder exception or empty result so transient IPC errors are
 * never negative-cached for the lifetime of the process.
 */
internal fun resolvePhysicalFocalLengthsOrNull(
    getLogicalPhysicalIds: () -> Set<String>,
    getPhysicalLens: (String) -> PhysicalLensCharacteristics?,
    getLogicalFocalLengths: () -> FloatArray?,
): List<Float>? = try {
    val discovered = mutableListOf<Float>()
    val physicalIds = getLogicalPhysicalIds()
    if (physicalIds.isNotEmpty()) {
        val lenses = physicalIds.mapNotNull { physicalId ->
            getPhysicalLens(physicalId)
        }
        discovered.addAll(equivalentFocalLengthsMm(lenses))
    }
    if (discovered.isEmpty()) {
        val logicalFocals = getLogicalFocalLengths()
        if (logicalFocals != null) {
            discovered.addAll(logicalFocals.filter { it.isFinite() && it > 0f })
        }
    }
    discovered.takeIf { it.isNotEmpty() }
} catch (_: Throwable) {
    null
}

// A preview can leave composition during onboarding. Cancel only that waiter, since
// CameraX shares initialization with the preview that replaces it.
internal suspend fun <T> ListenableFuture<T>.awaitSharedProvider(executor: Executor): T =
    suspendCancellableCoroutine { continuation ->
        addListener(
            {
                if (!continuation.isActive) return@addListener
                try {
                    continuation.resume(get())
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    continuation.resumeWithException(cause)
                }
            },
            executor,
        )
    }
