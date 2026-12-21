package com.joeblau.flashpaper.core.fx

import android.opengl.GLES30
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

class BurnFxAndAudioTest {

    @After
    fun tearDown() {
        FlashpaperLaunchAudioEngine.clearCurrentForTesting()
        FlashpaperLaunchAudioEngine.clearCacheForTesting()
    }

    // -------------------------------------------------------------------------
    // 1. AGSL & OpenGL ES 3.0 Shader Source Invariants
    // -------------------------------------------------------------------------

    @Test
    fun agslLaunchShaderHasExactUniformsConstantsAndSkslSafety() {
        val src = BurnShaderSource.LAUNCH_BURN_AGSL
        assertTrue(src.contains("uniform float4 uFrame;"))
        assertTrue(src.contains("uniform float2 uPaperSize;"))
        assertTrue(src.contains("uniform float2 uFireSize;"))
        assertTrue(src.contains("uniform shader uPaper;"))
        assertTrue(src.contains("uniform shader uFire;"))
        assertTrue(src.contains("half4 main(float2 fragCoord)"))
        // Exact Flashpaper.metal constants preserved 1:1
        assertTrue(src.contains("t * 1.44 - 0.155"))
        assertTrue(src.contains("p * 385.0"))
        assertTrue(src.contains("t * 0.68"))
        assertTrue(src.contains("116.0"))
        assertTrue(src.contains("0.78 - h * 3.3"))
        // SkSL RuntimeShader forbids uint and bitwise operators, and predefines saturate()
        assertFalse("AGSL must not use uint", Regex("\\buint\\b").containsMatchIn(src))
        assertFalse("AGSL must not use bitwise shift", src.contains(">>"))
        assertFalse("AGSL must not use bitwise xor", src.contains("^="))
        assertFalse("AGSL must not redeclare built-in saturate()", src.contains("float saturate("))
        // Coarse-band branching guards
        assertTrue(src.contains("distance >= -0.09"))
        assertTrue(src.contains("distance > 0.03"))
    }

    @Test
    fun agslCardDissolveShaderHasContentUniformAndConvergenceFlash() {
        val src = BurnShaderSource.CARD_DISSOLVE_AGSL
        assertTrue(src.contains("uniform shader uContent;"))
        assertTrue(src.contains("uniform shader uFire;"))
        assertTrue(src.contains("uniform float4 uFrame;"))
        assertTrue(src.contains("half4 main(float2 fragCoord)"))
        assertTrue(src.contains("lastPatch"))
        assertTrue(src.contains("ignitionAt"))
        assertTrue(src.contains("smoothstep(0.79, 0.96, t)"))
        assertTrue(src.contains("smoothstep(0.96, 1.14, t)"))
        assertTrue(src.contains("smoothstep(-0.009, 0.009, d)"))
        assertTrue(src.contains("base - t > 0.442"))
        assertTrue(src.contains("base - t < -0.602"))
        assertTrue(src.contains("t > 0.79 && t < 1.14"))
        assertTrue(src.contains("d > -0.009"))
        assertFalse("AGSL must not use uint", Regex("\\buint\\b").containsMatchIn(src))
        assertFalse("AGSL must not use bitwise shift", src.contains(">>"))
        assertFalse("AGSL must not redeclare built-in saturate()", src.contains("float saturate("))
        // Ensure main() evaluates lastPatch(seed) only once (1 definition + 1 call)
        assertEquals(2, Regex("\\blastPatch\\(").findAll(src).count())
    }

    @Test
    fun gles30ShadersPreserveVersion300EsMurmur3MrtAndInstancing() {
        val shaders = listOf(
            BurnShaderSource.BURN_VERTEX_GLSL,
            BurnShaderSource.BURN_FRAGMENT_GLSL,
            BurnShaderSource.CARD_MRT_FRAGMENT_GLSL,
            BurnShaderSource.CARD_OVERLAY_FRAGMENT_GLSL,
            BurnShaderSource.EMBER_VERTEX_GLSL,
            BurnShaderSource.EMBER_FRAGMENT_GLSL,
        )
        shaders.forEach { shader ->
            assertTrue("Shader must start with #version 300 es", shader.startsWith("#version 300 es"))
        }

        // Exact Murmur3 finalizer constants in GLSL ES 3.0 shaders
        assertTrue(BurnShaderSource.BURN_FRAGMENT_GLSL.contains("0x7feb352du"))
        assertTrue(BurnShaderSource.BURN_FRAGMENT_GLSL.contains("0x846ca68bu"))
        assertTrue(BurnShaderSource.BURN_FRAGMENT_GLSL.contains("7919u"))

        // MRT outputs in card fragment shader
        assertTrue(BurnShaderSource.CARD_MRT_FRAGMENT_GLSL.contains("layout(location = 0) out vec4 outLight;"))
        assertTrue(BurnShaderSource.CARD_MRT_FRAGMENT_GLSL.contains("layout(location = 1) out vec4 outRemaining;"))
        assertTrue(BurnShaderSource.CARD_MRT_FRAGMENT_GLSL.contains("floatBitsToUint(-uFrame.w)"))

        // Instanced embers vertex shader
        assertTrue(BurnShaderSource.EMBER_VERTEX_GLSL.contains("gl_InstanceID"))
        assertTrue(BurnShaderSource.EMBER_VERTEX_GLSL.contains("gl_VertexID"))
        assertTrue(BurnShaderSource.EMBER_FRAGMENT_GLSL.contains("exp(-r2 * 90.0)"))
        assertTrue(BurnShaderSource.EMBER_FRAGMENT_GLSL.contains("exp(-r2 * 10.0) * 0.48"))
    }

    @Test
    fun runtimeShaderCreationFailureSelectsFallbackResource() {
        val fallback = renderResourceOrNull<String> {
            throw IllegalArgumentException("synthetic shader compilation failure")
        }
        assertNull(fallback)
        assertEquals("shader", renderResourceOrNull { "shader" })
    }

