package com.joeblau.flashpaper.core.camera

import com.joeblau.flashpaper.core.model.Constants
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sensor dynamic aspect ratio options mirroring Apple `AVCaptureDevice.AspectRatio`.
 */
enum class SensorAspectRatio {
    RATIO_16_9,
    RATIO_9_16,
    RATIO_4_3,
    RATIO_3_4,
    RATIO_1_1,
}

enum class VideoCodec {
    HEVC,
    H264,
}

enum class AudioCodec {
    AAC,
    PCM,
    OTHER,
}

/**
 * Normalized portrait 9:16 video encoder configuration mirroring `CameraOrientationPolicy.portraitVideoSettings`.
 */
data class PortraitVideoConfig(
    val width: Int,
    val height: Int,
    val codec: VideoCodec = VideoCodec.HEVC,
    val averageBitRateBps: Int = 5_000_000,
    val frameRateFps: Int = 30,
    val maxKeyFrameIntervalFrames: Int = 30,
    val allowBFrames: Boolean = false,
    val scalingModeAspectFill: Boolean = true,
)

/**
 * High-fidelity recording audio configuration mirroring `RecordingAudioSettings`.
 */
data class RecordingAudioConfig(
    val codec: AudioCodec = AudioCodec.AAC,
    val channels: Int = 1,
    val sampleRateHz: Int = 48_000,
    val totalBitRateBps: Int? = 128_000,
    val bitRatePerChannelBps: Int? = null,
    val isVariableBitRate: Boolean = false,
)

/**
 * Pure orientation, portrait 9:16 dimension normalization, HEVC delivery budget, and audio fidelity policy.
 * Exact 1:1 port of `CameraOrientationPolicy` & `RecordingAudioSettings` in `CameraMovieRecorder.swift`.
 */
object CameraOrientationPolicy {
    const val DELIVERY_BITRATE_CAP_BPS: Int = 5_000_000
    const val MAX_KEYFRAME_INTERVAL_FRAMES: Int = 30
    const val MIN_AAC_BITRATE_PER_CHANNEL_BPS: Int = 128_000
    const val FALLBACK_SAMPLE_RATE_HZ: Int = 48_000

    val FALLBACK_AUDIO_CONFIG: RecordingAudioConfig = RecordingAudioConfig(
        codec = AudioCodec.AAC,
        channels = 1,
        sampleRateHz = FALLBACK_SAMPLE_RATE_HZ,
        totalBitRateBps = MIN_AAC_BITRATE_PER_CHANNEL_BPS,
        bitRatePerChannelBps = null,
    )

    /** Normalizes any angle in degrees into `{0, 90, 180, 270}`. */
    fun normalizedAngle(rawAngle: Float): Int {
        if (!rawAngle.isFinite()) return 0
        val mod = ((rawAngle % 360f) + 360f) % 360f
        val snapped = ((mod / 90f).roundToInt() * 90) % 360
        return if (snapped < 0) snapped + 360 else snapped
    }

    /**
     * Picks the sensor dynamic aspect ratio so that AFTER rotating by [portraitRotationAngle],
     * frames match upright 9:16 portrait.
     */
    fun preferredSensorAspectRatio(
        supported: List<SensorAspectRatio>,
        portraitRotationAngle: Float,
    ): SensorAspectRatio? {
        if (supported.isEmpty()) return null
        val angle = normalizedAngle(portraitRotationAngle)
        val swapsAxes = (angle == 90 || angle == 270)
        val preferences = if (swapsAxes) {
            listOf(SensorAspectRatio.RATIO_16_9, SensorAspectRatio.RATIO_4_3, SensorAspectRatio.RATIO_1_1)
        } else {
            listOf(SensorAspectRatio.RATIO_9_16, SensorAspectRatio.RATIO_3_4, SensorAspectRatio.RATIO_1_1)
        }
        return preferences.firstOrNull { it in supported } ?: supported.first()
    }

