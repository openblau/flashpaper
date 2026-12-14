package com.joeblau.flashpaper

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.pressBack
import com.joeblau.flashpaper.feature.camera.CameraTopBar
import com.joeblau.flashpaper.feature.camera.CancelSendWindow
import com.joeblau.flashpaper.feature.camera.TopLeftNavMode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CameraSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun menuLeavesCameraAboveItAndSupportsChildBackAndSwipeDismissal() {
        val open = mutableStateOf(true)
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("camera"))
            if (open.value) {
                CameraMenuSheet(onDismiss = { open.value = false }) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = "menu") {
                        composable("menu") {
                            Box(Modifier.fillMaxSize().testTag("menu").clickable { nav.navigate("settings") })
                        }
                        composable("settings") { Box(Modifier.fillMaxSize().testTag("settings")) }
                    }
                }
            }
        }
        val menu = compose.onNodeWithTag("menu")
        val camera = compose.onNodeWithTag("camera").fetchSemanticsNode().boundsInRoot
        val sheet = menu.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Leave room above the sheet: $sheet", sheet.top > camera.height * 0.05f)
        assertTrue("Use a tall, bottom-aligned sheet: $sheet", sheet.height > camera.height * 0.75f &&
            sheet.bottom > camera.height * 0.9f)
        menu.performClick()
        compose.onNodeWithTag("settings").assertIsDisplayed()
        pressBack()
        menu.assertIsDisplayed().performTouchInput { swipeDown() }
        menu.assertDoesNotExist()
        compose.onNodeWithTag("camera").assertIsDisplayed()
    }

    @Test
    fun inboxOnlyShowsAnActionWhenThereAreUnreadTaps() {
        val count = mutableStateOf(0)
        var opened = false
        compose.setContent {
            CameraTopBar(
                topLeftNavMode = TopLeftNavMode.MENU,
                recordingStartedAtMs = null,
                cancelSendWindow = null,
                unreadCount = count.value,
                isOnline = true,
                reduceMotion = true,
                onMenuClick = {},
                onClearEditsClick = {},
                onCancelSendClick = {},
                onUnreadTapsClick = { opened = true },
            )
        }
        val badge = compose.onNodeWithContentDescription("Unread taps")
        badge.assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        compose.runOnIdle { count.value = 2 }
        badge.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertTrue(opened)
            count.value = 0
        }
        badge.assertDoesNotExist()
    }

    @Test
    fun bothMetersSpanTheHeaderPastMenuAndCancel() {
        compose.mainClock.autoAdvance = false
        val started = SystemClock.elapsedRealtime() - 4_000
        val cancel = mutableStateOf<CancelSendWindow?>(null)
        compose.setContent {
            CameraTopBar(
                topLeftNavMode = TopLeftNavMode.MENU,
                recordingStartedAtMs = started.takeIf { cancel.value == null },
                cancelSendWindow = cancel.value,
                unreadCount = 0,
                isOnline = true,
                reduceMotion = true,
                onMenuClick = {},
                onClearEditsClick = {},
                onCancelSendClick = {},
                onUnreadTapsClick = {},
                modifier = Modifier.background(Color.Black).testTag("header"),
            )
        }
        fun checkMeter(control: String, isFilled: (Color) -> Boolean) {
            val header = compose.onNodeWithTag("header")
            val bounds = header.fetchSemanticsNode().boundsInRoot
            val button = compose.onNodeWithContentDescription(control).fetchSemanticsNode().boundsInRoot
            assertTrue("$control must sit inside the meter", bounds.bottom > button.bottom)
            val image = header.captureToImage().toPixelMap()
            val x = (image.width * 0.05f).toInt()
            assertTrue(isFilled(image[x, 1]))
            assertTrue(isFilled(image[x, image.height - 2]))
            assertTrue("Unfilled portion stays clear", !isFilled(image[image.width - 2, image.height - 2]))
        }
        compose.mainClock.advanceTimeBy(100)
        checkMeter("Menu") { it.red > 0.8f && it.blue < 0.3f }
        compose.runOnIdle { cancel.value = CancelSendWindow.start("test", System.nanoTime() / 1_000_000L) }
        compose.mainClock.advanceTimeBy(350)
        checkMeter("Cancel Send") { it.blue > 0.8f && it.red < 0.3f }
    }
}
