package com.joeblau.flashpaper.core.haptics

import com.joeblau.flashpaper.core.model.HapticCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Pack5HapticsInvariantsTest {

    private class FakeVibratorDriver(
        override val hasHardwareVibrator: Boolean = true,
    ) : VibratorDriver {
        val events = mutableListOf<String>()
        var cancelCount: Int = 0
            private set

        override fun warmUp() {
            events += "warmUp"
        }

        override fun vibratePattern(spec: HapticPatternSpec): Boolean {
            events += "pattern:${spec.cue.name}"
            return true
        }

        override fun vibrateBurnKeyframe(keyframe: BurnKeyframe): Boolean {
            events += "burn:${keyframe.offsetMs}"
            return true
        }

        override fun vibrateOneShot(durationMs: Long, amplitude: Int): Boolean {
            events += "oneShot:$durationMs:$amplitude"
            return true
        }

        override fun cancel() {
            cancelCount += 1
            events += "cancel"
        }
    }

    @Test
    fun queuedNonBurnCuesAreSuppressedWhenBackgroundedOrDisabledBeforeDispatch() = runTest {
        val dispatchDispatcher = StandardTestDispatcher(testScheduler)
        val dispatchScope = CoroutineScope(SupervisorJob() + dispatchDispatcher)
        val driver = FakeVibratorDriver()
        val tracker = VibrationOwnerTracker()
        val actuator = AndroidVibratorActuator(driver, dispatchScope, tracker)
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            initiallyEnabled = true,
            initiallyForegroundActive = true,
        )

        // Enqueue non-burn cues while dispatchScope has not yet drained (simulating cold-start warm-up queue).
        engine.play(HapticCue.SHUTTER)
        engine.playScaled(HapticCue.TAP, 0.5f)
        engine.playDragTick(0.4f)

        // Background before the vibration dispatcher executes any of the queued dispatches.
        engine.setForegroundActive(false)
        advanceUntilIdle()

        assertEquals(listOf("warmUp"), driver.events)
        assertEquals(0, driver.cancelCount)

        // Return to foreground, fire a real cue, then disable haptics: active non-burn cue MUST cancel hardware.
        engine.setForegroundActive(true)
        engine.play(HapticCue.SHUTTER)
        advanceUntilIdle()
        assertEquals(listOf("warmUp", "pattern:SHUTTER"), driver.events)

        engine.setEnabled(false)
        advanceUntilIdle()
        assertEquals(1, driver.cancelCount)
        assertEquals(listOf("warmUp", "pattern:SHUTTER", "cancel"), driver.events)
    }

    @Test
    fun cancelledOrSupersededBurnKeyframesAreDroppedOnAsyncVibrationDispatcher() = runTest {
        val dispatchScheduler = TestCoroutineScheduler()
        val dispatchDispatcher = StandardTestDispatcher(dispatchScheduler)
        val dispatchScope = CoroutineScope(SupervisorJob() + dispatchDispatcher)
        val burnDispatcher = StandardTestDispatcher(testScheduler)
        val driver = FakeVibratorDriver()
        val tracker = VibrationOwnerTracker()
        val actuator = AndroidVibratorActuator(driver, dispatchScope, tracker)
        val engine = AndroidHapticsEngine(
            actuator = actuator,
            externalScope = this,
            dispatcher = burnDispatcher,
            initiallyEnabled = true,
            initiallyForegroundActive = true,
        )

        // Let warmUp drain.
        dispatchScheduler.advanceUntilIdle()
        driver.events.clear()

        // Start burn #1: burn coroutine enqueues its t=0 keyframe onto dispatchScope,
        // then cancelBurnSequence() runs BEFORE dispatchScope drains.
        engine.playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        runCurrent()
        engine.cancelBurnSequence()
        advanceUntilIdle()
        dispatchScheduler.advanceUntilIdle()

        // The stale ignition keyframe must be dropped by the generation re-check inside dispatchScope.
        assertTrue(
            "Expected no stale burn keyframes after cancelBurnSequence, got ${driver.events}",
            driver.events.none { it.startsWith("burn:") },
        )

        // Overlapping burn #1 -> burn #2: burn #1 enqueues keyframes onto dispatchScope,
        // then burn #2 supersedes burn #1 BEFORE dispatchScope drains.
        driver.events.clear()
        engine.playBurnSequence(1_000L)
        advanceTimeBy(130L)
        runCurrent()
        // Burn #1 queued offsets 0, 60, 120 onto dispatchScope; now supersede with a 50ms burn (offset 0 only).
        engine.playBurnSequence(50L)
        advanceUntilIdle()
        dispatchScheduler.advanceUntilIdle()
        val burnEvents = driver.events.filter { it.startsWith("burn:") }
        assertEquals(
            "Only replacement burn keyframes should execute after generation supersedes burn #1",
            listOf("burn:0"),
            burnEvents,
        )
    }

    @Test
    fun closingSecondaryEngineDoesNotCancelPrimaryEnginesHardwareVibration() = runTest {
        val dispatchDispatcher = StandardTestDispatcher(testScheduler)
        val dispatchScope = CoroutineScope(SupervisorJob() + dispatchDispatcher)
        val sharedDriver = FakeVibratorDriver()
        val sharedTracker = VibrationOwnerTracker()

        val primaryActuator = AndroidVibratorActuator(sharedDriver, dispatchScope, sharedTracker)
        val primaryEngine = AndroidHapticsEngine(
            actuator = primaryActuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            initiallyEnabled = true,
            initiallyForegroundActive = true,
        )

        val secondaryActuator = AndroidVibratorActuator(sharedDriver, dispatchScope, sharedTracker)
        val secondaryEngine = AndroidHapticsEngine(
            actuator = secondaryActuator,
            externalScope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            initiallyEnabled = true,
            initiallyForegroundActive = true,
        )

        // Primary plays a haptic cue and becomes the current vibrator owner.
        primaryEngine.play(HapticCue.BURN_IGNITE)
        advanceUntilIdle()
        assertEquals(0, sharedDriver.cancelCount)

        // Secondary pauses and closes (like FlashMessagesActivity.onPause / onDestroy returning to MainActivity).
        secondaryEngine.setForegroundActive(false)
        secondaryEngine.close()
        secondaryEngine.cancelBurnSequence()
        advanceUntilIdle()

        // Shared hardware vibrator MUST NOT have been cancelled by the secondary engine.
        assertEquals(0, sharedDriver.cancelCount)

        // Primary cancelling its own active vibration DOES cancel the shared hardware vibrator.
        primaryEngine.setForegroundActive(false)
        advanceUntilIdle()
        assertEquals(1, sharedDriver.cancelCount)
    }
}
