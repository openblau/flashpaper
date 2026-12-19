package com.joeblau.flashpaper.feature.playback

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.fx.isReduceMotionEnabled
import com.joeblau.flashpaper.core.haptics.AndroidHapticsEngine
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure 2D vector in density-independent logical coordinates (dp), mirroring iOS `CGPoint`.
 */
data class Vec2(
    val x: Float,
    val y: Float,
) {
    val length: Float
        get() = hypot(x, y)

    operator fun plus(other: Vec2): Vec2 = Vec2(x + other.x, y + other.y)
    operator fun minus(other: Vec2): Vec2 = Vec2(x - other.x, y - other.y)
    operator fun times(scalar: Float): Vec2 = Vec2(x * scalar, y * scalar)

    companion object {
        val ZERO = Vec2(0f, 0f)
    }
}

/**
 * Pure 2D deck bounds in density-independent logical coordinates (dp), mirroring iOS `CGSize`.
 */
data class DeckSize(
    val width: Float,
    val height: Float,
) {
    val isValid: Boolean
        get() = width > 0f && height > 0f

    companion object {
        val ZERO = DeckSize(0f, 0f)
    }
}

/**
 * Row-vector / `CATransform3D`-compatible 4x4 projective transform matrix for exact 1:1
 * verification of finger-pivoted 3D card tracking, lever-arm roll, and corner clearance.
 *
 * Uses the exact same element convention as Core Animation's `CATransform3D`:
 * `[x', y', z', w'] = [x, y, z, 1] * M`, where:
 * - `m11..m14` is row 1, `m21..m24` is row 2, `m31..m34` is row 3, `m41..m44` is row 4.
 * - `m34` holds the perspective term (`-1 / distance`).
 * - `m41`, `m42`, `m43` hold translation.
 */
data class Mat4(
    val m11: Float = 1f, val m12: Float = 0f, val m13: Float = 0f, val m14: Float = 0f,
    val m21: Float = 0f, val m22: Float = 1f, val m23: Float = 0f, val m24: Float = 0f,
    val m31: Float = 0f, val m32: Float = 0f, val m33: Float = 1f, val m34: Float = 0f,
    val m41: Float = 0f, val m42: Float = 0f, val m43: Float = 0f, val m44: Float = 1f,
) {
    val isIdentity: Boolean
        get() = abs(m11 - 1f) < EPS && abs(m12) < EPS && abs(m13) < EPS && abs(m14) < EPS &&
            abs(m21) < EPS && abs(m22 - 1f) < EPS && abs(m23) < EPS && abs(m24) < EPS &&
            abs(m31) < EPS && abs(m32) < EPS && abs(m33 - 1f) < EPS && abs(m34) < EPS &&
            abs(m41) < EPS && abs(m42) < EPS && abs(m43) < EPS && abs(m44 - 1f) < EPS

    val isAffine: Boolean
        get() = abs(m13) < EPS && abs(m14) < EPS &&
            abs(m23) < EPS && abs(m24) < EPS &&
            abs(m31) < EPS && abs(m32) < EPS &&
            abs(m33 - 1f) < EPS && abs(m34) < EPS &&
            abs(m43) < EPS && abs(m44 - 1f) < EPS

    /** Projects a 2D point `(p.x, p.y, 0)` through this 3D perspective transform. */
    fun project(p: Vec2): Vec2 {
        val w = m14 * p.x + m24 * p.y + m44
        val invW = if (abs(w) > 1e-7f) 1f / w else 1f
        return Vec2(
            x = (m11 * p.x + m21 * p.y + m41) * invW,
            y = (m12 * p.x + m22 * p.y + m42) * invW,
        )
    }

    /** Concatenates `this` followed by [other] (`CATransform3DConcat(this, other)`). */
    fun concat(other: Mat4): Mat4 = Mat4(
        m11 = m11 * other.m11 + m12 * other.m21 + m13 * other.m31 + m14 * other.m41,
        m12 = m11 * other.m12 + m12 * other.m22 + m13 * other.m32 + m14 * other.m42,
        m13 = m11 * other.m13 + m12 * other.m23 + m13 * other.m33 + m14 * other.m43,
        m14 = m11 * other.m14 + m12 * other.m24 + m13 * other.m34 + m14 * other.m44,
        m21 = m21 * other.m11 + m22 * other.m21 + m23 * other.m31 + m24 * other.m41,
        m22 = m21 * other.m12 + m22 * other.m22 + m23 * other.m32 + m24 * other.m42,
        m23 = m21 * other.m13 + m22 * other.m23 + m23 * other.m33 + m24 * other.m43,
        m24 = m21 * other.m14 + m22 * other.m24 + m23 * other.m34 + m24 * other.m44,
        m31 = m31 * other.m11 + m32 * other.m21 + m33 * other.m31 + m34 * other.m41,
        m32 = m31 * other.m12 + m32 * other.m22 + m33 * other.m32 + m34 * other.m42,
        m33 = m31 * other.m13 + m32 * other.m23 + m33 * other.m33 + m34 * other.m43,
        m34 = m31 * other.m14 + m32 * other.m24 + m33 * other.m34 + m34 * other.m44,
        m41 = m41 * other.m11 + m42 * other.m21 + m43 * other.m31 + m44 * other.m41,
        m42 = m41 * other.m12 + m42 * other.m22 + m43 * other.m32 + m44 * other.m42,
        m43 = m41 * other.m13 + m42 * other.m23 + m43 * other.m33 + m44 * other.m43,
        m44 = m41 * other.m14 + m42 * other.m24 + m43 * other.m34 + m44 * other.m44,
    )

    /** Mirrors `CATransform3DTranslate(this, tx, ty, tz)` = `Translation * this`. */
    fun translate(tx: Float, ty: Float, tz: Float = 0f): Mat4 =
        translation(tx, ty, tz).concat(this)

    /** Mirrors `CATransform3DScale(this, sx, sy, sz)` = `Scale * this`. */
    fun scale(sx: Float, sy: Float, sz: Float = 1f): Mat4 =
        scaling(sx, sy, sz).concat(this)

    /** Mirrors `CATransform3DRotate(this, angleRad, ax, ay, az)` = `Rotation * this`. */
    fun rotate(angleRad: Float, ax: Float, ay: Float, az: Float): Mat4 =
        rotation(angleRad, ax, ay, az).concat(this)

    companion object {
        private const val EPS = 1e-6f
        val IDENTITY = Mat4()

        fun translation(tx: Float, ty: Float, tz: Float = 0f): Mat4 = Mat4(
            m41 = tx,
            m42 = ty,
            m43 = tz,
        )

        fun scaling(sx: Float, sy: Float, sz: Float = 1f): Mat4 = Mat4(
            m11 = sx,
            m22 = sy,
            m33 = sz,
        )

        /**
         * Axis-angle rotation matrix matching Core Animation's `CATransform3DMakeRotation`
         * (row-vector convention, right-handed rotation around `(ax, ay, az)`).
         */
        fun rotation(angleRad: Float, ax: Float, ay: Float, az: Float): Mat4 {
            val len = sqrt(ax * ax + ay * ay + az * az)
            if (len < 1e-7f || abs(angleRad) < 1e-7f) return IDENTITY
            val x = ax / len
            val y = ay / len
            val z = az / len
            val c = cos(angleRad.toDouble()).toFloat()
            val s = sin(angleRad.toDouble()).toFloat()
            val t = 1f - c
            // Core Animation uses row-vector multiplication (v * M), so this is the transpose
            // of the standard column-vector Rodrigues matrix.
            return Mat4(
                m11 = t * x * x + c, m12 = t * x * y + s * z, m13 = t * x * z - s * y, m14 = 0f,
                m21 = t * x * y - s * z, m22 = t * y * y + c, m23 = t * y * z + s * x, m24 = 0f,
                m31 = t * x * z + s * y, m32 = t * y * z - s * x, m33 = t * z * z + c, m34 = 0f,
                m41 = 0f, m42 = 0f, m43 = 0f, m44 = 1f,
            )
        }
    }
}

