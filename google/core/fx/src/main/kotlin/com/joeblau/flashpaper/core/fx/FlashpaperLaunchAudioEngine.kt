package com.joeblau.flashpaper.core.fx

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Right-handed 3D point in meters relative to the listener's starting head pose:
 * `-z` is in front, `+x` is right, `+y` is up. Matches `AVAudio3DPoint` in `FlashpaperLaunchAudio.swift`.
 */
data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float,
)

/**
 * Exact 9 bundled mono burn audio stems (`assets/audio/<stemName>.wav`, `44100 Hz`, `16-bit PCM`,
 * `1.134989s` / `50,053` frames) and their 3D spatial trajectories matching `FlashpaperSpatialBurn.Source`.
 */
enum class SpatialBurnSource(val stemName: String) {
    STRIKE("Strike"),
    FUSE("Fuse"),
    FLAME("Flame"),
    FLAME_LEFT("FlameLeft"),
    FLAME_RIGHT("FlameRight"),
    SPARKS_LEFT("SparksLeft"),
    SPARKS_RIGHT("SparksRight"),
    EMBERS_LEFT("EmbersLeft"),
    EMBERS_RIGHT("EmbersRight"),
    ;

    val assetPath: String
        get() = "audio/$stemName.wav"

    /** True when this stem has a time-invariant 3D position (computed once instead of per block). */
    val isStaticPosition: Boolean
        get() = when (this) {
            STRIKE, FLAME, FLAME_LEFT, FLAME_RIGHT -> true
            FUSE, SPARKS_LEFT, SPARKS_RIGHT, EMBERS_LEFT, EMBERS_RIGHT -> false
        }

    /**
     * Exact 3D source position at audio-clock time `timeSec` (meters, `-z` = front).
     * Mirrors `FlashpaperSpatialBurn.Source.position(at:)` line-for-line.
     */
    fun positionAt(timeSec: Float): Vec3 = when (this) {
        STRIKE -> Vec3(0f, -0.16f, -0.85f)
        FUSE -> {
            val angle = ((timeSec - 0.13f) / 0.77f).coerceIn(0f, 1f) * 2.35f
            Vec3(
                x = 0.12f * sin(2f * angle),
                y = sin(angle),
                z = -cos(angle),
            )
        }
        FLAME -> Vec3(0f, -0.30f, -0.94f)
        FLAME_LEFT -> Vec3(-1.0f, 0f, -0.22f)
        FLAME_RIGHT -> Vec3(1.0f, 0f, -0.22f)
        SPARKS_LEFT, SPARKS_RIGHT -> {
            val isLeft = this == SPARKS_LEFT
            val start = if (isLeft) 0.14f else 0.24f
            val pass = ((timeSec - start) / 0.54f).coerceIn(0f, 1f)
            Vec3(
                x = if (isLeft) -0.82f else 0.82f,
                y = 0.38f * sin(PI.toFloat() * pass),
                z = 1.8f * pass - 0.92f,
            )
        }
        EMBERS_LEFT, EMBERS_RIGHT -> {
            val drift = max(0f, timeSec - 0.43f)
            Vec3(
                x = if (this == EMBERS_LEFT) -0.76f else 0.76f,
                y = 0.48f + drift,
                z = 0.8f + 1.6f * drift,
            )
        }
    }
}

/**
 * Decoded RIFF/WAVE PCM16 buffer.
 *
 * @property samples Normalized float PCM samples in `[-1.0, 1.0]`. Interleaved `[L, R, L, R, ...]`
 *   when [channels] == 2.
 */
data class WavData(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val samples: FloatArray,
) {
    val frameCount: Int
        get() = if (channels > 0) samples.size / channels else 0

    val durationSec: Float
        get() = if (sampleRate > 0) frameCount.toFloat() / sampleRate.toFloat() else 0f

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WavData) return false
        return sampleRate == other.sampleRate &&
            channels == other.channels &&
            bitsPerSample == other.bitsPerSample &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = sampleRate
        result = 31 * result + channels
        result = 31 * result + bitsPerSample
        result = 31 * result + samples.contentHashCode()
        return result
    }
}

/**
 * Result of projecting a 3D sound point into binaural stereo parameters.
 *
 * @property itdSamples Signed interaural time difference in samples (`> 0` means source is to the
 *   right so the left ear receives a micro-delay; `< 0` means source is to the left so the right
 *   ear receives a micro-delay).
 * @property rearFactor Normalized rear-hemisphere presence in `[0, 1]` (`0` in front, `1` directly behind).
 */
data class SpatialProjection(
    val distance: Float,
    val attenuation: Float,
    val pan: Float,
    val leftGain: Float,
    val rightGain: Float,
    val itdSamples: Int,
    val rearFactor: Float,
)

/**
 * Descriptor for mixing a mono stem into a stereo PCM16 output buffer with exact start delay,
 * gain, equal-power stereo panning, and optional per-frame gain envelope / pan curve.
 */
data class StemMixSpec(
    val samples: FloatArray,
    val delayFrames: Int = 0,
    val gain: Float = 1.0f,
    val pan: Float = 0.0f,
    val gainEnvelope: ((frameIndex: Int, totalFrames: Int) -> Float)? = null,
    val panCurve: ((frameIndex: Int, sampleRate: Int) -> Float)? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StemMixSpec) return false
        return samples.contentEquals(other.samples) &&
            delayFrames == other.delayFrames &&
            gain == other.gain &&
            pan == other.pan &&
            gainEnvelope == other.gainEnvelope &&
            panCurve == other.panCurve
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + delayFrames
        result = 31 * result + gain.hashCode()
        result = 31 * result + pan.hashCode()
        result = 31 * result + (gainEnvelope?.hashCode() ?: 0)
        result = 31 * result + (panCurve?.hashCode() ?: 0)
        return result
    }
}

/**
 * Pure Kotlin RIFF/WAVE PCM16 parser, 3D binaural spatial projector, and multi-stem stereo mixer.
 * Runs identically offline on the JVM (for unit tests) and on Android (`Dispatchers.IO`).
 */
object WavPcmMixer {
    const val SAMPLE_RATE: Int = 44_100
    const val MAX_STEM_FRAMES: Int = 2 * SAMPLE_RATE // 88,200 frames (< 2s)
    const val REFERENCE_DISTANCE: Float = 1.0f
    const val ROLLOFF_FACTOR: Float = 0.7f
    const val REVERB_BLEND: Float = 0.06f
    const val SHARED_START_OFFSET_SEC: Float = 0.008f
    const val FALLBACK_STEREO_ASSET_PATH: String = "audio/FlashBurn.wav"

