package com.joeblau.flashpaper

import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.design.TouchVisualizerOverlay
import com.joeblau.flashpaper.core.design.visualizedTouchPointerCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemBarsAndWindowTouchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun lightStatusIcons(): Pair<Boolean, Boolean> {
        val window = compose.activity.window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        return controller.isAppearanceLightStatusBars to controller.isAppearanceLightNavigationBars
    }

    @Test
    @Config(qualifiers = "notnight")
    fun forcedDarkScreensKeepLightSystemBarIconsInSystemLightMode() {
        // MainActivity's edge-to-edge setup follows the system: dark icons in light mode.
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            )
        }
        assertEquals(true to true, lightStatusIcons())

        var showFollowSystemScreen by mutableStateOf(false)
        compose.setContent {
            FlashpaperTheme {
                Text("Forced dark camera")
                if (showFollowSystemScreen) {
                    FlashpaperTheme(followSystemTheme = true) { Text("Onboarding") }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("Forced-dark UI needs light icons", false to false, lightStatusIcons())

        compose.runOnIdle { showFollowSystemScreen = true }
        compose.waitForIdle()
        assertEquals("A light follow-system screen needs dark icons", true to true, lightStatusIcons())

        compose.runOnIdle { showFollowSystemScreen = false }
        compose.waitForIdle()
        assertEquals(false to false, lightStatusIcons())
    }

    @Test
    @Config(qualifiers = "night")
    fun followSystemScreensKeepLightIconsInSystemDarkMode() {
        compose.setContent {
            FlashpaperTheme(followSystemTheme = true) { Text("Onboarding") }
        }
        compose.waitForIdle()
        assertEquals(false to false, lightStatusIcons())
    }

    @Test
    fun touchesInsideADialogWindowAreVisualizedWithoutBeingConsumed() {
        var clicks = 0
        var visualizerEnabled by mutableStateOf(true)
        compose.setContent {
            TouchVisualizerOverlay(enabled = visualizerEnabled) {
                AlertDialog(
                    onDismissRequest = {},
                    confirmButton = { TextButton(onClick = { clicks += 1 }) { Text("Confirm") } },
                    text = { Text("Synthetic dialog") },
                )
            }
        }
        compose.onNodeWithText("Synthetic dialog").fetchSemanticsNode()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        val window = dialogWindow()
        assertEquals(0, visualizedTouchPointerCount(window))

        val center = compose.onNodeWithText("Confirm").fetchSemanticsNode().boundsInWindow.center
        val downTime = SystemClock.uptimeMillis()
        compose.runOnUiThread {
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, center.x, center.y, 0)
            window.decorView.dispatchTouchEvent(down)
            down.recycle()
        }
        assertEquals(1, visualizedTouchPointerCount(window))
        compose.runOnUiThread {
            val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, center.x, center.y, 0)
            window.decorView.dispatchTouchEvent(up)
            up.recycle()
        }
        assertEquals(0, visualizedTouchPointerCount(window))
        compose.waitForIdle()
        assertEquals("The dialog still receives the touch", 1, clicks)

        compose.runOnIdle { visualizerEnabled = false }
        compose.waitForIdle()
        assertNull(visualizedTouchPointerCount(window))
    }

    private fun dialogWindow(): Window {
        fun View.provider(): DialogWindowProvider? {
            if (this is DialogWindowProvider) return this
            if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).provider()?.let { return it }
            return null
        }
        val provider = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { it.provider() }
        assertFalse("A dialog window must be showing", provider == null)
        return provider!!.window.also { assertTrue(it.decorView.isAttachedToWindow) }
    }
}