    /**
     * Computes the largest inscribed even 9:16 portrait canvas and enforces Flashpaper's
     * zero-B-frame, <=30 GOP, and 5 Mbps 1080p30 HEVC delivery budget.
     */
    fun portraitVideoConfig(
        sourceWidth: Int,
        sourceHeight: Int,
        codec: VideoCodec = VideoCodec.HEVC,
        averageBitRateBps: Int = DELIVERY_BITRATE_CAP_BPS,
        frameRateFps: Int = 30,
        maxKeyFrameIntervalFrames: Int = MAX_KEYFRAME_INTERVAL_FRAMES,
    ): PortraitVideoConfig {
        val safeW = max(18, sourceWidth)
        val safeH = max(32, sourceHeight)
        val units = min(min(safeW, safeH) / 18, max(safeW, safeH) / 32).coerceAtLeast(1)
        val targetWidth = units * 18
        val targetHeight = units * 32

        val cappedBitRate = if (
            units == 60 &&
            codec == VideoCodec.HEVC &&
            frameRateFps <= 30 &&
            averageBitRateBps > DELIVERY_BITRATE_CAP_BPS
        ) {
            DELIVERY_BITRATE_CAP_BPS
        } else {
            averageBitRateBps
        }

        val boundedKeyInterval = if (maxKeyFrameIntervalFrames <= 0 || maxKeyFrameIntervalFrames > MAX_KEYFRAME_INTERVAL_FRAMES) {
            MAX_KEYFRAME_INTERVAL_FRAMES
        } else {
            maxKeyFrameIntervalFrames
        }

        return PortraitVideoConfig(
            width = targetWidth,
            height = targetHeight,
            codec = codec,
            averageBitRateBps = cappedBitRate,
            frameRateFps = frameRateFps,
            maxKeyFrameIntervalFrames = boundedKeyInterval,
            allowBFrames = false,
            scalingModeAspectFill = true,
        )
    }

    /**
     * Validates that a frame buffer has upright portrait geometry once [residualAngle] is applied.
     */
    fun isPortraitFrame(width: Int, height: Int, residualAngle: Float = 0f): Boolean {
        if (width <= 0 || height <= 0) return false
        val angle = normalizedAngle(residualAngle)
        return if (angle == 90 || angle == 270) height <= width else width <= height
    }

    /**
     * Computes clockwise residual rotation in `{0, 90, 180, 270}` when capture connection rotation
     * lags behind the target portrait angle during a lens switch.
     */
    fun residualRotationAngle(expectedPortraitAngle: Float, connectionAngle: Float): Int =
        normalizedAngle(expectedPortraitAngle - connectionAngle)

    /**
     * Upgrades AAC recording bitrates to >= 128 kbps per channel while preserving VBR per-channel
     * convention (never emits conflicting total + per-channel bitrate keys).
     */
    fun highFidelityAudioConfig(config: RecordingAudioConfig): RecordingAudioConfig {
        if (config.codec != AudioCodec.AAC) return config
        val perChannel = config.bitRatePerChannelBps
        if (perChannel != null) {
            return config.copy(
                totalBitRateBps = null,
                bitRatePerChannelBps = max(perChannel, MIN_AAC_BITRATE_PER_CHANNEL_BPS),
            )
        }
        val channels = max(1, config.channels)
        val minimumBitRate = channels * MIN_AAC_BITRATE_PER_CHANNEL_BPS
        val existing = config.totalBitRateBps ?: 0
        return config.copy(
            channels = channels,
            totalBitRateBps = max(existing, minimumBitRate),
        )
    }
}

/**
 * Microsecond-precision media time range (`[startUs, startUs + durationUs)`).
 */
data class TimeRangeUs(
    val startUs: Long,
    val durationUs: Long,
) {
    val endUs: Long
        get() = startUs + durationUs

    val isValid: Boolean
        get() = startUs >= 0L && durationUs > 0L
}

