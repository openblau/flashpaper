package com.joeblau.flashpaper.feature.camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import com.joeblau.flashpaper.core.design.GlassCircleSurface
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.camera.CameraPreviewSurface
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.camera.RecordingMeterBar
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.camera.rememberCameraPreviewState
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraEditorDock
import com.joeblau.flashpaper.core.editor.CameraEditorToolOrdering
import com.joeblau.flashpaper.core.editor.CameraInputPanelContainer
import com.joeblau.flashpaper.core.editor.DEFAULT_DRAWING_REFERENCE_WIDTH_DP
import com.joeblau.flashpaper.core.editor.DrawingCanvasView
import com.joeblau.flashpaper.core.editor.TextOverlayCanvas
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.music.MusicSyncCard
import com.joeblau.flashpaper.core.music.SpotifyAuthAndApiClient
import com.joeblau.flashpaper.core.music.SpotifyTrackId
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private val UnreadDigitEasing = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)
private val UploadSweepEasing = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)

/**
 * Full-screen primary Camera experience implementing 1:1 Apple Flashpaper parity (#29-#32, #37-#38):
 *
 * - Edge-to-edge live [CameraPreviewSurface] with NO hardware flash/torch button and NO tap-to-focus.
 *   Only 0.25s white screen flash, double-tap blur-only lens flip, pinch & vertical slide zoom.
 * - Recording and cancel-send progress span the status bar and camera controls.
 * - Transparent passthrough top bar: top-left Menu / Clear (`×`), top-center spring-animated
 *   `Cancel Send` glass pill, top-right crimson `UnreadTapsBadgeButton` with rolling numeric digits.
 * - 4dp ping-pong [IndeterminateUploadProgressBar] directly on the seam between preview and tile grid.
 * - Isolated watermark layer ([DrawingCanvasView] + [TextOverlayCanvas]) + bottom-left Sensors button
 *   & bottom-right creative tool row ([GroupSensorControlsOverlay]).
 * - Unified keyboard-height [CameraEditorDock] (`CameraEditorBar` + `DrawingToolsPanel` + `MusicSyncCard`).
 * - Bottom 4×2 [CameraGroupPagerGrid] with tile bounds tracking, tap-for-photo, 350ms hold-for-video
 *   + vertical slide-to-zoom, and tappable/scrubbable page indicator dots.
 * - Full-screen 300ms parabolic [CaptureFlightOverlay] arcing from preview into the exact tapped tile.
 */
