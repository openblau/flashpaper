package com.joeblau.flashpaper.core.fx

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class Pack5FxInvariantsTest {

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
    fun attachOnFinishInvokesImmediatelyIfAlreadyFinishedAndOtherwiseOnceOnFinish() {
        val engine = FlashpaperLaunchAudioEngine(context = null)
        var attachedCalls = 0
        assertTrue(engine.attachOnFinish { attachedCalls += 1 })
        assertEquals(0, attachedCalls)

        engine.finish()
        assertEquals(1, attachedCalls)

        // Attaching after finish() must execute immediately and return false instead of dropping callback.
        var lateCalls = 0
        assertFalse(engine.attachOnFinish { lateCalls += 1 })
        assertEquals(1, lateCalls)
    }

    @Test
    fun fadeOutBeforeInteractionFadesVolumeOver60msAndStopsAtHandoff() = runTest {
        val context = RuntimeEnvironment.getApplication()
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode =
            AudioManager.RINGER_MODE_NORMAL
        val volumes = mutableListOf<Float>()
        var released = 0
        val track = object : LaunchAudioTrack {
            override val state: Int = AudioTrack.STATE_INITIALIZED
            override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
            override fun write(samples: ShortArray, offset: Int, size: Int): Int = size
            override fun setNotificationMarkerPosition(framePosition: Int): Int = AudioTrack.SUCCESS
            override fun setPlaybackPositionUpdateListener(listener: () -> Unit) = Unit
            override fun setVolume(gain: Float) { volumes += gain }
            override fun play() { playState = AudioTrack.PLAYSTATE_PLAYING }
            override fun pause() { playState = AudioTrack.PLAYSTATE_PAUSED }
            override fun flush() = Unit
            override fun stop() { playState = AudioTrack.PLAYSTATE_STOPPED }
            override fun release() { released += 1 }
        }
        val engine = FlashpaperLaunchAudioEngine(
            context = context,
            audioExecutor = Executor { it.run() },
            trackFactory = LaunchAudioTrackFactory { _, _ -> track },
        )
        engine.prepare()
        engine.start()
        engine.setFadeOutBeforeInteraction(true)

        engine.update(timeUntilInteractionSec = 0.03f)
        assertTrue("Expected attenuated fade volume in (0, 1), got $volumes", volumes.any { it in 0.01f..0.99f })

        engine.update(timeUntilInteractionSec = 0f)
        assertEquals(1, released)
        assertNull(FlashpaperLaunchAudioEngine.current)
    }

    @Test
    fun mixSpatialBurnStemsHandlesUltraShortStemsWithoutReverbAt44kAnd192k() {
        for (sampleRate in listOf(44_100, 192_000)) {
            val stems = mapOf(
                SpatialBurnSource.FLAME_RIGHT to FloatArray(10) { 0.5f },
                SpatialBurnSource.FLAME_LEFT to FloatArray(5) { -0.5f },
            )
            val mixed = WavPcmMixer.mixSpatialBurnStems(
                stems = stems,
                sampleRate = sampleRate,
                includeSmallRoomReverb = false,
            )
            assertEquals(10 * 2, mixed.size)
        }
    }
}
