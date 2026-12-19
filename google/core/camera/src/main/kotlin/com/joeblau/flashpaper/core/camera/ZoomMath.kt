package com.joeblau.flashpaper.core.camera

import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure value-type zoom geometry for any single- or multi-lens camera device.
 * Exact 1:1 port of `CameraZoomProfile` in `apple/Flashpaper/Types/World/Extensions/AVCaptureSession+Extensions.swift`.
 *
 * Handles logarithmic 1:1 finger tracking, physical lens switchovers, optical preset stops,
 * and smooth CameraX `zoomRatio` <-> raw-factor bridging.
 */
@Immutable
class CameraZoomProfile(
    minZoomFactor: Float,
    maxZoomFactor: Float,
    defaultZoomFactor: Float,
    displayMultiplier: Float,
    opticalPresetFactors: List<Float>,
    switchOverFactors: List<Float>,
) {
    /** Minimum raw zoom factor (e.g., 1.0 = 0.5x on Ultra Wide virtual devices). */
    val minZoomFactor: Float

    /** Maximum usable raw zoom factor (covers all physical lenses + clean digital ceiling). */
    val maxZoomFactor: Float

    /** Canonical 1x Wide raw zoom factor (e.g., 2.0 on DualWide/Triple, 1.0 on single Wide). */
    val defaultZoomFactor: Float

    /** Multiplier mapping raw zoom factor -> user-facing magnification (e.g., 0.5 on Triple/DualWide). */
    val displayMultiplier: Float

    /** Sorted raw zoom factors for native optical stops (e.g., 0.5x, 1x, 2x, 4x/5x). */
    val opticalPresetFactors: List<Float>

    /** Sorted raw zoom factors where constituent hardware lenses switch over. */
    val switchOverFactors: List<Float>

    init {
        val safeMin = max(1.0f, if (minZoomFactor.isFinite()) minZoomFactor else 1.0f)
        val safeMax = max(safeMin, if (maxZoomFactor.isFinite()) maxZoomFactor else safeMin)
        val safeMultiplier = if (displayMultiplier.isFinite() && displayMultiplier > 0f) displayMultiplier else 1.0f
        val safeDefault = if (defaultZoomFactor.isFinite()) defaultZoomFactor else safeMin
        this.minZoomFactor = safeMin
        this.maxZoomFactor = safeMax
        this.defaultZoomFactor = safeDefault.coerceIn(safeMin, safeMax)
        this.displayMultiplier = safeMultiplier
        this.opticalPresetFactors = opticalPresetFactors.toList()
        this.switchOverFactors = switchOverFactors.toList()
    }

    val supportsZoom: Boolean
        get() = maxZoomFactor > minZoomFactor + SUPPORTS_ZOOM_EPSILON

    fun clamp(rawFactor: Float): Float {
        if (!rawFactor.isFinite()) return defaultZoomFactor
        return rawFactor.coerceIn(minZoomFactor, maxZoomFactor)
    }

    /**
     * Maps an incremental vertical finger drag (`verticalDeltaDp < 0` zooms IN, `verticalDeltaDp > 0` zooms OUT)
     * to a perceptually constant-speed logarithmic zoom factor with zero switchover jumps.
     */
    fun zoomFactor(
        from: Float,
        verticalDeltaDp: Float,
        pointsPerDoubling: Float = DEFAULT_POINTS_PER_DOUBLING,
    ): Float {
        if (pointsPerDoubling <= 0f || !pointsPerDoubling.isFinite() || !verticalDeltaDp.isFinite()) {
            return clamp(from)
        }
        val base = clamp(from).toDouble()
        val exponent = (-verticalDeltaDp / pointsPerDoubling).toDouble()
        return clamp((base * 2.0.pow(exponent)).toFloat())
    }

    /**
     * Maps an incremental pinch scale delta (`> 1` zooms IN) to a clamped zoom factor.
     */
    fun zoomFactor(
        from: Float,
        pinchScaleDelta: Float,
    ): Float {
        if (!pinchScaleDelta.isFinite() || pinchScaleDelta <= 0f) return clamp(from)
        return clamp(clamp(from) * pinchScaleDelta)
    }

    /** User-facing magnification for a raw zoom factor (e.g. `1.0 -> 0.5x`, `2.0 -> 1.0x`). */
    fun displayZoom(forRawFactor: Float): Float = clamp(forRawFactor) * displayMultiplier

    /**
     * Converts a raw zoom factor into Android CameraX `CameraControl.setZoomRatio(ratio)` space.
     * For profiles created via [fromCameraX], CameraX zoom ratio equals user-facing [displayZoom].
     */
    fun cameraXZoomRatio(forRawFactor: Float): Float = displayZoom(forRawFactor)

    /** Converts a user-facing magnification (or CameraX zoom ratio) back into clamped raw zoom factor space. */
    fun rawFactor(forDisplayZoom: Float): Float {
        if (!forDisplayZoom.isFinite() || forDisplayZoom <= 0f) return defaultZoomFactor
        return clamp(forDisplayZoom / displayMultiplier)
    }

    /**
     * Returns the next optical preset stop after [currentZoom], wrapping cleanly to the widest lens.
     */
    fun nextOpticalPreset(after: Float): Float {
        if (opticalPresetFactors.size <= 1) return defaultZoomFactor
        val currentDisplay = displayZoom(after)
        return opticalPresetFactors.firstOrNull { displayZoom(it) > currentDisplay + PRESET_DEDUP_EPSILON }
            ?: opticalPresetFactors.firstOrNull()
            ?: defaultZoomFactor
    }

    /**
     * Returns true when moving from [previous] to [next] crosses a constituent lens switchover threshold.
     */
    fun didCrossSwitchOver(from: Float, to: Float): Boolean {
        if (from == to || !from.isFinite() || !to.isFinite()) return false
        val low = min(from, to)
        val high = max(from, to)
        return switchOverFactors.any { threshold ->
            low < threshold && high >= threshold
        }
    }

    /**
     * Returns the nearest optical preset raw factor when within [toleranceDisplay] magnification,
     * or `null` if between stops.
     */
    fun nearestOpticalPreset(rawFactor: Float, toleranceDisplay: Float = 0.08f): Float? {
        if (opticalPresetFactors.isEmpty() || !rawFactor.isFinite()) return null
        val display = displayZoom(rawFactor)
        return opticalPresetFactors
            .minByOrNull { abs(displayZoom(it) - display) }
            ?.takeIf { abs(displayZoom(it) - display) <= toleranceDisplay }
    }

    /** Formats user-facing magnification matching iOS conventions (e.g. `0.5x`, `1x`, `2x`, `1.5x`). */
    fun formatDisplayZoom(rawFactor: Float): String {
        val display = displayZoom(rawFactor)
        val roundedInt = kotlin.math.round(display)
        return if (display >= 1f && abs(display - roundedInt) < 0.05f) {
            "${roundedInt.toInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", display)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraZoomProfile) return false
        return minZoomFactor == other.minZoomFactor &&
            maxZoomFactor == other.maxZoomFactor &&
            defaultZoomFactor == other.defaultZoomFactor &&
            displayMultiplier == other.displayMultiplier &&
            opticalPresetFactors == other.opticalPresetFactors &&
            switchOverFactors == other.switchOverFactors
    }

    override fun hashCode(): Int {
        var result = minZoomFactor.hashCode()
        result = 31 * result + maxZoomFactor.hashCode()
        result = 31 * result + defaultZoomFactor.hashCode()
        result = 31 * result + displayMultiplier.hashCode()
        result = 31 * result + opticalPresetFactors.hashCode()
        result = 31 * result + switchOverFactors.hashCode()
        return result
    }

    override fun toString(): String =
        "CameraZoomProfile(min=$minZoomFactor, max=$maxZoomFactor, default=$defaultZoomFactor, " +
            "multiplier=$displayMultiplier, presets=$opticalPresetFactors, switchOvers=$switchOverFactors)"

    companion object {
        const val DEFAULT_POINTS_PER_DOUBLING: Float = 180f
        const val DEFAULT_MAX_DISPLAY_ZOOM: Float = 15.0f
        const val MAX_ALLOWED_DISPLAY_ZOOM: Float = 24.0f
        const val PRESET_DEDUP_EPSILON: Float = 0.12f
        const val SUPPORTS_ZOOM_EPSILON: Float = 0.05f
        const val APPLY_ZOOM_EPSILON: Float = 0.0005f
        const val EXPONENTIAL_RAMP_DOUBLINGS_PER_SEC: Float = 8.0f

        val IDENTITY: CameraZoomProfile = CameraZoomProfile(
            minZoomFactor = 1f,
            maxZoomFactor = 1f,
            defaultZoomFactor = 1f,
            displayMultiplier = 1f,
            opticalPresetFactors = listOf(1f),
            switchOverFactors = emptyList(),
        )

        /**
         * Builds a profile from raw camera hardware parameters (1:1 mirror of Apple `CameraZoomProfile.make`).
         */
        fun make(
            minAvailableZoomFactor: Float,
            maxAvailableZoomFactor: Float,
            formatMaxZoomFactor: Float = maxAvailableZoomFactor,
            displayMultiplier: Float = 1.0f,
            switchOverFactors: List<Float> = emptyList(),
            hasUltraWideConstituent: Boolean = false,
        ): CameraZoomProfile {
            val hardwareMin = max(1.0f, if (minAvailableZoomFactor.isFinite()) minAvailableZoomFactor else 1.0f)
            val combinedMax = min(
                if (maxAvailableZoomFactor.isFinite()) maxAvailableZoomFactor else hardwareMin,
                if (formatMaxZoomFactor.isFinite()) formatMaxZoomFactor else hardwareMin,
            )
            val hardwareMax = max(hardwareMin, combinedMax)

            val sortedSwitchOvers = switchOverFactors
                .filter { it.isFinite() && it > hardwareMin && it <= hardwareMax }
                .sorted()

            val resolvedMultiplier = when {
                displayMultiplier.isFinite() && displayMultiplier > 0f && displayMultiplier != 1.0f ->
                    displayMultiplier
                hasUltraWideConstituent && sortedSwitchOvers.isNotEmpty() && sortedSwitchOvers.first() > 1.0f ->
                    1.0f / sortedSwitchOvers.first()
                displayMultiplier.isFinite() && displayMultiplier > 0f ->
                    displayMultiplier
                else -> 1.0f
            }

            val wideDefaultRaw = if (resolvedMultiplier < 0.99f) {
                1.0f / resolvedMultiplier
            } else {
                hardwareMin
            }
            val defaultZoom = wideDefaultRaw.coerceIn(hardwareMin, hardwareMax)

            // Ensure all physical telephoto lenses + 3x digital headroom remain reachable without digital mush.
            val highestOpticalDisplay = (sortedSwitchOvers.lastOrNull() ?: defaultZoom) * resolvedMultiplier
            val targetMaxDisplay = min(
                MAX_ALLOWED_DISPLAY_ZOOM,
                max(DEFAULT_MAX_DISPLAY_ZOOM, highestOpticalDisplay * 3.0f),
            )
            val usableMaxRaw = targetMaxDisplay / resolvedMultiplier
            val maxZoom = min(hardwareMax, max(defaultZoom, usableMaxRaw))

            // Build clean optical preset stops: min (0.5x on Ultra Wide), 1x, 2x optical crop, and each telephoto switchover.
            val candidates = mutableListOf(hardwareMin, defaultZoom)
            val twoXRaw = 2.0f / resolvedMultiplier
            if (twoXRaw <= maxZoom) {
                candidates.add(twoXRaw)
            }
            for (factor in sortedSwitchOvers) {
                if (factor <= maxZoom) {
                    candidates.add(factor)
                }
            }

            val presets = mutableListOf<Float>()
            for (candidate in candidates.sorted()) {
                val clamped = candidate.coerceIn(hardwareMin, maxZoom)
                val candidateDisplay = clamped * resolvedMultiplier
                val last = presets.lastOrNull()
                if (last != null && abs((last * resolvedMultiplier) - candidateDisplay) < PRESET_DEDUP_EPSILON) {
                    continue
                }
                presets.add(clamped)
            }
            if (presets.isEmpty()) {
                presets.add(defaultZoom)
            }

            return CameraZoomProfile(
                minZoomFactor = hardwareMin,
                maxZoomFactor = maxZoom,
                defaultZoomFactor = defaultZoom,
                displayMultiplier = resolvedMultiplier,
                opticalPresetFactors = presets,
                switchOverFactors = sortedSwitchOvers.filter { it <= maxZoom },
            )
        }

        /**
         * Builds a [CameraZoomProfile] from Android CameraX `ZoomState` (`minZoomRatio`, `maxZoomRatio`)
         * and optional Camera2 physical focal lengths (`LENS_INFO_AVAILABLE_FOCAL_LENGTHS` in mm).
         *
         * On Android, CameraX `zoomRatio` is already expressed in user-facing magnification space
         * (e.g., `0.5f` or `0.6f` for Ultra Wide, `1.0f` for Wide, `5.0f` for Telephoto).
         * Mapping non-default minimum ratios into `displayMultiplier` also handles devices whose
         * hardware starts above 1x without ever requesting an unsupported ratio below that minimum.
         */
        fun fromCameraX(
            minZoomRatio: Float,
            maxZoomRatio: Float,
            physicalFocalLengthsMm: List<Float> = emptyList(),
        ): CameraZoomProfile {
            val safeMinRatio = if (minZoomRatio.isFinite() && minZoomRatio > 0f) minZoomRatio else 1.0f
            val safeMaxRatio = max(
                safeMinRatio,
                if (maxZoomRatio.isFinite() && maxZoomRatio > 0f) maxZoomRatio else safeMinRatio,
            )

            val hasUltraWide = safeMinRatio < 0.99f
            val multiplier = if (abs(safeMinRatio - 1.0f) > 0.01f) safeMinRatio else 1.0f
            val rawMin = 1.0f
            val rawMax = max(1.0f, safeMaxRatio / multiplier)

            val sortedFocals = physicalFocalLengthsMm
                .filter { it.isFinite() && it > 0f }
                .sorted()
                .distinctBy { (it * 10f).toInt() }

            val switchOvers = mutableListOf<Float>()
            if (hasUltraWide) {
                val wideSwitchOverRaw = 1.0f / multiplier
                if (wideSwitchOverRaw > rawMin && wideSwitchOverRaw <= rawMax) {
                    switchOvers.add(wideSwitchOverRaw)
                }
                if (sortedFocals.size >= 2) {
                    val ultraWideFocal = sortedFocals.first()
                    for (focal in sortedFocals.drop(1)) {
                        val rawRatio = focal / ultraWideFocal
                        val displayRatio = rawRatio * multiplier
                        // Skip focal lengths already represented by 1x wide within dedup threshold.
                        if (displayRatio > 1.0f + PRESET_DEDUP_EPSILON && rawRatio <= rawMax) {
                            switchOvers.add(rawRatio)
                        }
                    }
                }
            } else if (sortedFocals.size >= 2) {
                val wideFocal = sortedFocals.first()
                for (focal in sortedFocals.drop(1)) {
                    val ratio = focal / wideFocal
                    if (ratio > 1.0f + PRESET_DEDUP_EPSILON && ratio <= rawMax) {
                        switchOvers.add(ratio)
                    }
                }
            }

            return make(
                minAvailableZoomFactor = rawMin,
                maxAvailableZoomFactor = rawMax,
                formatMaxZoomFactor = rawMax,
                displayMultiplier = multiplier,
                switchOverFactors = switchOvers,
                hasUltraWideConstituent = hasUltraWide,
            )
        }
    }
}

