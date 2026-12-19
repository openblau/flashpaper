package com.joeblau.flashpaper.core.music

import android.os.SystemClock
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowMusicWallClock::class])
class MusicIssue99AndroidGapTest {
    private val clientId = "1ddea407fc434d8c9262d50c5aa12cde"
    private val scopes = mutableListOf<CoroutineScope>()
    private val servers = mutableListOf<MockWebServer>()

    @Before
    fun resetWallClock() {
        ShadowMusicWallClock.offsetMs = 0L
    }

    @After
    fun tearDown() {
        ShadowMusicWallClock.offsetMs = 0L
        scopes.forEach { it.cancel() }
        servers.forEach { runCatching { it.shutdown() } }
    }

    // --- C0442: production clock defaults share the MediaSession elapsed-realtime timebase ---

    @Test
    fun defaultCoordinatorClockExtrapolatesOnElapsedRealtimeAndIgnoresWallClockJumps() {
        val youtube = StaticYouTubeController(
            YouTubeMusicNowPlaying(
                track = MusicTrack(
                    title = "Song",
                    provider = MusicProviderType.YOUTUBE_MUSIC,
                    durationMs = 600_000L,
                ),
                isPlaying = true,
                positionMs = 10_000L,
                durationMs = 600_000L,
                canSeek = true,
                lastPositionUpdateElapsedMs = SystemClock.elapsedRealtime(),
                hasActiveSession = true,
            ),
        )
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined).also { scopes += it }
        // Default elapsedRealtimeMs: the production clock under test.
        val coordinator = MusicProviderCoordinator(
            youtubeMusicController = youtube,
            spotifyClient = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore()),
            preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.YOUTUBE_MUSIC),
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
        )

        ShadowMusicWallClock.offsetMs = 120_000L
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        coordinator.setSyncEnabled(false)
        assertEquals(15_000L, coordinator.state.value.positionMs)

        ShadowMusicWallClock.offsetMs = -300_000L
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        coordinator.setSyncEnabled(false)
        assertEquals(17_000L, coordinator.state.value.positionMs)
    }

    // --- C0452 / C0453: an abandoned sign-in ends when the app resumes without a callback ---

    @Test
    fun resumingWithoutACallbackEndsTheAbandonedAttemptAndAllowsANewOne() {
        val context = RuntimeEnvironment.getApplication()
        val client = SpotifyAuthAndApiClient(clientId = clientId, tokenStore = InMemorySpotifyTokenStore())

        // Not launched yet: a resume cannot mean the Custom Tab was dismissed.
        val first = client.beginAuthorization()
        client.onAuthorizationHostResumed()
        assertTrue(client.isConnecting.value)

        assertTrue(client.launchAuthorizationInCustomTab(context, first))
        assertTrue(client.isConnecting.value)
        client.onAuthorizationHostResumed()
        assertFalse(client.isConnecting.value)

        val second = client.beginAuthorization()
        assertTrue(second != first)
        assertTrue(client.isConnecting.value)
        val replay = runBlocking { client.completeAuthorization(callback(first), first) }
        assertTrue(replay.isFailure)
        assertTrue(client.isConnecting.value)
    }

    @Test
    fun resumingAfterTheCallbackArrivedKeepsTheExchangeAlive() = runBlocking<Unit> {
        val exchangeStarted = CountDownLatch(1)
        val allowExchange = CountDownLatch(1)
        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                exchangeStarted.countDown()
                allowExchange.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"access","expires_in":3600,"refresh_token":"authorized-refresh"}""",
                )
            }
        }
        server.start()
        val baseUrl = server.url("/").toString().trimEnd('/')
        val client = SpotifyAuthAndApiClient(
            clientId = clientId,
            tokenStore = InMemorySpotifyTokenStore(),
            accountsBaseUrl = baseUrl,
            apiBaseUrl = baseUrl,
            ioDispatcher = Dispatchers.IO,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it },
        )
        val auth = client.beginAuthorization()
        assertTrue(client.launchAuthorizationInCustomTab(RuntimeEnvironment.getApplication(), auth))

        val completion = async(Dispatchers.IO) { client.completeAuthorization(callback(auth)) }
        assertTrue(exchangeStarted.await(5, TimeUnit.SECONDS))
        client.onAuthorizationHostResumed()
        assertTrue(client.isConnecting.value)
        allowExchange.countDown()

        assertTrue(completion.await().isSuccess)
        assertTrue(client.isConnected)
        assertFalse(client.isConnecting.value)
    }

    // --- C0467: artwork loads never follow a redirect off the allowlist ---

    @Test
    fun musicArtworkLoaderDoesNotFollowRedirectsOrLeaveTheArtworkAllowlist() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val redirectTarget = MockWebServer().also { servers += it }
        redirectTarget.enqueue(MockResponse().setResponseCode(200).setBody("not an image"))
        redirectTarget.start()
        val artworkHost = MockWebServer().also { servers += it }
        artworkHost.enqueue(
            MockResponse().setResponseCode(302).addHeader("Location", redirectTarget.url("/stolen.jpg").toString()),
        )
        artworkHost.start()

        // Allow every hop so only the redirect policy stands between the 302 and the other host.
        val loader = MusicArtworkImageLoader.newImageLoader(context) { true }
        val redirected = withIo {
            loader.execute(ImageRequest.Builder(context).data(artworkHost.url("/art.jpg").toString()).build())
        }
        assertTrue(redirected is ErrorResult)
        assertEquals(1, artworkHost.requestCount)
        assertEquals(0, redirectTarget.requestCount)

        // The production allowlist rejects a non-artwork host before any request is sent.
        val production = MusicArtworkImageLoader.newImageLoader(context)
        val blocked = withIo {
            production.execute(ImageRequest.Builder(context).data(redirectTarget.url("/x.jpg").toString()).build())
        }
        assertTrue(blocked is ErrorResult)
        assertEquals(0, redirectTarget.requestCount)
    }

    private suspend fun <T> withIo(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }

    private fun callback(authorization: SpotifyAuthorization): String =
        "${SpotifyAuthorization.REDIRECT_URI}?state=${authorization.state}&code=synthetic-code"
}

private class StaticYouTubeController(initial: YouTubeMusicNowPlaying) : YouTubeMusicControlling {
    private val _nowPlaying = MutableStateFlow(initial)
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()
    override val isInstalled: Boolean = true
    override val hasNotificationAccess: Boolean = true
    override val isOtherAudioPlaying: Boolean = false
    override val previewStartedByFlashpaper: Boolean = false
    override fun startObserving() {}
    override fun stopObserving() {}
    override fun refreshNowPlaying() {}
    override fun play() {}
    override fun pause() {}
    override fun togglePlayback(): Boolean = false
    override fun seekTo(positionMs: Long): Long = positionMs
    override fun rewindFiveSeconds(): Long = 0L
    override fun finishPreview() {}
    override fun releasePreviewOwnership() {}
    override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean = true
}
