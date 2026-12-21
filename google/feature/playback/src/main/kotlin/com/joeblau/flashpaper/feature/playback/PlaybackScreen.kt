package com.joeblau.flashpaper.feature.playback

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.EmptyDataView
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.fx.FlashpaperCardDissolveContainer
import com.joeblau.flashpaper.core.fx.rememberFlashpaperCardDissolveState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.music.CurrentSongBanner
import com.joeblau.flashpaper.core.music.SongBannerPlacement
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.File

/**
 * Dual-mode Flashpaper Playback screen (Inbox ephemeral 3D card stack + Saved Taps Gallery pager).
 *
 * - **Inbox Mode**: Renders full-bleed [PlaybackCardStack] (`66%` media + `34%` Google Maps /
 *   privacy mosaic), preloads the next card behind the moving front card, immediately consumes
 *   taps on swipe/dismiss, and plays the silent `0.52s` [FlashpaperCardDissolveContainer] burn
 *   transition when returning to Camera via Back.
 * - **Gallery Mode**: Renders bidirectional [VerticalPager] over Saved Taps with full-bleed media,
 *   tap-to-pause video playback, expandable bottom map peek for shared-location taps, MediaStore
 *   export, and Saved Tap removal confirmation without ever consuming taps on view.
 */
private val PlaybackTopBarTitleStyle = TextStyle(
    color = Color.White,
    fontSize = 17.sp,
    fontWeight = FontWeight.SemiBold,
    textAlign = TextAlign.Center,
    shadow = Shadow(
        color = Color.Black.copy(alpha = 0.65f),
        offset = Offset(0f, 1.5f),
        blurRadius = 6f,
    ),
)

