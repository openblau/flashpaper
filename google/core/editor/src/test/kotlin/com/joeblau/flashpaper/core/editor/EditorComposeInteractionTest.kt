package com.joeblau.flashpaper.core.editor

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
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
        compose.onNodeWithContentDescription("Draw").performClick()
        compose.waitForIdle()

        // The editor state changes outside the toolbar (for example a newly committed stroke).
        val updatedDrawing = editState.drawing.addStroke(stroke).addStroke(stroke.copy(colorArgb = EditorSwatchColors.BLUE))
        compose.runOnIdle { editState = editState.copy(drawing = updatedDrawing) }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Undo stroke").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(updatedDrawing.undo(), editState.drawing)

        compose.onNodeWithContentDescription("Clear drawing").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(updatedDrawing.undo().clear(), editState.drawing)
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
        compose.onNodeWithContentDescription("Draw").performClick()
        compose.waitForIdle()

        val undo = compose.onNodeWithContentDescription("Undo stroke").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!

        // Double Undo inside one frame: the dock does not recompose between the two taps.
        compose.runOnUiThread {
            undo()
            undo()
        }
        compose.waitForIdle()
        assertEquals(three.undo().undo(), editState.drawing)

        // A stroke committed by another finger lands before Undo is handled in the same frame.
        val redo = compose.onNodeWithContentDescription("Redo stroke").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        val committed = stroke.copy(colorArgb = EditorSwatchColors.GREEN)
        val beforeRace = editState.drawing
        compose.runOnUiThread {
            editState = editState.updateDrawing { it.addStroke(committed) }
            undo()
            redo()
        }
        compose.waitForIdle()
        assertEquals(beforeRace.addStroke(committed).undo().redo(), editState.drawing)
        assertEquals(committed, editState.drawing.strokes.last())
    }
}