@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    cameraController: FlashCameraController,
    onOpenMenu: () -> Unit,
    onOpenPlayback: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    currentUserUid: String? = null,
    onRequestSensorPermission: ((SensorSetting) -> Unit)? = null,
    onOpenAppSettings: (() -> Unit)? = null,
    onConnectSpotify: (() -> Unit)? = null,
    onOpenMusicApp: ((MusicProviderType) -> Unit)? = null,
    onRequestNotificationAccess: (() -> Unit)? = null,
    reduceMotionOverride: Boolean? = null,
    loadingGroups: Boolean = false,
    menuVisible: Boolean = false,
) {
    val context = LocalContext.current
    val audioScope = rememberCoroutineScope()
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) audioScope.launch {
            val selected = withContext(Dispatchers.IO) {
                runCatching { VideoSoundtrack.open(context, uri) }.getOrNull()
            }
            if (selected == null) viewModel.showStatusToast("Choose a playable, unprotected audio file.")
            else viewModel.selectSoundtrack(selected)
        }
    }
    val density = LocalDensity.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Narrow cameraController.state strictly to recording fields so pinch/drag/ramp zoom
    // updates never recompose CameraScreen.
    val recordingStateFlow = remember(cameraController) {
        cameraController.state
            .map { it.isRecording to it.recordingStartedAtMs }
            .distinctUntilChanged()
    }
    val initialRecordingState = remember(cameraController) {
        val current = cameraController.state.value
        current.isRecording to current.recordingStartedAtMs
    }
    val recordingState by recordingStateFlow.collectAsStateWithLifecycle(initialValue = initialRecordingState)
    val isCameraRecording = recordingState.first
    val recordingStartedAtMs = recordingState.second
    val previewState = rememberCameraPreviewState(haptics = haptics)

    val reduceMotion = reduceMotionOverride ?: rememberSystemReduceMotion(context)

    var rootOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var previewRectInRoot by remember { mutableStateOf(FlightRect.ZERO) }
    // One value feeds both the live DrawingCanvasView and the photo/video/flight export, so the
    // preview and the exported watermark can never disagree about the editor reference width.
    val editorGeometry = cameraEditorGeometry(previewRectInRoot, density.density)
    var gridHeightPx by remember { mutableIntStateOf(0) }
    // Plain non-snapshot HashMap so HorizontalPager scrolling never triggers per-frame
    // snapshot writes or CameraScreen recompositions.
    val tileRectsInRoot = remember { HashMap<String, FlightRect>() }

    fun toRootLocal(rect: FlightRect): FlightRect = FlightRect(
        left = rect.left - rootOriginInRoot.x,
        top = rect.top - rootOriginInRoot.y,
        width = rect.width,
        height = rect.height,
    )

    // The sheet keeps the preview mounted, but the camera is no longer interactive.
    LifecycleResumeEffect(viewModel, menuVisible) {
        if (menuVisible) {
            viewModel.clearPendingSensorEnable()
        } else {
            viewModel.onCameraForegroundChanged(true)
            viewModel.onPermissionResultChanged()
        }
        onPauseOrDispose {
            viewModel.onCameraForegroundChanged(false)
            if (cameraController.state.value.isRecording) {
                viewModel.stopVideoRecording(cameraController)
            }
        }
    }

    LaunchedEffect(viewModel, previewState, context) {
        viewModel.effects.collect { effect ->
            when (effect) {
                CameraTransientEffect.ScreenFlash -> previewState.triggerScreenFlash()
                is CameraTransientEffect.RequestSensorPermission -> {
                    onRequestSensorPermission?.invoke(effect.setting)
                }
                CameraTransientEffect.OpenAppSettings -> {
                    if (onOpenAppSettings != null) {
                        onOpenAppSettings()
                    } else {
                        openApplicationDetailsSettings(context)
                    }
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark)
            .onGloballyPositioned { coords ->
                rootOriginInRoot = coords.positionInRoot()
            },
    ) {
        // Primary vertical split: full-bleed live preview on top, 4x2 group tile grid on bottom
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        previewRectInRoot = FlightRect.fromComposeRect(coords.boundsInRoot())
                    },
            ) {
                val isEditing = uiState.editState.isEditing
                val flipCamera: () -> Unit = {
                    if (!isEditing) {
                        previewState.animateCameraFlip(reduceMotion = reduceMotion) {
                            val before = cameraController.state.value.facing
                            val actual = cameraController.toggleCamera(playHaptic = false)
                            if (actual == before) haptics?.play(HapticCue.WARNING)
                        }
                    }
                }
                CameraPreviewSurface(
                    controller = cameraController,
                    previewState = previewState,
                    gesturesEnabled = !isEditing && !isCameraRecording,
                    verticalDragZoomEnabled = !isEditing && !isCameraRecording,
                    reduceMotion = reduceMotion,
                    onSingleTap = {
                        val active = uiState.editState.activeTool
                        if (active == CameraEditorTool.TEXT || active == CameraEditorTool.MUSIC) {
                            viewModel.dismissEditor(playHaptic = true)
                        }
                    },
                    onFlipCamera = flipCamera,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // Layer 3A: Isolated watermark canvas (drawing + text ONLY, never UI buttons or bars)
                    Box(modifier = Modifier.fillMaxSize()) {
                        DrawingCanvasView(
                            state = uiState.editState.drawing,
                            isDrawingEnabled = uiState.editState.activeTool == CameraEditorTool.DRAW,
                            onStrokeCompleted = viewModel::addDrawingStroke,
                            onStrokeStarted = viewModel::onDrawingStrokeStarted,
                            onStrokeCancelled = viewModel::onDrawingStrokeCancelled,
                            // Same reference width the photo/video/flight export uses, so stroke
                            // thickness relative to the image matches what was drawn.
                            referenceWidthDp = editorGeometry.referenceWidthDp,
                        )

                        TextOverlayCanvas(
                            state = uiState.editState.text,
                            isEditingText = uiState.editState.activeTool == CameraEditorTool.TEXT,
                            onTextChanged = { text, _ -> viewModel.updateCaptionText(text) },
                            onTextEdited = { text, _, editRevision ->
                                viewModel.updateCaptionText(text, editRevision = editRevision)
                            },
                            onTransformChanged = viewModel::transformCaptionText,
                            captionResetRevision = uiState.editState.captionResetRevision,
                            onBackgroundTap = if (uiState.editState.activeTool == CameraEditorTool.TEXT) {
                                { viewModel.dismissEditor(playHaptic = true) }
                            } else {
                                null
                            },
                        )
                    }

                    // Layer 3B: Floating Sensors button and creative tools
                    GroupSensorControlsOverlay(
                        editState = uiState.editState,
                        motionControl = uiState.motionControl,
                        weatherControl = uiState.weatherControl,
                        locationControl = uiState.locationControl,
                        onToggleSensorGroup = viewModel::onSensorControlTapped,
                        onOpenTool = viewModel::openEditorTool,
                        onFlipCamera = flipCamera,
                        haptics = haptics,
                        musicLabel = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
                        isRecording = isCameraRecording || uiState.isRecordingVideo,
                        showSensorsSheet = uiState.showSensorsSheet,
                        onOpenSensors = viewModel::openSensorsSheet,
                        onDismissSensors = viewModel::dismissSensorsSheet,
                    )
                }

                // 4dp blue ping-pong upload throbber pinned right on the preview/grid seam
                IndeterminateUploadProgressBar(
                    isAnimating = uiState.isUploading,
                    reduceMotion = reduceMotion,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                )
            }

            // Bottom 4x2 paginated group shutter tile grid (hidden while editing,
            // reserving its slot so the preview and caption never jump when toggling the keyboard)
            if (!uiState.editState.isEditing) {
                CameraGroupPagerGrid(
                    pages = uiState.groupPages,
                    loadingGroups = loadingGroups,
                    currentPage = uiState.currentPage,
                    isRecording = isCameraRecording || uiState.isRecordingVideo,
                    recordingGroupId = uiState.recordingGroupId,
                    currentUserUid = currentUserUid,
                    reduceMotion = reduceMotion,
                    onPageSelected = { page -> viewModel.onGroupPageSelected(page, fromUserInteraction = true) },
                    onPagerDragStarted = viewModel::onGroupGridDragStarted,
                    onTileBoundsChanged = { groupId, rect ->
                        if (tileRectsInRoot[groupId] != rect) {
                            tileRectsInRoot[groupId] = rect
                        }
                    },
                    onTapPhoto = { group ->
                        viewModel.capturePhoto(
                            group = group,
                            cameraController = cameraController,
                            previewWidthPx = editorGeometry.previewWidthPx,
                            previewHeightPx = editorGeometry.previewHeightPx,
                            previewWidthDp = editorGeometry.referenceWidthDp,
                            reduceMotion = reduceMotion,
                        )
                    },
                    onPrimeVideo = { touchDownMs ->
                        viewModel.onVideoPrime(cameraController, touchDownMs)
                    },
                    onCancelPrime = {
                        viewModel.onVideoPrimeCancelled(cameraController)
                    },
                    onStartVideoRecording = { group ->
                        viewModel.startVideoRecording(
                            group = group,
                            cameraController = cameraController,
                            previewWidthPx = editorGeometry.previewWidthPx,
                            previewHeightPx = editorGeometry.previewHeightPx,
                            previewWidthDp = editorGeometry.referenceWidthDp,
                            reduceMotion = reduceMotion,
                        )
                    },
                    onEndVideoRecording = { group ->
                        viewModel.stopVideoRecording(cameraController, groupId = group.id)
                    },
                    onVerticalDragZoom = { group, deltaYDp ->
                        viewModel.onVideoVerticalDragZoom(cameraController, deltaYDp, groupId = group.id)
                    },
                    onCreateGroupClick = {
                        if (viewModel.onMenuTapped()) {
                            onOpenMenu()
                        }
                    },
                    modifier = Modifier
                        .onSizeChanged { if (it.height > 0) gridHeightPx = it.height }
                        .navigationBarsPadding(),
                )
            } else if (gridHeightPx > 0) {
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(with(density) { gridHeightPx.toDp() }),
                )
            } else {
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .aspectRatio(CameraTileGestureConfig.GRID_ASPECT_RATIO),
                )
            }
        }

        // Leave only the live preview visible above the sheet.
        AnimatedVisibility(
            visible = !menuVisible,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(100)),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            CameraTopBar(
                topLeftNavMode = uiState.topLeftNavMode,
                recordingStartedAtMs = recordingStartedAtMs
                    .takeIf { isCameraRecording && !uiState.editState.isEditing },
                cancelSendWindow = uiState.cancelSendWindow,
                unreadCount = uiState.unreadCount,
                isDownloadingMedia = uiState.isDownloadingMedia,
                isOnline = uiState.isOnline,
                reduceMotion = reduceMotion,
                onMenuClick = {
                    if (viewModel.onMenuTapped()) {
                        onOpenMenu()
                    }
                },
                onClearEditsClick = { viewModel.clearEdits() },
                onCancelSendClick = { viewModel.cancelLatestSend() },
                onUnreadTapsClick = {
                    if (viewModel.onUnreadTapsTapped()) {
                        onOpenPlayback()
                    }
                },
            )
        }

        // Red status error toast pill beneath the top bar (auto-dismissed after 4s)
        CameraStatusToast(
            toast = uiState.statusToast,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 60.dp, start = 24.dp, end = 24.dp),
        )

        // Unified docked editor bar + keyboard-height Draw / Music input panels
        CameraEditorDock(
            editState = uiState.editState,
            onSelectTool = viewModel::openEditorTool,
            onDone = { viewModel.dismissEditor(playHaptic = false) },
            onDrawingAction = viewModel::updateDrawing,
            musicPanelContent = { panelHeightDp ->
                CameraInputPanelContainer(panelHeightDp = panelHeightDp) {
                    val cardModifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .widthIn(max = 448.dp)
                        .heightIn(min = 232.dp, max = 278.dp)
                    val file = uiState.soundtrack
                    if (file != null) {
                        SoundtrackCard(
                            file = file,
                            onCue = viewModel::cueSoundtrack,
                            onRemove = {
                                VideoSoundtrack.releaseAccess(context, file.uri)
                                viewModel.selectSoundtrack(null)
                            },
                            modifier = cardModifier,
                        )
                    } else {
                        MusicSyncCard(
                            uiState = uiState.musicUiState,
                            onChooseAudioFile = { audioPicker.launch(arrayOf("audio/*")) },
                            onToggleSync = viewModel::toggleMusicSync,
                            onTogglePlayPause = viewModel::toggleMusicPlayPause,
                            onRewindFiveSeconds = viewModel::rewindMusicFiveSeconds,
                            onSeekTo = viewModel::seekMusicTo,
                            onUseNowPlaying = viewModel::useMusicNowPlaying,
                            onConnectSpotify = { onConnectSpotify?.invoke() },
                            onOpenProviderApp = {
                                val provider = uiState.musicUiState.playbackState.activeProvider
                                if (onOpenMusicApp != null) {
                                    onOpenMusicApp(provider)
                                } else {
                                    openDefaultMusicProvider(
                                        context = context,
                                        provider = provider,
                                        trackUrl = uiState.musicUiState.playbackState.track?.externalUrl,
                                    )
                                }
                            },
                            onRequestNotificationAccess = {
                                if (onRequestNotificationAccess != null) {
                                    onRequestNotificationAccess()
                                } else {
                                    YouTubeMusicController.openNotificationListenerSettings(context)
                                }
                            },
                            haptics = haptics,
                            modifier = cardModifier,
                        )
                    }
                }
            },
            musicLabel = CameraEditorToolOrdering.DEFAULT_MUSIC_LABEL,
            haptics = haptics,
            onLeaveMusicPanel = viewModel::onLeaveMusicPanel,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxSize(),
        )

        // Full-screen 300ms parabolic CaptureFlight card overlay above preview & tile grid
        val activeFlight = uiState.activeFlight
        val targetTileRect = activeFlight?.let { tileRectsInRoot[it.recipientGroupId] }
        CaptureFlightOverlay(
            event = activeFlight,
            previewRect = toRootLocal(previewRectInRoot),
            targetRect = targetTileRect?.let(::toRootLocal),
            reduceMotion = reduceMotion,
            onFlightFinished = viewModel::onFlightAnimationFinished,
            onFlightRenderingChanged = viewModel::onFlightRenderingChanged,
        )

        // First-time explicit sensor sharing confirmation dialog
        SensorConsentDialog(
            consent = uiState.pendingSensorConsent,
            onConfirm = viewModel::confirmSensorConsent,
            onDismiss = viewModel::dismissSensorConsent,
        )
    }
}

