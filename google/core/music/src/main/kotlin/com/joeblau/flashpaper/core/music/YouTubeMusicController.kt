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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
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

/**
 * Snapshot of active YouTube Music playback derived from [MediaController] metadata & state.
 */
internal fun shouldRelinquishYouTubePreview(previousSessionToken: Any?, newSessionToken: Any?): Boolean =
    previousSessionToken != null && previousSessionToken != newSessionToken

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
    val canResume: Boolean = false,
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
    fun resetForAccountTransition() {
        stopObserving()
        releasePreviewOwnership()
    }
    fun openTrack(trackId: YouTubeMusicTrackId? = null, searchQuery: String? = null): Boolean
}

/**
 * Native Android YouTube Music integration backed by [MediaSessionManager] / [MediaController],
 * strict preview ownership, and deep-link launching.
 */
class YouTubeMusicController(
    context: Context,
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : YouTubeMusicControlling {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var activeControllerCallback: MediaController.Callback? = null
    private var observing = false
    private var lastTrackKey: String? = null

    // Session in which Flashpaper started or scrubbed the preview. A transient
    // missing session keeps ownership; a different session ends it.
    private var previewSessionToken: Any? = null

    @Volatile
    private var _previewStartedByFlashpaper: Boolean = false
    override val previewStartedByFlashpaper: Boolean
        get() = synchronized(stateLock) { _previewStartedByFlashpaper }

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
            synchronized(stateLock) {
                if (!observing) return@OnActiveSessionsChangedListener
                bindControllerLocked(selectYouTubeMusicController(controllers.orEmpty()), registerCallback = true)
            }
        }

    private fun createControllerCallback(boundController: MediaController): MediaController.Callback =
        object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                synchronized(stateLock) {
                    if (!observing || activeController !== boundController) return
                    publishFromControllerLocked(boundController)
                }
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                synchronized(stateLock) {
                    if (!observing || activeController !== boundController) return
                    publishFromControllerLocked(boundController)
                }
            }

            override fun onSessionDestroyed() {
                val shouldRefresh = synchronized(stateLock) {
                    if (activeController !== boundController) return
                    releasePreviewOwnershipLocked()
                    unbindControllerLocked()
                    observing
                }
                if (shouldRefresh) {
                    refreshNowPlaying()
                }
            }
        }

    override fun startObserving() {
        val alreadyObserving = synchronized(stateLock) { observing }
        if (alreadyObserving) {
            refreshNowPlaying()
            return
        }
        val manager = appContext.getSystemService(MediaSessionManager::class.java) ?: return
        val listenerComponent = FlashpaperMusicNotificationListenerService.componentName(appContext)
        synchronized(stateLock) {
            if (observing) return
            mediaSessionManager = manager
            try {
                manager.addOnActiveSessionsChangedListener(sessionsChangedListener, listenerComponent, mainHandler)
                observing = true
                cachedHasNotificationAccess = true
                val active = manager.getActiveSessions(listenerComponent)
                bindControllerLocked(selectYouTubeMusicController(active), registerCallback = true)
            } catch (_: SecurityException) {
                observing = false
                cachedHasNotificationAccess = false
                unbindControllerLocked()
            }
        }
    }

    override fun stopObserving() {
        synchronized(stateLock) {
            if (observing) {
                runCatching {
                    mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
                }
                observing = false
            }
            unbindControllerLocked()
        }
    }

    override fun resetForAccountTransition() {
        synchronized(stateLock) {
            if (observing) {
                runCatching {
                    mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
                }
                observing = false
            }
            unbindControllerLocked()
            releasePreviewOwnershipLocked()
            lastTrackKey = null
            _nowPlaying.value = YouTubeMusicNowPlaying()
        }
    }

    override fun refreshNowPlaying() {
        val manager = synchronized(stateLock) {
            mediaSessionManager ?: appContext.getSystemService(MediaSessionManager::class.java)
        }
        if (manager == null) {
            synchronized(stateLock) {
                _nowPlaying.value = YouTubeMusicNowPlaying()
            }
            return
        }
        val listenerComponent = FlashpaperMusicNotificationListenerService.componentName(appContext)
        val controllers = try {
            manager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        }
        synchronized(stateLock) {
            bindControllerLocked(selectYouTubeMusicController(controllers), registerCallback = observing)
        }
    }

    // TransportControls swallow RemoteException, so a returned call does not
    // prove the session acted. Only send commands the session advertises.
    // An empty action mask is treated as unknown, as in publishFromControllerLocked.
    private fun MediaController.supports(mask: Long): Boolean {
        val actions = playbackState?.actions ?: 0L
        return actions == 0L || (actions and mask) != 0L
    }

    private fun claimPreviewLocked(controller: MediaController) {
        _previewStartedByFlashpaper = true
        previewSessionToken = controller.sessionToken
    }

    override fun play() {
        synchronized(stateLock) {
            val controller = activeController ?: return
            if (!controller.supports(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) return
            try {
                controller.transportControls.play()
                claimPreviewLocked(controller)
                val current = _nowPlaying.value
                _nowPlaying.value = current.copy(
                    isPlaying = true,
                    lastPositionUpdateElapsedMs = elapsedRealtimeProvider(),
                )
            } catch (_: RuntimeException) {
                // A failed command leaves the last confirmed state intact.
            }
        }
    }

    override fun pause() {
        synchronized(stateLock) {
            val controller = activeController ?: return
            if (!controller.supports(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) return
            try {
                controller.transportControls.pause()
                releasePreviewOwnershipLocked()
                val current = _nowPlaying.value
                val nowMs = elapsedRealtimeProvider()
                _nowPlaying.value = current.copy(
                    isPlaying = false,
                    positionMs = current.extrapolatedPositionMs(nowMs),
                    lastPositionUpdateElapsedMs = nowMs,
                )
            } catch (_: RuntimeException) {
                // A failed command leaves the last confirmed state intact.
            }
        }
    }

    override fun togglePlayback(): Boolean {
        return synchronized(stateLock) {
            val shouldPlay = !_nowPlaying.value.isPlaying
            if (shouldPlay) play() else pause()
            _nowPlaying.value.isPlaying
        }
    }

    override fun seekTo(positionMs: Long): Long {
        return synchronized(stateLock) {
            val controller = activeController ?: return@synchronized _nowPlaying.value.positionMs
            val current = _nowPlaying.value
            if (!current.canSeek || !controller.supports(PlaybackState.ACTION_SEEK_TO)) {
                return@synchronized current.positionMs
            }
            val duration = current.durationMs
            val clamped = if (duration > 0L) {
                positionMs.coerceIn(0L, duration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            try {
                controller.transportControls.seekTo(clamped)
                if (current.isPlaying) {
                    claimPreviewLocked(controller)
                }
                _nowPlaying.value = current.copy(
                    positionMs = clamped,
                    lastPositionUpdateElapsedMs = elapsedRealtimeProvider(),
                    track = current.track?.copy(positionMs = clamped),
                )
                clamped
            } catch (_: RuntimeException) {
                current.positionMs
            }
        }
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
        val needsRefresh = synchronized(stateLock) {
            if (!_previewStartedByFlashpaper) return
            activeController == null
        }
        // Rebind if a transient state dropped the controller; a different
        // session found here releases ownership in bindControllerLocked.
        if (needsRefresh) refreshNowPlaying()
        synchronized(stateLock) {
            if (!_previewStartedByFlashpaper) return
            releasePreviewOwnershipLocked()
            val controller = activeController ?: return
            if (!controller.supports(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) return
            try {
                controller.transportControls.pause()
                val current = _nowPlaying.value
                val nowMs = elapsedRealtimeProvider()
                _nowPlaying.value = current.copy(
                    isPlaying = false,
                    positionMs = current.extrapolatedPositionMs(nowMs),
                    lastPositionUpdateElapsedMs = nowMs,
                )
            } catch (_: RuntimeException) {
                // Best-effort pause during teardown.
            }
        }
    }

    override fun releasePreviewOwnership() {
        synchronized(stateLock) {
            releasePreviewOwnershipLocked()
        }
    }

    private fun releasePreviewOwnershipLocked() {
        _previewStartedByFlashpaper = false
        previewSessionToken = null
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

    private fun bindControllerLocked(controller: MediaController?, registerCallback: Boolean) {
        if (controller != null &&
            shouldRelinquishYouTubePreview(previewSessionToken, controller.sessionToken)
        ) {
            releasePreviewOwnershipLocked()
        }
        if (activeController?.sessionToken == controller?.sessionToken) {
            if (registerCallback && controller != null && activeControllerCallback == null) {
                val cb = createControllerCallback(controller)
                activeController = controller
                activeControllerCallback = cb
                controller.registerCallback(cb, mainHandler)
            }
            publishFromControllerLocked(controller)
            return
        }
        unbindControllerLocked()
        activeController = controller
        if (controller != null && registerCallback) {
            val cb = createControllerCallback(controller)
            activeControllerCallback = cb
            controller.registerCallback(cb, mainHandler)
        }
        publishFromControllerLocked(controller)
    }

    private fun unbindControllerLocked() {
        val prevController = activeController
        val prevCallback = activeControllerCallback
        if (prevController != null && prevCallback != null) {
            runCatching { prevController.unregisterCallback(prevCallback) }
        }
        activeController = null
        activeControllerCallback = null
    }

    private fun publishFromControllerLocked(controller: MediaController?) {
        if (controller == null) {
            // A missing session can be transient (an empty getActiveSessions
            // result). Keep ownership and the last known track; the session
            // token and track key checks release it if something else returns.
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
        val rawPositionMs = (playbackState?.position ?: 0L).coerceAtLeast(0L)
        val basePositionMs = if (durationMs > 0L) rawPositionMs.coerceAtMost(durationMs) else rawPositionMs
        val lastUpdateTime = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L }
            ?: elapsedRealtimeProvider()
        val speed = playbackState?.playbackSpeed ?: 1f
        val actions = playbackState?.actions ?: 0L
        val canSeek = durationMs > 0L && (actions == 0L || (actions and PlaybackState.ACTION_SEEK_TO) != 0L)

        // A snapshot without metadata is transient, not a track change.
        val trackKey = canonicalId?.value ?: title?.let { "$it|$artist|$durationMs" }
        if (trackKey != null) {
            if (lastTrackKey != null && lastTrackKey != trackKey) {
                // External track change ends Flashpaper preview ownership.
                releasePreviewOwnershipLocked()
            }
            lastTrackKey = trackKey
        }

        val track = if (title != null) {
            // Only canonical 11-character YouTube Music track URLs belong in externalUrl /
            // PlaybackMetadata.musicUrl (matching iOS). When no canonical ID is present, playback
            // and saved-tap deep links synthesize a safe search URL from title + artist.
            MusicTrack(
                title = title,
                artist = artist,
                album = album,
                artworkUrl = artworkUrl,
                externalUrl = canonicalId?.url,
                provider = MusicProviderType.YOUTUBE_MUSIC,
                durationMs = durationMs,
                positionMs = basePositionMs,
            )
        } else {
            null
        }

        _nowPlaying.value = YouTubeMusicNowPlaying(
            track = track,
            artworkBitmap = artworkBitmap,
            isPlaying = isPlaying && track != null,
            canResume = playbackState?.state == PlaybackState.STATE_PAUSED &&
                (actions == 0L || actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L),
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
            if (!MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl(canonicalUrl)) return false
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
        .followRedirects(false)
        .followSslRedirects(false)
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
