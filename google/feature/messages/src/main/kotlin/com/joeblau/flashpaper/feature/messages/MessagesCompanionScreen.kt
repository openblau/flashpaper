package com.joeblau.flashpaper.feature.messages

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.camera.CameraPreviewSurface
import com.joeblau.flashpaper.core.camera.CameraZoomCommand
import com.joeblau.flashpaper.core.camera.CaptureFraming
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.camera.RecordingMeterBar
import com.joeblau.flashpaper.core.camera.rememberCameraPreviewState
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.CameraEditorDock
import com.joeblau.flashpaper.core.editor.CameraEditorPanelMetrics
import com.joeblau.flashpaper.core.editor.CameraEditorToolOrdering
import com.joeblau.flashpaper.core.editor.DEFAULT_DRAWING_REFERENCE_WIDTH_DP
import com.joeblau.flashpaper.core.editor.DrawingCanvasView
import com.joeblau.flashpaper.core.editor.DrawingState
import com.joeblau.flashpaper.core.editor.FloatingGlassControlButton
import com.joeblau.flashpaper.core.editor.TextOverlayCanvas
import com.joeblau.flashpaper.core.editor.TextOverlayState
import com.joeblau.flashpaper.core.editor.renderWatermarkToBitmap
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val PreviewBottomFadeBrush = Brush.verticalGradient(
    colors = listOf(
        Color.Transparent,
        Color.Black.copy(alpha = 0.4f),
    ),
)

/**
 * Renders the Messages companion watermark bitmap for [mediaType] with 1:1 Apple parity:
 * - Freehand drawing strokes + `36sp` centered caption + optional `"♫  <song>"` badge.
 * - Photo places song at **top center** (`songAtBottom = false`); video places song at
 *   **bottom center** (`songAtBottom = true`).
 * - Returns `null` when the draft has no edits (enabling strict zero-reencode video fast path).
 */
fun renderMessagesWatermarkBitmap(
    editor: FlashEditorDraftState,
    mediaType: CaptureMediaType,
    canvasWidthPx: Int,
    canvasHeightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
): Bitmap? {
    if (!editor.hasAnyEdits || canvasWidthPx <= 0 || canvasHeightPx <= 0) return null
    val constrainedEditState = editor.editState.updateText { text ->
        text.copy(
            fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
            maxLines = FlashEditorDraftState.MAX_CAPTION_LINES,
        )
    }
    return renderWatermarkToBitmap(
        editState = constrainedEditState,
        widthPx = canvasWidthPx,
        heightPx = canvasHeightPx,
        referenceWidthDp = referenceWidthDp,
        songBadgeText = editor.selectedSong,
        songAtBottom = FlashSongPlacement.isSongAtBottom(mediaType),
    )
}

/** Raw keyboard geometry sample: usable IME width, IME bottom inset and nav-bar inset, in dp. */
internal data class KeyboardGeometrySample(
    val imeWidthDp: Float?,
    val imeHeightDp: Float,
    val navBarDp: Float,
)

/**
 * #104 (C0518): commits keyboard geometry only once it has stopped changing for [settleMs] and
 * passes the docked full-width filter, so IME animation frames are never committed as the
 * measured keyboard size.
 */
@OptIn(FlowPreview::class)
internal suspend fun Flow<KeyboardGeometrySample>.collectSettledKeyboardMeasurements(
    viewportWidthDp: Float,
    settleMs: Long = FlashMediaGeometry.KEYBOARD_SETTLE_MS,
    onCommit: (imeWidthDp: Float, imeHeightDp: Float) -> Unit,
) {
    distinctUntilChanged()
        .debounce(settleMs)
        .collect { sample ->
            val imeWidthDp = sample.imeWidthDp ?: return@collect
            if (CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                    viewportWidthDp = viewportWidthDp,
                    imeWidthDp = imeWidthDp,
                    imeHeightDp = sample.imeHeightDp,
                    bottomInsetDp = sample.navBarDp,
                )
            ) {
                onCommit(imeWidthDp, sample.imeHeightDp)
            }
        }
}

internal fun activateShutterAccessibility(
    isRecording: Boolean,
    onPressDown: () -> Boolean,
    onTakePhoto: () -> Unit,
    onStopRecording: () -> Unit,
): Boolean {
    if (isRecording) {
        onStopRecording()
        return true
    }
    if (!onPressDown()) return false
    onTakePhoto()
    return true
}

internal fun stopRecordingForPreviewLoss(
    previewAvailable: Boolean,
    isRecording: Boolean,
    stopRecording: () -> Unit,
) {
    if (!previewAvailable && isRecording) stopRecording()
}

/**
 * One shutter press: after [holdThresholdMs] it begins video through [onHoldBeginVideo], which
 * may suspend while draft storage initializes. [release] decides between photo, cancel, and
 * stopping video.
 *
 * #104 (C0520): a clean release that arrives while the hold start is still pending must not
 * cancel it. It waits for the start to finish, then stops the recording that just started.
 */
internal class ShutterPressSession(
    private val scope: CoroutineScope,
    holdThresholdMs: Long,
    onHoldBeginVideo: suspend () -> Boolean,
) {
    private var holdAttempted = false
    private var startedVideo = false
    private var holdJob: Job? = scope.launch {
        delay(holdThresholdMs)
        holdAttempted = true
        startedVideo = onHoldBeginVideo()
    }

    fun release(
        endedCleanly: Boolean,
        onTapPhoto: () -> Unit,
        onReleaseVideo: () -> Unit,
        onCancelPress: () -> Unit,
    ) {
        val job = holdJob ?: return
        holdJob = null
        if (endedCleanly && holdAttempted && !job.isCompleted) {
            scope.launch {
                job.join()
                if (startedVideo) onReleaseVideo()
            }
            return
        }
        job.cancel()
        when {
            !endedCleanly -> onCancelPress()
            startedVideo -> onReleaseVideo()
            !holdAttempted -> onTapPhoto()
        }
    }
}

