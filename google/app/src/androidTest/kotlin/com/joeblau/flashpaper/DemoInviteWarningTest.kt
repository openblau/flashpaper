package com.joeblau.flashpaper

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DemoInviteWarningTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyLogoutIsAvailableAndBackCannotDismissTheWarning() {
        var attempts = 0
        compose.setContent {
            FlashpaperTheme {
                DemoInviteWarning(onLogOut = {
                    if (++attempts == 1) error("Failed to clear session")
                    awaitCancellation()
                })
            }
        }
        compose.onNodeWithText("You’re on a demo account").assertIsDisplayed()
        pressBack()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        compose.onNodeWithText("Log Out").assertIsDisplayed().performClick()
        compose.onNodeWithText("Couldn’t log out. Please try again.").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        compose.onNodeWithText("Log Out").performClick()
        compose.onNodeWithText("Logging Out…").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(2, attempts) }
    }
}
