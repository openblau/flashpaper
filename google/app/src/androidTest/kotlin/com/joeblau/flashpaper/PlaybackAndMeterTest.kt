package com.joeblau.flashpaper

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.joeblau.flashpaper.core.camera.RecordingMeterBar
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.feature.playback.PlaybackMapControlState
import com.joeblau.flashpaper.feature.playback.PlaybackMapSurface
import com.joeblau.flashpaper.feature.playback.PlaybackScreen
import com.joeblau.flashpaper.feature.playback.PlaybackViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

class PlaybackAndMeterTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun nextButtonAdvancesTheInboxAndExitsAtTheEnd() {
        val consumed = mutableListOf<String>()
        val inbox = object : MessageRepository {
            override val inboxTaps = MutableStateFlow(listOf("second", "first").map {
                InboxTap(it, "/test/$it.jpg", CaptureMediaType.PHOTO)
            })
            override val isUploading = MutableStateFlow(false)
            override val isSyncing = MutableStateFlow(false)
            override suspend fun syncInbox() = Result.success(inboxTaps.value)
            override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup,
                                           metadata: PlaybackMetadata): Result<Unit> = error("Unexpected send")
            override suspend fun flushUndownloadedMessages(manual: Boolean) = Result.success(0)
            override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
                consumed.add(tapId)
                inboxTaps.value = inboxTaps.value.filterNot { it.id == tapId }
                return Result.success(Unit)
            }
        }
        val model = PlaybackViewModel(messageRepository = inbox, fileExistsChecker = { true }, metadataReader = { _, _ -> null })
        var exited = false
        try {
            compose.setContent {
                PlaybackScreen(viewModel = model, onReturnToCamera = { exited = true }, isOnline = false)
            }
            compose.waitUntil(5_000) { model.uiState.value.activeCard?.id == "first" }
            val next = compose.onNodeWithContentDescription("Next tap")
            val back = compose.onNodeWithContentDescription("Back to camera").fetchSemanticsNode().boundsInRoot
            val frame = next.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(frame.left > back.right && frame.center.y == back.center.y)
            next.performClick()
            compose.waitUntil(5_000) { model.uiState.value.activeCard?.id == "second" }
            compose.runOnIdle {
                assertEquals(listOf("first"), consumed)
                assertTrue(!exited)
            }
            next.performClick()
            compose.waitUntil(5_000) { model.uiState.value.shouldExitSession }
            compose.runOnIdle {
                assertTrue(exited)
                assertEquals(listOf("first", "second"), consumed)
            }
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun offlinePinShowsEmbeddedPortraitAndDropsItOnCardChange() {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.GREEN)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
        val avatar = mutableStateOf<String?>(Base64.getEncoder().encodeToString(output.toByteArray()))
        compose.setContent {
            PlaybackMapSurface(
                senderLatitude = 37.1, senderLongitude = -122.2, senderName = "Sample",
                senderAvatarUrl = null, senderAvatarData = avatar.value,
                viewerLatitude = null, viewerLongitude = null, controlState = PlaybackMapControlState(),
                isOnline = false, showControls = false, onToggleSatellite = {}, onToggle3d = {},
                onUpdateTilt = {}, onToggleFraming = {}, onZoomIn = {}, onZoomOut = {},
                onCameraObserved = { _, _ -> }, modifier = Modifier.size(280.dp),
            )
        }
        fun isGreen(): Boolean {
            val pixels = compose.onNodeWithContentDescription("Sample").captureToImage().toPixelMap()
            val center = pixels[pixels.width / 2, pixels.height / 2]
            return center.green > 0.8f && center.red < 0.15f && center.blue < 0.15f
        }
        compose.waitUntil(timeoutMillis = 5_000) { isGreen() }
        compose.runOnIdle { avatar.value = null }
        compose.waitUntil(timeoutMillis = 5_000) { !isGreen() }
    }

    @Test
    fun meterMovesWithDisplayFramesWithoutCameraStatusEvents() {
        compose.mainClock.autoAdvance = false
        val started = SystemClock.elapsedRealtime()
        compose.setContent {
            RecordingMeterBar(
                isRecording = true, startedAtMs = started, includeStatusBarInset = false, reduceMotion = true,
                modifier = Modifier.width(300.dp).background(Color.Black).testTag("meter"),
            )
        }
        fun filled(): Float {
            val pixels = compose.onNodeWithTag("meter").captureToImage().toPixelMap()
            return (0 until pixels.width).count { pixels[it, pixels.height / 2].red > 0.35f }.toFloat() / pixels.width
        }
        compose.mainClock.advanceTimeBy(80)
        val initial = filled()
        compose.mainClock.advanceTimeBy(1_000)
        val afterOneSecond = filled()
        assertTrue(afterOneSecond - initial in 0.09f..0.11f)
    }
}

