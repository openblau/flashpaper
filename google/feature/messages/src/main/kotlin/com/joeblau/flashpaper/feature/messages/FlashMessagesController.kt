package com.joeblau.flashpaper.feature.messages

import androidx.compose.runtime.Immutable
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.DrawingState
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.TextOverlayState
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/**
 * Presentation modes mirroring `MSMessagesAppPresentationStyle` in `MessagesViewController.swift`.
 */
enum class FlashPresentationStyle {
    COMPACT,
    EXPANDED,
    TRANSCRIPT,
}

/**
 * Camera permission and startup recovery overlay state mirroring `FlashCamera.showOptions(...)`.
 */
@Immutable
sealed interface CameraWelcomeState {
    data object Hidden : CameraWelcomeState

    data class Visible(
        val title: String = "Create a flash",
        val message: String,
        val actionLabel: String? = null,
        val isLoading: Boolean = false,
        val requiresSettingsRedirect: Boolean = false,
    ) : CameraWelcomeState

    companion object {
        fun noCameraHardware(): Visible = Visible(
            message = "This device needs a camera to create a flash.",
            actionLabel = null,
        )

        fun permissionNotDetermined(): Visible = Visible(
            message = "Capture a photo or a 10-second video right here in Messages.",
            actionLabel = "Enable Camera",
        )

        fun permissionDenied(): Visible = Visible(
            message = "Allow Flashpaper to use the camera in Settings to take a photo or video.",
            actionLabel = "Open Settings",
            requiresSettingsRedirect = true,
        )

        fun startingCamera(): Visible = Visible(
            message = "Tap for a photo or hold for a video.",
            actionLabel = "Starting Camera…",
            isLoading = true,
        )

        fun startupTimedOut(): Visible = Visible(
            message = "The camera hasn’t started yet.",
            actionLabel = "Try Camera Again",
            isLoading = false,
        )
    }
}

/**
 * Alert dialog state mirroring `MessagesViewController.report(_:)` and insert retry alert.
 */
@Immutable
sealed interface FlashAlertState {
    data class Message(
        val title: String = "Flashpaper",
        val body: String,
    ) : FlashAlertState

    data class InsertFailed(
        val title: String = "Couldn’t add this flash",
        val pendingMedia: FlashMedia,
    ) : FlashAlertState
}

/**
 * Messages companion editor state mirroring `FlashEditor.swift`.
 *
 * Key parity invariants:
 * - Enforces `TextOverlayState.MESSAGES_FONT_SIZE_SP` (`36f` sp) caption override and `MAX_CAPTION_LINES = 4`.
 * - Tracks an explicitly attached song label (`selectedSong`) independent of background playback changes.
 * - Swaps live song overlay between top-center (photo) and bottom-center (video) when `isRecordingVideo` flips.
 */
@Immutable
data class FlashEditorDraftState(
    val editState: CameraEditState = defaultEditState(),
    val selectedSong: String? = null,
    val isRecordingVideo: Boolean = false,
) {
    val activeTool: CameraEditorTool
        get() = editState.activeTool

    val isEditing: Boolean
        get() = editState.isEditing

    val songOverlayText: String?
        get() = FlashSongPlacement.formatSongOverlayText(selectedSong)

    val hasAnyEdits: Boolean
        get() = editState.hasWatermark || !selectedSong.isNullOrBlank()

    val songPreviewEdge: SongPlacementEdge
        get() = if (isRecordingVideo) SongPlacementEdge.BOTTOM_CENTER else SongPlacementEdge.TOP_CENTER

    val isSongAtBottomInPreview: Boolean
        get() = FlashSongPlacement.isSongAtBottom(isRecordingVideo)

    fun isToolActive(tool: CameraEditorTool): Boolean = when (tool) {
        CameraEditorTool.TEXT -> editState.text.hasText
        CameraEditorTool.MUSIC -> !selectedSong.isNullOrBlank()
        CameraEditorTool.DRAW -> !editState.drawing.isEmpty
        CameraEditorTool.NONE -> false
    }

    fun showTool(tool: CameraEditorTool, expanded: Boolean): FlashEditorDraftState {
        if (tool == activeTool) return this
        if (!expanded && tool != CameraEditorTool.NONE) return this
        return copy(editState = editState.openTool(tool))
    }

    fun updateCaption(
        proposed: String,
        renderedLineCount: Int = proposed.count { it == '\n' } + 1,
        editRevision: Long? = null,
    ): FlashEditorDraftState {
        val withinLimit = proposed.count { it == '\n' } < MAX_CAPTION_LINES &&
            renderedLineCount in 1..MAX_CAPTION_LINES
        // A caption that already renders past the limit (viewport narrowed, font scale grew) can
        // still be shortened; the caption canvas only reports such deletions when they add no lines.
        val current = editState.text.text
        val shortensOverflowingCaption = renderedLineCount >= 1 &&
            proposed.length < current.length &&
            proposed.count { it == '\n' } <= current.count { it == '\n' }
        if (!withinLimit && !shortensOverflowingCaption) {
            return this
        }
        return copy(
            editState = editState.updateText { currentText ->
                currentText.withText(
                    newText = proposed,
                    editRevision = editRevision ?: currentText.editRevision,
                ).copy(
                    fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                    maxLines = MAX_CAPTION_LINES,
                )
            },
        )
    }

    fun updateCaptionTransform(
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ): FlashEditorDraftState = copy(
        editState = editState.updateText { current ->
            current.withTransform(
                deltaNormalizedX = deltaNormalizedX,
                deltaNormalizedY = deltaNormalizedY,
                scaleFactor = scaleFactor,
                rotationDeltaDegrees = rotationDeltaDegrees,
            ).copy(
                fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                maxLines = MAX_CAPTION_LINES,
            )
        },
    )

    fun addStroke(stroke: InkStroke): FlashEditorDraftState = copy(
        editState = editState.updateDrawing { it.addStroke(stroke) },
    )

    fun updateDrawing(transform: (DrawingState) -> DrawingState): FlashEditorDraftState = copy(
        editState = editState.updateDrawing(transform),
    )

    fun selectSong(song: String?): FlashEditorDraftState {
        val clean = song?.trim()?.takeIf { it.isNotEmpty() }
        return copy(
            selectedSong = clean,
            editState = editState.withMusicSync(clean != null),
        )
    }

    fun setRecordingVideo(recording: Boolean): FlashEditorDraftState =
        copy(isRecordingVideo = recording)

    /** Clears ink + caption while preserving song and active tool (inline editor bar trash). */
    fun clearDrawingAndCaption(): FlashEditorDraftState = copy(
        editState = editState.clearEdits().updateText {
            it.copy(
                fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                maxLines = MAX_CAPTION_LINES,
            )
        },
    )

    /** Full Messages draft reset mirroring `FlashEditor.reset()`. */
    fun reset(): FlashEditorDraftState = FlashEditorDraftState(
        editState = editState.resetAllForMessages().updateText {
            it.copy(
                fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                maxLines = MAX_CAPTION_LINES,
            )
        },
        selectedSong = null,
        isRecordingVideo = false,
    )

    companion object {
        const val MAX_CAPTION_LINES: Int = 4

        fun defaultEditState(): CameraEditState = CameraEditState(
            text = TextOverlayState(
                fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                maxLines = MAX_CAPTION_LINES,
            ),
        )
    }
}

