package com.joeblau.flashpaper.core.music

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay5
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import kotlinx.coroutines.flow.StateFlow

private val CardBaseColor = Color(0xFF2B2B2B)
private val CardShape = RoundedCornerShape(26.dp)
private val CoverShape = RoundedCornerShape(14.dp)

private val SpotifyGradientColors = listOf(
    Color(0xBD089754),
    Color(0xA3054745),
    Color(0xC71A3059),
)

private val YouTubeMusicGradientColors = listOf(
    Color(0xA6FF0033),
    Color(0x87571263),
    Color(0xA85856D6),
)

private val SpotifyGradientBrush = Brush.linearGradient(
    colors = SpotifyGradientColors,
    start = Offset.Zero,
    end = Offset.Infinite,
)

private val YouTubeMusicGradientBrush = Brush.linearGradient(
    colors = YouTubeMusicGradientColors,
    start = Offset.Zero,
    end = Offset.Infinite,
)

/**
 * Crisp brand badge rendered at any DPI for Automatic, YouTube Music, and Spotify.
 */
@Composable
fun ProviderBadgeIcon(
    provider: MusicProviderType,
    size: Dp = 30.dp,
    cornerRadius: Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(cornerRadius)
    when (provider) {
        MusicProviderType.SPOTIFY -> {
            Box(
                modifier = modifier
                    .size(size)
                    .clip(shape)
                    .background(FlashpaperColors.SpotifyGreen),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize().padding(size * 0.16f)) {
                    val w = this.size.width
                    val h = this.size.height
                    val strokeWidths = listOf(h * 0.13f, h * 0.115f, h * 0.10f)
                    val yOffsets = listOf(h * 0.28f, h * 0.54f, h * 0.78f)
                    val xInsets = listOf(w * 0.08f, w * 0.14f, w * 0.20f)
                    for (i in 0..2) {
                        val path = Path().apply {
                            moveTo(xInsets[i], yOffsets[i])
                            quadraticTo(
                                w * 0.50f,
                                yOffsets[i] - h * 0.16f,
                                w - xInsets[i],
                                yOffsets[i] + h * 0.06f,
                            )
                        }
                        drawPath(
                            path = path,
                            color = Color.Black,
                            style = Stroke(width = strokeWidths[i], cap = StrokeCap.Round),
                        )
                    }
                }
            }
        }

        MusicProviderType.YOUTUBE_MUSIC -> {
            Box(
                modifier = modifier
                    .size(size)
                    .clip(shape)
                    .background(FlashpaperColors.YouTubeMusicRed),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize().padding(size * 0.14f)) {
                    val center = Offset(this.size.width / 2f, this.size.height / 2f)
                    val outerRadius = this.size.minDimension / 2f
                    drawCircle(
                        color = Color.White,
                        radius = outerRadius * 0.78f,
                        center = center,
                        style = Stroke(width = outerRadius * 0.14f),
                    )
                    val triRadius = outerRadius * 0.36f
                    val playPath = Path().apply {
                        moveTo(center.x - triRadius * 0.45f, center.y - triRadius * 0.75f)
                        lineTo(center.x + triRadius * 0.95f, center.y)
                        lineTo(center.x - triRadius * 0.45f, center.y + triRadius * 0.75f)
                        close()
                    }
                    drawPath(path = playPath, color = Color.White)
                }
            }
        }

        MusicProviderType.AUTOMATIC -> {
            Box(
                modifier = modifier
                    .size(size)
                    .clip(shape)
                    .background(Color.White.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(size * 0.65f),
                )
            }
        }
    }
}

/**
 * Docked camera input panel container mirroring Apple's `CameraInputPanel` + `MusicCardPanel`.
 * Top corner radius 34dp, centered `MusicSyncCard` (max 448dp x 278dp).
 */