/**
 * One physical lens of a logical multi-camera, with the sensor area its images actually use.
 * Each lens sits on its own sensor, so raw focal lengths are not comparable between lenses.
 */
internal data class PhysicalLensCharacteristics(
    val focalLengthMm: Float,
    /** `SENSOR_INFO_PHYSICAL_SIZE`, scaled to the active array when that is known. */
    val activeSensorWidthMm: Float,
    val activeSensorHeightMm: Float,
)

/** Full-frame (36x24 mm) diagonal used to express each lens as a 35 mm-equivalent focal length. */
internal const val FULL_FRAME_DIAGONAL_MM: Float = 43.2666f

/**
 * Converts each lens to its 35 mm-equivalent focal length, so ratios between entries are
 * field-of-view (zoom) ratios that [CameraZoomProfile.fromCameraX] can use as switch-overs.
 * Returns an empty list when any lens lacks usable sensor geometry, because mixing raw and
 * equivalent focal lengths would produce phantom or misplaced presets.
 */
internal fun equivalentFocalLengthsMm(lenses: List<PhysicalLensCharacteristics>): List<Float> {
    val equivalents = lenses.map { lens ->
        val diagonal = kotlin.math.hypot(lens.activeSensorWidthMm, lens.activeSensorHeightMm)
        if (!lens.focalLengthMm.isFinite() || lens.focalLengthMm <= 0f || !diagonal.isFinite() || diagonal <= 0f) {
            return emptyList()
        }
        lens.focalLengthMm * FULL_FRAME_DIAGONAL_MM / diagonal
    }
    return equivalents
}

