package com.joeblau.flashpaper.core.music

import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Pack1SpotifyIsolationTest {
    private val validClientId = "0123456789abcdef0123456789abcdef"

    // F027 / F114 / F243: UID-scoped Spotify refresh tokens isolate accounts, clear legacy unscoped
    // tokens without inheriting them, refuse auth while signed out, and flush on disconnectAndFlush.
    @Test
    fun spotifyTokensAreStrictlyScopedByFirebaseUidAndLegacyUnscopedKeyIsDeleted() = runBlocking {
        val store = InMemorySpotifyTokenStore()
        val legacyKey = KeystoreSpotifyTokenStore.legacyUnscopedKey(validClientId)
        val aliceKey = KeystoreSpotifyTokenStore.scopedAccountKey(validClientId, "alice")
        val bobKey = KeystoreSpotifyTokenStore.scopedAccountKey(validClientId, "bob")

        // Pre-upgrade unscoped token + Alice's scoped token.
        store.writeRefreshToken(legacyKey, "legacy-unscoped-token")
        store.writeRefreshToken(aliceKey, "alice-refresh-token")

        var currentUid: String? = "bob"
        val bobClient = SpotifyAuthAndApiClient(
            clientId = validClientId,
            tokenStore = store,
            accountUidProvider = { currentUid },
        )

        // Bob must NOT inherit either the legacy unscoped token or Alice's scoped token.
        assertFalse(bobClient.isConnected)
        assertNull("Legacy unscoped token must be deleted rather than inherited", store.readRefreshToken(legacyKey))
        assertEquals("alice-refresh-token", store.readRefreshToken(aliceKey))
        assertNull(store.readRefreshToken(bobKey))

        // Cold-start transition Loading (null) -> SignedIn("alice") loads Alice's scoped token cleanly.
        currentUid = null
        val coldStartClient = SpotifyAuthAndApiClient(
            clientId = validClientId,
            tokenStore = store,
            accountUidProvider = { currentUid },
        )
        assertFalse(coldStartClient.isConnected)
        // Signed-out beginAuthorization is rejected.
        try {
            coldStartClient.beginAuthorization()
            fail("Expected SpotifyError.SignIn while signed out")
        } catch (_: SpotifyError.SignIn) {
            // Expected
        }

        currentUid = "alice"
        coldStartClient.syncAccount("alice", purgeOutgoingToken = false)
        assertTrue("Restoring signed-in Alice must keep her scoped Spotify connection", coldStartClient.isConnected)

        // Synchronous disconnectAndFlush durably deletes Alice's scoped token before returning.
        coldStartClient.disconnectAndFlush(targetAccountUid = "alice")
        assertFalse(coldStartClient.isConnected)
        assertNull(store.readRefreshToken(aliceKey))
    }

    // F222: MusicProviderCoordinator.applyMusicToMetadata writes only canonical track URLs (leaving
    // musicUrl = null when a YouTube Music track has no canonical 11-char video ID).
    @Test
    fun applyMusicToMetadataDropsNonCanonicalSearchUrlsAndKeepsCanonicalTrackUrls() {
        val fakeYt = object : YouTubeMusicControlling {
            override val nowPlaying = MutableStateFlow(
                YouTubeMusicNowPlaying(
                    track = MusicTrack(
                        title = "Dreams",
                        artist = "Fleetwood Mac",
                        externalUrl = "https://music.youtube.com/search?q=Dreams%20Fleetwood%20Mac",
                        provider = MusicProviderType.YOUTUBE_MUSIC,
                    ),
                    isPlaying = true,
                    hasActiveSession = true,
                ),
            )
            override val isInstalled = true
            override val hasNotificationAccess = true
            override val isOtherAudioPlaying = false
            override val previewStartedByFlashpaper = false
            override fun startObserving() = Unit
            override fun stopObserving() = Unit
            override fun refreshNowPlaying() = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun togglePlayback(): Boolean = true
            override fun seekTo(positionMs: Long): Long = positionMs
            override fun rewindFiveSeconds(): Long = 0L
            override fun finishPreview() = Unit
            override fun releasePreviewOwnership() = Unit
            override fun openTrack(trackId: YouTubeMusicTrackId?, searchQuery: String?): Boolean = false
        }
        val prefStore = object : MusicPreferenceStore {
            override val preference: StateFlow<MusicProviderType> = MutableStateFlow(MusicProviderType.YOUTUBE_MUSIC)
            override suspend fun setPreference(provider: MusicProviderType) = Unit
        }
        val coordinator = MusicProviderCoordinator(
            youtubeMusicController = fakeYt,
            spotifyClient = SpotifyAuthAndApiClient(clientId = "", tokenStore = InMemorySpotifyTokenStore()),
            preferenceStore = prefStore,
            spotifyInstalledProvider = { false },
        )
        coordinator.toggleSync()
        val withSearchUrl = coordinator.applyMusicToMetadata(PlaybackMetadata())
        assertEquals("Dreams", withSearchUrl.musicTitle)
        assertEquals("Fleetwood Mac", withSearchUrl.musicArtist)
        assertNull("Search URL must not be serialized into PlaybackMetadata.musicUrl", withSearchUrl.musicUrl)

        fakeYt.nowPlaying.value = fakeYt.nowPlaying.value.copy(
            track = fakeYt.nowPlaying.value.track!!.copy(
                externalUrl = "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            ),
        )
        coordinator.clearAttachment()
        coordinator.toggleSync()
        val withCanonicalUrl = coordinator.applyMusicToMetadata(PlaybackMetadata())
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", withCanonicalUrl.musicUrl)
    }
}
