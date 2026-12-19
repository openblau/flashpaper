package com.joeblau.flashpaper.core.music

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystem
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowMusicTransportControls::class, ShadowMusicWallClock::class])
class MusicControllerAndroidTest {
    private val validClientId = "1ddea407fc434d8c9262d50c5aa12cde"

    @Before
    fun resetTransport() {
        ShadowMusicTransportControls.reset()
        ShadowMusicWallClock.offsetMs = 0L
    }

    @Test
    fun youtubeMusicControlsReflectOnlySuccessfulTransportCommands() {
        val controller = youtubeMusicController()
        assertFalse(controller.nowPlaying.value.isPlaying)
        assertEquals(10_000L, controller.nowPlaying.value.positionMs)

        ShadowMusicTransportControls.failPlay = true
        controller.play()
        assertFalse(controller.nowPlaying.value.isPlaying)
        assertFalse(controller.previewStartedByFlashpaper)

        ShadowMusicTransportControls.failPlay = false
        controller.play()
        assertTrue(controller.nowPlaying.value.isPlaying)
        assertTrue(controller.previewStartedByFlashpaper)

        ShadowMusicTransportControls.failPause = true
        controller.pause()
        assertTrue(controller.nowPlaying.value.isPlaying)
        assertTrue(controller.previewStartedByFlashpaper)
        assertTrue(controller.togglePlayback())

        ShadowMusicTransportControls.failSeek = true
        assertEquals(10_000L, controller.seekTo(30_000L))
        assertEquals(10_000L, controller.nowPlaying.value.positionMs)
        assertEquals(10_000L, controller.nowPlaying.value.track?.positionMs)

        ShadowMusicTransportControls.failSeek = false
        assertEquals(30_000L, controller.seekTo(30_000L))
        assertEquals(30_000L, controller.nowPlaying.value.positionMs)
        assertEquals(30_000L, controller.nowPlaying.value.track?.positionMs)
        assertEquals(listOf("play", "seek:30000"), ShadowMusicTransportControls.commands)
    }

    @Test
    fun youtubeMusicFailedFinishAndMissingControllerDoNotInventPlaybackChanges() {
        val controller = youtubeMusicController()
        controller.play()
        ShadowMusicTransportControls.failPause = true
        controller.finishPreview()
        assertTrue(controller.nowPlaying.value.isPlaying)
        assertFalse(controller.previewStartedByFlashpaper)

        controller.stopObserving()
        val before = controller.nowPlaying.value
        assertEquals(before.positionMs, controller.seekTo(80_000L))
        assertEquals(before, controller.nowPlaying.value)
    }

    @Test
    fun youtubeMusicLauncherRejectsDestinationBeforeStartingIntent() {
        val context = RuntimeEnvironment.getApplication()
        val shadowApplication = shadowOf(context)
        assertFalse(YouTubeMusicController.openInYouTubeMusic(context, "https://evil.example/watch"))
        assertNull(shadowApplication.nextStartedActivity)

        val trackUrl = "https://music.youtube.com/watch?v=dQw4w9WgXcQ"
        assertTrue(YouTubeMusicController.openInYouTubeMusic(context, trackUrl))
        assertEquals(trackUrl, shadowApplication.nextStartedActivity.data.toString())
    }

    @Test
    fun localSpotifyPreviewSurvivesTransientPauseBeforeFinish() = runTest {
        val (bridge, mediaController) = localSpotifyBridge()
        bridge.start { }
        val trackId = SpotifyTrackId.fromRaw("11dFghVXANMlKmJXsNCbNl")!!
        val spotify = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore())
        spotify.beginPreview(trackId, deviceId = null)
        assertEquals(trackId, bridge.playingTrackId)

        shadowOf(mediaController).setPlaybackState(spotifyPlaybackState(PlaybackState.STATE_PAUSED))
        bridge.refreshState()
        assertNull(bridge.playingTrackId)
        assertEquals(trackId, bridge.currentTrackId)
        spotify.detachAppRemote(bridge)
        assertEquals(trackId, spotify.previewTrackId)