    // -------------------------------------------------------------------------
    // 2. Choreography Timing, Reduce Motion, and Drawable Resolution Caps
    // -------------------------------------------------------------------------

    @Test
    fun launchAndCardDissolveTimingBoundsMatchApple() {
        assertEquals(1.26f, BurnChoreography.LAUNCH_DURATION_SEC, 1e-5f)
        assertEquals(0.86f, BurnChoreography.LAUNCH_INTERACTION_HANDOFF_SEC, 1e-5f)
        assertEquals(1650L, BurnChoreography.LAUNCH_SAFETY_DEADLINE_MS)
        assertEquals(0.52f, BurnChoreography.CARD_DISSOLVE_DURATION_SEC, 1e-5f)
        assertEquals(0.18f, BurnChoreography.REDUCE_MOTION_FADE_DURATION_SEC, 1e-5f)
        assertEquals(156, BurnChoreography.EMBER_INSTANCE_COUNT)
        assertTrue(BurnChoreography.LAUNCH_DURATION_SEC < 2.0f)

        // progressForElapsed bounds
        assertEquals(0f, BurnChoreography.progressForElapsed(-0.2f), 1e-5f)
        assertEquals(0f, BurnChoreography.progressForElapsed(0f), 1e-5f)
        assertEquals(0.5f, BurnChoreography.progressForElapsed(0.63f), 1e-4f)
        assertEquals(1f, BurnChoreography.progressForElapsed(1.26f), 1e-5f)
        assertEquals(1f, BurnChoreography.progressForElapsed(5.0f), 1e-5f)
        assertEquals(1f, BurnChoreography.progressForElapsed(0.5f, totalSec = 0f), 1e-5f)

        // Card dissolve maps 0..0.52s -> 0..1.26s linearly (~2.423x speed)
        assertEquals(0f, BurnChoreography.cardShaderTime(0f), 1e-5f)
        assertEquals(0.63f, BurnChoreography.cardShaderTime(0.26f), 1e-4f)
        assertEquals(1.26f, BurnChoreography.cardShaderTime(0.52f), 1e-4f)
        assertEquals(1.26f, BurnChoreography.cardShaderTime(1.0f), 1e-4f)
    }

    @Test
    fun audioHandoffGainLinearlyFadesOverFinal60Ms() {
        assertEquals(1.0f, BurnChoreography.audioHandoffGain(0.20f), 1e-5f)
        assertEquals(1.0f, BurnChoreography.audioHandoffGain(0.06f), 1e-5f)
        assertEquals(0.5f, BurnChoreography.audioHandoffGain(0.03f), 1e-4f)
        assertEquals(0.0f, BurnChoreography.audioHandoffGain(0.0f), 1e-5f)
        assertEquals(0.0f, BurnChoreography.audioHandoffGain(-0.05f), 1e-5f)
    }

    @Test
    fun reduceMotionFadeCurveEasesOutCleanlyOver180Ms() {
        assertEquals(1.0f, BurnChoreography.reduceMotionAlpha(0f), 1e-5f)
        val mid = BurnChoreography.reduceMotionAlpha(0.09f)
        // Ease-out fades faster initially so alpha at midpoint is < 0.5
        assertTrue("Expected ease-out midpoint < 0.5, got $mid", mid in 0.1f..0.49f)
        assertEquals(0.0f, BurnChoreography.reduceMotionAlpha(0.18f), 1e-5f)
        assertEquals(0.0f, BurnChoreography.reduceMotionAlpha(0.50f), 1e-5f)

        var prev = 1.01f
        for (step in 0..18) {
            val a = BurnChoreography.reduceMotionAlpha(step * 0.01f)
            assertTrue("Alpha must monotonically decrease", a <= prev)
            prev = a
        }
    }

    @Test
    fun drawableResolutionCapMatches1800PxLaunchAnd1400PxCard() {
        // Portrait 1440x3120 capped at 1800px longest edge
        val (lw, lh) = BurnChoreography.scaledDrawableSize(1440, 3120, BurnChoreography.LAUNCH_MAX_DRAWABLE_EDGE_PX)
        assertEquals(1800, lh)
        assertEquals(831, lw)

        // Portrait 1440x3120 capped at 1400px longest edge
        val (cw, ch) = BurnChoreography.scaledDrawableSize(1440, 3120, BurnChoreography.CARD_MAX_DRAWABLE_EDGE_PX)
        assertEquals(1400, ch)
        assertEquals(646, cw)

        // Smaller viewport unchanged
        val (sw, sh) = BurnChoreography.scaledDrawableSize(720, 1280, BurnChoreography.LAUNCH_MAX_DRAWABLE_EDGE_PX)
        assertEquals(720, sw)
        assertEquals(1280, sh)
    }

    @Test
    fun glCapabilityUploadSizingAndTeardownRecoverCleanly() {
        assertFalse(isGlEs3VersionSupported(0))
        assertFalse(isGlEs3VersionSupported(0x0002_0000))
        assertTrue(isGlEs3VersionSupported(0x0003_0000))
        assertTrue(isGlEs3VersionSupported(0x0003_0001))

        assertTrue(isTextureUploadSuccessful(7, GLES30.GL_NO_ERROR))
        assertFalse(isTextureUploadSuccessful(0, GLES30.GL_NO_ERROR))
        assertFalse(isTextureUploadSuccessful(7, GLES30.GL_INVALID_OPERATION))

        val sizingActions = mutableListOf<String>()
        val setFixed: (Int, Int) -> Unit = { width, height ->
            sizingActions += "fixed:$width:$height"
        }
        val setFromLayout = { sizingActions += "layout" }
        applyGlDrawableSize(1440, 3120, 1800, setFixed, setFromLayout)
        applyGlDrawableSize(720, 1280, 1800, setFixed, setFromLayout)
        applyGlDrawableSize(0, 1280, 1800, setFixed, setFromLayout)
        assertEquals(listOf("fixed:831:1800", "layout", "layout"), sizingActions)

        val teardownActions = mutableListOf<String>()
        var queuedRelease: (() -> Unit)? = null
        teardownGlRenderer(
            resume = { teardownActions += "resume" },
            queueEvent = { event ->
                teardownActions += "queue"
                queuedRelease = event
            },
            release = { teardownActions += "release" },
            post = { action ->
                teardownActions += "post"
                action()
            },
            pause = { teardownActions += "pause" },
        )
        assertEquals(listOf("resume", "queue"), teardownActions)
        queuedRelease?.invoke()
        assertEquals(listOf("resume", "queue", "release", "post", "pause"), teardownActions)
    }