/**
 * Exact 1:1 mirror of `CameraZoomCommand` in `AVCaptureSession+Extensions.swift`.
 */
sealed interface CameraZoomCommand {
    data class VerticalDrag(val deltaYDp: Float) : CameraZoomCommand
    data class Pinch(val scaleDelta: Float) : CameraZoomCommand
    data object CyclePreset : CameraZoomCommand
    data class RampTo(val rawFactor: Float) : CameraZoomCommand
    data class Reset(val animated: Boolean = false) : CameraZoomCommand
}

/**
 * Coalesced zoom deltas captured across high-frequency touch callbacks before applying to hardware.
 */
data class CoalescedZoomDelta(
    val verticalDeltaDp: Float,
    val pinchScale: Float,
) {
    val isEmpty: Boolean
        get() = verticalDeltaDp == 0f && pinchScale == 1f
}

/**
 * Thread-safe coalescer mirroring Swift's `PendingZoomDelta` mutex in `CameraSessionController`.
 * Sums incremental vertical drags and multiplies incremental pinch scales so camera updates stay 1:1
 * without queueing stale backlog frames.
 */
class ZoomDeltaCoalescer {
    private val lock = Any()
    private var verticalDeltaDp: Float = 0f
    private var pinchScale: Float = 1f
    private var isScheduled: Boolean = false