@Composable
fun PlaybackScreen(
    viewModel: PlaybackViewModel,
    onReturnToCamera: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    isOnline: Boolean = true,
    onCloseGallery: () -> Unit = onReturnToCamera,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(enabled = !uiState.shouldExitSession) { viewModel.onBackPressed() }
    // Pre-warms textures/Fire.png immediately on session creation (exact Apple parity).
    val dissolveState = rememberFlashpaperCardDissolveState()
    val cardStackController = rememberPlaybackCardStackController()

    // Reuse a single session-scoped ExoPlayer across video card transitions so swiping between
    // Inbox or Gallery video taps never destroys/recreates MediaCodec synchronously on Main.
    val hasVideoInSession = uiState.activeCard?.mediaType == CaptureMediaType.VIDEO ||
        uiState.previewCard?.mediaType == CaptureMediaType.VIDEO ||
        uiState.galleryCards.any { it.mediaType == CaptureMediaType.VIDEO }
    var needsSessionPlayer by remember { mutableStateOf(false) }
    if (hasVideoInSession && !needsSessionPlayer) {
        needsSessionPlayer = true
    }
    val sessionExoPlayer: ExoPlayer? = remember(needsSessionPlayer, context) {
        if (needsSessionPlayer) createFlashpaperExoPlayer(context) else null
    }
    DisposableEffect(sessionExoPlayer) {
        onDispose {
            sessionExoPlayer?.let { player ->
                player.playWhenReady = false
                player.stop()
                player.clearMediaItems()
                player.release()
            }
        }
    }

    LaunchedEffect(uiState.isReturningToCamera) {
        if (uiState.isReturningToCamera) {
            cardStackController.prepareForDismissal()
        }
    }

    LaunchedEffect(uiState.shouldExitSession) {
        if (uiState.shouldExitSession) {
            when (uiState.source) {
                PlaybackSource.INBOX -> onReturnToCamera()
                PlaybackSource.GALLERY -> onCloseGallery()
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                if (uiState.isReturningToCamera) Color.Transparent else FlashpaperColors.BackgroundDark,
            ),
    ) {
        FlashpaperCardDissolveContainer(
            state = dissolveState,
            isDissolving = uiState.isReturningToCamera,
            onDissolveFinished = { viewModel.onDissolveCompleted() },
            modifier = Modifier.fillMaxSize(),
        ) {
            when (uiState.source) {
                PlaybackSource.INBOX -> InboxPlaybackContent(
                    uiState = uiState,
                    cardStackController = cardStackController,
                    viewModel = viewModel,
                    haptics = haptics,
                    isOnline = isOnline,
                    sharedExoPlayer = sessionExoPlayer,
                )

                PlaybackSource.GALLERY -> GalleryPlaybackContent(
                    uiState = uiState,
                    viewModel = viewModel,
                    haptics = haptics,
                    isOnline = isOnline,
                    sharedExoPlayer = sessionExoPlayer,
                )
            }
        }

        // Modal confirmation & error alerts
        val alert = uiState.pendingAlert
        if (alert != null) {
            PlaybackAlertDialog(
                alert = alert,
                onConfirmRemove = { viewModel.onConfirmRemoveFromGallery() },
                onDismiss = { viewModel.onDismissAlert() },
            )
        }
    }
}

@Composable
private fun InboxPlaybackContent(
    uiState: PlaybackUiState,
    cardStackController: PlaybackCardStackController,
    viewModel: PlaybackViewModel,
    haptics: HapticsEngine?,
    isOnline: Boolean,
    sharedExoPlayer: ExoPlayer?,
) {
    val activeCard = uiState.activeCard
    if (activeCard == null && uiState.isLoading) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(FlashpaperColors.BackgroundDark),
        )
        return
    }
    if (activeCard == null) {
        EmptyDataView(
            icon = Icons.Rounded.PhotoLibrary,
            title = "All Caught Up",
            subtitle = "No new taps right now.",
            actionLabel = "Back to Camera",
            onAction = { viewModel.onBackPressed() },
            modifier = Modifier.background(FlashpaperColors.BackgroundDark),
        )
        return
    }

    val previewCard = uiState.previewCard
    val previewMapControls = remember(uiState.mapControls) {
        uiState.mapControls.resetForNextCard()
    }
    PlaybackCardStack(
        cardKey = activeCard.id,
        hasPreview = previewCard != null,
        onAdvance = { viewModel.onCardSwipedAway() },
        controller = cardStackController,
        haptics = haptics,
        gesturesEnabled = !uiState.isReturningToCamera,
        previewContent = {
            if (previewCard != null) {
                PlaybackCardSurface(
                    card = previewCard,
                    source = PlaybackSource.INBOX,
                    isActive = false,
                    isVideoPaused = true,
                    weather = null,
                    viewerLatitude = uiState.viewerLatitude,
                    viewerLongitude = uiState.viewerLongitude,
                    isHearted = false,
                    exportStatus = ExportStatus.IDLE,
                    mapControls = previewMapControls,
                    isMapVisible = uiState.isMapVisible,
                    isOnline = isOnline,
                    haptics = null,
                    sharedExoPlayer = sharedExoPlayer,
                    onBack = {},
                    onExport = {},
                    onToggleHeart = {},
                    onToggleVideoPaused = {},
                    onToggleMapVisibility = {},
                    onToggleMapSatellite = {},
                    onToggleMap3d = {},
                    onUpdateMapTilt = {},
                    onToggleMapFraming = {},
                    onMapZoomIn = {},
                    onMapZoomOut = {},
                    onMapCameraObserved = { _, _ -> },
                )
            }
        },
        frontContent = {
            PlaybackCardSurface(
                card = activeCard,
                source = PlaybackSource.INBOX,
                isActive = true,
                isVideoPaused = uiState.isVideoPaused,
                weather = uiState.activeWeather,
                viewerLatitude = uiState.viewerLatitude,
                viewerLongitude = uiState.viewerLongitude,
                isHearted = uiState.isHearted,
                exportStatus = uiState.exportStatus,
                mapControls = uiState.mapControls,
                isMapVisible = uiState.isMapVisible,
                isOnline = isOnline,
                haptics = haptics,
                sharedExoPlayer = sharedExoPlayer,
                onBack = { viewModel.onBackPressed() },
                onNext = cardStackController::advance,
                onExport = { viewModel.onExportTap() },
                onToggleHeart = { viewModel.onToggleHeart() },
                onToggleVideoPaused = { viewModel.onToggleVideoPaused() },
                onToggleMapVisibility = { viewModel.onToggleMapVisibility() },
                onToggleMapSatellite = { viewModel.onToggleMapSatellite() },
                onToggleMap3d = { viewModel.onToggleMap3d() },
                onUpdateMapTilt = { viewModel.onUpdateMapTilt(it) },
                onToggleMapFraming = { viewModel.onToggleMapFraming() },
                onMapZoomIn = { viewModel.onMapZoomIn() },
                onMapZoomOut = { viewModel.onMapZoomOut() },
                onMapCameraObserved = { z, p -> viewModel.onMapCameraObserved(z, p) },
            )
        },
    )
}

