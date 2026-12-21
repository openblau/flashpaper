package com.joeblau.flashpaper.core.music

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class MusicIssue99RegressionTest {
    private val spotifyId = SpotifyTrackId.fromRaw("11dFghVXANMlKmJXsNCbNl")!!
    private val otherSpotifyId = SpotifyTrackId.fromRaw("4uLU6hMCjMI75M1A2tKUQC")!!
    private val clientId = "1ddea407fc434d8c9262d50c5aa12cde"

    @Test
    fun progressUsesOneMonotonicTimebaseAndFreezesAtTheExtrapolatedPausePosition() =
        runTest(StandardTestDispatcher()) {
            var nowMs = 1_000L
            val remote = Issue99SpotifyRemote()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                    "/api/token" -> tokenResponse()
                    "/v1/me/player/pause" -> MockResponse().setResponseCode(204)
                    else -> MockResponse().setResponseCode(204)
                }
            }
            server.start()
            try {
                val client = connectedClient(server, nowMs = { nowMs }, remote = remote)
                val coordinator = MusicProviderCoordinator(
                    youtubeMusicController = Issue99YouTubeController(),
                    spotifyClient = client,
                    preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                    scope = backgroundScope,
                    elapsedRealtimeMs = { nowMs },
                    ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
                )
                coordinator.onPanelOpened()
                runCurrent()
                assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })
                coordinator.onSpotifyPlaybackUpdate(spotifyPlayback(progressMs = 10_000L, isPlaying = true))

                nowMs = 2_500L
                assertFalse(coordinator.togglePlayPause())
                assertEquals(11_500L, coordinator.state.value.positionMs)

                nowMs = 5_000L
                advanceTimeBy(2_500L)
                runCurrent()
                assertEquals(11_500L, coordinator.playbackPositionMs.value)

                val clamped = spotifyId.let {
                    SpotifyTrack(id = it, title = "Track", durationMs = 100_000L)
                        .toMusicTrack(positionMs = 500_000L)
                }
                assertEquals(100_000L, clamped.positionMs)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun openingAndSwitchingProvidersRefreshesTheSelectedObservation() = runTest(UnconfinedTestDispatcher()) {
        val youtube = Issue99YouTubeController()
        val remote = Issue99SpotifyRemote()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = tokenResponse()
        }
        server.start()
        try {
            val client = connectedClient(server, remote = remote)
            val preferences = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = youtube,
                spotifyClient = client,
                preferenceStore = preferences,
                scope = backgroundScope,
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )

            coordinator.onPanelOpened()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })
            assertTrue(
                "connected=${client.isConnected}, provider=${coordinator.state.value.activeProvider}, " +
                    "factory=${remote.factoryCalls}, starts=${remote.startCalls}",
                remote.startCalls > 0,
            )

            // The panel-open path already started observation; selecting YouTube must start it again.
            val startsBeforeYouTubeSelection = youtube.startObservingCalls
            coordinator.setPreference(MusicProviderType.YOUTUBE_MUSIC)
            runCurrent()
            val startsAfterYouTubeSelection = youtube.startObservingCalls
            assertTrue(startsAfterYouTubeSelection > startsBeforeYouTubeSelection)
            assertTrue(remote.stopCalls > 0)

            coordinator.onPanelOpened()
            assertTrue(youtube.startObservingCalls > startsAfterYouTubeSelection)

            coordinator.setPreference(MusicProviderType.SPOTIFY)
            runCurrent()
            assertTrue(remote.startCalls > 0)
            assertEquals(MusicProviderType.SPOTIFY, coordinator.state.value.activeProvider)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unavailableLocalCommandFallsBackToTheWebPlayer() = runTest(UnconfinedTestDispatcher()) {
        val commands = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/v1/me/player/")) commands += path
                return when {
                    path == "/api/token" -> tokenResponse()
                    path == "/v1/me/player" -> MockResponse().setResponseCode(200)
                        .setBody(playbackJson(privateSession = false, isPlaying = false))
                    path.startsWith("/v1/me/player/") -> MockResponse().setResponseCode(204)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val remote = Issue99SpotifyRemote(sendResult = false)
            val client = connectedClient(server, remote = remote)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = Issue99YouTubeController(),
                spotifyClient = client,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                scope = backgroundScope,
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )
            coordinator.onPanelOpened()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })
            coordinator.onSpotifyPlaybackUpdate(spotifyPlayback(isPlaying = false))

            assertTrue(coordinator.togglePlayPause())
            assertTrue(commands.any { it.startsWith("/v1/me/player/play") })
            assertEquals(spotifyId.url, coordinator.state.value.track?.externalUrl)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unverifiedLocalSpotifyMetadataCannotLeakAPrivateSession() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                "/api/token" -> tokenResponse()
                "/v1/me/player" -> MockResponse().setResponseCode(200)
                    .setBody(playbackJson(privateSession = true, isPlaying = true))
                else -> MockResponse().setResponseCode(204)
            }
        }
        server.start()
        try {
            val remote = Issue99SpotifyRemote()
            val client = connectedClient(server, remote = remote)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = Issue99YouTubeController(),
                spotifyClient = client,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                scope = backgroundScope,
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )
            coordinator.onSpotifyPlaybackUpdate(spotifyPlayback(isPlaying = true))
            coordinator.setSyncEnabled(true)
            assertTrue(coordinator.state.value.syncEnabled)
            coordinator.onPanelOpened()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })

            // A new track with unknown privacy is never published before the Web API verdict.
            remote.emit(
                SpotifyAppRemoteBridge.Event.State(
                    playback = spotifyPlayback(isPlaying = true, trackId = otherSpotifyId).copy(
                        device = SpotifyDevice(isPrivateSession = null, isRestricted = false),
                    ),
                    canSeek = true,
                ),
            )
            assertNotEquals(otherSpotifyId.url, coordinator.state.value.track?.externalUrl)
            assertNotEquals(otherSpotifyId.url, coordinator.applyMusicToMetadata(PlaybackMetadata()).musicUrl)

            // The Web API reports a private session: the attachment and track are dropped.
            waitUntil { coordinator.state.value.track == null }
            assertNull(coordinator.state.value.track)
            assertFalse(coordinator.state.value.syncEnabled)
            assertNull(coordinator.applyMusicToMetadata(PlaybackMetadata()).musicTitle)

            remote.emit(
                SpotifyAppRemoteBridge.Event.State(
                    playback = spotifyPlayback(isPlaying = true).copy(
                        device = SpotifyDevice(isPrivateSession = null, isRestricted = false),
                    ),
                    canSeek = true,
                ),
            )
            assertNull(coordinator.state.value.track)
            assertNull(coordinator.applyMusicToMetadata(PlaybackMetadata()).musicTitle)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unverifiedLocalSpotifyUpdatesKeepSyncAndFollowTheWebApiVerdict() = runTest(UnconfinedTestDispatcher()) {
        val webTrack = java.util.concurrent.atomic.AtomicReference(spotifyId)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                "/api/token" -> tokenResponse()
                "/v1/me/player" -> MockResponse().setResponseCode(200)
                    .setBody(playbackJson(privateSession = false, isPlaying = true, trackId = webTrack.get()))
                else -> MockResponse().setResponseCode(204)
            }
        }
        server.start()
        try {
            val remote = Issue99SpotifyRemote()
            val client = connectedClient(server, remote = remote)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = Issue99YouTubeController(),
                spotifyClient = client,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                scope = backgroundScope,
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )
            coordinator.onSpotifyPlaybackUpdate(spotifyPlayback(isPlaying = true))
            coordinator.setSyncEnabled(true)
            assertTrue(coordinator.state.value.syncEnabled)
            coordinator.onPanelOpened()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })

            // Flashpaper's own pause comes back through the local bridge without privacy info:
            // same verified track, so it applies at once and sync stays on.
            remote.emit(
                SpotifyAppRemoteBridge.Event.State(
                    playback = spotifyPlayback(isPlaying = false).copy(
                        device = SpotifyDevice(isPrivateSession = null, isRestricted = false),
                    ),
                    canSeek = true,
                ),
            )
            assertFalse(coordinator.state.value.isPlaying)
            assertTrue(coordinator.state.value.syncEnabled)
            assertEquals(spotifyId.url, coordinator.applyMusicToMetadata(PlaybackMetadata()).musicUrl)

            // The song changes: held until the Web API confirms it is not private, then followed.
            webTrack.set(otherSpotifyId)
            remote.emit(
                SpotifyAppRemoteBridge.Event.State(
                    playback = spotifyPlayback(isPlaying = true, trackId = otherSpotifyId).copy(
                        device = SpotifyDevice(isPrivateSession = null, isRestricted = false),
                    ),
                    canSeek = true,
                ),
            )
            assertTrue(coordinator.state.value.syncEnabled)
            waitUntil { coordinator.state.value.track?.externalUrl == otherSpotifyId.url }
            assertTrue(coordinator.state.value.syncEnabled)
            assertEquals(otherSpotifyId.url, coordinator.applyMusicToMetadata(PlaybackMetadata()).musicUrl)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun savedDestinationsAndArtworkUseCanonicalProviderPolicies() {
        val youtubeId = "dQw4w9WgXcQ"
        // The launch-boundary validator used by YouTubeMusicController.openInYouTubeMusic.
        assertTrue(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/watch?v=$youtubeId"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/search?q=Song%20Artist"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://evil.example/watch?v=$youtubeId"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/redirect?u=https%3A%2F%2Fevil.example"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("http://music.youtube.com/watch?v=$youtubeId"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/watch?v=short"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl("https://music.youtube.com/?next=https%3A%2F%2Fevil.example"))

        assertTrue(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://lh3.googleusercontent.com/art"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://lh4.googleusercontent.com/art"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://yt3.ggpht.com/art"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://yt4.ggpht.com/art"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://untrusted.googleusercontent.com/art"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://untrusted.ytimg.com/art"))
        assertFalse(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://yt3.ggpht.com.evil.example/art"))

        val spotifySong = PlaybackSong.parse(
            title = "Track",
            songIdOrUrl = spotifyId.url,
            artworkUrl = "https://i.ytimg.com/art.jpg",
        )
        val youtubeSong = PlaybackSong.parse(
            title = "Track",
            songIdOrUrl = "https://music.youtube.com/watch?v=$youtubeId",
            artworkUrl = "https://i.scdn.co/art.jpg",
        )
        assertNull(spotifySong?.artworkUrl)
        assertNull(youtubeSong?.artworkUrl)
        assertNotEquals(
            "https://evil.example/destination",
            PlaybackSong.parse("Track", songIdOrUrl = "https://evil.example/destination")?.musicUrl,
        )
    }

    @Test
    fun authorizationAttemptsAreScopedPreservedAndSerialized() = runTest(UnconfinedTestDispatcher()) {
        val tokenHits = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                tokenHits.incrementAndGet()
                return tokenResponse(refreshToken = "authorized-refresh")
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val store = InMemorySpotifyTokenStore()
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = store,
                accountsBaseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
                scope = backgroundScope,
            )
            val orphan = SpotifyAuthorization(clientId = clientId, accountsBaseUrl = baseUrl)
            assertTrue(client.completeAuthorization(callback(orphan), orphan).isFailure)

            val auth = client.beginAuthorization()
            try {
                client.beginAuthorization()
                fail("Overlapping authorization must be rejected")
            } catch (_: SpotifyError.SignIn) {
            }

            val unrelated = callback(orphan)
            assertTrue(client.completeAuthorization(unrelated).isFailure)
            assertTrue(client.isConnecting.value)

            val results = coroutineScope {
                listOf(
                    async { client.completeAuthorization(callback(auth)) },
                    async { client.completeAuthorization(callback(auth)) },
                ).awaitAll()
            }
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, tokenHits.get())
            assertTrue(client.isConnected)
            assertFalse(client.isConnecting.value)
            assertTrue(client.completeAuthorization(callback(auth), auth).isFailure)

            client.disconnect()
            val cancelled = client.beginAuthorization()
            client.cancelAuthorization(cancelled)
            assertTrue(client.completeAuthorization(callback(cancelled)).isFailure)
            assertFalse(client.isConnecting.value)
            assertFalse(client.isConnected)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun disconnectDuringCredentialWriteRemainsFinalAndDeletesStoredToken() = runTest(StandardTestDispatcher()) {
        val writeStarted = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val store = Issue99TokenStore("initial-refresh", writeStarted, allowWrite)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = tokenResponse(refreshToken = "rotated-refresh")
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val dispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!
            val client = SpotifyAuthAndApiClient(
                clientId = clientId,
                tokenStore = store,
                accountsBaseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                ioDispatcher = dispatcher,
                scope = backgroundScope,
            )
            runCurrent()
            assertTrue(client.isConnected)

            val request = async { runCatching { client.fetchPlayback() } }
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { writeStarted.await(5, TimeUnit.SECONDS) })
            client.disconnect()
            allowWrite.countDown()
            runCurrent()
            assertTrue(request.await().isFailure)
            runCurrent()

            assertFalse(client.isConnected)
            assertFalse(client.connectedState.value)
            assertNull(store.readRefreshToken(store.accountKey(clientId)))
        } finally {
            allowWrite.countDown()
            server.shutdown()
        }
    }

    @Test
    fun closingPanelCancelsDelayedPlaybackStartup() = runTest(StandardTestDispatcher()) {
        var nowMs = 1_000_000L
        val tokenCalls = AtomicInteger(0)
        val playCalls = AtomicInteger(0)
        val delayedTokenStarted = CountDownLatch(1)
        val allowDelayedToken = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/v1/me/player/play")) playCalls.incrementAndGet()
                if (path == "/api/token" && tokenCalls.incrementAndGet() > 1) {
                    delayedTokenStarted.countDown()
                    allowDelayedToken.await(5, TimeUnit.SECONDS)
                }
                return when {
                    path == "/api/token" -> tokenResponse()
                    path.startsWith("/v1/me/player/play") -> MockResponse().setResponseCode(204)
                    else -> MockResponse().setResponseCode(204)
                }
            }
        }
        server.start()
        try {
            val remote = Issue99SpotifyRemote(sendResult = false)
            val client = connectedClient(server, nowMs = { nowMs }, remote = remote)
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = Issue99YouTubeController(),
                spotifyClient = client,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                scope = backgroundScope,
                elapsedRealtimeMs = { nowMs },
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )
            coordinator.onPanelOpened()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { remote.started.await(5, TimeUnit.SECONDS) })
            coordinator.onSpotifyPlaybackUpdate(spotifyPlayback(isPlaying = false))
            nowMs += 3_700_000L

            val result = async { coordinator.togglePlayPause() }
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { delayedTokenStarted.await(5, TimeUnit.SECONDS) })
            coordinator.onPanelClosed()
            allowDelayedToken.countDown()
            runCurrent()

            assertFalse(result.await())
            assertEquals(0, playCalls.get())
            assertFalse(client.previewStartedByFlashpaper)
        } finally {
            allowDelayedToken.countDown()
            server.shutdown()
        }
    }

    @Test
    fun musicServiceRedirectsAreNotFollowed() = runTest(UnconfinedTestDispatcher()) {
        val redirectTarget = MockWebServer()
        redirectTarget.enqueue(MockResponse().setResponseCode(204))
        redirectTarget.start()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                "/api/token" -> tokenResponse()
                "/v1/me/player/pause" -> MockResponse().setResponseCode(302)
                    .addHeader("Location", redirectTarget.url("/stolen-command").toString())
                else -> MockResponse().setResponseCode(204)
            }
        }
        server.start()
        try {
            val client = connectedClient(server)
            val result = runCatching { client.sendCommand(SpotifyCommand.Pause) }
            assertTrue(result.isFailure)
            assertEquals(0, redirectTarget.requestCount)
        } finally {
            server.shutdown()
            redirectTarget.shutdown()
        }
    }

    @Test
    fun permanentKeyInvalidationClearsReadStateAndRetriesWriteWithANewKey() {
        var readResets = 0
        var readAttempts = 0
        val recoveredRead = recoverSpotifyTokenRead(reset = { readResets++ }) {
            readAttempts++
            throw KeyPermanentlyInvalidatedException("invalidated")
        }
        assertNull(recoveredRead)
        assertEquals(1, readResets)
        assertEquals(1, readAttempts)

        var writeResets = 0
        var writeAttempts = 0
        val recoveredWrite = recoverSpotifyTokenWrite(reset = { writeResets++ }) {
            writeAttempts++
            if (writeAttempts == 1) throw KeyPermanentlyInvalidatedException("invalidated")
            "new-token"
        }
        assertEquals("new-token", recoveredWrite)
        assertEquals(1, writeResets)
        assertEquals(2, writeAttempts)
    }

    @Test
    fun previewOwnershipEndsWhenAnExternalPlayerTakesOver() {
        assertTrue(shouldRelinquishYouTubePreview("session-a", "session-b"))
        assertFalse(shouldRelinquishYouTubePreview("session-a", "session-a"))
        assertFalse(shouldRelinquishYouTubePreview(null, "session-b"))

        val client = SpotifyAuthAndApiClient(clientId = clientId, tokenStore = InMemorySpotifyTokenStore())
        val remote = Issue99SpotifyRemote(playingTrackId = otherSpotifyId)
        client.beginPreview(spotifyId, deviceId = null)
        client.detachAppRemote(remote)
        assertNull(client.previewTrackId)
        assertFalse(client.previewStartedByFlashpaper)
    }

    @Test
    fun concurrentProviderAndPlaybackChangesNeverPublishCrossProviderTracks() = runTest {
        val youtube = Issue99YouTubeController()
        val client = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore())
        val coordinator = MusicProviderCoordinator(
            youtubeMusicController = youtube,
            spotifyClient = client,
            preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
            scope = backgroundScope,
            ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
        )
        val invalidStates = mutableListOf<MusicPanelUiState>()
        val collector = backgroundScope.launch {
            coordinator.uiState.collect { state ->
                val provider = state.playbackState.activeProvider
                val trackProvider = state.playbackState.track?.provider
                if (trackProvider != null && trackProvider != provider) invalidStates += state
            }
        }
        coroutineScope {
            val updates = async(Dispatchers.Default) {
                repeat(200) { index ->
                    coordinator.onSpotifyPlaybackUpdate(
                        if (index % 2 == 0) spotifyPlayback(isPlaying = true) else null,
                    )
                }
            }
            val preferences = async(Dispatchers.Default) {
                repeat(200) { index ->
                    coordinator.setPreference(
                        if (index % 2 == 0) MusicProviderType.YOUTUBE_MUSIC else MusicProviderType.SPOTIFY,
                    )
                }
            }
            listOf(updates, preferences).awaitAll()
        }
        collector.cancel()
        collector.join()
        assertTrue(invalidStates.isEmpty())
    }

    private suspend fun TestScope.connectedClient(
        server: MockWebServer,
        nowMs: () -> Long = { 1_000_000L },
        remote: Issue99SpotifyRemote? = null,
    ): SpotifyAuthAndApiClient {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = SpotifyAuthAndApiClient(
            clientId = clientId,
            tokenStore = InMemorySpotifyTokenStore(),
            accountsBaseUrl = baseUrl,
            apiBaseUrl = baseUrl,
            clockMs = nowMs,
            appRemoteFactory = remote?.let { bridge ->
                { _, _ ->
                    bridge.factoryCalls++
                    bridge
                }
            },
            ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            scope = backgroundScope,
        )
        val auth = client.beginAuthorization()
        val result = client.completeAuthorization(callback(auth))
        assertTrue(result.isSuccess)
        return client
    }

    private fun callback(authorization: SpotifyAuthorization): String =
        "${SpotifyAuthorization.REDIRECT_URI}?state=${authorization.state}&code=synthetic-code"

    private fun tokenResponse(refreshToken: String = "refresh-token"): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """{"access_token":"access-token","expires_in":3600,"refresh_token":"$refreshToken"}""",
        )

    private suspend fun waitUntil(condition: () -> Boolean) = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Condition not met within 5s")
            Thread.sleep(10)
        }
    }

    private fun playbackJson(
        privateSession: Boolean,
        isPlaying: Boolean,
        trackId: SpotifyTrackId = spotifyId,
    ): String =
        """
        {
          "device":{"id":"phone","is_private_session":$privateSession,"is_restricted":false},
          "is_playing":$isPlaying,
          "progress_ms":10000,
          "item":{
            "id":"${trackId.value}",
            "name":"Synthetic Track",
            "type":"track",
            "duration_ms":100000,
            "artists":[{"name":"Synthetic Artist"}]
          }
        }
        """.trimIndent()

    private fun spotifyPlayback(
        progressMs: Long = 10_000L,
        isPlaying: Boolean,
        trackId: SpotifyTrackId = spotifyId,
    ): SpotifyPlayback =
        SpotifyPlayback(
            device = SpotifyDevice(id = "phone", isPrivateSession = false, isRestricted = false),
            item = SpotifyTrackItem(
                id = trackId.value,
                name = "Synthetic Track",
                type = "track",
                durationMs = 100_000L,
                artists = listOf(SpotifyArtist("Synthetic Artist")),
            ),
            progressMs = progressMs,
            isPlaying = isPlaying,
        )
}

