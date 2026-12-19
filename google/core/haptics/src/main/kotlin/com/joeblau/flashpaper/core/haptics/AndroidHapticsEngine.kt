package com.joeblau.flashpaper.core.haptics

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Low-level hardware dispatch contract separating Android `VibratorManager`/`Vibrator` APIs
 * from [AndroidHapticsEngine]'s state machine, foreground gating, and coroutine burn sequencer.
 */
interface HapticActuator {
    val hasHardwareVibrator: Boolean
    fun playPattern(spec: HapticPatternSpec)
    fun playBurnKeyframe(keyframe: BurnKeyframe)
    fun playOneShot(durationMs: Long, amplitude: Int, isRecordingSafe: Boolean)
    fun cancel()
}

/**
 * Production Android [HapticActuator] supporting API 29 through API 36:
 * - Resolves [VibratorManager.getDefaultVibrator] on API 31+ with [Context.VIBRATOR_SERVICE]
 *   fallback on API 29–30.
 * - Caches `hasHardwareVibrator`, `hasAmplitudeControl`, per-primitive hardware support booleans
 *   (queried once via a single batched `arePrimitivesSupported` IPC), pre-built
 *   [VibrationAttributes]/[AudioAttributes], and pre-built [VibrationEffect]s for all 17 static
 *   [HapticCue]s.
 * - Dispatches every real Android `vibrator.vibrate(...)` and `vibrator.cancel()` Binder IPC onto
 *   a dedicated single-threaded background dispatcher (`Dispatchers.Default.limitedParallelism(1)`)
 *   so tactile cues never stall the UI thread.
 */
