package com.joeblau.flashpaper.core.fx

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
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
