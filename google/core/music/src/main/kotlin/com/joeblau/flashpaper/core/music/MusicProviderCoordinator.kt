package com.joeblau.flashpaper.core.music

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val playbackPositionFlow: StateFlow<Long>? = null,
)

/**
 * Central coordinator implementing Apple's `MusicProvider.swift`, `MusicPlaybackView.swift`,
 * and `SpotifyMusicView.swift` state machines on Android:
 * - Automatic / YouTube Music / Spotify provider resolution with sticky selection while synced
 * - Share Now Playing when sync is on, with live scrubbing and 5-second rewind
 * - Strict preview ownership so [onRecordingFinished] pauses ONLY previews started/scrubbed by Flashpaper
 */
class MusicProviderCoordinator(
    private val youtubeMusicController: YouTubeMusicControlling,
    private val spotifyClient: SpotifyAuthAndApiClient,
    private val preferenceStore: MusicPreferenceStore = InMemoryMusicPreferenceStore(),
    private val haptics: HapticsEngine? = null,
    private val spotifyInstalledProvider: () -> Boolean = { false },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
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
    private var syncEnabled: Boolean = false
    private var errorMessage: String? = null
    private var isCheckingPlayback: Boolean = false

    private var latestSpotifyPlayback: SpotifyPlayback? = null
    private var latestSpotifyCanSeek: Boolean = true
    private var latestSpotifyUpdateElapsedMs: Long = 0L
    private var stagedPositionMs: Long = 0L

    private var activeAppRemote: SpotifyAppRemoteBridge? = null
    private var localRemoteHasResolvedTrack: Boolean = false
    private var tickerJob: Job? = null
    private var webPollJob: Job? = null
    private var spotifyObservationJob: Job? = null
    private var spotifyPrivacyRefreshJob: Job? = null
    private var spotifyRefreshJob: Job? = null
    private val panelCommandJobs = mutableSetOf<Job>()

    @Volatile
    private var panelVisible: Boolean = false

    val syncsYouTubeMusic: Boolean
        get() = syncEnabled &&
            activeProvider == MusicProviderType.YOUTUBE_MUSIC &&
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
                reconcileActiveProvider()
            }
        }
        scope.launch {
            youtubeMusicController.nowPlaying.collectLatest { nowPlaying ->
                handleYouTubeMusicUpdate(nowPlaying)
            }
        }
        scope.launch {
            spotifyClient.connectedState.collectLatest { connected ->
                onSpotifyConnectionChanged(connected)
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
            synchronized(this@MusicProviderCoordinator) {
                val changed = !systemStatusLoaded ||
                    cachedSpotifyInstalled != spotifyInstalled ||
                    cachedYoutubeMusicInstalled != ytmInstalled ||
                    cachedHasNotificationAccess != notifAccess
                cachedSpotifyInstalled = spotifyInstalled
                cachedYoutubeMusicInstalled = ytmInstalled
                cachedHasNotificationAccess = notifAccess
                systemStatusLoaded = true
                if (changed) {
                    reconcileActiveProvider()
                }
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
    @Synchronized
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
        val changed = synchronized(this) {
            if (preferenceStore.preference.value == newProvider) {
                false
            } else {
                clearAttachmentInternal()
                true
            }
        }
        if (!changed) return
        preferenceStore.setPreference(newProvider)
        synchronized(this) {
            reconcileActiveProvider()
        }
    }

    @Synchronized
    fun onPanelOpened() {
        panelVisible = true
        refreshSystemStatusAsync()
        activeProvider = computeCurrentProvider()
        if (activeProvider != MusicProviderType.YOUTUBE_MUSIC) {
            youtubeMusicController.startObserving()
        }
        reconcileActiveProvider()
        startTicker()
        publishState()
    }

    fun onPanelClosed() {
        val commands = synchronized(this) {
            panelVisible = false
            stopTicker()
            cancelSpotifyJobsLocked()
            stopSpotifyObservation(detachPreview = true)
            youtubeMusicController.stopObserving()
            publishState()
            panelCommandJobs.toList().also { panelCommandJobs.clear() }
        }
        commands.forEach { it.cancel() }
    }

    @Synchronized
    fun setSyncEnabled(enabled: Boolean) {
        haptics?.play(HapticCue.SELECTION)
        errorMessage = null
        if (enabled) {
            val visibleTrack = currentVisibleTrack()
            if (activeProvider == MusicProviderType.SPOTIFY &&
                (!isSpotifyPlaybackSessionActive() || visibleTrack == null)
            ) {
                syncEnabled = false
                publishState()
                return
            }
            syncEnabled = true
            attachedTrack = visibleTrack
        } else {
            clearAttachmentInternal()
        }
        publishState()
    }

    fun toggleSync() {
        setSyncEnabled(!syncEnabled)
    }

    @Synchronized
    fun clearAttachment() {
        clearAttachmentInternal()
        publishState()
    }

    fun resetForAccountTransition() {
        resetForAccountTransition(disconnectSpotify = true)
    }

    fun resetForAccountTransition(disconnectSpotify: Boolean) {
        val commands = synchronized(this) {
            panelVisible = false
            stopTicker()
            cancelSpotifyJobsLocked()
            stopSpotifyObservation(detachPreview = true)
            youtubeMusicController.resetForAccountTransition()
            if (disconnectSpotify) {
                spotifyClient.disconnect()
            }
            clearAttachmentInternal()
            latestSpotifyPlayback = null
            latestSpotifyCanSeek = true
            latestSpotifyUpdateElapsedMs = 0L
            isCheckingPlayback = false
            _playbackPositionMs.value = 0L
            activeProvider = computeCurrentProvider()
            publishState()
            panelCommandJobs.toList().also { panelCommandJobs.clear() }
        }
        commands.forEach { it.cancel() }
    }

    @Synchronized
    fun useNowPlaying() {
        haptics?.play(HapticCue.SELECTION)
        errorMessage = null
        if (activeProvider == MusicProviderType.SPOTIFY) {
            val remote = activeAppRemote
            if (remote != null) {
                remote.refreshState()
                if (spotifyClient.isConnected && (!localRemoteHasResolvedTrack || latestSpotifyPlayback == null)) {
                    launchTrackedSpotifyRefreshLocked()
                }
            } else if (spotifyClient.isConnected) {
                launchTrackedSpotifyRefreshLocked()
            }
        } else {
            youtubeMusicController.refreshNowPlaying()
        }
        publishState()
    }

    suspend fun togglePlayPause(): Boolean = withPanelCommand {
        togglePlayPauseInternal()
    } ?: false

    private suspend fun togglePlayPauseInternal(): Boolean {
        val useYouTube = synchronized(this) {
            errorMessage = null
            activeProvider == MusicProviderType.YOUTUBE_MUSIC
        }
        if (useYouTube) {
            return synchronized(this) {
                if (!youtubeMusicController.nowPlaying.value.hasActiveSession &&
                    youtubeMusicController.nowPlaying.value.track == null
                ) {
                    false
                } else {
                    haptics?.play(HapticCue.TAP)
                    youtubeMusicController.togglePlayback().also {
                        publishState()
                    }
                }
            }
        }

        val currentTrack = synchronized(this) { currentVisibleTrack() } ?: return false
        val spotifyId = SpotifyTrackId.fromLink(currentTrack.externalUrl) ?: return false
        val live = synchronized(this) { latestSpotifyPlayback }
        val liveMatchesTrack = live?.track?.id == spotifyId

        if (!spotifyClient.isConnected) return false
        val expectedSessionGen = spotifyClient.sessionGeneration
        if (liveMatchesTrack && live?.device?.isRestricted == true) {
            synchronized(this) {
                errorMessage = SpotifyError.Restricted.message
                haptics?.play(HapticCue.WARNING)
                publishState()
            }
            return false
        }

        haptics?.play(HapticCue.TAP)
        val currentlyPlaying = liveMatchesTrack && live?.isPlaying == true
        return try {
            if (currentlyPlaying) {
                val pausedPositionMs = synchronized(this) { currentSpotifyPositionMs() }
                spotifyClient.releasePreview()
                currentCoroutineContext().ensureActive()
                dispatchSpotifyCommand(SpotifyCommand.Pause)
                synchronized(this) {
                    if (spotifyClient.isConnected &&
                        spotifyClient.sessionGeneration == expectedSessionGen &&
                        latestSpotifyPlayback === live
                    ) {
                        latestSpotifyPlayback = live?.copy(
                            progressMs = pausedPositionMs,
                            isPlaying = false,
                        )
                        latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
                    }
                    publishState()
                }
                false
            } else {
                val stagedPosition = synchronized(this) { stagedPositionMs }
                val command = if (!liveMatchesTrack) {
                    SpotifyCommand.Start(spotifyId, positionMs = stagedPosition)
                } else {
                    SpotifyCommand.Play
                }
                currentCoroutineContext().ensureActive()
                dispatchSpotifyCommand(command)
                synchronized(this) {
                    if (activeProvider == MusicProviderType.SPOTIFY &&
                        spotifyClient.isConnected &&
                        spotifyClient.sessionGeneration == expectedSessionGen
                    ) {
                        spotifyClient.beginPreview(
                            trackId = spotifyId,
                            deviceId = live?.device?.id,
                            expectedGeneration = expectedSessionGen,
                        )
                        if (liveMatchesTrack && latestSpotifyPlayback === live) {
                            latestSpotifyPlayback = live?.copy(isPlaying = true)
                            latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
                        }
                    }
                    publishState()
                }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            spotifyClient.releasePreview()
            synchronized(this) {
                errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
                publishState()
            }
            false
        }
    }

    suspend fun rewind5Seconds(): Long {
        val currentMs = currentPositionMs()
        val targetMs = (currentMs - MusicProviderMeta.REWIND_STEP_MS).coerceAtLeast(0L)
        return seekTo(targetMs)
    }

    suspend fun seekTo(positionMs: Long): Long = withPanelCommand {
        seekToInternal(positionMs)
    } ?: 0L

    private suspend fun seekToInternal(positionMs: Long): Long {
        val duration = synchronized(this) { currentDurationMs() }
        val clamped = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }

        val useYouTube = synchronized(this) { activeProvider == MusicProviderType.YOUTUBE_MUSIC }
        if (useYouTube) {
            return synchronized(this) {
                haptics?.play(HapticCue.SELECTION)
                youtubeMusicController.seekTo(clamped).also {
                    publishState()
                }
            }
        }

        val currentTrack = synchronized(this) { currentVisibleTrack() } ?: return 0L
        val spotifyId = SpotifyTrackId.fromLink(currentTrack.externalUrl) ?: return 0L
        val live = synchronized(this) { latestSpotifyPlayback }
        val liveMatchesTrack = live?.track?.id == spotifyId

        haptics?.play(HapticCue.SELECTION)
        if (!liveMatchesTrack) {
            return synchronized(this) {
                // Keep a frozen selection from seeking a different live track.
                val maxStart = if (duration > 1L) duration - 1L else duration
                stagedPositionMs = clamped.coerceIn(0L, maxStart.coerceAtLeast(0L))
                attachedTrack = attachedTrack?.copy(positionMs = stagedPositionMs)
                publishState()
                stagedPositionMs
            }
        }

        if (!spotifyClient.isConnected) return 0L
        val expectedSessionGen = spotifyClient.sessionGeneration
        return try {
            currentCoroutineContext().ensureActive()
            dispatchSpotifyCommand(SpotifyCommand.Seek(clamped))
            synchronized(this) {
                if (activeProvider == MusicProviderType.SPOTIFY &&
                    spotifyClient.isConnected &&
                    spotifyClient.sessionGeneration == expectedSessionGen
                ) {
                    if (live?.isPlaying == true) {
                        spotifyClient.beginPreview(
                            trackId = spotifyId,
                            deviceId = live.device?.id,
                            expectedGeneration = expectedSessionGen,
                        )
                    }
                    if (latestSpotifyPlayback === live) {
                        latestSpotifyPlayback = live?.copy(progressMs = clamped)
                        latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
                    }
                }
                publishState()
            }
            clamped
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            synchronized(this) {
                errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
                publishState()
                currentPositionMs()
            }
        }
    }

    // Closing the keyboard detaches the media controller. Recheck the session
    // before playing so an unrelated song never starts on a group hold.
    @Synchronized
    fun onRecordingStarted(selected: MusicTrack?) {
        if (selected?.provider != MusicProviderType.YOUTUBE_MUSIC || !syncsYouTubeMusic) return
        try {
            youtubeMusicController.refreshNowPlaying()
            val live = youtubeMusicController.nowPlaying.value
            val track = live.track ?: return
            if (track.externalUrl != selected.externalUrl || track.title != selected.title ||
                track.artist != selected.artist || !live.hasActiveSession
            ) {
                youtubeMusicController.releasePreviewOwnership()
                return
            }
            if (live.canResume && !live.isPlaying) youtubeMusicController.play()
        } catch (_: SecurityException) {
            // Losing music access must not interrupt the camera.
            youtubeMusicController.releasePreviewOwnership()
        }
    }

    /**
     * Invoked when camera video recording finishes or the camera surface tears down.
     * ONLY pauses playback if Flashpaper started or scrubbed the preview; unrelated background
     * music is left untouched.
     */
    suspend fun onRecordingFinished() {
        synchronized(this) {
            youtubeMusicController.finishPreview()
            if (!panelVisible) youtubeMusicController.stopObserving()
        }
        spotifyClient.finishPreview()
        synchronized(this) {
            publishState()
        }
    }

    /**
     * Feeds a Spotify playback snapshot (from App Remote SDK, local MediaController, or Web API).
     */
    @Synchronized
    fun onSpotifyPlaybackUpdate(playback: SpotifyPlayback?, canSeek: Boolean = true) {
        if (!isSpotifyPlaybackSessionActive()) {
            latestSpotifyPlayback = null
            if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
                clearAttachmentInternal()
            }
            publishState()
            return
        }
        val song = playback?.track
        latestSpotifyPlayback = playback
        latestSpotifyCanSeek = canSeek
        latestSpotifyUpdateElapsedMs = elapsedRealtimeMs()
        spotifyClient.observePreview(playback)

        if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
            if (song != null) {
                attachedTrack = song.toMusicTrack(
                    positionMs = playback.progressMs ?: 0L,
                )
            } else {
                clearAttachmentInternal()
            }
        }
        publishState()
    }

    suspend fun refreshSpotifyPlayback() {
        val expectedSessionGen = synchronized(this) {
            if (!spotifyClient.isConnected) {
                latestSpotifyPlayback = null
                isCheckingPlayback = false
                if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
                    clearAttachmentInternal()
                }
                publishState()
                null
            } else {
                isCheckingPlayback = currentVisibleTrack() == null
                publishState()
                spotifyClient.sessionGeneration
            }
        } ?: return
        try {
            val playback = spotifyClient.fetchPlayback()
            synchronized(this) {
                isCheckingPlayback = false
                if (!spotifyClient.isConnected || spotifyClient.sessionGeneration != expectedSessionGen) {
                    latestSpotifyPlayback = null
                    publishState()
                    return
                }
                errorMessage = null
                onSpotifyPlaybackUpdate(playback, canSeek = true)
            }
        } catch (e: CancellationException) {
            synchronized(this) {
                isCheckingPlayback = false
            }
            throw e
        } catch (t: Throwable) {
            synchronized(this) {
                isCheckingPlayback = false
                if (!spotifyClient.isConnected || spotifyClient.sessionGeneration != expectedSessionGen) {
                    publishState()
                    return
                }
                if (attachedTrack == null) {
                    errorMessage = (t as? SpotifyError)?.message ?: SpotifyError.Unavailable.message
                }
                publishState()
            }
        }
    }

    /**
     * Applies synced music metadata to a [PlaybackMetadata] snapshot captured for a tap.
     * Returns unchanged [base] with music fields cleared when Music Sync is off or no song is attached.
     */
    @Synchronized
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
        val canonicalMusicUrl = track.externalUrl?.let { raw ->
            SpotifyTrackId.fromLink(raw)?.url
                ?: YouTubeMusicTrackId.fromLink(raw)?.url
        }
        return base.copy(
            musicTitle = track.title,
            musicArtist = track.artist.takeIf { it.isNotBlank() },
            musicUrl = canonicalMusicUrl,
            musicArtworkUrl = track.artworkUrl?.takeIf(MusicUrlSecurity::isAllowedArtworkUrl),
            musicProvider = track.provider,
        )
    }

    // --- Internal helpers ---

    private suspend fun <T> withPanelCommand(block: suspend () -> T): T? {
        val callerContext = currentCoroutineContext()
        val commandJob = Job(callerContext[Job])
        synchronized(this) {
            panelCommandJobs += commandJob
        }
        return try {
            withContext(commandJob) { block() }
        } catch (e: CancellationException) {
            if (callerContext[Job]?.isActive == false) throw e
            null
        } finally {
            commandJob.complete()
            synchronized(this) {
                panelCommandJobs -= commandJob
            }
        }
    }

    @Synchronized
    private fun reconcileActiveProvider() {
        val previousProvider = activeProvider
        val nextProvider = computeCurrentProvider()
        val providerChanged = previousProvider != nextProvider
        activeProvider = nextProvider

        if (providerChanged) {
            panelCommandJobs.toList().forEach { it.cancel() }
            panelCommandJobs.clear()
            cancelSpotifyJobsLocked()
            when (previousProvider) {
                MusicProviderType.SPOTIFY -> {
                    stopSpotifyObservation(detachPreview = false)
                    spotifyClient.releasePreview()
                }
                MusicProviderType.YOUTUBE_MUSIC -> {
                    youtubeMusicController.releasePreviewOwnership()
                    youtubeMusicController.stopObserving()
                }
                MusicProviderType.AUTOMATIC -> Unit
            }
        }

        if (nextProvider == MusicProviderType.YOUTUBE_MUSIC) {
            youtubeMusicController.startObserving()
        } else if (nextProvider == MusicProviderType.SPOTIFY && panelVisible && spotifyClient.isConnected) {
            if (activeAppRemote == null && spotifyObservationJob?.isActive != true) {
                spotifyObservationJob = scope.launch { startSpotifyObservation() }
            }
        }
        publishState()
    }

    private fun cancelSpotifyJobsLocked() {
        spotifyObservationJob?.cancel()
        spotifyObservationJob = null
        spotifyPrivacyRefreshJob?.cancel()
        spotifyPrivacyRefreshJob = null
        spotifyRefreshJob?.cancel()
        spotifyRefreshJob = null
        webPollJob?.cancel()
        webPollJob = null
    }

    private fun launchTrackedSpotifyRefreshLocked(scheduleWebPollingAfter: Boolean = false) {
        spotifyRefreshJob?.cancel()
        spotifyRefreshJob = scope.launch {
            refreshSpotifyPlayback()
            if (scheduleWebPollingAfter) {
                synchronized(this@MusicProviderCoordinator) {
                    scheduleSpotifyWebPolling()
                }
            }
        }
    }

    private fun onSpotifyConnectionChanged(connected: Boolean) {
        val commands = synchronized(this) {
            val toCancel = if (!connected) {
                cancelSpotifyJobsLocked()
                stopSpotifyObservation(detachPreview = false)
                latestSpotifyPlayback = null
                isCheckingPlayback = false
                if (attachedTrack?.provider == MusicProviderType.SPOTIFY) {
                    clearAttachmentInternal()
                }
                panelCommandJobs.toList().also { panelCommandJobs.clear() }
            } else {
                emptyList()
            }
            reconcileActiveProvider()
            toCancel
        }
        commands.forEach { it.cancel() }
    }

    @Synchronized
    private fun handleYouTubeMusicUpdate(nowPlaying: YouTubeMusicNowPlaying) {
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC && syncEnabled) {
            attachedTrack = nowPlaying.track
        }
        if (preferenceStore.preference.value == MusicProviderType.AUTOMATIC && !syncEnabled &&
            computeCurrentProvider() != activeProvider
        ) {
            reconcileActiveProvider()
        } else {
            publishState()
        }
    }

    private suspend fun startSpotifyObservation() {
        synchronized(this) {
            stopSpotifyObservation(detachPreview = false)
        }
        val remote = try {
            spotifyClient.createAppRemote()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val shouldObserve = synchronized(this) {
            panelVisible && activeProvider == MusicProviderType.SPOTIFY && spotifyClient.isConnected
        }
        if (!shouldObserve) {
            remote?.stop()
            return
        }
        if (remote != null) {
            synchronized(this) {
                activeAppRemote = remote
            }
            remote.start { event ->
                if (!isActiveSpotifyRemote(remote)) return@start
                when (event) {
                    is SpotifyAppRemoteBridge.Event.State -> {
                        onLocalSpotifyPlaybackUpdate(event.playback, canSeek = event.canSeek)
                    }
                    is SpotifyAppRemoteBridge.Event.Artwork -> {
                        publishState()
                    }
                    SpotifyAppRemoteBridge.Event.Unavailable -> {
                        onSpotifyRemoteUnavailable(remote)
                    }
                    SpotifyAppRemoteBridge.Event.Restricted -> {
                        synchronized(this) {
                            haptics?.play(HapticCue.WARNING)
                            spotifyClient.releasePreview()
                            errorMessage = SpotifyError.Restricted.message
                            publishState()
                        }
                    }
                }
            }
        } else {
            refreshSpotifyPlayback()
            synchronized(this) {
                scheduleSpotifyWebPolling()
            }
        }
    }

    @Synchronized
    private fun isActiveSpotifyRemote(remote: SpotifyAppRemoteBridge): Boolean =
        activeAppRemote === remote && panelVisible && activeProvider == MusicProviderType.SPOTIFY

    @Synchronized
    private fun onLocalSpotifyPlaybackUpdate(playback: SpotifyPlayback?, canSeek: Boolean) {
        if (playback?.item == null) {
            // An idle or non-canonical local MediaController (e.g. Spotify Connect playing on
            // another device) must not mask Spotify Web API playback or suppress Web API polling.
            localRemoteHasResolvedTrack = false
            if (spotifyClient.isConnected) {
                launchTrackedSpotifyRefreshLocked(scheduleWebPollingAfter = true)
            } else {
                onSpotifyPlaybackUpdate(null, canSeek = canSeek)
            }
            return
        }
        localRemoteHasResolvedTrack = true
        webPollJob?.cancel()
        webPollJob = null
        if (playback.device?.isPrivateSession == null) {
            // Local metadata cannot tell whether Spotify is in a private session. Reuse the last
            // Web API verdict only for the same track it covered (play, pause, seek); anything else
            // is held back, leaving the last verified state and the user's sync choice untouched,
            // until the Web API answers. A private answer then clears the attachment.
            val verified = latestSpotifyPlayback
            val localTrackId = SpotifyTrackId.fromRaw(playback.item.id)
            if (localTrackId != null && verified?.device?.isPrivateSession == false &&
                verified.track?.id == localTrackId
            ) {
                errorMessage = null
                onSpotifyPlaybackUpdate(playback.copy(device = verified.device), canSeek = canSeek)
            }
            // Restart so the answer reflects playback after this event, not an older request.
            spotifyPrivacyRefreshJob?.cancel()
            spotifyPrivacyRefreshJob = scope.launch {
                refreshSpotifyPlayback()
            }
            return
        }
        errorMessage = null
        onSpotifyPlaybackUpdate(playback, canSeek = canSeek)
    }

    @Synchronized
    private fun onSpotifyRemoteUnavailable(remote: SpotifyAppRemoteBridge) {
        if (activeAppRemote !== remote) return
        activeAppRemote = null
        localRemoteHasResolvedTrack = false
        remote.stop()
        launchTrackedSpotifyRefreshLocked(scheduleWebPollingAfter = true)
    }

    @Synchronized
    private fun stopSpotifyObservation(detachPreview: Boolean) {
        val remote = activeAppRemote
        activeAppRemote = null
        localRemoteHasResolvedTrack = false
        if (remote != null) {
            if (detachPreview) {
                spotifyClient.detachAppRemote(remote)
            } else {
                remote.stop()
            }
        }
    }

    @Synchronized
    private fun scheduleSpotifyWebPolling() {
        webPollJob?.cancel()
        if (!panelVisible || activeProvider != MusicProviderType.SPOTIFY ||
            !spotifyClient.isConnected || (activeAppRemote != null && localRemoteHasResolvedTrack)
        ) return
        webPollJob = scope.launch {
            while (isActive && panelVisible && activeProvider == MusicProviderType.SPOTIFY &&
                spotifyClient.isConnected && (activeAppRemote == null || !localRemoteHasResolvedTrack)
            ) {
                delay(SPOTIFY_WEB_POLL_INTERVAL_MS)
                refreshSpotifyPlayback()
            }
        }
    }

    private suspend fun dispatchSpotifyCommand(command: SpotifyCommand) {
        val remote = synchronized(this) { activeAppRemote }
        val sentLocally = remote != null && remote.isConnected &&
            runCatching { remote.send(command) }.getOrDefault(false)
        if (sentLocally) return

        synchronized(this) {
            if (activeAppRemote === remote) {
                activeAppRemote = null
                remote?.stop()
            }
        }
        val deviceId = synchronized(this) { latestSpotifyPlayback?.device?.id }
        spotifyClient.sendCommand(command, deviceId = deviceId)
        synchronized(this) {
            scheduleSpotifyWebPolling()
        }
    }

    private fun clearAttachmentInternal() {
        attachedTrack = null
        syncEnabled = false
        stagedPositionMs = 0L
        errorMessage = null
    }

    private fun isSpotifyPlaybackSessionActive(): Boolean =
        spotifyClient.isConnected || (!spotifyClient.isConfigured && spotifyClient.sessionGeneration == 0)

    @Synchronized
    private fun currentVisibleTrack(): MusicTrack? {
        return when (activeProvider) {
            MusicProviderType.SPOTIFY -> {
                if (!isSpotifyPlaybackSessionActive()) return null
                latestSpotifyPlayback?.track?.toMusicTrack(
                    positionMs = currentSpotifyPositionMs(),
                ) ?: attachedTrack?.takeIf { it.provider == MusicProviderType.SPOTIFY }
            }
            else -> {
                youtubeMusicController.nowPlaying.value.track
                    ?: attachedTrack?.takeIf { it.provider == MusicProviderType.YOUTUBE_MUSIC }
            }
        }
    }

    @Synchronized
    private fun currentDurationMs(): Long {
        val trackDuration = currentVisibleTrack()?.durationMs ?: 0L
        if (trackDuration in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS) return trackDuration
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            val ytmDur = youtubeMusicController.nowPlaying.value.durationMs
            if (ytmDur in 1L until MusicProviderMeta.MAX_TIMELINE_DURATION_MS) return ytmDur
        }
        return 0L
    }

    @Synchronized
    private fun currentPositionMs(): Long {
        if (activeProvider == MusicProviderType.YOUTUBE_MUSIC) {
            return youtubeMusicController.nowPlaying.value.extrapolatedPositionMs(elapsedRealtimeMs())
        }
        val visible = currentVisibleTrack() ?: return 0L
        val visibleId = SpotifyTrackId.fromLink(visible.externalUrl)
        if (visibleId != null && latestSpotifyPlayback?.track?.id == visibleId) {
            return currentSpotifyPositionMs()
        }
        return stagedPositionMs
    }

    @Synchronized
    private fun currentSpotifyPositionMs(): Long {
        val live = latestSpotifyPlayback ?: return stagedPositionMs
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
                    synchronized(this@MusicProviderCoordinator) {
                        _playbackPositionMs.value = currentPositionMs()
                    }
                }
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    @Synchronized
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
            hasLiveSession = ytm.hasActiveSession && ytm.track != null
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