    /**
     * Enqueues a vertical drag delta in dp.
     * @return `true` if the caller should schedule a drain pass; `false` if one is already pending.
     */
    fun enqueueVerticalDrag(deltaYDp: Float): Boolean {
        if (!deltaYDp.isFinite() || deltaYDp == 0f) return false
        synchronized(lock) {
            verticalDeltaDp += deltaYDp
            if (isScheduled) return false
            isScheduled = true
            return true
        }
    }

    /**
     * Enqueues a multiplicative pinch scale delta.
     * @return `true` if the caller should schedule a drain pass; `false` if one is already pending.
     */
    fun enqueuePinch(scaleDelta: Float): Boolean {
        if (!scaleDelta.isFinite() || scaleDelta <= 0f || scaleDelta == 1f) return false
        synchronized(lock) {
            pinchScale *= scaleDelta
            if (isScheduled) return false
            isScheduled = true
            return true
        }
    }

    /** Atomically reads and resets all accumulated deltas. */
    fun drain(): CoalescedZoomDelta = synchronized(lock) {
        val snapshot = CoalescedZoomDelta(
            verticalDeltaDp = verticalDeltaDp,
            pinchScale = pinchScale,
        )
        verticalDeltaDp = 0f
        pinchScale = 1f
        isScheduled = false
        snapshot
    }

