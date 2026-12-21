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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import com.joeblau.flashpaper.core.design.FlashpaperDialog
import com.joeblau.flashpaper.core.design.FlashpaperModalBottomSheet
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.design.TouchVisualizerOverlay
import com.joeblau.flashpaper.core.design.visualizePopupTouches
import com.joeblau.flashpaper.core.design.visualizedPopupTouchPointerCounts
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
import java.io.File
import java.time.Duration

@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemBarsAndWindowTouchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun lightStatusIcons(window: Window = compose.activity.window): Pair<Boolean, Boolean> {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        return controller.isAppearanceLightStatusBars to controller.isAppearanceLightNavigationBars
    }

    private fun useSystemFollowingEdgeToEdge() {
        // MainActivity's edge-to-edge setup follows the system: dark icons in light mode.
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            )
        }
    }

    @Test
    @Config(qualifiers = "notnight")
    fun forcedDarkScreensKeepLightSystemBarIconsInSystemLightMode() {
        useSystemFollowingEdgeToEdge()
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
    @Config(qualifiers = "notnight")
    fun themesLeavingOutOfOrderKeepTheVisibleThemesIcons() {
        useSystemFollowingEdgeToEdge()
        var showRoot by mutableStateOf(true)
        var showDarkScreen by mutableStateOf(true)
        var showLightScreen by mutableStateOf(false)
        compose.setContent {
            if (showRoot) {
                FlashpaperTheme {
                    if (showDarkScreen) FlashpaperTheme { Text("Forced dark screen") }
                    if (showLightScreen) FlashpaperTheme(followSystemTheme = true) { Text("Onboarding") }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(false to false, lightStatusIcons())

        // A light screen enters while the dark one is still composed (e.g. during a transition)...
        compose.runOnIdle { showLightScreen = true }
        compose.waitForIdle()
        assertEquals(true to true, lightStatusIcons())

        // ...and the dark screen leaves first. The light screen is still showing.
        compose.runOnIdle { showDarkScreen = false }
        compose.waitForIdle()
        assertEquals("The remaining light screen needs dark icons", true to true, lightStatusIcons())

        compose.runOnIdle { showLightScreen = false }
        compose.waitForIdle()
        assertEquals(false to false, lightStatusIcons())

        compose.runOnIdle { showRoot = false }
        compose.waitForIdle()
        assertEquals("The window gets its own icons back", true to true, lightStatusIcons())
    }

    @Test
    @Config(qualifiers = "notnight")
    fun sheetsOverForcedDarkScreensKeepLightBarIconsInSystemLightMode() {
        useSystemFollowingEdgeToEdge()
        compose.setContent {
            FlashpaperTheme {
                ModalBottomSheet(onDismissRequest = {}) { Text("Group sensors") }
            }
        }
        compose.onNodeWithText("Group sensors").fetchSemanticsNode()
        val sheet = dialogWindows().single()
        assertEquals("A dark sheet needs light bar icons", false to false, lightStatusIcons(sheet))
    }

    @Test
    @Config(qualifiers = "notnight")
    fun sheetsOverFollowSystemScreensUseDarkBarIconsInSystemLightMode() {
        compose.setContent {
            FlashpaperTheme {
                FlashpaperTheme(followSystemTheme = true) {
                    ModalBottomSheet(onDismissRequest = {}) { Text("Profile setup") }
                }
            }
        }
        compose.onNodeWithText("Profile setup").fetchSemanticsNode()
        assertEquals(true to true, lightStatusIcons(dialogWindows().single()))
    }

    @Test
    @Config(qualifiers = "notnight")
    fun sheetsOpenedFromTheCameraMenuKeepLightBarIconsInSystemLightMode() {
        useSystemFollowingEdgeToEdge()
        compose.setContent {
            FlashpaperTheme {
                CameraMenuSheet(onDismiss = {}) {
                    Text("Menu")
                    // e.g. MenuScreen's flush sheet or MyGroupsScreen's GroupShareSheet
                    ModalBottomSheet(onDismissRequest = {}) { Text("Share group") }
                }
            }
        }
        compose.onNodeWithText("Share group").fetchSemanticsNode()
        val sheets = dialogWindows()
        assertEquals(2, sheets.size)
        sheets.forEach { assertEquals("Every menu sheet is dark", false to false, lightStatusIcons(it)) }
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

    @Test
    fun touchesInsideABottomSheetAreVisualizedWithoutBeingConsumed() {
        compose.setContent {
            TouchVisualizerOverlay(enabled = true) {
                ModalBottomSheet(onDismissRequest = {}) {
                    TextButton(onClick = {}) { Text("Sheet action") }
                }
            }
        }
        compose.onNodeWithText("Sheet action").fetchSemanticsNode()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        val window = dialogWindow()
        assertEquals(0, visualizedTouchPointerCount(window))

        // Dispatch through the sheet window, as the platform does; test input injection would skip it.
        val center = compose.onNodeWithText("Sheet action").fetchSemanticsNode().boundsInWindow.center
        val downTime = SystemClock.uptimeMillis()
        var handled = false
        compose.runOnUiThread {
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, center.x, center.y, 0)
            handled = window.decorView.dispatchTouchEvent(down)
            down.recycle()
        }
        assertTrue("The sheet content still receives the touch", handled)
        assertEquals(1, visualizedTouchPointerCount(window))
        compose.runOnUiThread {
            val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, center.x, center.y, 0)
            window.decorView.dispatchTouchEvent(up)
            up.recycle()
        }
        assertEquals(0, visualizedTouchPointerCount(window))
    }

    @Test
    fun touchesInsideAPopupMenuAreVisualizedWithoutBeingConsumed() {
        var clicks = 0
        var visualizerEnabled by mutableStateOf(true)
        compose.setContent {
            TouchVisualizerOverlay(enabled = visualizerEnabled) {
                DropdownMenu(expanded = true, onDismissRequest = {}, modifier = Modifier.visualizePopupTouches()) {
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { clicks += 1 })
                }
            }
        }
        compose.waitForIdle()
        assertEquals(listOf(0), visualizedPopupTouchPointerCounts())

        compose.onNodeWithText("Rename").performTouchInput { down(center) }
        compose.waitForIdle()
        assertEquals(listOf(1), visualizedPopupTouchPointerCounts())
        compose.onNodeWithText("Rename").performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf(0), visualizedPopupTouchPointerCounts())
        assertEquals("The menu item still receives the touch", 1, clicks)

        compose.runOnIdle { visualizerEnabled = false }
        compose.waitForIdle()
        assertEquals(emptyList<Int>(), visualizedPopupTouchPointerCounts())
    }

    @Test
    fun everyPopupInTheAppOptsIntoTouchVisualization() {
        var root = File(System.getProperty("user.dir")!!).absoluteFile
        while (!File(root, "settings.gradle.kts").exists()) root = root.parentFile!!
        val popupCall = Regex("""\b(DropdownMenu|ExposedDropdownMenu|Popup)\(""")
        val missing = root.walkTopDown()
            .onEnter { it.name != "build" && !it.name.startsWith(".") && it.name != "node_modules" }
            .filter { it.isFile && it.extension == "kt" && "${File.separator}src${File.separator}main${File.separator}" in it.path }
            .flatMap { file ->
                val text = file.readText()
                popupCall.findAll(text).mapNotNull { match ->
                    var depth = 0
                    var end = match.range.last
                    while (end < text.length) {
                        when (text[end]) {
                            '(' -> depth += 1
                            ')' -> if (--depth == 0) break
                        }
                        end += 1
                    }
                    val arguments = text.substring(match.range.last, end)
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    "${file.relativeTo(root)}:$line".takeUnless { "visualizePopupTouches()" in arguments }
                }
            }
            .toList()
        assertTrue("A popup has no window the touch visualizer can hook; add Modifier.visualizePopupTouches(): $missing", missing.isEmpty())
    }

    @Test
    fun dialogTouchVisualizerStopsWhenHostLifecycleStops() {
        compose.setContent {
            TouchVisualizerOverlay(enabled = true) {
                AlertDialog(
                    onDismissRequest = {},
                    confirmButton = { TextButton(onClick = {}) { Text("OK") } },
                    text = { Text("Lifecycle dialog") },
                )
            }
        }
        compose.onNodeWithText("Lifecycle dialog").fetchSemanticsNode()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        val window = dialogWindow()
        assertEquals(0, visualizedTouchPointerCount(window))

        // Backgrounding the Activity moves Lifecycle to CREATED (ON_STOP): visualizer must detach and stop polling.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertNull(
            "DialogTouchVisualizer must stop and detach when host Activity reaches ON_STOP",
            visualizedTouchPointerCount(window),
        )

        // Returning to foreground restarts dialog touch observation.
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(0, visualizedTouchPointerCount(window))
    }

    @Test
    @Config(qualifiers = "notnight")
    fun flashpaperDialogAndNestedSheetPreserveForcedDarkThemeInSystemLightMode() {
        useSystemFollowingEdgeToEdge()
        var dialogSawDark: Boolean? = null
        var nestedSheetSawDark: Boolean? = null
        compose.setContent {
            FlashpaperTheme {
                FlashpaperDialog(onDismissRequest = {}) {
                    dialogSawDark = isSystemInDarkTheme()
                    FlashpaperModalBottomSheet(onDismissRequest = {}) {
                        nestedSheetSawDark = isSystemInDarkTheme()
                        Text("Nested dark sheet")
                    }
                }
            }
        }
        compose.onNodeWithText("Nested dark sheet").fetchSemanticsNode()
        assertEquals("FlashpaperDialog must preserve forced-dark theme inside its window", true, dialogSawDark)
        assertEquals("Nested FlashpaperModalBottomSheet must preserve forced-dark theme", true, nestedSheetSawDark)
        val windows = dialogWindows()
        assertEquals(2, windows.size)
        windows.forEach { assertEquals(false to false, lightStatusIcons(it)) }
    }

    @Test
    fun everyModalBottomSheetAndDialogOutsideCoreDesignUsesFlashpaperWrappers() {
        var root = File(System.getProperty("user.dir")!!).absoluteFile
        while (!File(root, "settings.gradle.kts").exists()) root = root.parentFile!!
        val rawWindowCall = Regex("""(?<![A-Za-z0-9_])(ModalBottomSheet|Dialog)\(""")
        val coreDesignPrefix = "core${File.separator}design${File.separator}"
        val unwrapped = root.walkTopDown()
            .onEnter { it.name != "build" && !it.name.startsWith(".") && it.name != "node_modules" }
            .filter {
                it.isFile &&
                    it.extension == "kt" &&
                    "${File.separator}src${File.separator}main${File.separator}" in it.path &&
                    coreDesignPrefix !in it.relativeTo(root).path
            }
            .flatMap { file ->
                val text = file.readText()
                rawWindowCall.findAll(text).map { match ->
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    "${file.relativeTo(root)}:$line (${match.groupValues[1]})"
                }
            }
            .toList()
        assertTrue(
            "Use FlashpaperModalBottomSheet / FlashpaperDialog from :core:design so new windows re-apply FlashpaperTheme: $unwrapped",
            unwrapped.isEmpty(),
        )
    }

    private fun dialogWindows(): List<Window> {
        fun View.provider(): DialogWindowProvider? {
            if (this is DialogWindowProvider) return this
            if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).provider()?.let { return it }
            return null
        }
        return WindowInspector.getGlobalWindowViews()
            .filter { it.isAttachedToWindow }
            .mapNotNull { it.provider()?.window }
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
