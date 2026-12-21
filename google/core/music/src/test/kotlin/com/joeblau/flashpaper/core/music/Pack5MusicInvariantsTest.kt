package com.joeblau.flashpaper.core.music

import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class Pack5MusicInvariantsTest {

    private val clientId = "1ddea407fc434d8c9262d50c5aa12cde"
    private val trackId = SpotifyTrackId.fromRaw("6GyFP1nfCDB8lbD2bG0Hq9")!!

    private fun playbackJson(id: String = trackId.value, title: String = "Midnight City", playing: Boolean = true): String =
        """
        {
          "device": {"id": "dev-1", "is_private_session": false, "is_restricted": false},
          "is_playing": $playing,
          "progress_ms": 15000,
          "item": {
            "id": "$id",
            "name": "$title",
            "type": "track",
            "duration_ms": 240000,
            "artists": [{"name": "M83"}]
          }
        }
        """.trimIndent()

    @Test
    fun f244_keystoreTokenRecoveryHandlesAllGeneralSecurityAndProviderExceptions() {
        val exceptions = listOf(
            UnrecoverableKeyException("corrupt"),
            InvalidKeyException("invalid"),
            KeyStoreException("keystore"),
            ProviderException("oem-keymint"),
        )
        for (ex in exceptions) {
            var readResets = 0
            val readResult = recoverSpotifyTokenRead(reset = { readResets++ }) { throw ex }
            assertNull(readResult)
            assertEquals("Expected read reset for ${ex.javaClass.simpleName}", 1, readResets)

            var writeResets = 0
            var writeAttempts = 0
            val writeResult = recoverSpotifyTokenWrite(reset = { writeResets++ }) {
                writeAttempts++
                if (writeAttempts == 1) throw ex
                "recovered"
            }
            assertEquals("recovered", writeResult)
            assertEquals("Expected write reset for ${ex.javaClass.simpleName}", 1, writeResets)
            assertEquals(2, writeAttempts)
        }
    }

    @Test
    fun f228_retryAfterIsStrictlyBoundedAndClearedOnDisconnect() = runTest {
        // Pure parser checks: clamping, non-digit fallback, and Long overflow safety.
        assertEquals(30L, parseSpotifyRetryAfterSeconds(null))
        assertEquals(30L, parseSpotifyRetryAfterSeconds("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertEquals(30L, parseSpotifyRetryAfterSeconds("-5"))
        assertEquals(1L, parseSpotifyRetryAfterSeconds("0"))
        assertEquals(12L, parseSpotifyRetryAfterSeconds("12"))
        assertEquals(300L, parseSpotifyRetryAfterSeconds("86400"))
        assertEquals(300L, parseSpotifyRetryAfterSeconds("9223372036854775807999999"))

        val server = MockWebServer()
        var playerCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/api/token") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"access_token":"tok_${playerCalls}","expires_in":3600,"refresh_token":"ref_ok"}""")
                request.path?.startsWith("/v1/me/player") == true -> {
                    playerCalls++
                    if (playerCalls == 1) {
                        MockResponse().setResponseCode(429).addHeader("Retry-After", "9223372036854775")
                    } else {
                        MockResponse().setResponseCode(200).setBody(playbackJson())
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            var nowMs = 1_000L
            val tokenStore = InMemorySpotifyTokenStore().apply {
                writeRefreshToken(KeystoreSpotifyTokenStore.legacyUnscopedKey(clientId), "ref_initial")
            }
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = tokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
                clockMs = { nowMs },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            // First call gets 429 with huge Retry-After -> clamped to 300s (no overflow).
            val firstError = runCatching { client.fetchPlayback() }.exceptionOrNull()
            assertEquals(SpotifyError.Busy, firstError)

            // 100s later still throttled...
            nowMs += 100_000L
            assertEquals(SpotifyError.Busy, runCatching { client.fetchPlayback() }.exceptionOrNull())

            // ...but disconnecting clears retryAfterElapsedMs so a fresh session is NOT locked out!
            client.disconnect()
            // Re-seed token on a fresh account transition or reconnect: test via syncAccount!
            tokenStore.writeRefreshToken(KeystoreSpotifyTokenStore.scopedAccountKey(clientId, "userB"), "ref_b")
            val scopedClient = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = tokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
                clockMs = { nowMs },
                ioDispatcher = StandardTestDispatcher(testScheduler),
                accountUidProvider = { "userB" },
            )
            val playback = scopedClient.fetchPlayback()
            assertNotNull("Fresh session must not be locked out by prior 429", playback?.track)

            // Also verify original client unblocks right after 300s (bounded cap, never 24h/overflow).
            val secondTokenStore = InMemorySpotifyTokenStore().apply {
                writeRefreshToken(KeystoreSpotifyTokenStore.legacyUnscopedKey(clientId), "ref_initial")
            }
            playerCalls = 0
            nowMs = 1_000L
            val boundedClient = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = secondTokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
                clockMs = { nowMs },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            assertEquals(SpotifyError.Busy, runCatching { boundedClient.fetchPlayback() }.exceptionOrNull())
            nowMs += 300_001L
            assertNotNull(boundedClient.fetchPlayback()?.track)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun f133_disconnectAndAccountResetRejectStaleSpotifyPlaybackAndPreviewCommits() = runTest(UnconfinedTestDispatcher()) {
        val playerRequestEntered = CountDownLatch(1)
        val releasePlayerResponse = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/api/token") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"access_token":"tok_1","expires_in":3600}""")
                request.path?.startsWith("/v1/me/player") == true -> {
                    playerRequestEntered.countDown()
                    releasePlayerResponse.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody(playbackJson(title = "Leaked Track"))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val tokenStore = InMemorySpotifyTokenStore().apply {
                writeRefreshToken(KeystoreSpotifyTokenStore.legacyUnscopedKey(clientId), "ref_1")
            }
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = tokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
            )
            val prefs = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = StubYouTubeController(),
                spotifyClient = client,
                preferenceStore = prefs,
                spotifyInstalledProvider = { true },
                scope = backgroundScope,
            )

            val genBeforeDisconnect = client.sessionGeneration
            val inFlightRefresh = async(Dispatchers.IO) { coordinator.refreshSpotifyPlayback() }
            assertTrue(playerRequestEntered.await(5, TimeUnit.SECONDS))

            // Account switch / disconnect happens while HTTP response is in flight!
            coordinator.resetForAccountTransition(disconnectSpotify = true)
            releasePlayerResponse.countDown()
            runCatching { inFlightRefresh.await() }
            advanceUntilIdle()

            // Stale playback MUST NOT resurrect, sync cannot enable, and metadata carries zero music!
            assertFalse(client.isConnected)
            assertNull(coordinator.state.value.track)
            coordinator.setSyncEnabled(true)
            assertFalse(coordinator.state.value.syncEnabled)
            val meta = coordinator.applyMusicToMetadata(PlaybackMetadata())
            assertNull(meta.musicTitle)

            // beginPreview with stale generation or while disconnected MUST be rejected.
            assertFalse(client.beginPreview(trackId, "dev-1", expectedGeneration = genBeforeDisconnect))
            assertFalse(client.beginPreview(trackId, "dev-1"))
            assertNull(client.previewTrackId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun f134_nullLocalSpotifyBridgeStateFallsBackToWebApiDiscovery() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/api/token") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"access_token":"tok_1","expires_in":3600}""")
                request.path?.startsWith("/v1/me/player") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody(playbackJson(title = "Connect Speaker Song"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val nullLocalRemote = object : SpotifyAppRemoteBridge {
                private var cb: ((SpotifyAppRemoteBridge.Event) -> Unit)? = null
                override val isConnected: Boolean = true
                override val playingTrackId: SpotifyTrackId? = null
                override fun start(listener: (SpotifyAppRemoteBridge.Event) -> Unit) {
                    cb = listener
                    // Local MediaController exists but has no canonical Spotify track ID (e.g. Spotify Connect).
                    listener(SpotifyAppRemoteBridge.Event.State(playback = null, canSeek = false))
                }
                override fun stop() { cb = null }
                override fun refreshState() {
                    cb?.invoke(SpotifyAppRemoteBridge.Event.State(playback = null, canSeek = false))
                }
                override fun send(command: SpotifyCommand): Boolean = false
                override fun fetchCredits(trackId: SpotifyTrackId, onResult: (title: String, artist: String) -> Unit) = Unit
                override fun watchPreview(onEnd: () -> Unit) = Unit
                override fun pauseAndDisconnect(ifPlaying: SpotifyTrackId): Boolean = false
            }
            val tokenStore = InMemorySpotifyTokenStore().apply {
                writeRefreshToken(KeystoreSpotifyTokenStore.legacyUnscopedKey(clientId), "ref_1")
            }
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = tokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
                appRemoteFactory = { _, _ -> nullLocalRemote },
            )
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = StubYouTubeController(),
                spotifyClient = client,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                spotifyInstalledProvider = { true },
                scope = backgroundScope,
            )

            coordinator.onPanelOpened()
            val deadline = System.currentTimeMillis() + 5_000L
            while (coordinator.state.value.track?.title != "Connect Speaker Song" && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals("Connect Speaker Song", coordinator.state.value.track?.title)
            coordinator.onPanelClosed()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun f245_finishPreviewFallsBackToWebApiWhenLocalBridgeReturnsFalse() = runTest {
        val pauseRequested = CompletableDeferred<Unit>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.startsWith("/api/token") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"access_token":"tok_1","expires_in":3600}""")
                request.path?.startsWith("/v1/me/player/pause") == true -> {
                    pauseRequested.complete(Unit)
                    MockResponse().setResponseCode(204)
                }
                request.path?.startsWith("/v1/me/player") == true -> MockResponse()
                    .setResponseCode(200)
                    .setBody(playbackJson(playing = true))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val tokenStore = InMemorySpotifyTokenStore().apply {
                writeRefreshToken(KeystoreSpotifyTokenStore.legacyUnscopedKey(clientId), "ref_1")
            }
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = tokenStore,
                accountsBaseUrl = server.url("/").toString(),
                apiBaseUrl = server.url("/").toString(),
            )
            val unconfirmedRemote = object : SpotifyAppRemoteBridge {
                override val isConnected: Boolean = true
                override val playingTrackId: SpotifyTrackId? = null
                override val currentTrackId: SpotifyTrackId = trackId
                override fun start(listener: (SpotifyAppRemoteBridge.Event) -> Unit) = Unit
                override fun stop() = Unit
                override fun refreshState() = Unit
                override fun send(command: SpotifyCommand): Boolean = true
                override fun fetchCredits(trackId: SpotifyTrackId, onResult: (title: String, artist: String) -> Unit) = Unit
                override fun watchPreview(onEnd: () -> Unit) = Unit
                override fun pauseAndDisconnect(ifPlaying: SpotifyTrackId): Boolean = false
            }

            assertTrue(client.beginPreview(trackId, "dev-1"))
            client.detachAppRemote(unconfirmedRemote)
            client.finishPreview()

            assertTrue("finishPreview must fall back to Web API pause when local bridge cannot confirm pause", pauseRequested.isCompleted)
        } finally {
            server.shutdown()
        }
    }

    private class StubYouTubeController : YouTubeMusicControlling {
        private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
        override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()
        override val isInstalled: Boolean = false
        override val hasNotificationAccess: Boolean = false
        override val isOtherAudioPlaying: Boolean = false
        override val previewStartedByFlashpaper: Boolean = false
        override fun startObserving() = Unit
        override fun stopObserving() = Unit
        override fun refreshNowPlaying() = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun togglePlayback(): Boolean = false
        override fun seekTo(positionMs: Long): Long = 0L
        override fun rewindFiveSeconds(): Long = 0L
        override fun finishPreview() = Unit
        override fun releasePreviewOwnership() = Unit
        override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean = false
    }
}
