package com.joeblau.flashpaper.core.music

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Privacy-scoped NotificationListenerService whose sole purpose is enabling
 * [MediaSessionManager.getActiveSessions] so Flashpaper can read active YouTube Music
 * Now Playing metadata and invoke TransportControls when the user enables Music Sync.
 *
 * Flashpaper NEVER reads, stores, or logs notification content from any app.
 */
class FlashpaperMusicNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, FlashpaperMusicNotificationListenerService::class.java)
    }
}

sealed class YouTubeMusicError(override val message: String) : Exception(message) {
    data object InvalidLink : YouTubeMusicError("Copy a song link from YouTube Music and try again.")
    data object Unavailable : YouTubeMusicError("Couldn’t reach YouTube Music. Try again.")
}

/**
 * Snapshot of active YouTube Music playback derived from [MediaController] metadata & state.
 */
data class YouTubeMusicNowPlaying(
    val track: MusicTrack? = null,
    val artworkBitmap: Bitmap? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val canSeek: Boolean = false,
    val lastPositionUpdateElapsedMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val hasActiveSession: Boolean = false,
) {
    fun extrapolatedPositionMs(nowElapsedRealtimeMs: Long): Long =
        computeLivePositionMs(
            basePositionMs = positionMs,
            lastPositionUpdateTimeMs = lastPositionUpdateElapsedMs,
            playbackSpeed = playbackSpeed,
            isPlaying = isPlaying,
            durationMs = durationMs,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
        )

    companion object {
        fun computeLivePositionMs(
            basePositionMs: Long,
            lastPositionUpdateTimeMs: Long,
            playbackSpeed: Float,
            isPlaying: Boolean,
            durationMs: Long,
            nowElapsedRealtimeMs: Long,
        ): Long {
            val safeBase = basePositionMs.coerceAtLeast(0L)
            val extrapolated = if (isPlaying && lastPositionUpdateTimeMs > 0L) {
                val deltaMs = (nowElapsedRealtimeMs - lastPositionUpdateTimeMs).coerceAtLeast(0L)
                val speed = if (playbackSpeed.isFinite() && playbackSpeed > 0f) playbackSpeed else 1f
                safeBase + (deltaMs * speed).toLong()
            } else {
                safeBase
            }
            return if (durationMs > 0L) {
                extrapolated.coerceIn(0L, durationMs)
            } else {
                extrapolated.coerceAtLeast(0L)
            }
        }
    }
}

/**
 * Testable contract mirroring Apple's MusicPlaybackControlling protocol for native YouTube Music.
 */
interface YouTubeMusicControlling {
    val nowPlaying: StateFlow<YouTubeMusicNowPlaying>
    val isInstalled: Boolean
    val hasNotificationAccess: Boolean
    val isOtherAudioPlaying: Boolean
    val previewStartedByFlashpaper: Boolean

    fun startObserving()
    fun stopObserving()
    fun refreshNowPlaying()
    fun refreshSystemStatus() {}
    fun play()
    fun pause()
    fun togglePlayback(): Boolean
    fun seekTo(positionMs: Long): Long
    fun rewindFiveSeconds(): Long
    fun finishPreview()
    fun releasePreviewOwnership()
    suspend fun fetchOEmbedTrack(linkOrId: String): Result<MusicTrack>
    fun openTrack(trackId: YouTubeMusicTrackId? = null, searchQuery: String? = null): Boolean
}

@Serializable
private data class YouTubeOEmbedPayload(
    val title: String = "",
    @SerialName("author_name") val authorName: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
)

/**
 * Public YouTube oEmbed client (`https://www.youtube.com/oembed?url=...&format=json`)
 * that enriches pasted YouTube / YouTube Music links without requiring OAuth or API keys.
 */
