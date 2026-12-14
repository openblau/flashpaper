package com.joeblau.flashpaper.core.music

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Stable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicPlaybackState
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val Context.musicPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "flashpaper_music_preferences",
)

/**
 * Persistence contract for the user's selected music provider preference
 * (`automatic`, `youtube_music`, `spotify`).
 */
interface MusicPreferenceStore {
    val preference: StateFlow<MusicProviderType>
    suspend fun setPreference(provider: MusicProviderType)
}

class InMemoryMusicPreferenceStore(
    initial: MusicProviderType = MusicProviderType.AUTOMATIC,
) : MusicPreferenceStore {
    private val _preference = MutableStateFlow(initial)
    override val preference: StateFlow<MusicProviderType> = _preference.asStateFlow()

    override suspend fun setPreference(provider: MusicProviderType) {
        _preference.value = provider
    }
}

class AppPreferencesMusicPreferenceStore(
    private val appPreferences: AppPreferencesRepository,
) : MusicPreferenceStore {
    override val preference: StateFlow<MusicProviderType>
        get() = appPreferences.musicProvider

    override suspend fun setPreference(provider: MusicProviderType) {
        appPreferences.setMusicProvider(provider)
    }
}

class DataStoreMusicPreferenceStore(
    context: Context,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : MusicPreferenceStore {
    private val dataStore = context.applicationContext.musicPreferencesDataStore
    private val key = stringPreferencesKey("musicProvider")
    private val _preference = MutableStateFlow(MusicProviderType.AUTOMATIC)
    override val preference: StateFlow<MusicProviderType> = _preference.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .map { prefs -> MusicProviderType.fromRaw(prefs[key]) }
                .collectLatest { _preference.value = it }
        }
    }

    override suspend fun setPreference(provider: MusicProviderType) {
        _preference.value = provider
        dataStore.edit { prefs ->
            prefs[key] = provider.rawValue
        }
    }
}

/**
 * Extended UI state consumed by [MusicSyncCard] and [MusicSettingsScreen], pairing
 * `:core:model`'s canonical [MusicPlaybackState] with panel-specific visual and error details.
 */
@Stable
data class MusicPanelUiState(
    val playbackState: MusicPlaybackState = MusicPlaybackState(),
    val preference: MusicProviderType = MusicProviderType.AUTOMATIC,
    val isConnectingSpotify: Boolean = false,
    val isCheckingPlayback: Boolean = false,
    val isSpotifyConfigured: Boolean = false,
    val needsNotificationAccess: Boolean = false,
    val hasActiveLiveSession: Boolean = false,
    val isDeviceRestricted: Boolean = false,
    val artworkBitmap: Bitmap? = null,
    val errorMessage: String? = null,
    val isPinnedLink: Boolean = false,
    val playbackPositionFlow: StateFlow<Long>? = null,
)

/**
 * Central coordinator implementing Apple's `MusicProvider.swift`, `MusicPlaybackView.swift`,
 * and `SpotifyMusicView.swift` state machines on Android:
 * - Automatic / YouTube Music / Spotify provider resolution with sticky selection while synced
 * - Frozen attachment & pinned-link precedence over live Now Playing updates
 * - Public oEmbed & Spotify Web API enrichment without overwriting unpinned/replaced selections
 * - 5-second rewind clamping, live scrubbing, and local staging for unplayed pinned Spotify songs
 * - Strict preview ownership so [onRecordingFinished] pauses ONLY previews started/scrubbed by Flashpaper
 */