private class Issue99TokenStore(
    initialToken: String,
    private val writeStarted: CountDownLatch,
    private val allowWrite: CountDownLatch,
) : SpotifyTokenStore {
    private val tokens = mutableMapOf<String, String>()

    init {
        tokens["com.joeblau.flashpaper.spotify.refresh.$clientIdPlaceholder"] = initialToken
    }

    fun accountKey(clientId: String): String = "com.joeblau.flashpaper.spotify.refresh.$clientId"

    override fun readRefreshToken(accountKey: String): String? = synchronized(tokens) { tokens[accountKey] }

    override fun writeRefreshToken(accountKey: String, refreshToken: String) {
        writeStarted.countDown()
        allowWrite.await(5, TimeUnit.SECONDS)
        synchronized(tokens) { tokens[accountKey] = refreshToken }
    }

    override fun deleteRefreshToken(accountKey: String) {
        synchronized(tokens) { tokens.remove(accountKey) }
    }

    private companion object {
        const val clientIdPlaceholder = "1ddea407fc434d8c9262d50c5aa12cde"
    }
}

private class Issue99SpotifyRemote(
    override var isConnected: Boolean = true,
    override var playingTrackId: SpotifyTrackId? = null,
    var sendResult: Boolean = true,
) : SpotifyAppRemoteBridge {
    private var listener: ((SpotifyAppRemoteBridge.Event) -> Unit)? = null
    var factoryCalls = 0
    var startCalls = 0
    var stopCalls = 0
    val started = CountDownLatch(1)
    val sentCommands = mutableListOf<SpotifyCommand>()

    override fun start(listener: (SpotifyAppRemoteBridge.Event) -> Unit) {
        startCalls++
        this.listener = listener
        started.countDown()
    }

    override fun stop() {
        stopCalls++
        listener = null
        isConnected = false
    }

    override fun refreshState() {}

    override fun send(command: SpotifyCommand): Boolean {
        sentCommands += command
        return sendResult
    }

    override fun fetchCredits(trackId: SpotifyTrackId, onResult: (title: String, artist: String) -> Unit) {}

    override fun watchPreview(onEnd: () -> Unit) {}

    override fun pauseAndDisconnect(ifPlaying: SpotifyTrackId): Boolean {
        stop()
        return true
    }

    fun emit(event: SpotifyAppRemoteBridge.Event) {
        listener?.invoke(event)
    }
}