    private const val MAX_ITD_SECONDS: Float = 0.00065f
    private const val PCM16_DIVISOR: Float = 32_768f
    private const val PCM16_MAX_SCALE: Float = 32_767f

    fun isSupportedSampleRate(sampleRate: Int): Boolean = sampleRate in 8_000..192_000

    fun isValidCachedStereoLayout(sampleRate: Int, sampleCount: Int): Boolean =
        isSupportedSampleRate(sampleRate) &&
            sampleCount > 0 &&
            sampleCount % 2 == 0 &&
            sampleCount <= MAX_STEM_FRAMES * 4

    fun playbackMarkerFrame(sampleCount: Int): Int =
        if (sampleCount > 0 && sampleCount % 2 == 0) sampleCount / 2 else 0

    /**
     * Parses a RIFF/WAVE PCM16 byte array cleanly by walking sub-chunks (`fmt `, `data`, skipping
     * optional `LIST`/`JUNK`/`fact`/`bext` metadata chunks).
     *
     * @throws IllegalArgumentException if the header is invalid or the encoding is not 16-bit PCM.
     */
    fun parseWav(bytes: ByteArray): WavData {
        require(bytes.size >= 44) { "WAV buffer too small (${bytes.size} bytes)" }
        require(
            bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte(),
        ) { "Missing RIFF header" }
        require(
            bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() &&
                bytes[11] == 'E'.code.toByte(),
        ) { "Missing WAVE format identifier" }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataSize = -1

        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buffer.getInt(offset + 4)
            require(chunkSize >= 0) { "Negative WAV chunk size for '$chunkId'" }
            val chunkDataStart = offset + 8
            val chunkEnd = chunkDataStart.toLong() + chunkSize.toLong()
            require(chunkEnd <= bytes.size.toLong()) {
                "Truncated WAV chunk '$chunkId' (declared $chunkSize bytes)"
            }
            val next = chunkEnd + (chunkSize and 1).toLong()
            require(next <= bytes.size.toLong()) { "Missing WAV padding after '$chunkId'" }

            when (chunkId) {
                "fmt " -> {
                    require(chunkSize >= 16) { "Truncated fmt chunk ($chunkSize bytes)" }
                    audioFormat = buffer.getShort(chunkDataStart).toInt() and 0xFFFF
                    channels = buffer.getShort(chunkDataStart + 2).toInt() and 0xFFFF
                    sampleRate = buffer.getInt(chunkDataStart + 4)
                    bitsPerSample = buffer.getShort(chunkDataStart + 14).toInt() and 0xFFFF
                }
                "data" -> {
                    dataOffset = chunkDataStart
                    dataSize = chunkSize
                    break
                }
            }

            // RIFF chunks are word-aligned (padded by 1 byte if chunkSize is odd).
            offset = next.toInt()
        }

        require(audioFormat == 1) { "Unsupported WAV audio format $audioFormat (expected PCM = 1)" }
        require(bitsPerSample == 16) { "Unsupported WAV bit depth $bitsPerSample (expected 16)" }
        require(channels == 1 || channels == 2) { "Unsupported WAV channel count $channels (expected 1 or 2)" }
        require(sampleRate > 0) { "Invalid WAV sample rate $sampleRate" }
        require(dataOffset >= 0 && dataSize >= 2 * channels) { "Missing or empty WAV data chunk" }
        require(dataSize % (2 * channels) == 0) { "WAV data does not contain complete PCM frames" }

        val sampleCount = dataSize / 2
        val samples = FloatArray(sampleCount)
        var bytePos = dataOffset
        for (i in 0 until sampleCount) {
            val pcm = buffer.getShort(bytePos)
            samples[i] = (pcm.toFloat() / PCM16_DIVISOR).coerceIn(-1f, 1f)
            bytePos += 2
        }