    @Test
    fun launchEffectClockExcludesBackgroundTimeAcrossRepeatedPauses() {
        val second = 1_000_000_000L
        val clock = LaunchEffectClock()
        clock.start(second)
        clock.start(second + second / 10)
        assertEquals(0.25f, clock.elapsedSeconds(second + second / 4), 1e-5f)
        clock.pause()
        clock.pause()
        assertEquals(0.25f, clock.elapsedSeconds(second * 8), 1e-5f)

        clock.resume()
        clock.resume()
        assertEquals(0.25f, clock.elapsedSeconds(second * 2), 1e-5f)
        assertEquals(0.50f, clock.elapsedSeconds(second * 2 + second / 4), 1e-5f)
        clock.pause()
        clock.resume()
        assertEquals(0.50f, clock.elapsedSeconds(second * 4), 1e-5f)
    }

    @Test
    fun launchAndCardEmbersShareTheirShaderTimeDomains() {
        for (progress in listOf(0f, 0.2f, 0.5f, 0.9f, 1f)) {
            val burnTime = progress * BurnChoreography.LAUNCH_DURATION_SEC
            assertEquals(progress, BurnChoreography.progressForElapsed(burnTime), 1e-5f)
            assertEquals(
                burnTime,
                BurnChoreography.progressForElapsed(burnTime) * BurnChoreography.LAUNCH_DURATION_SEC,
                1e-5f,
            )
        }
        for (elapsed in listOf(0f, 0.1f, 0.26f, 0.52f)) {
            val progress = BurnChoreography.progressForElapsed(
                elapsed,
                BurnChoreography.CARD_DISSOLVE_DURATION_SEC,
            )
            assertEquals(
                progress * BurnChoreography.LAUNCH_DURATION_SEC,
                BurnChoreography.cardShaderTime(elapsed),
                1e-5f,
            )
        }
    }

    // -------------------------------------------------------------------------
    // 3. Procedural Burn Front & Seeded Card Dissolve Field
    // -------------------------------------------------------------------------

    @Test
    fun downwardBurnFrontMovesFromAboveTopToPastBottomWithTrailMargin() {
        val startY = BurnChoreography.burnFrontY(progress = 0f)
        val midY = BurnChoreography.burnFrontY(progress = 0.45f)
        val endY = BurnChoreography.burnFrontY(progress = 1.0f)

        assertTrue("Start burn front should sit above top edge (got $startY)", startY < 0f)
        assertTrue("Mid burn front should cross viewport (got $midY)", midY in 0.25f..0.95f)
        // Must exceed 1.0 + 0.38 flame trail so zero opaque/flame pixels remain at t=1.26s
        assertTrue("End burn front should clear bottom + trail (got $endY)", endY > 1.38f)
    }

    @Test
    fun cardIgnitionFieldEatsAllFourEdgesPreservesCenterAndVariesBySeed() {
        val aspect = 120f / 240f
        val seeds = listOf(53f, 871f)
        var previousMidSample: List<Float>? = null

        for (seedFloat in seeds) {
            val seedBits = seedFloat.toBits().toUInt()
            // Center must remain unburned at mid-burn (t = 0.45)
            val centerIgnition = BurnChoreography.ignitionAt(0.5f, 0.5f, aspect, seedBits)
            assertTrue("Center should remain unburned at t=0.45 (ignition=$centerIgnition)", centerIgnition - 0.45f > 0.16f)

            // All four borders must already be burned at t = 0.45
            val samples = 24
            for (i in 0..samples) {
                val frac = i.toFloat() / samples.toFloat()
                assertTrue("Top edge burned at t=0.45", BurnChoreography.ignitionAt(frac, 0f, aspect, seedBits) < 0.45f)
                assertTrue("Bottom edge burned at t=0.45", BurnChoreography.ignitionAt(frac, 1f, aspect, seedBits) < 0.45f)
                assertTrue("Left edge burned at t=0.45", BurnChoreography.ignitionAt(0f, frac, aspect, seedBits) < 0.45f)
                assertTrue("Right edge burned at t=0.45", BurnChoreography.ignitionAt(1f, frac, aspect, seedBits) < 0.45f)
            }

            // Entire grid must be completely consumed by t = 1.26s and strictly monotonic in time
            val grid = mutableListOf<Float>()
            for (iy in 0..20) {
                for (ix in 0..10) {
                    val u = ix / 10f
                    val v = iy / 20f
                    val ign = BurnChoreography.ignitionAt(u, v, aspect, seedBits)
                    assertTrue("All points ignite after t=0 (got $ign)", ign > -0.25f)
                    assertTrue("All points consumed before t=1.26s (got $ign)", ign - 1.26f < -0.009f)
                    // Monotonicity: remaining at t=0.65 <= remaining at t=0.45
                    val remMid = BurnChoreography.smoothstep(-0.009f, 0.009f, ign - 0.45f)
                    val remLate = BurnChoreography.smoothstep(-0.009f, 0.009f, ign - 0.65f)
                    assertTrue("Burn mask must be monotonically non-increasing", remLate <= remMid + 1e-6f)
                    grid.add(ign)
                }
            }

            previousMidSample?.let { prev ->
                assertNotEquals("Distinct seeds must produce distinct card burn fields", prev, grid)
            }
            previousMidSample = grid
        }
    }