/**
 * Exact 1:1 port of `PlaybackFlick` from
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Playback/Views/PlaybackCardStack.swift`.
 */
data class PlaybackFlick(
    val translation: Vec2,
    val velocity: Vec2,
) {
    /**
     * Evaluates whether a released drag has sufficient displacement and/or outward momentum
     * to dismiss the card, and returns the exact offscreen exit destination (in dp) where all
     * 4 rotated corners clear the viewport. Returns `null` when the card should spring home.
     */
    fun destination(inSize: DeckSize): Vec2? {
        if (!inSize.isValid) return null
        val distance = translation.length
        if (distance < JITTER_GUARD_DP) return null

        // Pulling back toward the center cancels even a long drag.
        val outwardSpeed = (translation.x * velocity.x + translation.y * velocity.y) / distance
        val threshold = distanceThreshold(inSize)
        if (outwardSpeed <= CANCEL_INWARD_VELOCITY_DP_PER_SEC) return null
        if (distance + max(0f, outwardSpeed) * PROJECTION_TIME_SEC < threshold) return null

        val projected = Vec2(
            x = translation.x + velocity.x * PROJECTION_TIME_SEC,
            y = translation.y + velocity.y * PROJECTION_TIME_SEC,
        )
        return exitPoint(along = projected, inSize = inSize)
    }

    companion object {
        const val MAX_DISTANCE_THRESHOLD_DP: Float = 200f
        const val THRESHOLD_SHORT_EDGE_FACTOR: Float = 0.42f
        const val JITTER_GUARD_DP: Float = 14f
        const val CANCEL_INWARD_VELOCITY_DP_PER_SEC: Float = -250f
        const val PROJECTION_TIME_SEC: Float = 0.2f
        const val EXIT_SHADOW_MARGIN_DP: Float = 36f

        /** Exact Apple `PlaybackFlick.distanceThreshold(in:)`. */
        fun distanceThreshold(inSize: DeckSize): Float =
            min(MAX_DISTANCE_THRESHOLD_DP, min(inSize.width, inSize.height) * THRESHOLD_SHORT_EDGE_FACTOR)

        /**
         * Exact Apple `PlaybackFlick.exitPoint(along:in:)`.
         * Accounts for the rotated portrait half-diagonal plus shadow margin so every
         * rotated corner clears whichever edge the card exits first.
         */
        fun exitPoint(along: Vec2, inSize: DeckSize): Vec2 {
            val radius = hypot(inSize.width, inSize.height) / 2f + EXIT_SHADOW_MARGIN_DP
            val x = (inSize.width / 2f + radius) / max(0.001f, abs(along.x))
            val y = (inSize.height / 2f + radius) / max(0.001f, abs(along.y))
            val scale = min(x, y)
            return Vec2(x = along.x * scale, y = along.y * scale)
        }
    }
}

/**
 * Resolved 3D pose for rendering a playback card in Compose `graphicsLayer` alongside its
 * exact projective [matrix].
 */
data class CardPose3D(
    val translationDp: Vec2 = Vec2.ZERO,
    val rotationXDeg: Float = 0f,
    val rotationYDeg: Float = 0f,
    val rotationZDeg: Float = 0f,
    val scale: Float = 1f,
    val pivotFractionX: Float = 0.5f,
    val pivotFractionY: Float = 0.5f,
    val lift: Float = 0f,
    val cornerRadiusDp: Float = 0f,
    val shadowAlpha: Float = 0f,
    val matrix: Mat4 = Mat4.IDENTITY,
) {
    companion object {
        val IDENTITY = CardPose3D()
    }
}

/**
 * Exact 1:1 port of `PlaybackCardMotion` from `PlaybackCardStack.swift`.
 * Coordinates are measured from deck center `(width / 2, height / 2)` in dp.
 * A drag rotates around the finger [grip]; once released, the card spins freely about its center.
 */