// -----------------------------------------------------------------------------
// Top Transparent Passthrough Navigation Chrome
// -----------------------------------------------------------------------------

@Composable
fun CameraTopBar(
    topLeftNavMode: TopLeftNavMode,
    recordingStartedAtMs: Long?,
    cancelSendWindow: CancelSendWindow?,
    unreadCount: Int,
    isOnline: Boolean,
    reduceMotion: Boolean,
    onMenuClick: () -> Unit,
    onClearEditsClick: () -> Unit,
    onCancelSendClick: () -> Unit,
    onUnreadTapsClick: () -> Unit,
    modifier: Modifier = Modifier,
    isDownloadingMedia: Boolean = false,
) {
    // Only the controls consume status bar insets. Both fills use their full measured bounds,
    // including the space above the buttons and the bottom padding below them.
    Box(modifier = modifier.fillMaxWidth()) {
        CancelSendProgressOverlay(window = cancelSendWindow, modifier = Modifier.matchParentSize())
        RecordingMeterBar(
            isRecording = recordingStartedAtMs != null,
            startedAtMs = recordingStartedAtMs,
            includeStatusBarInset = false,
            reduceMotion = reduceMotion,
            modifier = Modifier.matchParentSize(),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(56.dp)
                .padding(horizontal = 12.dp),
        ) {
            // Top-left: Menu (hamburger) or Clear (×) or Hidden
            when (topLeftNavMode) {
                TopLeftNavMode.MENU -> {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .size(44.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = "Menu" }
                            .clickable(role = Role.Button, onClick = onMenuClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Menu,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }

                TopLeftNavMode.CLEAR -> {
                    GlassCircleSurface(
                        size = 48.dp,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .clip(CircleShape)
                            .semantics { contentDescription = "Clear text and drawing" }
                            .clickable(role = Role.Button, onClick = onClearEditsClick),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(28.dp))
                    }
                }

                TopLeftNavMode.NONE -> Unit
            }

            // Top-center: Spring-animated Cancel Send glass capsule pill
            CancelSendPillButton(
                visible = cancelSendWindow != null,
                reduceMotion = reduceMotion,
                onClick = onCancelSendClick,
                modifier = Modifier.align(Alignment.Center),
            )

            if (isOnline && unreadCount > 0) {
                UnreadTapsBadgeButton(
                    count = unreadCount,
                    reduceMotion = reduceMotion,
                    onClick = onUnreadTapsClick,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            } else if (isOnline && isDownloadingMedia) {
                Box(
                    modifier = Modifier.align(Alignment.CenterEnd).size(44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp).semantics { contentDescription = "Downloading messages" },
                        color = FlashpaperColors.RecordCrimson,
                        strokeWidth = 2.dp,
                    )
                }
            }
        }
    }
}