/**
 * Maps a continuous interval on the recorded movie timeline back to its elapsed source-clock offset
 * so overlaid music stays beat-locked even when a mid-recording camera flip cuts a capture gap.
 * Exact 1:1 port of `RecordedTimelineSegment` in `CameraMovieRecorder.swift`.
 */
data class RecordedTimelineSegment(
    /** Start time in the output movie relative to `0`, in microseconds. */
    val outputStartUs: Long,
    /** Elapsed capture clock offset from the start of recording (includes prior cut gaps), in microseconds. */
    val sourceOffsetUs: Long,
    /** Duration of this continuous segment, in microseconds. */
    val durationUs: Long,
) {
    val outputEndUs: Long
        get() = outputStartUs + durationUs
}

/**
 * Shared timeline alignment math for encoding, Music Sync mixing, and gapless replay looping.
 * Exact 1:1 port of `MovieTimelineAlignment` in `CameraMovieRecorder.swift`.
 */
object MovieTimelineAlignment {
    /**
     * Computes the exact overlapping range where BOTH video and audio (when present) are active,
     * eliminating frozen last frames and silent tails caused by AAC priming/padding or track skew.
     */
    fun alignedTimeRange(
        videoRange: TimeRangeUs,
        audioRange: TimeRangeUs?,
        containerDurationUs: Long,
    ): TimeRangeUs? {
        if (!videoRange.isValid) return null
        var start = max(0L, videoRange.startUs)
        var end = if (containerDurationUs > 0L) {
            min(videoRange.endUs, containerDurationUs)
        } else {
            videoRange.endUs
        }

        if (audioRange != null && audioRange.isValid) {
            val overlapStart = max(start, max(0L, audioRange.startUs))
            val overlapEnd = min(end, audioRange.endUs)
            if (overlapEnd > overlapStart) {
                start = overlapStart
                end = overlapEnd
            }
        }

        val duration = end - start
        if (duration <= 0L) return null
        return TimeRangeUs(startUs = start, durationUs = duration)
    }

    /**
     * Number of back-to-back repetitions spliced into a looping timeline so playback wraps
     * without per-loop decoder teardown pauses.
     */
    fun seamlessRepeatCount(
        clipDurationUs: Long,
        targetWindowSeconds: Double = 60.0,
    ): Int {
        val seconds = clipDurationUs.toDouble() / 1_000_000.0
        if (!seconds.isFinite() || seconds <= 0.05) return 1
        return ceil(targetWindowSeconds / seconds).toInt().coerceIn(1, 32)
    }
}

/**
 * Buffered preroll sample stored in [PrerollRingBuffer] during the tap-vs-hold gesture window.
 */
data class PrerollFrame<T>(
    val presentationTimeUs: Long,
    val durationUs: Long,
    val isVideo: Boolean,
    val payload: T,
)

/**
 * Bounded touch-down preroll ring buffer mirroring `CapturePreroll` in `CameraMovieRecorder.swift`.
 *
 * Maintains a rolling 1.25-second window (max 60 video frames, max 240 total frames) from touch-down
 * until long-press recording starts, then drains cleanly into the recorder (discarding pre-music
 * frames when Music Sync supplies an `overrideStartUs`). Never retains camera surfaces indefinitely.
 */