@Composable
private fun GalleryPlaybackContent(
    uiState: PlaybackUiState,
    viewModel: PlaybackViewModel,
    haptics: HapticsEngine?,
    isOnline: Boolean,
    sharedExoPlayer: ExoPlayer?,
) {
    if (uiState.isLoading) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(FlashpaperColors.BackgroundDark),
        )
        return
    }
    val cards = uiState.galleryCards
    if (cards.isEmpty()) {
        EmptyDataView(
            icon = Icons.Rounded.PhotoLibrary,
            title = "No Saved Taps",
            subtitle = "Heart a tap while viewing to keep a copy here.",
            actionLabel = "Back to Saved Taps",
            onAction = { viewModel.onBackPressed() },
            modifier = Modifier.background(FlashpaperColors.BackgroundDark),
        )
        return
    }

    val pagerState = rememberPagerState(
        initialPage = uiState.galleryIndex.coerceIn(0, cards.lastIndex),
        pageCount = { cards.size },
    )

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }
            .distinctUntilChanged()
            .collect { page -> viewModel.onGalleryPageChanged(page) }
    }

    VerticalPager(
        state = pagerState,
        key = { page -> cards[page].id },
        modifier = Modifier.fillMaxSize(),
    ) { page ->
        val card = cards[page]
        val isCurrent = page == pagerState.currentPage
        PlaybackCardSurface(
            card = card,
            source = PlaybackSource.GALLERY,
            isActive = isCurrent,
            isVideoPaused = if (isCurrent) uiState.isVideoPaused else true,
            weather = if (isCurrent) uiState.activeWeather else null,
            viewerLatitude = uiState.viewerLatitude,
            viewerLongitude = uiState.viewerLongitude,
            isHearted = if (isCurrent) uiState.isHearted else true,
            exportStatus = if (isCurrent) uiState.exportStatus else ExportStatus.IDLE,
            mapControls = uiState.mapControls,
            isMapVisible = if (isCurrent) uiState.isMapVisible else false,
            isOnline = isOnline,
            haptics = haptics,
            sharedExoPlayer = sharedExoPlayer,
            onBack = { viewModel.onBackPressed() },
            onExport = { viewModel.onExportTap() },
            onToggleHeart = { viewModel.onToggleHeart() },
            onToggleVideoPaused = { viewModel.onToggleVideoPaused() },
            onToggleMapVisibility = { viewModel.onToggleMapVisibility() },
            onToggleMapSatellite = { viewModel.onToggleMapSatellite() },
            onToggleMap3d = { viewModel.onToggleMap3d() },
            onUpdateMapTilt = { viewModel.onUpdateMapTilt(it) },
            onToggleMapFraming = { viewModel.onToggleMapFraming() },
            onMapZoomIn = { viewModel.onMapZoomIn() },
            onMapZoomOut = { viewModel.onMapZoomOut() },
            onMapCameraObserved = { z, p -> viewModel.onMapCameraObserved(z, p) },
        )
    }
}

/**
 * Single playback card hosting media (`66%` Inbox / `100%` Gallery), map/mosaic surface,
 * top bar (Back, floating Sender · Group label, Next or Map), media action row
 * (Export, CurrentSongBanner, Heart), and bottom ContextualGlassFooter.
 *
 * All controls live ON the card so they tilt, rotate, and fly atomically with the card in 3D.
 */