class YouTubeMusicOEmbedClient(
    private val httpClient: OkHttpClient = defaultMusicHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun fetchTrack(linkOrId: String): MusicTrack {
        val trackId = YouTubeMusicTrackId.fromLink(linkOrId)
            ?: YouTubeMusicTrackId.fromRaw(linkOrId.trim())
            ?: throw YouTubeMusicError.InvalidLink
        return fetchTrack(trackId)
    }

    suspend fun fetchTrack(trackId: YouTubeMusicTrackId): MusicTrack {
        val encodedWatchUrl = MusicUrlSecurity.percentEncodeQueryValue(trackId.youtubeWatchUrl)
        val requestUrl = "${baseUrl.trimEnd('/')}/oembed?url=$encodedWatchUrl&format=json"
        val request = Request.Builder()
            .url(requestUrl)
            .get()
            .header("Accept", "application/json")
            .build()

        val response = try {
            executeHttpCall(httpClient, request)
        } catch (_: IOException) {
            throw YouTubeMusicError.Unavailable
        }
        if (response.code != 200) {
            throw if (response.code in 400..404) {
                YouTubeMusicError.InvalidLink
            } else {
                YouTubeMusicError.Unavailable
            }
        }
        val bodyText = response.bodyBytes.toString(Charsets.UTF_8)
        val payload = try {
            json.decodeFromString(YouTubeOEmbedPayload.serializer(), bodyText)
        } catch (_: Throwable) {
            throw YouTubeMusicError.InvalidLink
        }
        val cleanTitle = payload.title.trim()
        if (cleanTitle.isEmpty()) throw YouTubeMusicError.InvalidLink

        val cleanArtist = payload.authorName
            ?.trim()
            ?.removeSuffix(" - Topic")
            ?.trim()
            .orEmpty()
        val safeThumb = payload.thumbnailUrl?.trim()?.takeIf {
            MusicUrlSecurity.isAllowedYouTubeArtworkUrl(it)
        }

        return MusicTrack(
            title = cleanTitle,
            artist = cleanArtist,
            album = null,
            artworkUrl = safeThumb,
            externalUrl = trackId.url,
            provider = MusicProviderType.YOUTUBE_MUSIC,
            durationMs = 0L,
            positionMs = 0L,
            isPinnedLink = true,
        )
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://www.youtube.com"
    }
}

/**
 * Native Android YouTube Music integration backed by [MediaSessionManager] / [MediaController],
 * public YouTube oEmbed link enrichment, strict preview ownership, and deep-link launching.
 */
