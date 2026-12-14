package com.joeblau.flashpaper.core.haptics

import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlin.math.roundToInt

/**
 * Pure-Kotlin representation of Android's `VibrationEffect.Composition` hardware primitives.
 *
 * Each primitive declares the minimum Android API level where its constant exists so
 * [AndroidVibratorActuator] can safely check both OS version and device hardware support
 * before composing effects, while keeping all cue specifications JVM-testable.
 */
enum class HapticPrimitive(val minApiLevel: Int) {
    CLICK(minApiLevel = 30),
    TICK(minApiLevel = 30),
    QUICK_RISE(minApiLevel = 30),
    SLOW_RISE(minApiLevel = 30),
    QUICK_FALL(minApiLevel = 30),
    THUD(minApiLevel = 31),
    SPIN(minApiLevel = 31),
    LOW_TICK(minApiLevel = 31),
}

/**
 * A single primitive entry in a `VibrationEffect.Composition` sequence.
 *
 * @property primitive Hardware primitive type.
 * @property scale Normalized intensity scale in `(0.0, 1.0]`.
 * @property delayMs Delay in milliseconds before triggering this primitive (`>= 0`).
 */
data class PrimitiveStep(
    val primitive: HapticPrimitive,
    val scale: Float,
    val delayMs: Int = 0,
) {
    init {
        require(scale.isFinite() && scale > 0.0f && scale <= 1.0f) {
            "Primitive scale must be finite and in (0.0, 1.0], was $scale"
        }
        require(delayMs >= 0) {
            "Primitive delayMs must be >= 0, was $delayMs"
        }
    }
}

/**
 * A single timing/amplitude segment for `VibrationEffect.createOneShot` (single segment)
 * or `VibrationEffect.createWaveform` (multi-segment) fallback playback.
 *
 * @property durationMs Segment duration in milliseconds (`> 0`).
 * @property amplitude Vibration amplitude in `0..255` (`0` = pause/motor off, `1..255` = active).
 */
data class WaveformSegment(
    val durationMs: Long,
    val amplitude: Int,
) {
    init {
        require(durationMs > 0L) {
            "Waveform segment durationMs must be > 0, was $durationMs"
        }
        require(amplitude in 0..255) {
            "Waveform segment amplitude must be in 0..255, was $amplitude"
        }
    }

    val isActive: Boolean
        get() = amplitude > 0
}

/**
 * Pure-Kotlin hint for mapping each [HapticCue] to Android `View.performHapticFeedback`
 * (`HapticFeedbackConstants`) when a View-level fallback is requested.
 */
enum class ViewFeedbackHint {
    CLICK,
    CLOCK_TICK,
    CONFIRM,
    REJECT,
    CONTEXT_CLICK,
    GESTURE_START,
    GESTURE_END,
    LONG_PRESS,
}

/**
 * Complete hardware-agnostic tactile specification for a [HapticCue].
 *
 * @property cue The shared [HapticCue] identifier from `:core:model`.
 * @property primitives Preferred `VibrationEffect.Composition` primitive sequence (API 30+/31+).
 * @property waveform Fallback `createOneShot` / `createWaveform` timing & amplitude profile (API 29+).
 * @property isRecordingSafe True for camera/video capture cues that must remain tactile during
 *   active microphone recording (1:1 parity with iOS `allowHapticsAndSystemSoundsDuringRecording`).
 * @property viewFeedbackHint Fallback hint for `View.performHapticFeedback`.
 * @property appleReference Traceability note linking back to `apple/Flashpaper/Types/World/Haptics.swift`.
 */
