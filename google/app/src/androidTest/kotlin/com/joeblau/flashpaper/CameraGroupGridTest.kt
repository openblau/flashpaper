package com.joeblau.flashpaper

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.feature.camera.CameraGroupPagerGrid
import com.joeblau.flashpaper.feature.camera.FlightRect
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CameraGroupGridTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun negativeSpaceBetweenTilesDoesNotBecomeACaptureTarget() {
        val groups = List(8) { FlashGroup("id$it", "Group $it", "owner", isOwned = true) }
        val pages = mutableStateOf(emptyList<List<FlashGroup>>())
        val loading = mutableStateOf(true)
        val bounds = mutableMapOf<String, FlightRect>()
        val taps = mutableListOf<String>()
        compose.setContent {
            CameraGroupPagerGrid(
                pages = pages.value,
                loadingGroups = loading.value,
                currentPage = 0,
                isRecording = false,
                recordingGroupId = null,
                currentUserUid = "owner",
                reduceMotion = true,
                onPageSelected = {},
                onPagerDragStarted = {},
                onTileBoundsChanged = { id, rect -> bounds[id] = rect },
                onTapPhoto = { taps += it.id },
                onPrimeVideo = {},
                onCancelPrime = {},
                onStartVideoRecording = {},
                onEndVideoRecording = {},
                onVerticalDragZoom = {},
                onCreateGroupClick = { error("A placeholder cannot open the group editor") },
                modifier = Modifier.width(320.dp).testTag("grid"),
            )
        }
        val grid = compose.onNodeWithTag("grid")
        val firstPage = compose.onNodeWithContentDescription("Page 1 of 1")
        compose.onNodeWithContentDescription("Loading groups").assertIsDisplayed()
        firstPage.assertIsDisplayed().assertIsNotEnabled()
        val loadingBounds = grid.fetchSemanticsNode().boundsInRoot
        val dotBounds = firstPage.fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { pages.value = listOf(groups) }
        compose.onNodeWithContentDescription("Loading groups").assertDoesNotExist()
        val frame = grid.fetchSemanticsNode().boundsInRoot
        assertEquals(loadingBounds, frame)
        assertEquals(dotBounds, firstPage.fetchSemanticsNode().boundsInRoot)
        val gap = with(compose.density) { 1.dp.roundToPx().toFloat() }
        val tiles = compose.runOnIdle { groups.map { bounds.getValue(it.id) } }
        assertEquals(frame.left, tiles.first().left, 0f)
        assertEquals(frame.right, tiles.last().right, 0f)
        assertEquals(frame.top + frame.width / 2, tiles.last().bottom, 0.5f)
        for (index in tiles.indices) {
            if (index % 4 != 0) assertEquals(gap, tiles[index].left - tiles[index - 1].right, 0f)
            if (index >= 4) assertEquals(gap, tiles[index].top - tiles[index - 4].bottom, 0f)
        }

        compose.runOnIdle { pages.value = listOf(groups.take(1)) }
        val pixels = grid.captureToImage().toPixelMap()
        val gapX = (tiles.first().right - frame.left).toInt()
        val gapY = (tiles.first().bottom - frame.top).toInt()
        assertEquals(Color.Black, pixels[gapX, gapY / 2])
        assertEquals(Color.Black, pixels[gapX / 2, gapY])
        assertEquals(Color(0xFF0E0E0E), pixels[pixels.width - 1, gapY / 2])
        grid.performTouchInput {
            click(Offset(gapX + gap / 2, gapY / 2f))
            click(Offset(gapX * 1.5f, gapY / 2f))
            click(Offset(gapX / 2f, gapY / 2f))
        }
        compose.runOnIdle {
            assertEquals(listOf("id0"), taps)
            pages.value = emptyList()
        }
        compose.onNodeWithContentDescription("Loading groups").assertIsDisplayed()
        compose.onNodeWithText("No groups yet").assertDoesNotExist()
        compose.onNodeWithText("Open Groups").assertDoesNotExist()
        grid.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf("id0"), taps)
            loading.value = false
        }
        compose.onNodeWithContentDescription("Loading groups").assertDoesNotExist()
        compose.onNodeWithText("Open Groups").assertIsDisplayed()
        assertEquals(loadingBounds, grid.fetchSemanticsNode().boundsInRoot)
        firstPage.assertIsDisplayed().assertIsNotEnabled()

        compose.runOnIdle {
            pages.value = listOf(groups, listOf(FlashGroup("id8", "Group 8", "owner", isOwned = true)))
        }
        compose.onNodeWithContentDescription("Page 1 of 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Page 2 of 2").assertIsDisplayed()
        assertEquals(loadingBounds, grid.fetchSemanticsNode().boundsInRoot)
    }
}