class AndroidVibratorActuator internal constructor(
    context: Context,
    private val dispatchScope: CoroutineScope,
) : HapticActuator {

    constructor(context: Context) : this(
        context = context,
        dispatchScope = defaultVibrationScope,
    )

    private val vibrator: Vibrator? = resolveVibrator(context.applicationContext ?: context)

    private val cachedHasHardwareVibrator: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            vibrator?.hasVibrator() == true
        } catch (_: RuntimeException) {
            false
        }
    }

    private val cachedHasAmplitudeControl: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            vibrator?.hasAmplitudeControl() == true
        } catch (_: RuntimeException) {
            false
        }
    }

    private val primitiveSupport: BooleanArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val entries = HapticPrimitive.entries
        val result = BooleanArray(entries.size)
        val activeVibrator = vibrator ?: return@lazy result
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !cachedHasHardwareVibrator) {
            return@lazy result
        }
        val sdkInt = Build.VERSION.SDK_INT
        val eligibleOrdinals = IntArray(entries.size)
        val eligibleAndroidIds = IntArray(entries.size)
        var eligibleCount = 0
        for (i in entries.indices) {
            val primitive = entries[i]
            if (sdkInt >= primitive.minApiLevel) {
                val androidId = toAndroidPrimitiveId(primitive)
                if (androidId != null) {
                    eligibleOrdinals[eligibleCount] = i
                    eligibleAndroidIds[eligibleCount] = androidId
                    eligibleCount += 1
                }
            }
        }
        if (eligibleCount == 0) return@lazy result
        val queryIds = if (eligibleCount == eligibleAndroidIds.size) {
            eligibleAndroidIds
        } else {
            eligibleAndroidIds.copyOf(eligibleCount)
        }
        val supported = try {
            activeVibrator.arePrimitivesSupported(*queryIds)
        } catch (_: RuntimeException) {
            null
        }
        if (supported != null && supported.size == eligibleCount) {
            for (i in 0 until eligibleCount) {
                result[eligibleOrdinals[i]] = supported[i]
            }
        }
        result
    }

    private val staticCueEffects: Array<VibrationEffect?> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val entries = HapticCue.entries
        if (vibrator == null || !cachedHasHardwareVibrator) {
            arrayOfNulls(entries.size)
        } else {
            Array(entries.size) { index ->
                buildPatternEffect(HapticCueRegistry.specFor(entries[index]))
            }
        }
    }

    init {
        if (vibrator != null) {
            dispatchScope.launch {
                if (cachedHasHardwareVibrator) {
                    // Warm hardware capability caches and all 17 static VibrationEffects off main thread.
                    cachedHasAmplitudeControl
                    primitiveSupport
                    staticCueEffects
                }
            }
        }
    }

    override val hasHardwareVibrator: Boolean
        get() = cachedHasHardwareVibrator

    override fun playPattern(spec: HapticPatternSpec) {
        val activeVibrator = vibrator ?: return
        dispatchScope.launch {
            if (!cachedHasHardwareVibrator) return@launch
            val effect = if (spec === HapticCueRegistry.specFor(spec.cue)) {
                staticCueEffects[spec.cue.ordinal]
            } else {
                buildPatternEffect(spec)
            } ?: return@launch
            dispatchEffect(activeVibrator, effect)
        }
    }

    override fun playBurnKeyframe(keyframe: BurnKeyframe) {
        val activeVibrator = vibrator ?: return
        dispatchScope.launch {
            if (!cachedHasHardwareVibrator) return@launch
            val effect = buildSinglePrimitiveEffect(
                primitive = keyframe.primitive,
                scale = keyframe.intensity,
            ) ?: buildOneShotEffect(
                durationMs = keyframe.pulseDurationMs,
                amplitude = keyframe.amplitude,
            )
            dispatchEffect(activeVibrator, effect)
        }
    }

    override fun playOneShot(durationMs: Long, amplitude: Int, isRecordingSafe: Boolean) {
        val activeVibrator = vibrator ?: return
        val safeDuration = durationMs.coerceAtLeast(1L)
        val safeAmplitude = amplitude.coerceIn(1, 255)
        dispatchScope.launch {
            if (!cachedHasHardwareVibrator) return@launch
            val effect = buildOneShotEffect(
                durationMs = safeDuration,
                amplitude = safeAmplitude,
            )
            dispatchEffect(activeVibrator, effect)
        }
    }

    override fun cancel() {
        val activeVibrator = vibrator ?: return
        dispatchScope.launch {
            try {
                activeVibrator.cancel()
            } catch (_: SecurityException) {
                // Ignore on restricted environments lacking VIBRATE permission.
            } catch (_: RuntimeException) {
                // Ignore OEM vibrator binder errors.
            }
        }
    }

    private fun buildPatternEffect(spec: HapticPatternSpec): VibrationEffect? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val composed = tryBuildCompositionEffect(spec.primitives)
            if (composed != null) return composed
        }
        return buildWaveformFallbackEffect(spec.waveform)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun tryBuildCompositionEffect(
        steps: List<PrimitiveStep>,
    ): VibrationEffect? {
        val sdkInt = Build.VERSION.SDK_INT
        val support = primitiveSupport
        for (i in steps.indices) {
            val primitive = steps[i].primitive
            if (sdkInt < primitive.minApiLevel || !support[primitive.ordinal]) return null
        }

        val composition = VibrationEffect.startComposition()
        for (i in steps.indices) {
            val step = steps[i]
            val androidId = toAndroidPrimitiveId(step.primitive) ?: return null
            composition.addPrimitive(
                androidId,
                step.scale.coerceIn(HapticPatternSpec.MIN_INTENSITY_SCALE, 1.0f),
                step.delayMs.coerceAtLeast(0),
            )
        }
        return composition.compose()
    }

    private fun buildSinglePrimitiveEffect(
        primitive: HapticPrimitive,
        scale: Float,
    ): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (Build.VERSION.SDK_INT < primitive.minApiLevel) return null
        if (!primitiveSupport[primitive.ordinal]) return null
        val androidId = toAndroidPrimitiveId(primitive) ?: return null
        return VibrationEffect.startComposition()
            .addPrimitive(androidId, scale.coerceIn(HapticPatternSpec.MIN_INTENSITY_SCALE, 1.0f), 0)
            .compose()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun toAndroidPrimitiveId(primitive: HapticPrimitive): Int? = when (primitive) {
        HapticPrimitive.CLICK -> VibrationEffect.Composition.PRIMITIVE_CLICK
        HapticPrimitive.TICK -> VibrationEffect.Composition.PRIMITIVE_TICK
        HapticPrimitive.QUICK_RISE -> VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
        HapticPrimitive.SLOW_RISE -> VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
        HapticPrimitive.QUICK_FALL -> VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
        HapticPrimitive.THUD -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibrationEffect.Composition.PRIMITIVE_THUD
        } else {
            null
        }
        HapticPrimitive.SPIN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibrationEffect.Composition.PRIMITIVE_SPIN
        } else {
            null
        }
        HapticPrimitive.LOW_TICK -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK
        } else {
            null
        }
    }

    private fun buildWaveformFallbackEffect(
        segments: List<WaveformSegment>,
    ): VibrationEffect? {
        if (segments.isEmpty()) return null
        if (segments.size == 1) {
            val seg = segments[0]
            if (!seg.isActive) return null
            return buildOneShotEffect(seg.durationMs, seg.amplitude)
        }

        val hasAmplitudeControl = cachedHasAmplitudeControl
        val timings = LongArray(segments.size) { index ->
            segments[index].durationMs.coerceAtLeast(1L)
        }
        val amplitudes = IntArray(segments.size) { index ->
            val raw = segments[index].amplitude
            when {
                raw <= 0 -> 0
                hasAmplitudeControl -> raw.coerceIn(1, 255)
                else -> VibrationEffect.DEFAULT_AMPLITUDE
            }
        }
        return VibrationEffect.createWaveform(timings, amplitudes, -1)
    }

    private fun buildOneShotEffect(
        durationMs: Long,
        amplitude: Int,
    ): VibrationEffect {
        val resolvedAmplitude = if (cachedHasAmplitudeControl) {
            amplitude.coerceIn(1, 255)
        } else {
            VibrationEffect.DEFAULT_AMPLITUDE
        }
        return VibrationEffect.createOneShot(durationMs.coerceAtLeast(1L), resolvedAmplitude)
    }

    private fun dispatchEffect(vibrator: Vibrator, effect: VibrationEffect) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attributes = cachedVibrationAttributes
                if (attributes != null) {
                    vibrator.vibrate(effect, attributes)
                } else {
                    vibrator.vibrate(effect)
                }
            } else {
                @Suppress("DEPRECATION")
                val audioAttributes = cachedAudioAttributes
                if (audioAttributes != null) {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect, audioAttributes)
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect)
                }
            }
        } catch (_: SecurityException) {
            // Gracefully no-op if VIBRATE permission is absent in an isolated test host.
        } catch (_: RuntimeException) {
            // Gracefully no-op if the device vibrator service rejects an effect.
        }
    }

    companion object {
        @OptIn(ExperimentalCoroutinesApi::class)
        private val vibrationDispatcher: CoroutineDispatcher =
            Dispatchers.Default.limitedParallelism(1)

        private val defaultVibrationScope: CoroutineScope =
            CoroutineScope(SupervisorJob() + vibrationDispatcher)

        private val cachedVibrationAttributes: VibrationAttributes? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build()
                }.getOrNull()
            } else {
                null
            }
        }

        @Suppress("DEPRECATION")
        private val cachedAudioAttributes: AudioAttributes? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .build()
                }.getOrNull()
            } else {
                null
            }
        }

        private fun resolveVibrator(context: Context): Vibrator? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    manager?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            } catch (_: RuntimeException) {
                null
            }
        }

        /**
         * Maps a [ViewFeedbackHint] to an Android [HapticFeedbackConstants] constant safe for
         * the current device API level.
         */
        fun toHapticFeedbackConstant(hint: ViewFeedbackHint): Int = when (hint) {
            ViewFeedbackHint.CLICK -> HapticFeedbackConstants.VIRTUAL_KEY
            ViewFeedbackHint.CLOCK_TICK -> HapticFeedbackConstants.CLOCK_TICK
            ViewFeedbackHint.CONFIRM -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.CONTEXT_CLICK
            }
            ViewFeedbackHint.REJECT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
            ViewFeedbackHint.CONTEXT_CLICK -> HapticFeedbackConstants.CONTEXT_CLICK
            ViewFeedbackHint.GESTURE_START -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.GESTURE_START
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            ViewFeedbackHint.GESTURE_END -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.GESTURE_END
            } else {
                HapticFeedbackConstants.KEYBOARD_RELEASE
            }
            ViewFeedbackHint.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
        }
    }
}

