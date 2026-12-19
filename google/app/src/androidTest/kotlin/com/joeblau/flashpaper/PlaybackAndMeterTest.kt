package com.joeblau.flashpaper

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.camera.RecordingMeterBar
import com.joeblau.flashpaper.feature.playback.PlaybackCardStack
import com.joeblau.flashpaper.feature.playback.PlaybackCardStackController
import com.joeblau.flashpaper.feature.playback.PlaybackMapControlState
import com.joeblau.flashpaper.feature.playback.PlaybackMapSurface
import com.joeblau.flashpaper.feature.playback.PlaybackScreen
import com.joeblau.flashpaper.feature.playback.PlaybackSource
import com.joeblau.flashpaper.feature.playback.PlaybackTimelineAlignment
import com.joeblau.flashpaper.feature.playback.PlaybackViewModel
import com.joeblau.flashpaper.feature.playback.rememberPlaybackCardStackController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64

class PlaybackAndMeterTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
    fun systemBackUsesPlaybackViewModelExitPath() {
        val viewModel = PlaybackViewModel(
            source = PlaybackSource.GALLERY,
            initialGalleryTaps = emptyList(),
        )
        var closeCount = 0
        compose.setContent {
            PlaybackScreen(
                viewModel = viewModel,
                onReturnToCamera = {},
                onCloseGallery = { closeCount++ },
            )
        }

        compose.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }

        compose.waitUntil(timeoutMillis = 5_000) { closeCount == 1 }
        assertTrue(viewModel.uiState.value.shouldExitSession)
    }

    @Test
    fun changingCardCancelsThePreviousFlightCallback() {
        compose.mainClock.autoAdvance = false
        val cardKey = mutableStateOf("first")
        val advances = mutableListOf<String>()
        lateinit var controller: PlaybackCardStackController
        compose.setContent {
            controller = rememberPlaybackCardStackController()
            PlaybackCardStack(
                cardKey = cardKey.value,
                hasPreview = true,
                onAdvance = { advances.add(cardKey.value) },
                controller = controller,
                previewContent = { Box(Modifier.fillMaxSize()) },
                frontContent = { Box(Modifier.fillMaxSize()) },
            )
        }

        compose.runOnIdle { controller.advance() }
        compose.mainClock.advanceTimeBy(50)
        compose.runOnIdle { cardKey.value = "second" }
        compose.mainClock.advanceTimeBy(1_000)

        compose.runOnIdle { assertEquals(emptyList<String>(), advances) }
    }

    @Test
    fun trackInspectionReadsIndependentOffsetsAndContainerDuration() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val source = File(instrumentation.targetContext.cacheDir, "timing-source.mp4")
        val shifted = File(instrumentation.targetContext.cacheDir, "timing-offsets.mp4")
        try {
            instrumentation.context.assets.open("lens-switch.mp4").use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            remuxWithTrackOffsets(source, shifted)

            val expectedVideoStart = firstSampleTimeUs(shifted, "video/")
            val expectedAudioStart = firstSampleTimeUs(shifted, "audio/")
            assertTrue(expectedVideoStart > expectedAudioStart)
            val timings = PlaybackTimelineAlignment.inspectTrackTimings(shifted)!!
            assertEquals(expectedVideoStart, timings.videoRange.startUs)
            assertEquals(expectedAudioStart, timings.audioRange!!.startUs)
            val retriever = MediaMetadataRetriever()
            val expectedContainerUs = try {
                retriever.setDataSource(shifted.path)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() * 1_000L
            } finally {
                retriever.release()
            }
            assertEquals(expectedContainerUs, timings.containerDurationUs)
        } finally {
            source.delete()
            shifted.delete()
        }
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

    private fun firstSampleTimeUs(file: File, mimePrefix: String): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            val trackIndex = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
            }
            extractor.selectTrack(trackIndex)
            extractor.sampleTime
        } finally {
            extractor.release()
        }
    }

    private fun remuxWithTrackOffsets(source: File, destination: File) {
        destination.delete()
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            extractor.setDataSource(source.path)
            val tracks = mutableMapOf<Int, Int>()
            val offsets = mutableMapOf<Int, Long>()
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                tracks[index] = muxer.addTrack(extractor.getTrackFormat(index))
                offsets[index] = when {
                    mime.startsWith("video/") -> 300_000L
                    mime.startsWith("audio/") -> 100_000L
                    else -> 0L
                }
                extractor.selectTrack(index)
            }
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (extractor.sampleTrackIndex >= 0) {
                val trackIndex = extractor.sampleTrackIndex
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                info.set(0, size, extractor.sampleTime + offsets.getValue(trackIndex), flags)
                muxer.writeSampleData(tracks.getValue(trackIndex), buffer, info)
                extractor.advance()
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            extractor.release()
        }
    }
}