class PlaybackCardMotion(
    val size: DeckSize,
    val grip: Vec2,
) {
    /** Normalized lift progress in `[0, 1]` over `55%` of the shorter viewport edge. */
    fun lift(forDrag: Vec2): Float =
        liftScalar(forDrag.x, forDrag.y, size.width, size.height)

    /** Allocation-free scalar overload of [lift]. */
    fun lift(dx: Float, dy: Float): Float =
        liftScalar(dx, dy, size.width, size.height)

    /**
     * Signed lever-arm cross product of grip offset and travel direction.
     * Gives even centered swipes `0.65` leverage so they roll naturally.
     */
    fun spin(alongDirection: Vec2): Float =
        spinScalar(grip.x, grip.y, size.width, size.height, alongDirection.x, alongDirection.y)

    /** Allocation-free scalar overload of [spin]. */
    fun spin(dirX: Float, dirY: Float): Float =
        spinScalar(grip.x, grip.y, size.width, size.height, dirX, dirY)

    private fun rotationMatrix(
        alongTravel: Vec2,
        rollRad: Float,
        tiltRad: Float,
        scale: Float,
    ): Mat4 {
        val distance = max(1f, alongTravel.length)
        val direction = Vec2(alongTravel.x / distance, alongTravel.y / distance)
        var pose = Mat4(m34 = -1f / max(1f, max(size.width, size.height) * PERSPECTIVE_FACTOR))
        // Tip the leading edge toward the viewer and turn the face in its plane.
        pose = pose.rotate(tiltRad, direction.y, -direction.x, 0f)
        pose = pose.rotate(rollRad * spin(direction), 0f, 0f, 1f)
        return pose.scale(scale, scale, 1f)
    }

    /** Exact `CATransform3D` equivalent during active finger drag (pivoted around [grip]). */
    fun dragMatrix(offset: Vec2): Mat4 {
        val amount = lift(offset)
        if (amount <= 0f) return Mat4.IDENTITY
        val pose = rotationMatrix(
            alongTravel = offset,
            rollRad = DRAG_ROLL_RAD * amount,
            tiltRad = DRAG_TILT_RAD * amount,
            scale = 1f - DRAG_SCALE_DROP * amount,
        )
        val aroundGrip = pose.translate(-grip.x, -grip.y, 0f)
        val move = Mat4.translation(grip.x + offset.x, grip.y + offset.y, 0f)
        return aroundGrip.concat(move)
    }

    /** Exact `CATransform3D` equivalent for post-release flight offscreen. */
    fun flightMatrix(toDestination: Vec2, speedDpPerSec: Float): Mat4 {
        val energy = min(1f, max(0f, speedDpPerSec) / FLIGHT_ENERGY_SPEED_DP_PER_SEC)
        val pose = rotationMatrix(
            alongTravel = toDestination,
            rollRad = FLIGHT_BASE_ROLL_RAD + energy * FLIGHT_EXTRA_ROLL_RAD,
            tiltRad = FLIGHT_BASE_TILT_RAD + energy * FLIGHT_EXTRA_TILT_RAD,
            scale = FLIGHT_SCALE,
        )
        return pose.concat(Mat4.translation(toDestination.x, toDestination.y, 0f))
    }

    /** Computes Compose-ready [CardPose3D] for an active finger drag. */
    fun dragPose(
        offset: Vec2,
        reducedMotion: Boolean = false,
        includeMatrix: Boolean = true,
    ): CardPose3D {
        val amount = lift(offset)
        if (amount <= 0f) return CardPose3D.IDENTITY
        if (reducedMotion) {
            return CardPose3D(
                translationDp = offset,
                lift = amount,
                cornerRadiusDp = 0f,
                shadowAlpha = 0f,
                matrix = if (includeMatrix) Mat4.translation(offset.x, offset.y, 0f) else Mat4.IDENTITY,
            )
        }
        val dist = max(1f, offset.length)
        val dirX = offset.x / dist
        val dirY = offset.y / dist
        val tiltRad = DRAG_TILT_RAD * amount
        val rollRad = DRAG_ROLL_RAD * amount * spin(dirX, dirY)
        val scale = 1f - DRAG_SCALE_DROP * amount
        val visualLift = min(1f, amount * 2f)
        val pivotX = if (size.width > 0f) ((size.width / 2f + grip.x) / size.width).coerceIn(0f, 1f) else 0.5f
        val pivotY = if (size.height > 0f) ((size.height / 2f + grip.y) / size.height).coerceIn(0f, 1f) else 0.5f

        return CardPose3D(
            translationDp = offset,
            rotationXDeg = radToDeg(tiltRad * dirY),
            rotationYDeg = radToDeg(-tiltRad * dirX),
            rotationZDeg = radToDeg(rollRad),
            scale = scale,
            pivotFractionX = pivotX,
            pivotFractionY = pivotY,
            lift = amount,
            cornerRadiusDp = CARD_LIFT_CORNER_RADIUS_DP * visualLift,
            shadowAlpha = MAX_SHADOW_ALPHA * visualLift,
            matrix = if (includeMatrix) dragMatrix(offset) else Mat4.IDENTITY,
        )
    }

    /** Scalar-only [dragPose] allocating zero [Mat4] instances for UI rendering paths. */
    fun dragPoseScalars(offset: Vec2, reducedMotion: Boolean = false): CardPose3D =
        dragPose(offset = offset, reducedMotion = reducedMotion, includeMatrix = false)

    /** Computes Compose-ready [CardPose3D] for post-release flight offscreen. */
    fun flightPose(
        toDestination: Vec2,
        speedDpPerSec: Float,
        reducedMotion: Boolean = false,
        includeMatrix: Boolean = true,
    ): CardPose3D {
        if (reducedMotion) {
            return CardPose3D(
                translationDp = toDestination,
                lift = 1f,
                cornerRadiusDp = 0f,
                shadowAlpha = 0f,
                matrix = if (includeMatrix) Mat4.translation(toDestination.x, toDestination.y, 0f) else Mat4.IDENTITY,
            )
        }
        val energy = min(1f, max(0f, speedDpPerSec) / FLIGHT_ENERGY_SPEED_DP_PER_SEC)
        val dist = max(1f, toDestination.length)
        val dirX = toDestination.x / dist
        val dirY = toDestination.y / dist
        val tiltRad = FLIGHT_BASE_TILT_RAD + energy * FLIGHT_EXTRA_TILT_RAD
        val rollRad = (FLIGHT_BASE_ROLL_RAD + energy * FLIGHT_EXTRA_ROLL_RAD) * spin(dirX, dirY)
        return CardPose3D(
            translationDp = toDestination,
            rotationXDeg = radToDeg(tiltRad * dirY),
            rotationYDeg = radToDeg(-tiltRad * dirX),
            rotationZDeg = radToDeg(rollRad),
            scale = FLIGHT_SCALE,
            pivotFractionX = 0.5f,
            pivotFractionY = 0.5f,
            lift = 1f,
            cornerRadiusDp = CARD_LIFT_CORNER_RADIUS_DP,
            shadowAlpha = MAX_SHADOW_ALPHA,
            matrix = if (includeMatrix) flightMatrix(toDestination, speedDpPerSec) else Mat4.IDENTITY,
        )
    }

    /** Scalar-only [flightPose] allocating zero [Mat4] instances for UI rendering paths. */
    fun flightPoseScalars(
        toDestination: Vec2,
        speedDpPerSec: Float,
        reducedMotion: Boolean = false,
    ): CardPose3D = flightPose(
        toDestination = toDestination,
        speedDpPerSec = speedDpPerSec,
        reducedMotion = reducedMotion,
        includeMatrix = false,
    )

    companion object {
        const val LIFT_SHORT_EDGE_FACTOR: Float = 0.55f
        const val PERSPECTIVE_FACTOR: Float = 2.5f
        const val DRAG_ROLL_RAD: Float = 0.39f
        const val DRAG_TILT_RAD: Float = 0.31f
        const val DRAG_SCALE_DROP: Float = 0.055f
        const val FLIGHT_ENERGY_SPEED_DP_PER_SEC: Float = 2200f
        const val FLIGHT_BASE_ROLL_RAD: Float = 1.02f
        const val FLIGHT_EXTRA_ROLL_RAD: Float = 0.52f
        const val FLIGHT_BASE_TILT_RAD: Float = 0.66f
        const val FLIGHT_EXTRA_TILT_RAD: Float = 0.26f
        const val FLIGHT_SCALE: Float = 0.82f
        const val CARD_LIFT_CORNER_RADIUS_DP: Float = 22f
        const val MAX_SHADOW_ALPHA: Float = 0.42f
        const val REVEAL_BASE_ALPHA: Float = 0.58f
        const val REVEAL_DELTA_ALPHA: Float = 0.42f
        const val REDUCED_MOTION_DURATION_SEC: Float = 0.16f
        const val RETURN_SPRING_DURATION_SEC: Float = 0.34f
        const val RETURN_SPRING_DAMPING: Float = 0.76f

        /** Flight duration in seconds matching Apple `max(0.34, 0.49 - speed / 16000)`. */
        fun flightDurationSec(speedDpPerSec: Float, reducedMotion: Boolean = false): Float =
            if (reducedMotion) {
                REDUCED_MOTION_DURATION_SEC
            } else {
                max(0.34f, 0.49f - max(0f, speedDpPerSec) / 16_000f)
            }

        /** Back preview card reveal opacity (`0.58 + 0.42 * progress`). */
        fun backCardRevealAlpha(progress: Float): Float =
            REVEAL_BASE_ALPHA + REVEAL_DELTA_ALPHA * progress.coerceIn(0f, 1f)

        /**
         * Scale depth curve for stacked background cards behind the active card.
         * - `depthIndex == 0` (active front card) returns `1.0f`.
         * - `depthIndex >= 1` scales smoothly up toward `1.0f` as the front card lifts (`progress in 0..1`).
         */
        fun stackedCardDepthScale(depthIndex: Int, revealProgress: Float): Float {
            if (depthIndex <= 0) return 1f
            val clampedProgress = revealProgress.coerceIn(0f, 1f)
            val baseScale = (1f - depthIndex * 0.04f).coerceAtLeast(0.84f)
            val targetScale = (1f - (depthIndex - 1) * 0.04f).coerceAtLeast(0.84f)
            return baseScale + (targetScale - baseScale) * clampedProgress
        }

        /**
         * Landing contact check matching Apple `PlaybackCardStack.checkLanding`:
         * detects first contact with home radius including frames that overshoot past zero.
         */
        fun hasReachedHomeLanding(currentOffset: Vec2, releaseOffset: Vec2): Boolean =
            hasReachedHomeLanding(
                currentX = currentOffset.x,
                currentY = currentOffset.y,
                releaseX = releaseOffset.x,
                releaseY = releaseOffset.y,
            )

        internal fun hasReachedHomeLanding(
            currentX: Float,
            currentY: Float,
            releaseX: Float,
            releaseY: Float,
        ): Boolean {
            val releaseDist = hypot(releaseX, releaseY)
            if (releaseDist <= 0f) return true
            val remaining = currentX * releaseX + currentY * releaseY
            return remaining <= PlaybackDragFeedback.HOME_RADIUS_DP * releaseDist
        }

        internal fun liftScalar(
            dx: Float,
            dy: Float,
            deckWidthDp: Float,
            deckHeightDp: Float,
        ): Float = min(1f, hypot(dx, dy) / max(1f, min(deckWidthDp, deckHeightDp) * LIFT_SHORT_EDGE_FACTOR))

        internal fun spinScalar(
            gripX: Float,
            gripY: Float,
            deckWidthDp: Float,
            deckHeightDp: Float,
            dirX: Float,
            dirY: Float,
        ): Float {
            val ax = gripX / max(1f, deckWidthDp / 2f)
            val ay = -gripY / max(1f, deckHeightDp / 2f)
            val sx = (0.65f + 0.35f * min(1f, abs(ax))).let { if (ax < 0f) -it else it }
            val sy = (0.65f + 0.35f * min(1f, abs(ay))).let { if (ay < 0f) -it else it }
            return (sx * dirY + sy * dirX).coerceIn(-1f, 1f)
        }

        internal fun radToDeg(rad: Float): Float = (rad * (180.0 / PI)).toFloat()
    }
}