class PrerollRingBuffer<T>(
    val pressedAtUs: Long,
    private val maxWindowUs: Long = MAX_WINDOW_US,
    private val maxVideoFrames: Int = MAX_VIDEO_FRAMES,
    private val maxTotalFrames: Int = MAX_TOTAL_FRAMES,
    private val onEvict: ((PrerollFrame<T>) -> Unit)? = null,
) {
    private val frames = ArrayDeque<PrerollFrame<T>>()
    private var videoCount: Int = 0

    val size: Int
        get() = frames.size

    val videoFrameCount: Int
        get() = videoCount

    val audioFrameCount: Int
        get() = frames.size - videoCount

    fun isEmpty(): Boolean = frames.isEmpty()

    /**
     * Appends a copied sample frame if its timestamp is at or after [pressedAtUs].
     * Evicts expired frames outside the rolling window and enforces video & total frame caps.
     */
    fun append(frame: PrerollFrame<T>): Boolean {
        if (frame.presentationTimeUs < pressedAtUs) return false

        val cutoffUs = frame.presentationTimeUs - maxWindowUs
        while (frames.isNotEmpty()) {
            val oldest = frames.first()
            if (oldest.presentationTimeUs < cutoffUs || frames.size >= maxTotalFrames) {
                val removed = frames.removeFirst()
                if (removed.isVideo) videoCount = max(0, videoCount - 1)
                onEvict?.invoke(removed)
            } else {
                break
            }
        }

        if (frame.isVideo) {
            while (videoCount >= maxVideoFrames) {
                val firstVideoIdx = frames.indexOfFirst { it.isVideo }
                if (firstVideoIdx < 0) break
                val removed = frames.removeAt(firstVideoIdx)
                videoCount = max(0, videoCount - 1)
                onEvict?.invoke(removed)
            }
            videoCount += 1
        }

        frames.addLast(frame)
        return true
    }

    /**
     * Drains all buffered frames at or after `max(pressedAtUs, overrideStartUs)` and clears the ring buffer.
     * Pre-override frames (e.g. pre-Music-Sync silence) are evicted cleanly via [onEvict].
     */
    fun drain(overrideStartUs: Long? = null): List<PrerollFrame<T>> {
        val effectiveStartUs = if (overrideStartUs != null) max(pressedAtUs, overrideStartUs) else pressedAtUs
        val output = ArrayList<PrerollFrame<T>>(frames.size)
        while (frames.isNotEmpty()) {
            val frame = frames.removeFirst()
            if (frame.presentationTimeUs >= effectiveStartUs) {
                output.add(frame)
            } else {
                onEvict?.invoke(frame)
            }
        }
        videoCount = 0
        return output
    }

    /** Discards all buffered frames (e.g. when a tap becomes a photo instead of a video hold). */
    fun discard() {
        while (frames.isNotEmpty()) {
            val removed = frames.removeFirst()
            onEvict?.invoke(removed)
        }
        videoCount = 0
    }

    companion object {
        const val MAX_WINDOW_US: Long = 1_250_000L // 1.25s rolling preroll window
        const val MAX_VIDEO_FRAMES: Int = 60
        const val MAX_TOTAL_FRAMES: Int = 240
    }
}

/**
 * Audio sample emitted by [FlipGapTimelineAligner] after aligning with accepted video intervals.
 */
data class FlushedAudioSample(
    val payloadId: Long,
    val sourcePresentationTimeUs: Long,
    val outputPresentationTimeUs: Long,
)

/**
 * Result of submitting a video frame timestamp to [FlipGapTimelineAligner].
 */
sealed interface AlignedVideoDecision {
    data object Dropped : AlignedVideoDecision

    data class Accepted(
        val sourcePresentationTimeUs: Long,
        val outputPresentationTimeUs: Long,
        val cutGapUs: Long,
        val flushedAudio: List<FlushedAudioSample>,
    ) : AlignedVideoDecision
}

enum class FinishValidationStatus {
    VALID,
    NO_FRAMES,
    NO_AUDIO,
}

data class FinishValidationResult(
    val status: FinishValidationStatus,
    val outputDurationUs: Long,
    val segments: List<RecordedTimelineSegment>,
)

