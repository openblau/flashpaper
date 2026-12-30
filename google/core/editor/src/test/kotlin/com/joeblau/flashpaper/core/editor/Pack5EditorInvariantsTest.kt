package com.joeblau.flashpaper.core.editor

import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack5EditorInvariantsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun f236TextOverlayCanvasPinsImageSpaceFontScaleAcrossSystemFontScales() {
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = fontScale)) {
                Box(modifier = Modifier.size(390.dp, 690.dp)) {
                    TextOverlayCanvas(
                        state = TextOverlayState(
                            text = "Image Space Caption",
                            fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
                            maxLines = 4,
                        ),
                        isEditingText = false,
                        onTextChanged = { _, _ -> },
                        onTransformChanged = { _, _, _, _ -> },
                    )
                }
            }
        }
        compose.waitForIdle()
        val boundsAt1x = compose.onNodeWithText("Image Space Caption").fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { fontScale = 2.0f }
        compose.waitForIdle()
        val boundsAt2x = compose.onNodeWithText("Image Space Caption").fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { fontScale = 0.85f }
        compose.waitForIdle()
        val boundsAtSmall = compose.onNodeWithText("Image Space Caption").fetchSemanticsNode().boundsInRoot

        assertEquals(boundsAt1x.width, boundsAt2x.width, 1f)
        assertEquals(boundsAt1x.height, boundsAt2x.height, 1f)
        assertEquals(boundsAt1x.width, boundsAtSmall.width, 1f)
        assertEquals(boundsAt1x.height, boundsAtSmall.height, 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun captureRendersTheCaptionBeyondFourTimesItsOriginalSize() {
        val caption = TextOverlayState(text = "W").withTransform(scaleFactor = 8f)
        val image = requireNotNull(renderTextToBitmap(caption, 400, 600, referenceWidthDp = 400f))
        // At 8× the white glyph reaches the left quarter of the capture.
        val leftQuarter = IntArray(100 * image.height)
        image.getPixels(leftQuarter, 0, 100, 0, 0, 100, image.height)
        assertTrue(leftQuarter.any { it == Color.WHITE })
    }

    @Test
    fun f238TextOverlayStateAndRenderTextOntoCanvasEnforceMaxLines() {
        val fourLineText = "Line 1\nLine 2\nLine 3\nLine 4"
        val sixLineText = "Line 1\nLine 2\nLine 3\nLine 4\nLine 5\nLine 6"

        val baseState = TextOverlayState(
            text = sixLineText,
            fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
            maxLines = 4,
        )
        assertEquals(4, baseState.clamped().maxLines)
        assertEquals(4, baseState.cleared().maxLines)
        assertEquals(Int.MAX_VALUE, baseState.copy(maxLines = 0).clamped().maxLines)

        val cappedSix = buildCaptionStaticLayout(
            state = baseState,
            widthPx = 600,
            referenceWidthDp = 390f,
        )
        val fourOnly = buildCaptionStaticLayout(
            state = baseState.copy(text = fourLineText),
            widthPx = 600,
            referenceWidthDp = 390f,
        )
        val uncappedSix = buildCaptionStaticLayout(
            state = baseState.copy(maxLines = Int.MAX_VALUE),
            widthPx = 600,
            referenceWidthDp = 390f,
        )

        assertEquals(4, cappedSix.lineCount)
        assertEquals(4, fourOnly.lineCount)
        assertEquals(6, uncappedSix.lineCount)
        assertEquals(fourOnly.height, cappedSix.height)
        assertTrue(
            "Uncapped 6-line export (${uncappedSix.height}) should be taller than maxLines=4 export (${cappedSix.height})",
            uncappedSix.height > cappedSix.height,
        )
        assertNotNull(
            renderTextToBitmap(
                state = baseState,
                widthPx = 600,
                heightPx = 1200,
                referenceWidthDp = 390f,
            ),
        )
    }

    @Test
    fun f263CaptionTextSyncBufferHandlesFifoRepeatedTextEchoesByMonotonicRevision() {
        val buffer = CaptionTextSyncBuffer(initialText = "", initialResetRevision = 0, initialEditRevision = 0L)

        // Rapid local sequence "a" -> "ab" -> "a"
        val rev1 = buffer.recordLocalEdit("a")
        val rev2 = buffer.recordLocalEdit("ab")
        val rev3 = buffer.recordLocalEdit("a")
        assertTrue(rev1 < rev2 && rev2 < rev3)

        // Buffered FIFO pipeline delivers ALL three echoes in order, starting with the earlier "a".
        assertNull(
            buffer.reconcileExternal(
                externalText = "a",
                currentLocalText = "a",
                externalEditRevision = rev1,
            ),
        )
        // Intermediate "ab" echo MUST be recognized as stale local echo (rev2 <= rev3), never overwriting "a".
        assertNull(
            buffer.reconcileExternal(
                externalText = "ab",
                currentLocalText = "a",
                externalEditRevision = rev2,
            ),
        )
        assertNull(
            buffer.reconcileExternal(
                externalText = "a",
                currentLocalText = "a",
                externalEditRevision = rev3,
            ),
        )

        // Genuine external clear (editRevision reset to 0) must still synchronize immediately.
        assertEquals(
            "",
            buffer.reconcileExternal(
                externalText = "",
                currentLocalText = "a",
                externalEditRevision = 0L,
            ),
        )

        // Subsequent local edit after external reset gets a strictly higher revision.
        val rev4 = buffer.recordLocalEdit("next")
        assertTrue(rev4 > rev3)
        assertNull(
            buffer.reconcileExternal(
                externalText = "next",
                currentLocalText = "next",
                externalEditRevision = rev4,
            ),
        )
    }

    @Test
    fun f264TextOverlayCanvasSynchronizesExternalResetViaEffectWithoutClobberingLocalEdits() {
        var textState by mutableStateOf(TextOverlayState(text = "Hello"))
        var resetRevision by mutableIntStateOf(0)

        compose.setContent {
            Box(modifier = Modifier.size(390.dp, 690.dp)) {
                TextOverlayCanvas(
                    state = textState,
                    isEditingText = true,
                    onTextChanged = { updated, _ -> textState = textState.withText(updated) },
                    onTextEdited = { updated, _, rev -> textState = textState.withText(updated, editRevision = rev) },
                    onTransformChanged = { _, _, _, _ -> },
                    captionResetRevision = resetRevision,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Caption text").performTextInput("!")
        compose.waitForIdle()
        assertEquals("Hello!", textState.text)
        assertTrue(textState.editRevision > 0L)

        compose.runOnIdle {
            textState = textState.cleared()
            resetRevision += 1
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Caption text").assertTextEquals("")
    }

    @Test
    fun f250CameraFloatingControlsHidesSensorsAndEditorToolsWhileRecordingButKeepsFlip() {
        var isRecording by mutableStateOf(false)
        var flipClicks = 0
        compose.setContent {
            Box(modifier = Modifier.size(390.dp, 690.dp)) {
                CameraFloatingControls(
                    editState = CameraEditState(),
                    onOpenSensors = {},
                    onOpenTool = {},
                    onFlipCamera = { flipClicks += 1 },
                    isRecording = isRecording,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Sensors").assertIsDisplayed()
        compose.onNodeWithContentDescription("Draw").assertIsDisplayed()
        compose.onNodeWithContentDescription("Music Sync").assertIsDisplayed()
        compose.onNodeWithContentDescription("Text").assertIsDisplayed()
        compose.onNodeWithContentDescription("Flip camera").assertIsDisplayed()

        compose.runOnIdle { isRecording = true }
        compose.waitForIdle()

        compose.onAllNodesWithContentDescription("Sensors").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Draw").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Music Sync").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Text").assertCountEquals(0)
        compose.onNodeWithContentDescription("Flip camera").assertIsDisplayed().performClick()
        assertEquals(1, flipClicks)
    }
}