/**
 * Exact 1:1 port of Apple `CancelSendButton` (`RecordProgressView.swift:58-124`):
 * - Enter: spring `scale 0.74 -> 1.0`, `alpha 0 -> 1` (or `160ms` fade under Reduce Motion)
 * - Exit: recoil `1.0 -> 1.04` (30% of 180ms) then `1.04 -> 0.74`, `alpha -> 0`
 */
@Composable
private fun CancelSendPillButton(
    visible: Boolean,
    reduceMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scale = remember { Animatable(if (visible) 1f else 0.74f) }
    val alpha = remember { Animatable(if (visible) 1f else 0f) }
    var keepComposed by remember { mutableStateOf(visible) }

    LaunchedEffect(visible, reduceMotion) {
        if (visible) {
            keepComposed = true
            if (reduceMotion) {
                scale.snapTo(1f)
                alpha.animateTo(1f, animationSpec = tween(durationMillis = 160))
            } else {
                coroutineScope {
                    launch {
                        alpha.animateTo(1f, animationSpec = tween(durationMillis = 180))
                    }
                    launch {
                        scale.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(
                                dampingRatio = 0.78f,
                                stiffness = 900f,
                            ),
                        )
                    }
                }
            }
        } else if (keepComposed) {
            if (reduceMotion) {
                alpha.animateTo(0f, animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing))
            } else {
                scale.animateTo(1.04f, animationSpec = tween(durationMillis = 54, easing = FastOutLinearInEasing))
                coroutineScope {
                    launch {
                        scale.animateTo(
                            targetValue = 0.74f,
                            animationSpec = tween(durationMillis = 126, easing = FastOutLinearInEasing),
                        )
                    }
                    launch {
                        alpha.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 126, easing = FastOutLinearInEasing),
                        )
                    }
                }
            }
            keepComposed = false
            scale.snapTo(0.74f)
        }
    }

    if (!keepComposed) return

    Surface(
        modifier = modifier
            .height(44.dp)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
            }
            .clip(CircleShape)
            .semantics {
                contentDescription = "Cancel Send"
                stateDescription = "Cancels the most recent pending send."
            }
            .clickable(enabled = visible, role = Role.Button, onClick = onClick),
        shape = CircleShape,
        color = Color.White.copy(alpha = 0.18f),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.36f)),
    ) {
        Row(
            modifier = Modifier
                .height(44.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Cancel Send",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Exact 1:1 port of Apple `UnreadTapsButton` (`CameraViewController.swift:87-175`):
 * Prominent crimson capsule (`minWidth = 44dp`, `height = 44dp`) with monospaced tabular
 * `17sp` SemiBold white digits and smooth upward numeric rolling transition on count increases.
 */
@Composable
private fun UnreadTapsBadgeButton(
    count: Int,
    reduceMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .height(44.dp)
            .widthIn(min = 44.dp)
            .clip(CircleShape)
            .semantics {
                contentDescription = "Unread taps"
                stateDescription = count.toString()
            }
            .clickable(role = Role.Button, onClick = onClick),
        shape = CircleShape,
        color = FlashpaperColors.RecordCrimson,
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.25f)),
    ) {
        Box(
            modifier = Modifier
                .height(44.dp)
                .widthIn(min = 44.dp)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val increasing = targetState > initialState && initialState > 0
                    if (increasing && !reduceMotion) {
                        ContentTransform(
                            targetContentEnter = slideInVertically(
                                animationSpec = tween(durationMillis = 250, easing = UnreadDigitEasing),
                                initialOffsetY = { fullHeight -> fullHeight },
                            ) + fadeIn(animationSpec = tween(durationMillis = 200)),
                            initialContentExit = slideOutVertically(
                                animationSpec = tween(durationMillis = 250, easing = UnreadDigitEasing),
                                targetOffsetY = { fullHeight -> -fullHeight },
                            ) + fadeOut(animationSpec = tween(durationMillis = 180)),
                        )
                    } else {
                        fadeIn(animationSpec = tween(durationMillis = 200)) togetherWith
                            fadeOut(animationSpec = tween(durationMillis = 120))
                    }
                },
                label = "unreadTapsDigits",
            ) { displayCount ->
                Text(
                    text = displayCount.toString(),
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Progress Bars & Status Toast
// -----------------------------------------------------------------------------

/** Recede from the leading edge until the latest send's cancellation deadline. */
@Composable
private fun CancelSendProgressOverlay(
    window: CancelSendWindow?,
    modifier: Modifier = Modifier,
) {
    if (window == null) return

    val progress = remember(window.sendId) { Animatable(1f) }

    LaunchedEffect(window.sendId, window.deadlineMs) {
        val nowMs = System.nanoTime() / 1_000_000L
        val startFraction = window.fractionRemaining(nowMs)
        val remainingMs = window.remainingMs(nowMs).toInt()
        progress.snapTo(startFraction)
        if (remainingMs > 0) {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = remainingMs, easing = LinearEasing),
            )
        } else {
            progress.snapTo(0f)
        }
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                transformOrigin = TransformOrigin(0f, 0.5f)
                scaleX = progress.value.coerceIn(0f, 1f)
            }
            .background(FlashpaperColors.SelectionBlue),
    )
}

