package com.joeblau.flashpaper.core.music

import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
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
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class MusicProviderAndSpotifyTest {

    private val sampleSpotifyId = "11dFghVXANMlKmJXsNCbNl"
    private val secondSpotifyId = "4uLU6hMCjMI75M1A2tKUQC"
    private val sampleYouTubeId = "dQw4w9WgXcQ"
    private val validClientId = "1ddea407fc434d8c9262d50c5aa12cde"

    // --- 1. Automatic Provider Resolution & Overrides ---

    @Test
    fun automaticProviderResolutionPrioritizesActiveYouTubeMusicThenSpotify() {
        // Active YouTube Music playback always wins under Automatic
        assertEquals(
            MusicProviderType.YOUTUBE_MUSIC,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = true,
                spotifyConnected = true,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
                otherAudioPlaying = true,
            ),
        )

        // Connected Spotify wins when YouTube Music is idle
        assertEquals(
            MusicProviderType.SPOTIFY,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = false,
                spotifyConnected = true,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
            ),
        )

        // Default is YouTube Music when neither is playing and Spotify isn't connected
        assertEquals(
            MusicProviderType.YOUTUBE_MUSIC,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = false,
                spotifyConnected = false,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
            ),
        )

        // Spotify wins when YouTube Music is not installed and Spotify is installed
        assertEquals(
            MusicProviderType.SPOTIFY,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = false,
                spotifyConnected = false,
                youtubeMusicInstalled = false,
                spotifyInstalled = true,
            ),
        )

        // Other audio offers Spotify ONLY when Spotify is installed
        assertEquals(
            MusicProviderType.SPOTIFY,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = false,
                spotifyConnected = false,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
                otherAudioPlaying = true,
            ),
        )
        assertEquals(
            MusicProviderType.YOUTUBE_MUSIC,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.AUTOMATIC,
                youtubeMusicPlaying = false,
                spotifyConnected = false,
                youtubeMusicInstalled = true,
                spotifyInstalled = false,
                otherAudioPlaying = true,
            ),
        )

        // Explicit preferences always override playback/connection state
        assertEquals(
            MusicProviderType.YOUTUBE_MUSIC,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.YOUTUBE_MUSIC,
                youtubeMusicPlaying = false,
                spotifyConnected = true,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
            ),
        )
        assertEquals(
            MusicProviderType.SPOTIFY,
            MusicProviderCoordinator.resolveProvider(
                preference = MusicProviderType.SPOTIFY,
                youtubeMusicPlaying = true,
                spotifyConnected = false,
                youtubeMusicInstalled = true,
                spotifyInstalled = true,
            ),
        )
    }

    @Test
    fun automaticKeepsStickySelectionWhileSyncEnabledAndClearsOnPreferenceChange() =
        runTest(UnconfinedTestDispatcher()) {
            val ytm = FakeYouTubeMusicController(isInstalled = true)
            val store = InMemorySpotifyTokenStore().apply {
                writeRefreshToken("com.joeblau.flashpaper.spotify.refresh.$validClientId", "saved-refresh")
            }
            val spotify = SpotifyAuthAndApiClient(clientId = validClientId, tokenStore = store)
            val prefStore = InMemoryMusicPreferenceStore(MusicProviderType.AUTOMATIC)

            ytm.setNowPlaying(
                track = MusicTrack(
                    title = "Midnight City",
                    artist = "M83",
                    externalUrl = "https://music.youtube.com/watch?v=$sampleYouTubeId",
                    provider = MusicProviderType.YOUTUBE_MUSIC,
                    durationMs = 243_000L,
                ),
                isPlaying = true,
                positionMs = 12_000L,
            )

            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = ytm,
                spotifyClient = spotify,
                preferenceStore = prefStore,
                spotifyInstalledProvider = { true },
                scope = backgroundScope,
            )

            assertEquals(MusicProviderType.YOUTUBE_MUSIC, coordinator.state.value.activeProvider)
            coordinator.setSyncEnabled(true)
            assertTrue(coordinator.state.value.syncEnabled)

            // Even if YouTube Music pauses while Spotify is connected, sticky sync keeps YouTube Music
            ytm.pause()
            assertEquals(MusicProviderType.YOUTUBE_MUSIC, coordinator.computeCurrentProvider())
            assertEquals(MusicProviderType.YOUTUBE_MUSIC, coordinator.state.value.activeProvider)

            // Switching provider explicitly clears the prior attachment so no stale song leaks
            coordinator.setPreference(MusicProviderType.SPOTIFY)
            assertFalse(coordinator.state.value.syncEnabled)
            assertEquals(MusicProviderType.SPOTIFY, coordinator.state.value.activeProvider)
        }

    // --- 2. PKCE Verifier, S256 Challenge & Callback Verification ---

    @Test
    fun pkceChallengeMatchesRfc7636VectorAndCallbackValidationIsStrict() {
        // RFC 7636 Appendix B test vector (exact parity with FlashpaperTests.swift:3438)
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            SpotifyAuthorization.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )

        val auth = SpotifyAuthorization(clientId = validClientId)
        assertEquals(64, auth.verifier.length)
        assertTrue(auth.verifier.all { it in '0'..'9' || it in 'a'..'f' })

        val authorizeUrl = auth.buildAuthorizeUrl()
        assertTrue(authorizeUrl.startsWith("https://accounts.spotify.com/authorize?"))
        assertTrue(authorizeUrl.contains("client_id=$validClientId"))
        assertTrue(authorizeUrl.contains("response_type=code"))
        assertTrue(authorizeUrl.contains("code_challenge_method=S256"))
        assertTrue(authorizeUrl.contains("code_challenge=${auth.codeChallenge}"))
        assertTrue(authorizeUrl.contains("redirect_uri=com.joeblau.flashpaper.spotify%3A%2F%2Fcallback"))

        val redirect = SpotifyAuthorization.REDIRECT_URI
        assertTrue(SpotifyAuthorization.isCallbackUri("$redirect?code=example&state=example"))
        assertFalse(SpotifyAuthorization.isCallbackUri("$redirect.invalid?code=example"))
        assertFalse(SpotifyAuthorization.isCallbackUri("$redirect/other?code=example"))
        assertFalse(SpotifyAuthorization.isCallbackUri("https://example.com/callback?code=example"))

        assertEquals(
            "valid-code",
            auth.extractCodeFromCallback("$redirect?state=${auth.state}&code=valid-code"),
        )

        val badCallbacks = listOf(
            "$redirect?state=wrong-state&code=valid",
            "$redirect?state=${auth.state}&error=access_denied",
            "$redirect/different?state=${auth.state}&code=valid",
            "$redirect?state=${auth.state}&code=",
            "$redirect?state=${auth.state}&code=a&code=b",
        )
        for (bad in badCallbacks) {
            try {
                auth.extractCodeFromCallback(bad)
                fail("Expected SpotifyError.SignIn for callback: $bad")
            } catch (_: SpotifyError.SignIn) {
                // expected
            }
        }

        // Token form encoding must escape '+' as '%2B' and '&' as '%26'
        assertEquals(
            "code=test%2Bcode%26more",
            SpotifyAuthorization.buildTokenFormBody(mapOf("code" to "test+code&more")),
        )
    }

    // --- 3. Canonical Spotify & YouTube Music URL Parsing & Security ---

    @Test
    fun canonicalSpotifyAndYouTubeTrackParsersRejectUntrustedUrls() {
        val expectedSpotify = SpotifyTrackId.fromRaw(sampleSpotifyId)
        assertNotNull(expectedSpotify)

        val validSpotifyLinks = listOf(
            "spotify:track:$sampleSpotifyId",
            "  https://open.spotify.com/track/$sampleSpotifyId?si=ignored  ",
            "https://open.spotify.com/intl-es/track/$sampleSpotifyId",
        )
        for (link in validSpotifyLinks) {
            assertEquals("Expected valid Spotify link: $link", expectedSpotify, SpotifyTrackId.fromLink(link))
        }

        val invalidSpotifyLinks = listOf(
            "spotify:track:1",
            "spotify:track:$sampleSpotifyId/",
            "https://open.spotify.com/artist/$sampleSpotifyId",
            "https://open.spotify.com/track/$sampleSpotifyId/extra",
            "https://open.spotify.com@evil.example/track/$sampleSpotifyId",
            "https://open.spotify.com.evil.example/track/$sampleSpotifyId",
            "http://open.spotify.com/track/$sampleSpotifyId",
            "https://open.spotify.com:8443/track/$sampleSpotifyId",
        )
        for (link in invalidSpotifyLinks) {
            assertNull("Expected invalid Spotify link: $link", SpotifyTrackId.fromLink(link))
        }

        val expectedYouTube = YouTubeMusicTrackId.fromRaw(sampleYouTubeId)
        assertNotNull(expectedYouTube)

        val validYouTubeLinks = listOf(
            "https://music.youtube.com/watch?v=$sampleYouTubeId",
            "https://music.youtube.com/watch?v=$sampleYouTubeId&list=RDAMVM$sampleYouTubeId",
            "https://www.youtube.com/watch?v=$sampleYouTubeId&feature=share",
            "https://youtube.com/watch?v=$sampleYouTubeId",
            "https://m.youtube.com/watch?v=$sampleYouTubeId",
            "https://youtu.be/$sampleYouTubeId?si=xyz123",
            "ytmusic:track:$sampleYouTubeId",
        )
        for (link in validYouTubeLinks) {
            assertEquals("Expected valid YouTube link: $link", expectedYouTube, YouTubeMusicTrackId.fromLink(link))
        }

        val invalidYouTubeLinks = listOf(
            "https://music.youtube.com/watch?v=short",
            "https://music.youtube.com/playlist?list=PL1234567890",
            "https://youtu.be/$sampleYouTubeId/extra",
            "https://music.youtube.com@evil.example/watch?v=$sampleYouTubeId",
            "https://music.youtube.com.evil.example/watch?v=$sampleYouTubeId",
            "http://music.youtube.com/watch?v=$sampleYouTubeId",
            "ytmusic:track:invalid!",
        )
        for (link in invalidYouTubeLinks) {
            assertNull("Expected invalid YouTube link: $link", YouTubeMusicTrackId.fromLink(link))
        }

        // PlaybackSong security & cross-platform destinations
        val spotifySong = PlaybackSong.parse("Cut To The Feeling", "Carly Rae Jepsen", "spotify:track:$sampleSpotifyId")
        assertNotNull(spotifySong)
        assertEquals("https://open.spotify.com/track/$sampleSpotifyId", spotifySong!!.musicUrl)
        assertTrue(spotifySong.isSpotify)

        val ytSong = PlaybackSong.parse("Never Gonna Give You Up", "Rick Astley", "https://youtu.be/$sampleYouTubeId")
        assertNotNull(ytSong)
        assertEquals("https://music.youtube.com/watch?v=$sampleYouTubeId", ytSong!!.musicUrl)
        assertFalse(ytSong.isSpotify)

        // Malformed spotify: / ytmusic: URIs and blank titles must be rejected
        assertNull(PlaybackSong.parse("Song", null, "spotify:track:invalid"))
        assertNull(PlaybackSong.parse("Song", null, "ytmusic:track:bad"))
        assertNull(PlaybackSong.parse("   ", "Artist", null))

        // Unrecognized/arbitrary URLs or iOS catalog IDs fall back safely to escaped YouTube Music search
        val escapedSong = PlaybackSong.parse("A+B & C", "X #2", "https://evil.example/phish")
        assertNotNull(escapedSong)
        assertEquals(
            "https://music.youtube.com/search?q=A%2BB%20%26%20C%20X%20%232",
            escapedSong!!.musicUrl,
        )

        // Artwork host allowlists
        assertTrue(MusicUrlSecurity.isAllowedSpotifyArtworkUrl("https://i.scdn.co/image/ab67616d00001e02"))
        assertTrue(MusicUrlSecurity.isAllowedYouTubeArtworkUrl("https://i.ytimg.com/vi/$sampleYouTubeId/hqdefault.jpg"))
        assertFalse(MusicUrlSecurity.isAllowedSpotifyArtworkUrl("http://i.scdn.co/image/insecure"))
        assertFalse(MusicUrlSecurity.isAllowedArtworkUrl("https://evil.example/cover.jpg"))
    }

    // --- 4. Spotify OAuth, Web API & oEmbed via MockWebServer ---

    @Test
    fun spotifyWebApiTokenRotationCommandsErrorsAndPublicOEmbedViaMockWebServer() = runTest {
        val recordedCommands = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/token" -> {
                        val body = request.body.readUtf8()
                        if (body.contains("refresh_token=revoked")) {
                            MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"access_token":"access-1","expires_in":3600,"refresh_token":"rotated-refresh"}""",
                            )
                        }
                    }

                    path == "/v1/me/player" -> {
                        if (request.getHeader("Authorization") != "Bearer access-1") {
                            MockResponse().setResponseCode(401)
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "device":{"id":"phone","is_private_session":false,"is_restricted":false},
                                  "is_playing":true,
                                  "progress_ms":34000,
                                  "item":{
                                    "id":"$sampleSpotifyId",
                                    "name":"Cut To The Feeling",
                                    "type":"track",
                                    "duration_ms":207959,
                                    "artists":[{"name":"Carly Rae Jepsen"},{"name":"Guest"}],
                                    "album":{"name":"E-MO-TION","images":[
                                      {"url":"https://i.scdn.co/image/large"},
                                      {"url":"https://i.scdn.co/image/medium"}
                                    ]}
                                  }
                                }
                                """.trimIndent(),
                            )
                        }
                    }

                    path.startsWith("/v1/me/player/pause") -> {
                        recordedCommands.add("pause")
                        MockResponse().setResponseCode(204)
                    }

                    path.startsWith("/v1/me/player/play") -> {
                        val body = request.body.readUtf8()
                        if (body.contains(secondSpotifyId)) {
                            MockResponse().setResponseCode(403)
                        } else {
                            recordedCommands.add("play:$body")
                            MockResponse().setResponseCode(204)
                        }
                    }

                    path.startsWith("/v1/me/player/seek?position_ms=7000") -> {
                        MockResponse().setResponseCode(403)
                    }

                    path.startsWith("/v1/me/player/seek") -> {
                        recordedCommands.add("seek:$path")
                        MockResponse().setResponseCode(204)
                    }

                    path.startsWith("/oembed?") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"title":"Public Preview","author_name":"Indie Artist","thumbnail_url":"https://i.scdn.co/image/thumb"}""",
                        )
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val store = InMemorySpotifyTokenStore()
            val accountKey = "com.joeblau.flashpaper.spotify.refresh.$validClientId"
            store.writeRefreshToken(accountKey, "initial-refresh")

            val client = SpotifyAuthAndApiClient(
                clientId = validClientId,
                tokenStore = store,
                accountsBaseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                oEmbedBaseUrl = baseUrl,
            )
            assertTrue(client.isConfigured)
            assertTrue(client.isConnected)

            // Fetch playback triggers refresh & rotates refresh token into store
            val playback = client.fetchPlayback()
            assertNotNull(playback)
            assertEquals(sampleSpotifyId, playback!!.track!!.id.value)
            assertEquals("Carly Rae Jepsen, Guest", playback.track!!.artist)
            assertEquals("https://i.scdn.co/image/medium", playback.track!!.artworkUrl)
            assertEquals("rotated-refresh", store.readRefreshToken(accountKey))

            // Remote transport commands
            client.sendCommand(SpotifyCommand.Pause)
            client.sendCommand(SpotifyCommand.Seek(5_000L))
            client.sendCommand(SpotifyCommand.Play)
            client.sendCommand(SpotifyCommand.Start(SpotifyTrackId.fromRaw(sampleSpotifyId)!!, positionMs = 21_000L))
            assertTrue(recordedCommands.contains("pause"))
            assertTrue(recordedCommands.any { it.startsWith("seek:/v1/me/player/seek?position_ms=5000") })
            assertTrue(recordedCommands.any { it.contains(""""position_ms":21000""") })

            // 403 maps to SpotifyError.Restricted without disconnecting the account
            try {
                client.sendCommand(SpotifyCommand.Start(SpotifyTrackId.fromRaw(secondSpotifyId)!!))
                fail("Expected SpotifyError.Restricted")
            } catch (_: SpotifyError.Restricted) {
                assertTrue(client.isConnected)
            }
            try {
                client.sendCommand(SpotifyCommand.Seek(7_000L))
                fail("Expected SpotifyError.Restricted")
            } catch (_: SpotifyError.Restricted) {
                assertTrue(client.isConnected)
            }

            // Disconnect deletes token and blocks further Web API commands
            client.disconnect()
            assertFalse(client.isConnected)
            assertNull(store.readRefreshToken(accountKey))
            try {
                client.sendCommand(SpotifyCommand.Pause)
                fail("Expected SpotifyError.SignIn after disconnect")
            } catch (_: SpotifyError.SignIn) {
                // expected
            }

            // Public Spotify oEmbed works WITHOUT a connected account or configured clientId
            val unauthenticatedClient = SpotifyAuthAndApiClient(
                clientId = "",
                tokenStore = InMemorySpotifyTokenStore(),
                oEmbedBaseUrl = baseUrl,
            )
            assertFalse(unauthenticatedClient.isConnected)
            val oEmbedTrack = unauthenticatedClient.preview(SpotifyTrackId.fromRaw(sampleSpotifyId)!!)
            assertEquals("Public Preview", oEmbedTrack.title)
            assertEquals("Indie Artist", oEmbedTrack.artist)
            assertEquals("https://open.spotify.com/track/$sampleSpotifyId", oEmbedTrack.id.url)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun spotifyPrivateSessionAndPodcastEpisodesAreExcluded() {
        val privatePlayback = SpotifyPlayback(
            device = SpotifyDevice(isPrivateSession = true, isRestricted = false),
            item = SpotifyTrackItem(
                id = sampleSpotifyId,
                name = "Secret Song",
                type = "track",
                durationMs = 180_000L,
                artists = listOf(SpotifyArtist("Artist")),
            ),
            progressMs = 5_000L,
            isPlaying = true,
        )
        assertNull(privatePlayback.track)

        val episodePlayback = SpotifyPlayback(
            device = SpotifyDevice(isPrivateSession = false, isRestricted = false),
            item = SpotifyTrackItem(
                id = sampleSpotifyId,
                name = "Podcast Episode",
                type = "episode",
                durationMs = 1_800_000L,
            ),
            progressMs = 10_000L,
            isPlaying = true,
        )
        assertNull(episodePlayback.track)
    }

    // --- 5. YouTube Music oEmbed Parsing via MockWebServer ---

    @Test
    fun youtubeMusicOEmbedParsesMetadataAndStripsTopicSuffix() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "title": "Midnight City",
                  "author_name": "M83 - Topic",
                  "thumbnail_url": "https://i.ytimg.com/vi/$sampleYouTubeId/hqdefault.jpg"
                }
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val client = YouTubeMusicOEmbedClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
            )
            val track = client.fetchTrack("https://music.youtube.com/watch?v=$sampleYouTubeId")
            assertEquals("Midnight City", track.title)
            assertEquals("M83", track.artist)
            assertEquals("https://i.ytimg.com/vi/$sampleYouTubeId/hqdefault.jpg", track.artworkUrl)
            assertEquals("https://music.youtube.com/watch?v=$sampleYouTubeId", track.externalUrl)
            assertEquals(MusicProviderType.YOUTUBE_MUSIC, track.provider)
            assertTrue(track.isPinnedLink)

            val req = server.takeRequest()
            assertTrue(req.path!!.startsWith("/oembed?"))
            assertTrue(req.path!!.contains("format=json"))
        } finally {
            server.shutdown()
        }
    }

    // --- 6. 5-Second Rewind Clamping & Time Formatting ---

    @Test
    fun rewindFiveSecondsClampsAtZeroAndFormattingFloorsSeconds() =
        runTest(UnconfinedTestDispatcher()) {
            val ytm = FakeYouTubeMusicController()
            val spotify = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore())
            val haptics = RecordingHapticsEngine()

            ytm.setNowPlaying(
                track = MusicTrack(
                    title = "Song",
                    artist = "Artist",
                    externalUrl = "https://music.youtube.com/watch?v=$sampleYouTubeId",
                    provider = MusicProviderType.YOUTUBE_MUSIC,
                    durationMs = 158_000L,
                ),
                isPlaying = false,
                positionMs = 63_000L,
            )

            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = ytm,
                spotifyClient = spotify,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.YOUTUBE_MUSIC),
                haptics = haptics,
                scope = backgroundScope,
            )

            assertEquals("1:03", MusicTimeFormatter.formatMinuteSecond(63_900L))
            assertEquals("2:38", MusicTimeFormatter.formatMinuteSecond(158_000L))
            assertEquals("0:03", MusicTimeFormatter.formatMinuteSecond(3_000L))

            // 63s -> 58s
            val afterFirstRewind = coordinator.rewind5Seconds()
            assertEquals(58_000L, afterFirstRewind)
            assertEquals(58_000L, coordinator.state.value.positionMs)

            // Seek to 3s, then rewind 5s -> clamps cleanly to 0ms
            coordinator.seekTo(3_000L)
            assertEquals(3_000L, coordinator.state.value.positionMs)
            val afterClamp = coordinator.rewind5Seconds()
            assertEquals(0L, afterClamp)
            assertEquals(0L, coordinator.state.value.positionMs)

            // Seek past duration -> clamps to durationMs
            val clampedHigh = coordinator.seekTo(999_000L)
            assertEquals(158_000L, clampedHigh)
            assertTrue(haptics.cues.contains(HapticCue.SELECTION))

            // Live position extrapolation clamps at duration
            assertEquals(
                158_000L,
                YouTubeMusicNowPlaying.computeLivePositionMs(
                    basePositionMs = 155_000L,
                    lastPositionUpdateTimeMs = 1_000L,
                    playbackSpeed = 1f,
                    isPlaying = true,
                    durationMs = 158_000L,
                    nowElapsedRealtimeMs = 10_000L,
                ),
            )
        }

    // --- 7. Pinned Link Precedence Over Now Playing & Use Now Playing ---

    @Test
    fun pinnedLinkTakesPrecedenceOverNowPlayingUntilUseNowPlayingCalled() =
        runTest(UnconfinedTestDispatcher()) {
            val server = MockWebServer()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"title":"Pinned Song","author_name":"Pinned Artist","thumbnail_url":"https://i.scdn.co/image/pinned"}""",
                ),
            )
            server.start()
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val spotify = SpotifyAuthAndApiClient(
                    clientId = "",
                    tokenStore = InMemorySpotifyTokenStore(),
                    oEmbedBaseUrl = baseUrl,
                )
                val coordinator = MusicProviderCoordinator(
                    youtubeMusicController = FakeYouTubeMusicController(),
                    spotifyClient = spotify,
                    preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                    scope = backgroundScope,
                )

                // Live Spotify track is playing
                val livePlayback = SpotifyPlayback(
                    device = SpotifyDevice(id = "phone", isPrivateSession = false, isRestricted = false),
                    item = SpotifyTrackItem(
                        id = secondSpotifyId,
                        name = "Live Song",
                        type = "track",
                        durationMs = 140_000L,
                        artists = listOf(SpotifyArtist("Live Artist")),
                    ),
                    progressMs = 21_000L,
                    isPlaying = true,
                )
                coordinator.onSpotifyPlaybackUpdate(livePlayback, canSeek = true)
                assertEquals("Live Song", coordinator.state.value.track?.title)
                assertFalse(coordinator.state.value.syncEnabled)

                // Pin a different Spotify track via link -> takes precedence & enables sync
                val pinResult = coordinator.pinSongLink("https://open.spotify.com/track/$sampleSpotifyId?si=abc")
                assertTrue(pinResult.isSuccess)
                assertEquals("Pinned Song", coordinator.state.value.track?.title)
                assertTrue(coordinator.state.value.syncEnabled)
                assertTrue(coordinator.uiState.value.isPinnedLink)

                // Subsequent Now Playing update for the other track MUST NOT displace the pinned link
                coordinator.onSpotifyPlaybackUpdate(livePlayback.copy(progressMs = 25_000L), canSeek = true)
                assertEquals("Pinned Song", coordinator.state.value.track?.title)
                assertEquals(
                    "https://open.spotify.com/track/$sampleSpotifyId",
                    coordinator.applyMusicToMetadata(PlaybackMetadata()).musicUrl,
                )

                // Calling useNowPlaying() unpins and switches seamlessly to the live track
                coordinator.useNowPlaying()
                assertFalse(coordinator.uiState.value.isPinnedLink)
                assertEquals("Live Song", coordinator.state.value.track?.title)
                assertTrue(coordinator.state.value.syncEnabled)
            } finally {
                server.shutdown()
            }
        }

    // --- 8. onRecordingFinished() Auto-Pause Guard (Preview Ownership) ---

    @Test
    fun onRecordingFinishedPausesOnlyYouTubeMusicPreviewStartedByFlashpaper() =
        runTest(UnconfinedTestDispatcher()) {
            val ytm = FakeYouTubeMusicController()
            val spotify = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore())
            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = ytm,
                spotifyClient = spotify,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.YOUTUBE_MUSIC),
                scope = backgroundScope,
            )

            // Case A: User already had music playing in YouTube Music before opening Flashpaper
            ytm.setNowPlaying(
                track = MusicTrack(
                    title = "Already Playing",
                    artist = "Band",
                    externalUrl = "https://music.youtube.com/watch?v=$sampleYouTubeId",
                    provider = MusicProviderType.YOUTUBE_MUSIC,
                    durationMs = 200_000L,
                ),
                isPlaying = true,
                positionMs = 45_000L,
            )
            assertFalse(coordinator.state.value.previewStartedByFlashpaper)
            coordinator.onRecordingFinished()
            // Untouched background music MUST keep playing!
            assertTrue(ytm.nowPlaying.value.isPlaying)
            assertEquals(0, ytm.pauseCalls)

            // Case B: User starts playback from Flashpaper -> previewStartedByFlashpaper = true
            ytm.setNowPlaying(
                track = ytm.nowPlaying.value.track,
                isPlaying = false,
                positionMs = 10_000L,
            )
            coordinator.togglePlayPause()
            assertTrue(ytm.nowPlaying.value.isPlaying)
            assertTrue(coordinator.state.value.previewStartedByFlashpaper)

            coordinator.onRecordingFinished()
            assertFalse(ytm.nowPlaying.value.isPlaying)
            assertFalse(coordinator.state.value.previewStartedByFlashpaper)
            assertEquals(1, ytm.pauseCalls)

            // Calling onRecordingFinished() again is idempotent
            coordinator.onRecordingFinished()
            assertEquals(1, ytm.pauseCalls)
        }

    @Test
    fun onRecordingFinishedPausesOnlySpotifyPreviewStartedByFlashpaper() =
        runTest(UnconfinedTestDispatcher()) {
            val pauseCalls = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path == "/api/token" -> MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"tok","expires_in":3600}""")

                        path == "/v1/me/player" -> MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "device":{"id":"phone","is_private_session":false,"is_restricted":false},
                              "is_playing":true,
                              "progress_ms":21000,
                              "item":{
                                "id":"$sampleSpotifyId",
                                "name":"Preview Track",
                                "type":"track",
                                "duration_ms":180000,
                                "artists":[{"name":"Singer"}]
                              }
                            }
                            """.trimIndent(),
                        )

                        path.startsWith("/v1/me/player/play") -> MockResponse().setResponseCode(204)
                        path.startsWith("/v1/me/player/pause") -> {
                            pauseCalls.add(path)
                            MockResponse().setResponseCode(204)
                        }

                        else -> MockResponse().setResponseCode(200)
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
                    oEmbedBaseUrl = baseUrl,
                )
                val coordinator = MusicProviderCoordinator(
                    youtubeMusicController = FakeYouTubeMusicController(),
                    spotifyClient = spotify,
                    preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                    scope = backgroundScope,
                )

                val playback = SpotifyPlayback(
                    device = SpotifyDevice(id = "phone", isPrivateSession = false, isRestricted = false),
                    item = SpotifyTrackItem(
                        id = sampleSpotifyId,
                        name = "Preview Track",
                        type = "track",
                        durationMs = 180_000L,
                        artists = listOf(SpotifyArtist("Singer")),
                    ),
                    progressMs = 21_000L,
                    isPlaying = true,
                )

                // Observing background playback does NOT grant preview ownership
                coordinator.onSpotifyPlaybackUpdate(playback, canSeek = true)
                assertFalse(coordinator.state.value.previewStartedByFlashpaper)
                coordinator.onRecordingFinished()
                assertTrue(pauseCalls.isEmpty())

                // Scrubbing while playing grants preview ownership -> onRecordingFinished pauses once
                coordinator.seekTo(30_000L)
                assertTrue(coordinator.state.value.previewStartedByFlashpaper)
                coordinator.onRecordingFinished()
                coordinator.onRecordingFinished()
                assertEquals(1, pauseCalls.size)
                assertFalse(coordinator.state.value.previewStartedByFlashpaper)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun spotifyPkceAuthorizationExchangeInvalidGrantAndRateLimit429() = runTest {
        var nowMs = 1_000_000L
        var tokenHits = 0
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/token" -> {
                        tokenHits++
                        val body = request.body.readUtf8()
                        if (body.contains("grant_type=authorization_code")) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"access_token":"auth-tok","expires_in":120,"refresh_token":"saved-refresh-1"}""",
                            )
                        } else {
                            MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}""")
                        }
                    }

                    path == "/v1/me/player" -> {
                        MockResponse().setResponseCode(429).addHeader("Retry-After", "15")
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val store = InMemorySpotifyTokenStore()
            val accountKey = "com.joeblau.flashpaper.spotify.refresh.$validClientId"
            val client = SpotifyAuthAndApiClient(
                clientId = validClientId,
                tokenStore = store,
                accountsBaseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                oEmbedBaseUrl = baseUrl,
                clockMs = { nowMs },
            )
            assertFalse(client.isConnected)

            // End-to-end PKCE authorization code exchange
            val auth = client.beginAuthorization()
            assertTrue(client.isConnecting.value)
            val callback = "${SpotifyAuthorization.REDIRECT_URI}?state=${auth.state}&code=pkce-code-123"
            val result = client.completeAuthorization(callback)
            assertTrue(result.isSuccess)
            assertTrue(client.isConnected)
            assertFalse(client.isConnecting.value)
            assertEquals("saved-refresh-1", store.readRefreshToken(accountKey))

            // 429 Retry-After throws Busy and short-circuits immediate retry without hitting network
            try {
                client.fetchPlayback()
                fail("Expected SpotifyError.Busy on 429")
            } catch (_: SpotifyError.Busy) {
                // expected
            }
            val countBeforeRetry = server.requestCount
            try {
                client.fetchPlayback()
                fail("Expected cached SpotifyError.Busy before Retry-After elapses")
            } catch (_: SpotifyError.Busy) {
                assertEquals(countBeforeRetry, server.requestCount)
            }

            // Advance past token expiry (120 - 60 = 60s) & Retry-After -> refresh hits 400 invalid_grant -> disconnects
            nowMs += 90_000L
            try {
                client.fetchPlayback()
                fail("Expected SpotifyError.SignIn on invalid_grant")
            } catch (_: SpotifyError.SignIn) {
                assertFalse(client.isConnected)
                assertNull(store.readRefreshToken(accountKey))
                assertEquals(2, tokenHits)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pinnedSpotifyTrackStagesStartPositionLocallyAndStartsFromChosenPosition() =
        runTest(UnconfinedTestDispatcher()) {
            val commands = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path == "/api/token" -> MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"tok","expires_in":3600}""")

                        path == "/v1/tracks/$sampleSpotifyId" -> MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "id":"$sampleSpotifyId",
                              "name":"Example",
                              "type":"track",
                              "duration_ms":180000,
                              "artists":[{"name":"Singer"},{"name":"Guest"}],
                              "album":{"images":[{"url":"https://i.scdn.co/image/art"}]}
                            }
                            """.trimIndent(),
                        )

                        path.startsWith("/v1/me/player/play") -> {
                            commands.add("start:${request.body.readUtf8()}")
                            MockResponse().setResponseCode(204)
                        }

                        path.startsWith("/v1/me/player/seek") -> {
                            commands.add("seek:$path")
                            MockResponse().setResponseCode(204)
                        }

                        path == "/v1/me/player" -> MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "device":{"id":"phone","is_private_session":false,"is_restricted":false},
                              "is_playing":true,
                              "progress_ms":21000,
                              "item":{
                                "id":"$sampleSpotifyId",
                                "name":"Example",
                                "type":"track",
                                "duration_ms":180000,
                                "artists":[{"name":"Singer"},{"name":"Guest"}]
                              }
                            }
                            """.trimIndent(),
                        )

                        path.startsWith("/v1/me/player/pause") -> {
                            commands.add("pause:$path")
                            MockResponse().setResponseCode(204)
                        }

                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val store = InMemorySpotifyTokenStore().apply {
                    writeRefreshToken("com.joeblau.flashpaper.spotify.refresh.$validClientId", "refresh-tok")
                }
                val spotify = SpotifyAuthAndApiClient(
                    clientId = validClientId,
                    tokenStore = store,
                    accountsBaseUrl = baseUrl,
                    apiBaseUrl = baseUrl,
                    oEmbedBaseUrl = baseUrl,
                )
                val coordinator = MusicProviderCoordinator(
                    youtubeMusicController = FakeYouTubeMusicController(),
                    spotifyClient = spotify,
                    preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
                    scope = backgroundScope,
                )

                val pinned = coordinator.pinSongLink("spotify:track:$sampleSpotifyId")
                assertTrue(pinned.isSuccess)
                assertEquals("Example", coordinator.state.value.track?.title)
                assertEquals("Singer, Guest", coordinator.state.value.track?.artist)
                assertEquals(180_000L, coordinator.state.value.durationMs)
                assertTrue(coordinator.state.value.canSeek)

                // Stage start position locally at 26s, rewind 5s -> 21s; NO Web API seek sent!
                coordinator.seekTo(26_000L)
                val staged = coordinator.rewind5Seconds()
                assertEquals(21_000L, staged)
                assertTrue(commands.isEmpty())
                assertFalse(coordinator.state.value.previewStartedByFlashpaper)

                // Pressing Play sends Start with position_ms = 21000 and claims preview ownership
                coordinator.togglePlayPause()
                assertTrue(coordinator.state.value.previewStartedByFlashpaper)
                assertTrue(commands.any { it.startsWith("start:") && it.contains(""""position_ms":21000""") })

                // Finishing recording pauses the preview cleanly
                coordinator.onRecordingFinished()
                assertFalse(coordinator.state.value.previewStartedByFlashpaper)
                assertTrue(commands.any { it.startsWith("pause:") })
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun playbackTickerUpdatesPositionFlowWithoutReemittingUiStateOrPollingInstalledChecks() =
        runTest(StandardTestDispatcher()) {
            var nowElapsedMs = 1_000L
            var spotifyInstalledChecks = 0
            val ytm = FakeYouTubeMusicController(isInstalled = true)
            val spotify = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore())

            ytm.setNowPlaying(
                track = MusicTrack(
                    title = "Midnight City",
                    artist = "M83",
                    externalUrl = "https://music.youtube.com/watch?v=$sampleYouTubeId",
                    provider = MusicProviderType.YOUTUBE_MUSIC,
                    durationMs = 243_000L,
                ),
                isPlaying = true,
                positionMs = 10_000L,
                lastPositionUpdateElapsedMs = nowElapsedMs,
            )

            val coordinator = MusicProviderCoordinator(
                youtubeMusicController = ytm,
                spotifyClient = spotify,
                preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.YOUTUBE_MUSIC),
                spotifyInstalledProvider = {
                    spotifyInstalledChecks++
                    true
                },
                scope = backgroundScope,
                elapsedRealtimeMs = { nowElapsedMs },
                ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            )

            coordinator.onPanelOpened()
            runCurrent()
            val checksAfterOpen = spotifyInstalledChecks

            var uiStateEmissions = 0
            val collectJob = backgroundScope.launch {
                coordinator.uiState.collect { uiStateEmissions++ }
            }
            runCurrent()
            val emissionsBeforeTicks = uiStateEmissions
            assertEquals(10_000L, coordinator.playbackPositionMs.value)

            // Advance across 3 x 500ms ticker intervals while track is playing.
            nowElapsedMs += 500L
            advanceTimeBy(500L)
            runCurrent()
            nowElapsedMs += 500L
            advanceTimeBy(500L)
            runCurrent()
            nowElapsedMs += 500L
            advanceTimeBy(500L)
            runCurrent()

            assertEquals(11_500L, coordinator.playbackPositionMs.value)
            assertEquals(
                "500ms ticker must NOT re-emit MusicPanelUiState on position-only ticks",
                emissionsBeforeTicks,
                uiStateEmissions,
            )
            assertEquals(
                "500ms ticker must NOT poll spotifyInstalledProvider",
                checksAfterOpen,
                spotifyInstalledChecks,
            )

            coordinator.onPanelClosed()
            collectJob.cancel()
        }
}

// --- Test Doubles ---

private class RecordingHapticsEngine : HapticsEngine {
    val cues = mutableListOf<HapticCue>()
    private val _enabled = MutableStateFlow(true)
    override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    override fun setEnabled(enabled: Boolean) { _enabled.value = enabled }
    override fun play(cue: HapticCue) { cues.add(cue) }
    override fun playBurnSequence(durationMs: Long) {}
    override fun cancelBurnSequence() {}
}

private class FakeYouTubeMusicController(
    override val isInstalled: Boolean = true,
    override val hasNotificationAccess: Boolean = true,
    override val isOtherAudioPlaying: Boolean = false,
) : YouTubeMusicControlling {
    private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()

    var pauseCalls = 0
    private var _previewStarted = false
    override val previewStartedByFlashpaper: Boolean
        get() = _previewStarted

    fun setNowPlaying(
        track: MusicTrack?,
        isPlaying: Boolean,
        positionMs: Long = 0L,
        canSeek: Boolean = true,
        lastPositionUpdateElapsedMs: Long = 0L,
    ) {
        _nowPlaying.value = YouTubeMusicNowPlaying(
            track = track,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = track?.durationMs ?: 0L,
            canSeek = canSeek && (track?.durationMs ?: 0L) > 0L,
            lastPositionUpdateElapsedMs = lastPositionUpdateElapsedMs,
            hasActiveSession = track != null,
        )
    }

    override fun startObserving() {}
    override fun stopObserving() {}
    override fun refreshNowPlaying() {}

    override fun play() {
        _previewStarted = true
        _nowPlaying.value = _nowPlaying.value.copy(isPlaying = true)
    }

    override fun pause() {
        _previewStarted = false
        pauseCalls++
        _nowPlaying.value = _nowPlaying.value.copy(isPlaying = false)
    }

    override fun togglePlayback(): Boolean {
        val next = !_nowPlaying.value.isPlaying
        if (next) play() else pause()
        return next
    }

    override fun seekTo(positionMs: Long): Long {
        val dur = _nowPlaying.value.durationMs
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        if (_nowPlaying.value.isPlaying) _previewStarted = true
        _nowPlaying.value = _nowPlaying.value.copy(
            positionMs = clamped,
            track = _nowPlaying.value.track?.copy(positionMs = clamped),
        )
        return clamped
    }

    override fun rewindFiveSeconds(): Long =
        seekTo((_nowPlaying.value.positionMs - MusicProviderMeta.REWIND_STEP_MS).coerceAtLeast(0L))

    override fun finishPreview() {
        if (!_previewStarted) return
        _previewStarted = false
        pauseCalls++
        _nowPlaying.value = _nowPlaying.value.copy(isPlaying = false)
    }

    override fun releasePreviewOwnership() {
        _previewStarted = false
    }

    override suspend fun fetchOEmbedTrack(linkOrId: String): Result<MusicTrack> {
        val id = YouTubeMusicTrackId.fromLink(linkOrId)
            ?: return Result.failure(YouTubeMusicError.InvalidLink)
        return Result.success(
            MusicTrack(
                title = "Fetched YT Track",
                artist = "YT Artist",
                externalUrl = id.url,
                provider = MusicProviderType.YOUTUBE_MUSIC,
                isPinnedLink = true,
            ),
        )
    }

    override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean = true
}
