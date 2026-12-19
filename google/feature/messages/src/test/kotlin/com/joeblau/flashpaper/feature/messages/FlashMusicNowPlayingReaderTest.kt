package com.joeblau.flashpaper.feature.messages

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.joeblau.flashpaper.core.music.MusicProviderMeta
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
        val spotify = controller(
            packageName = MusicProviderMeta.SPOTIFY_PACKAGE,
            title = "Spotify Song",
            isPlaying = false,
        )
        assertSame(
            spotify,
            FlashMusicNowPlayingReader.selectPreferredController(listOf(blankYouTube, spotify)),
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

    private fun controller(
        packageName: String,
        title: String?,
        displayTitle: String? = null,
        isPlaying: Boolean,
    ): MediaController {
        val context = RuntimeEnvironment.getApplication()
        val session = MediaSession(context, "synthetic-${UUID.randomUUID()}")
        val controller = MediaController(context, session.sessionToken)
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, displayTitle)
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