/**
 * Tactile feedback events emitted by [PlaybackDragFeedback] and [PlaybackCardStack],
 * mirroring all 6 card-stack cues in `apple/Flashpaper/Types/World/Haptics.swift`.
 */
sealed interface CardFeedbackEvent {
    /** Initial card lift (`distance >= 6dp`): rigid 0.65. */
    data object Pluck : CardFeedbackEvent

    /** Progressive slide steps 2..4 (`intensity = 0.08 + step * 0.07`): soft tick with 65ms cooldown. */
    data class DragTick(val intensity: Float) : CardFeedbackEvent

    /** Crossing the dismiss distance threshold (`progress >= 1.0`): rigid 0.55, never cooldown-delayed. */
    data object Threshold : CardFeedbackEvent

    /** Pulling back below hysteresis (`progress < 0.8`): selection re-arm tick. */
    data object RearmSelection : CardFeedbackEvent

    /** Card settles back home (either manually or at spring return landing): rigid 0.65. */
    data object Settle : CardFeedbackEvent

    /** Card flick/dismiss launch: medium 0.85 (`HapticCue.CARD_DISMISSED`). */
    data object Flick : CardFeedbackEvent
}

/**
 * Pure state machine for progressive 4-step drag haptics, hysteresis re-arming, and manual
 * snap-back settlement. Exact 1:1 port of `PlaybackDragFeedback` in `PlaybackCardStack.swift`.
 */
class PlaybackDragFeedback {
    private var lastPulseSec: Double = Double.NEGATIVE_INFINITY
    private var lastStep: Int = 0
    private var crossedThreshold: Boolean = false

    var didMove: Boolean = false
        private set

    fun reset() {
        lastPulseSec = Double.NEGATIVE_INFINITY
        lastStep = 0
        crossedThreshold = false
        didMove = false
    }

    fun update(distanceDp: Float, inSize: DeckSize, nowSec: Double): CardFeedbackEvent? {
        val threshold = PlaybackFlick.distanceThreshold(inSize)
        if (threshold <= 0f) return null

        // A slow reversal can put the card back before the finger lifts.
        if (didMove && distanceDp <= HOME_RADIUS_DP) {
            reset()
            return CardFeedbackEvent.Settle
        }

        val progress = distanceDp / threshold
        // Require a deliberate pull back before rearming the threshold.
        if (crossedThreshold) {
            if (progress >= REARM_HYSTERESIS_PROGRESS) return null
            crossedThreshold = false
            lastPulseSec = nowSec
            return CardFeedbackEvent.RearmSelection
        }

        if (distanceDp < PICKUP_DISTANCE_DP) return null
        val lifting = !didMove
        didMove = true

        if (progress >= 1f) {
            crossedThreshold = true
            lastPulseSec = nowSec
            return CardFeedbackEvent.Threshold
        }

        // One crisp pickup, then lighter ticks as the card slides away.
        val step = 1 + (progress * 4f).toInt()
        if (step <= lastStep) return null
        lastStep = step
        if (nowSec - lastPulseSec < PULSE_COOLDOWN_SEC) return null
        lastPulseSec = nowSec
        return if (lifting) {
            CardFeedbackEvent.Pluck
        } else {
            CardFeedbackEvent.DragTick(0.08f + step * 0.07f)
        }
    }

