package com.joeblau.flashpaper.core.haptics

import android.content.ContextWrapper
import com.joeblau.flashpaper.core.model.HapticCue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HapticsEngineTest {

    private data class TimedBurnEvent(
        val timestampMs: Long,
        val keyframe: BurnKeyframe,
    )

    private class FakeHapticActuator(
        override val hasHardwareVibrator: Boolean = true,
        private val currentTimeProvider: () -> Long = { 0L },
    ) : HapticActuator {
        val playedPatterns = mutableListOf<HapticPatternSpec>()
        val playedBurnEvents = mutableListOf<TimedBurnEvent>()
        val playedOneShots = mutableListOf<Triple<Long, Int, Boolean>>()
        var cancelCount: Int = 0
            private set

        override fun playPattern(spec: HapticPatternSpec) {
            playedPatterns.add(spec)
        }

        override fun playBurnKeyframe(keyframe: BurnKeyframe) {
            playedBurnEvents.add(TimedBurnEvent(currentTimeProvider(), keyframe))
        }

        override fun playOneShot(durationMs: Long, amplitude: Int, isRecordingSafe: Boolean) {
            playedOneShots.add(Triple(durationMs, amplitude, isRecordingSafe))
        }

        override fun cancel() {
            cancelCount += 1
        }
    }

    @Test
    fun allSeventeenHapticCuesHaveValidNonZeroPatternSpecs() {
        assertEquals(17, HapticCue.entries.size)
        assertEquals(HapticCue.entries.toSet(), HapticCueRegistry.specs.keys)
        assertEquals(HapticCueRegistry.specs, AndroidHapticsEngine.patternSpecs)

        for (cue in HapticCue.entries) {
            val spec = AndroidHapticsEngine.specFor(cue)
            assertEquals("Spec cue mismatch for $cue", cue, spec.cue)
            assertTrue("Spec for $cue must have positive totalDurationMs", spec.totalDurationMs > 0L)
            assertTrue("Spec for $cue must have positive activeDurationMs", spec.activeDurationMs > 0L)
            assertTrue("Spec for $cue must have peakAmplitude in 1..255", spec.peakAmplitude in 1..255)
            assertTrue("Spec for $cue must have at least one primitive", spec.primitives.isNotEmpty())
            assertTrue("Spec for $cue must have positive primitive scale", spec.peakPrimitiveScale > 0.0f)
            assertTrue("Spec for $cue must have Apple reference metadata", spec.appleReference.isNotBlank())

            for (step in spec.primitives) {
                assertTrue("Scale out of range for $cue", step.scale > 0.0f && step.scale <= 1.0f)
                assertTrue("Delay negative for $cue", step.delayMs >= 0)
            }
            for (segment in spec.waveform) {
                assertTrue("Segment duration non-positive for $cue", segment.durationMs > 0L)
                assertTrue("Segment amplitude out of range for $cue", segment.amplitude in 0..255)
            }
        }
    }

    @Test
    fun allSixCompositionPrimitivesAreUtilizedAcrossCueCatalog() {
        val usedPrimitives = HapticCueRegistry.specs.values
            .flatMap { it.primitives }
            .map { it.primitive }
            .toSet()

        val requiredPrimitives = setOf(
            HapticPrimitive.CLICK,
            HapticPrimitive.TICK,
            HapticPrimitive.THUD,
            HapticPrimitive.QUICK_RISE,
            HapticPrimitive.LOW_TICK,
            HapticPrimitive.SPIN,
        )
        assertTrue(
            "Expected all 6 hardware primitives to be used, missing: ${requiredPrimitives - usedPrimitives}",
            usedPrimitives.containsAll(requiredPrimitives),
        )
    }

    @Test
    fun recordingAndCaptureCuesAreTaggedRecordingSafe() {
        val expectedRecordingLifecycle = setOf(
            HapticCue.RECORDING_STARTED,
            HapticCue.RECORDING_ENDING,
            HapticCue.RECORDING_STOPPED,
        )
        assertEquals(expectedRecordingLifecycle, HapticCueRegistry.recordingLifecycleCues)

        for (cue in expectedRecordingLifecycle) {
            assertTrue(
                "$cue must be tagged isRecordingSafe=true for recording-safe USAGE_TOUCH playback",
                HapticCueRegistry.specFor(cue).isRecordingSafe,
            )
        }

        // Camera session capture cues also stay tactile during active audio capture.
        assertTrue(HapticCueRegistry.specFor(HapticCue.SHUTTER).isRecordingSafe)
        assertTrue(HapticCueRegistry.specFor(HapticCue.CAMERA_FLIP).isRecordingSafe)
        assertTrue(HapticCueRegistry.specFor(HapticCue.ZOOM_PRESET).isRecordingSafe)

        // Non-capture UI/playback/burn cues remain untagged as recording-safe.
        val nonCaptureCues = setOf(
            HapticCue.TAP,
            HapticCue.SELECTION,
            HapticCue.SUCCESS,
            HapticCue.WARNING,
            HapticCue.ERROR,
            HapticCue.CANCEL,
            HapticCue.CARD_THRESHOLD,
            HapticCue.CARD_DISMISSED,
            HapticCue.HEART_SAVED,
            HapticCue.BURN_IGNITE,
            HapticCue.PAIRING_PROXIMITY_PULSE,
        )
        for (cue in nonCaptureCues) {
            assertFalse(
                "$cue should not be tagged isRecordingSafe",
                HapticCueRegistry.specFor(cue).isRecordingSafe,
            )
        }
        assertEquals(6, HapticCueRegistry.recordingSafeCues.size)
    }

    @Test
    fun patternSpecScalingPreservesPausesAndClampsSafely() {
        val successSpec = HapticCueRegistry.specFor(HapticCue.SUCCESS)
        val halfSpec = successSpec.scaled(0.5f)

        assertEquals(successSpec.waveform.size, halfSpec.waveform.size)
        // Silent gap at index 1 must stay 0.
        assertEquals(0, halfSpec.waveform[1].amplitude)
        // Active amplitudes scale down while staying >= 1.
        assertTrue(halfSpec.waveform[0].amplitude in 1 until successSpec.waveform[0].amplitude)
        assertTrue(halfSpec.waveform[2].amplitude in 1 until successSpec.waveform[2].amplitude)

        val tinySpec = successSpec.scaled(0.0f)
        assertTrue(tinySpec.peakAmplitude >= 1)
        assertTrue(tinySpec.peakPrimitiveScale >= HapticPatternSpec.MIN_INTENSITY_SCALE)

        val nanSpec = successSpec.scaled(Float.NaN)
        assertEquals(successSpec.peakAmplitude, nanSpec.peakAmplitude)
    }

    @Test
    fun burnSequencePlannerProducesOrderedNonOverlappingPhases() {
        assertTrue(BurnSequencePlanner.buildKeyframes(0L).isEmpty())
        assertTrue(BurnSequencePlanner.buildKeyframes(-500L).isEmpty())

        val shortBurn = BurnSequencePlanner.buildKeyframes(50L)
        assertEquals(1, shortBurn.size)
        assertEquals(0L, shortBurn[0].offsetMs)
        assertEquals(BurnPhase.IGNITION, shortBurn[0].phase)
        assertTrue(shortBurn[0].pulseDurationMs in 1L..50L)

        val durationsToVerify = listOf(
            BurnSequencePlanner.MIN_FULL_SEQUENCE_DURATION_MS,
            BurnSequencePlanner.CARD_DISSOLVE_DURATION_MS,
            BurnSequencePlanner.DEFAULT_BURN_DURATION_MS,
            BurnSequencePlanner.LAUNCH_SHADER_DURATION_MS,
            2_500L,
        )

        for (durationMs in durationsToVerify) {
            val frames = BurnSequencePlanner.buildKeyframes(durationMs)
            assertEquals("Expected 9 keyframes for duration $durationMs", 9, frames.size)
            assertEquals("Burn must start at t=0 for duration $durationMs", 0L, frames.first().offsetMs)
            assertEquals(BurnPhase.IGNITION, frames.first().phase)
            assertEquals(BurnPhase.EMBER_FADEOUT, frames.last().phase)

            // Strictly ascending timestamps, non-overlapping pulses within duration bounds.
            for (i in frames.indices) {
                val frame = frames[i]
                assertTrue("Offset must be < durationMs", frame.offsetMs < durationMs)
                assertTrue("Pulse duration must be > 0", frame.pulseDurationMs > 0L)
                assertTrue("Amplitude must be in 1..255", frame.amplitude in 1..255)
                assertTrue("Intensity must be in (0, 1]", frame.intensity > 0.0f && frame.intensity <= 1.0f)

                if (i + 1 < frames.size) {
                    val next = frames[i + 1]
                    assertTrue(
                        "Offsets must strictly ascend at index $i for duration $durationMs: " +
                            "${frame.offsetMs} vs ${next.offsetMs}",
                        frame.offsetMs < next.offsetMs,
                    )
                    assertTrue(
                        "Pulse at index $i must not overlap next keyframe for duration $durationMs",
                        frame.offsetMs + frame.pulseDurationMs <= next.offsetMs,
                    )
                } else {
                    assertTrue(
                        "Final pulse must finish within durationMs=$durationMs",
                        frame.offsetMs + frame.pulseDurationMs <= durationMs,
                    )
                }
            }

            // Verify phase monotonicity: IGNITION -> CRACKLE -> EMBER_FADEOUT.
            val phaseOrdinals = frames.map { it.phase.ordinal }
            assertEquals(phaseOrdinals.sorted(), phaseOrdinals)

            // Verify crescendo: crackle peak is stronger than ignition and ember tail fades down.
            val ignitionIntensity = frames.first().intensity
            val cracklePeak = frames.filter { it.phase == BurnPhase.CRACKLE }.maxOf { it.intensity }
            val emberFade = frames.filter { it.phase == BurnPhase.EMBER_FADEOUT }
            assertTrue("Crackle peak must exceed ignition strike", cracklePeak > ignitionIntensity)
            assertTrue("Ember tail must taper downward", emberFade.first().intensity > emberFade.last().intensity)
            assertTrue("Final ember must be softer than ignition", emberFade.last().intensity < ignitionIntensity)
        }
    }

    @Test
    fun androidHapticsEngineDispatchesAllCuesAndRespectsDisabledAndForegroundState() = runTest {
        val actuator = FakeHapticActuator(currentTimeProvider = { testScheduler.currentTime })
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        assertTrue(engine.enabled.value)
        assertTrue(engine.isForegroundActive.value)
        assertTrue(engine.prepareCardImpact())

        for (cue in HapticCue.entries) {
            engine.play(cue)
        }
        assertEquals(HapticCue.entries, actuator.playedPatterns.map { it.cue })

        // Disable haptics: all subsequent cues and burn sequences must be suppressed.
        engine.setEnabled(false)
        assertFalse(engine.enabled.value)
        assertFalse(engine.prepareCardImpact())

        val countBeforeDisabled = actuator.playedPatterns.size
        engine.play(HapticCue.SHUTTER)
        engine.playScaled(HapticCue.TAP, 0.5f)
        engine.playDragTick(0.4f)
        engine.playProximityPulse(0.9f)
        engine.playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        advanceUntilIdle()

        assertEquals(countBeforeDisabled, actuator.playedPatterns.size)
        assertTrue(actuator.playedBurnEvents.isEmpty())

        // Re-enable haptics, then background the app: foreground guard suppresses playback.
        engine.setEnabled(true)
        engine.setForegroundActive(false)
        assertFalse(engine.isForegroundActive.value)
        engine.play(HapticCue.SUCCESS)
        assertEquals(countBeforeDisabled, actuator.playedPatterns.size)

        // Return to foreground: confirm helper dispatches SUCCESS / ERROR accurately.
        engine.setForegroundActive(true)
        engine.confirm(true)
        engine.confirm(false)
        assertEquals(HapticCue.SUCCESS, actuator.playedPatterns[countBeforeDisabled].cue)
        assertEquals(HapticCue.ERROR, actuator.playedPatterns[countBeforeDisabled + 1].cue)
    }

    @Test
    fun androidHapticsEngineCanStartSuppressedForBackgroundProcess() = runTest {
        val actuator = FakeHapticActuator()
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            initiallyForegroundActive = false,
        )

        engine.play(HapticCue.TAP)
        assertFalse(engine.isForegroundActive.value)
        assertTrue(actuator.playedPatterns.isEmpty())

        engine.setForegroundActive(true)
        engine.play(HapticCue.TAP)
        assertEquals(listOf(HapticCue.TAP), actuator.playedPatterns.map { it.cue })
    }

    @Test
    fun publicContextConstructorStartsSuppressedUntilProcessIsForeground() = runTest {
        // The production container builds the engine through the public Context constructor before
        // ProcessLifecycleOwner reports onStart, so its default must not assume foreground.
        val engine = AndroidHapticsEngine(
            context = ContextWrapper(null),
            scope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        assertFalse(engine.isForegroundActive.value)
        assertFalse(engine.canPlayHaptics())
        engine.play(HapticCue.TAP)

        engine.setForegroundActive(true)
        assertTrue(engine.canPlayHaptics())

        engine.setForegroundActive(false)
        assertFalse(engine.canPlayHaptics())
    }

    @Test
    fun androidHapticsEnginePlaysFullBurnSequenceAtExactScheduledTimestamps() = runTest {
        val actuator = FakeHapticActuator(currentTimeProvider = { testScheduler.currentTime })
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        val expected = BurnSequencePlanner.buildKeyframes(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        engine.playDefaultBurnSequence()
        advanceUntilIdle()

        assertEquals(expected.size, actuator.playedBurnEvents.size)
        assertEquals(
            expected.map { it.offsetMs },
            actuator.playedBurnEvents.map { it.timestampMs },
        )
        assertEquals(
            expected,
            actuator.playedBurnEvents.map { it.keyframe },
        )
    }

    @Test
    fun androidHapticsEngineCancelsBurnSequenceMidFlightCleanly() = runTest {
        val actuator = FakeHapticActuator(currentTimeProvider = { testScheduler.currentTime })
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        engine.playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        runCurrent()
        assertEquals(1, actuator.playedBurnEvents.size)
        assertEquals(0L, actuator.playedBurnEvents.first().timestampMs)

        // Advance to 250ms: offsets 0, 60, 120, 230 should have fired (4 keyframes).
        advanceTimeBy(250L)
        runCurrent()
        val firedBeforeCancel = actuator.playedBurnEvents.size
        assertEquals(4, firedBeforeCancel)

        engine.cancelBurnSequence()
        assertEquals(1, actuator.cancelCount)

        // Advancing well past 780ms must not emit any additional keyframes.
        advanceUntilIdle()
        assertEquals(firedBeforeCancel, actuator.playedBurnEvents.size)
    }

    @Test
    fun disablingOrBackgroundingMidBurnHaltsRemainingKeyframes() = runTest {
        val actuator = FakeHapticActuator(currentTimeProvider = { testScheduler.currentTime })
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        engine.playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        advanceTimeBy(150L)
        runCurrent()
        val countOnDisable = actuator.playedBurnEvents.size
        assertTrue(countOnDisable in 1..3)

        engine.setEnabled(false)
        assertEquals(1, actuator.cancelCount)
        advanceUntilIdle()
        assertEquals(countOnDisable, actuator.playedBurnEvents.size)

        // Re-enable and start a second burn, then background mid-flight.
        engine.setEnabled(true)
        engine.playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        advanceTimeBy(100L)
        runCurrent()
        val countOnBackground = actuator.playedBurnEvents.size
        assertTrue(countOnBackground > countOnDisable)

        engine.setForegroundActive(false)
        assertEquals(2, actuator.cancelCount)
        advanceUntilIdle()
        assertEquals(countOnBackground, actuator.playedBurnEvents.size)
    }

    @Test
    fun restartingBurnSequenceCancelsPreviousSequenceBeforeStartingNewOne() = runTest {
        val actuator = FakeHapticActuator(currentTimeProvider = { testScheduler.currentTime })
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        engine.playBurnSequence(1_000L)
        advanceTimeBy(100L)
        runCurrent()
        val firstRunEvents = actuator.playedBurnEvents.size
        assertTrue(firstRunEvents >= 1)

        engine.playBurnSequence(BurnSequencePlanner.CARD_DISSOLVE_DURATION_MS)
        assertEquals(1, actuator.cancelCount)
        advanceUntilIdle()

        val expectedSecondRun = BurnSequencePlanner.buildKeyframes(BurnSequencePlanner.CARD_DISSOLVE_DURATION_MS)
        assertEquals(firstRunEvents + expectedSecondRun.size, actuator.playedBurnEvents.size)
    }

    @Test
    fun proximityPulseAndDragTicksScaleMonotonically() = runTest {
        val actuator = FakeHapticActuator()
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        engine.playProximityPulse(0.20f)
        engine.playProximityPulse(0.55f)
        engine.playProximityPulse(0.90f)

        assertEquals(3, actuator.playedPatterns.size)
        val amps = actuator.playedPatterns.map { it.peakAmplitude }
        assertTrue("Far proximity pulse must be softer than mid", amps[0] < amps[1])
        assertTrue("Mid proximity pulse must be softer than close", amps[1] < amps[2])

        engine.playDragTick(0.15f)
        engine.playDragTick(0.65f)
        assertTrue(actuator.playedPatterns[3].peakAmplitude < actuator.playedPatterns[4].peakAmplitude)
    }

    @Test
    fun recordingHapticsEngineCapturesCuesBurnsAndSuppressionCleanly() {
        val recorder = RecordingHapticsEngine()
        assertTrue(recorder.enabled.value)
        assertNull(recorder.lastCue)
        assertFalse(recorder.isBurnActive)

        recorder.play(HapticCue.SHUTTER)
        recorder.play(HapticCue.RECORDING_STARTED)
        recorder.play(HapticCue.SHUTTER)
        recorder.confirm(true)

        assertEquals(
            listOf(HapticCue.SHUTTER, HapticCue.RECORDING_STARTED, HapticCue.SHUTTER, HapticCue.SUCCESS),
            recorder.playedCues,
        )
        assertEquals(2, recorder.countOf(HapticCue.SHUTTER))
        assertEquals(HapticCue.SUCCESS, recorder.lastCue)

        recorder.playBurnSequence(780L)
        assertTrue(recorder.isBurnActive)
        assertEquals(listOf(780L), recorder.burnDurationsMs)

        recorder.setEnabled(false)
        assertFalse(recorder.enabled.value)
        assertFalse(recorder.isBurnActive)
        assertEquals(1, recorder.cancelBurnCount)

        // Suppressed while disabled.
        recorder.play(HapticCue.ERROR)
        recorder.playBurnSequence(520L)
        assertEquals(4, recorder.playedCues.size)
        assertEquals(listOf(780L), recorder.burnDurationsMs)

        recorder.cancelBurnSequence()
        assertEquals(2, recorder.cancelBurnCount)

        recorder.clear()
        assertTrue(recorder.playedCues.isEmpty())
        assertTrue(recorder.burnDurationsMs.isEmpty())
        assertEquals(0, recorder.cancelBurnCount)
        assertNull(recorder.lastCue)
    }
}