/**
 * Complete standalone zero-auth Android Messaging Companion UI mirroring
 * `FlashCamera.swift` + `FlashEditor.swift` + `FlashMusicPanel.swift` + `FlashViewer.swift` 1:1.
 *
 * - Compact mode: full-bleed camera preview + 58dp circular bottom shutter.
 * - Expanded mode: aspect-fill camera preview + drawing/caption/song overlay above a 34dp-rounded
 *   full-area capture card (`Tap for photo · Hold for video`) + right-edge floating tools stack
 *   (Text, Music, Draw) + top-left Clear edits + top-right Collapse/Expand toggle.
 * - Tap shutter (< 250ms) = photo; Hold (>= 250ms) = up to 10s video with audio, simultaneous
 *   hold-and-slide vertical logarithmic zoom, and shared pulsing crimson `RecordingMeterBar`.
 * - Shared `CameraEditorDock` with `musicLabel = "Music"`, `TextOverlayCanvas` (`36sp`, max 4 lines),
 *   `DrawingCanvasView`, and zero-auth `FlashMusicPanel`.
 */
@Composable
fun MessagesCompanionScreen(
    coordinator: MessagesCompanionCoordinator,
    cameraController: FlashCameraController,
    onCaptureReady: (media: FlashMedia, previewSizePx: IntSize, referenceWidthDp: Float) -> Unit,
    onRequestCameraPermission: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenMusicAccessSettings: () -> Unit,
    onRetryCameraStart: () -> Unit,
    onRetryFailedInsert: (media: FlashMedia, previewSizePx: IntSize, referenceWidthDp: Float) -> Unit,
    hasCameraHardware: () -> Boolean = { true },
    hasCameraPermission: () -> Boolean = { true },
    isCameraPermissionDeniedPermanently: () -> Boolean = { false },
    hasAudioPermission: () -> Boolean,
    createDraftFiles: () -> FlashDraftFiles,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val uiState by coordinator.uiState.collectAsStateWithLifecycle()
    val cameraState by cameraController.state.collectAsStateWithLifecycle()
    val previewState = rememberCameraPreviewState(haptics = haptics)

    var previewSizePx by remember { mutableStateOf(IntSize.Zero) }
    val lastViewportWidthDp = remember { floatArrayOf(DEFAULT_DRAWING_REFERENCE_WIDTH_DP) }
    var stoppedRecordingGeometry by remember { mutableStateOf<Pair<IntSize, Float>?>(null) }
    var measuredImeHeightDp by remember { mutableStateOf<Float?>(null) }
    var measuredImeWidthDp by remember { mutableStateOf<Float?>(null) }
    var measuredImeViewportHeightDp by remember { mutableStateOf<Float?>(null) }
    var musicPanelState by remember {
        mutableStateOf(
            FlashMusicPanelUiState(
                selectedSong = uiState.editor.selectedSong,
            ),
        )
    }

    val latestOnCaptureReady by rememberUpdatedState(onCaptureReady)
    val latestHasAudioPermission by rememberUpdatedState(hasAudioPermission)
    val latestCreateDraftFiles by rememberUpdatedState(createDraftFiles)

    val imeInsets = WindowInsets.ime
    val navBarInsets = WindowInsets.navigationBars

    // Sync live CameraX binding availability into coordinator state machine, strictly verifying
    // that the active CameraX binding belongs to the current cameraGeneration (not a prior one).
    LaunchedEffect(
        cameraState.isBound,
        cameraState.boundSessionKey,
        uiState.cameraSessionActive,
        uiState.cameraGeneration,
    ) {
        val generation = uiState.cameraGeneration
        val previewAvailable = cameraState.isBound &&
            cameraState.boundSessionKey == generation &&
            uiState.cameraSessionActive &&
            generation != null
        stopRecordingForPreviewLoss(
            previewAvailable = previewAvailable,
            isRecording = coordinator.uiState.value.isRecording,
            stopRecording = {
                stoppedRecordingGeometry = previewSizePx to lastViewportWidthDp[0]
                coordinator.onRecordingStopping()
                cameraController.stopRecording()
            },
        )
        coordinator.onPreviewAvailabilityChanged(available = previewAvailable, generation = generation)
    }

    // 3-second startup timeout -> "The camera hasn’t started yet." + "Try Camera Again"
    LaunchedEffect(uiState.cameraSessionActive, uiState.cameraReady, uiState.cameraGeneration) {
        val generation = coordinator.currentCameraGeneration
        if (uiState.cameraSessionActive && !uiState.cameraReady && generation != null) {
            delay(MessagesCompanionCoordinator.CAMERA_STARTUP_TIMEOUT_MS)
            coordinator.onCameraStartupTimeout(generation)
        }
    }

    // Offload MediaSession/NotificationListener reads onto Dispatchers.IO.
    fun refreshNowPlayingAsync() {
        scope.launch {
            val (access, candidate) = withContext(Dispatchers.IO) {
                val hasAccess = FlashMusicNowPlayingReader.hasAccess(context)
                val track = if (hasAccess) FlashMusicNowPlayingReader.readNowPlaying(context) else null
                hasAccess to track
            }
            musicPanelState = FlashMusicPanelUiState(
                selectedSong = coordinator.uiState.value.editor.selectedSong,
                hasMusicAccess = access,
                candidate = candidate,
            )
        }
    }

    LaunchedEffect(uiState.editor.activeTool, uiState.editor.selectedSong) {
        if (uiState.editor.activeTool == CameraEditorTool.MUSIC) {
            refreshNowPlayingAsync()
        } else {
            musicPanelState = musicPanelState.copy(selectedSong = uiState.editor.selectedSong)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && coordinator.uiState.value.editor.activeTool == CameraEditorTool.MUSIC) {
                refreshNowPlayingAsync()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Capture helpers wired directly to FlashCameraController
    fun capturePhoto(referenceWidthDp: Float) {
        if (uiState.pickerFilter == PickerMediaFilter.VIDEO_ONLY) {
            coordinator.onShutterCancelled()
            coordinator.report("Hold the shutter to record a video flash.")
            return
        }
        val captureSession = coordinator.currentCaptureSession()
        val currentState = coordinator.uiState.value
        if (!cameraState.isBound ||
            cameraState.boundSessionKey != captureSession?.cameraGeneration ||
            captureSession == null ||
            !coordinator.isCaptureSessionActive(captureSession) ||
            currentState.isFinalizingRecording ||
            currentState.isRecording
        ) {
            coordinator.onPhotoCaptureFailed("The camera is temporarily unavailable.")
            return
        }
        val capturePreviewSizePx = previewSizePx
        val captureHasEdits = currentState.editor.hasAnyEdits
        coordinator.onPhotoCaptureStarted()
        scope.launch {
            var handedOffToInsert = false
            try {
                val files = try {
                    withContext(Dispatchers.IO) { latestCreateDraftFiles() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    if (coordinator.isCaptureSessionActive(captureSession)) {
                        coordinator.onPhotoCaptureFailed("Free up some storage and try again.")
                    }
                    return@launch
                }
                if (!coordinator.isCaptureSessionActive(captureSession) || !coordinator.uiState.value.cameraReady) {
                    withContext(Dispatchers.IO) { files.cleanup() }
                    return@launch
                }
                val rawResult = cameraController.takePhoto(
                    outputFile = files.photoFile,
                    resetZoomAnimated = true,
                )
                rawResult.fold(
                    onSuccess = { capturedFile ->
                        // Unedited photos center-crop once here to match live preview aspect ratio;
                        // edited photos stay full 9:16 so applyWatermark performs the single crop-match.
                        val normalized = FlashMediaCompositor.normalizePhotoFile(
                            sourceFile = capturedFile,
                            destination = files.photoFile,
                            cropCanvasWidthPx = if (captureHasEdits) 0 else capturePreviewSizePx.width,
                            cropCanvasHeightPx = if (captureHasEdits) 0 else capturePreviewSizePx.height,
                        )
                        normalized.fold(
                            onSuccess = normalizedSuccess@{ cleanFile ->
                                if (!coordinator.isCaptureSessionActive(captureSession)) {
                                    withContext(Dispatchers.IO) { files.cleanup() }
                                    return@normalizedSuccess
                                }
                                handedOffToInsert = true
                                latestOnCaptureReady(
                                    FlashMedia.Photo(file = cleanFile, draftFiles = files),
                                    capturePreviewSizePx,
                                    referenceWidthDp,
                                )
                            },
                            onFailure = {
                                withContext(Dispatchers.IO) { files.cleanup() }
                                if (coordinator.isCaptureSessionActive(captureSession)) {
                                    coordinator.onPhotoCaptureFailed("Couldn’t take this photo. Try again.")
                                }
                            },
                        )
                    },
                    onFailure = {
                        withContext(Dispatchers.IO) { files.cleanup() }
                        if (coordinator.isCaptureSessionActive(captureSession)) {
                            coordinator.onPhotoCaptureFailed("Couldn’t take this photo. Try again.")
                        }
                    },
                )
            } finally {
                if (!handedOffToInsert) {
                    coordinator.clearPhotoCaptureInFlight(captureSession)
                }
            }
        }
    }

    suspend fun startVideoRecording(referenceWidthDp: Float): Boolean {
        if (uiState.pickerFilter == PickerMediaFilter.PHOTO_ONLY) {
            coordinator.onShutterCancelled()
            coordinator.report("Tap the shutter to take a photo flash.")
            return false
        }
        if (!latestHasAudioPermission()) {
            coordinator.onShutterCancelled()
            cameraController.discardPrimedRecording()
            onRequestAudioPermission()
            return false
        }
        val captureSession = coordinator.currentCaptureSession()
        val stateNow = coordinator.uiState.value
        if (captureSession == null ||
            !coordinator.isCaptureSessionActive(captureSession) ||
            stateNow.isRecording ||
            stateNow.isFinalizingRecording ||
            cameraController.state.value.isRecording
        ) {
            coordinator.onShutterCancelled()
            cameraController.discardPrimedRecording()
            return false
        }
        val files = try {
            withContext(Dispatchers.IO) { latestCreateDraftFiles() }
        } catch (cancelled: CancellationException) {
            coordinator.onShutterCancelled()
            cameraController.discardPrimedRecording()
            throw cancelled
        } catch (_: Throwable) {
            if (coordinator.isCaptureSessionActive(captureSession)) {
                coordinator.onShutterCancelled()
                coordinator.report("Free up some storage and try again.")
            }
            return false
        }
        val stateAfterDir = coordinator.uiState.value
        if (!coordinator.isCaptureSessionActive(captureSession) ||
            !stateAfterDir.cameraReady ||
            stateAfterDir.isRecording ||
            stateAfterDir.isFinalizingRecording ||
            cameraController.state.value.isRecording
        ) {
            withContext(Dispatchers.IO) { files.cleanup() }
            return false
        }
        stoppedRecordingGeometry = null
        coordinator.onRecordingStarted()
        val started = cameraController.startRecording(
            outputFile = files.recordingFile,
            withAudio = true,
            resetZoomOnStopAnimated = true,
        ) { result ->
            val snapshotGeometry = stoppedRecordingGeometry
            stoppedRecordingGeometry = null
            if (!coordinator.isCaptureSessionActive(captureSession)) {
                scope.launch(Dispatchers.IO) { files.cleanup() }
                if (coordinator.uiState.value.isFinalizingRecording) {
                    coordinator.onRecordingStopped()
                }
                return@startRecording
            }
            if (coordinator.uiState.value.isRecording) {
                // Automatic 10s duration-cap stop where stopVideoRecording wasn't invoked by finger-up.
                coordinator.onRecordingStopping()
            }
            result.fold(
                onSuccess = {
                    latestOnCaptureReady(
                        FlashMedia.Video(files = files),
                        snapshotGeometry?.first ?: previewSizePx,
                        snapshotGeometry?.second ?: referenceWidthDp,
                    )
                },
                onFailure = {
                    scope.launch(Dispatchers.IO) { files.cleanup() }
                    coordinator.onRecordingFailed("Couldn’t record the video. Try again.")
                },
            )
        }
        if (!started) {
            scope.launch(Dispatchers.IO) { files.cleanup() }
            val current = coordinator.uiState.value
            if (coordinator.isCaptureSessionActive(captureSession) &&
                (current.isRecording || current.isFinalizingRecording)
            ) {
                coordinator.onRecordingFailed("Couldn’t record the video. Try again.")
            }
        }
        return started
    }

    fun stopVideoRecording() {
        if (!coordinator.uiState.value.isRecording) return
        stoppedRecordingGeometry = previewSizePx to lastViewportWidthDp[0]
        coordinator.onRecordingStopping()
        cameraController.stopRecording()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val viewerState = uiState.viewer
        if (viewerState != null) {
            // Coordinator already dispatches HapticCue.TAP on viewer actions; pass haptics = null to avoid double-firing.
            FlashViewerScreen(
                state = viewerState,
                onTogglePlayback = { coordinator.toggleViewerPlayback() },
                onPause = { coordinator.pauseViewer() },
                onPlaybackEnded = { coordinator.onViewerPlaybackEnded() },
                onClose = { coordinator.onViewerClose() },
                onFlashBack = {
                    coordinator.onViewerFlashBack(
                        hasCameraHardware = hasCameraHardware(),
                        hasCameraPermission = hasCameraPermission(),
                        cameraPermissionDeniedPermanently = isCameraPermissionDeniedPermanently(),
                    )
                },
                haptics = null,
                onMediaUnavailable = { coordinator.replyInConversation() },
            )
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
            ) {
                val viewportWidthDp = maxWidth.value
                val viewportHeightDp = maxHeight.value
                SideEffect {
                    lastViewportWidthDp[0] = viewportWidthDp
                }

                LaunchedEffect(
                    uiState.editor.activeTool,
                    imeInsets,
                    density,
                    layoutDirection,
                    viewportWidthDp,
                    viewportHeightDp,
                ) {
                    if (uiState.editor.activeTool != CameraEditorTool.TEXT) return@LaunchedEffect
                    snapshotFlow {
                        with(density) {
                            val imeLeftDp = imeInsets.getLeft(this, layoutDirection).toDp().value
                            val imeRightDp = imeInsets.getRight(this, layoutDirection).toDp().value
                            KeyboardGeometrySample(
                                imeWidthDp = CameraEditorPanelMetrics.usableKeyboardWidthDp(
                                    viewportWidthDp = viewportWidthDp,
                                    imeLeftDp = imeLeftDp,
                                    imeRightDp = imeRightDp,
                                ),
                                imeHeightDp = imeInsets.getBottom(this).toDp().value,
                                navBarDp = navBarInsets.getBottom(this).toDp().value,
                            )
                        }
                    }.collectSettledKeyboardMeasurements(viewportWidthDp) { imeWidthDp, imeHeightDp ->
                        measuredImeHeightDp = imeHeightDp
                        measuredImeWidthDp = imeWidthDp
                        measuredImeViewportHeightDp = viewportHeightDp
                    }
                }

                val previewHeightDp = if (uiState.isExpanded) {
                    FlashMediaGeometry.computeExpandedPreviewHeightDp(
                        totalHeightDp = viewportHeightDp,
                        viewportWidthDp = viewportWidthDp,
                        measuredImeHeightDp = measuredImeHeightDp,
                        measuredImeWidthDp = measuredImeWidthDp,
                        measuredImeViewportHeightDp = measuredImeViewportHeightDp,
                    ).dp
                } else {
                    maxHeight
                }

                    val canZoomPreview = uiState.cameraReady &&
                        !uiState.editor.isEditing &&
                        !uiState.isCapturingPhoto

                    val latestCanZoom by rememberUpdatedState(canZoomPreview)
                    val latestIsShutterPressed by rememberUpdatedState(uiState.isShutterPressed)

                    // Root zoom gesture recognizer (pinch + vertical drag excluding top 44dp drawer handle)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(cameraController, density) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val topExclusionPx = with(density) {
                                        FlashMediaGeometry.DRAG_HANDLE_EXCLUSION_TOP_DP.dp.toPx()
                                    }
                                    val touchSlop = viewConfiguration.touchSlop
                                    var accumY = 0f
                                    var dragEngaged = false

                                    do {
                                        val event = awaitPointerEvent()
                                        if (!latestCanZoom) continue
                                        val pressedCount = event.changes.count { it.pressed }
                                        if (pressedCount >= 2) {
                                            val zoom = event.calculateZoom()
                                            if (zoom.isFinite() && abs(zoom - 1f) > 0.001f) {
                                                cameraController.handleZoomCommand(CameraZoomCommand.Pinch(zoom))
                                                event.changes.forEach { if (it.pressed) it.consume() }
                                            }
                                        } else if (pressedCount == 1 && !latestIsShutterPressed) {
                                            if (down.position.y < topExclusionPx) continue
                                            val pan = event.calculatePan()
                                            if (!dragEngaged) {
                                                accumY += pan.y
                                                if (abs(accumY) > touchSlop && abs(pan.y) > abs(pan.x)) {
                                                    dragEngaged = true
                                                    val deltaDp = with(density) { accumY.toDp().value }
                                                    cameraController.handleZoomCommand(
                                                        CameraZoomCommand.VerticalDrag(deltaDp),
                                                    )
                                                    event.changes.forEach { it.consume() }
                                                }
                                            } else if (pan.y != 0f) {
                                                val deltaDp = with(density) { pan.y.toDp().value }
                                                cameraController.handleZoomCommand(
                                                    CameraZoomCommand.VerticalDrag(deltaDp),
                                                )
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            },
                    ) {
                        // Layer 1: Camera Preview + Isolated Creative Editor Overlay
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(previewHeightDp)
                                .align(Alignment.TopCenter)
                                .clipToBounds()
                                .onSizeChanged { previewSizePx = it },
                        ) {
                            if (uiState.cameraSessionActive) {
                                CameraPreviewSurface(
                                    controller = cameraController,
                                    previewState = previewState,
                                    sessionKey = uiState.cameraGeneration,
                                    captureFraming = CaptureFraming.FULL_SENSOR_9_16,
                                    gesturesEnabled = false,
                                    verticalDragZoomEnabled = false,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }

                            // Bottom 134dp subtle scrim gradient matching FlashCamera.fade
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(FlashMediaGeometry.PREVIEW_FADE_HEIGHT_DP.dp)
                                    .align(Alignment.BottomCenter)
                                    .background(PreviewBottomFadeBrush),
                            )

                            // Drawing Ink Canvas (normalized coordinates preserve alignment across resizes)
                            DrawingCanvasView(
                                state = uiState.editor.editState.drawing,
                                isDrawingEnabled = uiState.editor.activeTool == CameraEditorTool.DRAW,
                                onStrokeCompleted = coordinator::addInkStroke,
                                referenceWidthDp = viewportWidthDp,
                                modifier = Modifier.fillMaxSize(),
                            )

                            // 36sp Messages Caption Overlay (maxLines = 4)
                            TextOverlayCanvas(
                                state = uiState.editor.editState.text,
                                isEditingText = uiState.editor.activeTool == CameraEditorTool.TEXT,
                                onTextChanged = { text, lineCount ->
                                    coordinator.updateCaption(text, lineCount)
                                },
                                onTextEdited = { text, lineCount, editRevision ->
                                    coordinator.updateCaption(text, lineCount, editRevision)
                                },
                                onTransformChanged = coordinator::updateCaptionTransform,
                                maxLines = FlashEditorDraftState.MAX_CAPTION_LINES,
                                captionResetRevision = uiState.editor.editState.captionResetRevision,
                                modifier = Modifier.fillMaxSize(),
                            )

                            // Song overlay: top-center for photos/idle, bottom-center while recording video
                            val songOverlayText = uiState.editor.songOverlayText
                            if (songOverlayText != null) {
                                val songAlignment = if (uiState.editor.isSongAtBottomInPreview) {
                                    Alignment.BottomCenter
                                } else {
                                    Alignment.TopCenter
                                }
                                val shadowBlurPx = with(density) { 3.dp.toPx() }
                                val songImageDensity = remember(density.density) {
                                    Density(density = density.density, fontScale = 1f)
                                }
                                Box(
                                    modifier = Modifier
                                        .align(songAlignment)
                                        .padding(
                                            start = 68.dp,
                                            end = 68.dp,
                                            top = if (uiState.editor.isSongAtBottomInPreview) 0.dp else FlashSongPlacement.EDGE_INSET_DP.dp,
                                            bottom = if (uiState.editor.isSongAtBottomInPreview) FlashSongPlacement.EDGE_INSET_DP.dp else 0.dp,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CompositionLocalProvider(LocalDensity provides songImageDensity) {
                                        Text(
                                            text = songOverlayText,
                                            style = TextStyle(
                                                color = Color.White,
                                                fontSize = FlashSongPlacement.SONG_FONT_SIZE_SP.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                textAlign = TextAlign.Center,
                                                shadow = Shadow(
                                                    color = Color.Black,
                                                    offset = Offset.Zero,
                                                    blurRadius = shadowBlurPx,
                                                ),
                                            ),
                                            maxLines = FlashSongPlacement.SONG_MAX_LINES,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.semantics {
                                                contentDescription = "Flash song: $songOverlayText"
                                            },
                                        )
                                    }
                                }
                            }

                            // Full-width top pulsing crimson RecordingMeterBar (no extra status bar inset)
                            RecordingMeterBar(
                                isRecording = uiState.isRecording,
                                startedAtMs = cameraState.recordingStartedAtMs,
                                includeStatusBarInset = false,
                                modifier = Modifier.align(Alignment.TopCenter),
                            )

                            // Clearing ink and text while editing preserves the selected song.
                            val clearOverlay = uiState.editor.editState.showClearButton
                            if (clearOverlay || uiState.isClearEditsButtonVisible) {
                                FloatingGlassControlButton(
                                    icon = if (clearOverlay) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                                    contentDescription = if (clearOverlay) "Clear text and drawing" else "Clear edits",
                                    isActive = false,
                                    activeColor = Color.White,
                                    enabled = uiState.isEditorInteractive,
                                    onClick = {
                                        if (clearOverlay) coordinator.clearDrawingAndCaption() else coordinator.resetEditor()
                                    },
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .statusBarsPadding()
                                        .padding(start = 12.dp, top = 12.dp),
                                )
                            }

                            // Top-right Expand / Collapse presentation button
                            if (uiState.isResizeButtonVisible) {
                                FloatingGlassControlButton(
                                    icon = if (uiState.isExpanded) {
                                        Icons.Rounded.CloseFullscreen
                                    } else {
                                        Icons.Rounded.OpenInFull
                                    },
                                    contentDescription = uiState.resizeButtonAccessibilityLabel,
                                    isActive = false,
                                    activeColor = Color.White,
                                    enabled = uiState.isResizeInteractive,
                                    onClick = { coordinator.togglePresentationSize() },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .statusBarsPadding()
                                        .padding(end = 12.dp, top = 12.dp),
                                )
                            }

                            // Right-edge floating editor tools stack (Text, Music, Draw) in expanded idle mode
                            if (uiState.isEditorToolsVisible) {
                                val stackTools = remember {
                                    CameraEditorToolOrdering.overlayStackTools(
                                        CameraEditorToolOrdering.MESSAGES_MUSIC_LABEL,
                                    )
                                }
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .statusBarsPadding()
                                        .padding(end = 12.dp, top = 72.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    stackTools.forEach { spec ->
                                        FloatingGlassControlButton(
                                            icon = spec.tool.messagesOverlayIcon(),
                                            contentDescription = spec.label,
                                            isActive = uiState.editor.isToolActive(spec.tool),
                                            activeColor = Color(spec.activeColorArgb),
                                            enabled = uiState.isEditorInteractive,
                                            onClick = {
                                                haptics?.play(HapticCue.TAP)
                                                coordinator.showEditorTool(spec.tool)
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // Layer 2: Welcome / Recovery Panel OR Compact/Expanded Shutter Capture Card
                        if (!uiState.editor.isEditing) {
                            val welcome = uiState.welcomeState
                            if (welcome is CameraWelcomeState.Visible && !uiState.cameraReady) {
                                val panelModifier = if (uiState.isExpanded) {
                                    Modifier
                                        .fillMaxWidth()
                                        .height((viewportHeightDp.dp - previewHeightDp).coerceAtLeast(140.dp))
                                        .align(Alignment.BottomCenter)
                                } else {
                                    Modifier.fillMaxSize()
                                }
                                FlashCameraWelcomePanel(
                                    state = welcome,
                                    expanded = uiState.isExpanded,
                                    onActionClick = {
                                        haptics?.play(HapticCue.TAP)
                                        when {
                                            welcome.requiresSettingsRedirect -> onOpenAppSettings()
                                            welcome.actionLabel == "Enable Camera" -> onRequestCameraPermission()
                                            else -> onRetryCameraStart()
                                        }
                                    },
                                    modifier = panelModifier,
                                )
                            } else if (uiState.isShutterVisible) {
                                val shutterModifier = if (uiState.isExpanded) {
                                    Modifier
                                        .fillMaxWidth()
                                        .height((viewportHeightDp.dp - previewHeightDp).coerceAtLeast(160.dp))
                                        .align(Alignment.BottomCenter)
                                } else {
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .navigationBarsPadding()
                                        .padding(bottom = FlashMediaGeometry.COMPACT_SHUTTER_BOTTOM_OFFSET_DP.dp)
                                        .size(FlashMediaGeometry.COMPACT_SHUTTER_DIAMETER_DP.dp)
                                }
                                FlashShutterControl(
                                    expanded = uiState.isExpanded,
                                    recording = uiState.isRecording,
                                    pressed = uiState.isShutterPressed,
                                    accessibilityLabel = uiState.shutterAccessibilityLabel,
                                    accessibilityHint = uiState.shutterAccessibilityHint,
                                    instructionText = uiState.shutterInstructionText,
                                    onPressDown = {
                                        val accepted = coordinator.onShutterPressed()
                                        if (accepted) cameraController.primeRecording()
                                        accepted
                                    },
                                    onTapPhoto = {
                                        cameraController.discardPrimedRecording()
                                        capturePhoto(viewportWidthDp)
                                    },
                                    onHoldBeginVideo = { startVideoRecording(viewportWidthDp) },
                                    onReleaseVideo = { stopVideoRecording() },
                                    onCancelPress = {
                                        cameraController.discardPrimedRecording()
                                        if (coordinator.uiState.value.isRecording) {
                                            stopVideoRecording()
                                        } else {
                                            coordinator.onShutterCancelled()
                                        }
                                    },
                                    onVerticalDragZoom = { deltaDp ->
                                        cameraController.handleZoomCommand(
                                            CameraZoomCommand.VerticalDrag(deltaDp),
                                        )
                                    },
                                    onAccessibilityToggleVideo = {
                                        if (coordinator.uiState.value.isRecording) {
                                            stopVideoRecording()
                                        } else if (coordinator.onShutterPressed()) {
                                            scope.launch { startVideoRecording(viewportWidthDp) }
                                        }
                                    },
                                    modifier = shutterModifier,
                                )
                            }
                        }

                        // Layer 3: Docked CameraEditorBar + Draw / Music / Text IME Panel
                        MessagesEditorDock(
                            editState = uiState.editor.editState,
                            onSelectTool = coordinator::showEditorTool,
                            onDrawingAction = coordinator::updateDrawing,
                            haptics = haptics,
                            musicPanelContent = { panelHeightDp ->
                                FlashMusicPanel(
                                    state = musicPanelState,
                                    panelHeightDp = panelHeightDp,
                                    onSelectSong = { song ->
                                        coordinator.selectSong(song)
                                        musicPanelState = musicPanelState.copy(selectedSong = song)
                                    },
                                    onRequestMusicAccess = onOpenMusicAccessSettings,
                                    onRefresh = { refreshNowPlayingAsync() },
                                    haptics = haptics,
                                )
                            },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }

            // Layer 4: Topmost Busy Scrim (black@0.5 + large white spinner)
            if (uiState.isBusy) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.5f))
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 3.5.dp,
                        modifier = Modifier.size(44.dp),
                    )
                }
            }

            // Layer 5: Alert Dialogs ("Flashpaper" errors & "Couldn’t add this flash" Retry/Discard)
            when (val alert = uiState.alert) {
                is FlashAlertState.Message -> {
                    AlertDialog(
                        onDismissRequest = { coordinator.dismissAlert() },
                        containerColor = FlashpaperColors.SurfaceDark,
                        titleContentColor = Color.White,
                        textContentColor = Color(0xFFEBEBF5).copy(alpha = 0.85f),
                        title = { Text(alert.title, fontWeight = FontWeight.SemiBold) },
                        text = { Text(alert.body) },
                        confirmButton = {
                            TextButton(onClick = { coordinator.dismissAlert() }) {
                                Text("OK", color = FlashpaperColors.SelectionBlue)
                            }
                        },
                    )
                }

                is FlashAlertState.InsertFailed -> {
                    AlertDialog(
                        onDismissRequest = { coordinator.discardFailedInsert() },
                        containerColor = FlashpaperColors.SurfaceDark,
                        titleContentColor = Color.White,
                        textContentColor = Color(0xFFEBEBF5).copy(alpha = 0.85f),
                        title = { Text(alert.title, fontWeight = FontWeight.SemiBold) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    coordinator.prepareRetryFailedInsert()
                                    onRetryFailedInsert(alert.pendingMedia, previewSizePx, lastViewportWidthDp[0])
                                },
                            ) {
                                Text("Try Again", color = FlashpaperColors.SelectionBlue)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { coordinator.discardFailedInsert() }) {
                                Text("Discard", color = FlashpaperColors.RecordCrimson)
                            }
                        },
                    )
                }

            null -> Unit
        }
    }
}

/**
 * Dual-mode Messages Shutter matching `FlashShutter` in `apple/FlashpaperMessages/FlashCamera.swift`:
 * - Compact mode: `58dp` circular shutter with `4dp` white outer ring and full-size white center
 *   dot (turns crimson rounded square while recording).
 * - Expanded mode: `34dp` top-rounded capture card filling the bottom input area with large
 *   crimson shutter circle + `"Tap for photo · Hold for video"` / `"Release to finish"` label.
 * - Supports 250ms tap-vs-hold disambiguation AND simultaneous hold-and-slide vertical zoom!
 */
@Composable
private fun FlashShutterControl(
    expanded: Boolean,
    recording: Boolean,
    pressed: Boolean,
    accessibilityLabel: String,
    accessibilityHint: String,
    instructionText: String,
    onPressDown: () -> Boolean,
    onTapPhoto: () -> Unit,
    onHoldBeginVideo: suspend () -> Boolean,
    onReleaseVideo: () -> Unit,
    onCancelPress: () -> Unit,
    onVerticalDragZoom: (deltaDp: Float) -> Unit,
    onAccessibilityToggleVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val latestOnPressDown by rememberUpdatedState(onPressDown)
    val latestOnTapPhoto by rememberUpdatedState(onTapPhoto)
    val latestOnHoldBeginVideo by rememberUpdatedState(onHoldBeginVideo)
    val latestOnReleaseVideo by rememberUpdatedState(onReleaseVideo)
    val latestOnCancelPress by rememberUpdatedState(onCancelPress)
    val latestOnVerticalDragZoom by rememberUpdatedState(onVerticalDragZoom)
    val latestOnAccessibilityToggleVideo by rememberUpdatedState(onAccessibilityToggleVideo)
    val latestRecording by rememberUpdatedState(recording)

    val cardColor = when {
        !expanded -> Color.Transparent
        pressed -> FlashpaperColors.SurfaceElevatedDark
        else -> FlashpaperColors.SurfaceDark
    }
    val cardShape = if (expanded) {
        RoundedCornerShape(
            topStart = FlashMediaGeometry.EXPANDED_CARD_CORNER_RADIUS_DP.dp,
            topEnd = FlashMediaGeometry.EXPANDED_CARD_CORNER_RADIUS_DP.dp,
        )
    } else {
        RoundedCornerShape(0.dp)
    }

    Surface(
        modifier = modifier
            .semantics {
                role = Role.Button
                contentDescription = accessibilityLabel
                stateDescription = accessibilityHint
                onClick(label = accessibilityLabel) {
                    activateShutterAccessibility(
                        isRecording = latestRecording,
                        onPressDown = { latestOnPressDown() },
                        onTakePhoto = { latestOnTapPhoto() },
                        onStopRecording = { latestOnReleaseVideo() },
                    )
                }
                customActions = listOf(
                    CustomAccessibilityAction(label = if (recording) "Stop video" else "Start video") {
                        latestOnAccessibilityToggleVideo()
                        true
                    },
                )
            }
            .pointerInput(density) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!latestOnPressDown()) return@awaitEachGesture
                    down.consume()

                    val press = ShutterPressSession(
                        scope = scope,
                        holdThresholdMs = MessagesCompanionCoordinator.HOLD_TO_RECORD_THRESHOLD_MS,
                        onHoldBeginVideo = { latestOnHoldBeginVideo() },
                    )

                    var lastY = down.position.y
                    var endedCleanly = false

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val dyPx = change.position.y - lastY
                            lastY = change.position.y
                            if (dyPx != 0f) {
                                val dyDp = with(density) { dyPx.toDp().value }
                                latestOnVerticalDragZoom(dyDp)
                            }
                            change.consume()
                            if (!change.pressed) {
                                endedCleanly = true
                                break
                            }
                        }
                    } finally {
                        press.release(
                            endedCleanly = endedCleanly,
                            onTapPhoto = { latestOnTapPhoto() },
                            onReleaseVideo = { latestOnReleaseVideo() },
                            onCancelPress = { latestOnCancelPress() },
                        )
                    }
                }
            },
        color = cardColor,
        shape = cardShape,
        border = if (expanded) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.10f)) else null,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (expanded) Modifier.navigationBarsPadding() else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            val regionWidthDp = maxWidth.value
            val regionHeightDp = maxHeight.value
            val showLabel = FlashMediaGeometry.shouldShowExpandedInstruction(expanded, regionHeightDp)
            val diameterDp = FlashMediaGeometry.computeShutterDiameterDp(
                expanded = expanded,
                regionWidthDp = regionWidthDp,
                regionHeightDp = regionHeightDp,
            )
            val markSizeDp = FlashMediaGeometry.computeShutterMarkSizeDp(
                expanded = expanded,
                recording = recording,
                highlighted = pressed,
                shutterDiameterDp = diameterDp,
            )

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxSize(),
            ) {
                Canvas(modifier = Modifier.size(diameterDp.dp)) {
                    val strokeWidthPx = 4.dp.toPx()
                    val insetPx = 2.dp.toPx()
                    val ringRadius = (size.minDimension * 0.5f) - insetPx
                    drawCircle(
                        color = Color.White,
                        radius = ringRadius.coerceAtLeast(1f),
                        center = center,
                        style = Stroke(width = strokeWidthPx),
                    )

                    val markPx = markSizeDp.dp.toPx()
                    val markFillColor = if (expanded || recording) {
                        FlashpaperColors.RecordCrimson
                    } else {
                        Color.White
                    }
                    if (recording) {
                        val cornerPx = markPx * 0.24f
                        drawRoundRect(
                            color = markFillColor,
                            topLeft = Offset(center.x - markPx * 0.5f, center.y - markPx * 0.5f),
                            size = Size(markPx, markPx),
                            cornerRadius = CornerRadius(cornerPx, cornerPx),
                        )
                    } else {
                        drawCircle(
                            color = markFillColor,
                            radius = markPx * 0.5f,
                            center = center,
                        )
                    }
                }

                if (showLabel) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = instructionText,
                        color = Color(0xFFEBEBF5).copy(alpha = 0.68f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Welcome / Camera Permission / 3-Second Startup Recovery Panel mirroring `FlashCamera.welcomePanel`.
 */
@Composable
private fun FlashCameraWelcomePanel(
    state: CameraWelcomeState.Visible,
    expanded: Boolean,
    onActionClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = if (expanded) {
        RoundedCornerShape(
            topStart = FlashMediaGeometry.EXPANDED_CARD_CORNER_RADIUS_DP.dp,
            topEnd = FlashMediaGeometry.EXPANDED_CARD_CORNER_RADIUS_DP.dp,
        )
    } else {
        RoundedCornerShape(0.dp)
    }

    Surface(
        modifier = modifier,
        color = if (expanded) FlashpaperColors.SurfaceDark else Color.Transparent,
        shape = shape,
        border = if (expanded) BorderStroke(0.5.dp, Color.White.copy(alpha = 0.10f)) else null,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            val availableHeightDp = maxHeight.value
            val showFlame = availableHeightDp >= 260f
            val showExplanation = availableHeightDp >= 197f || state.actionLabel == null

            Column(
                modifier = Modifier.widthIn(max = 300.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (showFlame) {
                    Icon(
                        imageVector = Icons.Rounded.LocalFireDepartment,
                        contentDescription = null,
                        tint = FlashpaperColors.EmberOrange,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Text(
                    text = state.title,
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )

                if (showExplanation) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = state.message,
                        color = Color(0xFFEBEBF5).copy(alpha = 0.68f),
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val actionLabel = state.actionLabel
                if (!actionLabel.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = onActionClick,
                        enabled = !state.isLoading,
                        shape = RoundedCornerShape(22.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FlashpaperColors.SelectionBlue,
                            contentColor = Color.White,
                            disabledContainerColor = FlashpaperColors.SelectionBlue.copy(alpha = 0.55f),
                            disabledContentColor = Color.White.copy(alpha = 0.85f),
                        ),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .semantics { contentDescription = actionLabel },
                    ) {
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = actionLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private fun CameraEditorTool.messagesOverlayIcon(): ImageVector = when (this) {
    CameraEditorTool.TEXT -> Icons.Rounded.TextFields
    CameraEditorTool.MUSIC -> Icons.Rounded.MusicNote
    CameraEditorTool.DRAW -> Icons.Rounded.Draw
    CameraEditorTool.NONE -> Icons.Rounded.Draw
}

/**
 * Messages host for the shared [CameraEditorDock]. The dock is composed even while the editor is
 * closed (it renders nothing then), so its measured keyboard height and previous-tool tracking
 * survive Done -> reopen instead of resetting to the fallback panel height.
 */
@Composable
internal fun MessagesEditorDock(
    editState: CameraEditState,
    onSelectTool: (CameraEditorTool) -> Unit,
    onDrawingAction: (transform: (DrawingState) -> DrawingState) -> Unit,
    musicPanelContent: @Composable (panelHeightDp: Float) -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
) {
    CameraEditorDock(
        editState = editState,
        onSelectTool = onSelectTool,
        onDone = { onSelectTool(CameraEditorTool.NONE) },
        onDrawingAction = onDrawingAction,
        musicLabel = CameraEditorToolOrdering.MESSAGES_MUSIC_LABEL,
        haptics = haptics,
        musicPanelContent = musicPanelContent,
        modifier = modifier,
    )
}