    // -------------------------------------------------------------------------
    // 4. Deterministic Ember Particle Simulation
    // -------------------------------------------------------------------------

    @Test
    fun launchEmberParticlesAreDeterministicAndExtinguishBeforeEnd() {
        assertTrue(
            "No launch embers should be alive at t=0",
            BurnChoreography.emberParticles(progress = 0f, cardMode = false).isEmpty(),
        )
        assertTrue(
            "All launch embers must extinguish before t=1.26s",
            BurnChoreography.emberParticles(progress = 1.0f, cardMode = false).isEmpty(),
        )

        val runA = BurnChoreography.emberParticles(progress = 0.50f, cardMode = false)
        val runB = BurnChoreography.emberParticles(progress = 0.50f, cardMode = false)
        assertEquals("Ember simulation must be deterministic", runA, runB)
        assertTrue("Mid-burn should have active embers", runA.isNotEmpty())
        assertTrue("Active embers must not exceed instance budget", runA.size <= BurnChoreography.EMBER_INSTANCE_COUNT)

        for (p in runA) {
            assertTrue("Brightness in (0, 1]", p.brightness in 0f..1f)
            assertTrue("Stretch in [1, 2]", p.stretch in 1f..2.0001f)
            assertTrue("Positive particle size", p.size > 0f)
            val tangentLen = hypot(p.tangentX.toDouble(), p.tangentY.toDouble()).toFloat()
            assertEquals("Tangent must be unit length", 1.0f, tangentLen, 1e-3f)
        }
    }

    @Test
    fun cardEmberParticlesVaryBySeedAndExtinguishBefore126s() {
        assertTrue(
            "No card embers at t=0",
            BurnChoreography.emberParticles(seed = 53f, progress = 0f, cardMode = true).isEmpty(),
        )
        assertTrue(
            "All card embers extinguish before t=1.26s",
            BurnChoreography.emberParticles(seed = 53f, progress = 1.0f, cardMode = true).isEmpty(),
        )

        val seed53 = BurnChoreography.emberParticles(seed = 53f, progress = 0.45f, cardMode = true)
        val seed871 = BurnChoreography.emberParticles(seed = 871f, progress = 0.45f, cardMode = true)
        assertTrue(seed53.isNotEmpty())
        assertTrue(seed871.isNotEmpty())
        assertNotEquals("Distinct card seeds must produce distinct ember trajectories", seed53, seed871)
    }

    @Test
    fun emberFieldMatchesBurnChoreographyEmberParticlesExactly() {
        val width = 1080f
        val height = 2400f
        val aspect = width / height

        for (cardMode in listOf(false, true)) {
            val seed = if (cardMode) 419f else 0f
            val field = EmberField(
                seed = seed,
                count = BurnChoreography.EMBER_INSTANCE_COUNT,
                aspect = aspect,
                cardMode = cardMode,
            )

            // No active sparks at endpoints
            var startCount = 0
            field.forEachActive(0f, width, height) { _, _, _, _, _, _, _ -> startCount++ }
            assertEquals(0, startCount)

            var endCount = 0
            field.forEachActive(1f, width, height) { _, _, _, _, _, _, _ -> endCount++ }
            assertEquals(0, endCount)

            // Exact parity against BurnChoreography.emberParticles at mid-burn
            val progress = 0.48f
            val expected = BurnChoreography.emberParticles(
                seed = seed,
                count = BurnChoreography.EMBER_INSTANCE_COUNT,
                progress = progress,
                aspect = aspect,
                cardMode = cardMode,
            ).filter { it.brightness > 0.01f }

            var idx = 0
            field.forEachActive(progress, width, height) { x, y, radiusPx, stretch, angleDeg, alpha, brightness ->
                val ref = expected[idx++]
                assertEquals(ref.normalizedX * width, x, 1e-2f)
                assertEquals(ref.normalizedY * height, y, 1e-2f)
                assertEquals(max(1.4f, ref.size * height), radiusPx, 1e-3f)
                assertEquals(ref.stretch, stretch, 1e-5f)
                assertEquals(ref.brightness, alpha, 1e-4f)
                assertEquals(ref.brightness, brightness, 1e-4f)
                assertTrue(angleDeg.isFinite())
            }
            assertEquals("EmberField active count must match reference", expected.size, idx)
        }
    }

    @Test
    fun cardRadialIgnitionLutDecreasesMonotonicallyWithBurnTime() {
        val seedBits = 53f.toBits().toUInt()
        val lut = CardRadialIgnitionLut(aspect = 0.5f, seedBits = seedBits)
        assertTrue(lut.centerIgnition > 0.6f)
        assertTrue(lut.centerIgnition < 1.26f)

        for (ray in 0 until lut.rayCount) {
            val rEarly = lut.radiusAt(ray, 0.15f)
            val rMid = lut.radiusAt(ray, 0.55f)
            val rLate = lut.radiusAt(ray, 0.85f)
            assertTrue("Radius must shrink or stay equal over time", rMid <= rEarly + 1e-5f)
            assertTrue("Radius must shrink or stay equal over time", rLate <= rMid + 1e-5f)
        }
    }

    @Test
    fun radialLutInterpolatesOutermostCrossingWithNonMonotonicIgnition() {
        val fraction = survivingRadialFraction(
            centerIgnition = 0.9f,
            ignitionSamples = floatArrayOf(-10f, 0.4f, 0.2f, 0.8f, 0.1f),
            burnTimeSec = 0.5f,
            offset = 1,
            sampleCount = 4,
        )
        val expected = (3f + (0.8f - 0.5f) / (0.8f - 0.1f)) / 4f
        assertEquals(expected, fraction, 1e-5f)
        assertTrue(fraction > 0.75f)

        assertEquals(1f, survivingRadialFraction(0.9f, floatArrayOf(0.6f), 0.5f), 1e-5f)
        assertEquals(0f, survivingRadialFraction(0.4f, floatArrayOf(0.8f), 0.5f), 1e-5f)
    }

