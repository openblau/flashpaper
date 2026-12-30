package com.joeblau.flashpaper.feature.camera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.joeblau.flashpaper.core.design.findActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.joeblau.flashpaper.core.camera.CameraZoomCommand
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.camera.MediaOverlayCompositor
import com.joeblau.flashpaper.core.camera.VideoCaptureController
import com.joeblau.flashpaper.core.camera.VideoRecordingResult
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.CameraSensorControlState
import com.joeblau.flashpaper.core.editor.DEFAULT_DRAWING_REFERENCE_WIDTH_DP
import com.joeblau.flashpaper.core.editor.DrawingState
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.MAX_EDITOR_BITMAP_DIMENSION_PX
import com.joeblau.flashpaper.core.editor.captureCanvasHeightPx
import com.joeblau.flashpaper.core.editor.renderDrawingToBitmap
import com.joeblau.flashpaper.core.editor.renderTextToBitmap
import com.joeblau.flashpaper.core.editor.renderWatermarkToBitmap
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.senderDisplayName
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.CaptureSensorSnapshot
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PendingSend
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.ReachabilityMonitor
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.SendMediaOutcome
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.music.MusicPanelUiState
import com.joeblau.flashpaper.core.music.MusicProviderCoordinator
import com.joeblau.flashpaper.core.sensors.CaptureSensorCoordinator
import com.joeblau.flashpaper.core.sensors.CaptureSensorsResult
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferences
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.LocationSensor
import com.joeblau.flashpaper.core.sensors.MotionSensor
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

internal fun cameraOutboxFileName(
    prefix: String,
    extension: String,
    epochMs: Long,
    uniqueId: String = UUID.randomUUID().toString(),
): String {
    val seconds = epochMs.coerceAtLeast(0L).toDouble() / 1000.0
    val timestamp = String.format(Locale.US, "%017.6f", seconds)
    return "$timestamp-${prefix}_$uniqueId.$extension"
}

// -----------------------------------------------------------------------------
// 3-Second Cancel Send State Machine (1:1 Apple CameraViewController.swift)
// -----------------------------------------------------------------------------

/**
 * Monotonic 3-second cancel window mirroring `CancelSendWindow` in `CameraViewController.swift`.
 */