class MusicProviderCoordinator(
    private val youtubeMusicController: YouTubeMusicControlling,
    private val spotifyClient: SpotifyAuthAndApiClient,
    private val preferenceStore: MusicPreferenceStore = InMemoryMusicPreferenceStore(),
    private val haptics: HapticsEngine? = null,
    private val spotifyInstalledProvider: () -> Boolean = { false },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val elapsedRealtimeMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private val _uiState = MutableStateFlow(MusicPanelUiState())
    val uiState: StateFlow<MusicPanelUiState> = _uiState.asStateFlow()

    private val _playbackPositionMs = MutableStateFlow(0L)
    val playbackPositionMs: StateFlow<Long> = _playbackPositionMs.asStateFlow()

    @Volatile
    private var cachedSpotifyInstalled: Boolean = false

    @Volatile
    private var cachedYoutubeMusicInstalled: Boolean = false

    @Volatile
    private var cachedHasNotificationAccess: Boolean = false

    @Volatile
    private var systemStatusLoaded: Boolean = false

    private var activeProvider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC
    private var attachedTrack: MusicTrack? = null
    private var isPinnedLink: Boolean = false
    private var syncEnabled: Boolean = false
    private var errorMessage: String? = null
    private var isCheckingPlayback: Boolean = false

    private var latestSpotifyPlayback: SpotifyPlayback? = null
    private var latestSpotifyCanSeek: Boolean = true
    private var latestSpotifyUpdateElapsedMs: Long = 0L
    private var stagedPinnedPositionMs: Long = 0L

    private var activeAppRemote: SpotifyAppRemoteBridge? = null
    private var linkLookupJob: Job? = null
    private var tickerJob: Job? = null
    private var webPollJob: Job? = null
    private var panelVisible: Boolean = false

    val syncsYouTubeMusic: Boolean
        get() = syncEnabled &&
            activeProvider == MusicProviderType.YOUTUBE_MUSIC &&
            !isPinnedLink &&
            preferenceStore.preference.value != MusicProviderType.SPOTIFY &&
            youtubeMusicController.nowPlaying.value.hasActiveSession

    init {
        if (youtubeMusicController !is YouTubeMusicController) {
            // Fast in-memory test double: seed cached status synchronously so unit tests stay deterministic.
            cachedSpotifyInstalled = runCatching { spotifyInstalledProvider() }.getOrDefault(false)
            cachedYoutubeMusicInstalled = youtubeMusicController.isInstalled
            cachedHasNotificationAccess = youtubeMusicController.hasNotificationAccess
            systemStatusLoaded = true
        }
        activeProvider = computeCurrentProvider()
        publishState()

        if (youtubeMusicController is YouTubeMusicController) {
            refreshSystemStatusAsync()
        }

        scope.launch {
            preferenceStore.preference.collectLatest {
                activeProvider = computeCurrentProvider()
                publishState()
            }
        }
        scope.launch {
            youtubeMusicController.nowPlaying.collectLatest { nowPlaying ->
                handleYouTubeMusicUpdate(nowPlaying)
            }
        }
        scope.launch {
            spotifyClient.connectedState.collectLatest { connected ->
                if (!connected) {
                    stopSpotifyObservation(detachPreview = false)
                    latestSpotifyPlayback = null
                    if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
                        clearAttachmentInternal()
                    }
                } else if (panelVisible && activeProvider == MusicProviderType.SPOTIFY) {
                    refreshSpotifyPlayback()
                }
                activeProvider = computeCurrentProvider()
                publishState()
            }
        }
        scope.launch {
            spotifyClient.isConnecting.collectLatest {
                publishState()
            }
        }
        if (youtubeMusicController is YouTubeMusicController) {
            scope.launch {
                FlashpaperMusicNotificationListenerService.isConnected.collectLatest { connected ->
                    if (connected && !cachedHasNotificationAccess) {
                        cachedHasNotificationAccess = true
                        publishState()
                    }
                }
            }
        }
    }

    /**
     * Refreshes cached system installation & notification-listener access status off the Main Thread.
     */
    fun refresh() {
        refreshSystemStatusAsync()
    }

    private fun refreshSystemStatusAsync() {
        scope.launch(ioDispatcher) {
            youtubeMusicController.refreshSystemStatus()
            val spotifyInstalled = runCatching { spotifyInstalledProvider() }.getOrDefault(false)
            val ytmInstalled = runCatching { youtubeMusicController.isInstalled }.getOrDefault(false)
            val notifAccess = runCatching { youtubeMusicController.hasNotificationAccess }.getOrDefault(false)
            val changed = !systemStatusLoaded ||
                cachedSpotifyInstalled != spotifyInstalled ||
                cachedYoutubeMusicInstalled != ytmInstalled ||
                cachedHasNotificationAccess != notifAccess
            cachedSpotifyInstalled = spotifyInstalled
            cachedYoutubeMusicInstalled = ytmInstalled
            cachedHasNotificationAccess = notifAccess
            systemStatusLoaded = true
            if (changed) {
                activeProvider = computeCurrentProvider()
                publishState()
            }
        }
    }

    /**
     * Resolves the current active provider according to Apple's exact `MusicProvider.current` rule:
     * - If preference != AUTOMATIC, always return preference.
     * - If Music Sync is already enabled, preserve the currently selected provider.
     * - Otherwise evaluate [resolveProvider] prioritizing active YouTube Music playback,
     *   then connected/installed Spotify, then defaulting to YouTube Music.
     */
    fun computeCurrentProvider(): MusicProviderType {
        val pref = preferenceStore.preference.value
        if (pref != MusicProviderType.AUTOMATIC) return pref
        if (syncEnabled) {
            return attachedTrack?.provider ?: activeProvider
        }
        return resolveProvider(
            preference = pref,
            youtubeMusicPlaying = youtubeMusicController.nowPlaying.value.isPlaying,
            spotifyConnected = spotifyClient.isConnected,
            youtubeMusicInstalled = cachedYoutubeMusicInstalled,
            spotifyInstalled = cachedSpotifyInstalled,
            otherAudioPlaying = youtubeMusicController.isOtherAudioPlaying,
        )
    }

    suspend fun setPreference(newProvider: MusicProviderType) {
        if (preferenceStore.preference.value == newProvider) return
        clearAttachmentInternal()
        preferenceStore.setPreference(newProvider)
        activeProvider = computeCurrentProvider()
        publishState()
    }

    fun onPanelOpened() {
        panelVisible = true
        refreshSystemStatusAsync()
        activeProvider = computeCurrentProvider()
        youtubeMusicController.startObserving()
        if (activeProvider == MusicProviderType.SPOTIFY && spotifyClient.isConnected) {
            scope.launch { startSpotifyObservation() }
        }
        startTicker()
        publishState()
    }

    fun onPanelClosed() {
        panelVisible = false
        stopTicker()
        webPollJob?.cancel()
        webPollJob = null
        stopSpotifyObservation(detachPreview = true)
        youtubeMusicController.stopObserving()
        publishState()
    }

    fun setSyncEnabled(enabled: Boolean) {
        haptics?.play(HapticCue.SELECTION)
        errorMessage = null
        if (enabled) {
            val visibleTrack = currentVisibleTrack()
            if (activeProvider == MusicProviderType.SPOTIFY && visibleTrack == null) {
                syncEnabled = false
                publishState()
                return
            }
            syncEnabled = true
            attachedTrack = visibleTrack
        } else {
            if (isPinnedLink) {
                unpinSongInternal(keepSharing = false)
            } else {
                clearAttachmentInternal()
            }
        }
        publishState()
    }

    fun toggleSync() {
        setSyncEnabled(!syncEnabled)
    }

    fun clearAttachment() {
        clearAttachmentInternal()
        publishState()
    }

    /**
     * Parses a pasted song link, immediately attaches the canonical track placeholder so closing
     * the editor immediately still preserves the canonical link, and asynchronously enriches
     * title/artist/artwork/duration via oEmbed or Spotify Web API.
     */
    suspend fun pinSongLink(rawLink: String): Result<MusicTrack> {
        val pref = preferenceStore.preference.value
        val spotifyId = SpotifyTrackId.fromLink(rawLink)
        val youtubeId = YouTubeMusicTrackId.fromLink(rawLink)

        val chosenProvider: MusicProviderType? = when {
            pref == MusicProviderType.SPOTIFY -> if (spotifyId != null) MusicProviderType.SPOTIFY else null
            pref == MusicProviderType.YOUTUBE_MUSIC -> if (youtubeId != null) MusicProviderType.YOUTUBE_MUSIC else null
            spotifyId != null -> MusicProviderType.SPOTIFY
            youtubeId != null -> MusicProviderType.YOUTUBE_MUSIC
            else -> null
        }

        if (chosenProvider == null) {
            val err: Throwable = if (activeProvider == MusicProviderType.SPOTIFY || pref == MusicProviderType.SPOTIFY) {
                SpotifyError.InvalidLink
            } else {
                YouTubeMusicError.InvalidLink
            }
            errorMessage = err.message
            haptics?.play(HapticCue.WARNING)
            publishState()
            return Result.failure(err)
        }

        linkLookupJob?.cancel()
        linkLookupJob = null
        errorMessage = null
        stagedPinnedPositionMs = 0L
        activeProvider = chosenProvider

        if (chosenProvider == MusicProviderType.SPOTIFY && spotifyId != null) {
            val liveMatch = latestSpotifyPlayback?.track?.takeIf { it.id == spotifyId }
            if (liveMatch != null) {
                val liveTrack = liveMatch.toMusicTrack(
                    positionMs = latestSpotifyPlayback?.progressMs ?: 0L,
                    isPinnedLink = true,
                )
                attachedTrack = liveTrack
                isPinnedLink = true
                syncEnabled = true
                haptics?.play(HapticCue.SELECTION)
                publishState()
                return Result.success(liveTrack)
            }

            val placeholder = MusicTrack(
                title = "Spotify track",
                artist = "",
                album = null,
                artworkUrl = null,
                externalUrl = spotifyId.url,
                provider = MusicProviderType.SPOTIFY,
                durationMs = 0L,
                positionMs = 0L,
                isPinnedLink = true,
            )
            attachedTrack = placeholder
            isPinnedLink = true
            syncEnabled = true
            haptics?.play(HapticCue.SELECTION)
            publishState()

            val enriched = try {
                spotifyClient.preview(spotifyId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (enriched != null && isPinnedLink && attachedTrack?.externalUrl == spotifyId.url) {
                val enrichedTrack = enriched.toMusicTrack(
                    positionMs = stagedPinnedPositionMs,
                    isPinnedLink = true,
                )
                attachedTrack = enrichedTrack
                publishState()
                return Result.success(enrichedTrack)
            }
            return Result.success(attachedTrack ?: placeholder)
        }

        val ytId = youtubeId!!
        val liveYtm = youtubeMusicController.nowPlaying.value.track
            ?.takeIf { it.externalUrl == ytId.url }
        if (liveYtm != null) {
            val pinned = liveYtm.copy(isPinnedLink = true)
            attachedTrack = pinned
            isPinnedLink = true
            syncEnabled = true
            haptics?.play(HapticCue.SELECTION)
            publishState()
            return Result.success(pinned)
        }

        val placeholder = MusicTrack(
            title = "YouTube Music track",
            artist = "",
            album = null,
            artworkUrl = null,
            externalUrl = ytId.url,
            provider = MusicProviderType.YOUTUBE_MUSIC,
            durationMs = 0L,
            positionMs = 0L,
            isPinnedLink = true,
        )
        attachedTrack = placeholder
        isPinnedLink = true
        syncEnabled = true
        haptics?.play(HapticCue.SELECTION)
        publishState()

        val enriched = youtubeMusicController.fetchOEmbedTrack(ytId.url).getOrNull()
        if (enriched != null && isPinnedLink && attachedTrack?.externalUrl == ytId.url) {
            val enrichedTrack = enriched.copy(isPinnedLink = true)
            attachedTrack = enrichedTrack
            publishState()
            return Result.success(enrichedTrack)
        }
        return Result.success(attachedTrack ?: placeholder)
    }

    /**
     * Non-suspending helper launching [pinSongLink] on the coordinator's scope (for UI callbacks).
     */
    fun pinSongLinkAsync(rawLink: String) {
        linkLookupJob?.cancel()
        linkLookupJob = scope.launch {
            pinSongLink(rawLink)
        }
    }

    /**
     * Switches back from a pinned pasted song to live Now Playing, or refreshes Now Playing.
     */
    fun useNowPlaying() {
        haptics?.play(HapticCue.SELECTION)
        errorMessage = null
        if (isPinnedLink) {
            unpinSongInternal(keepSharing = true)
        }
        if (activeProvider == MusicProviderType.SPOTIFY) {
            val remote = activeAppRemote
            if (remote != null) {
                remote.refreshState()
            } else if (spotifyClient.isConnected) {
                scope.launch { refreshSpotifyPlayback() }
            }
        } else {
            youtubeMusicController.refreshNowPlaying()
        }
        publishState()
    }

    suspend fun togglePlayPause(): Boolean {
        errorMessage = null
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            if (!youtubeMusicController.nowPlaying.value.hasActiveSession &&
                youtubeMusicController.nowPlaying.value.track == null
            ) {
                return false
            }
            haptics?.play(HapticCue.TAP)
            val nowPlaying = youtubeMusicController.togglePlayback()
            publishState()
            return nowPlaying
        }

        val currentTrack = currentVisibleTrack() ?: return false
        val spotifyId = SpotifyTrackId.fromLink(currentTrack.externalUrl) ?: return false
        val live = latestSpotifyPlayback
        val liveMatchesTrack = live?.track?.id == spotifyId

        if (!spotifyClient.isConnected) {
            return false
        }
        if (liveMatchesTrack && live?.device?.isRestricted == true) {
            errorMessage = SpotifyError.Restricted.message
            haptics?.play(HapticCue.WARNING)
            publishState()
            return false
        }

        haptics?.play(HapticCue.TAP)
        val currentlyPlaying = liveMatchesTrack && live?.isPlaying == true
        return try {
            if (currentlyPlaying) {
                spotifyClient.releasePreview()
                dispatchSpotifyCommand(SpotifyCommand.Pause)
                latestSpotifyPlayback = live?.copy(isPlaying = false)
                publishState()
                false
            } else {
                spotifyClient.beginPreview(spotifyId, live?.device?.id)
                val command = if (!liveMatchesTrack) {
                    SpotifyCommand.Start(spotifyId, positionMs = stagedPinnedPositionMs)
                } else {
                    SpotifyCommand.Play
                }
                dispatchSpotifyCommand(command)
                if (liveMatchesTrack) {
                    latestSpotifyPlayback = live?.copy(isPlaying = true)
                    latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
                }
                publishState()
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            spotifyClient.releasePreview()
            errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
            publishState()
            false
        }
    }

    suspend fun rewind5Seconds(): Long {
        val currentMs = currentPositionMs()
        val targetMs = (currentMs - MusicProviderMeta.REWIND_STEP_MS).coerceAtLeast(0L)
        return seekTo(targetMs)
    }

    suspend fun seekTo(positionMs: Long): Long {
        val duration = currentDurationMs()
        val clamped = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }

        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            haptics?.play(HapticCue.SELECTION)
            val result = youtubeMusicController.seekTo(clamped)
            publishState()
            return result
        }

        val currentTrack = currentVisibleTrack() ?: return 0L
        val spotifyId = SpotifyTrackId.fromLink(currentTrack.externalUrl) ?: return 0L
        val live = latestSpotifyPlayback
        val liveMatchesTrack = live?.track?.id == spotifyId

        haptics?.play(HapticCue.SELECTION)
        if (!liveMatchesTrack) {
            // Stage start position locally for pinned track without moving another song's playhead.
            val maxStart = if (duration > 1L) duration - 1L else duration
            stagedPinnedPositionMs = clamped.coerceIn(0L, maxStart.coerceAtLeast(0L))
            attachedTrack = attachedTrack?.copy(positionMs = stagedPinnedPositionMs)
            publishState()
            return stagedPinnedPositionMs
        }

        if (live?.isPlaying == true) {
            spotifyClient.beginPreview(spotifyId, live.device?.id)
        }
        return try {
            dispatchSpotifyCommand(SpotifyCommand.Seek(clamped))
            latestSpotifyPlayback = live?.copy(progressMs = clamped)
            latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
            publishState()
            clamped
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
            publishState()
            currentPositionMs()
        }
    }

    /**
     * Invoked when camera video recording finishes or the camera surface tears down.
     * ONLY pauses playback if Flashpaper started or scrubbed the preview; unrelated background
     * music is left untouched.
     */
    suspend fun onRecordingFinished() {
        youtubeMusicController.finishPreview()
        spotifyClient.finishPreview()
        publishState()
    }

    /**
     * Feeds a Spotify playback snapshot (from App Remote SDK, local MediaController, or Web API).
     */
    fun onSpotifyPlaybackUpdate(playback: SpotifyPlayback?, canSeek: Boolean = true) {
        val song = playback?.track
        latestSpotifyPlayback = playback
        latestSpotifyCanSeek = canSeek
        latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
        spotifyClient.observePreview(playback)

        if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
            val attachedId = SpotifyTrackId.fromLink(attachedTrack?.externalUrl)
            if (isPinnedLink && attachedId != song?.id) {
                // Pasted link stays pinned even while Now Playing changes in the background.
                publishState()
                return
            }
            if (song != null) {
                attachedTrack = song.toMusicTrack(
                    positionMs = playback.progressMs ?: 0L,
                    isPinnedLink = isPinnedLink,
                )
            } else {
                clearAttachmentInternal()
            }
        }
        publishState()
    }

    suspend fun refreshSpotifyPlayback() {
        if (!spotifyClient.isConnected) {
            latestSpotifyPlayback = null
            publishState()
            return
        }
        isCheckingPlayback = currentVisibleTrack() == null
        publishState()
        try {
            val playback = spotifyClient.fetchPlayback()
            isCheckingPlayback = false
            errorMessage = null
            onSpotifyPlaybackUpdate(playback, canSeek = true)
        } catch (e: CancellationException) {
            isCheckingPlayback = false
            throw e
        } catch (t: Throwable) {
            isCheckingPlayback = false
            if (attachedTrack == null) {
                errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
            }
            publishState()
        }
    }

    /**
     * Applies synced music metadata to a [PlaybackMetadata] snapshot captured for a tap.
     * Returns unchanged [base] with music fields cleared when Music Sync is off or no song is attached.
     */
    fun applyMusicToMetadata(base: PlaybackMetadata): PlaybackMetadata {
        val track = if (syncEnabled) attachedTrack ?: currentVisibleTrack() else null
        if (track == null || track.title.isBlank()) {
            return base.copy(
                musicTitle = null,
                musicArtist = null,
                musicUrl = null,
                musicArtworkUrl = null,
                musicProvider = null,
            )
        }
        return base.copy(
            musicTitle = track.title,
            musicArtist = track.artist.takeIf { it.isNotBlank() },
            musicUrl = track.externalUrl,
            musicArtworkUrl = track.artworkUrl,
            musicProvider = track.provider,
        )
    }

    // --- Internal helpers ---

    private fun handleYouTubeMusicUpdate(nowPlaying: YouTubeMusicNowPlaying) {
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            val liveTrack = nowPlaying.track
            if (attachedTrack?.provider == MusicProviderType.YOUTUBE_MUSIC) {
                if (isPinnedLink && attachedTrack?.externalUrl != liveTrack?.externalUrl) {
                    // Keep pinned YouTube Music link intact.
                    publishState()
                    return
                }
                if (liveTrack != null) {
                    attachedTrack = liveTrack.copy(isPinnedLink = isPinnedLink)
                } else if (!isPinnedLink) {
                    attachedTrack = null
                }
            } else if (syncEnabled && !isPinnedLink && liveTrack != null) {
                attachedTrack = liveTrack
            }
        }
        if (preferenceStore.preference.value == MusicProviderType.AUTOMATIC && !syncEnabled) {
            activeProvider = computeCurrentProvider()
        }
        publishState()
    }

    private suspend fun startSpotifyObservation() {
        stopSpotifyObservation(detachPreview = false)
        val remote = try {
            spotifyClient.createAppRemote()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (remote != null) {
            activeAppRemote = remote
            remote.start { event ->
                when (event) {
                    is SpotifyAppRemoteBridge.Event.State -> {
                        errorMessage = null
                        onSpotifyPlaybackUpdate(event.playback, canSeek = event.canSeek)
                    }
                    is SpotifyAppRemoteBridge.Event.Artwork -> {
                        publishState()
                    }
                    SpotifyAppRemoteBridge.Event.Unavailable -> {
                        activeAppRemote = null
                        scope.launch {
                            refreshSpotifyPlayback()
                            scheduleSpotifyWebPolling()
                        }
                    }
                    SpotifyAppRemoteBridge.Event.Restricted -> {
                        haptics?.play(HapticCue.WARNING)
                        spotifyClient.releasePreview()
                        errorMessage = SpotifyError.Restricted.message
                        publishState()
                    }
                }
            }
        } else {
            refreshSpotifyPlayback()
            scheduleSpotifyWebPolling()
        }
    }

    private fun stopSpotifyObservation(detachPreview: Boolean) {
        val remote = activeAppRemote
        activeAppRemote = null
        if (remote != null) {
            if (detachPreview) {
                spotifyClient.detachAppRemote(remote)
            } else {
                remote.stop()
            }
        }
    }

    private fun scheduleSpotifyWebPolling() {
        webPollJob?.cancel()
        if (!panelVisible || !spotifyClient.isConnected || activeAppRemote != null) return
        webPollJob = scope.launch {
            while (isActive && panelVisible && spotifyClient.isConnected && activeAppRemote == null) {
                delay(SPOTIFY_WEB_POLL_INTERVAL_MS)
                refreshSpotifyPlayback()
            }
        }
    }

    private suspend fun dispatchSpotifyCommand(command: SpotifyCommand) {
        val remote = activeAppRemote
        if (remote != null && remote.isConnected) {
            remote.send(command)
            return
        }
        spotifyClient.sendCommand(command, deviceId = latestSpotifyPlayback?.device?.id)
    }

    private fun unpinSongInternal(keepSharing: Boolean) {
        linkLookupJob?.cancel()
        linkLookupJob = null
        isPinnedLink = false
        stagedPinnedPositionMs = 0L

        val liveTrack: MusicTrack? = when (activeProvider) {
            MusicProviderType.SPOTIFY -> latestSpotifyPlayback?.track?.toMusicTrack(
                positionMs = latestSpotifyPlayback?.progressMs ?: 0L,
                isPinnedLink = false,
            )
            else -> youtubeMusicController.nowPlaying.value.track
        }
        if (keepSharing && liveTrack != null) {
            attachedTrack = liveTrack
            syncEnabled = true
        } else {
            attachedTrack = null
            syncEnabled = false
        }
    }

    private fun clearAttachmentInternal() {
        linkLookupJob?.cancel()
        linkLookupJob = null
        attachedTrack = null
        isPinnedLink = false
        syncEnabled = false
        stagedPinnedPositionMs = 0L
        errorMessage = null
    }

    private fun currentVisibleTrack(): MusicTrack? {
        if (isPinnedLink && attachedTrack != null) {
            return attachedTrack
        }
        return when (activeProvider) {
            MusicProviderType.SPOTIFY -> {
                latestSpotifyPlayback?.track?.toMusicTrack(
                    positionMs = currentSpotifyPositionMs(),
                    isPinnedLink = false,
                ) ?: attachedTrack?.takeIf { it.provider == MusicProviderType.SPOTIFY }
            }
            else -> {
                youtubeMusicController.nowPlaying.value.track
                    ?: attachedTrack?.takeIf { it.provider == MusicProviderType.YOUTUBE_MUSIC }
            }
        }
    }

    private fun currentDurationMs(): Long {
        val trackDuration = currentVisibleTrack()?.durationMs ?: 0L
        if (trackDuration in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS) return trackDuration
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            val ytmDur = youtubeMusicController.nowPlaying.value.durationMs
            if (ytmDur in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS) return ytmDur
        }
        return 0L
    }

    private fun currentPositionMs(): Long {
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            if (isPinnedLink) return 0L
            return youtubeMusicController.nowPlaying.value.extrapolatedPositionMs(elapsedRealtimeMs())
        }
        val visible = currentVisibleTrack() ?: return 0L
        val visibleId = SpotifyTrackId.fromLink(visible.externalUrl)
        if (visibleId != null && latestSpotifyPlayback?.track?.id == visibleId) {
            return currentSpotifyPositionMs()
        }
        return stagedPinnedPositionMs
    }

    private fun currentSpotifyPositionMs(): Long {
        val live = latestSpotifyPlayback ?: return stagedPinnedPositionMs
        val duration = live.track?.durationMs ?: 0L
        return YouTubeMusicNowPlaying.computeLivePositionMs(
            basePositionMs = live.progressMs ?: 0L,
            lastPositionUpdateTimeMs = latestSpotifyUpdateElapsedMs,
            playbackSpeed = 1f,
            isPlaying = live.isPlaying,
            durationMs = duration,
            nowElapsedRealtimeMs = elapsedRealtimeMs(),
        )
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive && panelVisible) {
                delay(TICK_INTERVAL_MS)
                if (_state.value.isPlaying) {
                    _playbackPositionMs.value = currentPositionMs()
                }
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun publishState() {
        val provider = activeProvider
        val track = currentVisibleTrack()
        val duration = currentDurationMs()
        val position = currentPositionMs()

        val ytm = youtubeMusicController.nowPlaying.value
        val spotifyLive = latestSpotifyPlayback
        val spotifyLiveMatchesTrack = track != null &&
            SpotifyTrackId.fromLink(track.externalUrl) == spotifyLive?.track?.id

        val isPlaying: Boolean
        val canSeek: Boolean
        val hasLiveSession: Boolean
        val isRestricted: Boolean
        val artworkBitmap: Bitmap?

        if (provider == MusicProviderType.SPOTIFY) {
            isRestricted = spotifyLiveMatchesTrack && spotifyLive?.device?.isRestricted == true
            hasLiveSession = spotifyLiveMatchesTrack && !isRestricted
            isPlaying = hasLiveSession && spotifyLive?.isPlaying == true
            val hasTime = duration in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS
            canSeek = hasTime && (
                if (hasLiveSession) latestSpotifyCanSeek
                else !spotifyLiveMatchesTrack && spotifyClient.isConnected
                )
            artworkBitmap = null
        } else {
            isRestricted = false
            hasLiveSession = !isPinnedLink && ytm.hasActiveSession && ytm.track != null
            isPlaying = hasLiveSession && ytm.isPlaying
            canSeek = hasLiveSession && ytm.canSeek && duration > 0L
            artworkBitmap = if (hasLiveSession) ytm.artworkBitmap else null
        }

        val playbackState = MusicPlaybackState(
            activeProvider = provider,
            track = track?.copy(positionMs = position, durationMs = duration),
            isPlaying = isPlaying,
            positionMs = position,
            durationMs = duration,
            canSeek = canSeek,
            syncEnabled = syncEnabled,
            spotifyConnected = spotifyClient.isConnected,
            spotifyInstalled = cachedSpotifyInstalled,
            youtubeMusicInstalled = cachedYoutubeMusicInstalled,
            previewStartedByFlashpaper =
                youtubeMusicController.previewStartedByFlashpaper || spotifyClient.previewStartedByFlashpaper,
        )

        _playbackPositionMs.value = position
        _state.value = playbackState
        _uiState.value = MusicPanelUiState(
            playbackState = playbackState,
            preference = preferenceStore.preference.value,
            isConnectingSpotify = spotifyClient.isConnecting.value,
            isCheckingPlayback = isCheckingPlayback,
            isSpotifyConfigured = spotifyClient.isConfigured,
            needsNotificationAccess =
                provider == MusicProviderType.YOUTUBE_MUSIC && !cachedHasNotificationAccess,
            hasActiveLiveSession = hasLiveSession,
            isDeviceRestricted = isRestricted,
            artworkBitmap = artworkBitmap,
            errorMessage = errorMessage,
            isPinnedLink = isPinnedLink,
            playbackPositionFlow = playbackPositionMs,
        )
    }

    companion object {
        private const val TICK_INTERVAL_MS = 500L
        private const val SPOTIFY_WEB_POLL_INTERVAL_MS = 8_000L

        /**
         * Exact 1:1 mirror of `MusicProvider.resolve(...)` in MusicProvider.swift.
         */
        fun resolveProvider(
            preference: MusicProviderType,
            youtubeMusicPlaying: Boolean,
            spotifyConnected: Boolean,
            youtubeMusicInstalled: Boolean,
            spotifyInstalled: Boolean,
            otherAudioPlaying: Boolean = false,
        ): MusicProviderType {
            if (preference != MusicProviderType.AUTOMATIC) return preference
            if (youtubeMusicPlaying) return MusicProviderType.YOUTUBE_MUSIC
            // Other audio is only a hint to offer Spotify connection; sharing remains opt-in.
            if (spotifyConnected || (spotifyInstalled && (!youtubeMusicInstalled || otherAudioPlaying))) {
                return MusicProviderType.SPOTIFY
            }
            return MusicProviderType.YOUTUBE_MUSIC
        }
    }
}
