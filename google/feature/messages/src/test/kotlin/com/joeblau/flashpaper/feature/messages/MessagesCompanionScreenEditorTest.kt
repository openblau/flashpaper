package com.joeblau.flashpaper.feature.messages

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.editor.CameraEditorPanelMetrics
import com.joeblau.flashpaper.core.editor.EditorSwatchColors
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.model.CameraEditorTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * Drives the real [MessagesCompanionScreen] (not the extracted dock) so call-site regressions,
 * such as composing the dock only while editing or wiring toolbar actions as whole-state
 * replacements, fail here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class MessagesCompanionScreenEditorTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.EXPANDED)
    private var cameraController: FlashCameraController? = null

    @After
    fun tearDown() {
        cameraController?.release()
    }

    private fun setScreen() {
        val controller = FlashCameraController(compose.activity)
        cameraController = controller
        compose.setContent {
            MessagesCompanionScreen(
                coordinator = coordinator,
                cameraController = controller,
                onCaptureReady = { _, _, _ -> },
                onRequestCameraPermission = {},
                onRequestAudioPermission = {},
                onOpenAppSettings = {},
                onOpenMusicAccessSettings = {},
                onRetryCameraStart = {},
                onRetryFailedInsert = { _, _, _ -> },
                hasAudioPermission = { false },
                createDraftFiles = { error("No capture in this test") },
            )
        }
        compose.waitForIdle()
    }

    private fun composeRoot(): View =
        compose.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)

    private fun dispatchImeBottomDp(dp: Float) {
        val px = (dp * compose.activity.resources.displayMetrics.density).roundToInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px))
            .setVisible(WindowInsetsCompat.Type.ime(), px > 0)
            .build()
        compose.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(composeRoot(), insets) }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
    }

    private fun dockDoneTop(): Dp =
        compose.onNodeWithContentDescription("Done").getUnclippedBoundsInRoot().top

    @Test
    fun screenKeepsTheMeasuredKeyboardHeightAcrossDoneAndReopen() {
        val keyboardHeightDp = 280f
        val fallback = CameraEditorPanelMetrics.panelHeightDp(viewportWidthDp = 411f, viewportHeightDp = 891f)
        assertNotEquals(keyboardHeightDp, fallback, 1f)

        setScreen()

        // Text editing measures the docked keyboard, then the keyboard hides on the way to Music.
        compose.runOnIdle { coordinator.showEditorTool(CameraEditorTool.TEXT) }
        compose.waitForIdle()
        dispatchImeBottomDp(keyboardHeightDp)
        dispatchImeBottomDp(0f)
        compose.runOnIdle { coordinator.showEditorTool(CameraEditorTool.MUSIC) }
        compose.waitForIdle()
        val measuredTop = dockDoneTop()

        // Done closes the editor (the shutter comes back), then Music is opened again directly.
        compose.onNodeWithContentDescription("Done").performClick()
        compose.waitForIdle()
        assertEquals(CameraEditorTool.NONE, coordinator.uiState.value.editor.activeTool)
        compose.onAllNodesWithContentDescription("Done").assertCountEquals(0)

        compose.runOnIdle { coordinator.showEditorTool(CameraEditorTool.MUSIC) }
        compose.waitForIdle()

        // The bar sits on top of a panel of the measured keyboard height, not the fallback.
        assertEquals(measuredTop.value, dockDoneTop().value, 0.5f)
    }

    @Test
    fun screenAppliesToolbarActionsToTheCoordinatorsCurrentDrawing() {
        val stroke = InkStroke(
            points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.4f, 0.4f)),
            colorArgb = EditorSwatchColors.RED,
            widthDp = 12f,
        )
        val second = stroke.copy(colorArgb = EditorSwatchColors.BLUE)
        val third = stroke.copy(colorArgb = EditorSwatchColors.GREEN)
        coordinator.showEditorTool(CameraEditorTool.DRAW)
        coordinator.addInkStroke(stroke)
        coordinator.addInkStroke(second)
        coordinator.addInkStroke(third)
        setScreen()

        fun click(description: String) = compose.onNodeWithContentDescription(description).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        val purple = click("Purple")
        val widest = click("Pen, 25 points")
        fun drawing() = coordinator.uiState.value.editor.editState.drawing

        // A color tap and a width tap inside one frame: the screen does not recompose between them.
        compose.runOnUiThread {
            purple()
            widest()
        }
        compose.waitForIdle()
        assertEquals(listOf(stroke, second, third), drawing().strokes)
        assertEquals(EditorSwatchColors.PURPLE, drawing().selectedColorArgb)
        assertEquals(25f, drawing().strokeWidthDp)

        // A stroke commit landing before a pick is handled in the same frame survives: the pick
        // applies to the newest drawing instead of restoring the stale composed snapshot.
        val green = click("Green")
        val thinnest = click("Pen, 1 points")
        compose.runOnUiThread {
            coordinator.addInkStroke(stroke)
            green()
            thinnest()
        }
        compose.waitForIdle()
        assertEquals(listOf(stroke, second, third, stroke), drawing().strokes)
        assertEquals(EditorSwatchColors.GREEN, drawing().selectedColorArgb)
        assertEquals(1f, drawing().strokeWidthDp)
    }
}