data class HapticPatternSpec(
    val cue: HapticCue,
    val primitives: List<PrimitiveStep>,
    val waveform: List<WaveformSegment>,
    val isRecordingSafe: Boolean,
    val viewFeedbackHint: ViewFeedbackHint,
    val appleReference: String,
) {
    init {
        require(primitives.isNotEmpty()) {
            "HapticPatternSpec for $cue must define at least one composition primitive"
        }
        require(waveform.isNotEmpty()) {
            "HapticPatternSpec for $cue must define at least one waveform segment"
        }
        require(waveform.any { it.isActive }) {
            "HapticPatternSpec for $cue must define at least one non-zero amplitude segment"
        }
    }

    val totalDurationMs: Long
        get() = waveform.sumOf { it.durationMs }

    val activeDurationMs: Long
        get() = waveform.filter { it.isActive }.sumOf { it.durationMs }

    val peakAmplitude: Int
        get() = waveform.maxOf { it.amplitude }

    val peakPrimitiveScale: Float
        get() = primitives.maxOf { it.scale }

    val isSingleShot: Boolean
        get() = waveform.size == 1 && waveform[0].isActive

    /**
     * Returns a copy of this spec with primitive scales and active waveform amplitudes scaled by
     * [intensityScale] (clamped to `[MIN_INTENSITY_SCALE, 1.0]`).
     */
    fun scaled(intensityScale: Float): HapticPatternSpec {
        val safeScale = if (intensityScale.isFinite()) {
            intensityScale.coerceIn(MIN_INTENSITY_SCALE, 1.0f)
        } else {
            1.0f
        }
        return copy(
            primitives = primitives.map { step ->
                step.copy(scale = (step.scale * safeScale).coerceIn(MIN_INTENSITY_SCALE, 1.0f))
            },
            waveform = waveform.map { seg ->
                if (!seg.isActive) {
                    seg
                } else {
                    seg.copy(amplitude = (seg.amplitude * safeScale).roundToInt().coerceIn(1, 255))
                }
            },
        )
    }

    companion object {
        const val MIN_INTENSITY_SCALE: Float = 0.05f
    }
}

/**
 * Exhaustive 1:1 registry mapping all 17 [HapticCue] values to tactile specifications derived from
 * `apple/Flashpaper/Types/World/Haptics.swift`, `FlashpaperLaunchView.swift`,
 * `PlaybackCardStack.swift`, `AVCaptureSession+Extensions.swift`, and
 * `ProximityPairingViewController.swift`.
 */
object HapticCueRegistry {

    /**
     * Core video-recording lifecycle cues that must always stay tactile while recording audio.
     */
    val recordingLifecycleCues: Set<HapticCue> = setOf(
        HapticCue.RECORDING_STARTED,
        HapticCue.RECORDING_ENDING,
        HapticCue.RECORDING_STOPPED,
    )

    val specs: Map<HapticCue, HapticPatternSpec> = HapticCue.entries.associateWith { cue ->
        buildSpec(cue)
    }

    val recordingSafeCues: Set<HapticCue> = specs.values
        .filter { it.isRecordingSafe }
        .mapTo(LinkedHashSet()) { it.cue }

    fun specFor(cue: HapticCue): HapticPatternSpec =
        specs.getValue(cue)

    private fun buildSpec(cue: HapticCue): HapticPatternSpec = when (cue) {
        HapticCue.TAP -> HapticPatternSpec(
            cue = HapticCue.TAP,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.TICK, scale = 0.55f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 14L, amplitude = 140),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CLICK,
            appleReference = "Haptics.Cue.tap -> light.impactOccurred(intensity: 0.55)",
        )