@Composable
fun MusicCardPanel(
    uiState: MusicPanelUiState,
    onToggleSync: (Boolean) -> Unit,
    onTogglePlayPause: () -> Unit,
    onRewindFiveSeconds: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onPasteSongLink: (String) -> Unit,
    onUseNowPlaying: () -> Unit,
    onConnectSpotify: () -> Unit,
    onOpenProviderApp: () -> Unit,
    onRequestNotificationAccess: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
    playbackPositionMsFlow: StateFlow<Long>? = uiState.playbackPositionFlow,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp),
        color = FlashpaperColors.SurfaceDark,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            MusicSyncCard(
                uiState = uiState,
                onToggleSync = onToggleSync,
                onTogglePlayPause = onTogglePlayPause,
                onRewindFiveSeconds = onRewindFiveSeconds,
                onSeekTo = onSeekTo,
                onPasteSongLink = onPasteSongLink,
                onUseNowPlaying = onUseNowPlaying,
                onConnectSpotify = onConnectSpotify,
                onOpenProviderApp = onOpenProviderApp,
                onRequestNotificationAccess = onRequestNotificationAccess,
                haptics = haptics,
                playbackPositionMsFlow = playbackPositionMsFlow,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 448.dp)
                    .heightIn(min = 248.dp, max = 278.dp),
            )
        }
    }
}

/**
 * Shared Music Sync Card UI mirroring Apple's `MusicSyncCard` / `MusicPlaybackView` / `SpotifyMusicView`.
 * Features frosted artwork backdrop, provider diagonal gradient, 220ms sync dimming (respecting
 * Reduce Motion), 5-second rewind, interactive timeline scrubber, and explicit-only clipboard paste.
 */