class YouTubeMusicController(
    context: Context,
    private val oEmbedClient: YouTubeMusicOEmbedClient = YouTubeMusicOEmbedClient(),
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : YouTubeMusicControlling {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var observing = false
    private var lastTrackKey: String? = null

    @Volatile
    private var _previewStartedByFlashpaper: Boolean = false
    override val previewStartedByFlashpaper: Boolean
        get() = _previewStartedByFlashpaper

    @Volatile
    private var cachedIsInstalled: Boolean? = null

    @Volatile
    private var cachedHasNotificationAccess: Boolean? = null

    override val isInstalled: Boolean
        get() = cachedIsInstalled ?: isYouTubeMusicInstalled(appContext).also { cachedIsInstalled = it }

    override val hasNotificationAccess: Boolean
        get() {
            if (FlashpaperMusicNotificationListenerService.isConnected.value) {
                cachedHasNotificationAccess = true
                return true
            }
            return cachedHasNotificationAccess
                ?: hasNotificationListenerAccess(appContext).also { cachedHasNotificationAccess = it }
        }

    override fun refreshSystemStatus() {
        cachedIsInstalled = isYouTubeMusicInstalled(appContext)
        cachedHasNotificationAccess = hasNotificationListenerAccess(appContext)
    }

    override val isOtherAudioPlaying: Boolean
        get() {
            val audioManager = appContext.getSystemService(AudioManager::class.java) ?: return false
            return audioManager.isMusicActive && !_nowPlaying.value.isPlaying
        }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            bindController(selectYouTubeMusicController(controllers.orEmpty()))
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishFromController(activeController)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            publishFromController(activeController)
        }

        override fun onSessionDestroyed() {
            unbindController()
            refreshNowPlaying()
        }
    }

    override fun startObserving() {
        if (observing) {
            refreshNowPlaying()
            return
        }
        val manager = appContext.getSystemService(MediaSessionManager::class.java) ?: return
        mediaSessionManager = manager
        val listenerComponent = FlashpaperMusicNotificationListenerService.componentName(appContext)
        try {
            manager.addOnActiveSessionsChangedListener(sessionsChangedListener, listenerComponent, mainHandler)
            observing = true
            cachedHasNotificationAccess = true
            val active = manager.getActiveSessions(listenerComponent)
            bindController(selectYouTubeMusicController(active))
        } catch (_: SecurityException) {
            observing = false
            cachedHasNotificationAccess = false
            unbindController()
        }
    }

    override fun stopObserving() {
        if (observing) {
            runCatching {
                mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            }
            observing = false
        }
        unbindController()
    }

    override fun refreshNowPlaying() {
        val manager = mediaSessionManager ?: appContext.getSystemService(MediaSessionManager::class.java)
        if (manager == null) {
            _nowPlaying.value = YouTubeMusicNowPlaying()
            return
        }
        val listenerComponent = FlashpaperMusicNotificationListenerService.componentName(appContext)
        val controllers = try {
            manager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        }
        bindController(selectYouTubeMusicController(controllers))
    }

    override fun play() {
        val controller = activeController ?: return
        _previewStartedByFlashpaper = true
        controller.transportControls.play()
        val current = _nowPlaying.value
        _nowPlaying.value = current.copy(
            isPlaying = true,
            lastPositionUpdateElapsedMs = elapsedRealtimeProvider(),
        )
    }

    override fun pause() {
        val controller = activeController ?: return
        _previewStartedByFlashpaper = false
        controller.transportControls.pause()
        val current = _nowPlaying.value
        val nowMs = elapsedRealtimeProvider()
        _nowPlaying.value = current.copy(
            isPlaying = false,
            positionMs = current.extrapolatedPositionMs(nowMs),
            lastPositionUpdateElapsedMs = nowMs,
        )
    }

    override fun togglePlayback(): Boolean {
        val shouldPlay = !_nowPlaying.value.isPlaying
        if (shouldPlay) play() else pause()
        return shouldPlay
    }

    override fun seekTo(positionMs: Long): Long {
        val current = _nowPlaying.value
        val duration = current.durationMs
        val clamped = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        if (current.isPlaying) {
            _previewStartedByFlashpaper = true
        }
        activeController?.transportControls?.seekTo(clamped)
        _nowPlaying.value = current.copy(
            positionMs = clamped,
            lastPositionUpdateElapsedMs = elapsedRealtimeProvider(),
            track = current.track?.copy(positionMs = clamped),
        )
        return clamped
    }

    override fun rewindFiveSeconds(): Long {
        val currentPosition = _nowPlaying.value.extrapolatedPositionMs(elapsedRealtimeProvider())
        return seekTo((currentPosition - MusicProviderMeta.REWIND_STEP_MS).coerceAtLeast(0L))
    }

    /**
     * Mirror of MusicPlaybackView.finishPreview():
     * Only pauses playback if Flashpaper started or scrubbed the preview.
     * Leaves unrelated background YouTube Music playback completely untouched.
     */
    override fun finishPreview() {
        if (!_previewStartedByFlashpaper) return
        _previewStartedByFlashpaper = false
        activeController?.transportControls?.pause()
        val current = _nowPlaying.value
        val nowMs = elapsedRealtimeProvider()
        _nowPlaying.value = current.copy(
            isPlaying = false,
            positionMs = current.extrapolatedPositionMs(nowMs),
            lastPositionUpdateElapsedMs = nowMs,
        )
    }

    override fun releasePreviewOwnership() {
        _previewStartedByFlashpaper = false
    }

    override suspend fun fetchOEmbedTrack(linkOrId: String): Result<MusicTrack> =
        try {
            Result.success(oEmbedClient.fetchTrack(linkOrId))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

    override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean {
        val targetUrl = when {
            trackId != null -> trackId.url
            !searchQuery.isNullOrBlank() ->
                "https://music.youtube.com/search?q=${MusicUrlSecurity.percentEncodeQueryValue(searchQuery.trim())}"
            else -> "https://music.youtube.com/"
        }
        return openInYouTubeMusic(appContext, targetUrl)
    }

    private fun selectYouTubeMusicController(controllers: List<MediaController>): MediaController? {
        val ytmControllers = controllers.filter { it.packageName == MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE }
        return ytmControllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: ytmControllers.firstOrNull()
    }

    private fun bindController(controller: MediaController?) {
        if (activeController?.sessionToken == controller?.sessionToken) {
            publishFromController(controller)
            return
        }
        activeController?.unregisterCallback(controllerCallback)
        activeController = controller
        if (controller != null) {
            controller.registerCallback(controllerCallback, mainHandler)
            publishFromController(controller)
        } else {
            lastTrackKey = null
            _previewStartedByFlashpaper = false
            _nowPlaying.value = YouTubeMusicNowPlaying()
        }
    }

    private fun unbindController() {
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
    }

    private fun publishFromController(controller: MediaController?) {
        if (controller == null) {
            lastTrackKey = null
            _previewStartedByFlashpaper = false
            _nowPlaying.value = YouTubeMusicNowPlaying()
            return
        }
        val metadata = controller.metadata
        val playbackState = controller.playbackState
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim()?.takeIf { it.isNotEmpty() }
        val rawDuration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val durationMs = if (rawDuration in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS) {
            rawDuration
        } else {
            0L
        }

        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val mediaUri = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
        val canonicalId = YouTubeMusicTrackId.fromLink(mediaUri)
            ?: YouTubeMusicTrackId.fromLink(mediaId)
            ?: YouTubeMusicTrackId.fromRaw(mediaId?.trim())

        val artworkUrl = listOf(
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
            metadata?.getString(MediaMetadata.METADATA_KEY_ART_URI),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
        ).firstOrNull { MusicUrlSecurity.isAllowedYouTubeArtworkUrl(it) }

        val artworkBitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)

        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val basePositionMs = (playbackState?.position ?: 0L).coerceAtLeast(0L)
        val lastUpdateTime = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L }
            ?: elapsedRealtimeProvider()
        val speed = playbackState?.playbackSpeed ?: 1f
        val actions = playbackState?.actions ?: 0L
        val canSeek = durationMs > 0L && (actions == 0L || (actions and PlaybackState.ACTION_SEEK_TO) != 0L)

        val trackKey = canonicalId?.value ?: "$title|$artist|$durationMs"
        if (lastTrackKey != null && lastTrackKey != trackKey) {
            // External track change ends Flashpaper preview ownership.
            _previewStartedByFlashpaper = false
        }
        lastTrackKey = if (title != null) trackKey else null

        val track = if (title != null) {
            val externalUrl = canonicalId?.url
                ?: PlaybackSong.buildYouTubeMusicSearchUrl(title = title, artist = artist.ifBlank { null })
            MusicTrack(
                title = title,
                artist = artist,
                album = album,
                artworkUrl = artworkUrl,
                externalUrl = externalUrl,
                provider = MusicProviderType.YOUTUBE_MUSIC,
                durationMs = durationMs,
                positionMs = basePositionMs,
                isPinnedLink = false,
            )
        } else {
            null
        }

        _nowPlaying.value = YouTubeMusicNowPlaying(
            track = track,
            artworkBitmap = artworkBitmap,
            isPlaying = isPlaying && track != null,
            positionMs = basePositionMs,
            durationMs = durationMs,
            canSeek = canSeek && track != null,
            lastPositionUpdateElapsedMs = lastUpdateTime,
            playbackSpeed = speed,
            hasActiveSession = true,
        )
    }

    companion object {
        fun isYouTubeMusicInstalled(context: Context): Boolean =
            isPackageInstalled(context, MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE)

        fun hasNotificationListenerAccess(context: Context): Boolean {
            if (FlashpaperMusicNotificationListenerService.isConnected.value) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val expected = FlashpaperMusicNotificationListenerService.componentName(context)
            return enabled.split(':').any { entry ->
                ComponentName.unflattenFromString(entry) == expected
            }
        }

        fun openNotificationListenerSettings(context: Context): Boolean =
            runCatching {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)

        fun openInYouTubeMusic(context: Context, canonicalUrl: String): Boolean {
            val uri = runCatching { Uri.parse(canonicalUrl) }.getOrNull() ?: return false
            if (isYouTubeMusicInstalled(context)) {
                val appIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(appIntent) }.isSuccess) {
                    return true
                }
            }
            val webIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching { context.startActivity(webIntent) }.isSuccess
        }
    }
}

internal fun isPackageInstalled(context: Context, packageName: String): Boolean =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Throwable) {
        false
    }

internal class HttpResponseData(
    val code: Int,
    val bodyBytes: ByteArray,
    val retryAfterHeader: String? = null,
)

internal fun defaultMusicHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build()

internal suspend fun executeHttpCall(
    httpClient: OkHttpClient,
    request: Request,
): HttpResponseData = suspendCancellableCoroutine { cont ->
    val call = httpClient.newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            response.use { res ->
                val bytes = try {
                    res.body?.bytes() ?: ByteArray(0)
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                }
                val retryAfter = res.header("Retry-After")
                if (cont.isActive) {
                    cont.resume(
                        HttpResponseData(
                            code = res.code,
                            bodyBytes = bytes,
                            retryAfterHeader = retryAfter,
                        ),
                    )
                }
            }
        }
    })
}