/**
 * Exact 1:1 port of Apple `IndeterminateProgressView.swift`:
 * 4dp blue pill sweeping back and forth across the preview/grid seam every 700ms while expanding
 * from 4dp at the edges to 128dp in the center.
 */
@Composable
private fun IndeterminateUploadProgressBar(
    isAnimating: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!isAnimating) return

    if (reduceMotion) {
        Box(
            modifier = modifier
                .height(4.dp)
                .background(FlashpaperColors.SelectionBlue.copy(alpha = 0.72f)),
        )
        return
    }

    val transition = rememberInfiniteTransition(label = "uploadProgressSweep")
    val sweepFractionState = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = UploadSweepEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "uploadBitCenter",
    )

    // Draw-phase Canvas reading sweepFractionState.value strictly inside DrawScope so
    // upload progress sweeps at 120Hz with zero recompositions and zero relayouts.
    Canvas(modifier = modifier.height(4.dp)) {
        val trackWidthPx = size.width.coerceAtLeast(1f)
        val sweepFraction = sweepFractionState.value
        val contractedPx = 4.dp.toPx()
        val expandedPx = 128.dp.toPx().coerceAtMost(trackWidthPx)
        val centerPeak = 1f - abs(sweepFraction - 0.5f) * 2f
        val smoothPeak = centerPeak * centerPeak * (3f - 2f * centerPeak)
        val bitWidthPx = contractedPx + (expandedPx - contractedPx) * smoothPeak
        val centerX = (contractedPx * 0.5f) + (trackWidthPx - contractedPx) * sweepFraction
        val leftPx = (centerX - bitWidthPx * 0.5f).coerceIn(0f, (trackWidthPx - bitWidthPx).coerceAtLeast(0f))
        drawRect(
            color = FlashpaperColors.SelectionBlue,
            topLeft = Offset(leftPx, 0f),
            size = Size(bitWidthPx, size.height),
        )
    }
}