/**
 * Stateful A/V timeline aligner mirroring `MovieRecording` in `CameraMovieRecorder.swift`.
 *
 * Guarantees:
 * - Strict `10_000ms` maximum duration cap (`Constants.MAX_VIDEO_DURATION_MS`).
 * - Mid-recording front/back camera flip gaps (`> 80ms`) are cleanly cut out of BOTH video
 *   and audio tracks with zero A/V drift and exact [RecordedTimelineSegment] mapping for Music Sync.
 * - Leading microphone packets are bounded to a 0.90s pending queue and never overhang the final video frame.
 * - Release cutoff drains stabilized frames up to finger-up without admitting post-release frames.
 */
class FlipGapTimelineAligner(
    private val maxDurationUs: Long = MAX_DURATION_US,
    private val flipGapThresholdUs: Long = FLIP_GAP_THRESHOLD_US,
    private val maxPendingAudioWindowUs: Long = MAX_PENDING_AUDIO_WINDOW_US,
) {
    private data class PendingAudio(
        val payloadId: Long,
        val presentationTimeUs: Long,
    )

    private var pressedAtUs: Long? = null
    private var cutoffUs: Long? = null
    private var observedVideoUs: Long? = null
    private var observedAudioUs: Long? = null
    private var sessionStartUs: Long? = null
    private var lastVideoTimeUs: Long? = null
    private var lastVideoEndUs: Long? = null
    private var observedFrameDurationUs: Long = DEFAULT_FRAME_DURATION_US
    private var segmentStartUs: Long? = null
    private var segmentOutputStartUs: Long = 0L
    private val completedSegments = mutableListOf<RecordedTimelineSegment>()
    private var removedTimeUs: Long = 0L
    private val pendingAudio = ArrayDeque<PendingAudio>()
    private var lastAudioOutputUs: Long? = null

    val totalRemovedGapUs: Long
        get() = removedTimeUs

    val activeCutoffUs: Long?
        get() = cutoffUs

    /** Marks the effective start timestamp and installs the hard 10-second duration cap. */
    fun begin(startTimeUs: Long) {
        pressedAtUs = startTimeUs
        cutoffUs = startTimeUs + maxDurationUs
    }

    /** Locks the release cutoff timestamp (never extends past the 10-second hard cap). */
    fun release(releaseTimeUs: Long) {
        val currentCutoff = cutoffUs
        cutoffUs = if (currentCutoff != null) min(releaseTimeUs, currentCutoff) else releaseTimeUs
    }

    /** Returns true once both video and (when enabled) audio streams have drained past release cutoff. */
    fun hasReachedRelease(hasAudioTrack: Boolean = true): Boolean {
        val cutoff = cutoffUs ?: return false
        val obsVideo = observedVideoUs ?: return false
        if (obsVideo < cutoff) return false
        if (!hasAudioTrack) return true
        val obsAudio = observedAudioUs ?: return false
        return obsAudio >= cutoff
    }

    /**
     * Submits an incoming video sample timestamp.
     * Detects `> 80ms` camera-flip gaps, cuts them cleanly, shifts output timestamps earlier,
     * updates [RecordedTimelineSegment]s, and flushes any audio packets now covered by video.
     */
    fun onVideoSample(
        presentationTimeUs: Long,
        durationUs: Long = 0L,
    ): AlignedVideoDecision {
        observedVideoUs = presentationTimeUs
        val cutoff = cutoffUs
        if (cutoff != null && presentationTimeUs >= cutoff) return AlignedVideoDecision.Dropped
        val pressed = pressedAtUs
        if (pressed != null && presentationTimeUs < pressed) return AlignedVideoDecision.Dropped

        val prevVideoTime = lastVideoTimeUs
        if (prevVideoTime != null && presentationTimeUs <= prevVideoTime) {
            return AlignedVideoDecision.Dropped
        }

        val prevVideoEnd = lastVideoEndUs
        val gapUs = if (prevVideoEnd != null) presentationTimeUs - prevVideoEnd else 0L
        val skipUs = if (gapUs > flipGapThresholdUs) gapUs else 0L
        val offsetUs = removedTimeUs + skipUs

        if (sessionStartUs == null) {
            sessionStartUs = presentationTimeUs
            segmentStartUs = presentationTimeUs
            segmentOutputStartUs = 0L
        } else if (skipUs > 0L) {
            val sStart = sessionStartUs
            val curSegStart = segmentStartUs
            if (sStart != null && curSegStart != null && prevVideoEnd != null) {
                val segDuration = prevVideoEnd - curSegStart
                if (segDuration > 0L) {
                    completedSegments.add(
                        RecordedTimelineSegment(
                            outputStartUs = segmentOutputStartUs,
                            sourceOffsetUs = curSegStart - sStart,
                            durationUs = segDuration,
                        ),
                    )
                    segmentOutputStartUs += segDuration
                }
                segmentStartUs = presentationTimeUs
            }
        }

        if (skipUs == 0L && prevVideoTime != null) {
            val deltaUs = presentationTimeUs - prevVideoTime
            if (deltaUs in MIN_OBSERVED_FRAME_DURATION_US..MAX_OBSERVED_FRAME_DURATION_US) {
                observedFrameDurationUs = deltaUs
            }
        }

        removedTimeUs = offsetUs
        lastVideoTimeUs = presentationTimeUs
        val effectiveFrameDurationUs = if (durationUs in 1L until MAX_SAMPLE_DURATION_US) {
            durationUs
        } else {
            observedFrameDurationUs
        }
        lastVideoEndUs = presentationTimeUs + effectiveFrameDurationUs

        val flushed = flushAudioInternal()
        return AlignedVideoDecision.Accepted(
            sourcePresentationTimeUs = presentationTimeUs,
            outputPresentationTimeUs = presentationTimeUs - offsetUs,
            cutGapUs = skipUs,
            flushedAudio = flushed,
        )
    }

    /**
     * Submits an incoming microphone audio sample timestamp, buffering it up to 0.90s until
     * covered by the stabilized video timeline and returning any aligned samples ready to write.
     */
    fun onAudioSample(
        presentationTimeUs: Long,
        payloadId: Long = 0L,
    ): List<FlushedAudioSample> {
        observedAudioUs = presentationTimeUs
        val cutoff = cutoffUs
        if (cutoff != null && presentationTimeUs >= cutoff) return flushAudioInternal()
        val pressed = pressedAtUs
        if (pressed != null && presentationTimeUs < pressed) return emptyList()

        pendingAudio.addLast(PendingAudio(payloadId = payloadId, presentationTimeUs = presentationTimeUs))
        while (pendingAudio.isNotEmpty() &&
            presentationTimeUs - pendingAudio.first().presentationTimeUs > maxPendingAudioWindowUs
        ) {
            pendingAudio.removeFirst()
        }
        return flushAudioInternal()
    }

    /**
     * Manually records an explicit camera-flip pause interval (used when CameraX `VideoCapture`
     * handles muxing internally via `asPersistentRecording()` and we track flip segments for Music Sync).
     */
    fun recordExternalFlipGap(gapStartUs: Long, gapEndUs: Long) {
        if (gapEndUs <= gapStartUs) return
        val gapDurationUs = gapEndUs - gapStartUs
        if (gapDurationUs <= flipGapThresholdUs) return
        val sStart = sessionStartUs ?: run {
            sessionStartUs = pressedAtUs ?: gapStartUs
            segmentStartUs = sessionStartUs
            sessionStartUs!!
        }
        val curSegStart = segmentStartUs ?: sStart
        val segDuration = gapStartUs - curSegStart
        if (segDuration > 0L) {
            completedSegments.add(
                RecordedTimelineSegment(
                    outputStartUs = segmentOutputStartUs,
                    sourceOffsetUs = curSegStart - sStart,
                    durationUs = segDuration,
                ),
            )
            segmentOutputStartUs += segDuration
        }
        removedTimeUs += gapDurationUs
        segmentStartUs = gapEndUs
        lastVideoEndUs = gapEndUs
    }

    /** Snapshot of all continuous output segments mapped back to elapsed capture clock time. */
    fun recordedSegments(): List<RecordedTimelineSegment> {
        val sStart = sessionStartUs ?: return completedSegments.toList()
        val curSegStart = segmentStartUs ?: return completedSegments.toList()
        val vEnd = lastVideoEndUs ?: return completedSegments.toList()
        val cutoff = cutoffUs
        val clampedEnd = if (cutoff != null) min(cutoff, vEnd) else vEnd
        val all = ArrayList<RecordedTimelineSegment>(completedSegments.size + 1)
        all.addAll(completedSegments)
        if (clampedEnd > curSegStart) {
            all.add(
                RecordedTimelineSegment(
                    outputStartUs = segmentOutputStartUs,
                    sourceOffsetUs = curSegStart - sStart,
                    durationUs = clampedEnd - curSegStart,
                ),
            )
        }
        return all
    }

    /** Total output movie duration in microseconds after removing all cut flip gaps. */
    fun finalOutputDurationUs(): Long {
        val sStart = sessionStartUs ?: return 0L
        val vEnd = lastVideoEndUs ?: return 0L
        val cutoff = cutoffUs
        val clampedEnd = if (cutoff != null) min(cutoff, vEnd) else vEnd
        return max(0L, (clampedEnd - removedTimeUs) - sStart)
    }

    /** Validates whether a finalized recording has valid video frames and (when required) audio samples. */
    fun validateForFinish(hasAudioTrack: Boolean = true): FinishValidationResult {
        val duration = finalOutputDurationUs()
        if (sessionStartUs == null || lastVideoEndUs == null || duration <= 0L) {
            return FinishValidationResult(
                status = FinishValidationStatus.NO_FRAMES,
                outputDurationUs = 0L,
                segments = emptyList(),
            )
        }
        if (hasAudioTrack && lastAudioOutputUs == null) {
            return FinishValidationResult(
                status = FinishValidationStatus.NO_AUDIO,
                outputDurationUs = duration,
                segments = emptyList(),
            )
        }
        return FinishValidationResult(
            status = FinishValidationStatus.VALID,
            outputDurationUs = duration,
            segments = recordedSegments(),
        )
    }

    /** Resets all state for a new recording session. */
    fun reset() {
        pressedAtUs = null
        cutoffUs = null
        observedVideoUs = null
        observedAudioUs = null
        sessionStartUs = null
        lastVideoTimeUs = null
        lastVideoEndUs = null
        observedFrameDurationUs = DEFAULT_FRAME_DURATION_US
        segmentStartUs = null
        segmentOutputStartUs = 0L
        completedSegments.clear()
        removedTimeUs = 0L
        pendingAudio.clear()
        lastAudioOutputUs = null
    }

    private fun flushAudioInternal(): List<FlushedAudioSample> {
        val curSegStart = segmentStartUs ?: return emptyList()
        val vEnd = lastVideoEndUs ?: return emptyList()
        val cutoff = cutoffUs
        val endBound = if (cutoff != null) min(cutoff, vEnd) else vEnd
        if (pendingAudio.isEmpty()) return emptyList()

        val flushed = mutableListOf<FlushedAudioSample>()
        while (pendingAudio.isNotEmpty() && pendingAudio.first().presentationTimeUs < endBound) {
            val sample = pendingAudio.removeFirst()
            val time = sample.presentationTimeUs
            if (time < curSegStart) continue
            val outputTime = time - removedTimeUs
            val prevAudio = lastAudioOutputUs
            if (prevAudio != null && outputTime <= prevAudio) continue
            lastAudioOutputUs = outputTime
            flushed.add(
                FlushedAudioSample(
                    payloadId = sample.payloadId,
                    sourcePresentationTimeUs = time,
                    outputPresentationTimeUs = outputTime,
                ),
            )
        }
        return flushed
    }

    companion object {
        const val MAX_DURATION_US: Long = Constants.MAX_VIDEO_DURATION_MS * 1_000L
        const val FLIP_GAP_THRESHOLD_US: Long = 80_000L // 80ms
        const val STABILIZATION_DRAIN_MS: Long = 500L
        const val MAX_PENDING_AUDIO_WINDOW_US: Long = 900_000L // 0.90s
        const val DEFAULT_FRAME_DURATION_US: Long = 33_333L // ~30 fps
        private const val MIN_OBSERVED_FRAME_DURATION_US: Long = 8_000L // 0.008s
        private const val MAX_OBSERVED_FRAME_DURATION_US: Long = 70_000L // 0.07s
        private const val MAX_SAMPLE_DURATION_US: Long = 100_000L // 0.10s
    }
}