@Immutable
data class CancelSendWindow(
    val sendId: String,
    val startedAtMs: Long,
    val deadlineMs: Long,
    val durationMs: Long = Constants.CANCEL_SEND_DURATION_MS,
) {
    fun fractionRemaining(atMs: Long): Float {
        if (durationMs <= 0L) return 0f
        return ((deadlineMs - atMs).toDouble() / durationMs.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    fun remainingMs(atMs: Long): Long = (deadlineMs - atMs).coerceAtLeast(0L)

    fun isExpired(atMs: Long): Boolean = atMs >= deadlineMs

    companion object {
        fun start(
            sendId: String,
            nowMs: Long,
            durationMs: Long = Constants.CANCEL_SEND_DURATION_MS,
        ): CancelSendWindow = CancelSendWindow(
            sendId = sendId,
            startedAtMs = nowMs,
            deadlineMs = nowMs + durationMs,
            durationMs = durationMs,
        )
    }
}

/**
 * Per-send multi-capture state machine mirroring `PendingSendStateMachine<Payload>` in
 * `CameraViewController.swift:30-84`.
 *
 * Invariants:
 * - Each capture keeps its own independent 3-second deadline; capturing again never dispatches
 *   or prematurely cancels an earlier capture.
 * - Ready payloads are held until their 3-second countdown expires (never uploaded early).
 * - If preparation finishes after the 3-second deadline, the send enters `Preparing`
 *   (`isSending == true`) and transitions immediately to `Uploading` once ready.
 * - Cancelling a send during `Countdown` returns ONLY that send's unsent payload for cleanup.
 */
class PendingSendStateMachine<Payload> {
    private sealed interface Stage<out Payload> {
        data class Countdown<Payload>(val window: CancelSendWindow, val payload: Payload?) : Stage<Payload>
        data object Preparing : Stage<Nothing>
        data object Uploading : Stage<Nothing>
    }

    private val sends = LinkedHashMap<String, Stage<Payload>>()

    val latestWindow: CancelSendWindow?
        get() = sends.values
            .mapNotNull { stage -> (stage as? Stage.Countdown)?.window }
            .maxByOrNull { it.deadlineMs }

    val isSending: Boolean
        get() = sends.values.any { stage -> stage !is Stage.Countdown }

    val activeCount: Int
        get() = sends.size

    fun contains(sendId: String): Boolean = sends.containsKey(sendId)

    fun begin(window: CancelSendWindow) {
        sends[window.sendId] = Stage.Countdown(window = window, payload = null)
    }

    fun markPayloadReady(payload: Payload, sendId: String): Payload? {
        return when (val current = sends[sendId]) {
            is Stage.Countdown -> {
                sends[sendId] = Stage.Countdown(window = current.window, payload = payload)
                null
            }
            Stage.Preparing -> {
                sends[sendId] = Stage.Uploading
                payload
            }
            Stage.Uploading, null -> null
        }
    }

    fun markCountdownElapsed(sendId: String): Payload? {
        val current = sends[sendId] as? Stage.Countdown ?: return null
        val ready = current.payload
        sends[sendId] = if (ready == null) Stage.Preparing else Stage.Uploading
        return ready
    }

    /**
     * Removes [sendId] and returns its unsent payload ONLY if it was still in [Stage.Countdown]
     * so cancellation cleans up temporary files strictly for this capture.
     */
    fun finish(sendId: String): Payload? {
        val removed = sends.remove(sendId)
        return (removed as? Stage.Countdown)?.payload
    }

    fun allCountdownWindows(): List<CancelSendWindow> =
        sends.values.mapNotNull { (it as? Stage.Countdown)?.window }
}

/**
 * Prepared outgoing media payload awaiting countdown completion and upload dispatch.
 */
data class PreparedSendPayload(
    val sendId: String,
    val group: FlashGroup,
    val mediaType: CaptureMediaType,
    val preparedFile: File,
    val metadata: PlaybackMetadata,
    val cleanupFiles: List<File> = listOf(preparedFile),
)

@Immutable
data class CancelSendUiState(
    val latestWindow: CancelSendWindow? = null,
    val isSending: Boolean = false,
    val pendingSends: List<PendingSend> = emptyList(),
)

/**
 * Coroutine-backed controller managing concurrent 3-second cancel-send timers and upload dispatch.
 */
class CancelSendController(
    private val scope: CoroutineScope,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val cancelDurationMs: Long = Constants.CANCEL_SEND_DURATION_MS,
    private val onDispatchSend: suspend (PreparedSendPayload) -> Unit,
    private val onCleanupPayload: (PreparedSendPayload) -> Unit = { payload ->
        payload.cleanupFiles.forEach { file -> runCatching { if (file.exists()) file.delete() } }
    },
    private val onSendFinished: (sendId: String) -> Unit = {},
) {
    private val lock = Any()
    private val machine = PendingSendStateMachine<PreparedSendPayload>()
    private val countdownJobs = HashMap<String, Job>()
    private val preparationJobs = HashMap<String, Job>()
    private val pendingMeta = LinkedHashMap<String, PendingSend>()

    private val _state = MutableStateFlow(CancelSendUiState())
    val state: StateFlow<CancelSendUiState> = _state.asStateFlow()

    fun isPending(sendId: String): Boolean = synchronized(lock) { machine.contains(sendId) }

    fun attachPreparationJob(sendId: String, job: Job) {
        val shouldCancel: Boolean
        val previousJob: Job?
        synchronized(lock) {
            if (!machine.contains(sendId)) {
                shouldCancel = true
                previousJob = null
            } else {
                shouldCancel = false
                previousJob = preparationJobs.put(sendId, job)
            }
        }
        previousJob?.cancel()
        if (shouldCancel) {
            job.cancel()
            return
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (preparationJobs[sendId] === job) {
                    preparationJobs.remove(sendId)
                }
            }
        }
    }

    fun beginCountdown(
        sendId: String,
        group: FlashGroup,
        mediaType: CaptureMediaType,
        localFilePath: String,
    ): CancelSendWindow {
        val now = monotonicClockMs()
        val window = CancelSendWindow.start(sendId = sendId, nowMs = now, durationMs = cancelDurationMs)
        synchronized(lock) {
            machine.begin(window)
            pendingMeta[sendId] = PendingSend(
                id = sendId,
                group = group,
                mediaType = mediaType,
                localFilePath = localFilePath,
                remainingMs = cancelDurationMs,
                totalMs = cancelDurationMs,
            )
            countdownJobs[sendId]?.cancel()
            countdownJobs[sendId] = scope.launch {
                try {
                    delay(cancelDurationMs)
                } catch (_: CancellationException) {
                    return@launch
                }
                val readyToDispatch = synchronized(lock) {
                    countdownJobs.remove(sendId)
                    if (!machine.contains(sendId)) {
                        null
                    } else {
                        val ready = machine.markCountdownElapsed(sendId)
                        publishLocked()
                        ready
                    }
                }
                if (readyToDispatch != null) {
                    launchUpload(readyToDispatch)
                }
            }
            publishLocked()
        }
        return window
    }

    fun markPayloadReady(payload: PreparedSendPayload) {
        val readyNow: PreparedSendPayload?
        val wasAlreadyCancelled: Boolean
        synchronized(lock) {
            if (!machine.contains(payload.sendId)) {
                readyNow = null
                wasAlreadyCancelled = true
            } else {
                wasAlreadyCancelled = false
                readyNow = machine.markPayloadReady(payload, payload.sendId)
                pendingMeta[payload.sendId]?.let { existing ->
                    pendingMeta[payload.sendId] = existing.copy(localFilePath = payload.preparedFile.absolutePath)
                }
                publishLocked()
            }
        }
        if (wasAlreadyCancelled) {
            onCleanupPayload(payload)
            return
        }
        if (readyNow != null) {
            launchUpload(readyNow)
        }
    }

    /**
     * Cancels the most recently started pending send whose 3-second window has not expired.
     * Returns the cancelled `sendId`, or `null` if no cancellable send is active.
     */
    fun cancelLatest(): String? {
        val now = monotonicClockMs()
        val cancelledId: String?
        val unsentPayload: PreparedSendPayload?
        val prepJob: Job?
        synchronized(lock) {
            val latest = machine.latestWindow
            if (latest == null || latest.isExpired(now)) {
                return null
            }
            cancelledId = latest.sendId
            countdownJobs.remove(cancelledId)?.cancel()
            prepJob = preparationJobs.remove(cancelledId)
            pendingMeta.remove(cancelledId)
            unsentPayload = machine.finish(cancelledId)
            publishLocked()
        }
        prepJob?.cancel()
        if (unsentPayload != null) {
            onCleanupPayload(unsentPayload)
        }
        if (cancelledId != null) {
            onSendFinished(cancelledId)
        }
        return cancelledId
    }

    /**
     * Aborts and removes a specific send (e.g. capture or encoding failure).
     * Returns `true` iff [sendId] was still pending when failed.
     */
    fun failSend(sendId: String): Boolean {
        val wasPending: Boolean
        val unsentPayload: PreparedSendPayload?
        val prepJob: Job?
        synchronized(lock) {
            wasPending = machine.contains(sendId)
            countdownJobs.remove(sendId)?.cancel()
            prepJob = preparationJobs.remove(sendId)
            pendingMeta.remove(sendId)
            unsentPayload = machine.finish(sendId)
            publishLocked()
        }
        prepJob?.cancel()
        if (unsentPayload != null) {
            onCleanupPayload(unsentPayload)
        }
        if (wasPending) {
            onSendFinished(sendId)
        }
        return wasPending
    }

    fun cancelAll() {
        val unsentPayloads = mutableListOf<PreparedSendPayload>()
        val prepJobs: List<Job>
        synchronized(lock) {
            countdownJobs.values.forEach { it.cancel() }
            countdownJobs.clear()
            prepJobs = preparationJobs.values.toList()
            preparationJobs.clear()
            val ids = pendingMeta.keys.toList()
            pendingMeta.clear()
            for (id in ids) {
                machine.finish(id)?.let { unsentPayloads.add(it) }
            }
            publishLocked()
        }
        prepJobs.forEach { it.cancel() }
        unsentPayloads.forEach(onCleanupPayload)
    }

    private fun launchUpload(payload: PreparedSendPayload) {
        scope.launch {
            try {
                onDispatchSend(payload)
            } finally {
                synchronized(lock) {
                    countdownJobs.remove(payload.sendId)?.cancel()
                    preparationJobs.remove(payload.sendId)
                    pendingMeta.remove(payload.sendId)
                    machine.finish(payload.sendId)
                    publishLocked()
                }
                onCleanupPayload(payload)
                onSendFinished(payload.sendId)
            }
        }
    }

    private fun publishLocked() {
        val now = monotonicClockMs()
        val activePending = machine.allCountdownWindows().mapNotNull { window ->
            pendingMeta[window.sendId]?.copy(remainingMs = window.remainingMs(now))
        }
        _state.value = CancelSendUiState(
            latestWindow = machine.latestWindow,
            isSending = machine.isSending,
            pendingSends = activePending,
        )
    }
}

// -----------------------------------------------------------------------------
// Platform Media, Auto-Save & Sensor Access Contracts
// -----------------------------------------------------------------------------

class CaptureMediaProcessingLimiter(maxConcurrent: Int = 1) {
    private val semaphore = Semaphore(maxConcurrent)

    init {
        require(maxConcurrent > 0)
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        semaphore.acquire()
        return try {
            block()
        } finally {
            semaphore.release()
        }
    }
}

interface CaptureMediaProcessor {
    suspend fun decodePhotoThumbnail(file: File, reduceMotion: Boolean): Bitmap?
    suspend fun decodeVideoThumbnail(file: File, durationMs: Long, reduceMotion: Boolean): Bitmap?
    suspend fun renderWatermarkBitmap(
        editState: CameraEditState,
        previewWidthPx: Int,
        previewHeightPx: Int,
        referenceWidthDp: Float,
    ): Bitmap?

    suspend fun preparePhotoForSend(
        rawPhotoFile: File,
        outputFile: File,
        editState: CameraEditState,
        hasWatermark: Boolean,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        metadata: PlaybackMetadata,
    ): Result<File>

    suspend fun prepareVideoForSend(
        rawVideoFile: File,
        outputFile: File,
        editState: CameraEditState,
        hasWatermark: Boolean,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        metadata: PlaybackMetadata,
        musicTrack: MusicTrack?,
        soundtrack: VideoSoundtrack? = null,
    ): Result<File>
}

class AndroidCaptureMediaProcessor(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CaptureMediaProcessor {
    private val appContext: Context = context.applicationContext

    override suspend fun decodePhotoThumbnail(file: File, reduceMotion: Boolean): Bitmap? {
        if (reduceMotion) return null
        return CaptureStillDecoder.decodePhotoThumbnail(file)
    }

    override suspend fun decodeVideoThumbnail(
        file: File,
        durationMs: Long,
        reduceMotion: Boolean,
    ): Bitmap? {
        if (reduceMotion) return null
        return CaptureStillDecoder.decodeVideoLastFrameThumbnail(file, durationMs = durationMs)
    }

    override suspend fun renderWatermarkBitmap(
        editState: CameraEditState,
        previewWidthPx: Int,
        previewHeightPx: Int,
        referenceWidthDp: Float,
    ): Bitmap? = withContext(ioDispatcher) {
        if (!editState.hasWatermark || previewWidthPx <= 0 || previewHeightPx <= 0) {
            return@withContext null
        }
        renderWatermarkToBitmap(
            editState = editState,
            widthPx = previewWidthPx,
            heightPx = previewHeightPx,
            referenceWidthDp = referenceWidthDp,
        )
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
    ): Result<File> = withContext(ioDispatcher) {
        try {
            val (safeWidth, safeHeight) = CameraViewModel.computeOffscreenWatermarkSize(previewWidthPx, previewHeightPx)
            val canvasHeight = captureCanvasHeightPx(safeWidth, safeHeight).coerceAtMost(MAX_EDITOR_BITMAP_DIMENSION_PX)
            val refWidthDp = if (previewWidthDp.isFinite() && previewWidthDp > 0f) {
                previewWidthDp
            } else {
                DEFAULT_DRAWING_REFERENCE_WIDTH_DP
            }

            val drawingBitmap = if (hasWatermark && !editState.drawing.isEmpty) {
                renderDrawingToBitmap(editState.drawing, safeWidth, safeHeight, refWidthDp, canvasHeight)
                    ?: error("Unable to allocate the drawing overlay.")
            } else {
                null
            }
            val textBitmap = if (hasWatermark && editState.text.hasText) {
                renderTextToBitmap(editState.text, safeWidth, safeHeight, refWidthDp, canvasHeight)
                    ?: error("Unable to allocate the caption overlay.")
            } else {
                null
            }

            try {
                val composited = MediaOverlayCompositor.compositePhotoFile(
                    inputFile = rawPhotoFile,
                    outputFile = outputFile,
                    drawingBitmap = drawingBitmap,
                    textBitmap = textBitmap,
                ).getOrThrow()

                // Embed EXIF / GPS / Flashpaper JSON AFTER compositing so JPEG encoding cannot strip it.
                // Photos strictly omit music metadata (Apple parity).
                FlashpaperMetadataCodec.writePhotoMetadata(
                    jpegFile = composited,
                    metadata = FlashpaperMetadataCodec.stripPhotoMusicMetadata(metadata),
                )
                Result.success(composited)
            } finally {
                drawingBitmap?.recycle()
                textBitmap?.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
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
    ): Result<File> = withContext(ioDispatcher) {
        try {
            val (safeWidth, safeHeight) = CameraViewModel.computeOffscreenWatermarkSize(previewWidthPx, previewHeightPx)
            val canvasHeight = captureCanvasHeightPx(safeWidth, safeHeight).coerceAtMost(MAX_EDITOR_BITMAP_DIMENSION_PX)
            val refWidthDp = if (previewWidthDp.isFinite() && previewWidthDp > 0f) {
                previewWidthDp
            } else {
                DEFAULT_DRAWING_REFERENCE_WIDTH_DP
            }

            val drawingBitmap = if (hasWatermark && !editState.drawing.isEmpty) {
                renderDrawingToBitmap(editState.drawing, safeWidth, safeHeight, refWidthDp, canvasHeight)
                    ?: error("Unable to allocate the drawing overlay.")
            } else {
                null
            }
            val textBitmap = if (hasWatermark && editState.text.hasText) {
                renderTextToBitmap(editState.text, safeWidth, safeHeight, refWidthDp, canvasHeight)
                    ?: error("Unable to allocate the caption overlay.")
            } else {
                null
            }

            try {
                val composited = MediaOverlayCompositor.compositeVideoFile(
                    context = appContext,
                    inputVideoFile = rawVideoFile,
                    outputVideoFile = outputFile,
                    drawingBitmap = drawingBitmap,
                    textBitmap = textBitmap,
                    musicTrack = musicTrack,
                    soundtrack = soundtrack,
                ).getOrThrow()

                // Embed Flashpaper MP4 UUID metadata atom AFTER optional GPU Media3 export.
                FlashpaperMetadataCodec.writeVideoMetadata(
                    mp4File = composited,
                    metadata = metadata,
                )
                Result.success(composited)
            } finally {
                drawingBitmap?.recycle()
                textBitmap?.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }
}

internal fun <T> publishMediaStoreAfterWrite(
    insert: () -> T?,
    write: (T) -> Unit,
    publish: (T) -> Unit,
    cleanup: (T) -> Unit,
) {
    val item = insert() ?: throw IOException("MediaStore rejected the pending item.")
    try {
        write(item)
        publish(item)
    } catch (error: Throwable) {
        runCatching { cleanup(item) }
        throw error
    }
}

interface CaptureAutoSaver {
    suspend fun autoSave(file: File, mediaType: CaptureMediaType): Result<Unit>
}

class AndroidCaptureAutoSaver(
    context: Context,
    private val savedTapRepository: SavedTapRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CaptureAutoSaver {
    private val appContext: Context = context.applicationContext

    override suspend fun autoSave(file: File, mediaType: CaptureMediaType): Result<Unit> =
        withContext(ioDispatcher) {
            runCatching {
                savedTapRepository?.save(file)?.getOrThrow()
                saveToMediaStore(file, mediaType)
            }
        }

    private fun saveToMediaStore(file: File, mediaType: CaptureMediaType) {
        if (!file.isFile) throw IOException("Autosave source is unavailable.")
        val resolver = appContext.contentResolver
        val isPhoto = mediaType == CaptureMediaType.PHOTO
        val mimeType = if (isPhoto) "image/jpeg" else "video/mp4"
        val ext = if (isPhoto) "jpg" else "mp4"
        val displayName = "Flashpaper_${System.currentTimeMillis()}.$ext"
        val collection = if (isPhoto) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativeDir = if (isPhoto) {
            "${Environment.DIRECTORY_PICTURES}/Flashpaper"
        } else {
            "${Environment.DIRECTORY_MOVIES}/Flashpaper"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        publishMediaStoreAfterWrite(
            insert = { resolver.insert(collection, values) },
            write = { uri ->
                val output = resolver.openOutputStream(uri)
                    ?: throw IOException("Could not open MediaStore output stream.")
                output.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                    out.flush()
                }
            },
            publish = { uri ->
                val commit = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                check(resolver.update(uri, commit, null, null) > 0) {
                    "Could not publish MediaStore item."
                }
            },
            cleanup = { uri -> resolver.delete(uri, null, null) },
        )
    }
}

interface SensorAccessProvider {
    fun accessFor(setting: SensorSetting): SensorAccess
    fun isMotionHardwareAvailable(): Boolean
}

internal fun accessWithoutGrantedPermission(
    hasRequestedBefore: Boolean,
    showRationale: Boolean = false,
): SensorAccess =
    if (hasRequestedBefore && !showRationale) SensorAccess.DENIED else SensorAccess.NOT_DETERMINED

class AndroidSensorAccessProvider(
    context: Context,
    private val motionSensor: MotionSensor? = null,
    private val locationSensor: LocationSensor? = null,
    private val hasRequestedBefore: (SensorSetting) -> Boolean = { false },
    private val activityProvider: () -> Activity? = { context.findActivity() },
) : SensorAccessProvider {
    private val appContext: Context = context.applicationContext

    override fun isMotionHardwareAvailable(): Boolean = motionSensor?.isAvailable ?: true

    override fun accessFor(setting: SensorSetting): SensorAccess = when (setting) {
        SensorSetting.LOCK -> SensorAccess.AUTHORIZED
        SensorSetting.LOCATION, SensorSetting.WEATHER -> {
            val granted = locationSensor?.hasLocationPermission ?: (
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ) == PackageManager.PERMISSION_GRANTED
                )
            if (granted) {
                SensorAccess.AUTHORIZED
            } else {
                val showRationale = activityProvider()?.let { activity ->
                    runCatching {
                        ActivityCompat.shouldShowRequestPermissionRationale(
                            activity,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                        ) || ActivityCompat.shouldShowRequestPermissionRationale(
                            activity,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        )
                    }.getOrDefault(false)
                } ?: false
                accessWithoutGrantedPermission(
                    hasRequestedBefore = hasRequestedBefore(setting),
                    showRationale = showRationale,
                )
            }
        }
        SensorSetting.MOTION -> {
            if (!isMotionHardwareAvailable()) {
                SensorAccess.UNAVAILABLE
            } else {
                val granted = motionSensor?.hasPermission ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContextCompat.checkSelfPermission(
                        appContext,
                        Manifest.permission.ACTIVITY_RECOGNITION,
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                if (granted) {
                    SensorAccess.AUTHORIZED
                } else {
                    val showRationale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        activityProvider()?.let { activity ->
                            runCatching {
                                ActivityCompat.shouldShowRequestPermissionRationale(
                                    activity,
                                    Manifest.permission.ACTIVITY_RECOGNITION,
                                )
                            }.getOrDefault(false)
                        } ?: false
                    } else {
                        false
                    }
                    accessWithoutGrantedPermission(
                        hasRequestedBefore = hasRequestedBefore(setting),
                        showRationale = showRationale,
                    )
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Camera UI State, Top Nav Mode, Consent Prompt & Transient Effects
// -----------------------------------------------------------------------------

enum class TopLeftNavMode {
    MENU,
    CLEAR,
    NONE,
}

@Immutable
data class CameraStatusToastState(
    val id: String,
    val message: String,
)

@Immutable
data class PendingSensorConsent(
    val setting: SensorSetting,
    val targetGroup: FlashGroup,
    val prompt: SensorSharingPrompt,
    val access: SensorAccess,
)

sealed interface CameraTransientEffect {
    data object ScreenFlash : CameraTransientEffect
    data class RequestSensorPermission(val setting: SensorSetting) : CameraTransientEffect
    data object OpenAppSettings : CameraTransientEffect
}

@Immutable
sealed interface CameraInteractionMode {
    data object Idle : CameraInteractionMode
    data class Recording(val groupId: String) : CameraInteractionMode
    data class Editing(val tool: CameraEditorTool) : CameraInteractionMode
    data object SensorsSheet : CameraInteractionMode
}

@Immutable
data class CameraUiState(
    val groups: List<FlashGroup> = emptyList(),
    val groupPages: List<List<FlashGroup>> = emptyList(),
    val currentPage: Int = 0,
    val editState: CameraEditState = CameraEditState(),
    val sensorPreferences: GroupCapturePreferences = GroupCapturePreferences(),
    val motionControl: CameraSensorControlState = CameraSensorControlState(setting = SensorSetting.MOTION),
    val weatherControl: CameraSensorControlState = CameraSensorControlState(setting = SensorSetting.WEATHER),
    val locationControl: CameraSensorControlState = CameraSensorControlState(setting = SensorSetting.LOCATION),
    val pendingSensorConsent: PendingSensorConsent? = null,
    val topLeftNavMode: TopLeftNavMode = TopLeftNavMode.MENU,
    val cancelSendWindow: CancelSendWindow? = null,
    val isUploading: Boolean = false,
    val pendingSends: List<PendingSend> = emptyList(),
    val activeFlight: CaptureFlightEvent? = null,
    val unreadCount: Int = 0,
    val isDownloadingMedia: Boolean = false,
    val isOnline: Boolean = true,
    val isRecordingVideo: Boolean = false,
    val recordingGroupId: String? = null,
    val interactionMode: CameraInteractionMode = CameraInteractionMode.Idle,
    val statusToast: CameraStatusToastState? = null,
    val musicUiState: MusicPanelUiState = MusicPanelUiState(),
    val soundtrack: VideoSoundtrack? = null,
) {
    val showSensorsSheet: Boolean
        get() = interactionMode == CameraInteractionMode.SensorsSheet && !isRecordingVideo && !editState.isEditing
}

// -----------------------------------------------------------------------------
// CameraViewModel
// -----------------------------------------------------------------------------

/**
 * Primary Camera ViewModel orchestrating:
 * - Paginated 4×2 recipient groups with per-account local ordering (`GroupPages`)
 * - Per-group local sensor toggles (Motion, Weather, Location) + first-time explicit consent prompts
 * - Single-capture text and drawing edits (`CameraEditState`)
 * - Unified editor tool switching (Text, Music Sync, Draw) & top-left Menu/Clear nav mode
 * - Photo & Video capture orchestration with shutter-time state freezing, watermark/metadata compositing,
 *   music preview auto-pause, MediaStore/SavedTaps auto-save, and `CaptureFlight` launch/cancellation
 * - Concurrent 3-second `CancelSendController` countdown state machine & upload progress
 * - 15-second foreground inbox sync loop & unread taps badge
 */
class CameraViewModel(
    private val groupRepository: GroupRepository,
    private val messageRepository: MessageRepository,
    private val userRepository: UserRepository,
    private val appPreferencesRepository: AppPreferencesRepository,
    private val savedTapRepository: SavedTapRepository? = null,
    private val reachabilityMonitor: ReachabilityMonitor? = null,
    private val haptics: HapticsEngine? = null,
    private val sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    private val sensorCoordinator: CaptureSensorCoordinator? = null,
    private val motionSensor: MotionSensor? = null,
    private val locationSensor: LocationSensor? = null,
    private val musicCoordinator: MusicProviderCoordinator? = null,
    private val sensorAccessProvider: SensorAccessProvider = AlwaysAuthorizedSensorAccessProvider,
    private val mediaProcessor: CaptureMediaProcessor = PassThroughCaptureMediaProcessor,
    private val mediaProcessingLimiter: CaptureMediaProcessingLimiter = CaptureMediaProcessingLimiter(),
    private val autoSaver: CaptureAutoSaver? = null,
    private val tempDirectory: File = File(System.getProperty("java.io.tmpdir") ?: ".", "flashpaper_outbox"),
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val epochClockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cancelDurationMs: Long = Constants.CANCEL_SEND_DURATION_MS,
    private val initialAccountUid: String? = null,
    private val onAcquireSoundtrackLease: (Uri) -> Unit = VideoSoundtrack::acquireExportUse,
    private val onReleaseSoundtrackLease: (Uri) -> Unit = {},
) : ViewModel() {

    private sealed interface RecordingPhase {
        data object PreparingOutbox : RecordingPhase
        data class Capturing(val controller: VideoCaptureController) : RecordingPhase
    }

    private data class ActiveRecordingSession(
        val sendId: String,
        val group: FlashGroup,
        val frozenEditState: CameraEditState,
        val hasWatermark: Boolean,
        val metadata: PlaybackMetadata,
        val musicTrack: MusicTrack?,
        val soundtrack: VideoSoundtrack?,
        val rawFile: File,
        val previewWidthPx: Int,
        val previewHeightPx: Int,
        val previewWidthDp: Float,
        val reduceMotion: Boolean,
        var phase: RecordingPhase = RecordingPhase.PreparingOutbox,
        var didFinishUiTransition: Boolean = false,
        var didHandleFailure: Boolean = false,
        var holdsSoundtrackLease: Boolean = false,
    ) {
        val hasStartedCapture: Boolean
            get() = phase is RecordingPhase.Capturing

        val cameraController: VideoCaptureController?
            get() = (phase as? RecordingPhase.Capturing)?.controller
    }

    private enum class PendingSensorPromptKind {
        RUNTIME_PERMISSION,
        APP_SETTINGS,
    }

    private data class PendingSensorEnable(
        val accountUid: String,
        val groupId: String,
        val setting: SensorSetting,
        val kind: PendingSensorPromptKind,
        var didPauseForHandoff: Boolean = false,
    )

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val _effects = Channel<CameraTransientEffect>(Channel.UNLIMITED)
    val effects: Flow<CameraTransientEffect> = _effects.receiveAsFlow()

    private val cancelSendController: CancelSendController = CancelSendController(
        scope = viewModelScope,
        monotonicClockMs = monotonicClockMs,
        cancelDurationMs = cancelDurationMs,
        onDispatchSend = { payload -> dispatchPreparedSend(payload) },
        onCleanupPayload = { payload -> cleanupFiles(payload.cleanupFiles) },
        onSendFinished = { sendId -> cancelActiveFlight(sendId) },
    )

    private var activeFlightSendId: String? = null
    private val flightEvents = mutableMapOf<String, CaptureFlightEvent>()
    private val renderingFlightIds = mutableSetOf<String>()
    private var activeRecording: ActiveRecordingSession? = null
    private var isCameraForeground: Boolean = false
    private var isActivelyDrawingStroke: Boolean = false
    private var inboxSyncJob: Job? = null
    private var toastDismissJob: Job? = null
    private var sensorPrefsJob: Job? = null
    private var sensorSyncJob: Job? = null
    private var localSensorPrefs: GroupCapturePreferences = GroupCapturePreferences()
    private var observedSensorAccountUid: String? = null
    private var sensorPreferencesRevision = 0L
    private var pendingSensorWrites = 0
    // #101 C0529: counts finished group-setting writes so a coordinator read that overlapped one
    // is recognised as possibly stale, and remembers to resync once in-flight writes finish.
    private var sensorWriteEpoch = 0L
    private var sensorSyncDeferred = false
    private val sensorWriteMutex = Mutex()
    private var pendingSensorEnable: PendingSensorEnable? = null
    @Volatile
    private var outboxDirectoryReady: Boolean = false

    init {
        viewModelScope.launch(ioDispatcher) {
            runCatching { ensureOutboxDirectorySync() }
        }
        observeGroups()
        observeInboxAndReachability()
        observeCancelSendState()
        observeGlobalPausesAndAccount()
        observeMusicCoordinator()
    }

    // MARK: - Lifecycle & Foreground Inbox Sync

    fun onCameraForegroundChanged(isForeground: Boolean) {
        if (isCameraForeground == isForeground) return
        isCameraForeground = isForeground
        if (isForeground) {
            syncSensorMonitoring(isForeground = true)
            startForegroundInboxSync()
        } else {
            cancelActiveFlight()
            dismissSensorsSheet(clearPendingPermission = false)
            pendingSensorEnable?.let { pending ->
                if (pending.didPauseForHandoff) {
                    pendingSensorEnable = null
                } else {
                    pending.didPauseForHandoff = true
                }
            }
            activeRecording?.takeIf { !it.hasStartedCapture }?.let(::abortRecordingBeforeStart)
            inboxSyncJob?.cancel()
            inboxSyncJob = null
            sensorSyncJob?.cancel()
            sensorSyncJob = null
            sensorCoordinator?.onCameraBackgrounded() ?: motionSensor?.stop()
        }
    }

    fun clearPendingSensorEnable() {
        pendingSensorEnable = null
    }

    fun onPermissionResultChanged() {
        locationSensor?.onPermissionStateChanged()
        enablePendingSensorIfAuthorized()
        refreshSensorControls()
        if (isCameraForeground) {
            syncSensorMonitoring(isForeground = true)
        }
    }

    fun refreshInboxNow() {
        viewModelScope.launch {
            val online = reachabilityMonitor?.isOnline?.value ?: true
            if (online) {
                messageRepository.syncInbox()
            }
        }
    }

    // MARK: - Top Chrome & Editor Actions

    fun onMenuTapped(): Boolean {
        haptics?.play(HapticCue.TAP)
        dismissSensorsSheet(clearPendingPermission = true)
        if (_uiState.value.editState.isEditing) {
            dismissEditor(playHaptic = false)
        }
        return true
    }

    fun onUnreadTapsTapped(): Boolean {
        haptics?.play(HapticCue.TAP)
        dismissSensorsSheet(clearPendingPermission = true)
        if (_uiState.value.editState.isEditing) {
            dismissEditor(playHaptic = false)
        }
        return _uiState.value.unreadCount > 0
    }

    fun openSensorsSheet() {
        if (_uiState.value.isRecordingVideo || activeRecording != null) return
        if (_uiState.value.editState.isEditing) return
        cancelActiveFlight()
        _uiState.update { state ->
            if (state.isRecordingVideo || state.editState.isEditing) {
                state
            } else {
                state.copy(interactionMode = CameraInteractionMode.SensorsSheet)
            }
        }
    }

    fun dismissSensorsSheet() {
        dismissSensorsSheet(clearPendingPermission = true)
    }

    internal fun dismissSensorsSheet(clearPendingPermission: Boolean) {
        if (clearPendingPermission) {
            pendingSensorEnable = null
        }
        _uiState.update { state ->
            if (state.interactionMode == CameraInteractionMode.SensorsSheet) {
                state.copy(interactionMode = CameraInteractionMode.Idle)
            } else {
                state
            }
        }
    }

    fun openEditorTool(tool: CameraEditorTool) {
        if (tool == CameraEditorTool.NONE) {
            dismissEditor()
            return
        }
        if (_uiState.value.isRecordingVideo || activeRecording != null) return
        cancelActiveFlight()
        val previousTool = _uiState.value.editState.activeTool
        if (previousTool == CameraEditorTool.MUSIC && tool != CameraEditorTool.MUSIC) {
            musicCoordinator?.onPanelClosed()
        }
        if (tool == CameraEditorTool.MUSIC && previousTool != CameraEditorTool.MUSIC) {
            musicCoordinator?.onPanelOpened()
        }
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            val nextEdit = state.editState.openTool(tool)
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke),
                interactionMode = CameraInteractionMode.Editing(tool),
            )
        }
    }

    fun dismissEditor(playHaptic: Boolean = false) {
        if (playHaptic) {
            haptics?.play(HapticCue.TAP)
        }
        if (_uiState.value.editState.activeTool == CameraEditorTool.MUSIC) {
            musicCoordinator?.onPanelClosed()
        }
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            val nextEdit = state.editState.finishEditing()
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke),
                interactionMode = if (state.isRecordingVideo && state.recordingGroupId != null) {
                    CameraInteractionMode.Recording(state.recordingGroupId)
                } else {
                    CameraInteractionMode.Idle
                },
            )
        }
    }

    fun onLeaveMusicPanel() {
        musicCoordinator?.onPanelClosed()
    }

    fun clearEdits(playHaptic: Boolean = true) {
        if (playHaptic) {
            haptics?.play(HapticCue.CANCEL)
        }
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            val nextEdit = state.editState.clearEdits()
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke),
            )
        }
    }

    fun onDrawingStrokeStarted() {
        isActivelyDrawingStroke = true
        _uiState.update { state ->
            state.copy(
                topLeftNavMode = computeTopLeftNavMode(state.editState, isActivelyDrawingStroke = true),
            )
        }
    }

    fun onDrawingStrokeCancelled() {
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            state.copy(
                topLeftNavMode = computeTopLeftNavMode(state.editState, isActivelyDrawingStroke = false),
            )
        }
    }

    fun addDrawingStroke(stroke: InkStroke) {
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            val nextEdit = state.editState.updateDrawing { it.addStroke(stroke) }
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke = false),
            )
        }
    }

    /**
     * Applies a drawing toolbar action to the CURRENT drawing inside the state update, so two
     * actions before the next recomposition (or an action racing a stroke commit) both land.
     */
    fun updateDrawing(transform: (DrawingState) -> DrawingState) {
        isActivelyDrawingStroke = false
        _uiState.update { state ->
            val nextEdit = state.editState.updateDrawing(transform)
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke = false),
            )
        }
    }

    fun updateCaptionText(text: String, editRevision: Long? = null) {
        _uiState.update { state ->
            val nextEdit = state.editState.updateText { current ->
                current.withText(text, editRevision = editRevision ?: current.editRevision)
            }
            state.copy(
                editState = nextEdit,
                topLeftNavMode = computeTopLeftNavMode(nextEdit, isActivelyDrawingStroke),
            )
        }
    }

    fun transformCaptionText(
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) {
        _uiState.update { state ->
            val nextEdit = state.editState.updateText {
                it.withTransform(
                    deltaNormalizedX = deltaNormalizedX,
                    deltaNormalizedY = deltaNormalizedY,
                    scaleFactor = scaleFactor,
                    rotationDeltaDegrees = rotationDeltaDegrees,
                )
            }
            state.copy(editState = nextEdit)
        }
    }

    // MARK: - Music Sync Controls

    fun selectSoundtrack(file: VideoSoundtrack?) {
        if (_uiState.value.isRecordingVideo) return
        if (file != null) musicCoordinator?.clearAttachment()
        _uiState.update {
            it.copy(soundtrack = file, editState = it.editState.withMusicSync(file != null))
        }
    }

    fun cueSoundtrack(startMs: Long) {
        _uiState.update { state ->
            val file = state.soundtrack ?: return@update state
            state.copy(soundtrack = file.copy(startMs = startMs.coerceIn(0, file.durationMs - 1)))
        }
    }

    fun toggleMusicSync(enabled: Boolean) {
        val coordinator = musicCoordinator
        if (coordinator != null) {
            coordinator.setSyncEnabled(enabled)
        } else {
            haptics?.play(HapticCue.SELECTION)
            _uiState.update { state ->
                state.copy(editState = state.editState.withMusicSync(enabled))
            }
        }
    }

    fun toggleMusicPlayPause() {
        viewModelScope.launch {
            musicCoordinator?.togglePlayPause()
        }
    }

    fun rewindMusicFiveSeconds() {
        viewModelScope.launch {
            musicCoordinator?.rewind5Seconds()
        }
    }

    fun seekMusicTo(positionMs: Long) {
        viewModelScope.launch {
            musicCoordinator?.seekTo(positionMs)
        }
    }

    fun useMusicNowPlaying() {
        musicCoordinator?.useNowPlaying()
    }

    // MARK: - Per-Group Sensor Controls

    fun onSensorControlTapped(
        setting: SensorSetting,
        targetGroup: FlashGroup,
    ) {
        if (setting == SensorSetting.LOCK) return // Legacy preference, no longer a camera control.
        val resolvedGroup = _uiState.value.groups.firstOrNull { it.id == targetGroup.id } ?: return
        val prefs = currentSensorPreferences()
        val pauses = prefs.globalPauses
        val access = sensorAccessProvider.accessFor(setting)
        // A saved choice can be inactive after permission is revoked. Match the visible switch.
        val alreadyEnabled = prefs.isEffectiveEnabled(resolvedGroup.id, setting) &&
            hasExplicitConsent(setting, pauses) && access == SensorAccess.AUTHORIZED

        // Turning OFF an active toggle never requires a consent dialog.
        if (alreadyEnabled) {
            haptics?.play(HapticCue.SELECTION)
            pendingSensorEnable = null
            applyGroupSettingChange(resolvedGroup.id, setting, enabled = false)
            return
        }

        // Globally paused sensors guide the user to Menu -> Sensors rather than silently overriding.
        if (isGloballyPaused(setting, pauses)) {
            showStatusToast("Review access in Menu, Sensors", feedback = HapticCue.WARNING)
            return
        }

        if (access == SensorAccess.UNAVAILABLE) {
            showStatusToast("Sensor unavailable on this device", feedback = HapticCue.WARNING)
            return
        }

        // Explicit consent confirmation before first-time sharing for Motion, Weather, or Location.
        if (!hasExplicitConsent(setting, pauses)) {
            val prompt = SensorSharingPrompt.forSetting(setting)
            if (prompt != null) {
                _uiState.update {
                    it.copy(
                        pendingSensorConsent = PendingSensorConsent(
                            setting = setting,
                            targetGroup = resolvedGroup,
                            prompt = prompt,
                            access = access,
                        ),
                    )
                }
                return
            }
        }

        haptics?.play(HapticCue.SELECTION)
        requestAccessAndEnable(setting = setting, groupId = resolvedGroup.id)
    }

    /**
     * Records explicit consent, then enables the chosen group only after live OS authorization.
     */
    fun confirmSensorConsent() {
        val pending = _uiState.value.pendingSensorConsent ?: return
        _uiState.update { it.copy(pendingSensorConsent = null) }
        haptics?.play(HapticCue.SELECTION)

        val accountUid = currentAccountUid() ?: return
        viewModelScope.launch {
            if (currentAccountUid() != accountUid) return@launch
            recordSensorConsent(pending.setting, accountUid)
            if (currentAccountUid() == accountUid && _uiState.value.groups.any { it.id == pending.targetGroup.id }) {
                requestAccessAndEnable(
                    setting = pending.setting,
                    groupId = pending.targetGroup.id,
                )
            }
        }
    }

    fun dismissSensorConsent() {
        _uiState.update { it.copy(pendingSensorConsent = null) }
    }

    // MARK: - Group Grid Paging & CaptureFlight Lifecycle

    fun onGroupPageSelected(page: Int, fromUserInteraction: Boolean = true) {
        val pageCount = _uiState.value.groupPages.size
        if (pageCount <= 0) return
        val clamped = page.coerceIn(0, pageCount - 1)
        val changed = clamped != _uiState.value.currentPage
        if (fromUserInteraction) {
            cancelActiveFlight()
        }
        if (changed) {
            if (fromUserInteraction) {
                haptics?.play(HapticCue.SELECTION)
            }
            _uiState.update { it.copy(currentPage = clamped) }
        }
    }

    fun onGroupGridDragStarted() {
        cancelActiveFlight()
    }

    fun cancelActiveFlight(sendId: String? = null) {
        if (sendId != null && sendId != activeFlightSendId) return
        activeFlightSendId = null
        var cancelledFlight: CaptureFlightEvent? = null
        _uiState.update { state ->
            cancelledFlight = state.activeFlight
            if (state.activeFlight == null) state else state.copy(activeFlight = null)
        }
        releaseFlightIfNotRendering(cancelledFlight)
    }

    fun onFlightAnimationFinished(sendId: String) {
        if (activeFlightSendId == sendId) {
            activeFlightSendId = null
        }
        _uiState.update { state ->
            if (state.activeFlight?.sendId == sendId) state.copy(activeFlight = null) else state
        }
    }

    fun onFlightRenderingChanged(event: CaptureFlightEvent, isRendering: Boolean) {
        if (isRendering) {
            flightEvents[event.sendId] = event
            renderingFlightIds += event.sendId
        } else {
            renderingFlightIds -= event.sendId
            flightEvents.remove(event.sendId)
            event.resourceLease.release()
        }
    }

    private fun releaseFlightIfNotRendering(event: CaptureFlightEvent?) {
        if (event == null || event.sendId in renderingFlightIds) return
        val tracked = flightEvents.remove(event.sendId) ?: event
        tracked.resourceLease.release()
    }

    // MARK: - Photo Capture Pipeline

    fun capturePhoto(
        group: FlashGroup,
        cameraController: FlashCameraController,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        reduceMotion: Boolean,
    ) {
        if (_uiState.value.isRecordingVideo || activeRecording != null || cameraController.state.value.isRecording) return
        cameraController.discardPrimedRecording()
        if (!cameraController.state.value.isBound) {
            showStatusToast("Couldn’t capture photo.", feedback = HapticCue.ERROR)
            return
        }
        capturePhotoWithCaptureBlock(
            group = group,
            previewWidthPx = previewWidthPx,
            previewHeightPx = previewHeightPx,
            previewWidthDp = previewWidthDp,
            reduceMotion = reduceMotion,
            captureRawPhoto = { rawFile ->
                cameraController.takePhoto(
                    outputFile = rawFile,
                    resetZoomAnimated = !reduceMotion,
                )
            },
        )
    }

    /**
     * Full photo capture pipeline with an injectable raw-capture lambda so JVM tests can execute
     * the exact shutter-time state freeze, group-private lock retention, watermark/metadata
     * preparation, `CaptureFlight` launch, 3-second cancel-send window, upload dispatch, and
     * auto-save without CameraX hardware.
     */
    fun capturePhotoWithCaptureBlock(
        group: FlashGroup,
        previewWidthPx: Int = 1080,
        previewHeightPx: Int = 1920,
        previewWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
        reduceMotion: Boolean = false,
        captureRawPhoto: suspend (File) -> Result<File>,
    ): String? {
        if (_uiState.value.isRecordingVideo) return null

        val sendId = UUID.randomUUID().toString()
        val nowEpoch = epochClockMs()

        // Freeze group, sensors, and edits synchronously at shutter time BEFORE any async suspension.
        val sensorResult = freezeSensorResult(group.id, nowEpoch)
        val frozenEditState = _uiState.value.editState
        val hasWatermark = frozenEditState.hasWatermark
        val postCaptureEditState = frozenEditState.clearEdits()

        val photoMetadata = buildPlaybackMetadata(
            group = group,
            snapshot = sensorResult.snapshot,
            includeMusic = false,
        )

        val rawFile = buildOutboxFile(prefix = "photo_raw", extension = "jpg")
        val finalFile = buildOutboxFile(prefix = "photo_out", extension = "jpg")

        // Apply post-shutter UI changes immediately (1:1 Apple CameraViewController.swift:804-809).
        isActivelyDrawingStroke = false
        beginFlightSlot(sendId)
        _uiState.update { state ->
            state.copy(
                editState = postCaptureEditState,
                topLeftNavMode = computeTopLeftNavMode(postCaptureEditState, isActivelyDrawingStroke = false),
                interactionMode = if (state.interactionMode == CameraInteractionMode.SensorsSheet) {
                    CameraInteractionMode.Idle
                } else {
                    state.interactionMode
                },
            )
        }
        haptics?.play(HapticCue.SHUTTER)
        _effects.trySend(CameraTransientEffect.ScreenFlash)
        cancelSendController.beginCountdown(
            sendId = sendId,
            group = group,
            mediaType = CaptureMediaType.PHOTO,
            localFilePath = finalFile.absolutePath,
        )

        val prepJob = viewModelScope.launch {
            var capturedFile: File? = null
            var preparedFile: File? = null
            var payloadTransferred = false
            var failureMessage = "Couldn’t capture photo."
            try {
                ensureOutboxDirectory()
                if (!cancelSendController.isPending(sendId)) return@launch
                capturedFile = captureRawPhoto(rawFile).getOrThrow()
                failureMessage = "Couldn’t save photo."
                if (!cancelSendController.isPending(sendId)) return@launch

                emitCaptureFlight(
                    sendId = sendId,
                    recipientGroupId = group.id,
                    mediaType = CaptureMediaType.PHOTO,
                    editState = frozenEditState,
                    hasWatermark = hasWatermark,
                    previewWidthPx = previewWidthPx,
                    previewHeightPx = previewHeightPx,
                    previewWidthDp = previewWidthDp,
                    reduceMotion = reduceMotion,
                ) {
                    mediaProcessor.decodePhotoThumbnail(requireNotNull(capturedFile), reduceMotion)
                }
                if (!cancelSendController.isPending(sendId)) return@launch

                preparedFile = mediaProcessingLimiter.withPermit {
                    if (!cancelSendController.isPending(sendId)) return@withPermit null
                    mediaProcessor.preparePhotoForSend(
                        rawPhotoFile = requireNotNull(capturedFile),
                        outputFile = finalFile,
                        editState = frozenEditState,
                        hasWatermark = hasWatermark,
                        previewWidthPx = previewWidthPx,
                        previewHeightPx = previewHeightPx,
                        previewWidthDp = previewWidthDp,
                        metadata = photoMetadata,
                    ).getOrThrow()
                }
                if (preparedFile == null || !cancelSendController.isPending(sendId)) return@launch

                cancelSendController.markPayloadReady(
                    PreparedSendPayload(
                        sendId = sendId,
                        group = group,
                        mediaType = CaptureMediaType.PHOTO,
                        preparedFile = requireNotNull(preparedFile),
                        metadata = photoMetadata,
                        cleanupFiles = listOf(requireNotNull(preparedFile)),
                    ),
                )
                payloadTransferred = true
            } catch (cancelled: CancellationException) {
                cancelSendController.failSend(sendId)
                throw cancelled
            } catch (_: Throwable) {
                outboxDirectoryReady = false
                if (cancelSendController.failSend(sendId)) {
                    showStatusToast(failureMessage, feedback = HapticCue.ERROR)
                }
            } finally {
                val retainedPath = preparedFile?.absolutePath?.takeIf { payloadTransferred }
                val temporaryFiles = listOfNotNull(rawFile, finalFile, capturedFile, preparedFile)
                    .distinctBy { it.absolutePath }
                    .filter { it.absolutePath != retainedPath }
                cleanupFiles(temporaryFiles)
            }
        }
        cancelSendController.attachPreparationJob(sendId, prepJob)
        return sendId
    }

    // MARK: - Video Hold-to-Record Pipeline

    fun onVideoPrime(
        cameraController: VideoCaptureController?,
        touchDownMs: Long = monotonicClockMs(),
    ) {
        if (!isCameraForeground || _uiState.value.isRecordingVideo) return
        cameraController?.primeRecording(touchDownMs)
    }

    fun onVideoPrimeCancelled(cameraController: VideoCaptureController?) {
        if (_uiState.value.isRecordingVideo) return
        cameraController?.discardPrimedRecording()
    }

    /**
     * Vertical-drag zoom for the active recording. A tile gesture passes its [groupId] so a stale
     * hold (its recording already auto-stopped) can never zoom a later recording on another tile.
     */
    fun onVideoVerticalDragZoom(
        cameraController: VideoCaptureController?,
        deltaYDp: Float,
        groupId: String? = null,
    ) {
        val session = activeRecording ?: return
        if (!_uiState.value.isRecordingVideo) return
        if (groupId != null && session.group.id != groupId) return
        if (deltaYDp == 0f || !deltaYDp.isFinite()) return
        cameraController?.handleZoomCommand(CameraZoomCommand.VerticalDrag(deltaYDp))
    }

    fun startVideoRecording(
        group: FlashGroup,
        cameraController: VideoCaptureController,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        reduceMotion: Boolean,
    ): Boolean {
        if (!isCameraForeground || !cameraController.state.value.isBound) return false
        if (activeRecording != null || _uiState.value.isRecordingVideo || cameraController.state.value.isRecording) return false
        cancelActiveFlight()

        val sendId = UUID.randomUUID().toString()
        val nowEpoch = epochClockMs()
        val sensorResult = freezeSensorResult(group.id, nowEpoch)
        val frozenEditState = _uiState.value.editState
        val hasWatermark = frozenEditState.hasWatermark

        val soundtrack = _uiState.value.soundtrack
        val videoMetadata = buildPlaybackMetadata(
            group = group,
            snapshot = sensorResult.snapshot,
            includeMusic = soundtrack == null,
        )
        val syncedTrack = if (soundtrack == null && musicCoordinator?.state?.value?.syncEnabled == true) {
            musicCoordinator.state.value.track
        } else {
            null
        }

        val rawVideoFile = buildOutboxFile(prefix = "video_raw", extension = "mp4")
        val session = ActiveRecordingSession(
            sendId = sendId,
            group = group,
            frozenEditState = frozenEditState,
            hasWatermark = hasWatermark,
            metadata = videoMetadata,
            musicTrack = syncedTrack,
            soundtrack = soundtrack,
            rawFile = rawVideoFile,
            previewWidthPx = previewWidthPx,
            previewHeightPx = previewHeightPx,
            previewWidthDp = previewWidthDp,
            reduceMotion = reduceMotion,
        )
        if (soundtrack != null) {
            runCatching { onAcquireSoundtrackLease(soundtrack.uri) }
            session.holdsSoundtrackLease = true
        }
        activeRecording = session
        _uiState.update { state ->
            state.copy(
                editState = frozenEditState,
                isRecordingVideo = true,
                recordingGroupId = group.id,
                interactionMode = CameraInteractionMode.Recording(group.id),
            )
        }

        if (outboxDirectoryReady && tempDirectory.isDirectory) {
            beginCameraControllerRecording(session, cameraController)
            return session.hasStartedCapture
        }

        viewModelScope.launch {
            try {
                ensureOutboxDirectory()
            } catch (cancelled: CancellationException) {
                releaseSoundtrackLease(session)
                throw cancelled
            } catch (_: Throwable) {
                outboxDirectoryReady = false
                abortRecordingBeforeStart(session)
                showStatusToast("Couldn’t record video.", feedback = HapticCue.ERROR)
                return@launch
            }
            if (session.didFinishUiTransition || activeRecording?.sendId != session.sendId ||
                !isCameraForeground || !cameraController.state.value.isBound ||
                cameraController.state.value.isRecording
            ) {
                abortRecordingBeforeStart(session)
                return@launch
            }
            beginCameraControllerRecording(session, cameraController)
        }
        return true
    }

    private fun releaseSoundtrackLease(session: ActiveRecordingSession) {
        if (!session.holdsSoundtrackLease) return
        session.holdsSoundtrackLease = false
        val uri = session.soundtrack?.uri ?: return
        runCatching { onReleaseSoundtrackLease(uri) }
    }

    private fun clearActiveRecordingIfCurrent(session: ActiveRecordingSession): Boolean {
        if (activeRecording?.sendId != session.sendId) return false
        activeRecording = null
        _uiState.update { state ->
            state.copy(
                isRecordingVideo = false,
                recordingGroupId = null,
                interactionMode = if (state.editState.isEditing) {
                    CameraInteractionMode.Editing(state.editState.activeTool)
                } else {
                    CameraInteractionMode.Idle
                },
            )
        }
        return true
    }

    private fun abortRecordingBeforeStart(session: ActiveRecordingSession) {
        clearActiveRecordingIfCurrent(session)
        if (session.didFinishUiTransition) {
            cancelSendController.failSend(session.sendId)
        }
        releaseSoundtrackLease(session)
        cleanupFiles(listOf(session.rawFile))
    }

    private fun handleRecordingFailureOnce(
        session: ActiveRecordingSession,
        shouldNotifyMusicFinished: Boolean,
    ) {
        if (session.didHandleFailure) return
        session.didHandleFailure = true
        outboxDirectoryReady = false
        clearActiveRecordingIfCurrent(session)
        if (shouldNotifyMusicFinished) {
            viewModelScope.launch { musicCoordinator?.onRecordingFinished() }
        }
        val shouldShowToast = if (session.didFinishUiTransition) {
            cancelSendController.failSend(session.sendId)
        } else {
            true
        }
        releaseSoundtrackLease(session)
        cleanupFiles(listOf(session.rawFile))
        if (shouldShowToast) {
            showStatusToast("Couldn’t record video.", feedback = HapticCue.ERROR)
        }
    }

    private fun beginCameraControllerRecording(
        session: ActiveRecordingSession,
        cameraController: VideoCaptureController,
    ) {
        val started = cameraController.startRecording(
            outputFile = session.rawFile,
            withAudio = true,
            resetZoomOnStopAnimated = !session.reduceMotion,
            onWarningTick = { haptics?.play(HapticCue.RECORDING_ENDING) },
            onFinalized = { result ->
                onVideoRecordingFinalized(session, result)
            },
        )
        if (!started) {
            session.phase = RecordingPhase.PreparingOutbox
            handleRecordingFailureOnce(session, shouldNotifyMusicFinished = false)
            return
        }
        session.phase = RecordingPhase.Capturing(cameraController)
        if (activeRecording === session && !session.didFinishUiTransition) {
            musicCoordinator?.onRecordingStarted(session.musicTrack)
        }
        haptics?.play(HapticCue.RECORDING_STARTED)
    }

    /**
     * Stops the active recording. A tile gesture passes its [groupId] so lifting a stale hold
     * (its recording already auto-stopped) can never stop a later recording on another tile.
     */
    fun stopVideoRecording(
        cameraController: VideoCaptureController?,
        groupId: String? = null,
    ) {
        val session = activeRecording ?: return
        if (groupId != null && session.group.id != groupId) return
        if (session.phase !is RecordingPhase.Capturing) {
            abortRecordingBeforeStart(session)
            return
        }
        finishRecordingUiTransition(session)
        if (cameraController == null) {
            cancelSendController.failSend(session.sendId)
            releaseSoundtrackLease(session)
            cleanupFiles(listOf(session.rawFile))
        } else {
            cameraController.stopRecording()
        }
    }

    private fun finishRecordingUiTransition(session: ActiveRecordingSession) {
        if (session.didFinishUiTransition) return
        session.didFinishUiTransition = true
        val wasCurrent = activeRecording?.sendId == session.sendId
        if (wasCurrent) {
            activeRecording = null
        }

        isActivelyDrawingStroke = false
        beginFlightSlot(session.sendId)
        _uiState.update { state ->
            val cleared = state.editState.clearEdits()
            val postCapture = if (session.soundtrack != null) cleared.withMusicSync(false) else cleared
            if (wasCurrent) {
                state.copy(
                    soundtrack = null,
                    editState = postCapture,
                    topLeftNavMode = computeTopLeftNavMode(postCapture, isActivelyDrawingStroke = false),
                    isRecordingVideo = false,
                    recordingGroupId = null,
                    interactionMode = if (postCapture.isEditing) {
                        CameraInteractionMode.Editing(postCapture.activeTool)
                    } else {
                        CameraInteractionMode.Idle
                    },
                )
            } else {
                state.copy(
                    soundtrack = null,
                    editState = postCapture,
                    topLeftNavMode = computeTopLeftNavMode(postCapture, isActivelyDrawingStroke = false),
                )
            }
        }

        viewModelScope.launch {
            musicCoordinator?.onRecordingFinished()
        }
        haptics?.play(HapticCue.RECORDING_STOPPED)
        _effects.trySend(CameraTransientEffect.ScreenFlash)
        cancelSendController.beginCountdown(
            sendId = session.sendId,
            group = session.group,
            mediaType = CaptureMediaType.VIDEO,
            localFilePath = session.rawFile.absolutePath,
        )
    }

    private fun onVideoRecordingFinalized(
        session: ActiveRecordingSession,
        result: Result<VideoRecordingResult>,
    ) {
        val recorded = result.getOrNull()
        if (recorded == null) {
            handleRecordingFailureOnce(
                session = session,
                shouldNotifyMusicFinished = session.hasStartedCapture && !session.didFinishUiTransition,
            )
            return
        }

        // Handles automatic 10-second duration cap stop where stopVideoRecording wasn't called by finger-up.
        finishRecordingUiTransition(session)

        val prepJob = viewModelScope.launch {
            var outputVideoFile: File? = null
            var preparedFile: File? = null
            var payloadTransferred = false
            try {
                if (!cancelSendController.isPending(session.sendId)) return@launch
                outputVideoFile = createOutboxFile(prefix = "video_out", extension = "mp4")
                emitCaptureFlight(
                    sendId = session.sendId,
                    recipientGroupId = session.group.id,
                    mediaType = CaptureMediaType.VIDEO,
                    editState = session.frozenEditState,
                    hasWatermark = session.hasWatermark,
                    previewWidthPx = session.previewWidthPx,
                    previewHeightPx = session.previewHeightPx,
                    previewWidthDp = session.previewWidthDp,
                    reduceMotion = session.reduceMotion,
                ) {
                    mediaProcessor.decodeVideoThumbnail(
                        file = recorded.file,
                        durationMs = recorded.durationMs,
                        reduceMotion = session.reduceMotion,
                    )
                }
                if (!cancelSendController.isPending(session.sendId)) return@launch

                preparedFile = mediaProcessingLimiter.withPermit {
                    if (!cancelSendController.isPending(session.sendId)) return@withPermit null
                    mediaProcessor.prepareVideoForSend(
                        rawVideoFile = recorded.file,
                        outputFile = requireNotNull(outputVideoFile),
                        editState = session.frozenEditState,
                        hasWatermark = session.hasWatermark,
                        previewWidthPx = session.previewWidthPx,
                        previewHeightPx = session.previewHeightPx,
                        previewWidthDp = session.previewWidthDp,
                        metadata = session.metadata,
                        musicTrack = session.musicTrack,
                        soundtrack = session.soundtrack,
                    ).getOrThrow()
                }
                if (preparedFile == null || !cancelSendController.isPending(session.sendId)) return@launch

                cancelSendController.markPayloadReady(
                    PreparedSendPayload(
                        sendId = session.sendId,
                        group = session.group,
                        mediaType = CaptureMediaType.VIDEO,
                        preparedFile = requireNotNull(preparedFile),
                        metadata = session.metadata,
                        cleanupFiles = listOf(requireNotNull(preparedFile)),
                    ),
                )
                payloadTransferred = true
            } catch (cancelled: CancellationException) {
                cancelSendController.failSend(session.sendId)
                throw cancelled
            } catch (_: Throwable) {
                outboxDirectoryReady = false
                if (cancelSendController.failSend(session.sendId)) {
                    showStatusToast(
                        if (session.soundtrack != null) "Couldn’t mix the audio file. Video wasn’t sent."
                        else "Couldn’t prepare the video. Please record it again.",
                        feedback = HapticCue.ERROR,
                    )
                }
            } finally {
                releaseSoundtrackLease(session)
                val retainedPath = preparedFile?.absolutePath?.takeIf { payloadTransferred }
                val temporaryFiles = listOfNotNull(recorded.file, session.rawFile, outputVideoFile, preparedFile)
                    .distinctBy { it.absolutePath }
                    .filter { it.absolutePath != retainedPath }
                cleanupFiles(temporaryFiles)
            }
        }
        cancelSendController.attachPreparationJob(session.sendId, prepJob)
    }

    // MARK: - Cancel Send & Upload Dispatch

    fun cancelLatestSend(): Boolean {
        val cancelledId = cancelSendController.cancelLatest() ?: return false
        cancelActiveFlight(cancelledId)
        haptics?.play(HapticCue.CANCEL)
        return true
    }

    private suspend fun dispatchPreparedSend(payload: PreparedSendPayload) {
        val outcome = withContext(ioDispatcher) {
            messageRepository.sendMediaWithOutcome(
                file = payload.preparedFile,
                mediaType = payload.mediaType,
                group = payload.group,
                metadata = payload.metadata,
                transferId = payload.sendId,
            )
        }
        suspend fun autoSaveIfEnabled() {
            if (appPreferencesRepository.autoSaveEnabled.value) {
                if (autoSaver != null) {
                    autoSaver.autoSave(payload.preparedFile, payload.mediaType)
                } else {
                    withContext(ioDispatcher) {
                        savedTapRepository?.save(payload.preparedFile)
                    }
                }
            }
        }
        when (outcome) {
            SendMediaOutcome.Sent -> {
                haptics?.play(HapticCue.SUCCESS)
                autoSaveIfEnabled()
            }
            is SendMediaOutcome.Partial -> {
                autoSaveIfEnabled()
                val reason = outcome.failure.message?.takeIf { it.isNotBlank() } ?: "Some members couldn’t be reached."
                showStatusToast("Sent to some members: $reason", feedback = HapticCue.ERROR)
            }
            is SendMediaOutcome.Failed -> {
                val reason = outcome.failure.message?.takeIf { it.isNotBlank() } ?: "Please try again."
                showStatusToast("Upload failed: $reason", feedback = HapticCue.ERROR)
            }
        }
    }

    // MARK: - Status Toast

    fun showStatusToast(message: String, feedback: HapticCue = HapticCue.ERROR) {
        haptics?.play(feedback)
        toastDismissJob?.cancel()
        val toastId = UUID.randomUUID().toString()
        _uiState.update {
            it.copy(statusToast = CameraStatusToastState(id = toastId, message = message))
        }
        toastDismissJob = viewModelScope.launch {
            delay(STATUS_TOAST_DURATION_MS)
            _uiState.update { state ->
                if (state.statusToast?.id == toastId) state.copy(statusToast = null) else state
            }
        }
    }

    fun dismissStatusToast() {
        toastDismissJob?.cancel()
        toastDismissJob = null
        _uiState.update { it.copy(statusToast = null) }
    }

    // MARK: - Observers & Helpers

    private fun observeGroups() {
        viewModelScope.launch {
            combine(
                groupRepository.cameraGroups,
                groupRepository.groupOrderIds,
            ) { rawGroups, orderIds ->
                val ordered = GroupPages.orderGroups(rawGroups, orderIds)
                val pages = GroupPages.paginate(rawGroups, orderIds)
                ordered to pages
            }.collectLatest { (ordered, pages) ->
                cancelActiveFlight()
                val activeIds = ordered.map { it.id }.toSet()
                if (pendingSensorEnable?.groupId !in activeIds) pendingSensorEnable = null
                _uiState.update { state ->
                    val clampedPage = if (pages.isEmpty()) 0 else state.currentPage.coerceIn(0, pages.lastIndex)
                    state.copy(
                        groups = ordered,
                        pendingSensorConsent = state.pendingSensorConsent?.takeIf { it.targetGroup.id in activeIds },
                        groupPages = pages,
                        currentPage = clampedPage,
                    )
                }
                refreshSensorControls()
                if (isCameraForeground) {
                    syncSensorMonitoring(isForeground = true)
                }
            }
        }
    }

    private fun observeInboxAndReachability() {
        val onlineFlow: StateFlow<Boolean> = reachabilityMonitor?.isOnline ?: MutableStateFlow(true)
        viewModelScope.launch {
            combine(messageRepository.inboxTaps, onlineFlow, messageRepository.isDownloadingMedia) { taps, online, downloading ->
                Triple(taps.size, online, downloading)
            }
                .distinctUntilChanged()
                .collectLatest { (count, online, downloading) ->
                    _uiState.update { it.copy(unreadCount = count, isOnline = online, isDownloadingMedia = downloading) }
                }
        }
    }

    private fun observeCancelSendState() {
        viewModelScope.launch {
            cancelSendController.state.collectLatest { cancelState ->
                _uiState.update { state ->
                    state.copy(
                        cancelSendWindow = cancelState.latestWindow,
                        isUploading = cancelState.isSending,
                        pendingSends = cancelState.pendingSends,
                    )
                }
            }
        }
    }

    private fun observeGlobalPausesAndAccount() {
        viewModelScope.launch {
            userRepository.currentUser
                .map { user ->
                    (user?.uid ?: initialAccountUid)
                        ?.trim()
                        ?.takeIf(GroupCapturePreferencesStore::isEligibleLegacyOwnerUid)
                }
                .distinctUntilChanged()
                .collectLatest { accountUid ->
                    val accountChanged = observedSensorAccountUid != accountUid
                    val initialGlobalPauses = appPreferencesRepository.globalSensorPauses.value
                    if (accountChanged) {
                        sensorSyncJob?.cancel()
                        sensorSyncJob = null
                        observedSensorAccountUid = accountUid
                        sensorPreferencesRevision++
                        pendingSensorEnable = null
                        localSensorPrefs = GroupCapturePreferences(
                            accountUid = accountUid.orEmpty(),
                            globalPauses = initialGlobalPauses,
                            hasWeatherDecision = initialGlobalPauses.hasWeatherConsent ||
                                initialGlobalPauses.weatherPaused,
                        )
                        _uiState.update { it.copy(pendingSensorConsent = null) }
                        refreshSensorControls()
                    }

                    val store = sensorPreferencesStore
                    sensorPrefsJob?.cancel()
                    if (store != null && accountUid != null) {
                        sensorPrefsJob = viewModelScope.launch {
                            combine(
                                store.observe(accountUid),
                                appPreferencesRepository.globalSensorPauses,
                            ) { persisted, globalPauses ->
                                persisted to globalPauses
                            }.collectLatest { (persisted, globalPauses) ->
                                val groupBitmasks = if (pendingSensorWrites > 0 && localSensorPrefs.accountUid == accountUid) {
                                    localSensorPrefs.groupBitmasks
                                } else {
                                    persisted.groupBitmasks
                                }
                                val merged = persisted.copy(
                                    groupBitmasks = groupBitmasks,
                                    globalPauses = globalPauses,
                                    hasWeatherDecision = persisted.hasWeatherDecision ||
                                        globalPauses.hasWeatherConsent ||
                                        globalPauses.weatherPaused,
                                )
                                val globalChanged = localSensorPrefs.globalPauses != globalPauses
                                if (globalChanged) {
                                    sensorPreferencesRevision++
                                }
                                pendingSensorEnable?.let { pending ->
                                    if (isGloballyPaused(pending.setting, globalPauses)) {
                                        pendingSensorEnable = null
                                    }
                                }
                                localSensorPrefs = merged
                                refreshSensorControls()
                                if (globalChanged && isCameraForeground) {
                                    syncSensorMonitoring(isForeground = true)
                                }
                            }
                        }
                    } else {
                        sensorPrefsJob = viewModelScope.launch {
                            appPreferencesRepository.globalSensorPauses.collectLatest { globalPauses ->
                                val globalChanged = localSensorPrefs.globalPauses != globalPauses
                                if (globalChanged) {
                                    sensorPreferencesRevision++
                                }
                                pendingSensorEnable?.let { pending ->
                                    if (isGloballyPaused(pending.setting, globalPauses)) {
                                        pendingSensorEnable = null
                                    }
                                }
                                localSensorPrefs = localSensorPrefs.copy(
                                    accountUid = accountUid.orEmpty(),
                                    globalPauses = globalPauses,
                                    hasWeatherDecision = globalPauses.hasWeatherConsent || globalPauses.weatherPaused,
                                )
                                refreshSensorControls()
                                if (globalChanged && isCameraForeground && accountUid != null) {
                                    syncSensorMonitoring(isForeground = true)
                                }
                            }
                        }
                    }
                    if (accountChanged && isCameraForeground && accountUid != null) {
                        syncSensorMonitoring(isForeground = true)
                    }
                }
        }
    }

    private fun observeMusicCoordinator() {
        val coordinator = musicCoordinator ?: return
        viewModelScope.launch {
            coordinator.uiState.collectLatest { musicState ->
                _uiState.update { state ->
                    state.copy(
                        musicUiState = musicState,
                        editState = state.editState.withMusicSync(state.soundtrack != null || musicState.playbackState.syncEnabled),
                    )
                }
            }
        }
    }

    private fun startForegroundInboxSync() {
        if (inboxSyncJob?.isActive == true) return
        inboxSyncJob = viewModelScope.launch {
            while (isActive && isCameraForeground) {
                val online = reachabilityMonitor?.isOnline?.value ?: true
                if (online) {
                    runCatching { messageRepository.syncInbox() }
                }
                delay(INBOX_SYNC_INTERVAL_MS)
            }
        }
    }

    private fun syncSensorMonitoring(isForeground: Boolean) {
        val accountUid = currentAccountUid()
        val revision = sensorPreferencesRevision
        val writeEpoch = sensorWriteEpoch
        val startedDuringWrite = pendingSensorWrites > 0
        val groupIds = _uiState.value.groups.map { it.id }
        sensorSyncJob?.cancel()
        if (!isForeground) {
            sensorCoordinator?.onCameraBackgrounded() ?: motionSensor?.stop()
        }
        sensorSyncJob = viewModelScope.launch {
            val coordinator = sensorCoordinator
            if (coordinator != null) {
                if (accountUid == null) {
                    if (!isForeground) coordinator.onCameraBackgrounded()
                    return@launch
                }
                val prefs = coordinator.onCameraForegroundChanged(
                    accountUid = accountUid,
                    activeGroupIds = groupIds,
                    isForeground = isForeground,
                )
                if (currentAccountUid() != accountUid) return@launch
                val overlappedWrite = startedDuringWrite ||
                    pendingSensorWrites > 0 ||
                    sensorWriteEpoch != writeEpoch
                if (overlappedWrite) {
                    // The read may predate a group-setting write, so neither its preferences nor
                    // the monitoring it chose can be trusted: run again once writes have landed.
                    if (pendingSensorWrites > 0) {
                        sensorSyncDeferred = true
                    } else {
                        syncSensorMonitoring(isForeground = isCameraForeground)
                    }
                } else if (sensorPreferencesStore == null && sensorPreferencesRevision == revision) {
                    val liveGlobalPauses = appPreferencesRepository.globalSensorPauses.value
                    localSensorPrefs = prefs.copy(
                        globalPauses = liveGlobalPauses,
                        hasWeatherDecision = prefs.hasWeatherDecision ||
                            liveGlobalPauses.hasWeatherConsent ||
                            liveGlobalPauses.weatherPaused,
                    )
                    refreshSensorControls()
                }
            } else {
                val prefs = currentSensorPreferences()
                val anyMotion = groupIds.any { prefs.isEnabled(it, SensorSetting.MOTION) }
                motionSensor?.updateMonitoring(
                    isForeground = isForeground,
                    isGloballyAllowed = prefs.isSharingAllowed(SensorSetting.MOTION),
                    hasEnabledTargetGroup = anyMotion,
                )
                val anyLocation = groupIds.any { prefs.isEffectiveEnabled(it, SensorSetting.LOCATION) }
                if (isForeground && anyLocation) {
                    locationSensor?.refreshCurrentLocation(highAccuracy = true)
                }
                val anyWeather = groupIds.any { prefs.isEffectiveEnabled(it, SensorSetting.WEATHER) }
                if (isForeground && anyWeather) {
                    locationSensor?.refreshWeatherLocationIfStale(epochClockMs())
                }
            }
        }
    }

    private fun applyGroupSettingChange(
        groupId: String,
        setting: SensorSetting,
        enabled: Boolean,
    ) {
        val accountUid = currentAccountUid()
        if (accountUid == null && (sensorCoordinator != null || sensorPreferencesStore != null)) return
        val activeGroupIds = _uiState.value.groups.map { it.id }
        val revision = ++sensorPreferencesRevision
        pendingSensorWrites++

        val liveGlobalPauses = appPreferencesRepository.globalSensorPauses.value
        localSensorPrefs = localSensorPrefs.set(groupId, setting, enabled).copy(
            globalPauses = liveGlobalPauses,
            hasWeatherDecision = localSensorPrefs.hasWeatherDecision ||
                liveGlobalPauses.hasWeatherConsent ||
                liveGlobalPauses.weatherPaused,
        )
        refreshSensorControls()

        viewModelScope.launch {
            try {
                val updated = sensorWriteMutex.withLock {
                    val coordinator = sensorCoordinator
                    when {
                        coordinator != null && accountUid != null -> coordinator.setGroupSetting(
                            accountUid = accountUid,
                            groupId = groupId,
                            setting = setting,
                            enabled = enabled,
                            activeGroupIds = activeGroupIds,
                            isForeground = isCameraForeground,
                        )
                        sensorPreferencesStore != null && accountUid != null -> sensorPreferencesStore.setEnabled(
                            accountUid = accountUid,
                            groupId = groupId,
                            setting = setting,
                            enabled = enabled,
                        )
                        else -> null
                    }
                }
                val isCurrent = currentAccountUid() == accountUid && sensorPreferencesRevision == revision
                if (updated != null && isCurrent && sensorPreferencesStore == null) {
                    val currentGlobalPauses = appPreferencesRepository.globalSensorPauses.value
                    localSensorPrefs = updated.copy(
                        globalPauses = currentGlobalPauses,
                        hasWeatherDecision = updated.hasWeatherDecision ||
                            currentGlobalPauses.hasWeatherConsent ||
                            currentGlobalPauses.weatherPaused,
                    )
                    refreshSensorControls()
                }
                if (isCurrent && isCameraForeground && sensorCoordinator == null) {
                    val currentPrefs = currentSensorPreferences()
                    val anyMotion = activeGroupIds.any { currentPrefs.isEnabled(it, SensorSetting.MOTION) }
                    motionSensor?.updateMonitoring(
                        isForeground = true,
                        isGloballyAllowed = currentPrefs.isSharingAllowed(SensorSetting.MOTION),
                        hasEnabledTargetGroup = anyMotion,
                    )
                    if (enabled && currentPrefs.isEffectiveEnabled(groupId, setting)) {
                        when (setting) {
                            SensorSetting.WEATHER -> locationSensor?.refreshWeatherLocationIfStale(epochClockMs())
                            SensorSetting.LOCATION -> locationSensor?.refreshCurrentLocation(highAccuracy = true)
                            SensorSetting.MOTION, SensorSetting.LOCK -> Unit
                        }
                    }
                }
            } finally {
                pendingSensorWrites--
                sensorWriteEpoch++
                if (pendingSensorWrites == 0) {
                    if (isActive && sensorPreferencesStore != null && accountUid != null && currentAccountUid() == accountUid) {
                        val persisted = try {
                            sensorPreferencesStore.read(accountUid)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        }
                        if (persisted != null && pendingSensorWrites == 0 && currentAccountUid() == accountUid) {
                            val currentGlobalPauses = appPreferencesRepository.globalSensorPauses.value
                            localSensorPrefs = persisted.copy(
                                globalPauses = currentGlobalPauses,
                                hasWeatherDecision = persisted.hasWeatherDecision ||
                                    currentGlobalPauses.hasWeatherConsent ||
                                    currentGlobalPauses.weatherPaused,
                            )
                            refreshSensorControls()
                        }
                    }
                    if (sensorSyncDeferred) {
                        sensorSyncDeferred = false
                        syncSensorMonitoring(isForeground = isCameraForeground)
                    }
                }
            }
        }
    }

    private suspend fun recordSensorConsent(setting: SensorSetting, accountUid: String) {
        sensorPreferencesStore?.setGlobalSharing(accountUid, setting, enabled = true)
        if (currentAccountUid() != accountUid) return
        appPreferencesRepository.updateGlobalSensorPauses { current ->
            when (setting) {
                SensorSetting.MOTION -> current.copy(motionPaused = false, hasMotionConsent = true)
                SensorSetting.WEATHER -> current.copy(weatherPaused = false, hasWeatherConsent = true)
                SensorSetting.LOCATION -> current.copy(locationPaused = false, hasLocationConsent = true)
                SensorSetting.LOCK -> current
            }
        }
        if (currentAccountUid() != accountUid) return
        val updatedPauses = appPreferencesRepository.globalSensorPauses.value
        localSensorPrefs = localSensorPrefs.copy(
            globalPauses = updatedPauses,
            hasWeatherDecision = updatedPauses.hasWeatherConsent || updatedPauses.weatherPaused,
        )
        refreshSensorControls()
    }

    private fun requestAccessAndEnable(setting: SensorSetting, groupId: String) {
        val pauses = currentSensorPreferences().globalPauses
        if (isGloballyPaused(setting, pauses) || !hasExplicitConsent(setting, pauses)) {
            pendingSensorEnable = null
            return
        }
        when (val access = sensorAccessProvider.accessFor(setting)) {
            SensorAccess.AUTHORIZED -> {
                pendingSensorEnable = null
                applyGroupSettingChange(groupId, setting, enabled = true)
            }
            SensorAccess.NOT_DETERMINED, SensorAccess.DENIED -> {
                val uid = currentAccountUid() ?: return
                pendingSensorEnable = PendingSensorEnable(
                    accountUid = uid,
                    groupId = groupId,
                    setting = setting,
                    kind = if (access == SensorAccess.DENIED) {
                        PendingSensorPromptKind.APP_SETTINGS
                    } else {
                        PendingSensorPromptKind.RUNTIME_PERMISSION
                    },
                )
                _effects.trySend(
                    if (access == SensorAccess.DENIED) {
                        CameraTransientEffect.OpenAppSettings
                    } else {
                        CameraTransientEffect.RequestSensorPermission(setting)
                    },
                )
            }
            SensorAccess.UNAVAILABLE -> pendingSensorEnable = null
        }
    }

    private fun enablePendingSensorIfAuthorized() {
        val pending = pendingSensorEnable ?: return
        // Single-use state: always consume on the first permission callback or settings-return resume.
        pendingSensorEnable = null
        if (pending.accountUid != currentAccountUid() || _uiState.value.groups.none { it.id == pending.groupId }) {
            return
        }
        val pauses = currentSensorPreferences().globalPauses
        if (isGloballyPaused(pending.setting, pauses) || !hasExplicitConsent(pending.setting, pauses)) {
            return
        }
        if (sensorAccessProvider.accessFor(pending.setting) == SensorAccess.AUTHORIZED) {
            applyGroupSettingChange(pending.groupId, pending.setting, enabled = true)
        }
    }

    private fun refreshSensorControls() {
        val groups = _uiState.value.groups
        val prefs = currentSensorPreferences()
        val pauses = prefs.globalPauses
        val motionAvailable = sensorAccessProvider.isMotionHardwareAvailable()
        val motionAccess = sensorAccessProvider.accessFor(SensorSetting.MOTION)
        val locationAccess = sensorAccessProvider.accessFor(SensorSetting.LOCATION)
        val weatherAccess = sensorAccessProvider.accessFor(SensorSetting.WEATHER)

        val motionAllowed = !pauses.motionPaused && pauses.hasMotionConsent && motionAccess == SensorAccess.AUTHORIZED
        val weatherAllowed = !pauses.weatherPaused && pauses.hasWeatherConsent && weatherAccess == SensorAccess.AUTHORIZED
        val locationAllowed = !pauses.locationPaused && pauses.hasLocationConsent && locationAccess == SensorAccess.AUTHORIZED

        val motionControl = CameraSensorControlState(
            setting = SensorSetting.MOTION,
            isEnabled = groups.isNotEmpty() && motionAvailable && !pauses.motionPaused,
            isAllowed = motionAllowed,
            groups = groups,
            enabledGroupIds = prefs.activeGroupsFor(SensorSetting.MOTION),
        )
        val weatherControl = CameraSensorControlState(
            setting = SensorSetting.WEATHER,
            isEnabled = groups.isNotEmpty() && !pauses.weatherPaused,
            isAllowed = weatherAllowed,
            groups = groups,
            enabledGroupIds = prefs.activeGroupsFor(SensorSetting.WEATHER),
        )
        val locationControl = CameraSensorControlState(
            setting = SensorSetting.LOCATION,
            isEnabled = groups.isNotEmpty() && !pauses.locationPaused,
            isAllowed = locationAllowed,
            groups = groups,
            enabledGroupIds = prefs.activeGroupsFor(SensorSetting.LOCATION),
        )
        _uiState.update {
            it.copy(
                sensorPreferences = prefs,
                motionControl = motionControl,
                weatherControl = weatherControl,
                locationControl = locationControl,
            )
        }
    }

    private fun freezeSensorResult(groupId: String, nowEpochMs: Long): CaptureSensorsResult {
        val liveGlobalPauses = appPreferencesRepository.globalSensorPauses.value
        val prefs = currentSensorPreferences()
        val coordinator = sensorCoordinator
        if (coordinator != null) {
            return coordinator.createCaptureResult(
                groupId = groupId,
                preferences = prefs,
                globalPauses = liveGlobalPauses,
                nowEpochMs = nowEpochMs,
            )
        }
        val selection = prefs.snapshotFor(groupId, liveGlobalPauses)
        val activity = if (selection.includeMotion) motionSensor?.current else null
        val reading = if (selection.includeLocation) locationSensor?.freshLocation(nowEpochMs) else null
        val fix = reading?.fix
        val placeName = reading?.placeName?.trim()?.takeIf { it.isNotEmpty() }
        val weatherArea = if (selection.includeWeather) {
            locationSensor?.resolveWeatherArea(nowEpochMs)
        } else {
            null
        }
        return CaptureSensorsResult(
            snapshot = CaptureSensorSnapshot(
                activity = activity,
                latitude = fix?.latitude,
                longitude = fix?.longitude,
                placeName = placeName,
                weatherArea = weatherArea,
                capturedAtEpochMs = nowEpochMs,
            ),
            keepsEdits = selection.keepEdits,
        )
    }

    private fun buildPlaybackMetadata(
        group: FlashGroup,
        snapshot: CaptureSensorSnapshot,
        includeMusic: Boolean,
    ): PlaybackMetadata {
        val user = userRepository.currentUser.value
        val base = PlaybackMetadata(
            senderName = user?.displayName.senderDisplayName()
                ?: group.members.firstOrNull { it.uid == user?.uid }?.displayName.senderDisplayName(),
            senderUid = user?.uid,
            groupId = group.id,
            groupName = group.name,
            capturedAtEpochMs = snapshot.capturedAtEpochMs,
            latitude = snapshot.latitude,
            longitude = snapshot.longitude,
            placeName = snapshot.placeName,
            activity = snapshot.activity,
            weatherArea = snapshot.weatherArea,
        )
        return if (includeMusic) {
            musicCoordinator?.applyMusicToMetadata(base) ?: base
        } else {
            FlashpaperMetadataCodec.stripPhotoMusicMetadata(base)
        }
    }

    private suspend fun emitCaptureFlight(
        sendId: String,
        recipientGroupId: String,
        mediaType: CaptureMediaType,
        editState: CameraEditState,
        hasWatermark: Boolean,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        reduceMotion: Boolean,
        decodeThumbnail: suspend () -> Bitmap?,
    ) {
        if (activeFlightSendId != sendId || !cancelSendController.isPending(sendId)) return
        var thumbnail: Bitmap? = null
        var watermark: Bitmap? = null
        var ownershipTransferred = false
        try {
            val (flightW, flightH) = computeFlightWatermarkSize(previewWidthPx, previewHeightPx)
            coroutineScope {
                val thumbnailDeferred = async {
                    decodeThumbnail().also { decoded -> thumbnail = decoded }
                }
                val watermarkDeferred = if (!reduceMotion && hasWatermark && flightW > 0 && flightH > 0) {
                    async {
                        mediaProcessingLimiter.withPermit {
                            mediaProcessor.renderWatermarkBitmap(
                                editState = editState,
                                previewWidthPx = flightW,
                                previewHeightPx = flightH,
                                referenceWidthDp = previewWidthDp,
                            )
                        }.also { rendered -> watermark = rendered }
                    }
                } else {
                    null
                }
                thumbnailDeferred.await()
                watermarkDeferred?.await()
            }
            val event = CaptureFlightEvent(
                sendId = sendId,
                recipientGroupId = recipientGroupId,
                thumbnailBitmap = thumbnail,
                watermarkBitmap = watermark,
                mediaType = mediaType,
                createdAtMs = epochClockMs(),
            )
            emitFlightIfCurrent(event)
            ownershipTransferred = true
        } finally {
            if (!ownershipTransferred) {
                CaptureFlightResourceLease(thumbnail, watermark) { bitmap ->
                    if (!bitmap.isRecycled) bitmap.recycle()
                }.release()
            }
        }
    }

    private fun beginFlightSlot(sendId: String) {
        activeFlightSendId = sendId
        var displacedFlight: CaptureFlightEvent? = null
        _uiState.update { state ->
            displacedFlight = state.activeFlight
            if (state.activeFlight == null) state else state.copy(activeFlight = null)
        }
        releaseFlightIfNotRendering(displacedFlight)
    }

    private fun emitFlightIfCurrent(event: CaptureFlightEvent) {
        if (activeFlightSendId != event.sendId) {
            event.resourceLease.release()
            return
        }
        flightEvents[event.sendId] = event
        _uiState.update { state -> state.copy(activeFlight = event) }
    }

    private fun buildOutboxFile(prefix: String, extension: String): File =
        File(tempDirectory, cameraOutboxFileName(prefix, extension, epochClockMs()))

    @Synchronized
    private fun ensureOutboxDirectorySync() {
        if (!tempDirectory.isDirectory) {
            outboxDirectoryReady = false
            if (!tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
                throw IOException("Could not create capture outbox directory.")
            }
        }
        if (!tempDirectory.isDirectory || !tempDirectory.canWrite()) {
            outboxDirectoryReady = false
            throw IOException("Capture outbox directory is unavailable.")
        }
        outboxDirectoryReady = true
    }

    private suspend fun ensureOutboxDirectory() {
        withContext(ioDispatcher) {
            ensureOutboxDirectorySync()
        }
    }

    private suspend fun createOutboxFile(prefix: String, extension: String): File =
        withContext(ioDispatcher) {
            ensureOutboxDirectorySync()
            buildOutboxFile(prefix, extension)
        }

    private fun cleanupFiles(files: List<File>) {
        if (files.isEmpty()) return
        val snapshot = files.toList()
        if (viewModelScope.isActive) {
            viewModelScope.launch(ioDispatcher) {
                deleteFilesQuietly(snapshot)
            }
        } else {
            CoroutineScope(ioDispatcher).launch {
                deleteFilesQuietly(snapshot)
            }
        }
    }

    private fun deleteFilesQuietly(files: List<File>) {
        files.forEach { file ->
            runCatching { if (file.exists()) file.delete() }
        }
    }

    private fun currentAccountUid(): String? =
        (userRepository.currentUser.value?.uid ?: initialAccountUid)
            ?.trim()
            ?.takeIf(GroupCapturePreferencesStore::isEligibleLegacyOwnerUid)

    private fun currentSensorPreferences(): GroupCapturePreferences {
        val liveGlobalPauses = appPreferencesRepository.globalSensorPauses.value
        return if (localSensorPrefs.globalPauses == liveGlobalPauses) {
            localSensorPrefs
        } else {
            localSensorPrefs.copy(
                globalPauses = liveGlobalPauses,
                hasWeatherDecision = localSensorPrefs.hasWeatherDecision ||
                    liveGlobalPauses.hasWeatherConsent ||
                    liveGlobalPauses.weatherPaused,
            )
        }
    }

    private fun computeTopLeftNavMode(
        editState: CameraEditState,
        isActivelyDrawingStroke: Boolean,
    ): TopLeftNavMode = when {
        !editState.isEditing -> TopLeftNavMode.MENU
        !editState.isWatermarkClean || isActivelyDrawingStroke -> TopLeftNavMode.CLEAR
        else -> TopLeftNavMode.NONE
    }

    override fun onCleared() {
        super.onCleared()
        inboxSyncJob?.cancel()
        toastDismissJob?.cancel()
        sensorPrefsJob?.cancel()
        sensorSyncJob?.cancel()
        activeRecording?.let { session ->
            session.cameraController?.stopRecording()
            cancelSendController.failSend(session.sendId)
            releaseSoundtrackLease(session)
            cleanupFiles(listOf(session.rawFile))
            activeRecording = null
        }
        cancelSendController.cancelAll()
        flightEvents.values.forEach { it.resourceLease.release() }
        flightEvents.clear()
        renderingFlightIds.clear()
        sensorCoordinator?.onCameraBackgrounded() ?: motionSensor?.stop()
    }

    /**
     * Compose-friendly `ViewModelProvider.Factory` for Wave-4 `:app` dependency injection.
     */
    class Factory(
        private val groupRepository: GroupRepository,
        private val messageRepository: MessageRepository,
        private val userRepository: UserRepository,
        private val appPreferencesRepository: AppPreferencesRepository,
        private val savedTapRepository: SavedTapRepository? = null,
        private val reachabilityMonitor: ReachabilityMonitor? = null,
        private val haptics: HapticsEngine? = null,
        private val sensorPreferencesStore: GroupCapturePreferencesStore? = null,
        private val sensorCoordinator: CaptureSensorCoordinator? = null,
        private val motionSensor: MotionSensor? = null,
        private val locationSensor: LocationSensor? = null,
        private val musicCoordinator: MusicProviderCoordinator? = null,
        private val sensorAccessProvider: SensorAccessProvider = AlwaysAuthorizedSensorAccessProvider,
        private val mediaProcessor: CaptureMediaProcessor = PassThroughCaptureMediaProcessor,
        private val autoSaver: CaptureAutoSaver? = null,
        private val tempDirectory: File = File(System.getProperty("java.io.tmpdir") ?: ".", "flashpaper_outbox"),
        private val initialAccountUid: String? = null,
        private val onAcquireSoundtrackLease: (Uri) -> Unit = VideoSoundtrack::acquireExportUse,
        private val onReleaseSoundtrackLease: (Uri) -> Unit = {},
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(CameraViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return CameraViewModel(
                groupRepository = groupRepository,
                messageRepository = messageRepository,
                userRepository = userRepository,
                appPreferencesRepository = appPreferencesRepository,
                savedTapRepository = savedTapRepository,
                reachabilityMonitor = reachabilityMonitor,
                haptics = haptics,
                sensorPreferencesStore = sensorPreferencesStore,
                sensorCoordinator = sensorCoordinator,
                motionSensor = motionSensor,
                locationSensor = locationSensor,
                musicCoordinator = musicCoordinator,
                sensorAccessProvider = sensorAccessProvider,
                mediaProcessor = mediaProcessor,
                autoSaver = autoSaver,
                tempDirectory = tempDirectory,
                initialAccountUid = initialAccountUid,
                onAcquireSoundtrackLease = onAcquireSoundtrackLease,
                onReleaseSoundtrackLease = onReleaseSoundtrackLease,
            ) as T
        }
    }

    companion object {
        const val INBOX_SYNC_INTERVAL_MS: Long = 15_000L
        const val STATUS_TOAST_DURATION_MS: Long = 4_000L

        internal fun computeOffscreenWatermarkSize(
            previewWidthPx: Int,
            previewHeightPx: Int,
        ): Pair<Int, Int> {
            if (previewWidthPx <= 0 || previewHeightPx <= 0) return 1080 to 1920
            val upscale = maxOf(
                1f,
                1080f / previewWidthPx.toFloat(),
                1920f / previewHeightPx.toFloat(),
            )
            val maxScale = minOf(
                MAX_EDITOR_BITMAP_DIMENSION_PX.toFloat() / previewWidthPx.toFloat(),
                MAX_EDITOR_BITMAP_DIMENSION_PX.toFloat() / captureCanvasHeightPx(previewWidthPx, previewHeightPx),
            )
            val scale = minOf(upscale, maxScale)
            return (previewWidthPx * scale).roundToInt().coerceIn(1, MAX_EDITOR_BITMAP_DIMENSION_PX) to
                (previewHeightPx * scale).roundToInt().coerceIn(1, MAX_EDITOR_BITMAP_DIMENSION_PX)
        }

        internal fun computeFlightWatermarkSize(
            previewWidthPx: Int,
            previewHeightPx: Int,
            maxDimensionPx: Int = CaptureFlightMath.MAX_THUMBNAIL_DIMENSION_PX,
        ): Pair<Int, Int> {
            if (previewWidthPx <= 0 || previewHeightPx <= 0) return 0 to 0
            val longest = maxOf(previewWidthPx, previewHeightPx)
            if (longest <= maxDimensionPx) return previewWidthPx to previewHeightPx
            val scale = maxDimensionPx.toFloat() / longest.toFloat()
            val targetW = (previewWidthPx * scale).roundToInt().coerceAtLeast(1)
            val targetH = (previewHeightPx * scale).roundToInt().coerceAtLeast(1)
            return targetW to targetH
        }

        internal fun hasExplicitConsent(setting: SensorSetting, pauses: GlobalSensorPauses): Boolean =
            when (setting) {
                SensorSetting.LOCK -> true
                SensorSetting.MOTION -> pauses.hasMotionConsent
                SensorSetting.WEATHER -> pauses.hasWeatherConsent
                SensorSetting.LOCATION -> pauses.hasLocationConsent
            }

        internal fun isGloballyPaused(setting: SensorSetting, pauses: GlobalSensorPauses): Boolean =
            when (setting) {
                SensorSetting.LOCK -> false
                SensorSetting.MOTION -> pauses.motionPaused
                SensorSetting.WEATHER -> pauses.weatherPaused
                SensorSetting.LOCATION -> pauses.locationPaused
            }

    }
}