    companion object {
        const val HOME_RADIUS_DP: Float = 1f
        const val PICKUP_DISTANCE_DP: Float = 6f
        const val REARM_HYSTERESIS_PROGRESS: Float = 0.8f
        const val PULSE_COOLDOWN_SEC: Double = 0.065
    }
}

/**
 * Dispatches a [CardFeedbackEvent] onto [HapticsEngine], using [AndroidHapticsEngine]'s
 * precision scaled/drag-tick APIs when available and cleanly mapping to canonical [HapticCue]s
 * for any [HapticsEngine] implementation (including test doubles).
 */
fun dispatchCardFeedback(event: CardFeedbackEvent, haptics: HapticsEngine?) {
    if (haptics == null) return
    val androidEngine = haptics as? AndroidHapticsEngine
    when (event) {
        CardFeedbackEvent.Pluck -> {
            if (androidEngine != null) {
                androidEngine.playScaled(HapticCue.CARD_THRESHOLD, 0.65f)
            } else {
                haptics.play(HapticCue.TAP)
            }
        }
        is CardFeedbackEvent.DragTick -> {
            if (androidEngine != null) {
                androidEngine.playDragTick(event.intensity)
            } else {
                haptics.play(HapticCue.SELECTION)
            }
        }
        CardFeedbackEvent.Threshold -> {
            haptics.play(HapticCue.CARD_THRESHOLD)
        }
        CardFeedbackEvent.RearmSelection -> {
            haptics.play(HapticCue.SELECTION)
        }
        CardFeedbackEvent.Settle -> {
            if (androidEngine != null) {
                androidEngine.playScaled(HapticCue.CARD_THRESHOLD, 0.65f)
            } else {
                haptics.play(HapticCue.TAP)
            }
        }
        CardFeedbackEvent.Flick -> {
            haptics.play(HapticCue.CARD_DISMISSED)
        }
    }
}

/**
 * Imperative handle allowing parent screens or accessibility actions to advance or freeze
 * [PlaybackCardStack] identically to Apple's `PlaybackCardStack.advance()` / `prepareForDismissal()`.
 */
@Stable
class PlaybackCardStackController {
    var isAdvancing: Boolean by mutableStateOf(false)
        internal set

    internal var onProgrammaticAdvance: (() -> Unit)? = null
    internal var onPrepareDismissal: (() -> Unit)? = null

    fun advance() {
        if (isAdvancing) return
        onProgrammaticAdvance?.invoke()
    }

    fun prepareForDismissal() {
        isAdvancing = true
        onPrepareDismissal?.invoke()
    }
}

@Composable
fun rememberPlaybackCardStackController(): PlaybackCardStackController =
    remember { PlaybackCardStackController() }

/**
 * Full 3D-physics playback card deck mirroring `PlaybackCardStack.swift`:
 * - Finger-pivoted 3D tilt, lever-arm Z roll, corner rounding & drop shadow during drag.
 * - Omnidirectional momentum-projected flicks with all-corner viewport clearance.
 * - Interruptible spring-back return with frame-tracked home-landing settle haptic.
 * - Progressive 4-step drag haptics with hysteresis threshold re-arming.
 * - Reduce Motion fallback (flat translation + `160ms` fade/return).
 * - Non-interactive full-bleed preloaded preview card revealed smoothly behind the moving card.
 */
// Pre-allocated 0.5dp-stepped rounded shapes (0dp..22dp) so graphicsLayer never allocates
// a RoundedCornerShape per frame while still invalidating RenderNode outlines cleanly.
private const val CORNER_SHAPE_STEPS_PER_DP: Float = 2f
private const val CORNER_SHAPE_MAX_INDEX: Int = 44
private val LIFT_CORNER_SHAPES: Array<Shape> = Array(CORNER_SHAPE_MAX_INDEX + 1) { index ->
    if (index == 0) RectangleShape else RoundedCornerShape((index / CORNER_SHAPE_STEPS_PER_DP).dp)
}

private class DeckSizeRef(var size: IntSize = IntSize.Zero)

private class ActiveJobRef(var job: Job? = null, var isReturning: Boolean = false)

private class FlightPoseScalars {
    var hasFlight: Boolean = false
    var startX: Float = 0f
    var startY: Float = 0f
    var destX: Float = 0f
    var destY: Float = 0f
    var startRotX: Float = 0f
    var startRotY: Float = 0f
    var startRotZ: Float = 0f
    var startScale: Float = 1f
    var startPivotX: Float = 0.5f
    var startPivotY: Float = 0.5f
    var startLift: Float = 0f
    var startCornerDp: Float = 0f
    var startShadowAlpha: Float = 0f
    var endRotX: Float = 0f
    var endRotY: Float = 0f
    var endRotZ: Float = 0f
    var endScale: Float = PlaybackCardMotion.FLIGHT_SCALE
}