        shadowOf(mediaController).setPlaybackState(spotifyPlaybackState(PlaybackState.STATE_PLAYING))
        bridge.refreshState()
        assertEquals(trackId, spotify.previewTrackId)
        spotify.finishPreview()
        assertEquals(listOf("pause"), ShadowMusicTransportControls.commands)
        assertNull(spotify.previewTrackId)
    }

    @Test
    fun spotifyDefaultCooldownAndTokenLifetimeIgnoreWallClockRollback() = runTest {
        var tokenHits = 0
        var playerHits = 0
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty()) {
                    "/api/token" -> {
                        tokenHits++
                        MockResponse().setResponseCode(200).setBody(
                            """{"access_token":"access-$tokenHits","expires_in":120}""",
                        )
                    }
                    "/v1/me/player" -> {
                        playerHits++
                        if (playerHits == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "15")
                        } else {
                            MockResponse().setResponseCode(204)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val store = InMemorySpotifyTokenStore().apply {
                writeRefreshToken("com.joeblau.flashpaper.spotify.refresh.$validClientId", "refresh-1")
            }
            val spotify = SpotifyAuthAndApiClient(
                clientId = validClientId,
                tokenStore = store,
                accountsBaseUrl = baseUrl,
                apiBaseUrl = baseUrl,
            )

            try {
                spotify.fetchPlayback()
                fail("Expected SpotifyError.Busy on 429")
            } catch (_: SpotifyError.Busy) {
                // Expected.
            }
            assertEquals(1, tokenHits)

            ShadowMusicWallClock.offsetMs = -120_000L
            ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
            spotify.fetchPlayback()
            assertEquals(2, playerHits)
            assertEquals(1, tokenHits)

            ShadowSystemClock.advanceBy(Duration.ofSeconds(45))
            spotify.fetchPlayback()
            assertEquals(3, playerHits)
            assertEquals(2, tokenHits)
        } finally {
            server.shutdown()
        }
    }

    private fun localSpotifyBridge(): Pair<LocalMediaControllerSpotifyBridge, MediaController> {
        val context = RuntimeEnvironment.getApplication()
        val session = MediaSession(context, "synthetic-${UUID.randomUUID()}")
        val mediaController = MediaController(context, session.sessionToken)
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "spotify:track:11dFghVXANMlKmJXsNCbNl")
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Synthetic Song")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Synthetic Artist")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 100_000L)
            .build()
        shadowOf(mediaController).apply {
            setPackageName(MusicProviderMeta.SPOTIFY_PACKAGE)
            setMetadata(metadata)
            setPlaybackState(spotifyPlaybackState(PlaybackState.STATE_PLAYING))
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
        shadowOf(manager).addController(mediaController)
        return LocalMediaControllerSpotifyBridge(context) to mediaController
    }

    private fun spotifyPlaybackState(state: Int): PlaybackState = PlaybackState.Builder()
        .setState(state, 21_000L, 1f)
        .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_SEEK_TO)
        .build()

    private fun youtubeMusicController(): YouTubeMusicController {
        val context = RuntimeEnvironment.getApplication()
        val session = MediaSession(context, "synthetic-${UUID.randomUUID()}")
        val mediaController = MediaController(context, session.sessionToken)
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Synthetic Song")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Synthetic Artist")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 100_000L)
            .build()
        val playbackState = PlaybackState.Builder()
            .setState(PlaybackState.STATE_PAUSED, 10_000L, 1f)
            .setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO,
            )
            .build()
        shadowOf(mediaController).apply {
            setPackageName(MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE)
            setMetadata(metadata)
            setPlaybackState(playbackState)
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
        shadowOf(manager).addController(mediaController)
        return YouTubeMusicController(context, elapsedRealtimeProvider = { 20_000L }).apply {
            startObserving()
        }
    }
}

@Implements(MediaController.TransportControls::class)
class ShadowMusicTransportControls {
    @Implementation
    protected fun play() {
        if (failPlay) throw IllegalStateException("Synthetic play failure")
        commands.add("play")
    }

    @Implementation
    protected fun pause() {
        if (failPause) throw IllegalStateException("Synthetic pause failure")
        commands.add("pause")
    }

    @Implementation
    protected fun seekTo(positionMs: Long) {
        if (failSeek) throw IllegalStateException("Synthetic seek failure")
        commands.add("seek:$positionMs")
    }

    companion object {
        var failPlay = false
        var failPause = false
        var failSeek = false
        val commands = CopyOnWriteArrayList<String>()

        fun reset() {
            failPlay = false
            failPause = false
            failSeek = false
            commands.clear()
        }
    }
}

@Implements(System::class)
class ShadowMusicWallClock {
    companion object {
        var offsetMs = 0L

        @JvmStatic
        @Implementation
        fun currentTimeMillis(): Long = ShadowSystem.currentTimeMillis() + offsetMs

        @JvmStatic
        @Implementation
        fun nanoTime(): Long = ShadowSystem.nanoTime()
    }
}