    // -------------------------------------------------------------------------
    // 5. Hardware-Timed Burn Haptics (FlashpaperFeedback parity)
    // -------------------------------------------------------------------------

    @Test
    fun burnHapticCurveAndWaveformMatchApple780MsEnvelope() {
        assertTrue(BurnHapticCurve.DURATION_SEC > 0.72f && BurnHapticCurve.DURATION_SEC < 0.85f)
        assertEquals(9, BurnHapticCurve.controlPoints.size)
        assertEquals(0.82f, BurnHapticCurve.intensityAt(0f), 1e-4f)
        assertEquals(1.00f, BurnHapticCurve.intensityAt(0.23f), 1e-4f)
        assertEquals(0.00f, BurnHapticCurve.intensityAt(0.78f), 1e-4f)

        val (timings, amplitudes) = BurnHapticCurve.toWaveformTimingsAndAmplitudes(stepMs = 20L)
        assertEquals(timings.size, amplitudes.size)
        assertEquals(BurnHapticCurve.DURATION_MS, timings.sum())
        assertTrue("All amplitudes in 0..255", amplitudes.all { it in 0..255 })
        assertTrue("Opening transient must be strong", amplitudes.first() >= 150)
        assertTrue("Trailing edge fades toward 0", amplitudes.last() < 40)
    }

    @Test
    fun burnHapticControllerMatchesAppleWindowFinishSkipAndFallbackRules() {
        val fakeHaptics = RecordingHapticsEngine()
        val controller = BurnHapticController(fakeHaptics)
        controller.prepare(supportsHardwareHaptics = true)

        // Before 0.07s: remains READY, does not fire yet
        controller.update(0.04f)
        assertEquals(BurnHapticState.READY, controller.state)
        assertEquals(0, fakeHaptics.burnSequenceCalls)

        // Inside [0.07, 0.22): triggers 780ms burn sequence
        controller.update(0.09f)
        assertEquals(BurnHapticState.PLAYING, controller.state)
        assertEquals(1, fakeHaptics.burnSequenceCalls)
        assertEquals(780L, fakeHaptics.lastBurnDurationMs)

        // Still playing mid-rumble
        controller.update(0.54f)
        assertEquals(BurnHapticState.PLAYING, controller.state)

        // Completes after 780ms rumble finishes
        controller.update(0.90f)
        assertEquals(BurnHapticState.FINISHED, controller.state)

        // Skip-before-prepare never triggers vibration
        val skippedHaptics = RecordingHapticsEngine()
        val skipped = BurnHapticController(skippedHaptics)
        skipped.stop()
        skipped.prepare(supportsHardwareHaptics = true)
        skipped.update(0.12f)
        assertEquals(BurnHapticState.STOPPED, skipped.state)
        assertEquals(0, skippedHaptics.burnSequenceCalls)
        assertTrue(skippedHaptics.playedCues.isEmpty())

        // Delayed into [0.22, 0.40) falls back to single BURN_IGNITE cue
        val delayedHaptics = RecordingHapticsEngine()
        val delayed = BurnHapticController(delayedHaptics)
        delayed.update(0.25f)
        assertEquals(BurnHapticState.FAILED, delayed.state)
        assertEquals(listOf(HapticCue.BURN_IGNITE), delayedHaptics.playedCues)

        // Delayed past 0.40s stays silent
        val lateHaptics = RecordingHapticsEngine()
        val late = BurnHapticController(lateHaptics)
        late.update(0.45f)
        assertEquals(BurnHapticState.FAILED, late.state)
        assertTrue(lateHaptics.playedCues.isEmpty())
    }

    @Test
    fun burnHapticControllerStopCancelsActiveSequenceAndPreventsLatePlayback() {
        val haptics = RecordingHapticsEngine()
        val controller = BurnHapticController(haptics)
        controller.prepare(supportsHardwareHaptics = true)
        controller.update(0.09f)
        assertEquals(1, haptics.burnSequenceCalls)

        controller.stop()
        controller.update(0.20f)

        assertEquals(BurnHapticState.STOPPED, controller.state)
        assertEquals(1, haptics.cancelCalls)
        assertEquals(1, haptics.burnSequenceCalls)
    }

    @Test
    fun cardDissolveStateTriggerIsIdempotentAndResetsCleanly() {
        val state = FlashpaperCardDissolveState(initialSeed = 42f)
        var completions = 0
        assertFalse(state.isDissolving)
        assertFalse(state.isCompleted)

        state.trigger { completions += 1 }
        assertTrue(state.isDissolving)
        // Second trigger while active is ignored
        state.trigger { completions += 100 }
        state.markCompleted()
        state.markCompleted()

        assertEquals(1, completions)
        assertFalse(state.isDissolving)
        assertTrue(state.isCompleted)
        assertEquals(1f, state.progress, 1e-5f)
        assertEquals(BurnChoreography.LAUNCH_DURATION_SEC, state.shaderTimeSec, 1e-5f)

        state.reset(newSeed = 1234f)
        assertFalse(state.isDissolving)
        assertFalse(state.isCompleted)
        assertEquals(0f, state.progress, 1e-5f)
        assertEquals(1234f, state.cardSeed, 1e-5f)
    }

    // -------------------------------------------------------------------------
    // 6. Multi-Stem 3D Spatial Audio Trajectories & WavPcmMixer
    // -------------------------------------------------------------------------

