package com.joeblau.flashpaper.feature.auth

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.WbCloudy
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import com.joeblau.flashpaper.core.design.R as DesignR

/**
 * Exact 7-step onboarding sequence matching `OnboardingStep` in
 * `apple/Flashpaper/Types/Root/OnboardingPhotoStack.swift`.
 */
enum class OnboardingStep(
    val stepIndex: Int,
    @DrawableRes val photoResId: Int,
    val ambientColor: Color,
    val isRequired: Boolean,
) {
    GOOGLE_ACCOUNT(
        stepIndex = 0,
        photoResId = DesignR.drawable.onboarding_cloud,
        ambientColor = Color(0xFF007AFF), // iOS .systemBlue
        isRequired = true,
    ),
    CAMERA(
        stepIndex = 1,
        photoResId = DesignR.drawable.onboarding_camera,
        ambientColor = Color(0xFF007AFF), // iOS .systemBlue
        isRequired = true,
    ),
    MICROPHONE(
        stepIndex = 2,
        photoResId = DesignR.drawable.onboarding_microphone,
        ambientColor = Color(0xFF5856D6), // iOS .systemIndigo
        isRequired = true,
    ),
    NOTIFICATIONS(
        stepIndex = 3,
        photoResId = DesignR.drawable.onboarding_notification,
        ambientColor = Color(0xFFFF2D55), // iOS .systemPink
        isRequired = false,
    ),
    LOCATION(
        stepIndex = 4,
        photoResId = DesignR.drawable.onboarding_bridge,
        ambientColor = Color(0xFFFF9500), // iOS .systemOrange
        isRequired = false,
    ),
    MOTION(
        stepIndex = 5,
        photoResId = DesignR.drawable.onboarding_drive,
        ambientColor = Color(0xFF34C759), // iOS .systemGreen
        isRequired = false,
    ),
    WEATHER(
        stepIndex = 6,
        photoResId = DesignR.drawable.onboarding_storm,
        ambientColor = Color(0xFFAF52DE), // iOS .systemPurple
        isRequired = false,
    ),
    ;

    val stepNumber: Int get() = stepIndex + 1

    val badgeIcon: ImageVector
        get() = when (this) {
            GOOGLE_ACCOUNT -> Icons.Rounded.Cloud
            CAMERA -> Icons.Rounded.PhotoCamera
            MICROPHONE -> Icons.Rounded.Mic
            NOTIFICATIONS -> Icons.Rounded.Notifications
            LOCATION -> Icons.Rounded.LocationOn
            MOTION -> Icons.Rounded.DirectionsRun
            WEATHER -> Icons.Rounded.WbCloudy
        }

    companion object {
        val totalSteps: Int get() = entries.size

        fun fromIndex(index: Int): OnboardingStep {
            val wrapped = ((index % entries.size) + entries.size) % entries.size
            return entries[wrapped]
        }
    }
}

/**
 * Pure Kotlin geometry, modular ring-wrapping, ambient drift, and tilt-parallax math
 * mirroring `OnboardingPhotoStack.swift` 1:1 for deterministic JVM verification.
 */
object OnboardingPhotoStackMath {
    const val CARD_COUNT: Int = 7
    const val VISIBLE_SLOT_COUNT: Int = 5
    const val TRANSITION_DURATION_MS: Int = 520
    const val CARD_WIDTH_FACTOR: Float = 0.44f
    const val CARD_HEIGHT_FACTOR: Float = 0.55f
    const val CARD_CORNER_RADIUS_FACTOR: Float = 0.16f
    const val BADGE_SIZE_FACTOR: Float = 0.205f
    const val BADGE_OFFSET_Y_FACTOR: Float = 0.26f
    const val BADGE_ICON_FACTOR: Float = 0.094f
    const val STAGE_ASPECT_DIVISOR: Float = 0.84f

    const val FOREGROUND_Z_INDEX: Float = 48f
    const val BADGE_Z_INDEX: Float = 96f

    const val FOREGROUND_DRIFT_DP: Float = 2f
    const val BACKGROUND_DRIFT_DP: Float = 5f
    const val FOREGROUND_TILT_DP: Float = 6f
    const val BACKGROUND_TILT_DP: Float = -4f