@Composable
private fun PlaybackCardSurface(
    card: PlaybackCardItem,
    source: PlaybackSource,
    isActive: Boolean,
    isVideoPaused: Boolean,
    weather: FlashWeather?,
    viewerLatitude: Double?,
    viewerLongitude: Double?,
    isHearted: Boolean,
    exportStatus: ExportStatus,
    mapControls: PlaybackMapControlState,
    isMapVisible: Boolean,
    isOnline: Boolean,
    haptics: HapticsEngine?,
    sharedExoPlayer: ExoPlayer?,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onToggleHeart: () -> Unit,
    onToggleVideoPaused: () -> Unit,
    onToggleMapVisibility: () -> Unit,
    onToggleMapSatellite: () -> Unit,
    onToggleMap3d: () -> Unit,
    onUpdateMapTilt: (Float) -> Unit,
    onToggleMapFraming: () -> Unit,
    onMapZoomIn: () -> Unit,
    onMapZoomOut: () -> Unit,
    onMapCameraObserved: (Float, Float) -> Unit,
    onNext: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark),
    ) {
        if (source == PlaybackSource.INBOX) {
            // Exact Apple 66% media / 34% map or privacy mosaic vertical split
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.66f),
                ) {
                    MediaViewport(
                        card = card,
                        isActive = isActive,
                        isVideoPaused = isVideoPaused,
                        sharedExoPlayer = sharedExoPlayer,
                        onToggleVideoPaused = onToggleVideoPaused,
                    )

                    // Action row pinned 16dp above bottom of media viewport (exact Apple layout)
                    PlaybackMediaActionRow(
                        card = card,
                        isHearted = isHearted,
                        exportStatus = exportStatus,
                        haptics = haptics,
                        onExport = onExport,
                        onToggleHeart = onToggleHeart,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.34f),
                ) {
                    PlaybackMapSurface(
                        senderLatitude = card.metadata.latitude,
                        senderLongitude = card.metadata.longitude,
                        senderName = card.metadata.senderName,
                        senderAvatarUrl = card.senderAvatarUrl,
                        senderAvatarCacheKey = card.senderAvatarCacheKey,
                        senderAvatarData = card.metadata.avatarData,
                        viewerLatitude = viewerLatitude,
                        viewerLongitude = viewerLongitude,
                        controlState = mapControls,
                        isOnline = isOnline,
                        showControls = isMapVisible,
                        onToggleSatellite = onToggleMapSatellite,
                        onToggle3d = onToggleMap3d,
                        onUpdateTilt = onUpdateMapTilt,
                        onToggleFraming = onToggleMapFraming,
                        onZoomIn = onMapZoomIn,
                        onZoomOut = onMapZoomOut,
                        onCameraObserved = onMapCameraObserved,
                        haptics = haptics,
                    )
                }
            }
        } else {
            // Gallery mode: full-bleed 100% media, splitting 66%/34% when user toggles map peek open
            val showGalleryMap = card.hasSharedLocation && isMapVisible
            if (showGalleryMap) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.66f),
                    ) {
                        MediaViewport(
                            card = card,
                            isActive = isActive,
                            isVideoPaused = isVideoPaused,
                            sharedExoPlayer = sharedExoPlayer,
                            onToggleVideoPaused = onToggleVideoPaused,
                        )
                        PlaybackMediaActionRow(
                            card = card,
                            isHearted = isHearted,
                            exportStatus = exportStatus,
                            haptics = haptics,
                            onExport = onExport,
                            onToggleHeart = onToggleHeart,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.34f),
                    ) {
                        PlaybackMapSurface(
                            senderLatitude = card.metadata.latitude,
                            senderLongitude = card.metadata.longitude,
                            senderName = card.metadata.senderName,
                            senderAvatarUrl = card.senderAvatarUrl,
                            senderAvatarCacheKey = card.senderAvatarCacheKey,
                            senderAvatarData = card.metadata.avatarData,
                            viewerLatitude = viewerLatitude,
                            viewerLongitude = viewerLongitude,
                            controlState = mapControls,
                            isOnline = isOnline,
                            showControls = true,
                            onToggleSatellite = onToggleMapSatellite,
                            onToggle3d = onToggleMap3d,
                            onUpdateTilt = onUpdateMapTilt,
                            onToggleFraming = onToggleMapFraming,
                            onZoomIn = onMapZoomIn,
                            onZoomOut = onMapZoomOut,
                            onCameraObserved = onMapCameraObserved,
                            haptics = haptics,
                        )
                    }
                }
            } else {
                MediaViewport(
                    card = card,
                    isActive = isActive,
                    isVideoPaused = isVideoPaused,
                    sharedExoPlayer = sharedExoPlayer,
                    onToggleVideoPaused = onToggleVideoPaused,
                    modifier = Modifier.fillMaxSize(),
                )

                // Action row pinned 16dp above bottom glass footer (exact Apple Gallery layout)
                PlaybackMediaActionRow(
                    card = card,
                    isHearted = isHearted,
                    exportStatus = exportStatus,
                    haptics = haptics,
                    onExport = onExport,
                    onToggleHeart = onToggleHeart,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(start = 20.dp, end = 20.dp, bottom = 72.dp),
                )
            }
        }

        PlaybackTopBar(
            source = source,
            headerTitle = card.headerTitle,
            hasSharedLocation = card.hasSharedLocation,
            isMapVisible = isMapVisible,
            haptics = haptics,
            onBack = onBack,
            onNext = onNext,
            onToggleMapVisibility = onToggleMapVisibility,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 4.dp, start = 20.dp, end = 20.dp),
        )

        // Bottom Contextual Glass Footer aligned with Save & Heart edges (20dp inset, 8dp above nav bar)
        ContextualGlassFooter(
            metadata = card.metadata,
            weather = weather,
            viewerLatitude = viewerLatitude,
            viewerLongitude = viewerLongitude,
            haptics = haptics,
            onToggleMap = if (card.hasSharedLocation) onToggleMapVisibility else null,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
        )
    }
}

