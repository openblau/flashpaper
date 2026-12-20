package com.joeblau.flashpaper.feature.messages

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.music.MusicProviderMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FlashMusicNowPlayingReaderTest {
    @Test
    fun preferredControllerRequiresUsableTitleMetadata() {
        val blankYouTube = controller(
            packageName = MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE,
            title = "  ",
            isPlaying = true,
        )
        val pausedYouTube = controller(
            packageName = MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE,
            title = "YouTube Song",
            isPlaying = false,
        )
        assertSame(
            pausedYouTube,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(blankYouTube, pausedYouTube)),
        )

        val generic = controller(
            packageName = "example.synthetic.player",
            title = "Generic Song",
            isPlaying = false,
        )
        assertSame(
            generic,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(blankYouTube, generic)),
        )
        assertNull(FlashMusicNowPlayingReader.selectPreferredController(listOf(blankYouTube)))
    }

    @Test
    fun displayTitleIsUsableAndPlayingProviderPreferenceIsPreserved() {
        val youTube = controller(
            packageName = MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE,
            title = " ",
            displayTitle = "Display Title",
            isPlaying = true,
        )
        val spotify = controller(
            packageName = MusicProviderMeta.SPOTIFY_PACKAGE,
            title = "Spotify Song",
            isPlaying = true,
        )
        assertSame(
            youTube,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(spotify, youTube)),
        )
    }

    // C0450: Spotify MediaSession metadata carries no private-session signal, so the Messages
    // panel must never offer it, matching iOS, which reads only the system music player.
    @Test
    fun spotifySessionIsNeverOffered() {
        val playingSpotify = controller(
            packageName = MusicProviderMeta.SPOTIFY_PACKAGE,
            title = "Spotify Song",
            artist = "Spotify Artist",
            isPlaying = true,
        )
        val pausedSpotify = controller(
            packageName = MusicProviderMeta.SPOTIFY_PACKAGE,
            title = " ",
            displayTitle = "Spotify Display Title",
            isPlaying = false,
        )
        assertNull(FlashMusicNowPlayingReader.selectPreferredController(listOf(playingSpotify)))
        assertNull(FlashMusicNowPlayingReader.selectPreferredController(listOf(playingSpotify, pausedSpotify)))
        assertNull(FlashMusicNowPlayingReader.candidateFrom(listOf(playingSpotify)))
        assertNull(FlashMusicNowPlayingReader.candidateFrom(listOf(pausedSpotify, playingSpotify)))
    }

    @Test
    fun spotifyLiteSessionIsNeverOffered() {
        assertEquals("com.spotify.lite", MusicProviderMeta.SPOTIFY_LITE_PACKAGE)
        val playingLite = controller(
            packageName = MusicProviderMeta.SPOTIFY_LITE_PACKAGE,
            title = "Spotify Lite Song",
            artist = "Spotify Lite Artist",
            isPlaying = true,
        )
        val pausedLite = controller(
            packageName = MusicProviderMeta.SPOTIFY_LITE_PACKAGE,
            title = " ",
            displayTitle = "Spotify Lite Display Title",
            isPlaying = false,
        )
        assertNull(FlashMusicNowPlayingReader.selectPreferredController(listOf(playingLite)))
        assertNull(FlashMusicNowPlayingReader.selectPreferredController(listOf(playingLite, pausedLite)))
        assertNull(FlashMusicNowPlayingReader.candidateFrom(listOf(playingLite)))
        assertNull(FlashMusicNowPlayingReader.candidateFrom(listOf(pausedLite, playingLite)))

        // A playing Spotify Lite session listed first never beats a paused generic player.
        val pausedGeneric = controller(
            packageName = "example.synthetic.player",
            title = "Generic Song",
            isPlaying = false,
        )
        assertSame(
            pausedGeneric,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(playingLite, pausedGeneric)),
        )
        assertEquals(
            "Generic Song",
            FlashMusicNowPlayingReader.candidateFrom(listOf(playingLite, pausedGeneric))?.title,
        )
    }

    @Test
    fun youTubeMusicCandidateIsStillOffered() {
        val youTube = controller(
            packageName = MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE,
            title = "YouTube Song",
            artist = "YouTube Artist",
            isPlaying = true,
        )
        val candidate = FlashMusicNowPlayingReader.candidateFrom(listOf(youTube))
        assertNotNull(candidate)
        assertEquals("YouTube Song", candidate!!.title)
        assertEquals("YouTube Artist", candidate.artist)
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, candidate.provider)
    }

    @Test
    fun otherPlayerIsChosenWhenSpotifyPlaysAlongsideIt() {
        val playingSpotify = controller(
            packageName = MusicProviderMeta.SPOTIFY_PACKAGE,
            title = "Spotify Song",
            isPlaying = true,
        )
        // Spotify is playing and listed first; the paused YouTube Music session still wins.
        val pausedYouTube = controller(
            packageName = MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE,
            title = "YouTube Song",
            isPlaying = false,
        )
        assertSame(
            pausedYouTube,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(playingSpotify, pausedYouTube)),
        )
        assertEquals(
            "YouTube Song",
            FlashMusicNowPlayingReader.candidateFrom(listOf(playingSpotify, pausedYouTube))?.title,
        )

        val generic = controller(
            packageName = "example.synthetic.player",
            title = "Generic Song",
            isPlaying = true,
        )
        assertSame(
            generic,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(playingSpotify, generic)),
        )
        assertEquals(
            "Generic Song",
            FlashMusicNowPlayingReader.candidateFrom(listOf(playingSpotify, generic))?.title,
        )
    }

    @Test
    fun emptyStateCopyNoLongerInvitesSpotify() {
        val detail = FlashMusicPanelUiState(hasMusicAccess = true).detailText
        assertEquals("Play a song in YouTube Music, then refresh.", detail)
        assertFalse(detail!!.contains("Spotify"))
    }

    private fun controller(
        packageName: String,
        title: String?,
        displayTitle: String? = null,
        artist: String? = null,
        isPlaying: Boolean,
    ): MediaController {
        val context = RuntimeEnvironment.getApplication()
        val session = MediaSession(context, "synthetic-${UUID.randomUUID()}")
        val controller = MediaController(context, session.sessionToken)
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, displayTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .build()
        val playbackState = PlaybackState.Builder()
            .setState(if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, 0L, 1f)
            .build()
        shadowOf(controller).apply {
            setPackageName(packageName)
            setMetadata(metadata)
            setPlaybackState(playbackState)
        }
        return controller
    }
}
