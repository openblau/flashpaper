package com.joeblau.flashpaper.core.editor

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.joeblau.flashpaper.core.model.CameraEditorTool
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class EditorDockPersistenceTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun composeRoot(): View =
        compose.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)

    private fun dispatchImeBottomDp(dp: Float) {
        val px = (dp * compose.activity.resources.displayMetrics.density).roundToInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px))
            .setVisible(WindowInsetsCompat.Type.ime(), px > 0)
            .build()
        compose.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(composeRoot(), insets) }
    }

    @Test
    fun dockKeepsMeasuredKeyboardHeightAcrossDoneAndReopen() {
        var editState by mutableStateOf(CameraEditState().openTool(CameraEditorTool.TEXT))
        val musicPanelHeights = mutableListOf<Float>()
        compose.setContent {
            CameraEditorDock(
                editState = editState,
                onSelectTool = {},
                onDone = {},
                onDrawingStateChange = {},
                musicPanelContent = { musicPanelHeights += it },
                modifier = Modifier.fillMaxSize(),
            )
        }
        compose.waitForIdle()
        dispatchImeBottomDp(280f)
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()

        compose.runOnIdle { editState = editState.finishEditing() }
        dispatchImeBottomDp(0f)
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { editState = editState.openTool(CameraEditorTool.MUSIC) }
        compose.waitForIdle()

        assertEquals(280f, musicPanelHeights.last(), 1f)
    }
}
