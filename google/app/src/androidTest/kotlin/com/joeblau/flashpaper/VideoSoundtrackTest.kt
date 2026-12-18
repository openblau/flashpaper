package com.joeblau.flashpaper

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.feature.camera.AndroidCaptureMediaProcessor
import com.joeblau.flashpaper.feature.messages.FlashMessagesFileProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class VideoSoundtrackTest {
    @Test
    fun exportedVideoContainsVoiceAndCuedAudioWithoutSpeakerBleed() = verifyMix(48_000, 1)

    @Test
    fun stereoMusicMixesWithMonoVoiceAtADifferentSampleRate() = verifyMix(44_100, 2)

    private fun verifyMix(rate: Int, channels: Int) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "FlashpaperDrafts/soundtrack-test").apply { mkdirs() }
        try {
            // One second of black video with a synthetic 600 Hz microphone signal.
            val camera = File(directory, "camera.mp4")
            instrumentation.context.assets.open("microphone-600hz.mp4").use { camera.writeBytes(it.readBytes()) }
            val file = File(directory, "audio.wav")
            writeSong(file, rate, channels)
            val uri = FlashMessagesFileProvider.getUriForDraftFile(context, file)
            val selected = VideoSoundtrack.open(context, uri).copy(startMs = 1000)
            val output = withTimeout(30_000) {
                AndroidCaptureMediaProcessor(context).prepareVideoForSend(
                    rawVideoFile = camera, outputFile = File(directory, "mixed.mp4"),
                    editState = CameraEditState(), hasWatermark = false,
                    previewWidthPx = 180, previewHeightPx = 320, previewWidthDp = 180f,
                    metadata = PlaybackMetadata(), musicTrack = null, soundtrack = selected,
                ).getOrThrow()
            }
            MediaMetadataRetriever().use {
                it.setDataSource(output.path)
                val length = it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                assertTrue("Music changed video duration to $length ms", length in 950..1100)
            }
            val samples = decode(output)
            for (frequency in listOf(600, 1200)) {
                val step = 2 * PI * frequency / 48_000
                var x = 0.0
                var y = 0.0
                samples.forEachIndexed { i, value ->
                    x += value * cos(step * i)
                    y += value * sin(step * i)
                }
                val amplitude = 2 * hypot(x, y) / samples.size
                assertTrue("Missing $frequency Hz in export (level $amplitude)", amplitude > 650)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    // The first second is silent, so a mix that ignores the cue will fail.
    private fun writeSong(file: File, rate: Int, channels: Int) {
        val bytes = 3 * rate * 2 * channels
        val wave = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
            .putShort((2 * channels).toShort()).putShort(16).put("data".toByteArray()).putInt(bytes)
        repeat(rate * 3) { i ->
            val sample = if (i < rate) 0 else (8000 * sin(i * 2 * PI * 1200 / rate)).toInt()
            repeat(channels) { wave.putShort(sample.toShort()) }
        }
        file.writeBytes(wave.array())
    }

    private fun decode(file: File): List<Short> {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val index = (0 until extractor.trackCount).single {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            }
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val samples = mutableListOf<Short>()
            var eof = false
            repeat(500) {
                val input = if (eof) -1 else codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val count = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    eof = count < 0
                    codec.queueInputBuffer(input, 0, count.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                        if (eof) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!eof) extractor.advance()
                }
                val output = codec.dequeueOutputBuffer(info, 10_000)
                if (output >= 0) {
                    val pcm = codec.getOutputBuffer(output)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                    while (pcm.hasRemaining()) samples += pcm.get()
                    codec.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return samples
                }
            }
            error("Audio decoder timed out")
        } finally {
            decoder?.release()
            extractor.release()
        }
    }
}
