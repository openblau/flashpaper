package com.joeblau.flashpaper.core.editor

import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.model.CameraEditorTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EditorComposeInteractionTest {

    @get:Rule
    val compose = createComposeRule()

    private data class TransformCall(val dx: Float, val dy: Float, val scale: Float, val rotation: Float)

    private fun setCaptionCanvas(
        revision: () -> Int,
        transforms: MutableList<TransformCall>,
    ) {
        compose.setContent {
            TextOverlayCanvas(
                state = TextOverlayState().withText("Hello"),
                isEditingText = true,
                onTextChanged = { _, _ -> },
                onTransformChanged = { dx, dy, scale, rotation ->
                    transforms += TransformCall(dx, dy, scale, rotation)
                },
                captionResetRevision = revision(),
                modifier = Modifier.size(390.dp, 690.dp),
            )
        }
    }

    @Test
    fun captionRequestsAutocorrectOnTheTextKeyboard() {
        lateinit var hostView: View
        compose.setContent {
            hostView = LocalView.current
            TextOverlayCanvas(
                state = TextOverlayState(),
                isEditingText = true,
                onTextChanged = { _, _ -> },
                onTransformChanged = { _, _, _, _ -> },
            )
        }

        compose.runOnIdle {
            val info = EditorInfo()
            checkNotNull(hostView.onCreateInputConnection(info))
            assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
            assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        }
    }

    @Test
    fun captionDragWithoutResetCommitsTransformOnRelease() {
        val transforms = mutableListOf<TransformCall>()
        setCaptionCanvas(revision = { 0 }, transforms = transforms)

        compose.onRoot().performTouchInput {
            down(center)
            moveBy(Offset(0f, 60f))
            moveBy(Offset(0f, 60f))
            up()
        }
        compose.waitForIdle()

        assertEquals(1, transforms.size)
        assertTrue(transforms.single().dy > 0f)
    }

    @Test
    fun captionResetRevisionMidGestureDiscardsInFlightTransform() {
        val transforms = mutableListOf<TransformCall>()
        var revision by mutableIntStateOf(0)
        setCaptionCanvas(revision = { revision }, transforms = transforms)

        compose.onRoot().performTouchInput {
            down(center)
            moveBy(Offset(0f, 60f))
            moveBy(Offset(0f, 60f))
        }
        compose.runOnIdle { revision += 1 }
        compose.waitForIdle()
        compose.onRoot().performTouchInput {
            moveBy(Offset(0f, 60f))
            up()
        }
        compose.waitForIdle()

        assertTrue("A reset mid-gesture must not commit the stale transform: $transforms", transforms.isEmpty())
    }

    private val stroke = InkStroke(
        points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.4f, 0.4f)),
        colorArgb = EditorSwatchColors.RED,
        widthDp = 12f,
    )

    @Test
    fun drawingToolbarActsOnLatestEditorStateAfterExternalUpdate() {
        var editState by mutableStateOf(CameraEditState().openTool(CameraEditorTool.DRAW))
        compose.setContent {
            CameraEditorDock(
                editState = editState,
                onSelectTool = {},
                onDone = {},
                onDrawingAction = { transform -> editState = editState.updateDrawing(transform) },
                musicPanelContent = {},
            )
        }
        compose.waitForIdle()

        // The editor state changes outside the toolbar (for example a newly committed stroke).
        val updatedDrawing = editState.drawing.addStroke(stroke).addStroke(stroke.copy(colorArgb = EditorSwatchColors.BLUE))
        compose.runOnIdle { editState = editState.copy(drawing = updatedDrawing) }
        compose.waitForIdle()

        // Picking a color or width must keep the externally added strokes.
        compose.onNodeWithContentDescription("Purple").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(updatedDrawing.selectColor(EditorSwatchColors.PURPLE), editState.drawing)

        compose.onNodeWithContentDescription("Pen, 25 points").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(updatedDrawing.selectColor(EditorSwatchColors.PURPLE).selectWidth(25f), editState.drawing)
    }

    @Test
    fun drawingToolbarActionsBeforeTheNextRecompositionComposeInsteadOfOverwriting() {
        val three = DrawingState()
            .addStroke(stroke)
            .addStroke(stroke.copy(colorArgb = EditorSwatchColors.BLUE))
            .addStroke(stroke.copy(colorArgb = EditorSwatchColors.YELLOW))
        var editState by mutableStateOf(CameraEditState(drawing = three).openTool(CameraEditorTool.DRAW))
        compose.setContent {
            CameraEditorDock(
                editState = editState,
                onSelectTool = {},
                onDone = {},
                onDrawingAction = { transform -> editState = editState.updateDrawing(transform) },
                musicPanelContent = {},
            )
        }
        compose.waitForIdle()

        fun click(description: String) = compose.onNodeWithContentDescription(description).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        val purple = click("Purple")
        val widest = click("Pen, 25 points")

        // A color tap and a width tap inside one frame: the dock does not recompose between them.
        compose.runOnUiThread {
            purple()
            widest()
        }
        compose.waitForIdle()
        assertEquals(three.selectColor(EditorSwatchColors.PURPLE).selectWidth(25f), editState.drawing)

        // A stroke committed by another finger lands before a pick is handled in the same frame.
        val green = click("Green")
        val thinnest = click("Pen, 1 points")
        val committed = stroke.copy(colorArgb = EditorSwatchColors.GREEN)
        val beforeRace = editState.drawing
        compose.runOnUiThread {
            editState = editState.updateDrawing { it.addStroke(committed) }
            green()
            thinnest()
        }
        compose.waitForIdle()
        assertEquals(beforeRace.addStroke(committed).selectColor(EditorSwatchColors.GREEN).selectWidth(1f), editState.drawing)
        assertEquals(committed, editState.drawing.strokes.last())
    }

    @Test
    fun drawingPanelOffersOnlyApplePenWidthsAndColorsWithNoEraserOrUndo() {
        val drawing = DrawingState().addStroke(
            InkStroke(
                points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.4f, 0.4f)),
                colorArgb = EditorSwatchColors.RED,
                widthDp = 12f,
            ),
        )
        compose.setContent {
            CameraEditorDock(
                editState = CameraEditState(drawing = drawing).openTool(CameraEditorTool.DRAW),
                onSelectTool = {},
                onDone = {},
                onDrawingAction = {},
                musicPanelContent = {},
            )
        }
        // Tapping the selected Draw tab used to reveal brush and history controls; like the iOS
        // segmented control it now does nothing.
        compose.onNodeWithContentDescription("Draw").performClick()
        compose.waitForIdle()

        for (width in IosDrawingToolsFixture.WIDTHS_PT) {
            compose.onNodeWithContentDescription("Pen, ${width.toInt()} points").assertExists()
        }
        compose.onAllNodesWithContentDescription("points", substring = true)
            .assertCountEquals(IosDrawingToolsFixture.WIDTHS_PT.size)
        for ((name, _) in IosDrawingToolsFixture.SWATCHES) {
            compose.onNodeWithContentDescription(name).assertExists()
        }
        for (removed in listOf(
            "Eraser", "Pen", "Marker", "Highlighter", "Undo stroke", "Redo stroke", "Clear drawing",
            "Show brush options", "Hide brush options",
        )) {
            compose.onAllNodesWithContentDescription(removed).assertCountEquals(0)
        }
    }
}