/**
 * Exact 1:1 port of Apple `statusToastLabel` (`CameraViewController.swift:253-266`):
 * Crimson 88%-alpha pill (`cornerRadius = 14dp`, `minHeight = 32dp`), white footnote text,
 * max 2 lines, centered, fade in `200ms` / fade out `250ms`, non-interactive.
 */
@Composable
private fun CameraStatusToast(
    toast: CameraStatusToastState?,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = toast != null,
        enter = fadeIn(animationSpec = tween(durationMillis = 200)),
        exit = fadeOut(animationSpec = tween(durationMillis = 250)),
        modifier = modifier,
    ) {
        val message = toast?.message.orEmpty()
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = FlashpaperColors.RecordCrimson.copy(alpha = 0.88f),
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = message,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Helpers
// -----------------------------------------------------------------------------

@Composable
private fun rememberSystemReduceMotion(context: Context): Boolean = remember(context) {
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) <= 0f
    }.getOrDefault(false)
}

/**
 * Width in dp of the Camera preview, used as the editor reference width by BOTH the live
 * [DrawingCanvasView] and the photo/video/flight watermark export. Sharing one value keeps exported
 * stroke and caption sizes proportional to what was shown in the preview.
 */
internal fun cameraEditorReferenceWidthDp(previewWidthPx: Float, density: Float): Float {
    if (!previewWidthPx.isFinite() || previewWidthPx <= 0f || !density.isFinite() || density <= 0f) {
        return DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    return previewWidthPx / density
}

/**
 * Preview geometry shared by the live editor canvas and every Camera export path. Before the
 * preview is measured the export falls back to a 1080x1920 image, and the reference width falls
 * back to [DEFAULT_DRAWING_REFERENCE_WIDTH_DP] for BOTH the preview and the export, so stroke
 * thickness relative to the image still matches.
 */
internal data class CameraEditorGeometry(
    val previewWidthPx: Int,
    val previewHeightPx: Int,
    val referenceWidthDp: Float,
)

internal fun cameraEditorGeometry(previewRect: FlightRect, density: Float): CameraEditorGeometry =
    CameraEditorGeometry(
        previewWidthPx = previewRect.width.positiveRoundedPxOr(FALLBACK_PREVIEW_WIDTH_PX),
        previewHeightPx = previewRect.height.positiveRoundedPxOr(FALLBACK_PREVIEW_HEIGHT_PX),
        referenceWidthDp = cameraEditorReferenceWidthDp(previewWidthPx = previewRect.width, density = density),
    )

private const val FALLBACK_PREVIEW_WIDTH_PX = 1080
private const val FALLBACK_PREVIEW_HEIGHT_PX = 1920

private fun Float.positiveRoundedPxOr(fallback: Int): Int =
    if (isFinite()) roundToInt().takeIf { it > 0 } ?: fallback else fallback

private fun openApplicationDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openDefaultMusicProvider(
    context: Context,
    provider: MusicProviderType,
    trackUrl: String?,
) {
    when (provider) {
        MusicProviderType.SPOTIFY -> {
            SpotifyAuthAndApiClient.openTrackInSpotify(
                context = context,
                trackId = SpotifyTrackId.fromLink(trackUrl),
            )
        }
        MusicProviderType.YOUTUBE_MUSIC, MusicProviderType.AUTOMATIC -> {
            YouTubeMusicController.openInYouTubeMusic(
                context = context,
                canonicalUrl = trackUrl ?: "https://music.youtube.com/",
            )
        }
    }
}