@Composable
private fun MediaViewport(
    card: PlaybackCardItem,
    isActive: Boolean,
    isVideoPaused: Boolean,
    sharedExoPlayer: ExoPlayer?,
    onToggleVideoPaused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isVideo = card.mediaType == CaptureMediaType.VIDEO
    val latestOnToggleVideoPaused by rememberUpdatedState(onToggleVideoPaused)
    val photoFile = remember(card.filePath) { File(card.filePath) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .then(
                if (isVideo && isActive) {
                    Modifier
                        .pointerInput(card.id) {
                            // Non-blocking tap detector: leaves pointer-down unconsumed so
                            // PlaybackCardStack drags on video cards are never intercepted.
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downPos = down.position
                                val slop = viewConfiguration.touchSlop
                                var movedTooFar = false
                                var consumedByOther = false

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (change.isConsumed) {
                                        consumedByOther = true
                                        break
                                    }
                                    if ((change.position - downPos).getDistance() > slop) {
                                        movedTooFar = true
                                    }
                                    if (!change.pressed) {
                                        if (!movedTooFar && !consumedByOther) {
                                            change.consume()
                                            latestOnToggleVideoPaused()
                                        }
                                        break
                                    }
                                }
                            }
                        }
                        .semantics {
                            contentDescription = if (isVideoPaused) "Play video" else "Pause video"
                        }
                } else {
                    Modifier
                },
            ),
    ) {
        when (card.mediaType) {
            CaptureMediaType.PHOTO -> {
                AsyncImage(
                    model = photoFile,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            CaptureMediaType.VIDEO -> {
                PlayerLooperView(
                    filePath = card.filePath,
                    isActive = isActive,
                    isPaused = isVideoPaused,
                    sharedExoPlayer = sharedExoPlayer,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Translucent centered Play icon shown only while video is manually paused (exact Apple 58pt parity)
        if (isVideo && isActive && isVideoPaused) {
            Icon(
                imageVector = Icons.Rounded.PlayCircle,
                contentDescription = "Play video",
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(58.dp),
            )
        }
    }
}

@Composable
private fun PlaybackTopBar(
    source: PlaybackSource,
    headerTitle: String,
    hasSharedLocation: Boolean,
    isMapVisible: Boolean,
    haptics: HapticsEngine?,
    onBack: () -> Unit,
    onNext: (() -> Unit)?,
    onToggleMapVisibility: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val backIcon = if (source == PlaybackSource.INBOX) Icons.Rounded.ChevronLeft else Icons.Rounded.Close
    val backLabel = if (source == PlaybackSource.INBOX) "Back to camera" else "Back to Saved Taps"

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlaybackGlassCircleButton(
            icon = backIcon,
            contentDescription = backLabel,
            onClick = onBack,
        )

        Spacer(Modifier.width(12.dp))

        Text(
            text = headerTitle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = PlaybackTopBarTitleStyle,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )

        Spacer(Modifier.width(12.dp))

        if (source == PlaybackSource.INBOX) {
            PlaybackGlassCircleButton(
                icon = Icons.Rounded.ChevronRight,
                contentDescription = "Next tap",
                enabled = onNext != null,
                onClick = { onNext?.invoke() },
            )
        } else if (hasSharedLocation) {
            PlaybackGlassCircleButton(
                icon = Icons.Rounded.Map,
                contentDescription = if (isMapVisible) "Hide map overlay" else "Show map overlay",
                iconTint = if (isMapVisible) FlashpaperColors.SensorLocationMint else Color.White,
                onClick = {
                    haptics?.play(HapticCue.SELECTION)
                    onToggleMapVisibility()
                },
            )
        } else {
            // Balance the back button and keep the sender centered.
            Spacer(Modifier.size(48.dp))
        }
    }
}

@Composable
private fun PlaybackMediaActionRow(
    card: PlaybackCardItem,
    isHearted: Boolean,
    exportStatus: ExportStatus,
    haptics: HapticsEngine?,
    onExport: () -> Unit,
    onToggleHeart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Export to Photos (MediaStore) button
        when (exportStatus) {
            ExportStatus.IDLE -> {
                PlaybackGlassCircleButton(
                    icon = Icons.Rounded.Download,
                    contentDescription = "Save to Photos",
                    onClick = onExport,
                )
            }

            ExportStatus.EXPORTING -> {
                Surface(
                    modifier = Modifier.size(48.dp),
                    shape = CircleShape,
                    color = FlashpaperColors.GlassFillDark,
                    border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            ExportStatus.SAVED -> {
                PlaybackGlassCircleButton(
                    icon = Icons.Rounded.CheckCircle,
                    contentDescription = "Saved to Photos",
                    iconTint = FlashpaperColors.ExportSuccessGreen,
                    enabled = false,
                    onClick = {},
                )
            }
        }

        // Center music banner (strictly for videos with valid canonical track metadata)
        val song = card.playbackSong
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (song != null) {
                CurrentSongBanner(
                    song = song,
                    placement = SongBannerPlacement.PLAYBACK_FLOATING,
                    haptics = haptics,
                )
            }
        }

        // Heart / Favorite (Saved Taps) button
        PlaybackGlassCircleButton(
            icon = if (isHearted) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = if (isHearted) "Remove from Saved Taps" else "Favorite",
            iconTint = if (isHearted) FlashpaperColors.SavedHeartPink else Color.White,
            onClick = onToggleHeart,
        )
    }
}

@Composable
private fun PlaybackGlassCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color = Color.White,
    enabled: Boolean = true,
) {
    Surface(
        modifier = modifier.size(48.dp),
        shape = CircleShape,
        color = FlashpaperColors.GlassFillDark,
        border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = contentDescription,
                    onClick = onClick,
                )
                .semantics {
                    this.contentDescription = contentDescription
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(21.dp),
            )
        }
    }
}

@Composable
private fun PlaybackAlertDialog(
    alert: PlaybackAlert,
    onConfirmRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = alert.title) },
        text = { Text(text = alert.message) },
        confirmButton = {
            if (alert.isRemoveConfirmation) {
                TextButton(onClick = onConfirmRemove) {
                    Text(
                        text = "Remove",
                        color = FlashpaperColors.RecordCrimson,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text(text = "OK")
                }
            }
        },
        dismissButton = if (alert.isRemoveConfirmation) {
            {
                TextButton(onClick = onDismiss) {
                    Text(text = "Cancel")
                }
            }
        } else {
            null
        },
    )
}