    /** Discards any pending unapplied deltas (e.g. when a preset ramp or camera flip starts). */
    fun clear() = synchronized(lock) {
        verticalDeltaDp = 0f
        pinchScale = 1f
        isScheduled = false
    }
}

/**
 * Pure exponential zoom ramp evaluator matching iOS `AVCaptureDevice.ramp(toVideoZoomFactor:withRate: 8.0)`.
 * Interpolates in log2 space at a constant perceptual speed of 8 doublings per second.
 */
object ExponentialZoomRamp {
    private val LN2: Double = ln(2.0)

    /**
     * Computes exact ramp duration in milliseconds to move exponentially from [fromRaw] to [toRaw].
     */
    fun durationMs(
        fromRaw: Float,
        toRaw: Float,
        doublingsPerSecond: Float = CameraZoomProfile.EXPONENTIAL_RAMP_DOUBLINGS_PER_SEC,
    ): Long {
        if (!fromRaw.isFinite() || !toRaw.isFinite() || fromRaw <= 0f || toRaw <= 0f) return 0L
        if (!doublingsPerSecond.isFinite() || doublingsPerSecond <= 0f) return 0L
        if (abs(fromRaw - toRaw) <= CameraZoomProfile.APPLY_ZOOM_EPSILON) return 0L
        val doublings = abs(ln((toRaw / fromRaw).toDouble()) / LN2)
        return ceil((doublings / doublingsPerSecond.toDouble()) * 1000.0).toLong().coerceAtLeast(1L)
    }

    /**
     * Evaluates the exponential zoom factor at [elapsedMs] milliseconds along a ramp from [fromRaw] to [toRaw].
     */
    fun valueAt(
        fromRaw: Float,
        toRaw: Float,
        elapsedMs: Long,
        doublingsPerSecond: Float = CameraZoomProfile.EXPONENTIAL_RAMP_DOUBLINGS_PER_SEC,
    ): Float {
        if (!fromRaw.isFinite() || !toRaw.isFinite() || fromRaw <= 0f || toRaw <= 0f) return toRaw
        if (elapsedMs <= 0L) return fromRaw
        val totalMs = durationMs(fromRaw, toRaw, doublingsPerSecond)
        if (totalMs <= 0L || elapsedMs >= totalMs) return toRaw

        val direction = if (toRaw >= fromRaw) 1.0 else -1.0
        val elapsedSec = elapsedMs.toDouble() / 1000.0
        val candidate = (fromRaw.toDouble() * 2.0.pow(direction * doublingsPerSecond.toDouble() * elapsedSec)).toFloat()
        return if (toRaw >= fromRaw) min(candidate, toRaw) else max(candidate, toRaw)
    }
}
