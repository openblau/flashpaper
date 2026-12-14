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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.camera.RecordingMeterBar
import com.joeblau.flashpaper.feature.playback.PlaybackMapControlState
import com.joeblau.flashpaper.feature.playback.PlaybackMapSurface
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class PlaybackAndMeterTest {
    @get:Rule val compose = createComposeRule()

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

