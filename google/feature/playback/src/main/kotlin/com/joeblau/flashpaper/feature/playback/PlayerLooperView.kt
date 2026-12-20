package com.joeblau.flashpaper.feature.playback

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Microsecond-precision media timeline range (`[startUs, startUs + durationUs)`).
 */
data class PlaybackTimeRangeUs(
    val startUs: Long,
    val durationUs: Long,
) {
    val endUs: Long
        get() = startUs + durationUs

    val isValid: Boolean
        get() = startUs >= 0L && durationUs > 0L

    val startMs: Long
        get() = startUs / 1_000L

    val endMs: Long
        get() = endUs / 1_000L
}

/**
 * Extracted container & track timing spans for computing a gapless `video ∩ audio` loop clip.
 */
data class VideoTrackTimings(
    val videoRange: PlaybackTimeRangeUs,
    val audioRange: PlaybackTimeRangeUs?,
    val containerDurationUs: Long,
)

/**
 * Prepared seamless loop plan computed from a local video file before player playback begins.
 */
data class SeamlessLoopPlan(
    val alignedRangeUs: PlaybackTimeRangeUs?,
    val repeatCount: Int,
) {
    val usesClippedPlaylist: Boolean
        get() = alignedRangeUs != null && alignedRangeUs.isValid && repeatCount > 1
}

internal fun shouldPlayLoop(isActive: Boolean, isPaused: Boolean, isHostResumed: Boolean): Boolean =
    isActive && !isPaused && isHostResumed

/**
 * Pure Kotlin timeline alignment math mirroring `MovieTimelineAlignment` and
 * `PlayerLooper.buildSeamlessLoopComposition` from
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Playback/Views/PlayerLooper.swift`.
 *
 * Eliminates frozen last frames (audio overhanging video due to AAC priming/padding) and
 * silent loop-seam dropouts (video longer than audio).
 */
object PlaybackTimelineAlignment {
    const val DEFAULT_TARGET_WINDOW_SECONDS: Double = 60.0
    const val MIN_CLIP_SECONDS_FOR_MULTI_REPEAT: Double = 0.05
    const val MAX_SEAMLESS_REPEATS: Int = 32

    /**
     * Computes the exact `video ∩ audio` intersection clamped by container duration.
     * Returns `null` if video has no valid positive span.
     */
    fun alignedTimeRange(
        videoRange: PlaybackTimeRangeUs,
        audioRange: PlaybackTimeRangeUs?,
        containerDurationUs: Long = 0L,
    ): PlaybackTimeRangeUs? {
        if (!videoRange.isValid) return null
        var start = max(0L, videoRange.startUs)
        var end = if (containerDurationUs > 0L) {
            min(videoRange.endUs, containerDurationUs)
        } else {
            videoRange.endUs
        }

        if (audioRange != null && audioRange.isValid) {
            val overlapStart = max(start, max(0L, audioRange.startUs))
            val overlapEnd = min(end, audioRange.endUs)
            if (overlapEnd > overlapStart) {
                start = overlapStart
                end = overlapEnd
            }
        }

        val duration = end - start
        if (duration <= 0L) return null
        return PlaybackTimeRangeUs(startUs = start, durationUs = duration)
    }

    /**
     * Computes the number of back-to-back clip repetitions filling [targetWindowSeconds]
     * (default `60s`), clamped to `[1, 32]`, matching Apple's `MovieTimelineAlignment.seamlessRepeatCount`.
     */
    fun seamlessRepeatCount(
        clipDurationUs: Long,
        targetWindowSeconds: Double = DEFAULT_TARGET_WINDOW_SECONDS,
    ): Int {
        val seconds = clipDurationUs.toDouble() / 1_000_000.0
        if (!seconds.isFinite() || seconds <= MIN_CLIP_SECONDS_FOR_MULTI_REPEAT) return 1
        if (!targetWindowSeconds.isFinite() || targetWindowSeconds <= 0.0) return 1
        return ceil(targetWindowSeconds / seconds).toInt().coerceIn(1, MAX_SEAMLESS_REPEATS)
    }