private class Issue99YouTubeController : YouTubeMusicControlling {
    private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()
    override val isInstalled: Boolean = true
    override val hasNotificationAccess: Boolean = true
    override val isOtherAudioPlaying: Boolean = false
    override var previewStartedByFlashpaper: Boolean = false
    var startObservingCalls = 0
    var stopObservingCalls = 0

    override fun startObserving() {
        startObservingCalls++
    }

    override fun stopObserving() {
        stopObservingCalls++
    }

    override fun refreshNowPlaying() {}
    override fun play() {
        previewStartedByFlashpaper = true
        _nowPlaying.value = _nowPlaying.value.copy(isPlaying = true)
    }

    override fun pause() {
        previewStartedByFlashpaper = false
        _nowPlaying.value = _nowPlaying.value.copy(isPlaying = false)
    }

    override fun togglePlayback(): Boolean {
        if (_nowPlaying.value.isPlaying) pause() else play()
        return _nowPlaying.value.isPlaying
    }

    override fun seekTo(positionMs: Long): Long {
        val duration = _nowPlaying.value.durationMs
        val result = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        _nowPlaying.value = _nowPlaying.value.copy(positionMs = result)
        return result
    }

    override fun rewindFiveSeconds(): Long = seekTo(_nowPlaying.value.positionMs - 5_000L)

    override fun finishPreview() {
        if (previewStartedByFlashpaper) pause()
    }

    override fun releasePreviewOwnership() {
        previewStartedByFlashpaper = false
    }

    override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean = true
}