        HapticCue.SELECTION -> HapticPatternSpec(
            cue = HapticCue.SELECTION,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.TICK, scale = 0.40f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 10L, amplitude = 102),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CLOCK_TICK,
            appleReference = "Haptics.Cue.selection -> selection.selectionChanged()",
        )

        HapticCue.SUCCESS -> HapticPatternSpec(
            cue = HapticCue.SUCCESS,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.TICK, scale = 0.55f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.90f, delayMs = 65),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 16L, amplitude = 140),
                WaveformSegment(durationMs = 60L, amplitude = 0),
                WaveformSegment(durationMs = 24L, amplitude = 230),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CONFIRM,
            appleReference = "Haptics.Cue.success -> notification.notificationOccurred(.success)",
        )

        HapticCue.WARNING -> HapticPatternSpec(
            cue = HapticCue.WARNING,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.THUD, scale = 0.78f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = 0.62f, delayMs = 95),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 28L, amplitude = 200),
                WaveformSegment(durationMs = 90L, amplitude = 0),
                WaveformSegment(durationMs = 22L, amplitude = 158),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.REJECT,
            appleReference = "Haptics.Cue.warning -> notification.notificationOccurred(.warning)",
        )

        HapticCue.ERROR -> HapticPatternSpec(
            cue = HapticCue.ERROR,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.80f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.80f, delayMs = 50),
                PrimitiveStep(HapticPrimitive.THUD, scale = 1.00f, delayMs = 55),
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = 0.70f, delayMs = 60),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 20L, amplitude = 204),
                WaveformSegment(durationMs = 45L, amplitude = 0),
                WaveformSegment(durationMs = 20L, amplitude = 204),
                WaveformSegment(durationMs = 50L, amplitude = 0),
                WaveformSegment(durationMs = 36L, amplitude = 255),
                WaveformSegment(durationMs = 50L, amplitude = 0),
                WaveformSegment(durationMs = 18L, amplitude = 178),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.REJECT,
            appleReference = "Haptics.Cue.error -> notification.notificationOccurred(.error)",
        )

        HapticCue.CANCEL -> HapticPatternSpec(
            cue = HapticCue.CANCEL,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = 0.70f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 22L, amplitude = 178),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.GESTURE_END,
            appleReference = "Haptics.Cue.cancel -> soft.impactOccurred(intensity: 0.70)",
        )

        HapticCue.SHUTTER -> HapticPatternSpec(
            cue = HapticCue.SHUTTER,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.85f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 18L, amplitude = 217),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.CONTEXT_CLICK,
            appleReference = "Haptics.Cue.shutter -> rigid.impactOccurred(intensity: 0.85)",
        )

        HapticCue.RECORDING_STARTED -> HapticPatternSpec(
            cue = HapticCue.RECORDING_STARTED,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.QUICK_RISE, scale = 0.85f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.CLICK, scale = 1.00f, delayMs = 25),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 22L, amplitude = 190),
                WaveformSegment(durationMs = 20L, amplitude = 0),
                WaveformSegment(durationMs = 26L, amplitude = 255),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.GESTURE_START,
            appleReference = "Haptics.Cue.recordingStarted -> medium.impactOccurred(intensity: 1.0)",
        )

        HapticCue.RECORDING_ENDING -> HapticPatternSpec(
            cue = HapticCue.RECORDING_ENDING,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.TICK, scale = 0.45f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 12L, amplitude = 115),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.CLOCK_TICK,
            appleReference = "Haptics.Cue.recordingEnding -> light.impactOccurred(intensity: 0.45)",
        )

        HapticCue.RECORDING_STOPPED -> HapticPatternSpec(
            cue = HapticCue.RECORDING_STOPPED,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.65f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = 0.50f, delayMs = 35),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 18L, amplitude = 166),
                WaveformSegment(durationMs = 30L, amplitude = 0),
                WaveformSegment(durationMs = 16L, amplitude = 128),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.GESTURE_END,
            appleReference = "Haptics.Cue.recordingStopped -> rigid.impactOccurred(intensity: 0.65)",
        )

        HapticCue.CAMERA_FLIP -> HapticPatternSpec(
            cue = HapticCue.CAMERA_FLIP,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.SPIN, scale = 0.55f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.55f, delayMs = 30),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 16L, amplitude = 120),
                WaveformSegment(durationMs = 28L, amplitude = 0),
                WaveformSegment(durationMs = 14L, amplitude = 140),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.CONTEXT_CLICK,
            appleReference = "Camera lens flip -> light.impactOccurred(intensity: 0.55) during active capture session",
        )

        HapticCue.ZOOM_PRESET -> HapticPatternSpec(
            cue = HapticCue.ZOOM_PRESET,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.TICK, scale = 0.50f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 10L, amplitude = 128),
            ),
            isRecordingSafe = true,
            viewFeedbackHint = ViewFeedbackHint.CLOCK_TICK,
            appleReference = "AVCaptureSession zoom preset -> selection.selectionChanged()",
        )

        HapticCue.CARD_THRESHOLD -> HapticPatternSpec(
            cue = HapticCue.CARD_THRESHOLD,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.55f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 14L, amplitude = 140),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.GESTURE_START,
            appleReference = "Haptics.Cue.threshold -> rigid.impactOccurred(intensity: 0.55)",
        )

        HapticCue.CARD_DISMISSED -> HapticPatternSpec(
            cue = HapticCue.CARD_DISMISSED,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.THUD, scale = 0.85f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 24L, amplitude = 217),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.GESTURE_END,
            appleReference = "Haptics.Cue.flick -> medium.impactOccurred(intensity: 0.85)",
        )

        HapticCue.HEART_SAVED -> HapticPatternSpec(
            cue = HapticCue.HEART_SAVED,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.QUICK_RISE, scale = 0.60f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.CLICK, scale = 0.85f, delayMs = 55),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 18L, amplitude = 153),
                WaveformSegment(durationMs = 50L, amplitude = 0),
                WaveformSegment(durationMs = 22L, amplitude = 217),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CONFIRM,
            appleReference = "PlaybackViewController favorite save -> notification(.success) warm double beat",
        )

        HapticCue.BURN_IGNITE -> HapticPatternSpec(
            cue = HapticCue.BURN_IGNITE,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.QUICK_RISE, scale = 0.68f, delayMs = 0),
                PrimitiveStep(HapticPrimitive.THUD, scale = 0.65f, delayMs = 20),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 22L, amplitude = 173),
                WaveformSegment(durationMs = 15L, amplitude = 0),
                WaveformSegment(durationMs = 28L, amplitude = 166),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.LONG_PRESS,
            appleReference = "Haptics.Cue.paperIgnition (medium 0.65) + FlashpaperFeedback ignition (0.68)",
        )

        HapticCue.PAIRING_PROXIMITY_PULSE -> HapticPatternSpec(
            cue = HapticCue.PAIRING_PROXIMITY_PULSE,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = 0.72f, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(durationMs = 20L, amplitude = 184),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CLICK,
            appleReference = "ProximityPairingViewController softHaptic.impactOccurred(0.55 / 0.90)",
        )
    }
}