/**
 * Pure UI state for [FlashViewerScreen] mirroring `FlashViewer.swift`:
 * - Video always starts PAUSED (`isPlaying = false`) with label `"Play video"`.
 * - Enforces hard 10-second playback cap (`Constants.MAX_VIDEO_DURATION_MS`).
 */
@Immutable
data class FlashViewerUiState(
    val messageId: UUID? = null,
    val mediaType: CaptureMediaType,
    val mediaUriString: String,
    val shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
    val isPlaying: Boolean = false,
    val maxPlaybackDurationMs: Long = Constants.MAX_VIDEO_DURATION_MS,
) {
    val isVideo: Boolean
        get() = mediaType == CaptureMediaType.VIDEO

    val playPauseAccessibilityLabel: String
        get() = if (isPlaying) "Pause video" else "Play video"

    fun togglePlayback(): FlashViewerUiState =
        if (!isVideo) this else copy(isPlaying = !isPlaying)

    fun paused(): FlashViewerUiState =
        if (!isPlaying) this else copy(isPlaying = false)
}

/**
 * Immutable snapshot of the full Messages companion host state.
 */
@Immutable
data class MessagesCompanionUiState(
    val presentationStyle: FlashPresentationStyle = FlashPresentationStyle.COMPACT,
    val thread: FlashThread? = null,
    val cameraReady: Boolean = false,
    val cameraSessionActive: Boolean = false,
    val isShutterPressed: Boolean = false,
    val isRecording: Boolean = false,
    val isFinalizingRecording: Boolean = false,
    val isCapturingPhoto: Boolean = false,
    val isBusy: Boolean = false,
    val isInserting: Boolean = false,
    val isValidatingViewer: Boolean = false,
    val welcomeState: CameraWelcomeState = CameraWelcomeState.Hidden,
    val editor: FlashEditorDraftState = FlashEditorDraftState(),
    val viewer: FlashViewerUiState? = null,
    val alert: FlashAlertState? = null,
    val pickerFilter: PickerMediaFilter = PickerMediaFilter.ALL,
    /**
     * Current camera session generation. Observable so the preview rebinds on every restart,
     * even when the rest of the state is unchanged (#104 C0436).
     */
    val cameraGeneration: UUID? = null,
) {
    val isExpanded: Boolean
        get() = presentationStyle == FlashPresentationStyle.EXPANDED

    val isShutterVisible: Boolean
        get() = cameraReady && !editor.isEditing && viewer == null

    val isResizeButtonVisible: Boolean
        get() = cameraReady && !editor.isEditing && viewer == null

    val isResizeInteractive: Boolean
        get() = isResizeButtonVisible && !isRecording && !isFinalizingRecording && !isCapturingPhoto && !isInserting

    val isEditorToolsVisible: Boolean
        get() = isExpanded && !editor.isEditing && viewer == null

    val isClearEditsButtonVisible: Boolean
        get() = isEditorToolsVisible && editor.hasAnyEdits

    val isEditorInteractive: Boolean
        get() = !isShutterPressed && !isRecording && !isFinalizingRecording && !isCapturingPhoto && !isInserting

    val resizeButtonAccessibilityLabel: String
        get() = if (isExpanded) "Collapse camera" else "Expand camera"

    val shutterAccessibilityLabel: String
        get() = if (isRecording) "Stop recording" else "Take a photo"

    val shutterAccessibilityHint: String
        get() = "Hold to record up to 10 seconds. Slide up to zoom in or down to zoom out."

    val shutterInstructionText: String
        get() = when {
            isRecording -> "Release to finish"
            isFinalizingRecording -> "Finishing video…"
            else -> "Tap for photo · Hold for video"
        }
}

