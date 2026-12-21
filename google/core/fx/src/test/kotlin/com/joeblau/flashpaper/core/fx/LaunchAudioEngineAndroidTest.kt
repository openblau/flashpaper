package com.joeblau.flashpaper.core.fx

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchAudioEngineAndroidTest {

    @Before
    fun setUp() {
        FlashpaperLaunchAudioEngine.clearCurrentForTesting()
        FlashpaperLaunchAudioEngine.clearCacheForTesting()
    }

    @After
    fun tearDown() {
        FlashpaperLaunchAudioEngine.clearCurrentForTesting()
        FlashpaperLaunchAudioEngine.clearCacheForTesting()
    }

    @Test
    fun repeatedPreparationReusesTrackAndCompletionWaitsForDrain() = runTest {
        val tracks = mutableListOf<FakeLaunchAudioTrack>()
        val engine = createEngine(tracks)
        var completions = 0
        engine.attachOnFinish { completions += 1 }

        engine.prepare()
        assertEquals(1, tracks.size)
        val track = tracks.single()
        assertSame(track, engine.preparedTrackForTesting)
        assertEquals(track.markerFrame * 2, track.totalWrittenShorts)

        engine.prepare()
        assertEquals(1, tracks.size)
        assertSame(track, engine.preparedTrackForTesting)
        assertEquals(0, completions)

        engine.start()
        engine.prepare()
        assertEquals(1, tracks.size)
        assertSame(track, engine.preparedTrackForTesting)
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        assertEquals(0, completions)

        track.fireDrain()
        track.fireDrain()
        assertEquals(1, completions)
        assertEquals(1, track.releaseCount)
        assertNull(FlashpaperLaunchAudioEngine.current)
    }

    @Test
    fun pauseAndResumeUseThePreparedTrackWithoutRebuildingIt() = runTest {
        val tracks = mutableListOf<FakeLaunchAudioTrack>()
        val engine = createEngine(tracks)
        engine.prepare()
        val track = tracks.single()

        engine.start()
        engine.pause()
        engine.pause()
        assertTrue(engine.isPaused)
        assertEquals(AudioTrack.PLAYSTATE_PAUSED, track.playState)
        assertEquals(1, track.pauseCount)

        engine.resume()
        engine.resume()
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        assertEquals(2, track.playCount)
        assertEquals(1, tracks.size)
        engine.finish()
    }

    private fun createEngine(tracks: MutableList<FakeLaunchAudioTrack>): FlashpaperLaunchAudioEngine {
        val context = RuntimeEnvironment.getApplication()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
        return FlashpaperLaunchAudioEngine(
            context = context,
            audioExecutor = Executor { runnable -> runnable.run() },
            trackFactory = LaunchAudioTrackFactory { _, _ ->
                FakeLaunchAudioTrack().also(tracks::add)
            },
        )
    }

    private class FakeLaunchAudioTrack : LaunchAudioTrack {
        override var state: Int = AudioTrack.STATE_INITIALIZED
        override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
        var totalWrittenShorts = 0
        var markerFrame = 0
        var playCount = 0
        var pauseCount = 0
        var releaseCount = 0
        private var drainListener: (() -> Unit)? = null

        override fun write(samples: ShortArray, offset: Int, size: Int): Int {
            val written = minOf(2, size)
            totalWrittenShorts += written
            return written
        }

        override fun setNotificationMarkerPosition(framePosition: Int): Int {
            markerFrame = framePosition
            return AudioTrack.SUCCESS
        }

        override fun setPlaybackPositionUpdateListener(listener: () -> Unit) {
            drainListener = listener
        }

        override fun setVolume(gain: Float) = Unit

        override fun play() {
            playCount += 1
            playState = AudioTrack.PLAYSTATE_PLAYING
        }

        override fun pause() {
            pauseCount += 1
            playState = AudioTrack.PLAYSTATE_PAUSED
        }

        override fun flush() = Unit

        override fun stop() {
            playState = AudioTrack.PLAYSTATE_STOPPED
        }

        override fun release() {
            releaseCount += 1
            state = AudioTrack.STATE_UNINITIALIZED
        }

        fun fireDrain() {
            drainListener?.invoke()
        }
    }
}