    @Stable
    data class CardPose(
        val offsetXFactor: Float,
        val offsetYFactor: Float,
        val scale: Float,
        val rollRadians: Float,
        val yawRadians: Float,
    ) {
        val rollDegrees: Float get() = (rollRadians * 180.0 / PI).toFloat()
        val yawDegrees: Float get() = (yawRadians * 180.0 / PI).toFloat()
    }

    @Stable
    data class CardSlotAssignment(
        val cardIndex: Int,
        val slot: Int,
        val distance: Int,
        val visible: Boolean,
        val isForeground: Boolean,
        val pose: CardPose,
        val alpha: Float,
        val zIndex: Float,
    )

    /** Exact 5-slot 3D poses from `OnboardingPhotoStack.swift:41-47`. */
    val POSES: List<CardPose> = listOf(
        CardPose(offsetXFactor = 0f, offsetYFactor = -0.035f, scale = 1f, rollRadians = -0.042f, yawRadians = 0.08f),
        CardPose(offsetXFactor = 0.385f, offsetYFactor = -0.125f, scale = 0.55f, rollRadians = 0.15f, yawRadians = -0.34f),
        CardPose(offsetXFactor = 0.345f, offsetYFactor = 0.238f, scale = 0.43f, rollRadians = -0.10f, yawRadians = -0.20f),
        CardPose(offsetXFactor = -0.372f, offsetYFactor = 0.165f, scale = 0.54f, rollRadians = 0.13f, yawRadians = 0.24f),
        CardPose(offsetXFactor = -0.363f, offsetYFactor = -0.226f, scale = 0.46f, rollRadians = -0.17f, yawRadians = 0.30f),
    )

    /** Reference unit matching `min(width, height / 0.84)`. */
    fun referenceUnit(stageWidth: Float, stageHeight: Float): Float =
        min(stageWidth, stageHeight / STAGE_ASPECT_DIVISOR).coerceAtLeast(1f)

    /**
     * Maps [cardIndex] onto the circular 5-slot perspective ring centered on [focusIndex].
     * Two neighbors stay visible on either side; the remaining cards sit hidden behind slot 0.
     */
    fun resolveAssignment(
        cardIndex: Int,
        focusIndex: Int,
        totalCards: Int = CARD_COUNT,
    ): CardSlotAssignment {
        require(totalCards > 0) { "totalCards must be positive" }
        val normalizedFocus = ((focusIndex % totalCards) + totalCards) % totalCards
        val normalizedCard = ((cardIndex % totalCards) + totalCards) % totalCards
        val offset = (normalizedCard - normalizedFocus + totalCards) % totalCards
        val distance = min(offset, totalCards - offset)
        val visible = distance <= POSES.size / 2
        val slot = if (!visible) {
            0
        } else if (offset == distance) {
            distance
        } else {
            POSES.size - distance
        }
        val isForeground = distance == 0
        val zIndex = when {
            isForeground -> FOREGROUND_Z_INDEX
            visible -> (24f - distance * 4f)
            else -> 0f
        }
        return CardSlotAssignment(
            cardIndex = normalizedCard,
            slot = slot,
            distance = distance,
            visible = visible,
            isForeground = isForeground,
            pose = POSES[slot],
            alpha = if (visible) 1f else 0f,
            zIndex = zIndex,
        )
    }

    fun resolveAll(
        focusIndex: Int,
        totalCards: Int = CARD_COUNT,
    ): List<CardSlotAssignment> = List(totalCards) { index ->
        resolveAssignment(cardIndex = index, focusIndex = focusIndex, totalCards = totalCards)
    }

