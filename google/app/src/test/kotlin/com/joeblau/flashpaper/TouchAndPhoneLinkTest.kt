package com.joeblau.flashpaper

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.joeblau.flashpaper.core.design.TouchVisualizerOverlay
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouchAndPhoneLinkTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun visualizerTogglePreservesContentCompositionState() {
        var visualizerEnabled by mutableStateOf(false)
        compose.setContent {
            TouchVisualizerOverlay(enabled = visualizerEnabled) {
                var clicks by remember { mutableIntStateOf(0) }
                Button(onClick = { clicks += 1 }) {
                    Text("Clicks $clicks")
                }
            }
        }

        compose.onNodeWithText("Clicks 0").performClick()
        compose.onNodeWithText("Clicks 1").assertIsDisplayed()
        compose.runOnIdle { visualizerEnabled = true }
        compose.onNodeWithText("Clicks 1").assertIsDisplayed()
        compose.runOnIdle { visualizerEnabled = false }
        compose.onNodeWithText("Clicks 1").assertIsDisplayed()
    }

    @Test
    fun successfulPhoneJoinClearsPendingDialogImmediately() {
        var joined = 0
        var dismissed = 0
        compose.setContent {
            PhoneLinkDialog(
                text = "synthetic-link",
                previewPhoneLink = { "Synthetic Group" },
                joinPhoneLink = { joined += 1 },
                dismiss = { dismissed += 1 },
            )
        }

        compose.onNodeWithText("Join Group").performClick()
        compose.waitUntil(timeoutMillis = 5_000) { dismissed == 1 }
        assertEquals(1, joined)
    }

    @Test
    fun failedPhoneJoinKeepsPendingDialogForRetry() {
        var dismissed = 0
        var closedWithoutClearing = 0
        compose.setContent {
            PhoneLinkDialog(
                text = "synthetic-link",
                previewPhoneLink = { "Synthetic Group" },
                joinPhoneLink = { error("Synthetic join failure") },
                dismiss = { dismissed += 1 },
                onCloseWithoutClearing = { closedWithoutClearing += 1 },
            )
        }

        compose.onNodeWithText("Join Group").performClick()
        compose.onNodeWithText("Couldn’t join. Check your connection or ask for a fresh link.")
            .assertIsDisplayed()
        assertEquals(0, dismissed)
        compose.onNodeWithText("OK").assertIsDisplayed()
        compose.onNodeWithText("Try Again").assertIsDisplayed()

        // F116: Tapping OK after a transient failure closes without clearing PendingPhoneLinkStore.
        compose.onNodeWithText("OK").performClick()
        assertEquals(0, dismissed)
        assertEquals(1, closedWithoutClearing)
    }

    @Test
    fun failedPhoneJoinTryAgainRetriesAndDismissesOnSuccess() {
        var attempts = 0
        var dismissed = 0
        compose.setContent {
            PhoneLinkDialog(
                text = "synthetic-link",
                previewPhoneLink = { "Synthetic Group" },
                joinPhoneLink = {
                    attempts += 1
                    if (attempts == 1) error("Transient offline failure")
                },
                dismiss = { dismissed += 1 },
            )
        }

        compose.onNodeWithText("Join Group").performClick()
        compose.onNodeWithText("Try Again").assertIsDisplayed()
        assertEquals(0, dismissed)

        compose.onNodeWithText("Try Again").performClick()
        compose.waitUntil(timeoutMillis = 5_000) { dismissed == 1 }
        assertEquals(2, attempts)
    }
}