@Composable
fun MusicSyncCard(
    uiState: MusicPanelUiState,
    onToggleSync: (Boolean) -> Unit,
    onTogglePlayPause: () -> Unit,
    onRewindFiveSeconds: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onPasteSongLink: (String) -> Unit,
    onUseNowPlaying: () -> Unit,
    onConnectSpotify: () -> Unit,
    onOpenProviderApp: () -> Unit,
    onRequestNotificationAccess: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
    playbackPositionMsFlow: StateFlow<Long>? = uiState.playbackPositionFlow,
    onChooseAudioFile: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val playback = uiState.playbackState
    val provider = playback.activeProvider
    val isSpotify = provider == MusicProviderType.SPOTIFY
    val track = playback.track
    val syncEnabled = playback.syncEnabled
    val canToggleSync = if (isSpotify) track != null else true

    val reduceMotion = rememberReduceMotionEnabled(context)
    val animSpec = remember(reduceMotion) {
        if (reduceMotion) snap<Float>() else tween<Float>(durationMillis = 220)
    }

    val tintAlpha by animateFloatAsState(
        targetValue = if (syncEnabled) 1.0f else 0.32f,
        animationSpec = animSpec,
        label = "musicSyncTintAlpha",
    )
    val backdropAlpha by animateFloatAsState(
        targetValue = if (syncEnabled) 1.0f else 0.35f,
        animationSpec = animSpec,
        label = "musicSyncBackdropAlpha",
    )
    val timelineAlpha by animateFloatAsState(
        targetValue = if (syncEnabled) 1.0f else 0.65f,
        animationSpec = animSpec,
        label = "musicSyncTimelineAlpha",
    )

    var optionsMenuExpanded by remember { mutableStateOf(false) }

    val durationMs = playback.durationMs
    val hasTimeline = durationMs in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS
    val gradientBrush = if (isSpotify) SpotifyGradientBrush else YouTubeMusicGradientBrush
    val artworkBitmap = uiState.artworkBitmap
    val artworkImageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }
    val artworkUrl = track?.artworkUrl

    Box(
        modifier = modifier
            .clip(CardShape)
            .background(CardBaseColor)
            .clickable(
                enabled = canToggleSync,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
            ) {
                onToggleSync(!syncEnabled)
            },
    ) {
        // Layer 1: Blurred artwork backdrop
        if (artworkImageBitmap != null || !artworkUrl.isNullOrBlank()) {
            val blurModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Modifier
                    .fillMaxSize()
                    .alpha(backdropAlpha)
                    .blur(22.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .alpha(backdropAlpha * 0.45f)
            }
            if (artworkImageBitmap != null) {
                Image(
                    bitmap = artworkImageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = blurModifier,
                )
            } else if (!artworkUrl.isNullOrBlank()) {
                AsyncImage(
                    model = artworkUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = blurModifier,
                )
            }
        }

        // Layer 2: Frosted dark material scrim + diagonal provider gradient tint
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.28f)),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(tintAlpha)
                .background(gradientBrush),
        )

        // Foreground layout: Header, Song Row, Bottom Timeline / Action
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProviderBadgeIcon(provider = provider, size = 30.dp, cornerRadius = 7.dp)
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Music Sync",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (track != null || (isSpotify && playback.spotifyConnected)) {
                        Text(
                            text = when {
                                track == null -> "Connected"
                                isSpotify && playback.spotifyConnected -> "Connected · Link only"
                                track.externalUrl.isNullOrBlank() -> "Song details only"
                                else -> "Song link only"
                            },
                            color = Color.White.copy(alpha = 0.90f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            modifier = Modifier.semantics {
                                if (isSpotify && playback.spotifyConnected) contentDescription = "Spotify connected"
                            },
                        )
                    }
                }

                Box {
                    IconButton(
                        onClick = { optionsMenuExpanded = true },
                        modifier = Modifier
                            .size(44.dp)
                            .semantics {
                                contentDescription = if (isSpotify) "Spotify options" else "Music options"
                            },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreHoriz,
                            contentDescription = null,
                            tint = Color.White,
                        )
                    }

                    DropdownMenu(
                        expanded = optionsMenuExpanded,
                        onDismissRequest = { optionsMenuExpanded = false },
                    ) {
                        if (onChooseAudioFile != null) {
                            DropdownMenuItem(
                                text = { Text("Add Audio File") },
                                leadingIcon = { Icon(Icons.Rounded.MusicNote, contentDescription = null) },
                                onClick = {
                                    optionsMenuExpanded = false
                                    onChooseAudioFile()
                                },
                            )
                        }
                        if (uiState.isPinnedLink || (isSpotify && playback.spotifyConnected) ||
                            (!isSpotify && uiState.hasActiveLiveSession)
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(if (uiState.isPinnedLink) "Use Now Playing" else "Refresh Now Playing")
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (uiState.isPinnedLink) {
                                            Icons.Rounded.GraphicEq
                                        } else {
                                            Icons.Rounded.Refresh
                                        },
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    optionsMenuExpanded = false
                                    onUseNowPlaying()
                                },
                            )
                        }
                        // Read clipboard ONLY when the user explicitly selects Paste Song Link.
                        DropdownMenuItem(
                            text = { Text("Paste Song Link") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                optionsMenuExpanded = false
                                val clipboardText = readClipboardTextExplicitly(context)
                                onPasteSongLink(clipboardText.orEmpty())
                            },
                        )
                        if (isSpotify && !playback.spotifyConnected && uiState.isSpotifyConfigured) {
                            DropdownMenuItem(
                                text = { Text("Connect Spotify") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.NorthEast,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    optionsMenuExpanded = false
                                    onConnectSpotify()
                                },
                            )
                        }
                        if (!isSpotify && uiState.needsNotificationAccess && onRequestNotificationAccess != null) {
                            DropdownMenuItem(
                                text = { Text("Enable Music Access") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.NorthEast,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    optionsMenuExpanded = false
                                    onRequestNotificationAccess()
                                },
                            )
                        }
                    }
                }

                Switch(
                    checked = syncEnabled,
                    onCheckedChange = { onToggleSync(it) },
                    enabled = canToggleSync,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = if (isSpotify) {
                            FlashpaperColors.SpotifyGreen
                        } else {
                            FlashpaperColors.ExportSuccessGreen
                        },
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                    modifier = Modifier.semantics {
                        contentDescription = "Music Sync"
                    },
                )
            }

            // Middle Song Row: Cover Art + Title/Artist + Transport
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .clip(CoverShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(0.5.dp, Color.White.copy(alpha = 0.20f), CoverShape)
                        .clickable {
                            haptics?.play(HapticCue.TAP)
                            onOpenProviderApp()
                        }
                        .semantics {
                            contentDescription = if (isSpotify) "Open in Spotify" else "Open in YouTube Music"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (artworkImageBitmap != null) {
                        Image(
                            bitmap = artworkImageBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (!artworkUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = artworkUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(38.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val showConnectPrompt = isSpotify && !playback.spotifyConnected && uiState.isSpotifyConfigured
                    val displayTitle = when {
                        track != null -> track.title
                        uiState.isCheckingPlayback -> "Checking Spotify…"
                        showConnectPrompt -> "Now Playing"
                        else -> "Not Playing"
                    }
                    val displaySubtitle = when {
                        track != null -> track.displaySubtitle.takeIf { it.isNotBlank() }
                        uiState.errorMessage != null -> uiState.errorMessage
                        showConnectPrompt -> "Connect to see and control your current song."
                        isSpotify -> "Start a song in Spotify to see it here."
                        uiState.needsNotificationAccess -> "Enable Music Access or paste a song link."
                        else -> "Start a song in YouTube Music to sync"
                    }

                    Column(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier.semantics(mergeDescendants = true) {
                            contentDescription = listOfNotNull(displayTitle, displaySubtitle)
                                .joinToString(", ")
                        },
                    ) {
                        Text(
                            text = displayTitle,
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (displaySubtitle != null) {
                            Text(
                                text = displaySubtitle,
                                color = Color.White.copy(alpha = 0.85f),
                                fontSize = 14.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (track != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GlassTransportButton(
                                icon = Icons.Rounded.Replay5,
                                contentDescription = "Rewind 5 seconds",
                                enabled = playback.canSeek,
                                onClick = onRewindFiveSeconds,
                            )

                            val playLabel = when {
                                isSpotify && !uiState.hasActiveLiveSession -> "Play in Spotify"
                                playback.isPlaying -> "Pause"
                                else -> "Play"
                            }
                            GlassTransportButton(
                                icon = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = playLabel,
                                enabled = !uiState.isConnectingSpotify,
                                onClick = {
                                    if (isSpotify && !playback.spotifyConnected && !uiState.hasActiveLiveSession) {
                                        if (uiState.isSpotifyConfigured) {
                                            haptics?.play(HapticCue.TAP)
                                            onConnectSpotify()
                                        } else {
                                            haptics?.play(HapticCue.TAP)
                                            onOpenProviderApp()
                                        }
                                    } else if (uiState.isDeviceRestricted) {
                                        haptics?.play(HapticCue.TAP)
                                        onOpenProviderApp()
                                    } else {
                                        onTogglePlayPause()
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Bottom Timeline / Hint / Connect Action
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .alpha(timelineAlpha),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    track != null && uiState.errorMessage != null -> {
                        Text(
                            text = uiState.errorMessage,
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    track != null && hasTimeline -> {
                        MusicSyncTimelineBar(
                            playbackPositionMsFlow = playbackPositionMsFlow,
                            fallbackPositionMs = playback.positionMs,
                            durationMs = durationMs,
                            trackKey = track.externalUrl,
                            canSeek = playback.canSeek,
                            isSpotify = isSpotify,
                            onSeekTo = onSeekTo,
                        )
                    }

                    track != null -> {
                        Text(
                            text = "Play the song to load its timeline.",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                        )
                    }

                    isSpotify -> {
                        val buttonText = when {
                            uiState.isConnectingSpotify -> "Connecting…"
                            !playback.spotifyConnected && uiState.isSpotifyConfigured -> "Connect Spotify"
                            else -> "Open Spotify"
                        }
                        GlassActionPillButton(
                            label = buttonText,
                            enabled = !uiState.isConnectingSpotify,
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                if (!playback.spotifyConnected && uiState.isSpotifyConfigured) {
                                    onConnectSpotify()
                                } else {
                                    onOpenProviderApp()
                                }
                            },
                        )
                    }

                    uiState.needsNotificationAccess && onRequestNotificationAccess != null -> {
                        GlassActionPillButton(
                            label = "Enable Music Access",
                            enabled = true,
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                onRequestNotificationAccess()
                            },
                        )
                    }

                    else -> {
                        GlassActionPillButton(
                            label = "Open YouTube Music",
                            enabled = true,
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                onOpenProviderApp()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MusicSyncTimelineBar(
    playbackPositionMsFlow: StateFlow<Long>?,
    fallbackPositionMs: Long,
    durationMs: Long,
    trackKey: String?,
    canSeek: Boolean,
    isSpotify: Boolean,
    onSeekTo: (Long) -> Unit,
) {
    val livePositionMs by if (playbackPositionMsFlow != null) {
        playbackPositionMsFlow.collectAsState()
    } else {
        remember(fallbackPositionMs) { mutableLongStateOf(fallbackPositionMs) }
    }
    var isScrubbing by remember(trackKey) { mutableStateOf(false) }
    var scrubValueMs by remember(trackKey) {
        mutableFloatStateOf(livePositionMs.toFloat())
    }

    LaunchedEffect(livePositionMs, isScrubbing, trackKey) {
        if (!isScrubbing) {
            scrubValueMs = livePositionMs.coerceIn(0L, durationMs.coerceAtLeast(0L)).toFloat()
        }
    }

    val displayedPositionMs = if (isScrubbing) scrubValueMs.toLong() else livePositionMs
    val elapsedText = MusicTimeFormatter.formatMinuteSecond(displayedPositionMs)
    val durationText = MusicTimeFormatter.formatMinuteSecond(durationMs)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = elapsedText,
            style = TextStyle(
                color = Color.White.copy(alpha = 0.90f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
        Slider(
            value = displayedPositionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
            onValueChange = { newVal ->
                isScrubbing = true
                scrubValueMs = newVal
            },
            onValueChangeFinished = {
                isScrubbing = false
                onSeekTo(scrubValueMs.toLong())
            },
            valueRange = 0f..durationMs.toFloat(),
            enabled = canSeek,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                disabledThumbColor = Color.White.copy(alpha = 0.5f),
                disabledActiveTrackColor = Color.White.copy(alpha = 0.45f),
                disabledInactiveTrackColor = Color.White.copy(alpha = 0.18f),
            ),
            modifier = Modifier
                .weight(1f)
                .semantics {
                    contentDescription = if (isSpotify) {
                        "Spotify song position"
                    } else {
                        "Song position"
                    }
                    stateDescription = "$elapsedText of $durationText"
                },
        )
        Text(
            text = durationText,
            style = TextStyle(
                color = Color.White.copy(alpha = 0.90f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun GlassTransportButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = Color.White.copy(alpha = if (enabled) 0.22f else 0.10f),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = if (enabled) 0.30f else 0.14f)),
        modifier = Modifier
            .size(44.dp)
            .semantics { this.contentDescription = contentDescription },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White.copy(alpha = if (enabled) 1f else 0.45f),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun GlassActionPillButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(22.dp),
        color = Color.White.copy(alpha = if (enabled) 0.18f else 0.10f),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.26f)),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text = label,
                color = Color.White.copy(alpha = if (enabled) 1f else 0.6f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Rounded.NorthEast,
                contentDescription = null,
                tint = Color.White.copy(alpha = if (enabled) 0.9f else 0.5f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/**
 * Grouped Music Settings screen matching apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Models/MusicSettingsViewController.swift.
 * Section 1: Music app (Automatic with "Using <Provider>" subtitle, YouTube Music, Spotify).
 * Section 2: Spotify account (Connected status + Disconnect, or Connect Spotify / Connecting…).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicSettingsScreen(
    preference: MusicProviderType,
    resolvedProvider: MusicProviderType,
    spotifyConnected: Boolean,
    spotifyConnecting: Boolean,
    hasNotificationAccess: Boolean,
    statusMessage: String? = null,
    onSelectPreference: (MusicProviderType) -> Unit,
    onConnectSpotify: () -> Unit,
    onDisconnectSpotify: () -> Unit,
    onOpenNotificationAccessSettings: () -> Unit,
    onNavigateBack: () -> Unit,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            TopAppBar(
                title = { Text("Music", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = FlashpaperColors.BackgroundDark,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                ),
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // Section 1: Music app
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "MUSIC APP",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = FlashpaperColors.SurfaceDark,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        val providers = MusicProviderType.entries
                        providers.forEachIndexed { index, provider ->
                            val selected = provider == preference
                            val subtitle = if (provider == MusicProviderType.AUTOMATIC && selected) {
                                "Using ${MusicProviderMeta.title(resolvedProvider)}"
                            } else {
                                null
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !spotifyConnecting) {
                                        haptics?.play(HapticCue.SELECTION)
                                        onSelectPreference(provider)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ProviderBadgeIcon(
                                    provider = provider,
                                    size = 32.dp,
                                    cornerRadius = 7.dp,
                                )
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = MusicProviderMeta.title(provider),
                                        color = Color.White,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (subtitle != null) {
                                        Text(
                                            text = subtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 13.sp,
                                        )
                                    }
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = "Selected",
                                        tint = FlashpaperColors.SelectionBlue,
                                    )
                                }
                            }
                            if (index < providers.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 62.dp),
                                    color = Color.White.copy(alpha = 0.08f),
                                )
                            }
                        }
                    }
                }
                Text(
                    text = "Automatic checks YouTube Music and connected Spotify playback when you open the music panel. Choose an app to always use it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }

            // Section 2: Spotify account
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "SPOTIFY ACCOUNT",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = FlashpaperColors.SurfaceDark,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        if (spotifyConnected) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = FlashpaperColors.ExportSuccessGreen,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = "Connected",
                                    color = Color.White,
                                    fontSize = 16.sp,
                                )
                            }
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 16.dp),
                                color = Color.White.copy(alpha = 0.08f),
                            )
                        }

                        val actionText = when {
                            spotifyConnected -> "Disconnect"
                            spotifyConnecting -> "Connecting…"
                            else -> "Connect Spotify"
                        }
                        val actionColor = if (spotifyConnected) {
                            FlashpaperColors.RecordCrimson
                        } else {
                            FlashpaperColors.SelectionBlue
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !spotifyConnecting) {
                                    haptics?.play(HapticCue.SELECTION)
                                    if (spotifyConnected) {
                                        onDisconnectSpotify()
                                    } else {
                                        onConnectSpotify()
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = actionText,
                                color = actionColor.copy(alpha = if (spotifyConnecting) 0.6f else 1f),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                val accountInfo = if (spotifyConnected) {
                    "Flashpaper can read your current track and control Spotify playback. Only songs you select are shared as links."
                } else {
                    "Connect to show what’s playing and control playback. Spotify asks for permission through your browser or Spotify app."
                }
                val footerText = listOfNotNull(
                    statusMessage?.takeIf { it.isNotBlank() },
                    accountInfo,
                ).joinToString("\n\n")
                Text(
                    text = footerText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }

            // Section 3: Android YouTube Music MediaSession access
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "YOUTUBE MUSIC ACCESS",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = FlashpaperColors.SurfaceDark,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics?.play(HapticCue.SELECTION)
                                onOpenNotificationAccessSettings()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (hasNotificationAccess) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = FlashpaperColors.ExportSuccessGreen,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                        Text(
                            text = if (hasNotificationAccess) {
                                "Now Playing access enabled"
                            } else {
                                "Allow Now Playing access"
                            },
                            color = if (hasNotificationAccess) Color.White else FlashpaperColors.SelectionBlue,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Icons.Rounded.NorthEast,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = "Allows Flashpaper to read the active YouTube Music session and control play, pause, and seek. Flashpaper never reads your notifications.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun rememberReduceMotionEnabled(context: Context): Boolean = remember(context) {
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)
}

private fun readClipboardTextExplicitly(context: Context): String? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    val item = clip.getItemAt(0) ?: return null
    return item.uri?.toString()
        ?: item.text?.toString()
        ?: item.coerceToText(context)?.toString()
}
