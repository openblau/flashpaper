package com.joeblau.flashpaper.core.fx

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.View
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchEffectsComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun paperSourceChangeRestartsLaunchReadinessTimeline() {
        compose.mainClock.autoAdvance = false
        var darkSheet by mutableStateOf(false)
        var finishes = 0
        val lifecycleOwner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle
                get() = registry
        }
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        val paper = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                FlashpaperLaunchBurnOverlay(
                    darkSheetOverride = darkSheet,
                    reduceMotionOverride = true,
                    bitmapLoader = { _, _ -> paper },
                    onFinished = { finishes += 1 },
                )
            }
        }

        compose.mainClock.advanceTimeBy(100)
        assertEquals(0, finishes)
        compose.runOnIdle { darkSheet = true }
        compose.mainClock.advanceTimeBy(100)
        assertEquals(0, finishes)

        compose.mainClock.advanceTimeBy(200)
        assertEquals(1, finishes)
    }

    @Test
    fun launchFadeClockDoesNotAdvanceWhileLifecycleIsPaused() {
        compose.mainClock.autoAdvance = false
        var finishes = 0
        val lifecycleOwner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle
                get() = registry
        }
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        var pauseEvents = 0
        lifecycleOwner.registry.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) pauseEvents += 1
            },
        )
        val paper = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                FlashpaperLaunchBurnOverlay(
                    reduceMotionOverride = true,
                    bitmapLoader = { _, _ -> paper },
                    onFinished = { finishes += 1 },
                )
            }
        }

        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.mainClock.advanceTimeByFrame()
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        assertEquals(1, pauseEvents)
        assertEquals(0, finishes)
    }

    @Test
    fun backgroundingMidBurnStopsActiveHapticsImmediatelyAndPreventsLatePlayback() {
        compose.mainClock.autoAdvance = false
        var finishes = 0
        val haptics = RecordingHapticsEngine()
        var hostView: View? = null
        val lifecycleOwner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle
                get() = registry
        }
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        val paper = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        compose.setContent {
            hostView = LocalView.current
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                FlashpaperLaunchBurnOverlay(
                    hapticsEngine = haptics,
                    audioEngine = FlashpaperLaunchAudioEngine(context = null),
                    reduceMotionOverride = false,
                    bitmapLoader = { _, _ -> paper },
                    onFinished = { finishes += 1 },
                    modifier = Modifier.size(64.dp),
                )
            }
        }

        // Robolectric never runs draw passes on its own, so draw the host explicitly each frame;
        // the burn surface's first drawn frame anchors the clock that reaches the 0.07s ignition.
        // Asset decode runs on real IO threads, hence the short sleep between frames.
        var frames = 0
        while (!haptics.isBurnActive && frames < 120) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            Thread.sleep(5)
            compose.runOnUiThread {
                hostView?.draw(AndroidCanvas(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)))
            }
            frames += 1
        }
        assertTrue("burn haptic sequence never started", haptics.isBurnActive)
        assertEquals(1, haptics.burnDurationsMs.size)
        assertEquals(0, haptics.cancelBurnCount)
        assertEquals(0, finishes)

        // Backgrounding (ON_PAUSE) must cancel the in-flight hardware sequence immediately,
        // without waiting for tap-to-skip, completion, or disposal.
        compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        assertFalse(haptics.isBurnActive)
        assertTrue(haptics.cancelBurnCount >= 1)
        assertEquals(0, finishes)

        val cuesAtPause = haptics.playedCues
        repeat(60) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        assertFalse(haptics.isBurnActive)
        assertEquals(1, haptics.burnDurationsMs.size)
        assertEquals(cuesAtPause, haptics.playedCues)

        // Resuming must not replay the cancelled burn sequence or a fallback ignition cue.
        compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        repeat(120) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        assertFalse(haptics.isBurnActive)
        assertEquals(1, haptics.burnDurationsMs.size)
        assertEquals(cuesAtPause, haptics.playedCues)
    }

    @Test
    fun replacingDissolveStateDrivesTheNewSessionToCompletion() {
        compose.mainClock.autoAdvance = false
        val first = FlashpaperCardDissolveState(initialSeed = 42f)
        val second = FlashpaperCardDissolveState(initialSeed = 53f)
        var current by mutableStateOf(first)
        var completions = 0
        compose.setContent {
            FlashpaperCardDissolveContainer(
                state = current,
                isDissolving = true,
                reduceMotionOverride = true,
                onDissolveFinished = { completions += 1 },
                modifier = Modifier.size(120.dp),
                content = {},
            )
        }

        compose.mainClock.advanceTimeBy(100)
        assertTrue(first.isDissolving)
        assertTrue(first.progress > 0f)
        compose.runOnIdle { current = second }
        compose.mainClock.advanceTimeBy(700)

        compose.runOnIdle {
            assertFalse(first.isCompleted)
            assertTrue(first.progress < 1f)
            assertTrue(second.isCompleted)
            assertEquals(1, completions)
        }
    }
}