        return WavData(
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            samples = samples,
        )
    }

    /**
     * Encodes interleaved 16-bit PCM samples into a valid standard 44-byte RIFF/WAVE file.
     */
    fun encodeWavPcm16(
        interleavedSamples: ShortArray,
        sampleRate: Int = SAMPLE_RATE,
        channels: Int = 2,
    ): ByteArray {
        require(channels == 1 || channels == 2) { "Channels must be 1 or 2" }
        require(isSupportedSampleRate(sampleRate)) { "Unsupported sample rate $sampleRate" }
        require(interleavedSamples.size % channels == 0) { "Samples must contain complete PCM frames" }
        val dataSize = interleavedSamples.size * 2
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(36 + dataSize)
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(16) // 16 bits per sample
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataSize)
        }
        out.write(header.array())

        val body = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (s in interleavedSamples) {
            body.putShort(s)
        }
        out.write(body.array())
        return out.toByteArray()
    }

    /**
     * Validates Apple's stem load invariants (`channelCount == 1`, `sampleRate == 44100`,
     * `0 < frameCount < 2 * 44100`).
     */
    fun validateMonoStem(wav: WavData): Boolean =
        wav.channels == 1 &&
            wav.sampleRate == SAMPLE_RATE &&
            wav.bitsPerSample == 16 &&
            wav.samples.isNotEmpty() &&
            wav.frameCount > 0 &&
            wav.frameCount < MAX_STEM_FRAMES

    fun validatePlaybackWav(wav: WavData): Boolean =
        (wav.channels == 1 || wav.channels == 2) &&
            isSupportedSampleRate(wav.sampleRate) &&
            wav.bitsPerSample == 16 &&
            wav.samples.isNotEmpty() &&
            wav.samples.size % wav.channels == 0 &&
            wav.frameCount < MAX_STEM_FRAMES

    /**
     * Constant-power stereo panning law (`pan in [-1, 1]`, `L^2 + R^2 = 1`).
     */
    fun equalPowerGains(pan: Float): Pair<Float, Float> {
        val clamped = pan.coerceIn(-1f, 1f)
        val theta = (clamped + 1f) * (PI / 4.0)
        return cos(theta).toFloat() to sin(theta).toFloat()
    }

    /**
     * Projects a 3D source position into distance attenuation (`referenceDistance = 1.0m`,
     * `rolloffFactor = 0.7`), equal-power azimuth panning, binaural ITD sample offset, and rear
     * hemisphere presence.
     */
    fun spatialize3DPoint(
        position: Vec3,
        referenceDistance: Float = REFERENCE_DISTANCE,
        rolloffFactor: Float = ROLLOFF_FACTOR,
        sampleRate: Int = SAMPLE_RATE,
    ): SpatialProjection {
        require(isSupportedSampleRate(sampleRate)) { "Unsupported sample rate $sampleRate" }
        require(referenceDistance > 0f) { "Reference distance must be positive" }
        require(rolloffFactor >= 0f) { "Rolloff factor must be non-negative" }
        val dist = sqrt(position.x * position.x + position.y * position.y + position.z * position.z)
        val safeDist = max(dist, 1e-4f)
        val clampedDist = max(safeDist, referenceDistance)
        val attenuation = referenceDistance /
            (referenceDistance + rolloffFactor * (clampedDist - referenceDistance))

        val horiz = sqrt(position.x * position.x + position.z * position.z)
        val elevationWeight = (horiz / safeDist).coerceIn(0f, 1f)
        val azimuthSin = if (horiz > 1e-4f) (position.x / horiz).coerceIn(-1f, 1f) else 0f
        val pan = (azimuthSin * elevationWeight).coerceIn(-1f, 1f)
        val theta = (pan + 1f) * (PI / 4.0)
        val leftGain = cos(theta).toFloat()
        val rightGain = sin(theta).toFloat()
        val itdSamples = (MAX_ITD_SECONDS * pan * sampleRate).roundToInt()
        val rearFactor = (position.z / safeDist).coerceIn(0f, 1f)

        return SpatialProjection(
            distance = dist,
            attenuation = attenuation.coerceIn(0f, 1f),
            pan = pan,
            leftGain = leftGain,
            rightGain = rightGain,
            itdSamples = itdSamples,
            rearFactor = rearFactor,
        )
    }

    /**
     * Converts normalized stereo float channels or interleaved stereo floats to clamped PCM16 shorts.
     */
    fun floatToPcm16(sample: Float, softClip: Boolean = false): Short {
        val limited = if (softClip) {
            tanh(sample.toDouble()).toFloat()
        } else {
            sample.coerceIn(-1f, 1f)
        }
        return (limited * PCM16_MAX_SCALE).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
    }

    /**
     * Converts an already-interleaved stereo [WavData] (such as fallback `FlashBurn.wav`) to PCM16
     * shorts with optional master gain.
     */
    fun stereoWavToPcm16(wav: WavData, masterGain: Float = 1.0f): ShortArray {
        require(validatePlaybackWav(wav)) { "Invalid PCM16 mono/stereo playback buffer" }
        if (wav.channels == 2) {
            return ShortArray(wav.samples.size) { i ->
                floatToPcm16(wav.samples[i] * masterGain, softClip = false)
            }
        }
        val out = ShortArray(wav.frameCount * 2)
        for (i in 0 until wav.frameCount) {
            val s = floatToPcm16(wav.samples[i] * masterGain * 0.70710677f, softClip = false)
            out[i * 2] = s
            out[i * 2 + 1] = s
        }
        return out
    }

    /**
     * General-purpose deterministic multi-stem mono-to-stereo PCM16 mixer supporting exact per-stem
     * start delays (`delayFrames`), gain, static or animated equal-power stereo panning, gain
     * envelopes, master gain, and clean clamping / soft clipping.
     */
    fun mixStemsToStereoPcm16(
        stems: List<StemMixSpec>,
        outputFrames: Int,
        sampleRate: Int = SAMPLE_RATE,
        masterGain: Float = 1.0f,
        softClip: Boolean = false,
    ): ShortArray {
        require(isSupportedSampleRate(sampleRate)) { "Unsupported sample rate $sampleRate" }
        if (outputFrames <= 0) return ShortArray(0)
        val left = FloatArray(outputFrames)
        val right = FloatArray(outputFrames)

        for (stem in stems) {
            if (stem.samples.isEmpty() || stem.gain == 0f) continue
            val delay = stem.delayFrames.coerceAtLeast(0)
            if (delay >= outputFrames) continue
            val totalStemFrames = stem.samples.size
            val endFrame = min(outputFrames, delay + totalStemFrames)
            val panCurve = stem.panCurve
            val (staticL, staticR) = equalPowerGains(stem.pan)

            for (outFrame in delay until endFrame) {
                val srcFrame = outFrame - delay
                val env = stem.gainEnvelope?.invoke(srcFrame, totalStemFrames) ?: 1f
                val sample = stem.samples[srcFrame] * stem.gain * env
                if (panCurve == null) {
                    left[outFrame] += sample * staticL
                    right[outFrame] += sample * staticR
                } else {
                    val pan = panCurve.invoke(outFrame, sampleRate).coerceIn(-1f, 1f)
                    val theta = (pan + 1f) * (PI / 4.0)
                    left[outFrame] += sample * cos(theta).toFloat()
                    right[outFrame] += sample * sin(theta).toFloat()
                }
            }
        }

        val interleaved = ShortArray(outputFrames * 2)
        for (i in 0 until outputFrames) {
            interleaved[i * 2] = floatToPcm16(left[i] * masterGain, softClip = softClip)
            interleaved[i * 2 + 1] = floatToPcm16(right[i] * masterGain, softClip = softClip)
        }
        return interleaved
    }

    /**
     * Reusable zero-allocation scratch state for 3D spatial projection inside [mixSpatialBurnStems].
     */
    private class MutableSpatialParams {
        var x: Float = 0f
        var y: Float = 0f
        var z: Float = 0f
        var gainL: Float = 0f
        var gainR: Float = 0f
        var leftDelay: Int = 0
        var rightDelay: Int = 0
        var shadowMix: Float = 0f

        fun update(
            source: SpatialBurnSource,
            timeSec: Float,
            referenceDistance: Float,
            rolloffFactor: Float,
            sampleRate: Int,
        ) {
            when (source) {
                SpatialBurnSource.STRIKE -> {
                    x = 0f
                    y = -0.16f
                    z = -0.85f
                }
                SpatialBurnSource.FUSE -> {
                    val angle = ((timeSec - 0.13f) / 0.77f).coerceIn(0f, 1f) * 2.35f
                    x = 0.12f * sin(2f * angle)
                    y = sin(angle)
                    z = -cos(angle)
                }
                SpatialBurnSource.FLAME -> {
                    x = 0f
                    y = -0.30f
                    z = -0.94f
                }
                SpatialBurnSource.FLAME_LEFT -> {
                    x = -1.0f
                    y = 0f
                    z = -0.22f
                }
                SpatialBurnSource.FLAME_RIGHT -> {
                    x = 1.0f
                    y = 0f
                    z = -0.22f
                }
                SpatialBurnSource.SPARKS_LEFT, SpatialBurnSource.SPARKS_RIGHT -> {
                    val isLeft = source == SpatialBurnSource.SPARKS_LEFT
                    val start = if (isLeft) 0.14f else 0.24f
                    val pass = ((timeSec - start) / 0.54f).coerceIn(0f, 1f)
                    x = if (isLeft) -0.82f else 0.82f
                    y = 0.38f * sin(PI.toFloat() * pass)
                    z = 1.8f * pass - 0.92f
                }
                SpatialBurnSource.EMBERS_LEFT, SpatialBurnSource.EMBERS_RIGHT -> {
                    val drift = max(0f, timeSec - 0.43f)
                    x = if (source == SpatialBurnSource.EMBERS_LEFT) -0.76f else 0.76f
                    y = 0.48f + drift
                    z = 0.8f + 1.6f * drift
                }
            }

            val dist = sqrt(x * x + y * y + z * z)
            val safeDist = max(dist, 1e-4f)
            val clampedDist = max(safeDist, referenceDistance)
            val attenuation = (
                referenceDistance /
                    (referenceDistance + rolloffFactor * (clampedDist - referenceDistance))
                ).coerceIn(0f, 1f)

            val horiz = sqrt(x * x + z * z)
            val elevationWeight = (horiz / safeDist).coerceIn(0f, 1f)
            val azimuthSin = if (horiz > 1e-4f) (x / horiz).coerceIn(-1f, 1f) else 0f
            val pan = (azimuthSin * elevationWeight).coerceIn(-1f, 1f)
            val theta = (pan + 1f) * (PI / 4.0)
            val leftGain = cos(theta).toFloat()
            val rightGain = sin(theta).toFloat()
            val itdSamples = (MAX_ITD_SECONDS * pan * sampleRate).roundToInt()
            val rearFactor = (z / safeDist).coerceIn(0f, 1f)

            gainL = attenuation * leftGain
            gainR = attenuation * rightGain
            leftDelay = max(0, itdSamples)
            rightDelay = max(0, -itdSamples)
            shadowMix = rearFactor * 0.25f
        }
    }

    /**
     * Software 3D binaural spatializer & sample-aligned 9-stem burn mixer matching
     * `FlashpaperSpatialBurn` (`FlashpaperLaunchAudio.swift`):
     * - Starts every mono stem at frame `0` (each stem carries its own leading silence).
     * - Caches static stem positions once per stem (skipping 783× per-block re-projections) and
     *   eliminates per-block `Vec3` / `SpatialProjection` / `Pair` allocations.
     * - Applies inverse-distance attenuation (`ref = 1.0m`, `rolloff = 0.7`), equal-power azimuth
     *   panning, binaural ITD micro-delay, gentle rear-hemisphere head-shadow warmth, and `6%`
     *   small-room early reflection blend (`REVERB_BLEND = 0.06`).
     */
    fun mixSpatialBurnStems(
        stems: Map<SpatialBurnSource, FloatArray>,
        sampleRate: Int = SAMPLE_RATE,
        fadeOutStartSec: Float? = null,
        fadeOutDurationSec: Float = BurnChoreography.LAUNCH_AUDIO_FADE_WINDOW_SEC,
        masterGain: Float = 1.0f,
        includeSmallRoomReverb: Boolean = true,
    ): ShortArray {
        require(isSupportedSampleRate(sampleRate)) { "Unsupported sample rate $sampleRate" }
        val maxStemFrames = stems.values.maxOfOrNull { it.size } ?: 0
        if (maxStemFrames <= 0) return ShortArray(0)

        // Small-room early reflections tail adds ~35ms when enabled; keep total well under 1.26s.
        val reverbTailFrames = if (includeSmallRoomReverb) (sampleRate * 0.035f).roundToInt() else 0
        val totalFrames = maxStemFrames + reverbTailFrames
        val dryLeft = FloatArray(totalFrames)
        val dryRight = FloatArray(totalFrames)
        val controlBlockSize = 64
        val invSampleRate = 1f / sampleRate.toFloat()
        val params = MutableSpatialParams()

        for ((source, samples) in stems) {
            val sampleCount = samples.size
            if (sampleCount == 0) continue

            if (source.isStaticPosition) {
                params.update(
                    source = source,
                    timeSec = 0f,
                    referenceDistance = REFERENCE_DISTANCE,
                    rolloffFactor = ROLLOFF_FACTOR,
                    sampleRate = sampleRate,
                )
                val gainL = params.gainL
                val gainR = params.gainR
                val leftDelay = params.leftDelay
                val rightDelay = params.rightDelay
                val shadowMix = params.shadowMix
                if (shadowMix == 0f) {
                    val limitL = min(sampleCount, totalFrames - leftDelay).coerceAtLeast(0)
                    val limitR = min(sampleCount, totalFrames - rightDelay).coerceAtLeast(0)
                    val commonLimit = min(limitL, limitR)
                    for (i in 0 until commonLimit) {
                        val raw = samples[i]
                        dryLeft[i + leftDelay] += raw * gainL
                        dryRight[i + rightDelay] += raw * gainR
                    }
                    for (i in commonLimit until limitL) {
                        dryLeft[i + leftDelay] += samples[i] * gainL
                    }
                    for (i in commonLimit until limitR) {
                        dryRight[i + rightDelay] += samples[i] * gainR
                    }
                } else {
                    var prevLpf = 0f
                    for (i in 0 until sampleCount) {
                        val raw = samples[i]
                        prevLpf += 0.28f * (raw - prevLpf)
                        val shaped = raw + shadowMix * (prevLpf - raw)
                        val idxL = i + leftDelay
                        if (idxL < totalFrames) dryLeft[idxL] += shaped * gainL
                        val idxR = i + rightDelay
                        if (idxR < totalFrames) dryRight[idxR] += shaped * gainR
                    }
                }
                continue
            }

            var prevLpf = 0f
            var blockStart = 0
            while (blockStart < sampleCount) {
                val blockEnd = min(blockStart + controlBlockSize, sampleCount)
                val midTimeSec = (blockStart + (blockEnd - blockStart) * 0.5f) * invSampleRate
                params.update(
                    source = source,
                    timeSec = midTimeSec,
                    referenceDistance = REFERENCE_DISTANCE,
                    rolloffFactor = ROLLOFF_FACTOR,
                    sampleRate = sampleRate,
                )
                val gainL = params.gainL
                val gainR = params.gainR
                val leftDelay = params.leftDelay
                val rightDelay = params.rightDelay
                // Gentle 1-pole pinna head-shadow darkening for sources behind the listener.
                val shadowMix = params.shadowMix

                for (i in blockStart until blockEnd) {
                    val raw = samples[i]
                    prevLpf += 0.28f * (raw - prevLpf)
                    val shaped = raw + shadowMix * (prevLpf - raw)

                    val idxL = i + leftDelay
                    if (idxL < totalFrames) {
                        dryLeft[idxL] += shaped * gainL
                    }
                    val idxR = i + rightDelay
                    if (idxR < totalFrames) {
                        dryRight[idxR] += shaped * gainR
                    }
                }
                blockStart = blockEnd
            }
        }

        val finalLeft: FloatArray
        val finalRight: FloatArray
        if (includeSmallRoomReverb) {
            finalLeft = FloatArray(totalFrames)
            finalRight = FloatArray(totalFrames)
            // 4-tap cross-coupled small-room early reflections (11ms, 17ms, 23ms, 31ms) at 6% wet.
            val tap1 = (sampleRate * 0.011f).roundToInt()
            val tap2 = (sampleRate * 0.017f).roundToInt()
            val tap3 = (sampleRate * 0.023f).roundToInt()
            val tap4 = (sampleRate * 0.031f).roundToInt()
            val dryWeight = 1f - REVERB_BLEND

            for (i in 0 until totalFrames) {
                var wetL = 0f
                var wetR = 0f
                if (i >= tap1) {
                    wetL += dryLeft[i - tap1] * 0.42f
                    wetR += dryRight[i - tap1] * 0.42f
                }
                if (i >= tap2) {
                    wetL += dryRight[i - tap2] * 0.30f
                    wetR += dryLeft[i - tap2] * 0.30f
                }
                if (i >= tap3) {
                    wetL += dryLeft[i - tap3] * 0.18f
                    wetR += dryRight[i - tap3] * 0.18f
                }
                if (i >= tap4) {
                    wetL += dryRight[i - tap4] * 0.10f
                    wetR += dryLeft[i - tap4] * 0.10f
                }
                finalLeft[i] = dryLeft[i] * dryWeight + wetL * REVERB_BLEND
                finalRight[i] = dryRight[i] * dryWeight + wetR * REVERB_BLEND
            }
        } else {
            finalLeft = dryLeft
            finalRight = dryRight
        }

        val interleaved = ShortArray(totalFrames * 2)
        val safeFadeDur = fadeOutDurationSec.coerceAtLeast(1e-4f)
        for (i in 0 until totalFrames) {
            val tSec = i * invSampleRate
            val fadeGain = if (fadeOutStartSec != null && tSec >= fadeOutStartSec) {
                (1f - (tSec - fadeOutStartSec) / safeFadeDur).coerceIn(0f, 1f)
            } else {
                1f
            }
            val scale = masterGain * fadeGain
            interleaved[i * 2] = floatToPcm16(finalLeft[i] * scale, softClip = false)
            interleaved[i * 2 + 1] = floatToPcm16(finalRight[i] * scale, softClip = false)
        }
        return interleaved
    }
}