object AlwaysAuthorizedSensorAccessProvider : SensorAccessProvider {
    override fun accessFor(setting: SensorSetting): SensorAccess = SensorAccess.AUTHORIZED
    override fun isMotionHardwareAvailable(): Boolean = true
}

object PassThroughCaptureMediaProcessor : CaptureMediaProcessor {
    override suspend fun decodePhotoThumbnail(file: File, reduceMotion: Boolean): Bitmap? = null
    override suspend fun decodeVideoThumbnail(file: File, durationMs: Long, reduceMotion: Boolean): Bitmap? = null
    override suspend fun renderWatermarkBitmap(
        editState: CameraEditState,
        previewWidthPx: Int,
        previewHeightPx: Int,
        referenceWidthDp: Float,
    ): Bitmap? = null

    override suspend fun preparePhotoForSend(
        rawPhotoFile: File,
        outputFile: File,
        editState: CameraEditState,
        hasWatermark: Boolean,
        previewWidthPx: Int,
        previewHeightPx: Int,
        previewWidthDp: Float,
        metadata: PlaybackMetadata,
    ): Result<File> = runCatching {
        if (rawPhotoFile.exists() && rawPhotoFile.absolutePath != outputFile.absolutePath) {
            outputFile.parentFile?.mkdirs()
            rawPhotoFile.copyTo(outputFile, overwrite = true)
            outputFile
        } else {
            rawPhotoFile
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
    ): Result<File> = runCatching { rawVideoFile }
}
