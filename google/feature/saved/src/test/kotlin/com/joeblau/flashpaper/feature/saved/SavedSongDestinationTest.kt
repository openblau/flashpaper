package com.joeblau.flashpaper.feature.saved

import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #99 C0435: the saved-tap song pill opens only canonical destinations rebuilt from a validated ID. */
class SavedSongDestinationTest {
    private fun resolve(musicUrl: String?, provider: MusicProviderType? = null): String? =
        SavedTapPagerFormatting.resolveMusicDeepLinkUrl(
            PlaybackMetadata(musicTitle = "Track", musicArtist = "Artist", musicUrl = musicUrl, musicProvider = provider),
        )

    @Test
    fun untrustedSongDestinationsAreRejected() {
        assertNull(resolve("https://evil.example/x"))
        assertNull(resolve("http://open.spotify.com/track/3skn2lauGk7Dx6bVIt5DVj"))
        assertNull(resolve("http://evil.example/x"))
        assertNull(resolve("spotify:user:someone"))
        assertNull(resolve("spotify:track:not-a-valid-id"))
        assertNull(resolve("spotify:track:3skn2lauGk7Dx6bVIt5DVj/../../evil"))
        assertNull(resolve("https://open.spotify.com.evil.example/track/3skn2lauGk7Dx6bVIt5DVj"))
        assertNull(resolve("https://music.youtube.com/redirect?q=https%3A%2F%2Fevil.example"))
        assertNull(resolve("intent://evil#Intent;end"))
        assertNull(resolve("javascript:alert(1)"))
        assertNull(resolve("0"))
    }

    @Test
    fun canonicalSongDestinationsAreRebuiltFromValidatedIds() {
        val spotify = "https://open.spotify.com/track/3skn2lauGk7Dx6bVIt5DVj"
        assertEquals(spotify, resolve("spotify:track:3skn2lauGk7Dx6bVIt5DVj"))
        assertEquals(spotify, resolve("$spotify?si=abc"))
        assertEquals(spotify, resolve("https://open.spotify.com/intl-de/track/3skn2lauGk7Dx6bVIt5DVj"))
        assertEquals(
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            resolve("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
        )
        assertEquals("https://music.apple.com/song/1440857781", resolve("1440857781"))
        assertEquals(
            "https://music.youtube.com/search?q=Track%20Artist",
            resolve(null, MusicProviderType.YOUTUBE_MUSIC),
        )
        // F222: legacy saved YouTube Music taps containing a validated search URL rebuild cleanly,
        // and Spotify search path segments percent-encode spaces as %20 instead of '+'.
        assertEquals(
            "https://music.youtube.com/search?q=Track%20Artist",
            resolve("https://music.youtube.com/search?q=Track%20Artist", MusicProviderType.YOUTUBE_MUSIC),
        )
        assertEquals(
            "https://open.spotify.com/search/Track%20Artist",
            resolve(null, MusicProviderType.SPOTIFY),
        )
    }
}
