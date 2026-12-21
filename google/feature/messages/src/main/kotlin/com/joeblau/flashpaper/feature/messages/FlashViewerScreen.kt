package com.joeblau.flashpaper.feature.messages

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GlassCircleSurface
import com.joeblau.flashpaper.core.design.GlassPillSurface
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object FlashReceivedMediaAccess {
    internal fun hasReadGrantFlag(intentFlags: Int): Boolean =
        intentFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0

    /**
     * The platform only verifies the sender's access for `Intent.data` and `Intent.clipData` when
     * `FLAG_GRANT_READ_URI_PERMISSION` is set; a URI carried only in an extra is never checked.
     * The media URI must therefore be one of those platform-checked URIs.
     */
    internal fun isPlatformGrantedUri(intent: Intent, uriString: String): Boolean {
        if (intent.data?.toString() == uriString) return true
        val clip = intent.clipData ?: return false
        for (index in 0 until clip.itemCount) {
            if (clip.getItemAt(index)?.uri?.toString() == uriString) return true
        }
        return false
    }

    /** True when [uriString] points into Flashpaper's own private Messages draft provider. */
    internal fun isPrivateDraftUri(context: Context, uriString: String): Boolean =
        Uri.parse(uriString).authority.equals(FlashMessagesFileProvider.authority(context), ignoreCase = true)

    const val READ_PROBE_TIMEOUT_MS: Long = 3_000L

    /**
     * Pure synchronous boundary checks (URI scheme/authority, read-grant flag, platform-checked
     * data/clipData presence, and private draft isolation) that never perform Binder IPC (F219).
     * Returns the validated canonical `content://` URI string if authorized, or `null` otherwise.
     */
    fun hasAuthorizedIntentGrant(
        context: Context,
        intent: Intent?,
        uriString: String?,
        trustedInternalLaunch: Boolean = false,
    ): String? {
        val allowedUri = FlashIncomingIntentRouter.allowedLocalMediaUri(uriString) ?: return null
        if (intent == null || !hasReadGrantFlag(intent.flags)) return null
        if (!isPlatformGrantedUri(intent, allowedUri)) return null
        if (!trustedInternalLaunch && isPrivateDraftUri(context, allowedUri)) return null
        return allowedUri
    }

    /**
     * Probes whether [allowedUri] is readable via `ContentResolver.openAssetFileDescriptor` off
     * the main thread with a bounded timeout so slow or stalling third-party ContentProviders
     * never freeze UI launch or trigger an ANR (F219).
     */
    suspend fun probeReadableContentUri(
        context: Context,
        allowedUri: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        timeoutMs: Long = READ_PROBE_TIMEOUT_MS,
        openProbe: (Context, Uri) -> Boolean = { ctx, uri ->
            ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
        },
    ): Boolean {
        val appContext = context.applicationContext
        val parsedUri = Uri.parse(allowedUri)
        val result = CompletableDeferred<Boolean>()
        val probeScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val job = probeScope.launch {
            val readable = runCatching { openProbe(appContext, parsedUri) }.getOrDefault(false)
            result.complete(readable)
        }
        return try {
            withTimeoutOrNull(timeoutMs) { result.await() } ?: false
        } finally {
            job.cancel()
            probeScope.cancel()
        }
    }

    /**
     * Requires the received media URI to be a strict `content://` URI that the sender granted
     * through the platform (data or clip data with the read-grant flag) and that is readable.
     * Flashpaper's own draft provider is never accepted from an external launch, because
     * Flashpaper can always read it and would otherwise expose private drafts.
     */
    fun hasAuthorizedReadAccess(
        context: Context,
        intent: Intent?,
        uriString: String?,
        trustedInternalLaunch: Boolean = false,
    ): Boolean {
        val allowedUri = hasAuthorizedIntentGrant(
            context = context,
            intent = intent,
            uriString = uriString,
            trustedInternalLaunch = trustedInternalLaunch,
        ) ?: return false
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(Uri.parse(allowedUri), "r")?.use { true } == true
        }.getOrDefault(false)
    }
}

/**
 * Validates received video URIs prior to opening [FlashViewerScreen], mirroring
 * `FlashViewer.video(at:)` in `apple/FlashpaperMessages/FlashViewer.swift`:
 * - Rejects remote and path-based URLs, unreadable content, non-playable assets, and content
 *   without a video track.
 */
object FlashVideoValidator {
    fun isAllowedLocalVideoUri(uriString: String?): Boolean =
        FlashIncomingIntentRouter.isAllowedLocalMediaUri(uriString)