internal data class LaunchAudioSourceRevision(
    val versionCode: Long,
    val updatedAtMs: Long,
)

internal class CachedLaunchMix(
    val pcm: ShortArray,
    val sampleRate: Int,
    val isSpatialMix: Boolean,
    val sourceRevision: LaunchAudioSourceRevision,
)

internal object LaunchAudioCache {
    private const val MAGIC: Int = 0x4650424D
    private const val VERSION: Int = 2
    private const val HEADER_BYTES: Int = 36

    fun encode(mix: CachedLaunchMix): ByteArray {
        require(WavPcmMixer.isValidCachedStereoLayout(mix.sampleRate, mix.pcm.size)) {
            "Invalid cached stereo PCM layout"
        }
        return ByteBuffer.allocate(HEADER_BYTES + mix.pcm.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(MAGIC)
                putInt(VERSION)
                putInt(mix.sampleRate)
                putInt(if (mix.isSpatialMix) 1 else 0)
                putInt(mix.pcm.size)
                putLong(mix.sourceRevision.versionCode)
                putLong(mix.sourceRevision.updatedAtMs)
                asShortBuffer().put(mix.pcm)
            }
            .array()
    }

    fun decode(
        bytes: ByteArray,
        expectedSourceRevision: LaunchAudioSourceRevision,
    ): CachedLaunchMix? = runCatching {
        if (bytes.size < HEADER_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buffer.int
        val version = buffer.int
        val sampleRate = buffer.int
        val flags = buffer.int
        val sampleCount = buffer.int
        val sourceRevision = LaunchAudioSourceRevision(buffer.long, buffer.long)
        if (magic != MAGIC ||
            version != VERSION ||
            (flags != 0 && flags != 1) ||
            sourceRevision != expectedSourceRevision ||
            !WavPcmMixer.isValidCachedStereoLayout(sampleRate, sampleCount) ||
            bytes.size.toLong() != HEADER_BYTES.toLong() + sampleCount.toLong() * 2L
        ) {
            return null
        }
        val pcm = ShortArray(sampleCount)
        buffer.asShortBuffer().get(pcm)
        CachedLaunchMix(
            pcm = pcm,
            sampleRate = sampleRate,
            isSpatialMix = flags == 1,
            sourceRevision = sourceRevision,
        )
    }.getOrNull()
}

internal interface LaunchAudioTrack {
    val state: Int
    val playState: Int