/**
 * Physical phases of the Flashpaper paper-burn haptic sequence, mirroring Apple's
 * `FlashpaperFeedback.pattern()` in `FlashpaperLaunchView.swift`.
 */
enum class BurnPhase {
    IGNITION,
    CRACKLE,
    EMBER_FADEOUT,
}

/**
 * A single timed haptic pulse inside the paper-burn crescendo sequence.
 *
 * @property offsetMs Start timestamp relative to sequence start (`>= 0`).
 * @property pulseDurationMs Fallback one-shot duration in milliseconds (`> 0`).
 * @property intensity Normalized tactile strength in `(0.0, 1.0]`.
 * @property amplitude Quantized Android vibration amplitude in `1..255`.
 * @property primitive Preferred `VibrationEffect.Composition` primitive for this keyframe.
 * @property phase Burn phase ([BurnPhase.IGNITION], [BurnPhase.CRACKLE], [BurnPhase.EMBER_FADEOUT]).
 */
data class BurnKeyframe(
    val offsetMs: Long,
    val pulseDurationMs: Long,
    val intensity: Float,
    val amplitude: Int,
    val primitive: HapticPrimitive,
    val phase: BurnPhase,
) {
    init {
        require(offsetMs >= 0L) { "offsetMs must be >= 0, was $offsetMs" }
        require(pulseDurationMs > 0L) { "pulseDurationMs must be > 0, was $pulseDurationMs" }
        require(intensity.isFinite() && intensity > 0.0f && intensity <= 1.0f) {
            "intensity must be finite and in (0.0, 1.0], was $intensity"
        }
        require(amplitude in 1..255) { "amplitude must be in 1..255, was $amplitude" }
    }
}

/**
 * Pure-Kotlin planner translating Apple's 0.78s `CHHapticParameterCurve` burn profile
 * (`FlashpaperLaunchView.swift:19-41`) into strictly ordered, non-overlapping [BurnKeyframe]s
 * scaled to any requested burn duration.
 */
object BurnSequencePlanner {

    /**
     * Exact default haptic burn duration from Apple's `FlashpaperFeedback.pattern()` (`0.78s`).
     */
    const val DEFAULT_BURN_DURATION_MS: Long = 780L

    /**
     * Accelerated card dissolve duration from Apple's `FlashpaperCardDissolve.duration` (`0.52s`).
     */
    const val CARD_DISSOLVE_DURATION_MS: Long = 520L

    /**
     * Full launch burn shader duration from Apple's `FlashpaperRenderer.duration` (`1.26s`).
     */
    const val LAUNCH_SHADER_DURATION_MS: Long = 1_260L

    /**
     * Minimum duration that supports the full 9-keyframe ignition -> crackle -> ember fade-out curve.
     */
    const val MIN_FULL_SEQUENCE_DURATION_MS: Long = 120L

    private const val IGNITION_INTENSITY: Float = 0.68f