    /**
     * Monotonic, phase-locked sinusoidal vertical drift matching `OnboardingPhotoStack.swift:145-153`.
     */
    fun driftOffsetDp(
        cardIndex: Int,
        isForeground: Boolean,
        elapsedSeconds: Double,
    ): Float {
        val halfCycleSeconds = 2.6 + cardIndex * 0.27
        val fullCycleSeconds = 2.0 * halfCycleSeconds
        val rawPhase = (elapsedSeconds + cardIndex * 1.65) % fullCycleSeconds
        val phase = if (rawPhase < 0.0) rawPhase + fullCycleSeconds else rawPhase
        val wave = -cos((phase / fullCycleSeconds) * 2.0 * PI)
        val amplitude = if (isForeground) FOREGROUND_DRIFT_DP else BACKGROUND_DRIFT_DP
        return (wave * amplitude).toFloat()
    }

    /**
     * Horizontal parallax displacement in dp matching Apple `depth = foreground ? 6 : -4`.
     */
    fun tiltParallaxX(tiltX: Float, isForeground: Boolean): Float =
        tiltX.coerceIn(-1f, 1f) * if (isForeground) FOREGROUND_TILT_DP else BACKGROUND_TILT_DP

    /**
     * Subtle vertical parallax displacement in dp for pitch response.
     */
    fun tiltParallaxY(tiltY: Float, isForeground: Boolean): Float =
        tiltY.coerceIn(-1f, 1f) * if (isForeground) 3.5f else -2.5f
}

/**
 * Normalized device tilt in `[-1f, 1f]` along horizontal (`tiltX`) and vertical (`tiltY`) axes.
 */
@Stable
data class DeviceTilt(
    val tiltX: Float = 0f,
    val tiltY: Float = 0f,
)

/**
 * Checks whether the Android system Animator Duration Scale is set to 0 (Reduce Motion).
 */
internal fun isSystemReduceMotionEnabled(context: Context): Boolean = runCatching {
    val scale = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    scale == 0f
}.getOrDefault(false)

/**
 * Zero-allocation primitive tilt state backed by two [MutableFloatState] instances so sensor
 * callbacks never allocate per-event [DeviceTilt] objects and reads inside `Modifier.graphicsLayer`
 * cause zero recompositions per frame.
 */
@Stable
internal class DeviceTiltState(
    val tiltX: MutableFloatState = mutableFloatStateOf(0f),
    val tiltY: MutableFloatState = mutableFloatStateOf(0f),
)

private const val TILT_DEADBAND = 0.002f

/**
 * Observes Android's rotation vector / gravity / accelerometer sensor inside [LifecycleResumeEffect]
 * (`ON_RESUME` / `ON_PAUSE`) at [SensorManager.SENSOR_DELAY_UI] (~33ms) with a `0.002f` deadband
 * and zero per-event heap allocations.
 */
@Composable
internal fun rememberDeviceTiltState(enabled: Boolean): DeviceTiltState {
    val context = LocalContext.current
    val tiltState = remember { DeviceTiltState() }

    LifecycleResumeEffect(context, enabled) {
        if (!enabled) {
            tiltState.tiltX.floatValue = 0f
            tiltState.tiltY.floatValue = 0f
            return@LifecycleResumeEffect onPauseOrDispose {}
        }

        val sensorManager = runCatching {
            context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        }.getOrNull()

        val sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (sensorManager == null || sensor == null) {
            tiltState.tiltX.floatValue = 0f
            tiltState.tiltY.floatValue = 0f
            return@LifecycleResumeEffect onPauseOrDispose {}
        }

        val rotationMatrix = FloatArray(9)
        val orientation = FloatArray(3)
        var filteredX = tiltState.tiltX.floatValue
        var filteredY = tiltState.tiltY.floatValue
        var baselinePitch: Float? = null

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val rawX: Float
                val rawY: Float
                when (event.sensor.type) {
                    Sensor.TYPE_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                        SensorManager.getOrientation(rotationMatrix, orientation)
                        val pitch = orientation[1]
                        val roll = orientation[2]
                        val basePitch = baselinePitch ?: pitch.also { baselinePitch = it }
                        rawX = (roll / 0.55f).coerceIn(-1f, 1f)
                        rawY = ((pitch - basePitch) / 0.55f).coerceIn(-1f, 1f)
                    }

                    else -> {
                        // Gravity / Accelerometer fallback (m/s^2)
                        val gx = event.values.getOrElse(0) { 0f }
                        val gy = event.values.getOrElse(1) { 0f }
                        rawX = (-gx / 4.8f).coerceIn(-1f, 1f)
                        rawY = ((gy - 5.0f) / 4.8f).coerceIn(-1f, 1f)
                    }
                }
                val smoothing = 0.14f
                filteredX += (rawX - filteredX) * smoothing
                filteredY += (rawY - filteredY) * smoothing
                if (abs(filteredX - tiltState.tiltX.floatValue) >= TILT_DEADBAND) {
                    tiltState.tiltX.floatValue = filteredX
                }
                if (abs(filteredY - tiltState.tiltY.floatValue) >= TILT_DEADBAND) {
                    tiltState.tiltY.floatValue = filteredY
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val registered = runCatching {
            sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        }.getOrDefault(false)

        onPauseOrDispose {
            if (registered) {
                runCatching { sensorManager.unregisterListener(listener) }
            }
        }
    }

    return tiltState
}