    /**
     * Builds a [SeamlessLoopPlan] from pure [VideoTrackTimings].
     */
    fun buildPlan(
        timings: VideoTrackTimings?,
        targetWindowSeconds: Double = DEFAULT_TARGET_WINDOW_SECONDS,
    ): SeamlessLoopPlan {
        if (timings == null) return SeamlessLoopPlan(alignedRangeUs = null, repeatCount = 1)
        val aligned = alignedTimeRange(
            videoRange = timings.videoRange,
            audioRange = timings.audioRange,
            containerDurationUs = timings.containerDurationUs,
        ) ?: return SeamlessLoopPlan(alignedRangeUs = null, repeatCount = 1)
        val repeats = seamlessRepeatCount(aligned.durationUs, targetWindowSeconds)
        return SeamlessLoopPlan(alignedRangeUs = aligned, repeatCount = repeats)
    }

    /**
     * Inspects local MP4/MOV track offsets and durations via [MediaExtractor], plus the container
     * duration via [MediaMetadataRetriever], without decoding media frames. Returns `null` gracefully
     * if inspection fails.
     */
    fun inspectTrackTimings(file: File): VideoTrackTimings? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoRange: PlaybackTimeRangeUs? = null
            var audioRange: PlaybackTimeRangeUs? = null
            var maxTrackEndUs = 0L

