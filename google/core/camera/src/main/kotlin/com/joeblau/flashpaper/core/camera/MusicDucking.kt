package com.joeblau.flashpaper.core.camera

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Same 50 ms windows and gain curve as MusicMixDucking on iOS. */
internal object MusicDucking {
    const val WINDOWS_PER_SECOND = 20
    const val MICROPHONE_GAIN = 0.95f
    const val IDLE = 0.40f
    const val DUCKED = 0.22f

    fun envelope(rms: List<Float>): FloatArray {
        if (rms.isEmpty()) return floatArrayOf(0.28f)
        val floor = rms.sorted()[rms.size / 4].coerceAtMost(0.04f)
        val threshold = maxOf(0.035f, floor * 2.2f)
        var hold = 0
        var gain = IDLE
        return FloatArray(rms.size) { i ->
            val loud = rms[i] >= threshold
            val target = if (loud || hold > 0) DUCKED else IDLE
            if (loud) hold = 4 else if (hold > 0) hold--
            val alpha = if (target < gain) 0.55f else 0.20f
            gain = if (i == 0) target else gain + (target - gain) * alpha
            gain
        }
    }

    // Pre-read only the short camera audio track. Media3 may request the two input
    // tracks in either order, so measuring during mixing can make the song react late.
    suspend fun analyze(movie: File): FloatArray {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(movie.absolutePath)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return floatArrayOf(1f)
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val windows = mutableListOf<Float>()
            var samplesPerWindow = 0
            var sum = 0.0
            var count = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = SystemClock.elapsedRealtime() + 5000
            while (SystemClock.elapsedRealtime() < deadline) {
                currentCoroutineContext().ensureActive()
                val input = if (inputDone) -1 else codec.dequeueInputBuffer(1_000)
                if (input >= 0) {
                    val size = extractor.readSampleData(requireNotNull(codec.getInputBuffer(input)), 0)
                    inputDone = size < 0
                    codec.queueInputBuffer(input, 0, size.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                        if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!inputDone) extractor.advance()
                }
                val output = codec.dequeueOutputBuffer(info, if (input >= 0) 0 else 5_000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val pcm = codec.outputFormat
                    require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                    samplesPerWindow = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE) / WINDOWS_PER_SECOND *
                        pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (output >= 0) {
                    if (info.size > 0) {
                        check(samplesPerWindow > 0)
                        val pcm = requireNotNull(codec.getOutputBuffer(output)).order(ByteOrder.nativeOrder())
                        while (pcm.remaining() >= 2) {
                            val sample = pcm.short / 32768.0
                            sum += sample * sample
                            if (++count == samplesPerWindow) {
                                windows.add(sqrt(sum / count).toFloat())
                                count = 0
                                sum = 0.0
                            }
                        }
                    }
                    codec.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        if (count > 0) windows.add(sqrt(sum / count).toFloat())
                        return envelope(windows)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // If level analysis is unavailable, keep voice and music at safe fixed gains.
        } finally {
            decoder?.release()
            extractor.release()
        }
        return envelope(emptyList())
    }
}

internal class SoundtrackProcessingTracker {
    private val processedMicros = AtomicLong()

    val hasProcessedAudio: Boolean
        get() = processedMicros.get() > 0L

    /** Song audio that has passed through the soundtrack processor. */
    val processedDurationMs: Long
        get() = processedMicros.get() / 1_000L

    fun recordFrames(count: Long, sampleRate: Int) {
        if (count > 0L && sampleRate > 0) {
            processedMicros.addAndGet(maxOf(1L, count * 1_000_000L / sampleRate))
        }
    }
}

/** Interpolate between gain points per frame, including across decoder buffer boundaries. */
@OptIn(UnstableApi::class)
internal class SoundtrackGain(
    private val gains: FloatArray,
    private val onFramesProcessed: (frames: Long, sampleRate: Int) -> Unit = { _, _ -> },
) : BaseAudioProcessor() {
    private var position = 0L

    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT && input.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(input)
        }
        return input
    }

    override fun onFlush() {
        position = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val format = inputAudioFormat
        var processedFrames = 0L
        while (inputBuffer.remaining() >= format.bytesPerFrame) {
            val tick = position++ * MusicDucking.WINDOWS_PER_SECOND
            processedFrames++
            val window = (tick / format.sampleRate).toInt()
            val gain = if (window >= gains.lastIndex) gains.last() else {
                val fraction = (tick % format.sampleRate).toFloat() / format.sampleRate
                gains[window] + (gains[window + 1] - gains[window]) * fraction
            }
            repeat(format.channelCount) {
                if (format.encoding == C.ENCODING_PCM_FLOAT) {
                    output.putFloat(inputBuffer.float * gain)
                } else {
                    output.putShort((inputBuffer.short * gain).toInt().toShort())
                }
            }
        }
        output.flip()
        onFramesProcessed(processedFrames, format.sampleRate)
    }
}
