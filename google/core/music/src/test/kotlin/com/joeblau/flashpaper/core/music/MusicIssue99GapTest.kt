package com.joeblau.flashpaper.core.music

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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Multi-threaded regressions for the #99 gaps: credential writes, deletes and disconnects run on a
 * real background dispatcher so they genuinely overlap.
 */
class MusicIssue99GapTest {
    private val clientId = "1ddea407fc434d8c9262d50c5aa12cde"
    private val accountKey = "com.joeblau.flashpaper.spotify.refresh.$clientId"
    private val spotifyId = SpotifyTrackId.fromRaw("11dFghVXANMlKmJXsNCbNl")!!
    private val scopes = mutableListOf<CoroutineScope>()
    private val servers = mutableListOf<MockWebServer>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        servers.forEach { runCatching { it.shutdown() } }
    }

    // --- C0443 / C0444 / C0464: credential writes vs disconnect ---

    @Test
    fun disconnectWhileRotatedTokenWriteIsBlockedLeavesNoCredentialAndStaysDisconnected() = runBlocking<Unit> {
        val store = GapTokenStore(initial = "initial-refresh", blockOn = "rotated-refresh")
        val server = tokenServer(refreshGrantToken = "rotated-refresh")
        val client = backgroundClient(store, server)
        waitUntil { client.isConnected }

        val request = async(Dispatchers.IO) { runCatching { client.fetchPlayback() } }
        assertTrue(store.writeStarted.await(5, TimeUnit.SECONDS))
        client.disconnect()
        store.allowWrite.countDown()

        assertTrue(request.await().isFailure)
        waitUntil { store.read() == null }
        Thread.sleep(100)
        assertNull(store.read())
        assertFalse(client.isConnected)
        assertFalse(client.connectedState.value)
    }

    @Test
    fun reconnectWriteQueuedBehindDisconnectDeleteKeepsTheNewerCredential() = runBlocking<Unit> {
        val store = GapTokenStore(initial = "initial-refresh", blockOn = "rotated-refresh")
        val server = tokenServer(refreshGrantToken = "rotated-refresh", codeGrantToken = "reconnected-refresh")
        val client = backgroundClient(store, server)
        waitUntil { client.isConnected }

        // A rotation write holds the store lock; the disconnect's delete queues behind it.
        val request = async(Dispatchers.IO) { runCatching { client.fetchPlayback() } }
        assertTrue(store.writeStarted.await(5, TimeUnit.SECONDS))
        client.disconnect()
        Thread.sleep(100)

        // The user reconnects at once; that write queues behind the delete.
        val auth = client.beginAuthorization()
        val reconnect = async(Dispatchers.IO) { client.completeAuthorization(callback(auth), auth) }
        Thread.sleep(200)
        store.allowWrite.countDown()

        assertTrue(request.await().isFailure)
        assertTrue(reconnect.await().isSuccess)
        Thread.sleep(200)
        assertEquals("reconnected-refresh", store.read())
        assertTrue(client.isConnected)
        assertTrue(client.connectedState.value)
    }

    @Test
    fun reconnectCannotWriteBetweenAQueuedDeleteCheckAndItsDelete() = runBlocking<Unit> {
        // The disconnect's delete has passed its "still disconnected?" check and is inside the store
        // call when the user reconnects. The reconnect's write and publish must wait for that delete,
        // otherwise the delete lands after the write and erases the newer session's credential.
        val store = GapTokenStore(initial = "initial-refresh", blockOn = null, blockDelete = true)
        val server = tokenServer(codeGrantToken = "reconnected-refresh")
        val client = backgroundClient(store, server)
        waitUntil { client.isConnected }

        client.disconnect()
        assertTrue(store.deleteStarted.await(5, TimeUnit.SECONDS))

        val auth = client.beginAuthorization()
        val reconnect = async(Dispatchers.IO) { client.completeAuthorization(callback(auth), auth) }
        Thread.sleep(300)
        assertEquals("the reconnect write must queue behind the in-flight delete", 0, store.writeCount.get())
        store.allowDelete.countDown()

        assertTrue(reconnect.await().isSuccess)
        Thread.sleep(200)
        assertEquals("reconnected-refresh", store.read())
        assertTrue(client.isConnected)
        assertTrue(client.connectedState.value)
    }

    @Test
    fun refreshTokenAndGenerationAreCapturedAtomicallySoADisconnectCannotSplitThem() = runBlocking<Unit> {
        val store = InMemorySpotifyTokenStore().apply { writeRefreshToken(accountKey, "initial-refresh") }
        val tokenRequests = AtomicInteger(0)
        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/token") tokenRequests.incrementAndGet()
                return if (request.path == "/api/token") tokenResponse("rotated-refresh")
                else MockResponse().setResponseCode(204)
            }
        }
        server.start()
        val client = backgroundClient(store, server)
        assertTrue(client.isConnected)
        val sessionLock = SpotifyAuthAndApiClient::class.java.getDeclaredField("sessionLock")
            .apply { isAccessible = true }
            .get(client)!!

        // Hold the session monitor (which disconnect() also takes) while a refresh starts. Reading
        // the refresh token and its generation in two unguarded steps would let the refresh pair the
        // pre-disconnect token with the post-disconnect generation and revive the session; the
        // snapshot must wait for the monitor instead, so nothing reaches the token endpoint here.
        val result = synchronized(sessionLock) {
            val request = async(Dispatchers.IO) { runCatching { client.fetchPlayback() } }
            Thread.sleep(300)
            assertEquals("refresh must not start before it can snapshot the session", 0, tokenRequests.get())
            client.disconnect()
            request
        }.await()

        Thread.sleep(200)
        assertTrue(result.isFailure)
        assertEquals(0, tokenRequests.get())
        assertFalse(client.isConnected)
        assertFalse(client.connectedState.value)
        assertNull(store.readRefreshToken(accountKey))
    }

    // --- C0444 / C0452: a cancelled sign-in must not leave a credential behind ---

    @Test
    fun cancellingSignInWhileItsCredentialWriteIsBlockedLeavesNoCredential() = runBlocking<Unit> {
        val store = GapTokenStore(initial = null, blockOn = "authorized-refresh")
        val server = tokenServer(codeGrantToken = "authorized-refresh")
        val client = backgroundClient(store, server)
        val auth = client.beginAuthorization()

        val completion = async(Dispatchers.IO) { client.completeAuthorization(callback(auth), auth) }
        assertTrue(store.writeStarted.await(5, TimeUnit.SECONDS))
        client.cancelAuthorization(auth)
        store.allowWrite.countDown()

        assertTrue(completion.await().isFailure)
        assertNull(store.read())
        assertFalse(client.isConnected)
        assertFalse(client.isConnecting.value)
    }

    @Test
    fun cancellingSignInDuringTheCodeExchangeDropsTheExchange() = runBlocking<Unit> {
        val exchangeStarted = CountDownLatch(1)
        val allowExchange = CountDownLatch(1)
        val store = GapTokenStore(initial = null, blockOn = null)
        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                exchangeStarted.countDown()
                allowExchange.await(5, TimeUnit.SECONDS)
                return tokenResponse("authorized-refresh")
            }
        }
        server.start()
        val client = backgroundClient(store, server)
        val auth = client.beginAuthorization()

        val completion = async(Dispatchers.IO) { client.completeAuthorization(callback(auth), auth) }
        assertTrue(exchangeStarted.await(5, TimeUnit.SECONDS))
        client.cancelAuthorization(auth)
        allowExchange.countDown()

        assertTrue(completion.await().isFailure)
        assertNull(store.read())
        assertFalse(client.isConnected)
        assertFalse(client.isConnecting.value)
        // The user can start over.
        client.beginAuthorization()
    }

    // --- C0458: publication is serialized with provider changes ---

    @Test
    fun providerChangeWaitsForAnInFlightPublicationAndNeverEndsOnAStaleProvider() {
        val youtube = BlockingYouTubeController()
        val preferences = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY)
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined).also { scopes += it }
        val coordinator = MusicProviderCoordinator(
            youtubeMusicController = youtube,
            spotifyClient = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore()),
            preferenceStore = preferences,
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(MusicProviderType.SPOTIFY, coordinator.state.value.activeProvider)

        val publisher = thread {
            youtube.blockThread = Thread.currentThread()
            coordinator.onSpotifyPlaybackUpdate(spotifyPlayback())
        }
        assertTrue(youtube.blocked.await(5, TimeUnit.SECONDS))

        val switcher = thread { runBlocking { coordinator.setPreference(MusicProviderType.YOUTUBE_MUSIC) } }
        switcher.join(300)
        assertTrue("setPreference must wait for the publication in progress", switcher.isAlive)
        assertEquals(MusicProviderType.SPOTIFY, preferences.preference.value)

        youtube.release.countDown()
        publisher.join(5_000)
        switcher.join(5_000)
        assertFalse(publisher.isAlive)
        assertFalse(switcher.isAlive)

        val state = coordinator.state.value
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, state.activeProvider)
        assertNotEquals(MusicProviderType.SPOTIFY, state.track?.provider)
        val ui = coordinator.uiState.value.playbackState
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, ui.activeProvider)
        assertNotEquals(MusicProviderType.SPOTIFY, ui.track?.provider)
    }

    // --- C0459: YouTube observation starts when YouTube becomes the selected provider ---

    @Test
    fun selectingYouTubeStartsObservationWithThePanelClosedAndOnAutomaticSwitch() = runBlocking<Unit> {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined).also { scopes += it }

        // Explicit selection while the panel is closed.
        val closedYouTube = BlockingYouTubeController()
        val closedCoordinator = MusicProviderCoordinator(
            youtubeMusicController = closedYouTube,
            spotifyClient = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore()),
            preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.SPOTIFY),
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val beforeSelection = closedYouTube.startObservingCalls.get()
        closedCoordinator.setPreference(MusicProviderType.YOUTUBE_MUSIC)
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, closedCoordinator.state.value.activeProvider)
        assertTrue(closedYouTube.startObservingCalls.get() > beforeSelection)

        // Automatic mode: connected Spotify wins until YouTube Music starts playing.
        val store = InMemorySpotifyTokenStore().apply { writeRefreshToken(accountKey, "refresh") }
        val connected = SpotifyAuthAndApiClient(clientId = clientId, tokenStore = store)
        val autoYouTube = BlockingYouTubeController()
        val autoCoordinator = MusicProviderCoordinator(
            youtubeMusicController = autoYouTube,
            spotifyClient = connected,
            preferenceStore = InMemoryMusicPreferenceStore(MusicProviderType.AUTOMATIC),
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(MusicProviderType.SPOTIFY, autoCoordinator.state.value.activeProvider)
        val beforeSwitch = autoYouTube.startObservingCalls.get()
        autoYouTube.emit(
            YouTubeMusicNowPlaying(
                track = MusicTrack(title = "Song", provider = MusicProviderType.YOUTUBE_MUSIC),
                isPlaying = true,
                hasActiveSession = true,
            ),
        )
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, autoCoordinator.state.value.activeProvider)
        assertTrue(autoYouTube.startObservingCalls.get() > beforeSwitch)
    }

    // --- Helpers ---

    private fun backgroundClient(store: SpotifyTokenStore, server: MockWebServer): SpotifyAuthAndApiClient {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return SpotifyAuthAndApiClient(
            clientId = clientId,
            tokenStore = store,
            accountsBaseUrl = baseUrl,
            apiBaseUrl = baseUrl,
            ioDispatcher = Dispatchers.IO,
            scope = scope,
        )
    }

    private fun tokenServer(
        refreshGrantToken: String = "rotated-refresh",
        codeGrantToken: String = "authorized-refresh",
    ): MockWebServer {
        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                "/api/token" -> {
                    val body = request.body.readUtf8()
                    tokenResponse(if ("authorization_code" in body) codeGrantToken else refreshGrantToken)
                }
                else -> MockResponse().setResponseCode(204)
            }
        }
        server.start()
        return server
    }

    private fun tokenResponse(refreshToken: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """{"access_token":"access-token","expires_in":3600,"refresh_token":"$refreshToken"}""",
        )

    private fun callback(authorization: SpotifyAuthorization): String =
        "${SpotifyAuthorization.REDIRECT_URI}?state=${authorization.state}&code=synthetic-code"

    private fun spotifyPlayback(): SpotifyPlayback = SpotifyPlayback(
        device = SpotifyDevice(id = "phone", isPrivateSession = false, isRestricted = false),
        item = SpotifyTrackItem(
            id = spotifyId.value,
            name = "Synthetic Track",
            type = "track",
            durationMs = 100_000L,
            artists = listOf(SpotifyArtist("Synthetic Artist")),
        ),
        progressMs = 10_000L,
        isPlaying = true,
    )

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Condition not met within ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    private inner class GapTokenStore(
        initial: String?,
        private val blockOn: String?,
        private val blockDelete: Boolean = false,
    ) : SpotifyTokenStore {
        private val tokens = mutableMapOf<String, String>()
        val writeStarted = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val deleteStarted = CountDownLatch(1)
        val allowDelete = CountDownLatch(1)
        val writeCount = AtomicInteger(0)

        init {
            if (initial != null) tokens[accountKey] = initial
        }

        fun read(): String? = synchronized(tokens) { tokens[accountKey] }

        override fun readRefreshToken(accountKey: String): String? = synchronized(tokens) { tokens[accountKey] }

        override fun writeRefreshToken(accountKey: String, refreshToken: String) {
            if (refreshToken == blockOn) {
                writeStarted.countDown()
                allowWrite.await(5, TimeUnit.SECONDS)
            }
            writeCount.incrementAndGet()
            synchronized(tokens) { tokens[accountKey] = refreshToken }
        }

        override fun deleteRefreshToken(accountKey: String) {
            if (blockDelete && deleteStarted.count > 0L) {
                deleteStarted.countDown()
                allowDelete.await(5, TimeUnit.SECONDS)
            }
            synchronized(tokens) { tokens.remove(accountKey) }
        }
    }
}

private class BlockingYouTubeController : YouTubeMusicControlling {
    private val _nowPlaying = MutableStateFlow(YouTubeMusicNowPlaying())
    override val nowPlaying: StateFlow<YouTubeMusicNowPlaying> = _nowPlaying.asStateFlow()
    override val isInstalled: Boolean = true
    override val hasNotificationAccess: Boolean = true
    override val isOtherAudioPlaying: Boolean = false
    val startObservingCalls = AtomicInteger(0)

    @Volatile
    var blockThread: Thread? = null
    val blocked = CountDownLatch(1)
    val release = CountDownLatch(1)

    override val previewStartedByFlashpaper: Boolean
        get() {
            if (Thread.currentThread() === blockThread) {
                blockThread = null
                blocked.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return false
        }

    fun emit(nowPlaying: YouTubeMusicNowPlaying) {
        _nowPlaying.value = nowPlaying
    }

    override fun startObserving() {
        startObservingCalls.incrementAndGet()
    }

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