    @Test
    fun spatialBurnPositionsMatchAppleTrajectoriesExactly() {
        assertEquals(9, SpatialBurnSource.entries.size)
        SpatialBurnSource.entries.forEach { source ->
            assertEquals("audio/${source.stemName}.wav", source.assetPath)
        }

        // Direct mirror of Apple's `burnPositions()` unit test
        assertTrue(SpatialBurnSource.STRIKE.positionAt(0.06f).z < 0f)
        assertTrue(SpatialBurnSource.FUSE.positionAt(0.15f).z < 0f)
        assertTrue(SpatialBurnSource.FUSE.positionAt(0.64f).y > 0.95f)
        assertTrue(SpatialBurnSource.FUSE.positionAt(0.90f).z > 0f)
        assertTrue(SpatialBurnSource.SPARKS_LEFT.positionAt(0.45f).x < 0f)
        assertTrue(SpatialBurnSource.SPARKS_RIGHT.positionAt(0.45f).x > 0f)

        for (source in listOf(SpatialBurnSource.SPARKS_LEFT, SpatialBurnSource.SPARKS_RIGHT)) {
            assertTrue(source.positionAt(0.20f).z < 0f)
            assertTrue(source.positionAt(0.80f).z > 0f)
        }
        for (source in listOf(SpatialBurnSource.EMBERS_LEFT, SpatialBurnSource.EMBERS_RIGHT)) {
            assertTrue(source.positionAt(0.95f).z > source.positionAt(0.50f).z)
        }
    }