            for (trackIndex in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(trackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
                if (durationUs <= 0L) continue
                val startUs = readTrackStartUs(file, trackIndex)
                val trackEndUs = runCatching { Math.addExact(startUs, durationUs) }.getOrDefault(Long.MAX_VALUE)
                maxTrackEndUs = max(maxTrackEndUs, trackEndUs)
                if (mime.startsWith("video/") && videoRange == null) {
                    videoRange = PlaybackTimeRangeUs(startUs = startUs, durationUs = durationUs)
                } else if (mime.startsWith("audio/") && audioRange == null) {
                    audioRange = PlaybackTimeRangeUs(startUs = startUs, durationUs = durationUs)
                }
            }

            val vRange = videoRange ?: return null
            VideoTrackTimings(
                videoRange = vRange,
                audioRange = audioRange,
                containerDurationUs = readContainerDurationUs(file) ?: maxTrackEndUs,
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun readTrackStartUs(file: File, trackIndex: Int): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(trackIndex)
            extractor.sampleTime.coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun readContainerDurationUs(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?.let { durationMs -> Math.multiplyExact(durationMs, 1_000L) }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Extracts frame `0` (scaled within [maxDimensionPx]) so neither the active card nor the
     * preloaded preview card ever flashes black while ExoPlayer initializes its decoder.
     */
    fun extractFirstFramePoster(file: File, maxDimensionPx: Int = 1024): Bitmap? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDimensionPx,
                    maxDimensionPx,
                )
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/**
 * Builds the [MediaItem] list for [ExoPlayer] from a local video file and its [SeamlessLoopPlan]:
 * - When `video ∩ audio` trims track overhang, clips every item cleanly to `[startMs, endMs]`
 *   and concatenates `repeatCount` items with `REPEAT_MODE_ALL` so ExoPlayer stays inside one
 *   decoder and audio sink across loop boundaries.
 * - Falls back to a single full-range [MediaItem] with `REPEAT_MODE_ONE` when untrimmed.
 */
internal fun buildLoopMediaItems(
    file: File,
    plan: SeamlessLoopPlan,
): Pair<List<MediaItem>, Int> {
    val uri = Uri.fromFile(file)
    val aligned = plan.alignedRangeUs
    if (aligned != null && aligned.isValid && aligned.endMs > aligned.startMs) {
        val clippedItem = MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(aligned.startMs)
                    .setEndPositionMs(aligned.endMs)
                    .build(),
            )
            .build()
        val count = plan.repeatCount.coerceIn(1, PlaybackTimelineAlignment.MAX_SEAMLESS_REPEATS)
        return if (count > 1) {
            List(count) { clippedItem } to Player.REPEAT_MODE_ALL
        } else {
            listOf(clippedItem) to Player.REPEAT_MODE_ONE
        }
    }
    return listOf(MediaItem.fromUri(uri)) to Player.REPEAT_MODE_ONE
}

/**
 * Seamless gapless looping Media3 ExoPlayer Compose view mirroring `PlayerLooper.swift`:
 * - Uses `TextureView` + `RESIZE_MODE_ZOOM` (`view_flashpaper_player.xml`) so video participates
 *   smoothly in 3D card-stack transforms and AGSL burn dissolve shaders without `SurfaceView`
 *   z-order artifacts.
 * - Extracts and renders frame `0` immediately behind the video surface so neither the active
 *   card nor the preview card flashes black.
 * - Keeps audio enabled (`volume = 1f`), supports instant [isPaused] toggle, pauses on
 *   background lifecycle transitions, and deterministically releases `ExoPlayer` on dispose.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerLooperView(
    filePath: String,
    isActive: Boolean,
    isPaused: Boolean,
    modifier: Modifier = Modifier,
    sharedExoPlayer: ExoPlayer? = null,
    onFirstFrameRendered: () -> Unit = {},
) {
    PlayerLooperView(
        filePath = filePath,
        isActive = isActive,
        isPaused = isPaused,
        modifier = modifier,
        sharedExoPlayer = sharedExoPlayer,
        onFirstFrameRendered = onFirstFrameRendered,
        createLocalPlayer = ::createFlashpaperExoPlayer,
    )
}

@OptIn(UnstableApi::class)
@Composable
internal fun PlayerLooperView(
    filePath: String,
    isActive: Boolean,
    isPaused: Boolean,
    modifier: Modifier = Modifier,
    sharedExoPlayer: ExoPlayer? = null,
    onFirstFrameRendered: () -> Unit = {},
    createLocalPlayer: (Context) -> ExoPlayer,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
    val latestIsActive by rememberUpdatedState(isActive)
    val latestIsPaused by rememberUpdatedState(isPaused)
    var isHostResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    val latestIsHostResumed by rememberUpdatedState(isHostResumed)
    val videoFile = remember(filePath) { File(filePath) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            isHostResumed = when (event) {
                Lifecycle.Event.ON_RESUME -> true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> false
                else -> lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isHostResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var fileExists by remember(filePath) { mutableStateOf<Boolean?>(null) }
    var posterBitmap by remember(filePath) { mutableStateOf<Bitmap?>(null) }
    var firstFrameRendered by remember(filePath) { mutableStateOf(false) }
    var loopPlan by remember(filePath) { mutableStateOf<SeamlessLoopPlan?>(null) }

    // Check file existence and run track timing inspection + first-frame poster extraction
    // in parallel on Dispatchers.IO so ExoPlayer.prepare() never stalls waiting for
    // MediaMetadataRetriever (50-150ms).
    LaunchedEffect(filePath) {
        firstFrameRendered = false
        fileExists = null
        loopPlan = null
        posterBitmap = null

        val exists = withContext(Dispatchers.IO) { videoFile.exists() }
        fileExists = exists
        if (!exists) return@LaunchedEffect

        coroutineScope {
            val timingsDeferred = async(Dispatchers.IO) {
                PlaybackTimelineAlignment.buildPlan(
                    PlaybackTimelineAlignment.inspectTrackTimings(videoFile),
                )
            }
            val posterDeferred = async(Dispatchers.IO) {
                PlaybackTimelineAlignment.extractFirstFramePoster(videoFile)
            }
            launch {
                loopPlan = timingsDeferred.await()
            }
            launch {
                val extracted = posterDeferred.await()
                if (!firstFrameRendered) {
                    posterBitmap = extracted
                } else if (extracted != null && !extracted.isRecycled) {
                    extracted.recycle()
                }
            }
        }
    }

    // Reuse session-scoped ExoPlayer when supplied by PlaybackScreen; otherwise allocate a
    // local player only when this card is active and verified on disk.
    val localExoPlayer: ExoPlayer? = remember(filePath, isActive, fileExists, sharedExoPlayer) {
        if (sharedExoPlayer != null || !isActive || fileExists != true) {
            null
        } else {
            createLocalPlayer(context)
        }
    }
    // A local player lives exactly as long as the remember above: release it when that slot is
    // replaced or leaves composition, never on unrelated effect restarts (e.g. a new lifecycle owner).
    DisposableEffect(localExoPlayer) {
        val owned = localExoPlayer
        onDispose {
            if (owned != null) {
                owned.playWhenReady = false
                owned.stop()
                owned.clearMediaItems()
                owned.release()
            }
        }
    }
    val exoPlayer: ExoPlayer? = if (isActive && fileExists == true) {
        sharedExoPlayer ?: localExoPlayer
    } else {
        null
    }
    val ownsPlayer = sharedExoPlayer == null && localExoPlayer != null

    // Configure seamless media items once plan is ready (never waiting on poster decode).
    LaunchedEffect(exoPlayer, filePath, loopPlan) {
        val player = exoPlayer ?: return@LaunchedEffect
        val plan = loopPlan ?: return@LaunchedEffect
        val (items, repeatMode) = buildLoopMediaItems(videoFile, plan)
        player.repeatMode = repeatMode
        player.setMediaItems(items, /* resetPosition = */ true)
        player.prepare()
        player.playWhenReady = shouldPlayLoop(latestIsActive, latestIsPaused, latestIsHostResumed)
    }

    // Instant play/pause synchronization.
    LaunchedEffect(exoPlayer, isActive, isPaused, isHostResumed) {
        val player = exoPlayer ?: return@LaunchedEffect
        player.playWhenReady = shouldPlayLoop(isActive, isPaused, isHostResumed)
    }

    // Observe the first rendered video frame. Owned players are released by the
    // DisposableEffect(localExoPlayer) above; a session-scoped player is only stopped here, and
    // only while it still holds this card's file.
    DisposableEffect(exoPlayer, filePath, ownsPlayer) {
        val player = exoPlayer
        if (player == null) {
            onDispose { }
        } else {
            val expectedUri = Uri.fromFile(videoFile)
            val playerListener = object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    firstFrameRendered = true
                    posterBitmap = null
                    latestOnFirstFrame()
                }
            }
            player.addListener(playerListener)

            onDispose {
                player.removeListener(playerListener)
                if (!ownsPlayer && player.currentMediaItem?.localConfiguration?.uri == expectedUri) {
                    player.playWhenReady = false
                    player.stop()
                    player.clearMediaItems()
                }
            }
        }
    }

    // Pause immediately on host pause (frames may stop before recomposition runs). Re-keying on a
    // new lifecycle owner only moves this observer; it never stops or releases the player.
    DisposableEffect(exoPlayer, lifecycleOwner) {
        val player = exoPlayer
        if (player == null) {
            onDispose { }
        } else {
            val lifecycleObserver = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> player.playWhenReady = false
                    Lifecycle.Event.ON_RESUME -> player.playWhenReady = shouldPlayLoop(
                        latestIsActive,
                        latestIsPaused,
                        isHostResumed = true,
                    )
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
            onDispose { lifecycleOwner.lifecycle.removeObserver(lifecycleObserver) }
        }
    }

    val poster = posterBitmap
    val posterImage = remember(poster) {
        if (poster != null && !poster.isRecycled) poster.asImageBitmap() else null
    }
    DisposableEffect(poster) {
        onDispose {
            if (poster != null && !poster.isRecycled) {
                poster.recycle()
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // Underlying first-frame poster eliminates any black flash while ExoPlayer warms up.
        if (posterImage != null && (!firstFrameRendered || !isActive)) {
            Image(
                bitmap = posterImage,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (exoPlayer != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    inflateTexturePlayerView(ctx).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        setKeepContentOnPlayerReset(true)
                        player = exoPlayer
                    }
                },
                update = { view ->
                    if (view.player !== exoPlayer) {
                        view.player = exoPlayer
                    }
                },
                onRelease = { view ->
                    view.player = null
                },
            )
        }
    }
}

@OptIn(UnstableApi::class)
internal fun createFlashpaperExoPlayer(context: Context): ExoPlayer {
    val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    return ExoPlayer.Builder(context.applicationContext)
        .build()
        .apply {
            setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 1f
            videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        }
}

@OptIn(UnstableApi::class)
private fun inflateTexturePlayerView(context: Context): PlayerView =
    runCatching {
        LayoutInflater.from(context)
            .inflate(R.layout.view_flashpaper_player, null, false) as PlayerView
    }.getOrElse {
        PlayerView(context).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }
