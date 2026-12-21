package com.joeblau.flashpaper.core.fx

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ConfigurationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RuntimeShader
import android.media.AudioManager
import android.media.AudioTrack
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.Executor

/**
 * Drives the real launch overlay and card dissolve composables. Robolectric never draws a Compose
 * window by itself, so [drawFrame] renders the decor view into a software canvas each frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BurnRenderFallbackComposeTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var frameBitmap: Bitmap? = null

    @Before
    fun setUp() {
        FlashpaperLaunchAudioEngine.clearCurrentForTesting()
        // Warm the process Fire.png cache so the overlay's asset prep completes without IO waits.
        assertNotNull(runBlocking { FlashpaperAssetCache.getOrLoadFireBitmap(RuntimeEnvironment.getApplication()) })
    }

    @After
    fun tearDown() {
        FlashpaperLaunchAudioEngine.clearCurrentForTesting()
    }

    // -------------------------------------------------------------------------
    // C0417: runtime shader creation and draw-time failures fall back to Canvas
    // -------------------------------------------------------------------------

    @Test
    fun launchShaderCreationFailureRendersCanvasFallbackAndDispatchesFirstFrame() {
        val probe = RecordingProbe()
        val run = runLaunchOverlay(
            environment = BurnFxRenderEnvironment(
                launchShaderFactory = { _, _ -> throw IllegalArgumentException("synthetic AGSL compile error") },
                frameProbe = probe,
            ),
        )

        assertTrue("Canvas fallback must dispatch the first frame", run.interactionReady)
        assertEquals(0, run.finishes)
        assertTrue(probe.ember(BurnRenderPath.LAUNCH_CANVAS).isNotEmpty())
        assertTrue(probe.shader(BurnRenderPath.LAUNCH_AGSL).isEmpty())
    }

    @Test
    fun launchShaderUniformFailureAtDrawTimeSwitchesToCanvasFallback() {
        val probe = RecordingProbe()
        var uniformAttempts = 0
        val run = runLaunchOverlay(
            environment = BurnFxRenderEnvironment(
                launchShaderFactory = { _, _ ->
                    object : RuntimeShader(BurnShaderSource.LAUNCH_BURN_AGSL) {
                        override fun setFloatUniform(
                            uniformName: String,
                            value1: Float,
                            value2: Float,
                            value3: Float,
                            value4: Float,
                        ) {
                            uniformAttempts += 1
                            throw IllegalStateException("synthetic uniform failure")
                        }
                    }
                },
                frameProbe = probe,
            ),
        )

        assertTrue(uniformAttempts >= 1)
        assertTrue("Canvas fallback must dispatch the first frame", run.interactionReady)
        assertTrue(probe.ember(BurnRenderPath.LAUNCH_CANVAS).isNotEmpty())
        assertTrue(probe.shader(BurnRenderPath.LAUNCH_AGSL).isEmpty())
    }

    @Test
    fun cardShaderUniformFailureInLayerSwitchesToLegacyPathAndCompletes() {
        setReportedGlEsVersion(0x0002_0000)
        val probe = RecordingProbe()
        var uniformAttempts = 0
        val state = FlashpaperCardDissolveState(initialSeed = 42f)
        state.fireBitmap = FlashpaperAssetCache.cachedFireBitmap
        var completions = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalBurnFxRenderEnvironment provides BurnFxRenderEnvironment(
                    cardShaderFactory = {
                        object : RuntimeShader(BurnShaderSource.CARD_DISSOLVE_AGSL) {
                            override fun setFloatUniform(
                                uniformName: String,
                                value1: Float,
                                value2: Float,
                                value3: Float,
                                value4: Float,
                            ) {
                                if (uniformName == "uFrame") {
                                    uniformAttempts += 1
                                    throw IllegalStateException("synthetic uniform failure")
                                }
                            }
                        }
                    },
                    frameProbe = probe,
                ),
            ) {
                CardUnderTest(state = state, onFinished = { completions += 1 })
            }
        }

        pumpFrames(80) { state.isCompleted }

        assertTrue(uniformAttempts >= 1)
        assertTrue(state.isCompleted)
        assertEquals(1, completions)
        assertTrue(probe.shader(BurnRenderPath.CARD_AGSL).isEmpty())
        assertTrue(probe.ember(BurnRenderPath.CARD_LEGACY_CANVAS).isNotEmpty())
    }

    // -------------------------------------------------------------------------
    // C0418: GL surfaces mount only when the device reports OpenGL ES 3.0
    // -------------------------------------------------------------------------

    @Test
    @Config(sdk = [30])
    fun launchOverlayOnGlEs2DeviceNeverCreatesGlSurfaceAndUsesCanvas() {
        setReportedGlEsVersion(0x0002_0000)
        val probe = RecordingProbe()
        val run = runLaunchOverlay(environment = BurnFxRenderEnvironment(frameProbe = probe))

        assertEquals(0, glSurfaceViewCount())
        assertTrue("Canvas fallback must dispatch the first frame", run.interactionReady)
        assertTrue(probe.ember(BurnRenderPath.LAUNCH_CANVAS).isNotEmpty())
        // C0415 on the Canvas path: embers and the contour use the same burn time every frame.
        probe.assertEmberMatchesShader(BurnRenderPath.LAUNCH_CANVAS)
    }

    @Test
    @Config(sdk = [30])
    fun launchOverlayOnGlEs3DeviceMountsGlSurface() {
        setReportedGlEsVersion(0x0003_0000)
        runLaunchOverlay(environment = BurnFxRenderEnvironment(), maxFrames = 20)
        assertEquals(1, glSurfaceViewCount())
    }

    @Test
    @Config(sdk = [30])
    fun cardDissolveOnGlEs2DeviceNeverCreatesGlSurfaceAndUsesCanvas() {
        setReportedGlEsVersion(0x0002_0000)
        val probe = RecordingProbe()
        val state = FlashpaperCardDissolveState(initialSeed = 42f)
        state.fireBitmap = FlashpaperAssetCache.cachedFireBitmap
        var completions = 0
        var glViewsWhileDissolving = -1
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalBurnFxRenderEnvironment provides BurnFxRenderEnvironment(frameProbe = probe)) {
                CardUnderTest(state = state, onFinished = { completions += 1 })
            }
        }

        pumpFrames(80) {
            if (state.isDissolving && state.progress > 0.2f && glViewsWhileDissolving < 0) {
                glViewsWhileDissolving = glSurfaceViewCount()
            }
            state.isCompleted
        }

        assertEquals(0, glViewsWhileDissolving)
        assertEquals(1, completions)
        assertTrue(probe.ember(BurnRenderPath.CARD_LEGACY_CANVAS).isNotEmpty())
        // C0416 on the legacy Canvas path.
        probe.assertEmberMatchesShader(BurnRenderPath.CARD_LEGACY_CANVAS)
    }

    @Test
    @Config(sdk = [30])
    fun cardDissolveOnGlEs3DeviceMountsGlSurface() {
        setReportedGlEsVersion(0x0003_0000)
        val state = FlashpaperCardDissolveState(initialSeed = 42f)
        state.fireBitmap = FlashpaperAssetCache.cachedFireBitmap
        var glViewsWhileDissolving = -1
        compose.mainClock.autoAdvance = false
        compose.setContent { CardUnderTest(state = state, onFinished = {}) }

        pumpFrames(80) {
            if (state.isDissolving && state.progress > 0.2f && glViewsWhileDissolving < 0) {
                glViewsWhileDissolving = glSurfaceViewCount()
            }
            state.isCompleted
        }
        assertEquals(1, glViewsWhileDissolving)
    }

    // -------------------------------------------------------------------------
    // C0415 / C0416: embers run on the exact shader time each frame
    // -------------------------------------------------------------------------

    @Test
    fun launchAgslEmbersUseTheShaderUniformTimeEveryFrame() {
        val probe = RecordingProbe()
        val run = runLaunchOverlay(environment = BurnFxRenderEnvironment(frameProbe = probe))

        assertTrue(run.interactionReady)
        val shaderTimes = probe.shader(BurnRenderPath.LAUNCH_AGSL)
        assertTrue(shaderTimes.size >= 10)
        assertTrue("burn must advance past the interaction handoff", shaderTimes.max() >= 0.8f)
        probe.assertEmberMatchesShader(BurnRenderPath.LAUNCH_AGSL)
    }

    @Test
    fun cardAgslEmbersFollowTheDissolveShaderTimeAcrossTheTimeline() {
        val probe = RecordingProbe()
        val state = FlashpaperCardDissolveState(initialSeed = 42f)
        state.fireBitmap = FlashpaperAssetCache.cachedFireBitmap
        val perFrame = mutableListOf<Triple<Float, Float, Float>>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalBurnFxRenderEnvironment provides BurnFxRenderEnvironment(frameProbe = probe)) {
                CardUnderTest(state = state, onFinished = {})
            }
        }

        pumpFrames(80, afterDraw = {
            val shader = probe.shader(BurnRenderPath.CARD_AGSL).lastOrNull()
            val ember = probe.ember(BurnRenderPath.CARD_AGSL).lastOrNull()
            if (state.isDissolving && shader != null && ember != null) {
                perFrame += Triple(state.shaderTimeSec, shader, ember)
            }
        }) { state.isCompleted }

        assertTrue(state.isCompleted)
        assertTrue("expected a frame per vsync across 0.52s", perFrame.size >= 20)
        for ((stateTime, shaderTime, emberTime) in perFrame) {
            assertEquals(stateTime, shaderTime, 1e-5f)
            assertEquals(shaderTime, emberTime, 1e-5f)
        }
        val times = perFrame.map { it.second }
        assertTrue(times.min() < 0.1f)
        assertTrue(times.max() > 1.1f)
    }

    // -------------------------------------------------------------------------
    // C0425: a supplied engine survives a theme change and completes once
    // -------------------------------------------------------------------------

    @Test
    fun suppliedAudioEngineSurvivesThemeChangeAndFinishesOnlyAtHandoff() {
        val context = RuntimeEnvironment.getApplication()
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode =
            AudioManager.RINGER_MODE_NORMAL
        val probe = RecordingProbe()
        val tracks = mutableListOf<RecordingTrack>()
        val engine = FlashpaperLaunchAudioEngine(
            context = context,
            audioExecutor = Executor { it.run() },
            trackFactory = LaunchAudioTrackFactory { _, _ -> RecordingTrack().also(tracks::add) },
        )
        var engineCompletions = 0
        engine.attachOnFinish { engineCompletions += 1 }
        var darkSheet by mutableStateOf(false)
        var interactionReady = false
        var finishes = 0
        val paper = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalBurnFxRenderEnvironment provides BurnFxRenderEnvironment(
                    frameProbe = probe,
                ),
            ) {
                FlashpaperLaunchBurnOverlay(
                    audioEngine = engine,
                    darkSheetOverride = darkSheet,
                    reduceMotionOverride = false,
                    bitmapLoader = { _, _ -> paper },
                    onInteractionReady = { interactionReady = true },
                    onFinished = { finishes += 1 },
                )
            }
        }
        pumpFrames(2)

        compose.runOnIdle { darkSheet = true }
        pumpFrames(2)
        assertEquals("theme change must not finish the reused engine", 0, engineCompletions)
        assertSame(engine, FlashpaperLaunchAudioEngine.current)

        // The restarted timeline still prepares and plays the same engine.
        waitForRealTime { tracks.isNotEmpty() }
        pumpFrames(200, realTimeSleepMs = 2) { tracks.any { it.playCount > 0 } }
        assertEquals(1, tracks.size)
        assertTrue("restarted timeline must start playback", tracks.single().playCount > 0)
        assertEquals(0, engineCompletions)

        pumpFrames(200) { interactionReady }
        assertTrue(interactionReady)
        assertEquals("engine finishes exactly once, at handoff", 1, engineCompletions)
        assertEquals(0, finishes)
        val renderedTimes = probe.shader(BurnRenderPath.LAUNCH_AGSL) + probe.shader(BurnRenderPath.LAUNCH_CANVAS)
        assertTrue(
            "Burn shader time must advance past 0f after in-place theme change, got $renderedTimes",
            renderedTimes.any { it > 0.25f },
        )
    }

    // -------------------------------------------------------------------------
    // Harness
    // -------------------------------------------------------------------------

    private class LaunchRun(val interactionReady: Boolean, val finishes: Int)

    private fun runLaunchOverlay(environment: BurnFxRenderEnvironment, maxFrames: Int = 150): LaunchRun {
        val paper = Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888)
        var interactionReady = false
        var finishes = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalBurnFxRenderEnvironment provides environment) {
                FlashpaperLaunchBurnOverlay(
                    audioEngine = FlashpaperLaunchAudioEngine(context = null),
                    darkSheetOverride = false,
                    reduceMotionOverride = false,
                    bitmapLoader = { _, _ -> paper },
                    onInteractionReady = { interactionReady = true },
                    onFinished = { finishes += 1 },
                )
            }
        }
        pumpFrames(maxFrames, realTimeSleepMs = 2) { interactionReady || finishes > 0 }
        return LaunchRun(interactionReady, finishes)
    }

    @Composable
    private fun CardUnderTest(state: FlashpaperCardDissolveState, onFinished: () -> Unit) {
        FlashpaperCardDissolveContainer(
            state = state,
            isDissolving = true,
            reduceMotionOverride = false,
            onDissolveFinished = onFinished,
            modifier = Modifier.size(120.dp),
            content = {},
        )
    }

    private fun setReportedGlEsVersion(version: Int) {
        val activityManager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).setDeviceConfigurationInfo(
            ConfigurationInfo().apply { reqGlEsVersion = version },
        )
        assertEquals(version >= 0x0003_0000, deviceSupportsGlEs3(compose.activity))
    }

    private fun drawFrame() {
        val decor = compose.activity.window.decorView
        val width = decor.width.coerceAtLeast(1)
        val height = decor.height.coerceAtLeast(1)
        val bitmap = frameBitmap?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { frameBitmap = it }
        decor.draw(Canvas(bitmap))
    }

    private fun pumpFrames(
        maxFrames: Int,
        realTimeSleepMs: Long = 0L,
        afterDraw: () -> Unit = {},
        until: () -> Boolean = { false },
    ) {
        repeat(maxFrames) {
            if (until()) return
            if (realTimeSleepMs > 0L) Thread.sleep(realTimeSleepMs)
            ShadowLooper.idleMainLooper()
            drawFrame()
            afterDraw()
            ShadowLooper.idleMainLooper()
            compose.mainClock.advanceTimeByFrame()
        }
    }

    private fun waitForRealTime(timeoutMs: Long = 20_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            ShadowLooper.idleMainLooper()
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun glSurfaceViewCount(): Int {
        fun count(view: View): Int {
            val self = if (view is FlashpaperGlSurfaceView) 1 else 0
            if (view !is ViewGroup) return self
            return self + (0 until view.childCount).sumOf { count(view.getChildAt(it)) }
        }
        return count(compose.activity.window.decorView)
    }

    private class RecordingProbe : BurnFrameProbe {
        private val events = mutableListOf<Triple<BurnRenderPath, Boolean, Float>>()

        override fun onShaderTime(path: BurnRenderPath, timeSec: Float) {
            events += Triple(path, true, timeSec)
        }

        override fun onEmberTime(path: BurnRenderPath, timeSec: Float) {
            events += Triple(path, false, timeSec)
        }

        fun shader(path: BurnRenderPath): List<Float> =
            events.filter { it.first == path && it.second }.map { it.third }

        fun ember(path: BurnRenderPath): List<Float> =
            events.filter { it.first == path && !it.second }.map { it.third }

        /** Every ember draw must use the time the same renderer last handed to its shader. */
        fun assertEmberMatchesShader(path: BurnRenderPath) {
            var lastShader: Float? = null
            var checked = 0
            for ((eventPath, isShader, time) in events) {
                if (eventPath != path) continue
                if (isShader) {
                    lastShader = time
                } else {
                    val shaderTime = lastShader
                    assertNotNull("ember drawn before any shader time on $path", shaderTime)
                    assertEquals(shaderTime!!, time, 1e-5f)
                    checked += 1
                }
            }
            assertTrue("expected ember frames on $path", checked > 0)
            assertFalse(
                "expected the burn to advance on $path",
                shader(path).all { it == 0f },
            )
        }
    }

    private class RecordingTrack : LaunchAudioTrack {
        override var state: Int = AudioTrack.STATE_INITIALIZED
        override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
        var playCount = 0

        override fun write(samples: ShortArray, offset: Int, size: Int): Int = size
        override fun setNotificationMarkerPosition(framePosition: Int): Int = AudioTrack.SUCCESS
        override fun setPlaybackPositionUpdateListener(listener: () -> Unit) = Unit
        override fun setVolume(gain: Float) = Unit
        override fun play() {
            playCount += 1
            playState = AudioTrack.PLAYSTATE_PLAYING
        }
        override fun pause() {
            playState = AudioTrack.PLAYSTATE_PAUSED
        }
        override fun flush() = Unit
        override fun stop() {
            playState = AudioTrack.PLAYSTATE_STOPPED
        }
        override fun release() {
            state = AudioTrack.STATE_UNINITIALIZED
        }
    }
}
