package com.joeblau.flashpaper

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.camera.CameraFacing
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.camera.MediaOverlayCompositor
import com.joeblau.flashpaper.core.camera.VideoRecordingResult
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in with -e liveCamera true on a phone with both permissions already granted. */
@SdkSuppress(minSdkVersion = 30)
class CameraFlipAudioTest {
    @Test
    fun microphonePacketsSpanBothLensChanges() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveCamera") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            assumeTrue(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        }

        // CameraX needs a seekable file. Keep the clip entirely in memory and inspect only packet timestamps.
        fun memoryFile(): ParcelFileDescriptor {
            val memory = Os.memfd_create("camera-timing", 0)
            return try { ParcelFileDescriptor.dup(memory) } finally { Os.close(memory) }
        }
        memoryFile().use { clip ->
            var durationMs = 0L
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                lateinit var owner: ComponentActivity
                lateinit var preview: PreviewView
                scenario.onActivity {
                    owner = it
                    preview = PreviewView(it)
                    it.setContentView(preview)
                }
                val controller = FlashCameraController(context)
                val result = CompletableDeferred<Result<VideoRecordingResult>>()
                runBlocking {
                    withContext(Dispatchers.Main) {
                        try {
                            withTimeout(15_000) {
                                assertEquals(CameraFacing.BACK, controller.bind(owner, preview).getOrThrow())
                                while (preview.previewStreamState.value != PreviewView.StreamState.STREAMING) delay(50)
                                val file = File("/proc/self/fd/" + clip.fd)
                                assertTrue(controller.startRecording(file) { result.complete(it) })
                                delay(1000)
                                assertEquals(CameraFacing.FRONT, controller.toggleCamera())
                                delay(900)
                                assertEquals(CameraFacing.BACK, controller.toggleCamera())
                                delay(900)
                                controller.stopRecording()
                                val movie = result.await().getOrThrow()
                                assertEquals(1, movie.segments.size)
                                durationMs = movie.durationMs
                            }
                        } finally {
                            controller.release()
                        }
                    }
                }
            }
            memoryFile().use { adjusted ->
                val source = File("/proc/self/fd/" + clip.fd)
                val output = File("/proc/self/fd/" + adjusted.fd)
                val sent = runBlocking { MediaOverlayCompositor.compositeVideoFile(context, source, output).getOrThrow() }
                checkTiming(if (sent == source) clip else adjusted, durationMs)
            }
        }
    }

    private fun checkTiming(clip: ParcelFileDescriptor, durationMs: Long) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(clip.fileDescriptor)
            val track = (0 until extractor.trackCount).single {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            }
            extractor.selectTrack(track)
            val start = extractor.sampleTime
            var last = start
            var largest = 0L
            while (extractor.advance()) {
                val time = extractor.sampleTime
                largest = maxOf(largest, time - last)
                last = time
            }
            assertTrue("Duration $durationMs ms vs last audio packet $last us", durationMs * 1000 >= last - 50_000)
            val video = (0 until extractor.trackCount).single {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            }
            val videoEnd = extractor.getTrackFormat(video).getLong(MediaFormat.KEY_DURATION)
            val packetStats = "Picture ends at $videoEnd us, final audio packet at $last us, max interval $largest us"
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("stream", packetStats + "\n")
            })
            assertTrue("Video ends at $videoEnd us vs audio $last us", videoEnd >= last - 50_000)
            assertTrue("Audio duration ${last - start} us", last - start >= 2_400_000)
            assertTrue("Largest audio packet interval $largest us", largest in 1..45_000L)
        } finally {
            extractor.release()
        }
    }
}