/**
 * Observes Android's rotation vector / gravity / accelerometer sensor to drive smooth 3D
 * gyroscope/accelerometer parallax on the onboarding photo carousel.
 */
@Composable
fun rememberDeviceTiltParallax(enabled: Boolean): State<DeviceTilt> {
    val tiltState = rememberDeviceTiltState(enabled = enabled)
    return remember(tiltState) {
        derivedStateOf {
            DeviceTilt(
                tiltX = tiltState.tiltX.floatValue,
                tiltY = tiltState.tiltY.floatValue,
            )
        }
    }
}

/**
 * 1:1 Jetpack Compose recreation of Apple's signature 3D [OnboardingPhotoStack]:
 * - Displays all 7 bundled 4:5 portrait photographs from `:core:design` arranged in the exact
 *   5-slot circular 3D perspective ring (2 hidden cards wait behind center so every step transition
 *   preserves each photo's visual identity).
 * - Smooth monotonic phase-locked vertical ambient drift.
 * - Live gyroscope/accelerometer 3D tilt parallax (`rotationX`, `rotationY`, `cameraDistance`).
 * - Spring-driven initial fan-out entry, step-push card cycling, and frosted circular glass step badge.
 * - Full Reduce Motion compliance.
 */
@Composable
fun OnboardingPhotoStack(
    step: OnboardingStep,
    modifier: Modifier = Modifier,
    reduceMotionOverride: Boolean? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val isDark = isSystemInDarkTheme()
    val isInspectionMode = LocalInspectionMode.current
    val reduceMotion = reduceMotionOverride ?: remember(context) { isSystemReduceMotionEnabled(context) }

    var hasEntered by remember { mutableStateOf(reduceMotion) }
    LaunchedEffect(reduceMotion) {
        if (!hasEntered) {
            hasEntered = true
        }
    }

    // Monotonic wall-clock elapsed seconds for phase-locked ambient drift.
    // Kept as a State object (never read via `by` in composition) so reading `.value` inside
    // Modifier.graphicsLayer runs 100% in the RenderNode layer phase with zero recompositions/frame.
    val lifecycleOwner = LocalLifecycleOwner.current
    val elapsedSecondsState = remember { mutableDoubleStateOf(System.nanoTime() / 1_000_000_000.0) }
    LaunchedEffect(reduceMotion, lifecycleOwner) {
        if (reduceMotion) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                withFrameNanos { frameTimeNanos ->
                    elapsedSecondsState.doubleValue = frameTimeNanos / 1_000_000_000.0
                }
            }
        }
    }

    val tiltState = rememberDeviceTiltState(enabled = !reduceMotion)

    // Badge pop-in spring on every step change (0.82 -> 1.0 after 120ms delay, bounce ~0.2).
    val badgeScale = remember { Animatable(if (reduceMotion) 1f else 0.82f) }
    LaunchedEffect(step, reduceMotion) {
        if (reduceMotion) {
            badgeScale.snapTo(1f)
        } else {
            badgeScale.snapTo(0.82f)
            delay(120L)
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 0.68f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            )
        }
    }

    val animatedBadgeTintState = animateColorAsState(
        targetValue = step.ambientColor,
        animationSpec = tween(durationMillis = if (reduceMotion) 120 else 360),
        label = "badgeTint",
    )

    val assignments = remember(step) { OnboardingPhotoStackMath.resolveAll(step.stepIndex) }
    val poseSpring = remember {
        spring<Float>(
            dampingRatio = 0.84f,
            stiffness = 210f,
        )
    }
    val glassBrush = remember(isDark) {
        if (isDark) {
            Brush.verticalGradient(
                colors = listOf(
                    Color(0xD92C2C2E),
                    Color(0xBF1C1C1E),
                ),
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(
                    Color(0xE8FFFFFF),
                    Color(0xCCF2F2F7),
                ),
            )
        }
    }
    val glassBorder = if (isDark) {
        Color.White.copy(alpha = 0.24f)
    } else {
        Color.White.copy(alpha = 0.85f)
    }

    BoxWithConstraints(
        modifier = modifier.clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val stageWidthDp = maxWidth.value
        val stageHeightDp = maxHeight.value
        val unitDp = OnboardingPhotoStackMath.referenceUnit(stageWidthDp, stageHeightDp)
        val cardWidthDp = unitDp * OnboardingPhotoStackMath.CARD_WIDTH_FACTOR
        val cardHeightDp = unitDp * OnboardingPhotoStackMath.CARD_HEIGHT_FACTOR
        val cornerRadiusDp = cardWidthDp * OnboardingPhotoStackMath.CARD_CORNER_RADIUS_FACTOR
        val badgeSizeDp = unitDp * OnboardingPhotoStackMath.BADGE_SIZE_FACTOR
        val badgeOffsetYDp = unitDp * OnboardingPhotoStackMath.BADGE_OFFSET_Y_FACTOR
        val badgeIconSizeDp = unitDp * OnboardingPhotoStackMath.BADGE_ICON_FACTOR

        val cardWidthPx = with(density) { cardWidthDp.dp.roundToPx() }.coerceAtLeast(1)
        val cardHeightPx = with(density) { cardHeightDp.dp.roundToPx() }.coerceAtLeast(1)
        val cardShape = remember(cornerRadiusDp) { RoundedCornerShape(cornerRadiusDp.dp) }
        val cameraDistanceValue = 14f * density.density

        assignments.forEach { assignment ->
            val cardStep = OnboardingStep.entries[assignment.cardIndex]
            val targetOffsetX = if (hasEntered) unitDp * assignment.pose.offsetXFactor else 0f
            val targetOffsetY = if (hasEntered) unitDp * assignment.pose.offsetYFactor else 0f
            val targetScale = if (hasEntered) assignment.pose.scale else 0.65f
            val targetRoll = if (hasEntered) assignment.pose.rollDegrees else 0f
            val targetYaw = if (hasEntered) assignment.pose.yawDegrees else 0f
            val targetAlpha = if (hasEntered) assignment.alpha else 0f

            val animOffsetXState = animateFloatAsState(
                targetValue = targetOffsetX,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardOffsetX_${assignment.cardIndex}",
            )
            val animOffsetYState = animateFloatAsState(
                targetValue = targetOffsetY,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardOffsetY_${assignment.cardIndex}",
            )
            val animScaleState = animateFloatAsState(
                targetValue = targetScale,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardScale_${assignment.cardIndex}",
            )
            val animRollState = animateFloatAsState(
                targetValue = targetRoll,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardRoll_${assignment.cardIndex}",
            )
            val animYawState = animateFloatAsState(
                targetValue = targetYaw,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardYaw_${assignment.cardIndex}",
            )
            val animAlphaState = animateFloatAsState(
                targetValue = targetAlpha,
                animationSpec = if (reduceMotion) tween(180) else poseSpring,
                label = "cardAlpha_${assignment.cardIndex}",
            )

            val shadowModifier = if (assignment.alpha > 0f) {
                Modifier.shadow(
                    elevation = if (assignment.isForeground) 16.dp else 8.dp,
                    shape = cardShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = 0.24f),
                    spotColor = Color.Black.copy(alpha = 0.28f),
                )
            } else {
                Modifier
            }

            Box(
                modifier = Modifier
                    .zIndex(assignment.zIndex)
                    .size(width = cardWidthDp.dp, height = cardHeightDp.dp)
                    .graphicsLayer {
                        val animAlpha = animAlphaState.value.coerceIn(0f, 1f)
                        alpha = animAlpha
                        if (animAlpha <= 0f) return@graphicsLayer

                        val animOffsetX = animOffsetXState.value
                        val animOffsetY = animOffsetYState.value
                        val animScale = animScaleState.value
                        val animRoll = animRollState.value
                        val animYaw = animYawState.value

                        val driftDp: Float
                        val parallaxXDp: Float
                        val parallaxYDp: Float
                        val tiltRotationY: Float
                        val tiltRotationX: Float
                        if (reduceMotion) {
                            driftDp = 0f
                            parallaxXDp = 0f
                            parallaxYDp = 0f
                            tiltRotationY = 0f
                            tiltRotationX = 0f
                        } else {
                            val elapsed = elapsedSecondsState.doubleValue
                            val tx = tiltState.tiltX.floatValue
                            val ty = tiltState.tiltY.floatValue
                            driftDp = OnboardingPhotoStackMath.driftOffsetDp(
                                cardIndex = assignment.cardIndex,
                                isForeground = assignment.isForeground,
                                elapsedSeconds = elapsed,
                            )
                            parallaxXDp = OnboardingPhotoStackMath.tiltParallaxX(tx, assignment.isForeground)
                            parallaxYDp = OnboardingPhotoStackMath.tiltParallaxY(ty, assignment.isForeground)
                            tiltRotationY = tx * if (assignment.isForeground) 5.5f else -3.0f
                            tiltRotationX = -ty * if (assignment.isForeground) 4.5f else -2.5f
                        }

                        translationX = (animOffsetX + parallaxXDp).dp.toPx()
                        translationY = (animOffsetY + driftDp + parallaxYDp).dp.toPx()
                        scaleX = animScale
                        scaleY = animScale
                        rotationZ = animRoll
                        rotationY = animYaw + tiltRotationY
                        rotationX = tiltRotationX
                        cameraDistance = cameraDistanceValue
                    }
                    .then(shadowModifier)
                    .clip(cardShape)
                    .border(
                        width = 1.dp,
                        color = Color.White.copy(alpha = 0.36f),
                        shape = cardShape,
                    ),
            ) {
                if (isInspectionMode) {
                    Image(
                        painter = painterResource(id = cardStep.photoResId),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    val imageRequest = remember(context, cardStep.photoResId, cardWidthPx, cardHeightPx) {
                        ImageRequest.Builder(context)
                            .data(cardStep.photoResId)
                            .size(cardWidthPx, cardHeightPx)
                            .build()
                    }
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Frosted circular glass step badge floating above the tilted foreground photo.
        Surface(
            modifier = Modifier
                .zIndex(OnboardingPhotoStackMath.BADGE_Z_INDEX)
                .size(badgeSizeDp.dp)
                .graphicsLayer {
                    val tx = if (reduceMotion) 0f else tiltState.tiltX.floatValue * 8f
                    val ty = if (reduceMotion) 0f else tiltState.tiltY.floatValue * 4f
                    translationX = tx.dp.toPx()
                    translationY = (badgeOffsetYDp + ty).dp.toPx()
                    scaleX = badgeScale.value
                    scaleY = badgeScale.value
                    cameraDistance = cameraDistanceValue
                },
            shape = CircleShape,
            color = Color.Transparent,
            shadowElevation = 12.dp,
            border = BorderStroke(1.dp, glassBorder),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(glassBrush, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Crossfade(
                    targetState = step,
                    animationSpec = tween(durationMillis = if (reduceMotion) 100 else 260),
                    label = "badgeIconCrossfade",
                ) { activeStep ->
                    Icon(
                        imageVector = activeStep.badgeIcon,
                        contentDescription = null,
                        tint = animatedBadgeTintState.value,
                        modifier = Modifier.size(badgeIconSizeDp.dp),
                    )
                }
            }
        }
    }
}