    fun write(samples: ShortArray, offset: Int, size: Int): Int
    fun setNotificationMarkerPosition(framePosition: Int): Int
    fun setPlaybackPositionUpdateListener(listener: () -> Unit)
    fun setVolume(gain: Float)
    fun play()
    fun pause()
    fun flush()
    fun stop()
    fun release()
}

internal fun interface LaunchAudioTrackFactory {
    fun create(sampleRate: Int, bufferSizeInBytes: Int): LaunchAudioTrack?
}

private class AndroidLaunchAudioTrack(
    private val delegate: AudioTrack,
) : LaunchAudioTrack {
    override val state: Int
        get() = delegate.state
    override val playState: Int
        get() = delegate.playState

    override fun write(samples: ShortArray, offset: Int, size: Int): Int =
        delegate.write(samples, offset, size)

    override fun setNotificationMarkerPosition(framePosition: Int): Int =
        delegate.setNotificationMarkerPosition(framePosition)

    override fun setPlaybackPositionUpdateListener(listener: () -> Unit) {
        delegate.setPlaybackPositionUpdateListener(
            object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(callbackTrack: AudioTrack?) {
                    if (callbackTrack === delegate) listener()
                }

                override fun onPeriodicNotification(callbackTrack: AudioTrack?) = Unit
            },
        )
    }