    suspend fun validateLocalVideo(
        context: Context,
        uriString: String?,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isActive) return@withContext false
        val allowedUri = FlashIncomingIntentRouter.allowedLocalMediaUri(uriString)
            ?: return@withContext false

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context.applicationContext, Uri.parse(allowedUri))
            if (!isActive) return@withContext false
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            hasVideo.equals("yes", ignoreCase = true) || (width > 0 && height > 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/**
 * Full-screen forced-dark received flash viewer mirroring `apple/FlashpaperMessages/FlashViewer.swift`.
 *
 * Parity guarantees:
 * - Exclusively for received flashes (outgoing captures go straight to draft/picker).
 * - Aspect-fit photo display OR validated 10-second-capped (`Constants.MAX_VIDEO_DURATION_MS`)
 *   ExoPlayer video playback with audio enabled.
 * - Video starts PAUSED (`Play video`), toggles cleanly to `Pause video`, seeks back to `0ms`
 *   and pauses on completion, and pauses automatically on lifecycle backgrounding.
 * - Subtle expiry hint badge when `state.shouldExpire == true`.
 * - Bottom glass action bar (`44dp` height): Close (`xmark`), centered Play/Pause (video only),
 *   and prominent `"Flash back"` capsule with trailing camera icon.
 */
@Composable
fun FlashViewerScreen(
    state: FlashViewerUiState,
    onTogglePlayback: () -> Unit,
    onPause: () -> Unit,
    onPlaybackEnded: () -> Unit,
    onClose: () -> Unit,
    onFlashBack: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
    onMediaUnavailable: (() -> Unit)? = null,
) {
    val latestOnPause by rememberUpdatedState(onPause)
    val latestOnPlaybackEnded by rememberUpdatedState(onPlaybackEnded)
    val latestOnMediaUnavailable by rememberUpdatedState(onMediaUnavailable)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .safeDrawingPadding(),
    ) {
            // Exact Apple FlashViewer.layoutSubviews inset threshold: < 360dp -> 8dp, else 16dp.
            val horizontalInset = if (maxWidth < 360.dp) 8.dp else 16.dp

            Column(
                modifier = Modifier.fillMaxSize(),
            ) {
                if (state.shouldExpire) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        ExpiryHintPill()
                    }
                }

                // Media viewport occupying remaining vertical space above the 8dp gap + 44dp controls
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    when (state.mediaType) {
                        CaptureMediaType.PHOTO -> {
                            AsyncImage(
                                model = Uri.parse(state.mediaUriString),
                                contentDescription = "Received photo flash",
                                contentScale = ContentScale.Fit,
                                onError = { latestOnMediaUnavailable?.invoke() },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        CaptureMediaType.VIDEO -> {
                            CappedFlashVideoPlayer(
                                mediaUriString = state.mediaUriString,
                                isPlaying = state.isPlaying,
                                maxDurationMs = state.maxPlaybackDurationMs,
                                onPause = { latestOnPause() },
                                onPlaybackEnded = { latestOnPlaybackEnded() },
                                onPlaybackError = { latestOnMediaUnavailable?.invoke() },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Bottom glass action bar (44dp height, 10dp bottom margin matching safe.maxY - 54)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = horizontalInset,
                            end = horizontalInset,
                            bottom = 10.dp,
                        )
                        .height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Close (xmark) glass button
                    GlassCircleSurface(
                        size = 44.dp,
                        modifier = Modifier
                            .clip(CircleShape)
                            .semantics { contentDescription = "Close" }
                            .clickable(role = Role.Button) {
                                haptics?.play(HapticCue.TAP)
                                onClose()
                            },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    // Centered Play/Pause glass button (video only)
                    if (state.isVideo) {
                        GlassCircleSurface(
                            size = 44.dp,
                            modifier = Modifier
                                .clip(CircleShape)
                                .semantics {
                                    contentDescription = state.playPauseAccessibilityLabel
                                }
                                .clickable(role = Role.Button) {
                                    haptics?.play(HapticCue.TAP)
                                    onTogglePlayback()
                                },
                        ) {
                            Icon(
                                imageVector = if (state.isPlaying) {
                                    Icons.Rounded.Pause
                                } else {
                                    Icons.Rounded.PlayArrow
                                },
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    // Prominent glass capsule "Flash back" button with trailing camera icon
                    Surface(
                        modifier = Modifier
                            .height(44.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = "Flash back" }
                            .clickable(role = Role.Button) {
                                haptics?.play(HapticCue.TAP)
                                onPause()
                                onFlashBack()
                            },
                        shape = CircleShape,
                        color = FlashpaperColors.SelectionBlue,
                        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.28f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = "Flash back",
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.Rounded.PhotoCamera,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
}

@Composable
private fun ExpiryHintPill(modifier: Modifier = Modifier) {
    GlassPillSurface(
        modifier = modifier,
        cornerRadius = 16.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.LocalFireDepartment,
                contentDescription = null,
                tint = FlashpaperColors.EmberOrange,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "Ephemeral flash · Expires in conversation",
                color = Color.White.copy(alpha = 0.88f),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun CappedFlashVideoPlayer(
    mediaUriString: String,
    isPlaying: Boolean,
    maxDurationMs: Long,
    onPause: () -> Unit,
    onPlaybackEnded: () -> Unit,
    onPlaybackError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnPause by rememberUpdatedState(onPause)
    val currentOnEnded by rememberUpdatedState(onPlaybackEnded)
    val currentOnError by rememberUpdatedState(onPlaybackError)

    val safeCapMs = maxDurationMs.coerceIn(1_000L, Constants.MAX_VIDEO_DURATION_MS)

    val exoPlayer = remember(context, mediaUriString, safeCapMs) {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(audioAttributes, true)
            .build()
            .apply {
                // Hard 10-second playback ceiling mirroring `item.forwardPlaybackEndTime = 10s`.
                val clippedItem = MediaItem.Builder()
                    .setUri(Uri.parse(mediaUriString))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(0L)
                            .setEndPositionMs(safeCapMs)
                            .build(),
                    )
                    .build()
                setMediaItem(clippedItem)
                repeatMode = Player.REPEAT_MODE_OFF
                volume = 1f
                playWhenReady = false
                prepare()
            }
    }

    LaunchedEffect(exoPlayer, isPlaying) {
        if (isPlaying) {
            if (exoPlayer.playbackState == Player.STATE_ENDED) {
                exoPlayer.seekTo(0L)
            }
            exoPlayer.playWhenReady = true
        } else {
            exoPlayer.playWhenReady = false
        }
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    exoPlayer.playWhenReady = false
                    exoPlayer.seekTo(0L)
                    currentOnEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                exoPlayer.playWhenReady = false
                currentOnError()
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer.playWhenReady = false
                currentOnPause()
            }
        }

        exoPlayer.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                player = exoPlayer
            }
        },
        update = { view ->
            if (view.player !== exoPlayer) {
                view.player = exoPlayer
            }
        },
    )
}