    private data class NormalizedBurnPoint(
        val fraction: Double,
        val basePulseMs: Long,
        val intensity: Float,
        val primitive: HapticPrimitive,
        val phase: BurnPhase,
    )

    // Derived 1:1 from FlashpaperFeedback.pattern() control points over 0.00..0.78s:
    // Ignition transient (0.68) -> rumble surge (0.95) -> ripple (0.82) -> crescendo peak (1.00)
    // -> crackle trough (0.76) -> second surge (0.96) -> trailing edge (0.80) -> ember fade to 0.
    private val CURVE_TEMPLATE: List<NormalizedBurnPoint> = listOf(
        NormalizedBurnPoint(0.000, 26L, 0.68f, HapticPrimitive.QUICK_RISE, BurnPhase.IGNITION),
        NormalizedBurnPoint(0.077, 34L, 0.74f, HapticPrimitive.THUD, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.154, 30L, 0.64f, HapticPrimitive.SPIN, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.295, 42L, 0.94f, HapticPrimitive.THUD, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.487, 32L, 0.66f, HapticPrimitive.SPIN, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.641, 38L, 0.88f, HapticPrimitive.THUD, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.782, 26L, 0.60f, HapticPrimitive.LOW_TICK, BurnPhase.CRACKLE),
        NormalizedBurnPoint(0.846, 20L, 0.46f, HapticPrimitive.LOW_TICK, BurnPhase.EMBER_FADEOUT),
        NormalizedBurnPoint(0.936, 14L, 0.24f, HapticPrimitive.TICK, BurnPhase.EMBER_FADEOUT),
    )

    fun buildKeyframes(durationMs: Long): List<BurnKeyframe> {
        if (durationMs <= 0L) return emptyList()

        if (durationMs < MIN_FULL_SEQUENCE_DURATION_MS) {
            return listOf(
                BurnKeyframe(
                    offsetMs = 0L,
                    pulseDurationMs = durationMs.coerceAtMost(28L),
                    intensity = IGNITION_INTENSITY,
                    amplitude = intensityToAmplitude(IGNITION_INTENSITY),
                    primitive = HapticPrimitive.QUICK_RISE,
                    phase = BurnPhase.IGNITION,
                ),
            )
        }

        val pulseScale = (durationMs.toDouble() / DEFAULT_BURN_DURATION_MS.toDouble())
            .coerceIn(0.4, 1.5)

        val rawOffsets = LongArray(CURVE_TEMPLATE.size) { index ->
            (CURVE_TEMPLATE[index].fraction * durationMs).roundToInt().toLong()
                .coerceIn(0L, durationMs - 1L)
        }
        // Guarantee strictly ascending offsets even at tight durations.
        for (i in 1 until rawOffsets.size) {
            if (rawOffsets[i] <= rawOffsets[i - 1]) {
                rawOffsets[i] = (rawOffsets[i - 1] + 1L).coerceAtMost(durationMs - 1L)
            }
        }

        return CURVE_TEMPLATE.mapIndexed { index, point ->
            val offset = rawOffsets[index]
            val nextBoundary = if (index + 1 < rawOffsets.size) rawOffsets[index + 1] else durationMs
            val availableGap = (nextBoundary - offset).coerceAtLeast(1L)
            val maxNonOverlappingPulse = if (availableGap > 2L) availableGap - 2L else availableGap
            val scaledPulse = (point.basePulseMs * pulseScale).roundToInt().toLong()
                .coerceIn(1L, maxNonOverlappingPulse)

            BurnKeyframe(
                offsetMs = offset,
                pulseDurationMs = scaledPulse,
                intensity = point.intensity,
                amplitude = intensityToAmplitude(point.intensity),
                primitive = point.primitive,
                phase = point.phase,
            )
        }
    }

    internal fun intensityToAmplitude(intensity: Float): Int =
        (intensity.coerceIn(0.05f, 1.0f) * 255.0f).roundToInt().coerceIn(1, 255)
}

/**
 * 1:1 mirror of Apple's `Haptics.confirm(_ succeeded: Bool)`.
 */
fun HapticsEngine.confirm(succeeded: Boolean) {
    play(if (succeeded) HapticCue.SUCCESS else HapticCue.ERROR)
}

/**
 * Triggers the standard 780ms Flashpaper launch burn haptic sequence.
 */
fun HapticsEngine.playDefaultBurnSequence() {
    playBurnSequence(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
}