    override fun setVolume(gain: Float) {
        delegate.setVolume(gain)
    }

    override fun play() = delegate.play()
    override fun pause() = delegate.pause()
    override fun flush() = delegate.flush()
    override fun stop() = delegate.stop()
    override fun release() = delegate.release()
}

private object DefaultLaunchAudioTrackFactory : LaunchAudioTrackFactory {
    override fun create(sampleRate: Int, bufferSizeInBytes: Int): LaunchAudioTrack? = runCatching {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val delegate = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeInBytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        AndroidLaunchAudioTrack(delegate)
    }.getOrNull()
}

/**
 * Multi-stem 3D spatial launch burn audio engine matching `FlashpaperLaunchSound` +
 * `FlashpaperSpatialBurn` in Apple Flashpaper:
 * - Reads WAV assets on `Dispatchers.IO`, runs 9-stem 3D binaural DSP on `Dispatchers.Default`,
 *   and caches the deterministic mixed stereo PCM in process memory + versioned `cacheDir` file so
 *   warm launches skip all 9 WAV reads & DSP completely.
 * - Pre-builds the `MODE_STATIC` [AudioTrack] and writes PCM inside [prepare] off the main thread,
 *   and serializes `play()` / `setVolume()` / `pause()/stop()/release()` onto a dedicated
 *   single-threaded background audio executor so frame 0 and `0.86s` never block the main thread.
 * - Respects Silent / Vibrate mode (`RINGER_MODE_NORMAL` required) and active background music
 *   (`!audioManager.isMusicActive`), using non-interrupting `USAGE_MEDIA` / `CONTENT_TYPE_SONIFICATION`
 *   without stealing audio focus.
 * - Exposes [current] + [onFinish] + [update] (`60ms` linear fade-out before `0.86s` interaction
 *   handoff) so `:feature:camera` can restore the microphone cleanly without capturing the launch cue.
 */