@Composable
fun PlaybackCardStack(
    cardKey: Any,
    hasPreview: Boolean,
    onAdvance: () -> Unit,
    modifier: Modifier = Modifier,
    controller: PlaybackCardStackController = rememberPlaybackCardStackController(),
    haptics: HapticsEngine? = null,
    gesturesEnabled: Boolean = true,
    onFeedback: (CardFeedbackEvent) -> Unit = { dispatchCardFeedback(it, haptics) },
    previewContent: @Composable () -> Unit,
    frontContent: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val latestOnAdvance by rememberUpdatedState(onAdvance)
    val latestOnFeedback by rememberUpdatedState(onFeedback)
    val latestGesturesEnabled by rememberUpdatedState(gesturesEnabled)
    val reduceMotion = remember(context) { isReduceMotionEnabled(context) }

    val deckSizeRef = remember { DeckSizeRef() }

    val translationAnim = remember(cardKey) { Animatable(Offset.Zero, Offset.VectorConverter) }
    val flightProgress = remember(cardKey) { Animatable(0f) }
    val dragOffsetX = remember(cardKey) { mutableFloatStateOf(0f) }
    val dragOffsetY = remember(cardKey) { mutableFloatStateOf(0f) }
    val isDraggingState = remember(cardKey) { mutableStateOf(false) }
    val gripX = remember(cardKey) { mutableFloatStateOf(0f) }
    val gripY = remember(cardKey) { mutableFloatStateOf(0f) }
    val isAdvancingState = remember(cardKey) { mutableStateOf(false) }
    val activeJobRef = remember(cardKey) { ActiveJobRef() }
    val flightScalars = remember(cardKey) { FlightPoseScalars() }
    val dragFeedback = remember(cardKey) { PlaybackDragFeedback() }

    LaunchedEffect(cardKey) {
        controller.isAdvancing = false
    }

    DisposableEffect(cardKey) {
        onDispose {
            activeJobRef.job?.cancel()
            activeJobRef.isReturning = false
        }
    }

    fun launchAdvance(
        destinationDp: Vec2,
        velocityDp: Vec2,
        startX: Float,
        startY: Float,
        deckWidthDp: Float,
        deckHeightDp: Float,
    ) {
        if (isAdvancingState.value) return
        val speed = velocityDp.length
        val startLift = PlaybackCardMotion.liftScalar(startX, startY, deckWidthDp, deckHeightDp)

        flightScalars.hasFlight = true
        flightScalars.startX = startX
        flightScalars.startY = startY
        flightScalars.destX = destinationDp.x
        flightScalars.destY = destinationDp.y
        flightScalars.startLift = startLift

        if (reduceMotion) {
            flightScalars.startRotX = 0f
            flightScalars.startRotY = 0f
            flightScalars.startRotZ = 0f
            flightScalars.startScale = 1f
            flightScalars.startPivotX = 0.5f
            flightScalars.startPivotY = 0.5f
            flightScalars.startCornerDp = 0f
            flightScalars.startShadowAlpha = 0f
            flightScalars.endRotX = 0f
            flightScalars.endRotY = 0f
            flightScalars.endRotZ = 0f
            flightScalars.endScale = 1f
        } else {
            val gx = gripX.floatValue
            val gy = gripY.floatValue
            if (startLift > 0f) {
                val startDist = max(1f, hypot(startX, startY))
                val sDirX = startX / startDist
                val sDirY = startY / startDist
                val sTiltRad = PlaybackCardMotion.DRAG_TILT_RAD * startLift
                val sRollRad = PlaybackCardMotion.DRAG_ROLL_RAD * startLift *
                    PlaybackCardMotion.spinScalar(gx, gy, deckWidthDp, deckHeightDp, sDirX, sDirY)
                val sVisualLift = min(1f, startLift * 2f)
                flightScalars.startRotX = PlaybackCardMotion.radToDeg(sTiltRad * sDirY)
                flightScalars.startRotY = PlaybackCardMotion.radToDeg(-sTiltRad * sDirX)
                flightScalars.startRotZ = PlaybackCardMotion.radToDeg(sRollRad)
                flightScalars.startScale = 1f - PlaybackCardMotion.DRAG_SCALE_DROP * startLift
                flightScalars.startPivotX = if (deckWidthDp > 0f) {
                    ((deckWidthDp / 2f + gx) / deckWidthDp).coerceIn(0f, 1f)
                } else {
                    0.5f
                }
                flightScalars.startPivotY = if (deckHeightDp > 0f) {
                    ((deckHeightDp / 2f + gy) / deckHeightDp).coerceIn(0f, 1f)
                } else {
                    0.5f
                }
                flightScalars.startCornerDp = PlaybackCardMotion.CARD_LIFT_CORNER_RADIUS_DP * sVisualLift
                flightScalars.startShadowAlpha = PlaybackCardMotion.MAX_SHADOW_ALPHA * sVisualLift
            } else {
                flightScalars.startRotX = 0f
                flightScalars.startRotY = 0f
                flightScalars.startRotZ = 0f
                flightScalars.startScale = 1f
                flightScalars.startPivotX = 0.5f
                flightScalars.startPivotY = 0.5f
                flightScalars.startCornerDp = 0f
                flightScalars.startShadowAlpha = 0f
            }

            val energy = min(1f, max(0f, speed) / PlaybackCardMotion.FLIGHT_ENERGY_SPEED_DP_PER_SEC)
            val destDist = max(1f, hypot(destinationDp.x, destinationDp.y))
            val dDirX = destinationDp.x / destDist
            val dDirY = destinationDp.y / destDist
            val endTiltRad = PlaybackCardMotion.FLIGHT_BASE_TILT_RAD + energy * PlaybackCardMotion.FLIGHT_EXTRA_TILT_RAD
            val endRollRad = (PlaybackCardMotion.FLIGHT_BASE_ROLL_RAD + energy * PlaybackCardMotion.FLIGHT_EXTRA_ROLL_RAD) *
                PlaybackCardMotion.spinScalar(gx, gy, deckWidthDp, deckHeightDp, dDirX, dDirY)
            flightScalars.endRotX = PlaybackCardMotion.radToDeg(endTiltRad * dDirY)
            flightScalars.endRotY = PlaybackCardMotion.radToDeg(-endTiltRad * dDirX)
            flightScalars.endRotZ = PlaybackCardMotion.radToDeg(endRollRad)
            flightScalars.endScale = PlaybackCardMotion.FLIGHT_SCALE
        }

        activeJobRef.job?.cancel()
        activeJobRef.isReturning = false
        isDraggingState.value = false
        isAdvancingState.value = true
        controller.isAdvancing = true
        latestOnFeedback(CardFeedbackEvent.Flick)

        val durationMs = (PlaybackCardMotion.flightDurationSec(speed, reduceMotion) * 1000f).toInt()
        activeJobRef.job = scope.launch {
            flightProgress.snapTo(0f)
            flightProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = durationMs,
                    easing = if (reduceMotion) LinearEasing else LinearOutSlowInEasing,
                ),
            )
            // Decide whether the deck is empty only once the card has cleared the screen.
            latestOnAdvance()
        }
    }

    fun launchReturn(velocityDp: Vec2, startX: Float, startY: Float) {
        if (isAdvancingState.value) return
        val releaseDist = hypot(startX, startY)
        val shouldWatchLanding = dragFeedback.didMove && releaseDist > PlaybackDragFeedback.HOME_RADIUS_DP
        if (shouldWatchLanding) {
            (haptics as? AndroidHapticsEngine)?.prepareCardImpact()
        }
        activeJobRef.job?.cancel()
        activeJobRef.isReturning = true
        activeJobRef.job = scope.launch {
            var settledEmitted = false
            val onAnimationFrame: Animatable<Offset, AnimationVector2D>.() -> Unit = {
                if (shouldWatchLanding && !settledEmitted &&
                    PlaybackCardMotion.hasReachedHomeLanding(value.x, value.y, startX, startY)
                ) {
                    settledEmitted = true
                    dragFeedback.reset()
                    latestOnFeedback(CardFeedbackEvent.Settle)
                }
            }
            try {
                translationAnim.snapTo(Offset(startX, startY))
                isDraggingState.value = false
                if (reduceMotion) {
                    translationAnim.animateTo(
                        targetValue = Offset.Zero,
                        animationSpec = tween(
                            durationMillis = (PlaybackCardMotion.REDUCED_MOTION_DURATION_SEC * 1000f).toInt(),
                        ),
                        block = onAnimationFrame,
                    )
                } else {
                    translationAnim.animateTo(
                        targetValue = Offset.Zero,
                        initialVelocity = Offset(velocityDp.x, velocityDp.y),
                        animationSpec = spring(
                            dampingRatio = PlaybackCardMotion.RETURN_SPRING_DAMPING,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        block = onAnimationFrame,
                    )
                }
                if (shouldWatchLanding && !settledEmitted) {
                    settledEmitted = true
                    latestOnFeedback(CardFeedbackEvent.Settle)
                }
                gripX.floatValue = 0f
                gripY.floatValue = 0f
                dragOffsetX.floatValue = 0f
                dragOffsetY.floatValue = 0f
                dragFeedback.reset()
            } finally {
                activeJobRef.isReturning = false
            }
        }
    }

    LaunchedEffect(controller, cardKey) {
        controller.onProgrammaticAdvance = {
            val sizePx = deckSizeRef.size
            val pxPerDp = density.density.coerceAtLeast(1f)
            val deckSizeDp = DeckSize(sizePx.width / pxPerDp, sizePx.height / pxPerDp)
            if (!isAdvancingState.value && deckSizeDp.isValid) {
                val dest = PlaybackFlick.exitPoint(Vec2(-1f, -0.18f), deckSizeDp)
                val curX = if (isDraggingState.value) dragOffsetX.floatValue else translationAnim.value.x
                val curY = if (isDraggingState.value) dragOffsetY.floatValue else translationAnim.value.y
                launchAdvance(
                    destinationDp = dest,
                    velocityDp = Vec2.ZERO,
                    startX = curX,
                    startY = curY,
                    deckWidthDp = deckSizeDp.width,
                    deckHeightDp = deckSizeDp.height,
                )
            }
        }
        controller.onPrepareDismissal = {
            isAdvancingState.value = true
            isDraggingState.value = false
            activeJobRef.isReturning = false
            activeJobRef.job?.cancel()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { deckSizeRef.size = it }
            .semantics {
                if (gesturesEnabled && !isAdvancingState.value) {
                    customActions = listOf(
                        CustomAccessibilityAction("Next tap") {
                            controller.advance()
                            true
                        },
                    )
                }
            }
            .pointerInput(cardKey) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (!latestGesturesEnabled || isAdvancingState.value) return@awaitEachGesture
                    val pxPerDp = this@pointerInput.density.coerceAtLeast(1f)
                    val deckSizeDp = DeckSize(
                        width = this@pointerInput.size.width / pxPerDp,
                        height = this@pointerInput.size.height / pxPerDp,
                    )
                    (haptics as? AndroidHapticsEngine)?.prepareCardImpact()

                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var dragStarted = false
                    val touchDownPos = down.position
                    val touchSlopPx = viewConfiguration.touchSlop
                    var activePointerId = down.id
                    var cancelled = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == activePointerId }
                            ?: event.changes.firstOrNull()
                            ?: break

                        if (!change.pressed) {
                            break
                        }
                        if (change.isConsumed || !latestGesturesEnabled || isAdvancingState.value) {
                            cancelled = true
                            break
                        }

                        val deltaPx = change.positionChange()
                        if (!dragStarted) {
                            val totalDistPx = (change.position - touchDownPos).getDistance()
                            if (totalDistPx < touchSlopPx) {
                                tracker.addPosition(change.uptimeMillis, change.position)
                                continue
                            }
                            dragStarted = true
                            if (activeJobRef.isReturning) {
                                // Catch returning card seamlessly at its displayed offset.
                                activeJobRef.job?.cancel()
                                activeJobRef.isReturning = false
                                if (!isDraggingState.value) {
                                    val cur = translationAnim.value
                                    dragOffsetX.floatValue = cur.x
                                    dragOffsetY.floatValue = cur.y
                                }
                            } else {
                                val centerX = this@pointerInput.size.width / 2f
                                val centerY = this@pointerInput.size.height / 2f
                                gripX.floatValue = (touchDownPos.x - centerX) / pxPerDp
                                gripY.floatValue = (touchDownPos.y - centerY) / pxPerDp
                                dragOffsetX.floatValue = 0f
                                dragOffsetY.floatValue = 0f
                            }
                            dragOffsetX.floatValue += (change.position.x - touchDownPos.x) / pxPerDp
                            dragOffsetY.floatValue += (change.position.y - touchDownPos.y) / pxPerDp
                            isDraggingState.value = true
                        } else if (deltaPx != Offset.Zero) {
                            val nextX = dragOffsetX.floatValue + deltaPx.x / pxPerDp
                            val nextY = dragOffsetY.floatValue + deltaPx.y / pxPerDp
                            dragOffsetX.floatValue = nextX
                            dragOffsetY.floatValue = nextY

                            val distDp = hypot(nextX, nextY)
                            val nowSec = change.uptimeMillis / 1000.0
                            val cue = dragFeedback.update(distDp, deckSizeDp, nowSec)
                            if (cue != null) {
                                latestOnFeedback(cue)
                            }
                        }
                        tracker.addPosition(change.uptimeMillis, change.position)
                        change.consume()
                        activePointerId = change.id
                    }

                    if (!dragStarted) return@awaitEachGesture
                    val rawVelocityPx = tracker.calculateVelocity()
                    val velocityDp = if (cancelled) {
                        Vec2.ZERO
                    } else {
                        Vec2(rawVelocityPx.x / pxPerDp, rawVelocityPx.y / pxPerDp)
                    }
                    val finalX = dragOffsetX.floatValue
                    val finalY = dragOffsetY.floatValue
                    val flick = PlaybackFlick(translation = Vec2(finalX, finalY), velocity = velocityDp)
                    val destination = if (!cancelled) flick.destination(deckSizeDp) else null
                    if (destination != null) {
                        launchAdvance(
                            destinationDp = destination,
                            velocityDp = velocityDp,
                            startX = finalX,
                            startY = finalY,
                            deckWidthDp = deckSizeDp.width,
                            deckHeightDp = deckSizeDp.height,
                        )
                    } else {
                        launchReturn(velocityDp = velocityDp, startX = finalX, startY = finalY)
                    }
                }
            },
    ) {
        // Back preview card (full-bleed, non-interactive, hidden from accessibility)
        if (hasPreview) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(0f)
                    .background(FlashpaperColors.SurfaceDark)
                    .graphicsLayer {
                        val pxPerDp = this.density.coerceAtLeast(1f)
                        val deckW = size.width / pxPerDp
                        val deckH = size.height / pxPerDp
                        val revealProgress = if (isAdvancingState.value) {
                            val p = flightProgress.value.coerceIn(0f, 1f)
                            val baseLift = if (flightScalars.hasFlight) flightScalars.startLift else 0f
                            lerpFloat(baseLift * 0.8f, 1f, p)
                        } else {
                            val tx = if (isDraggingState.value) dragOffsetX.floatValue else translationAnim.value.x
                            val ty = if (isDraggingState.value) dragOffsetY.floatValue else translationAnim.value.y
                            PlaybackCardMotion.liftScalar(tx, ty, deckW, deckH) * 0.8f
                        }
                        alpha = PlaybackCardMotion.backCardRevealAlpha(revealProgress)
                    }
                    .clearAndSetSemantics { },
            ) {
                previewContent()
            }
        }

        // Front active card with finger-pivoted 3D perspective & dynamic shadow/corners
        // computed strictly in draw/layer phase with zero per-frame allocations.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(1f)
                .graphicsLayer {
                    val pxPerDp = this.density.coerceAtLeast(1f)
                    val deckW = size.width / pxPerDp
                    val deckH = size.height / pxPerDp
                    val maxDimDp = max(deckW, deckH).coerceAtLeast(320f)
                    // Compose cameraDistance is in multiples of 72dp * density; match Apple's 2.5 * maxDim.
                    cameraDistance = ((maxDimDp * PlaybackCardMotion.PERSPECTIVE_FACTOR) / 72f) * this.density

                    val advancing = isAdvancingState.value
                    val p = if (advancing) flightProgress.value.coerceIn(0f, 1f) else 0f

                    val transDpX: Float
                    val transDpY: Float
                    val rotX: Float
                    val rotY: Float
                    val rotZ: Float
                    val cardScale: Float
                    val pivotX: Float
                    val pivotY: Float
                    val cornerRadiusDp: Float
                    val shadowAlpha: Float

                    if (advancing && flightScalars.hasFlight) {
                        if (reduceMotion) {
                            transDpX = flightScalars.startX
                            transDpY = flightScalars.startY
                            rotX = 0f
                            rotY = 0f
                            rotZ = 0f
                            cardScale = 1f
                            pivotX = 0.5f
                            pivotY = 0.5f
                            cornerRadiusDp = 0f
                            shadowAlpha = 0f
                        } else {
                            transDpX = lerpFloat(flightScalars.startX, flightScalars.destX, p)
                            transDpY = lerpFloat(flightScalars.startY, flightScalars.destY, p)
                            rotX = lerpFloat(flightScalars.startRotX, flightScalars.endRotX, p)
                            rotY = lerpFloat(flightScalars.startRotY, flightScalars.endRotY, p)
                            rotZ = lerpFloat(flightScalars.startRotZ, flightScalars.endRotZ, p)
                            cardScale = lerpFloat(flightScalars.startScale, flightScalars.endScale, p)
                            pivotX = lerpFloat(flightScalars.startPivotX, 0.5f, p)
                            pivotY = lerpFloat(flightScalars.startPivotY, 0.5f, p)
                            cornerRadiusDp = lerpFloat(
                                flightScalars.startCornerDp,
                                PlaybackCardMotion.CARD_LIFT_CORNER_RADIUS_DP,
                                p,
                            )
                            shadowAlpha = lerpFloat(
                                flightScalars.startShadowAlpha,
                                PlaybackCardMotion.MAX_SHADOW_ALPHA,
                                p,
                            )
                        }
                    } else {
                        if (isDraggingState.value) {
                            transDpX = dragOffsetX.floatValue
                            transDpY = dragOffsetY.floatValue
                        } else {
                            val animOffset = translationAnim.value
                            transDpX = animOffset.x
                            transDpY = animOffset.y
                        }
                        val amount = PlaybackCardMotion.liftScalar(transDpX, transDpY, deckW, deckH)
                        if (amount <= 0f || reduceMotion) {
                            rotX = 0f
                            rotY = 0f
                            rotZ = 0f
                            cardScale = 1f
                            pivotX = 0.5f
                            pivotY = 0.5f
                            cornerRadiusDp = 0f
                            shadowAlpha = 0f
                        } else {
                            val gx = gripX.floatValue
                            val gy = gripY.floatValue
                            val dist = max(1f, hypot(transDpX, transDpY))
                            val dirX = transDpX / dist
                            val dirY = transDpY / dist
                            val tiltRad = PlaybackCardMotion.DRAG_TILT_RAD * amount
                            val rollRad = PlaybackCardMotion.DRAG_ROLL_RAD * amount *
                                PlaybackCardMotion.spinScalar(gx, gy, deckW, deckH, dirX, dirY)
                            val visualLift = min(1f, amount * 2f)
                            rotX = PlaybackCardMotion.radToDeg(tiltRad * dirY)
                            rotY = PlaybackCardMotion.radToDeg(-tiltRad * dirX)
                            rotZ = PlaybackCardMotion.radToDeg(rollRad)
                            cardScale = 1f - PlaybackCardMotion.DRAG_SCALE_DROP * amount
                            pivotX = if (deckW > 0f) ((deckW / 2f + gx) / deckW).coerceIn(0f, 1f) else 0.5f
                            pivotY = if (deckH > 0f) ((deckH / 2f + gy) / deckH).coerceIn(0f, 1f) else 0.5f
                            cornerRadiusDp = PlaybackCardMotion.CARD_LIFT_CORNER_RADIUS_DP * visualLift
                            shadowAlpha = PlaybackCardMotion.MAX_SHADOW_ALPHA * visualLift
                        }
                    }

                    translationX = transDpX * pxPerDp
                    translationY = transDpY * pxPerDp
                    rotationX = rotX
                    rotationY = rotY
                    rotationZ = rotZ
                    scaleX = cardScale
                    scaleY = cardScale
                    transformOrigin = TransformOrigin(pivotX, pivotY)
                    alpha = if (reduceMotion && advancing) {
                        (1f - p).coerceIn(0f, 1f)
                    } else {
                        1f
                    }

                    val cornerPx = cornerRadiusDp * pxPerDp
                    val shouldClip = cornerPx > 0.5f
                    val shapeIndex = if (shouldClip) {
                        (cornerRadiusDp * CORNER_SHAPE_STEPS_PER_DP)
                            .roundToInt()
                            .coerceIn(1, CORNER_SHAPE_MAX_INDEX)
                    } else {
                        0
                    }
                    shape = LIFT_CORNER_SHAPES[shapeIndex]
                    clip = shouldClip

                    if (shadowAlpha > 0.01f) {
                        shadowElevation = (18f * shadowAlpha / PlaybackCardMotion.MAX_SHADOW_ALPHA) * pxPerDp
                        val shadowColor = Color.Black.copy(alpha = shadowAlpha)
                        ambientShadowColor = shadowColor
                        spotShadowColor = shadowColor
                    } else {
                        shadowElevation = 0f
                        ambientShadowColor = Color.Transparent
                        spotShadowColor = Color.Transparent
                    }
                },
        ) {
            frontContent()
        }
    }
}

private fun lerpFloat(start: Float, end: Float, fraction: Float): Float =
    start + (end - start) * fraction