/**
 * Shared Flashpaper Android [HapticsEngine] implementation with 1:1 tactile parity for all 17
 * cues in `apple/Flashpaper/Types/World/Haptics.swift` and the hardware-timed burn sequence in
 * `FlashpaperLaunchView.swift`.
 *
 * Features:
 * - User toggle via [enabled] / [setEnabled].
 * - Foreground-active guard via [isForegroundActive] / [setForegroundActive] (mirroring Apple's
 *   `windowScene?.activationState == .foregroundActive` check).
 * - Full [HapticCueRegistry] dispatch through [HapticActuator] (`VibrationEffect.Composition` on
 *   supported hardware with `createOneShot`/`createWaveform` fallbacks and recording-safe
 *   `VibrationAttributes.USAGE_TOUCH`).
 * - Coroutine-driven, cleanly cancellable paper-burn sequence via [playBurnSequence] and
 *   [cancelBurnSequence].
 */
class AndroidHapticsEngine internal constructor(
    private val actuator: HapticActuator,
    externalScope: CoroutineScope? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    initiallyEnabled: Boolean = true,
    initiallyForegroundActive: Boolean = true,
) : HapticsEngine {

    constructor(
        context: Context,
        scope: CoroutineScope? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        initiallyEnabled: Boolean = true,
        initiallyForegroundActive: Boolean = false,
    ) : this(
        actuator = AndroidVibratorActuator(context.applicationContext ?: context),
        externalScope = scope,
        dispatcher = dispatcher,
        initiallyEnabled = initiallyEnabled,
        initiallyForegroundActive = initiallyForegroundActive,
    )

    private val _enabled = MutableStateFlow(initiallyEnabled)
    override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _isForegroundActive = MutableStateFlow(initiallyForegroundActive)
    val isForegroundActive: StateFlow<Boolean> = _isForegroundActive.asStateFlow()

    private val ownsScope: Boolean = externalScope == null
    private val scope: CoroutineScope = externalScope ?: CoroutineScope(SupervisorJob() + dispatcher)
    private val burnJobLock = Any()
    private var activeBurnJob: Job? = null

    /**
     * Enables or disables all haptic playback. Disabling immediately halts any active burn sequence.
     */
    override fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        if (!enabled) {
            cancelActiveBurnIfRunning()
        }
    }

    /**
     * Updates whether the host Activity/Window is currently foreground-active. Backgrounding
     * suppresses future cues and immediately halts any in-flight burn sequence.
     */
    fun setForegroundActive(active: Boolean) {
        _isForegroundActive.value = active
        if (!active) {
            cancelActiveBurnIfRunning()
        }
    }

    override fun play(cue: HapticCue) {
        if (!canPlayHaptics()) return
        val spec = HapticCueRegistry.specFor(cue)
        actuator.playPattern(spec)
    }

    /**
     * Plays [cue] scaled by [intensityScale] in `[0.05, 1.0]`, useful for progressive gestures.
     */
    fun playScaled(cue: HapticCue, intensityScale: Float) {
        if (!canPlayHaptics()) return
        val spec = HapticCueRegistry.specFor(cue).scaled(intensityScale)
        actuator.playPattern(spec)
    }

    /**
     * Plays a continuous card-drag tick matching Apple's `Haptics.Cue.drag(intensity)`
     * (`soft.impactOccurred(intensity:)` with `0.08 + step * 0.07` in `PlaybackCardStack.swift`).
     */
    fun playDragTick(intensity: Float) {
        if (!canPlayHaptics()) return
        val clamped = if (intensity.isFinite()) intensity.coerceIn(0.08f, 1.0f) else 0.30f
        val spec = HapticPatternSpec(
            cue = HapticCue.CARD_THRESHOLD,
            primitives = listOf(
                PrimitiveStep(HapticPrimitive.LOW_TICK, scale = clamped, delayMs = 0),
            ),
            waveform = listOf(
                WaveformSegment(
                    durationMs = 12L,
                    amplitude = BurnSequencePlanner.intensityToAmplitude(clamped),
                ),
            ),
            isRecordingSafe = false,
            viewFeedbackHint = ViewFeedbackHint.CLOCK_TICK,
            appleReference = "Haptics.Cue.drag(intensity) -> soft.impactOccurred(intensity:)",
        )
        actuator.playPattern(spec)
    }

    /**
     * Plays a proximity-pairing pulse mapped to Apple's `ProximityPairingViewController`
     * closeness zones (`>= 0.78 -> 0.90`, `>= 0.45 -> 0.55`, otherwise `0.35`).
     */
    fun playProximityPulse(closeness: Float) {
        val safeCloseness = if (closeness.isFinite()) closeness.coerceIn(0.0f, 1.0f) else 0.0f
        val intensity = when {
            safeCloseness >= 0.78f -> 0.90f
            safeCloseness >= 0.45f -> 0.55f
            else -> 0.35f
        }
        playScaled(HapticCue.PAIRING_PROXIMITY_PULSE, intensity)
    }

    /**
     * Pre-warm hook matching Apple's `Haptics.prepareCardImpact()`. Android's `VibratorManager`
     * keeps motor drivers warm automatically, so this verifies hardware readiness without firing.
     */
    fun prepareCardImpact(): Boolean = canPlayHaptics() && actuator.hasHardwareVibrator

    /**
     * Executes a `View.performHapticFeedback` fallback for [cue] when a host View is available
     * (e.g., on devices without direct `Vibrator` access).
     */
    fun performViewFallback(view: View, cue: HapticCue): Boolean {
        if (!canPlayHaptics()) return false
        val spec = HapticCueRegistry.specFor(cue)
        val constant = AndroidVibratorActuator.toHapticFeedbackConstant(spec.viewFeedbackHint)
        return view.performHapticFeedback(constant)
    }

    /**
     * Runs a timed coroutine crescendo haptic sequence matching the Flashpaper paper burn:
     * ignition strike -> crackling burn travel -> final ember fade-out.
     *
     * Calling this while an earlier burn sequence is running cancels the previous sequence first.
     */
    override fun playBurnSequence(durationMs: Long) {
        if (!canPlayHaptics()) return
        val keyframes = BurnSequencePlanner.buildKeyframes(durationMs)
        if (keyframes.isEmpty()) return

        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            var previousOffsetMs = 0L
            for (frame in keyframes) {
                val waitMs = frame.offsetMs - previousOffsetMs
                if (waitMs > 0L) {
                    delay(waitMs)
                }
                if (!canPlayHaptics()) {
                    actuator.cancel()
                    return@launch
                }
                actuator.playBurnKeyframe(frame)
                previousOffsetMs = frame.offsetMs
            }
        }

        val previousJob = synchronized(burnJobLock) {
            val prev = activeBurnJob
            activeBurnJob = newJob
            prev
        }
        previousJob?.cancel()
        if (previousJob != null) {
            actuator.cancel()
        }

        newJob.invokeOnCompletion {
            synchronized(burnJobLock) {
                if (activeBurnJob === newJob) {
                    activeBurnJob = null
                }
            }
        }
        newJob.start()
    }

    /**
     * Immediately cancels any active burn sequence coroutine and stops hardware vibration.
     */
    override fun cancelBurnSequence() {
        val jobToCancel = synchronized(burnJobLock) {
            val current = activeBurnJob
            activeBurnJob = null
            current
        }
        jobToCancel?.cancel()
        actuator.cancel()
    }

    /**
     * Releases internal coroutine resources when this engine owns its scope.
     */
    fun close() {
        cancelBurnSequence()
        if (ownsScope) {
            scope.cancel()
        }
    }

    private fun cancelActiveBurnIfRunning() {
        val jobToCancel = synchronized(burnJobLock) {
            val current = activeBurnJob
            activeBurnJob = null
            current
        }
        if (jobToCancel != null) {
            jobToCancel.cancel()
            actuator.cancel()
        }
    }

    // Internal so tests can observe the gate every cue passes through, whichever actuator is wired.
    internal fun canPlayHaptics(): Boolean = _enabled.value && _isForegroundActive.value

    companion object {
        /**
         * Pure-Kotlin lookup helper exposing the exact [HapticPatternSpec] for any [HapticCue].
         */
        fun specFor(cue: HapticCue): HapticPatternSpec = HapticCueRegistry.specFor(cue)

        /**
         * Pure-Kotlin lookup table of all 17 [HapticCue] specifications.
         */
        val patternSpecs: Map<HapticCue, HapticPatternSpec>
            get() = HapticCueRegistry.specs
    }
}
