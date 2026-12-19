package com.joeblau.flashpaper

import android.graphics.Bitmap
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
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.feature.camera.CameraGroupPagerGrid
import com.joeblau.flashpaper.feature.camera.CaptureFlightEvent
import com.joeblau.flashpaper.feature.camera.CaptureFlightOverlay
import com.joeblau.flashpaper.feature.camera.FlightRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                onStartVideoRecording = { true },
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

    @Test
    fun rejectedSecondHoldCannotZoomOrBecomePhoto() {
        val groups = List(2) { FlashGroup("id$it", "Group $it", "owner", isOwned = true) }
        val bounds = mutableMapOf<String, FlightRect>()
        val recording = mutableStateOf(false)
        val recordingGroupId = mutableStateOf<String?>(null)
        val starts = mutableListOf<String>()
        val taps = mutableListOf<String>()
        val zooms = mutableListOf<Float>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CameraGroupPagerGrid(
                pages = listOf(groups),
                currentPage = 0,
                isRecording = recording.value,
                recordingGroupId = recordingGroupId.value,
                currentUserUid = "owner",
                reduceMotion = true,
                onPageSelected = {},
                onPagerDragStarted = {},
                onTileBoundsChanged = { id, rect -> bounds[id] = rect },
                onTapPhoto = { taps += it.id },
                onPrimeVideo = {},
                onCancelPrime = {},
                onStartVideoRecording = { group ->
                    if (starts.isEmpty()) {
                        starts += group.id
                        recording.value = true
                        recordingGroupId.value = group.id
                        true
                    } else {
                        false
                    }
                },
                onEndVideoRecording = {},
                onVerticalDragZoom = { zooms += it },
                onCreateGroupClick = {},
                modifier = Modifier.width(320.dp).testTag("grid"),
            )
        }
        val first = compose.runOnIdle { bounds.getValue("id0").let { Offset(it.centerX, it.centerY) } }
        val second = compose.runOnIdle { bounds.getValue("id1").let { Offset(it.centerX, it.centerY) } }
        compose.onNodeWithTag("grid").performTouchInput {
            down(0, first)
            down(1, second)
        }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithTag("grid").performTouchInput {
            moveBy(1, Offset(0f, -48f))
            up(0)
            up(1)
        }

        compose.runOnIdle {
            assertEquals(listOf("id0"), starts)
            assertTrue(zooms.isEmpty())
            assertTrue(taps.isEmpty())
        }
    }

    @Test
    fun consumedPagerGestureDoesNotStartDeferredRecording() {
        val groups = List(9) { FlashGroup("id$it", "Group $it", "owner", isOwned = true) }
        val bounds = mutableMapOf<String, FlightRect>()
        val starts = mutableListOf<String>()
        val taps = mutableListOf<String>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CameraGroupPagerGrid(
                pages = listOf(groups.take(8), groups.drop(8)),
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
                onStartVideoRecording = { starts += it.id; true },
                onEndVideoRecording = {},
                onVerticalDragZoom = {},
                onCreateGroupClick = {},
                modifier = Modifier.width(320.dp).testTag("grid"),
            )
        }
        val first = compose.runOnIdle { bounds.getValue("id0").let { Offset(it.centerX, it.centerY) } }
        compose.onNodeWithTag("grid").performTouchInput {
            down(0, first)
            moveBy(0, Offset(-120f, 0f))
        }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithTag("grid").performTouchInput { up(0) }

        compose.runOnIdle {
            assertTrue(starts.isEmpty())
            assertTrue(taps.isEmpty())
        }
    }

    @Test
    fun interruptedFlightRetainsBitmapsUntilTargetLossCompletesAndOverlayLeaves() {
        val thumbnail = Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888)
        val watermark = Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888)
        val event = CaptureFlightEvent(
            sendId = "flight",
            recipientGroupId = "group",
            thumbnailBitmap = thumbnail,
            watermarkBitmap = watermark,
            mediaType = CaptureMediaType.PHOTO,
        )
        val currentEvent = mutableStateOf<CaptureFlightEvent?>(event)
        val target = mutableStateOf<FlightRect?>(FlightRect(200f, 500f, 100f, 100f))
        val finished = mutableListOf<String>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CaptureFlightOverlay(
                event = currentEvent.value,
                previewRect = FlightRect(0f, 0f, 200f, 400f),
                targetRect = target.value,
                reduceMotion = false,
                onFlightFinished = { finished += it },
            )
        }

        compose.mainClock.advanceTimeBy(100)
        assertFalse(thumbnail.isRecycled)
        assertFalse(watermark.isRecycled)
        assertTrue(finished.isEmpty())
        compose.runOnIdle { target.value = null }
        compose.mainClock.advanceTimeBy(1)
        compose.waitForIdle()
        assertEquals(listOf("flight"), finished)
        compose.runOnIdle { currentEvent.value = null }
        compose.mainClock.advanceTimeBy(1)
        compose.waitForIdle()
        assertTrue(thumbnail.isRecycled)
        assertTrue(watermark.isRecycled)
    }
}