    @Test
    fun wavParserHandlesStandardAndMetadataChunkedPcm16AndValidatesMonoStems() {
        val originalMono = ShortArray(256) { i -> ((sin(i * 0.2) * 16000.0)).toInt().toShort() }
        val standardBytes = WavPcmMixer.encodeWavPcm16(originalMono, sampleRate = 44_100, channels = 1)
        val parsed = WavPcmMixer.parseWav(standardBytes)
        assertEquals(44_100, parsed.sampleRate)
        assertEquals(1, parsed.channels)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(256, parsed.frameCount)
        assertTrue(WavPcmMixer.validateMonoStem(parsed))
        assertEquals(originalMono[10] / 32768f, parsed.samples[10], 1e-4f)

        // Inject an extra "LIST" metadata chunk between "fmt " and "data"
        val withExtraChunk = insertExtraChunkBeforeData(standardBytes, "LIST", "FlashpaperMeta".toByteArray())
        val parsedExtra = WavPcmMixer.parseWav(withExtraChunk)
        assertEquals(parsed.frameCount, parsedExtra.frameCount)
        assertEquals(parsed.samples[42], parsedExtra.samples[42], 1e-6f)

        // Stereo WAV fails mono stem validation
        val stereoBytes = WavPcmMixer.encodeWavPcm16(ShortArray(200), sampleRate = 44_100, channels = 2)
        val parsedStereo = WavPcmMixer.parseWav(stereoBytes)
        assertEquals(2, parsedStereo.channels)
        assertFalse(WavPcmMixer.validateMonoStem(parsedStereo))

        // Invalid sample rate fails mono stem validation
        val wrongRateBytes = WavPcmMixer.encodeWavPcm16(ShortArray(100), sampleRate = 48_000, channels = 1)
        assertFalse(WavPcmMixer.validateMonoStem(WavPcmMixer.parseWav(wrongRateBytes)))

        // Malformed header throws IllegalArgumentException
        var threw = false
        try {
            WavPcmMixer.parseWav(ByteArray(64) { 0x42 })
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException for malformed WAV", threw)
    }

    @Test
    fun wavParserRejectsTruncatedChunksAndPartialFrames() {
        val mono = WavPcmMixer.encodeWavPcm16(ShortArray(16) { it.toShort() }, channels = 1)
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.parseWav(mono.copyOf(mono.size - 2))
        }

        val oversizedChunk = insertExtraChunkBeforeData(mono, "JUNK", byteArrayOf(1))
        ByteBuffer.wrap(oversizedChunk).order(ByteOrder.LITTLE_ENDIAN).putInt(40, Int.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.parseWav(oversizedChunk)
        }

        val stereo = WavPcmMixer.encodeWavPcm16(ShortArray(4), channels = 2)
        val partialStereoFrame = stereo.copyOf(50)
        ByteBuffer.wrap(partialStereoFrame).order(ByteOrder.LITTLE_ENDIAN).putInt(40, 6)
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.parseWav(partialStereoFrame)
        }
    }

    @Test
    fun mixingValidatesRatesChannelLayoutsAndStereoDrainMarker() {
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.mixStemsToStereoPcm16(emptyList(), outputFrames = 1, sampleRate = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.mixSpatialBurnStems(emptyMap(), sampleRate = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.encodeWavPcm16(ShortArray(3), channels = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.stereoWavToPcm16(
                WavData(
                    sampleRate = 44_100,
                    channels = 2,
                    bitsPerSample = 16,
                    samples = FloatArray(3),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            WavPcmMixer.stereoWavToPcm16(
                WavData(
                    sampleRate = 44_100,
                    channels = 3,
                    bitsPerSample = 16,
                    samples = FloatArray(3),
                ),
            )
        }

        assertEquals(2, WavPcmMixer.playbackMarkerFrame(4))
        assertEquals(0, WavPcmMixer.playbackMarkerFrame(3))
        assertEquals(0, WavPcmMixer.playbackMarkerFrame(0))
    }

    @Test
    fun launchAudioCacheInvalidatesSourceRevisionsAndRejectsInvalidStereoLayouts() {
        val revision = LaunchAudioSourceRevision(versionCode = 20L, updatedAtMs = 123_456L)
        val pcm = shortArrayOf(1, -1, 2, -2)
        val encoded = LaunchAudioCache.encode(
            CachedLaunchMix(
                pcm = pcm,
                sampleRate = 44_100,
                isSpatialMix = true,
                sourceRevision = revision,
            ),
        )
        val decoded = requireNotNull(LaunchAudioCache.decode(encoded, revision))
        assertArrayEquals(pcm, decoded.pcm)
        assertEquals(44_100, decoded.sampleRate)
        assertTrue(decoded.isSpatialMix)
        assertEquals(revision, decoded.sourceRevision)

        assertNull(LaunchAudioCache.decode(encoded, revision.copy(versionCode = 21L)))
        assertNull(LaunchAudioCache.decode(encoded, revision.copy(updatedAtMs = 123_457L)))
        assertNull(LaunchAudioCache.decode(encoded + byteArrayOf(0), revision))

        val oddSampleCount = encoded.copyOf(encoded.size - 2)
        ByteBuffer.wrap(oddSampleCount).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 3)
        assertNull(LaunchAudioCache.decode(oddSampleCount, revision))

        val invalidRate = encoded.copyOf()
        ByteBuffer.wrap(invalidRate).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 0)
        assertNull(LaunchAudioCache.decode(invalidRate, revision))
    }

    @Test
    fun equalPowerStereoPanLawConservesEnergy() {
        val (lLeft, rLeft) = WavPcmMixer.equalPowerGains(-1f)
        assertEquals(1.0f, lLeft, 1e-5f)
        assertEquals(0.0f, rLeft, 1e-5f)

        val (lCenter, rCenter) = WavPcmMixer.equalPowerGains(0f)
        assertEquals(0.70710677f, lCenter, 1e-4f)
        assertEquals(0.70710677f, rCenter, 1e-4f)

        val (lRight, rRight) = WavPcmMixer.equalPowerGains(1f)
        assertEquals(0.0f, lRight, 1e-5f)
        assertEquals(1.0f, rRight, 1e-5f)

        for (step in -10..10) {
            val pan = step / 10f
            val (l, r) = WavPcmMixer.equalPowerGains(pan)
            assertEquals("L^2 + R^2 must equal 1 at pan=$pan", 1.0f, l * l + r * r, 1e-4f)
        }
    }

    @Test
    fun mixStemsAppliesExactDelayGainEnvelopeStereoPanAndHardClamping() {
        val leftStem = FloatArray(10) { 0.5f }
        val rightStem = FloatArray(10) { 1.0f }

        val mixed = WavPcmMixer.mixStemsToStereoPcm16(
            stems = listOf(
                StemMixSpec(
                    samples = leftStem,
                    delayFrames = 5,
                    gain = 0.5f,
                    pan = -1f, // hard left
                ),
                StemMixSpec(
                    samples = rightStem,
                    delayFrames = 10,
                    gain = 0.8f,
                    pan = 1f, // hard right
                    gainEnvelope = { idx, total -> (idx + 1).toFloat() / total.toFloat() },
                ),
            ),
            outputFrames = 25,
            masterGain = 1.0f,
            softClip = false,
        )

        assertEquals(50, mixed.size)
        // Frames 0..4 are silent
        for (f in 0 until 5) {
            assertEquals(0, mixed[f * 2].toInt())
            assertEquals(0, mixed[f * 2 + 1].toInt())
        }
        // Frame 5 has left ~0.25 and right 0
        assertEquals(0.25f * 32767f, mixed[5 * 2].toFloat(), 2f)
        assertEquals(0, mixed[5 * 2 + 1].toInt())
        // Frame 19 (last frame of rightStem, envelope=1.0) has left 0 and right ~0.8
        assertEquals(0, mixed[19 * 2].toInt())
        assertEquals(0.8f * 32767f, mixed[19 * 2 + 1].toFloat(), 2f)

        // Overdrive clamping never wraps around signed 16-bit bounds
        val clipped = WavPcmMixer.mixStemsToStereoPcm16(
            stems = listOf(
                StemMixSpec(samples = floatArrayOf(1.0f, -1.0f), gain = 4.0f, pan = 0f),
            ),
            outputFrames = 2,
            masterGain = 2.0f,
            softClip = false,
        )
        assertEquals(Short.MAX_VALUE, clipped[0])
        assertEquals(Short.MAX_VALUE, clipped[1])
        assertEquals((-32767).toShort(), clipped[2])
        assertEquals((-32767).toShort(), clipped[3])
    }

    @Test
    fun spatialBurn9StemMixProducesClearStereoSeparationAndFadingTail() {
        val sampleRate = WavPcmMixer.SAMPLE_RATE
        val stemFrames = 50_053 // Exact 1.134989s length of Apple's bundled stems

        fun syntheticStem(startSec: Float, endSec: Float, freqHz: Float, amp: Float): FloatArray {
            val out = FloatArray(stemFrames)
            val s0 = (startSec * sampleRate).toInt().coerceIn(0, stemFrames)
            val s1 = (endSec * sampleRate).toInt().coerceIn(s0, stemFrames)
            val span = max(1, s1 - s0)
            for (i in s0 until s1) {
                val env = sin(PI * (i - s0).toDouble() / span.toDouble()).toFloat()
                out[i] = sin(2.0 * PI * freqHz * i / sampleRate).toFloat() * env * amp
            }
            return out
        }

        val stems = mapOf(
            SpatialBurnSource.STRIKE to syntheticStem(0.00f, 0.22f, 220f, 0.22f),
            SpatialBurnSource.FUSE to syntheticStem(0.10f, 0.90f, 540f, 0.14f),
            SpatialBurnSource.FLAME to syntheticStem(0.12f, 0.92f, 180f, 0.16f),
            SpatialBurnSource.FLAME_LEFT to syntheticStem(0.15f, 0.85f, 310f, 0.17f),
            SpatialBurnSource.FLAME_RIGHT to syntheticStem(0.18f, 0.88f, 370f, 0.15f),
            SpatialBurnSource.SPARKS_LEFT to syntheticStem(0.14f, 0.70f, 1400f, 0.18f),
            SpatialBurnSource.SPARKS_RIGHT to syntheticStem(0.24f, 0.78f, 1650f, 0.18f),
            SpatialBurnSource.EMBERS_LEFT to syntheticStem(0.43f, 1.02f, 890f, 0.14f),
            SpatialBurnSource.EMBERS_RIGHT to syntheticStem(0.45f, 1.04f, 970f, 0.14f),
        )

        val stereo = WavPcmMixer.mixSpatialBurnStems(
            stems = stems,
            sampleRate = sampleRate,
            masterGain = 1.0f,
            includeSmallRoomReverb = true,
        )
        val totalFrames = stereo.size / 2
        assertTrue("Total spatial burn must finish before 1.26s", totalFrames < (sampleRate * 1.26f).toInt())

        var peak = 0f
        var difference = 0.0
        var mono = 0.0
        var tailPeak = 0f
        val tailStartFrame = (sampleRate * 1.12f).toInt()

        for (i in 0 until totalFrames) {
            val l = stereo[i * 2] / 32768f
            val r = stereo[i * 2 + 1] / 32768f
            val amp = max(abs(l), abs(r))
            peak = max(peak, amp)
            difference += abs(l - r)
            mono += abs(l + r)
            if (i >= tailStartFrame) {
                tailPeak = max(tailPeak, amp)
            }
        }

        // Mirrors Apple's `renderSpatialBurn()` assertions
        assertTrue("Peak ($peak) must be clearly audible and unclipped", peak > 0.02f && peak < 1.0f)
        assertTrue("Stereo difference must exceed 5% of mono sum", difference > mono * 0.05)
        assertTrue("Mono energy must exceed 50% of stereo difference", mono > difference * 0.5)
        assertTrue("Tail ($tailPeak) must fade cleanly below 5% of peak ($peak)", tailPeak < peak * 0.05f)
    }

    // -------------------------------------------------------------------------
    // 7. Launch Audio Camera-Mic Handoff Contract (FlashpaperLaunchSound parity)
    // -------------------------------------------------------------------------

    @Test
    fun launchAudioHandoffFiresOnceWhenSkippedOrWhenInteractionBegins() {
        for (skipped in listOf(false, true)) {
            val sound = FlashpaperLaunchAudioEngine(context = null)
            var handoffs = 0
            sound.attachOnFinish { handoffs += 1 }

            sound.update(timeUntilInteractionSec = 0.04f)
            assertEquals(0, handoffs)
            assertSame(sound, FlashpaperLaunchAudioEngine.current)

            if (skipped) {
                sound.finish()
            } else {
                sound.update(timeUntilInteractionSec = 0f)
            }

            assertEquals(1, handoffs)
            assertNull(FlashpaperLaunchAudioEngine.current)

            // Idempotent subsequent finish calls must never re-invoke onFinish
            sound.finish()
            assertEquals(1, handoffs)
        }
    }

    @Test
    fun launchAudioEnginesTransferOwnershipAndFinishThePreviousEngine() {
        val first = FlashpaperLaunchAudioEngine(context = null)
        var firstCompletions = 0
        first.attachOnFinish { firstCompletions += 1 }

        val second = FlashpaperLaunchAudioEngine(context = null)
        assertSame(second, FlashpaperLaunchAudioEngine.current)
        assertEquals(1, firstCompletions)

        first.finish()
        assertSame(second, FlashpaperLaunchAudioEngine.current)
        assertEquals(1, firstCompletions)

        var secondCompletions = 0
        second.attachOnFinish { secondCompletions += 1 }
        second.finish()
        assertEquals(1, secondCompletions)
        assertNull(FlashpaperLaunchAudioEngine.current)
    }

    @Test
    fun launchAudioPauseResumeIsIdempotentAndPreservesCompletion() {
        val sound = FlashpaperLaunchAudioEngine(context = null)
        var completions = 0
        sound.attachOnFinish { completions += 1 }

        sound.pause()
        sound.pause()
        assertTrue(sound.isPaused)
        sound.update(timeUntilInteractionSec = 0f)
        assertEquals(0, completions)

        sound.resume()
        sound.resume()
        assertFalse(sound.isPaused)
        sound.update(timeUntilInteractionSec = 0f)
        assertEquals(1, completions)
        assertNull(FlashpaperLaunchAudioEngine.current)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private class RecordingHapticsEngine : HapticsEngine {
        private val _enabled = MutableStateFlow(true)
        override val enabled: StateFlow<Boolean> = _enabled
        val playedCues = mutableListOf<HapticCue>()
        var burnSequenceCalls: Int = 0
        var lastBurnDurationMs: Long = 0L
        var cancelCalls: Int = 0

        override fun setEnabled(enabled: Boolean) {
            _enabled.value = enabled
        }

        override fun play(cue: HapticCue) {
            playedCues += cue
        }

        override fun playBurnSequence(durationMs: Long) {
            burnSequenceCalls += 1
            lastBurnDurationMs = durationMs
        }

        override fun cancelBurnSequence() {
            cancelCalls += 1
        }
    }

    private fun insertExtraChunkBeforeData(wavBytes: ByteArray, chunkId: String, payload: ByteArray): ByteArray {
        require(chunkId.length == 4)
        // Standard 44-byte WAV has "data" starting at byte 36.
        val dataStart = 36
        val paddedPayloadSize = payload.size + (payload.size and 1)
        val out = ByteArrayOutputStream(wavBytes.size + 8 + paddedPayloadSize)
        out.write(wavBytes, 0, dataStart)
        out.write(chunkId.toByteArray(Charsets.US_ASCII))
        val sizeBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array()
        out.write(sizeBuf)
        out.write(payload)
        if ((payload.size and 1) == 1) out.write(0)
        out.write(wavBytes, dataStart, wavBytes.size - dataStart)
        val result = out.toByteArray()
        // Update RIFF chunk size header (bytes 4..7)
        val riffSize = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(result.size - 8).array()
        riffSize.copyInto(result, destinationOffset = 4)
        return result
    }
}