/**
 * Pure 10-second recording timer & warning countdown scheduler.
 *
 * Enforces:
 * - Hard maximum duration of [Constants.MAX_VIDEO_DURATION_MS] (`10_000ms`).
 * - Exact warning tick schedule starting at [Constants.VIDEO_COUNTDOWN_WARNING_START_MS] (`7_000ms`):
 *   fires once at `7_000ms`, `8_000ms`, and `9_000ms` for `HapticCue.RECORDING_ENDING`.
 */
class RecordingCountdownTracker(
    val startedAtMs: Long,
    val maxDurationMs: Long = Constants.MAX_VIDEO_DURATION_MS,
    val warningTickThresholdsMs: List<Long> = DEFAULT_WARNING_THRESHOLDS_MS,
) {
    private val emittedTicks = mutableSetOf<Long>()
    private val sortedThresholds = warningTickThresholdsMs.filter { it in 1L until maxDurationMs }.sorted()

    fun elapsedMs(nowMs: Long): Long = (nowMs - startedAtMs).coerceIn(0L, maxDurationMs)

    fun remainingMs(nowMs: Long): Long = (maxDurationMs - elapsedMs(nowMs)).coerceAtLeast(0L)

    fun progressFraction(nowMs: Long): Float {
        if (maxDurationMs <= 0L) return 1f
        return (elapsedMs(nowMs).toFloat() / maxDurationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun isExpired(nowMs: Long): Boolean = (nowMs - startedAtMs) >= maxDurationMs

    /**
     * Returns any warning thresholds (in ms, e.g. 7000, 8000, 9000) newly crossed by [elapsedMs].
     * Each threshold is emitted at most once in strictly ascending order.
     */
    fun consumeWarningTicks(elapsedMs: Long): List<Long> {
        val triggered = mutableListOf<Long>()
        for (threshold in sortedThresholds) {
            if (elapsedMs >= threshold && emittedTicks.add(threshold)) {
                triggered.add(threshold)
            }
        }
        return triggered
    }

    /**
     * Returns the delay in ms until the next warning tick or [maxDurationMs] cutoff,
     * or `null` if recording has already reached [maxDurationMs].
     */
    fun nextTickDelayMs(elapsedMs: Long): Long? {
        if (elapsedMs >= maxDurationMs) return null
        val nextThreshold = sortedThresholds.firstOrNull { it > elapsedMs && it !in emittedTicks }
        val nextTarget = nextThreshold ?: maxDurationMs
        return (nextTarget - elapsedMs).coerceAtLeast(1L)
    }

    companion object {
        val DEFAULT_WARNING_THRESHOLDS_MS: List<Long> = listOf(
            Constants.VIDEO_COUNTDOWN_WARNING_START_MS,        // 7_000ms (3s remaining)
            Constants.VIDEO_COUNTDOWN_WARNING_START_MS + 1000L, // 8_000ms (2s remaining)
            Constants.VIDEO_COUNTDOWN_WARNING_START_MS + 2000L, // 9_000ms (1s remaining)
        )
    }
}