class FlashpaperLaunchAudioEngine internal constructor(
    private val context: Context?,
    private val audioExecutor: Executor,
    private val trackFactory: LaunchAudioTrackFactory = DefaultLaunchAudioTrackFactory,
) {
    constructor(context: Context? = null) : this(
        context = context,
        audioExecutor = defaultAudioExecutor,
    )

    private val lock = Any()
    private val prepareMutex = Mutex()
    private var preparedPcm: ShortArray? = null
    private var preparedSampleRate: Int = WavPcmMixer.SAMPLE_RATE
    private var audioTrack: LaunchAudioTrack? = null
    private var usingSpatialMix: Boolean = false
    private var started: Boolean = false
    @Volatile
    private var paused: Boolean = false
    @Volatile
    private var finished: Boolean = false

    private var onFinishCallback: (() -> Unit)? = null
    private var fadeForCameraHandoff: Boolean = false

    /**
     * Atomically attaches a one-shot camera handoff callback under [lock] and arms the 60 ms
     * pre-handoff fade-out in [update]. If launch audio has already finished, [callback] runs
     * immediately and `false` is returned.
     */
    fun attachOnFinish(callback: () -> Unit): Boolean {
        val alreadyFinished = synchronized(lock) {
            if (finished) {
                true
            } else {
                val previous = onFinishCallback
                onFinishCallback = if (previous == null) {
                    callback
                } else {
                    {
                        previous()
                        callback()
                    }
                }
                fadeForCameraHandoff = true
                false
            }
        }
        if (alreadyFinished) {
            callback()
            return false
        }
        return true
    }

    /**
     * Marks whether launch audio should fade linearly over the final 60 ms and stop by `0.86s`
     * interaction handoff (enabled whenever cold-launching into the live Camera screen).
     */
    fun setFadeOutBeforeInteraction(enabled: Boolean) {
        synchronized(lock) {
            if (!finished) {
                fadeForCameraHandoff = enabled || onFinishCallback != null
            }
        }
    }

    val isUsingSpatialMix: Boolean
        get() = usingSpatialMix

    val isPaused: Boolean
        get() = paused

    internal val preparedTrackForTesting: LaunchAudioTrack?
        get() = synchronized(lock) { audioTrack }

    val isDeviceSpatializerEnabled: Boolean
        get() {
            val ctx = context ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) return false
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            return runCatching {
                am.spatializer.isAvailable && am.spatializer.isEnabled
            }.getOrDefault(false)
        }

    init {
        claimCurrent()
    }

    private fun claimCurrent() {
        while (true) {
            val previous = currentRef.get()
            if (previous === this) return
            if (currentRef.compareAndSet(previous, this)) {
                previous?.finish()
                return
            }
        }
    }

    /**
     * Pre-loads (or hits the memory/disk cache for) the mixed stereo burn PCM off the main thread
     * and pre-builds + pre-writes the `MODE_STATIC` [AudioTrack] so [start] on frame 0 is instant.
     */
    suspend fun prepare() {
        prepareMutex.withLock {
            val ctx = context ?: return@withLock
            val shouldPrepare = synchronized(lock) {
                !finished && !started && audioTrack == null &&
                    currentRef.get() === this@FlashpaperLaunchAudioEngine
            }
            if (!shouldPrepare) return@withLock
            val shouldProceed = withContext(Dispatchers.IO) {
                !finished && currentRef.get() === this@FlashpaperLaunchAudioEngine &&
                    canPlayRespectingEtiquette()
            }
            if (!shouldProceed) return@withLock

            val mix = loadOrBuildCachedMix(ctx) ?: return@withLock
            currentCoroutineContext().ensureActive()
            if (finished || currentRef.get() !== this@FlashpaperLaunchAudioEngine) return@withLock

            // Pre-build MODE_STATIC AudioTrack and write PCM off the main thread so frame 0 only calls play().
            val prebuiltTrack = withContext(Dispatchers.IO) {
                if (finished || currentRef.get() !== this@FlashpaperLaunchAudioEngine) {
                    return@withContext null
                }
                buildAndWriteStaticTrack(mix.pcm, mix.sampleRate)
            }

            var trackToDiscard: LaunchAudioTrack? = null
            synchronized(lock) {
                if (finished || started || currentRef.get() !== this@FlashpaperLaunchAudioEngine) {
                    trackToDiscard = prebuiltTrack
                } else {
                    trackToDiscard = audioTrack
                    preparedPcm = mix.pcm
                    preparedSampleRate = mix.sampleRate
                    usingSpatialMix = mix.isSpatialMix
                    audioTrack = prebuiltTrack
                }
            }
            if (trackToDiscard != null) {
                audioExecutor.execute { runCatching { trackToDiscard.release() } }
            }
        }
    }

    private suspend fun loadOrBuildCachedMix(ctx: Context): CachedLaunchMix? {
        val sourceRevision = launchAudioSourceRevision(ctx)
        cachedMix?.takeIf { it.sourceRevision == sourceRevision }?.let { return it }

        // Check version-stamped disk cache on Dispatchers.IO before touching APK assets or DSP.
        val diskHit = withContext(Dispatchers.IO) { readDiskCache(ctx, sourceRevision) }
        if (diskHit != null) {
            cachedMix = diskHit
            return diskHit
        }

        // Read & parse WAV assets on Dispatchers.IO.
        val rawAssets = withContext(Dispatchers.IO) {
            val assets = ctx.assets
            val loadedStems = HashMap<SpatialBurnSource, FloatArray>(SpatialBurnSource.entries.size)
            var spatialOk = true
            for (source in SpatialBurnSource.entries) {
                currentCoroutineContext().ensureActive()
                if (finished || currentRef.get() !== this@FlashpaperLaunchAudioEngine) return@withContext null
                val wav = runCatching {
                    assets.open(source.assetPath).use { stream ->
                        WavPcmMixer.parseWav(stream.readBytes())
                    }
                }.getOrNull()
                if (wav == null || !WavPcmMixer.validateMonoStem(wav)) {
                    spatialOk = false
                    break
                }
                loadedStems[source] = wav.samples
            }
            if (spatialOk && loadedStems.size == SpatialBurnSource.entries.size) {
                LoadedAssetBundle(stems = loadedStems, fallbackWav = null)
            } else {
                val fallbackWav = runCatching {
                    assets.open(WavPcmMixer.FALLBACK_STEREO_ASSET_PATH).use { stream ->
                        WavPcmMixer.parseWav(stream.readBytes())
                    }
                }.getOrNull()
                if (fallbackWav != null && WavPcmMixer.validatePlaybackWav(fallbackWav)) {
                    LoadedAssetBundle(stems = null, fallbackWav = fallbackWav)
                } else {
                    null
                }
            }
        } ?: return null

        currentCoroutineContext().ensureActive()
        if (finished || currentRef.get() !== this@FlashpaperLaunchAudioEngine) return null

        // Run CPU spatial DSP mixing on Dispatchers.Default.
        val builtMix = withContext(Dispatchers.Default) {
            val stems = rawAssets.stems
            if (stems != null) {
                val mixed = WavPcmMixer.mixSpatialBurnStems(
                    stems = stems,
                    sampleRate = WavPcmMixer.SAMPLE_RATE,
                    masterGain = 1.0f,
                    includeSmallRoomReverb = true,
                )
                CachedLaunchMix(
                    pcm = mixed,
                    sampleRate = WavPcmMixer.SAMPLE_RATE,
                    isSpatialMix = true,
                    sourceRevision = sourceRevision,
                )
            } else {
                val fallback = rawAssets.fallbackWav ?: return@withContext null
                CachedLaunchMix(
                    pcm = WavPcmMixer.stereoWavToPcm16(fallback, masterGain = 1.0f),
                    sampleRate = fallback.sampleRate,
                    isSpatialMix = false,
                    sourceRevision = sourceRevision,
                )
            }
        } ?: return null

        cachedMix = builtMix
        withContext(Dispatchers.IO) {
            writeDiskCache(ctx, builtMix)
        }
        return builtMix
    }

    private fun buildAndWriteStaticTrack(samples: ShortArray, sampleRate: Int): LaunchAudioTrack? {
        if (!WavPcmMixer.isValidCachedStereoLayout(sampleRate, samples.size)) return null
        val track = trackFactory.create(sampleRate, samples.size * 2) ?: return null
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }

        var offset = 0
        while (offset < samples.size) {
            val written = runCatching {
                track.write(samples, offset, samples.size - offset)
            }.getOrDefault(-1)
            if (written <= 0) {
                runCatching { track.release() }
                return null
            }
            offset += written
        }

        val markerResult = runCatching {
            track.setNotificationMarkerPosition(WavPcmMixer.playbackMarkerFrame(samples.size))
        }.getOrDefault(AudioTrack.ERROR)
        if (markerResult != AudioTrack.SUCCESS) {
            runCatching { track.release() }
            return null
        }
        val listenerInstalled = runCatching {
            track.setPlaybackPositionUpdateListener { onPlaybackDrained(track) }
        }.isSuccess
        if (!listenerInstalled) {
            runCatching { track.release() }
            return null
        }
        return track
    }

    private fun onPlaybackDrained(track: LaunchAudioTrack) {
        val ownsTrack = synchronized(lock) {
            !finished && started && audioTrack === track
        }
        if (ownsTrack) finish()
    }

    /**
     * Begins playback of the pre-warmed spatial (or fallback stereo) burn cue without stealing
     * system audio focus and without blocking the main thread on frame 0.
     */
    fun start() {
        var prebuiltTrack: LaunchAudioTrack? = null
        var fallbackPcm: ShortArray? = null
        var sampleRate = WavPcmMixer.SAMPLE_RATE
        var shouldFinish = false
        synchronized(lock) {
            if (finished || started) return
            val existingTrack = audioTrack
            val data = preparedPcm
            if (existingTrack == null && (data == null || data.isEmpty())) {
                shouldFinish = true
            } else {
                prebuiltTrack = existingTrack
                fallbackPcm = data
                sampleRate = preparedSampleRate
                started = true
            }
        }
        if (shouldFinish) {
            finish()
            return
        }
        enqueuePlay(prebuiltTrack, fallbackPcm, sampleRate)
    }

    fun pause() {
        val track = synchronized(lock) {
            if (finished || paused) return
            paused = true
            audioTrack
        }
        if (track != null) {
            audioExecutor.execute {
                if (paused) {
                    runCatching {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                    }
                }
            }
        }
    }

    fun resume() {
        var track: LaunchAudioTrack? = null
        var samples: ShortArray? = null
        var sampleRate = WavPcmMixer.SAMPLE_RATE
        val shouldPlay = synchronized(lock) {
            if (finished || !paused) return
            paused = false
            if (started) {
                track = audioTrack
                samples = preparedPcm
                sampleRate = preparedSampleRate
                true
            } else {
                false
            }
        }
        if (shouldPlay) enqueuePlay(track, samples, sampleRate)
    }

    private fun enqueuePlay(prebuiltTrack: LaunchAudioTrack?, fallbackPcm: ShortArray?, sampleRate: Int) {
        audioExecutor.execute {
            if (finished || paused) return@execute
            if (!canPlayRespectingEtiquette()) {
                finish()
                return@execute
            }

            val track = prebuiltTrack ?: run {
                val samples = fallbackPcm ?: return@run null
                val built = buildAndWriteStaticTrack(samples, sampleRate) ?: return@run null
                synchronized(lock) {
                    if (finished) {
                        runCatching { built.release() }
                        return@execute
                    }
                    audioTrack = built
                }
                built
            }

            if (track == null) {
                finish()
                return@execute
            }

            runCatching {
                if (!finished && !paused) {
                    track.setVolume(1.0f)
                    track.play()
                }
            }.onFailure {
                finish()
            }
        }
    }

    /**
     * Updates the launch audio handoff fade as the overlay approaches interactive handoff (`0.86s`).
     *
     * Mirrors `FlashpaperLaunchSound.update(timeUntilInteraction:)`:
     * - Leaves the entire reverb tail audible during onboarding when neither [attachOnFinish] nor
     *   [setFadeOutBeforeInteraction] has armed the camera handoff fade.
     * - If the camera is waiting, fades linearly over the final `60ms` and invokes [finish] once
     *   `timeUntilInteractionSec <= 0`.
     */
    fun update(timeUntilInteractionSec: Float) {
        val shouldFade = synchronized(lock) {
            !finished && !paused && (fadeForCameraHandoff || onFinishCallback != null)
        }
        if (!shouldFade) return
        if (timeUntilInteractionSec <= 0f) {
            finish()
            return
        }
        if (timeUntilInteractionSec < BurnChoreography.LAUNCH_AUDIO_FADE_WINDOW_SEC) {
            val gain = BurnChoreography.audioHandoffGain(timeUntilInteractionSec)
            val track = synchronized(lock) { if (finished) null else audioTrack }
            if (track != null) {
                audioExecutor.execute {
                    if (!finished) {
                        runCatching { track.setVolume(gain) }
                    }
                }
            }
        }
    }

    /**
     * Stops playback immediately, dispatches `AudioTrack` stop/release onto the single-threaded
     * background audio executor, clears [current], and invokes any attached finish callback at
     * most once. Strictly idempotent.
     */
    fun finish() {
        val trackToRelease: LaunchAudioTrack?
        val callback: (() -> Unit)?
        synchronized(lock) {
            if (finished) return
            finished = true
            trackToRelease = audioTrack
            audioTrack = null
            preparedPcm = null
            callback = onFinishCallback
            onFinishCallback = null
            fadeForCameraHandoff = false
        }

        currentRef.compareAndSet(this, null)
        if (trackToRelease != null) {
            audioExecutor.execute {
                runCatching {
                    if (trackToRelease.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        trackToRelease.pause()
                        trackToRelease.flush()
                        trackToRelease.stop()
                    }
                }
                runCatching { trackToRelease.release() }
            }
        }
        callback?.invoke()
    }

    private fun canPlayRespectingEtiquette(): Boolean {
        val ctx = context ?: return false
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        // Respect Silent / Vibrate mode (mirrors Apple .ambient / Ring-Silent switch).
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        // Respect active background audio (Spotify, YouTube Music, podcasts, etc.).
        if (am.isMusicActive) return false
        return true
    }

    private data class LoadedAssetBundle(
        val stems: Map<SpatialBurnSource, FloatArray>?,
        val fallbackWav: WavData?,
    )

    companion object {
        private const val CACHE_FILE_NAME: String = "flashpaper_launch_burn_mix_v2.pcm"

        private val currentRef = AtomicReference<FlashpaperLaunchAudioEngine?>(null)

        @Volatile
        private var cachedMix: CachedLaunchMix? = null

        private val defaultAudioExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "flashpaper-launch-audio").apply {
                    isDaemon = true
                }
            }
        }

        /**
         * Currently active launch audio engine (mirrors `FlashpaperLaunchSound.current`).
         * `:feature:camera` checks this on startup to defer microphone attachment until [onFinish].
         */
        val current: FlashpaperLaunchAudioEngine?
            get() = currentRef.get()

        internal fun clearCurrentForTesting() {
            currentRef.set(null)
        }

        internal fun clearCacheForTesting() {
            cachedMix = null
        }

        private fun launchAudioSourceRevision(context: Context): LaunchAudioSourceRevision = runCatching {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
            LaunchAudioSourceRevision(
                versionCode = versionCode,
                updatedAtMs = packageInfo.lastUpdateTime,
            )
        }.getOrDefault(LaunchAudioSourceRevision(versionCode = 0L, updatedAtMs = 0L))

        private fun readDiskCache(
            context: Context,
            sourceRevision: LaunchAudioSourceRevision,
        ): CachedLaunchMix? = runCatching {
            val file = File(context.cacheDir, CACHE_FILE_NAME)
            if (!file.isFile) return null
            LaunchAudioCache.decode(file.readBytes(), sourceRevision)
        }.getOrNull()

        private fun writeDiskCache(context: Context, mix: CachedLaunchMix) {
            runCatching {
                val target = File(context.cacheDir, CACHE_FILE_NAME)
                val temp = File(context.cacheDir, "$CACHE_FILE_NAME.tmp")
                temp.writeBytes(LaunchAudioCache.encode(mix))
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }
        }
    }
}