data class MessagesCameraCapabilities(
    val hasCameraHardware: Boolean = true,
    val hasCameraPermission: Boolean = true,
    val cameraPermissionDeniedPermanently: Boolean = false,
)

data class MessagesCaptureSession(
    val cameraGeneration: UUID,
    val requestId: UUID,
)

/**
 * Delivery callback triggered when a finalized flash is ready for the host messaging app.
 */
fun interface FlashDeliveryHandler {
    suspend fun deliver(payload: FlashMessagePayload): Result<Unit>
}

/**
 * Pure-Kotlin state machine implementing exact 1:1 parity with `MessagesViewController.swift`
 * and `FlashCamera.swift` lifecycle, presentation expansion, single-flight capture insertion,
 * conversation-switch cancellation, staged video cleanup, and received-flash viewer routing.
 *
 * Strictly zero-auth: holds NO references to Firebase, accounts, groups, location, weather,
 * motion sensors, or billing.
 */
class MessagesCompanionCoordinator(
    private val haptics: HapticsEngine? = null,
    initialStyle: FlashPresentationStyle = FlashPresentationStyle.COMPACT,
    initialPickerFilter: PickerMediaFilter = PickerMediaFilter.ALL,
    private val cameraCapabilities: () -> MessagesCameraCapabilities = { MessagesCameraCapabilities() },
    private val onRequestPresentationStyle: ((FlashPresentationStyle) -> Unit)? = null,
    private val onDismissHost: (() -> Unit)? = null,
) {
    private val _uiState = MutableStateFlow(
        MessagesCompanionUiState(
            presentationStyle = initialStyle,
            pickerFilter = initialPickerFilter,
        ),
    )
    val uiState: StateFlow<MessagesCompanionUiState> = _uiState.asStateFlow()

    private var isForegroundActive: Boolean = false
    private var expandCameraOnActivation: Boolean = false
    private var requestId: UUID = UUID.randomUUID()
    private var cameraGeneration: UUID? = null
    private var selectedMessageId: UUID? = null
    private var stagedVideo: Pair<UUID, FlashDraftFiles>? = null
    private var pendingPresentationStyle: FlashPresentationStyle? = null
    private var finalizingEditorSnapshot: FlashEditorDraftState? = null
    private var activeInsertDraftFiles: FlashDraftFiles? = null

    /** Counts how many times expansion was requested (mirrors Apple `MessageHost.expansions`). */
    var expansionRequestCount: Int = 0
        private set

    val currentRequestId: UUID
        get() = requestId

    val currentCameraGeneration: UUID?
        get() = cameraGeneration

    val hasStagedVideo: Boolean
        get() = stagedVideo != null

    fun currentCaptureSession(): MessagesCaptureSession? = cameraGeneration?.let { generation ->
        MessagesCaptureSession(cameraGeneration = generation, requestId = requestId)
    }

    fun isCaptureSessionActive(session: MessagesCaptureSession): Boolean {
        val state = _uiState.value
        return state.thread != null &&
            state.cameraSessionActive &&
            cameraGeneration == session.cameraGeneration &&
            requestId == session.requestId
    }

    fun updatePickerFilter(filter: PickerMediaFilter) {
        _uiState.update { it.copy(pickerFilter = filter) }
    }

    /**
     * Applies a freshly resolved incoming route (initial launch or `onNewIntent`): replaces the
     * picker MIME filter, activates [thread], and surfaces any routing error. Received-flash
     * media opening stays with the host, which owns the intent and its URI grants.
     */
    fun applyIncomingRoute(route: FlashIncomingRoute, thread: FlashThread) {
        updatePickerFilter(
            when (route) {
                is FlashIncomingRoute.AttachmentPicker -> route.filter
                else -> PickerMediaFilter.ALL
            },
        )
        willBecomeActive(
            thread = thread,
            presentationStyle = FlashPresentationStyle.COMPACT,
        )
        if (route is FlashIncomingRoute.DirectCompose) {
            route.initialErrorMessage?.let { report(it) }
        }
    }

    // MARK: - Conversation & Presentation Lifecycle (MessagesViewController.swift parity)

    fun willBecomeActive(
        thread: FlashThread,
        presentationStyle: FlashPresentationStyle = _uiState.value.presentationStyle,
        selectedMessageLink: String? = null,
        selectedMediaUri: String? = null,
        selectedMediaType: CaptureMediaType? = null,
        selectedShouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
        isPendingMessage: Boolean = false,
        isSelectedMediaReadable: Boolean = true,
    ) {
        applyPresentationStyle(presentationStyle)
        if (thread != _uiState.value.thread) {
            clearDraft()
            _uiState.update { it.copy(thread = thread) }
            expandCameraOnActivation = (presentationStyle != FlashPresentationStyle.TRANSCRIPT)
        }
        if (!isPendingMessage && (!selectedMessageLink.isNullOrBlank() || !selectedMediaUri.isNullOrBlank())) {
            openReceivedFlash(
                linkUrl = selectedMessageLink,
                mediaUriString = selectedMediaUri,
                mediaType = selectedMediaType,
                shouldExpire = selectedShouldExpire,
                isPending = false,
                isMediaReadable = isSelectedMediaReadable,
            )
        }
    }

    fun didBecomeActive(
        presentationStyle: FlashPresentationStyle = _uiState.value.presentationStyle,
        hasCameraHardware: Boolean = true,
        hasCameraPermission: Boolean = true,
        cameraPermissionDeniedPermanently: Boolean = false,
    ) {
        isForegroundActive = true
        if (presentationStyle == FlashPresentationStyle.TRANSCRIPT) return
        val current = _uiState.value
        if (current.viewer != null || current.isInserting || current.isValidatingViewer || current.alert != null) return
        expandCameraIfNeeded()
        startCamera(
            hasCameraHardware = hasCameraHardware,
            hasCameraPermission = hasCameraPermission,
            cameraPermissionDeniedPermanently = cameraPermissionDeniedPermanently,
        )
    }

    /**
     * Guards against host drawers initially reporting stale compact height on reopen
     * (`MessagesViewController.viewDidAppear`).
     */
    fun onScreenAppeared() {
        expandCameraIfNeeded()
        if (_uiState.value.alert == null) {
            expandCameraOnActivation = false
        }
    }

    fun didTransition(toStyle: FlashPresentationStyle) {
        val state = _uiState.value
        if (state.isRecording || state.isFinalizingRecording) {
            pendingPresentationStyle = toStyle
            return
        }
        applyPresentationStyle(toStyle)
    }

    fun requestPresentationStyle(style: FlashPresentationStyle) {
        val state = _uiState.value
        if (state.isRecording || state.isFinalizingRecording) {
            pendingPresentationStyle = style
            return
        }
        if (style == FlashPresentationStyle.EXPANDED && state.presentationStyle != FlashPresentationStyle.EXPANDED) {
            expansionRequestCount += 1
        }
        onRequestPresentationStyle?.invoke(style)
        didTransition(style)
    }

    /**
     * Top-right expand/collapse control (`FlashCamera.resize`).
     * Plays `HapticCue.TAP`, toggles compact/expanded, and NEVER inserts a capture.
     */
    fun togglePresentationSize() {
        val state = _uiState.value
        if (state.isRecording || state.isFinalizingRecording || state.isCapturingPhoto || state.isInserting) {
            return
        }
        haptics?.play(HapticCue.TAP)
        val next = if (state.isExpanded) {
            FlashPresentationStyle.COMPACT
        } else {
            FlashPresentationStyle.EXPANDED
        }
        requestPresentationStyle(next)
    }

    fun willResignActive() {
        isForegroundActive = false
        stopCamera()
        pauseViewer()
    }

    fun didResignActive() {
        isForegroundActive = false
        clearDraft()
        _uiState.update { it.copy(thread = null) }
    }

    fun clearDraft() {
        (_uiState.value.alert as? FlashAlertState.InsertFailed)?.pendingMedia?.draftFiles?.cleanup()
        expandCameraOnActivation = false
        pendingPresentationStyle = null
        finalizingEditorSnapshot = null
        requestId = UUID.randomUUID()
        selectedMessageId = null
        stopCamera()
        _uiState.update { state ->
            state.copy(
                editor = state.editor.reset(),
                isBusy = false,
                isInserting = false,
                isValidatingViewer = false,
                viewer = null,
                alert = null,
            )
        }
    }

    fun newFlash() {
        val capabilities = cameraCapabilities()
        newFlash(
            hasCameraHardware = capabilities.hasCameraHardware,
            hasCameraPermission = capabilities.hasCameraPermission,
            cameraPermissionDeniedPermanently = capabilities.cameraPermissionDeniedPermanently,
        )
    }

    fun newFlash(
        hasCameraHardware: Boolean,
        hasCameraPermission: Boolean,
        cameraPermissionDeniedPermanently: Boolean,
    ) {
        clearDraft()
        if (_uiState.value.thread != null) {
            startCamera(
                hasCameraHardware = hasCameraHardware,
                hasCameraPermission = hasCameraPermission,
                cameraPermissionDeniedPermanently = cameraPermissionDeniedPermanently,
            )
        }
    }

    // MARK: - Camera Startup & 3-Second Recovery State Machine (FlashCamera.swift parity)

    fun startCamera(
        hasCameraHardware: Boolean = true,
        hasCameraPermission: Boolean = true,
        cameraPermissionDeniedPermanently: Boolean = false,
    ): UUID? {
        if (cameraGeneration != null) return cameraGeneration
        val gen = UUID.randomUUID()
        cameraGeneration = gen
        _uiState.update {
            it.copy(
                cameraGeneration = gen,
                cameraReady = false,
                cameraSessionActive = false,
                isShutterPressed = false,
                isRecording = false,
                isFinalizingRecording = false,
                isCapturingPhoto = false,
            )
        }
        if (!hasCameraHardware) {
            _uiState.update { it.copy(welcomeState = CameraWelcomeState.noCameraHardware()) }
            return gen
        }
        if (!hasCameraPermission) {
            val welcome = if (cameraPermissionDeniedPermanently) {
                CameraWelcomeState.permissionDenied()
            } else {
                CameraWelcomeState.permissionNotDetermined()
            }
            _uiState.update { it.copy(welcomeState = welcome) }
            return gen
        }
        _uiState.update {
            it.copy(
                cameraSessionActive = true,
                welcomeState = CameraWelcomeState.startingCamera(),
            )
        }
        return gen
    }

    fun stopCamera() {
        cameraGeneration = null
        finalizingEditorSnapshot = null
        _uiState.update { state ->
            state.copy(
                cameraGeneration = null,
                editor = state.editor.showTool(CameraEditorTool.NONE, expanded = state.isExpanded)
                    .setRecordingVideo(false),
                cameraReady = false,
                cameraSessionActive = false,
                isShutterPressed = false,
                isRecording = false,
                isFinalizingRecording = false,
                isCapturingPhoto = false,
                welcomeState = CameraWelcomeState.Hidden,
            )
        }
        flushDeferredPresentationStyle()
    }

    /**
     * Updates live preview readiness (`FlashCamera.observePreview(_:)`).
     * Ignores stale events after `stopCamera()` so interrupted preview never leaks controls.
     */
    fun onPreviewAvailabilityChanged(available: Boolean, generation: UUID? = cameraGeneration) {
        if (cameraGeneration == null || generation != cameraGeneration) return
        _uiState.update { state ->
            val wasPressed = state.isShutterPressed
            val nextRecording = if (!available && wasPressed) false else state.isRecording
            val nextWelcomeState = when {
                available -> CameraWelcomeState.Hidden
                !state.cameraSessionActive -> state.welcomeState
                state.welcomeState is CameraWelcomeState.Hidden -> CameraWelcomeState.startingCamera()
                else -> state.welcomeState
            }
            state.copy(
                cameraReady = available,
                isShutterPressed = if (!available) false else state.isShutterPressed,
                isCapturingPhoto = if (!available) false else state.isCapturingPhoto,
                isRecording = nextRecording,
                editor = state.editor.setRecordingVideo(nextRecording),
                welcomeState = nextWelcomeState,
            )
        }
    }

    /**
     * Called 3 seconds after camera startup if preview still hasn't come online
     * (`FlashCamera.swift:320-325`). Keeps observing so recovery works even if camera warms up late.
     */
    fun onCameraStartupTimeout(generation: UUID? = cameraGeneration) {
        if (cameraGeneration == null || generation != cameraGeneration) return
        val current = _uiState.value
        if (current.cameraReady || !current.cameraSessionActive) return
        _uiState.update { it.copy(welcomeState = CameraWelcomeState.startupTimedOut()) }
    }

    // MARK: - Shutter & Recording Transitions

    fun onShutterPressed(): Boolean {
        val state = _uiState.value
        if (!state.cameraReady ||
            state.isShutterPressed ||
            state.isRecording ||
            state.isFinalizingRecording ||
            state.isCapturingPhoto ||
            state.isInserting ||
            state.editor.isEditing
        ) {
            return false
        }
        _uiState.update { it.copy(isShutterPressed = true) }
        return true
    }

    fun onRecordingStarted() {
        haptics?.play(HapticCue.RECORDING_STARTED)
        finalizingEditorSnapshot = null
        _uiState.update { state ->
            state.copy(
                isRecording = true,
                isFinalizingRecording = false,
                editor = state.editor.setRecordingVideo(true),
            )
        }
    }

    /**
     * Marks an active video recording as stopping while CameraX flushes the MP4 and probes duration.
     * Snapshots the editor state and locks shutter, editor edits, clear-edits, and resize until
     * finalization either enters [insertCapture], fails via [onRecordingFailed], or [stopCamera] runs.
     */
    fun onRecordingStopping(): FlashEditorDraftState {
        val current = _uiState.value
        if (current.isRecording) {
            haptics?.play(HapticCue.RECORDING_STOPPED)
        }
        val snapshot = finalizingEditorSnapshot ?: current.editor.setRecordingVideo(false)
        finalizingEditorSnapshot = snapshot
        _uiState.update { state ->
            state.copy(
                isRecording = false,
                isShutterPressed = false,
                isFinalizingRecording = true,
                editor = state.editor.setRecordingVideo(false),
            )
        }
        return snapshot
    }

    fun onRecordingStopped() {
        if (_uiState.value.isRecording) {
            haptics?.play(HapticCue.RECORDING_STOPPED)
        }
        finalizingEditorSnapshot = null
        _uiState.update { state ->
            state.copy(
                isRecording = false,
                isFinalizingRecording = false,
                isShutterPressed = false,
                editor = state.editor.setRecordingVideo(false),
            )
        }
        flushDeferredPresentationStyle()
    }

    fun onRecordingFailed(message: String = "Couldn’t record the video. Try again.") {
        finalizingEditorSnapshot = null
        _uiState.update { state ->
            state.copy(
                isRecording = false,
                isFinalizingRecording = false,
                isShutterPressed = false,
                editor = state.editor.setRecordingVideo(false),
            )
        }
        flushDeferredPresentationStyle()
        report(message)
    }

    fun onShutterCancelled() {
        finalizingEditorSnapshot = null
        _uiState.update { state ->
            state.copy(
                isShutterPressed = false,
                isRecording = false,
                isFinalizingRecording = false,
                isCapturingPhoto = false,
                editor = state.editor.setRecordingVideo(false),
            )
        }
        flushDeferredPresentationStyle()
    }

    fun onPhotoCaptureStarted() {
        haptics?.play(HapticCue.SHUTTER)
        _uiState.update { it.copy(isShutterPressed = false, isCapturingPhoto = true) }
    }

    fun onPhotoCaptureFailed(message: String = "Couldn’t take this photo. Try again.") {
        _uiState.update { it.copy(isCapturingPhoto = false, isShutterPressed = false) }
        report(message)
    }

    /**
     * Resets `isCapturingPhoto` when an in-flight photo capture coroutine aborts or cancels before
     * handing off to [insertCapture] within the same [session] (F257).
     */
    fun clearPhotoCaptureInFlight(session: MessagesCaptureSession) {
        if (!isCaptureSessionActive(session)) return
        _uiState.update { state ->
            if (state.isCapturingPhoto || state.isShutterPressed) {
                state.copy(isCapturingPhoto = false, isShutterPressed = false)
            } else {
                state
            }
        }
    }

    // MARK: - Creative Editor Actions (FlashEditor.swift parity)

    fun showEditorTool(tool: CameraEditorTool) {
        _uiState.update { state ->
            if (!state.isEditorInteractive && tool != CameraEditorTool.NONE) return@update state
            val nextEditor = state.editor.showTool(tool, expanded = state.isExpanded)
            state.copy(editor = nextEditor)
        }
    }

    fun updateCaption(
        text: String,
        renderedLineCount: Int = text.count { it == '\n' } + 1,
        editRevision: Long? = null,
    ) {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.updateCaption(text, renderedLineCount, editRevision))
        }
    }

    fun updateCaptionTransform(
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(
                editor = state.editor.updateCaptionTransform(
                    deltaNormalizedX = deltaNormalizedX,
                    deltaNormalizedY = deltaNormalizedY,
                    scaleFactor = scaleFactor,
                    rotationDeltaDegrees = rotationDeltaDegrees,
                ),
            )
        }
    }

    fun addInkStroke(stroke: InkStroke) {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.addStroke(stroke))
        }
    }

    /**
     * Applies a drawing toolbar action to the CURRENT drawing inside the state update, so two
     * actions before the next recomposition (or an action racing a stroke commit) both land.
     */
    fun updateDrawing(transform: (DrawingState) -> DrawingState) {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.updateDrawing(transform))
        }
    }

    fun selectSong(song: String?) {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.selectSong(song))
        }
    }

    fun clearDrawingAndCaption() {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.clearDrawingAndCaption())
        }
    }

    /** Exact parity with `FlashEditor.reset()` (top-left Trash button, intentionally no haptic). */
    fun resetEditor() {
        _uiState.update { state ->
            if (!state.isEditorInteractive) return@update state
            state.copy(editor = state.editor.reset())
        }
    }

    // MARK: - Capture Insertion & Single-Flight Handoff (MessagesViewController.insertCapture parity)

    /**
     * Single-flight capture preparation and handoff.
     * - Duplicate capture calls while inserting are dropped cleanly (`photoGoesStraightToDraftOnce`).
     * - Conversation switch mid-flight cancels insertion (`changingConversationsCancelsPendingInsert`).
     * - Original video recording stays staged until send completes or is cancelled (`videoDraftKeepsOriginalRecordingUntilDiscarded`).
     */
    suspend fun insertCapture(
        media: FlashMedia,
        prepareMedia: suspend (FlashMedia, FlashEditorDraftState) -> Result<FlashMedia> = { raw, _ -> Result.success(raw) },
        deliveryHandler: FlashDeliveryHandler,
    ): Boolean {
        val snapshot = _uiState.value
        val activeThread = snapshot.thread
        if (activeThread == null || snapshot.isInserting || snapshot.viewer != null || selectedMessageId != null) {
            cleanupDroppedDraftFiles(media, snapshot)
            if (!snapshot.isInserting && snapshot.isFinalizingRecording) {
                finalizingEditorSnapshot = null
                _uiState.update { it.copy(isFinalizingRecording = false) }
                flushDeferredPresentationStyle()
            }
            return false
        }

        val capturedRequestId = requestId
        val editorSnapshot = finalizingEditorSnapshot ?: snapshot.editor
        finalizingEditorSnapshot = null
        var preparedMedia: FlashMedia? = null
        activeInsertDraftFiles = media.draftFiles

        _uiState.update {
            it.copy(
                isInserting = true,
                isBusy = true,
                isCapturingPhoto = false,
                isShutterPressed = false,
                isRecording = false,
                isFinalizingRecording = false,
                alert = null,
            )
        }
        flushDeferredPresentationStyle()

        try {
            val preparedResult = prepareMedia(media, editorSnapshot)
            if (requestId != capturedRequestId) {
                preparedResult.getOrNull()?.let { cleanupPreparedMedia(it, media) }
                media.draftFiles?.cleanup()
                return false
            }

            if (_uiState.value.thread != activeThread) {
                preparedResult.getOrNull()?.let { cleanupPreparedMedia(it, media) }
                media.draftFiles?.cleanup()
                newFlash()
                report("The conversation changed. Create a new flash here.")
                return false
            }

            val prepared = preparedResult.getOrElse {
                handleInsertFailure(capturedRequestId, media)
                return false
            }
            preparedMedia = prepared

            val messageId = UUID.randomUUID()
            val payload = FlashMessageLink.makePayload(prepared, id = messageId)
            val deliveryResult = deliveryHandler.deliver(payload)

            if (requestId != capturedRequestId) {
                return false
            }

            return deliveryResult.fold(
                onSuccess = {
                    if (prepared is FlashMedia.Video) {
                        stagedVideo?.second?.cleanup()
                        stagedVideo = messageId to prepared.files
                    }
                    cleanupOriginalAfterDelivery(prepared, media)
                    clearDraft()
                    haptics?.play(HapticCue.SUCCESS)
                    onDismissHost?.invoke()
                    true
                },
                onFailure = {
                    cleanupPreparedMedia(prepared, media)
                    handleInsertFailure(capturedRequestId, media)
                    false
                },
            )
        } catch (cancelled: CancellationException) {
            preparedMedia?.let { cleanupPreparedMedia(it, media) }
            media.draftFiles?.cleanup()
            handleInsertCancellation(capturedRequestId)
            throw cancelled
        } catch (_: Exception) {
            preparedMedia?.let { cleanupPreparedMedia(it, media) }
            handleInsertFailure(capturedRequestId, media)
            return false
        } finally {
            if (activeInsertDraftFiles === media.draftFiles) {
                activeInsertDraftFiles = null
            }
        }
    }

    fun didStartSending(messageId: UUID?) {
        if (messageId != null && stagedVideo?.first == messageId) {
            stagedVideo?.second?.cleanup()
            stagedVideo = null
        }
    }

    fun didCancelSending(messageId: UUID?) {
        if (messageId != null && stagedVideo?.first == messageId) {
            stagedVideo?.second?.cleanup()
            stagedVideo = null
        }
    }

    fun discardFailedInsert() {
        newFlash()
    }

    /**
     * Enters busy video-validation state before async playback probing, preventing `didBecomeActive`
     * from transiently starting the camera (`MessagesViewController.swift:65, 187`).
     */
    fun beginValidatingReceivedMedia() {
        clearDraft()
        _uiState.update { it.copy(isBusy = true, isValidatingViewer = true) }
    }

    // MARK: - Received Flash Viewer Routing (MessagesViewController.open parity)

    fun openReceivedFlash(
        linkUrl: String?,
        mediaUriString: String?,
        mediaType: CaptureMediaType?,
        shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
        isPending: Boolean = false,
        isMediaReadable: Boolean = true,
    ) {
        if (isPending) return
        val parsed = FlashMessageLink.parse(linkUrl)
        val key = parsed?.id
        if (key != null && selectedMessageId == key) return
        if (linkUrl != null && parsed == null && mediaUriString == null) {
            replyInConversation()
            return
        }

        clearDraft()
        selectedMessageId = key

        val hasLocalMedia = !mediaUriString.isNullOrBlank() &&
            FlashIncomingIntentRouter.isAllowedLocalMediaUri(mediaUriString) &&
            isMediaReadable

        if (!hasLocalMedia) {
            replyInConversation()
            return
        }

        val resolvedType = mediaType ?: inferMediaTypeFromUri(mediaUriString!!)
        val viewerState = FlashViewerUiState(
            messageId = key,
            mediaType = resolvedType,
            mediaUriString = mediaUriString!!,
            shouldExpire = shouldExpire,
            isPlaying = false,
            maxPlaybackDurationMs = Constants.MAX_VIDEO_DURATION_MS,
        )

        _uiState.update {
            it.copy(
                isBusy = false,
                isInserting = false,
                isValidatingViewer = false,
                viewer = viewerState,
            )
        }
        if (_uiState.value.presentationStyle == FlashPresentationStyle.COMPACT) {
            requestPresentationStyle(FlashPresentationStyle.EXPANDED)
        }
    }

    fun toggleViewerPlayback() {
        haptics?.play(HapticCue.TAP)
        _uiState.update { state ->
            state.copy(viewer = state.viewer?.togglePlayback())
        }
    }

    fun pauseViewer() {
        _uiState.update { state ->
            state.copy(viewer = state.viewer?.paused())
        }
    }

    fun onViewerPlaybackEnded() {
        pauseViewer()
    }

    fun onViewerClose() {
        haptics?.play(HapticCue.TAP)
        pauseViewer()
        onDismissHost?.invoke()
    }

    fun onViewerFlashBack() {
        haptics?.play(HapticCue.TAP)
        pauseViewer()
        newFlash()
    }

    fun onViewerFlashBack(
        hasCameraHardware: Boolean,
        hasCameraPermission: Boolean,
        cameraPermissionDeniedPermanently: Boolean,
    ) {
        haptics?.play(HapticCue.TAP)
        pauseViewer()
        newFlash(
            hasCameraHardware = hasCameraHardware,
            hasCameraPermission = hasCameraPermission,
            cameraPermissionDeniedPermanently = cameraPermissionDeniedPermanently,
        )
    }

    fun replyInConversation() {
        newFlash()
        report(FlashIncomingIntentRouter.UNAVAILABLE_MEDIA_MESSAGE)
    }

    fun report(message: String) {
        haptics?.play(HapticCue.ERROR)
        _uiState.update {
            it.copy(alert = FlashAlertState.Message(body = message))
        }
    }

    fun prepareRetryFailedInsert() {
        _uiState.update { state ->
            if (state.alert is FlashAlertState.InsertFailed) state.copy(alert = null) else state
        }
    }

    fun dismissAlert() {
        val previousAlert = _uiState.value.alert
        _uiState.update { it.copy(alert = null) }
        if (previousAlert is FlashAlertState.Message) {
            val state = _uiState.value
            if (isForegroundActive &&
                state.viewer == null &&
                !state.isInserting &&
                !state.isValidatingViewer &&
                cameraGeneration == null &&
                state.presentationStyle != FlashPresentationStyle.TRANSCRIPT
            ) {
                expandCameraIfNeeded()
                val capabilities = cameraCapabilities()
                startCamera(
                    hasCameraHardware = capabilities.hasCameraHardware,
                    hasCameraPermission = capabilities.hasCameraPermission,
                    cameraPermissionDeniedPermanently = capabilities.cameraPermissionDeniedPermanently,
                )
            }
        }
    }

    // MARK: - Internal Helpers

    private fun cleanupPreparedMedia(prepared: FlashMedia, original: FlashMedia) {
        if (prepared !== original && prepared.draftFiles !== original.draftFiles) {
            prepared.draftFiles?.cleanup()
        }
    }

    private fun cleanupOriginalAfterDelivery(prepared: FlashMedia, original: FlashMedia) {
        if (prepared === original) return
        val originalFiles = original.draftFiles ?: return
        if (originalFiles !== prepared.draftFiles) originalFiles.cleanup()
    }

    private fun handleInsertCancellation(capturedRequestId: UUID) {
        if (requestId != capturedRequestId) return
        stopCamera()
        _uiState.update {
            it.copy(
                isInserting = false,
                isBusy = false,
                alert = null,
            )
        }
    }

    private fun handleInsertFailure(capturedRequestId: UUID, originalMedia: FlashMedia) {
        if (requestId != capturedRequestId) return
        stopCamera()
        haptics?.play(HapticCue.ERROR)
        _uiState.update {
            it.copy(
                isInserting = false,
                isBusy = false,
                alert = FlashAlertState.InsertFailed(pendingMedia = originalMedia),
            )
        }
    }

    private fun cleanupDroppedDraftFiles(media: FlashMedia, snapshot: MessagesCompanionUiState) {
        val draftFiles = media.draftFiles ?: return
        val retryFiles = (snapshot.alert as? FlashAlertState.InsertFailed)?.pendingMedia?.draftFiles
        if (draftFiles === activeInsertDraftFiles ||
            draftFiles === stagedVideo?.second ||
            draftFiles === retryFiles
        ) {
            return
        }
        draftFiles.cleanup()
    }

    private fun flushDeferredPresentationStyle() {
        val deferred = pendingPresentationStyle ?: return
        val state = _uiState.value
        if (state.isRecording || state.isFinalizingRecording) return
        pendingPresentationStyle = null
        if (deferred == FlashPresentationStyle.EXPANDED && state.presentationStyle != FlashPresentationStyle.EXPANDED) {
            expansionRequestCount += 1
        }
        onRequestPresentationStyle?.invoke(deferred)
        applyPresentationStyle(deferred)
    }

    private fun applyPresentationStyle(style: FlashPresentationStyle) {
        _uiState.update { state ->
            val nextExpanded = (style == FlashPresentationStyle.EXPANDED)
            val nextEditor = if (!nextExpanded && state.editor.isEditing) {
                state.editor.showTool(CameraEditorTool.NONE, expanded = false)
            } else {
                state.editor
            }
            state.copy(
                presentationStyle = style,
                editor = nextEditor,
            )
        }
    }

    private fun expandCameraIfNeeded() {
        val state = _uiState.value
        if (!expandCameraOnActivation ||
            state.presentationStyle != FlashPresentationStyle.COMPACT ||
            state.viewer != null ||
            state.isInserting ||
            state.isValidatingViewer ||
            state.alert != null
        ) {
            return
        }
        expandCameraOnActivation = false
        requestPresentationStyle(FlashPresentationStyle.EXPANDED)
    }

    private fun inferMediaTypeFromUri(uriString: String): CaptureMediaType {
        val lower = uriString.lowercase()
        return if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.contains("video")) {
            CaptureMediaType.VIDEO
        } else {
            CaptureMediaType.PHOTO
        }
    }

    companion object {
        const val CAMERA_STARTUP_TIMEOUT_MS: Long = 3_000L
        const val HOLD_TO_RECORD_THRESHOLD_MS: Long = 250L
    }
}
