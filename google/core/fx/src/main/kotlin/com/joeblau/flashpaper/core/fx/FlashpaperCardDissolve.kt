package com.joeblau.flashpaper.core.fx

import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private class NonSnapshotBoundsHolder {
    @Volatile
    var width: Int = 0

    @Volatile
    var height: Int = 0
}

private enum class LatchedDissolveMode {
    PENDING,
    FADE,
    SHADER,
}

/**
 * Session-scoped controller for the silent `0.52s` live-view seeded card burn dissolve transition
 * used when exiting Playback back to Camera (`FlashpaperCardDissolve` in `FlashpaperLaunchView.swift`).
 *
 * Pre-warms `Fire.png` and the AGSL `RuntimeShader` once per process via
 * [rememberFlashpaperCardDissolveState] + [FlashpaperAssetCache] so an immediate Back tap never
 * stalls on disk or shader setup.
 */
@Stable
class FlashpaperCardDissolveState(
    initialSeed: Float = BurnChoreography.randomCardSeed(),
) {
    var cardSeed: Float by mutableFloatStateOf(
        initialSeed.coerceIn(BurnChoreography.CARD_SEED_MIN, BurnChoreography.CARD_SEED_MAX),
    )
        private set

    var isDissolving: Boolean by mutableStateOf(false)
        private set

    var isCompleted: Boolean by mutableStateOf(false)
        private set

    /** Normalized dissolve progress in `[0, 1]` across `0.52s` (or `0.18s` under Reduce Motion). */
    var progress: Float by mutableFloatStateOf(0f)
        internal set

    /** Mapped shader burn time in `[0, 1.26]` (~2.423x speed). */
    val shaderTimeSec: Float
        get() = progress * BurnChoreography.LAUNCH_DURATION_SEC

    internal var fireBitmap: Bitmap? by mutableStateOf(
        FlashpaperAssetCache.cachedFireBitmap?.takeIf { !it.isRecycled },
    )
    private var pendingCompletion: (() -> Unit)? = null

    /**
     * Triggers the silent burn dissolve idempotently (subsequent calls while dissolving or
     * completed are ignored, matching Apple's `guard !isReturningToCamera`).
     */
    fun trigger(onComplete: () -> Unit = {}) {
        if (isDissolving || isCompleted) return
        pendingCompletion = onComplete
        progress = 0f
        isDissolving = true
    }

    /** Resets the state with a fresh random seed for a subsequent viewing session. */
    fun reset(newSeed: Float = BurnChoreography.randomCardSeed()) {
        cardSeed = newSeed.coerceIn(BurnChoreography.CARD_SEED_MIN, BurnChoreography.CARD_SEED_MAX)
        isDissolving = false
        isCompleted = false
        progress = 0f
        pendingCompletion = null
    }

    internal fun markCompleted(extraCallback: (() -> Unit)? = null) {
        if (isCompleted) return
        progress = 1f
        isDissolving = false
        isCompleted = true
        val callback = pendingCompletion
        pendingCompletion = null
        callback?.invoke()
        extraCallback?.invoke()
    }
}

/**
 * Remembers a [FlashpaperCardDissolveState] and asynchronously pre-warms `textures/Fire.png` and
 * the AGSL `RuntimeShader` in [FlashpaperAssetCache] off the main thread once per process
 * (matching `FlashpaperCardDissolve.init()`).
 *
 * Defaults [initialSeed] to `null` so [BurnChoreography.randomCardSeed] is evaluated once inside
 * [remember] rather than on every recomposition.
 */
@Composable
fun rememberFlashpaperCardDissolveState(
    initialSeed: Float? = null,
): FlashpaperCardDissolveState {
    val context = LocalContext.current
    val state = remember {
        FlashpaperCardDissolveState(
            initialSeed = initialSeed ?: BurnChoreography.randomCardSeed(),
        )
    }
    LaunchedEffect(context, state) {
        if (!isReduceMotionEnabled(context)) {
            val fire = state.fireBitmap?.takeIf { !it.isRecycled }
                ?: FlashpaperAssetCache.getOrLoadFireBitmap(context).also { state.fireBitmap = it }
            if (fire != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                FlashpaperAssetCache.warmCardDissolveShader(fire)
            }
        }
    }
    return state
}

/**
 * Reusable silent `0.52s` live-view seeded card burn dissolve container (`#59`).
 *
 * - **Single stable composable slot**: [content] always stays mounted in the exact same slot
 *   across `idle`, `dissolving`, `fadeFallback`, and `completed`, so live video/ExoPlayer views
 *   are never destroyed or remounted when a dissolve starts or completes.
 * - **Deferred phase reads**: `state.progress`, `state.shaderTimeSec`, and `fadeAlpha` are read
 *   exclusively in `graphicsLayer`, `drawWithContent`, and `Canvas` (zero per-frame recompositions).
 * - **API 33+ (Android 13+)**: single-pass `RenderEffect.createRuntimeShaderEffect` backed by
 *   process-cached `BurnShaderSource.CARD_DISSOLVE_AGSL` + 156 zero-alloc `EmberField` sparks.
 * - **API 29-32**: offscreen `BlendMode.DstIn` masking via a precomputed 64×32 radial LUT +
 *   OpenGL ES 3.0 instanced flame/ember surface (with cached-stroke Canvas fallback).
 * - **Reduce Motion / Cold Texture Fallback**: smooth `0.18s` ease-out alpha fade to `0`.
 *
 * Completely silent (triggers no audio and no haptics).
 */
@Composable
fun FlashpaperCardDissolveContainer(
    state: FlashpaperCardDissolveState = rememberFlashpaperCardDissolveState(),
    isDissolving: Boolean = state.isDissolving,
    reduceMotionOverride: Boolean? = null,
    onDissolveFinished: () -> Unit = {},
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val latestOnFinished by rememberUpdatedState(onDissolveFinished)
    val reduceMotion = remember(context, reduceMotionOverride) {
        reduceMotionOverride ?: isReduceMotionEnabled(context)
    }

    // Support declarative boolean-driven activation in addition to imperative `state.trigger()`.
    LaunchedEffect(state, isDissolving) {
        if (isDissolving && !state.isDissolving && !state.isCompleted) {
            state.trigger()
        }
    }

    val boundsHolder = remember { NonSnapshotBoundsHolder() }
    val fadeAlphaState = remember(state) { mutableFloatStateOf(1f) }
    var latchedMode by remember(state) { mutableStateOf(LatchedDissolveMode.PENDING) }
    var latchedFireBitmap by remember(state) { mutableStateOf<Bitmap?>(null) }

    val active = state.isDissolving
    val completed = state.isCompleted
    val cardSeed = state.cardSeed

    LaunchedEffect(state, active, completed) {
        if (!active && !completed) {
            latchedMode = LatchedDissolveMode.PENDING
            latchedFireBitmap = null
            fadeAlphaState.floatValue = 1f
            return@LaunchedEffect
        }
        if (!active || completed) return@LaunchedEffect

        val fireAtStart = state.fireBitmap?.takeIf { !it.isRecycled }
            ?: FlashpaperAssetCache.cachedFireBitmap?.takeIf { !it.isRecycled }
        val useFade = reduceMotion || fireAtStart == null
        latchedFireBitmap = fireAtStart
        latchedMode = if (useFade) LatchedDissolveMode.FADE else LatchedDissolveMode.SHADER
        fadeAlphaState.floatValue = 1f

        if (boundsHolder.width <= 0 || boundsHolder.height <= 0) {
            // Wait a single frame for layout measurement; if still empty, complete immediately
            // (mirrors `guard !stack.bounds.isEmpty else { completion(); return }`).
            withFrameNanos { }
            if (boundsHolder.width <= 0 || boundsHolder.height <= 0) {
                state.markCompleted(latestOnFinished)
                return@LaunchedEffect
            }
        }

        var startNanos = -1L
        if (useFade) {
            while (state.isDissolving) {
                val frameNanos = withFrameNanos { it }
                if (startNanos < 0L) startNanos = frameNanos
                val elapsedSec = (frameNanos - startNanos) / 1_000_000_000f
                state.progress = BurnChoreography.progressForElapsed(
                    elapsedSec,
                    BurnChoreography.REDUCE_MOTION_FADE_DURATION_SEC,
                )
                fadeAlphaState.floatValue = BurnChoreography.reduceMotionAlpha(elapsedSec)
                if (elapsedSec >= BurnChoreography.REDUCE_MOTION_FADE_DURATION_SEC) {
                    fadeAlphaState.floatValue = 0f
                    state.markCompleted(latestOnFinished)
                    break
                }
            }
            return@LaunchedEffect
        }

        while (state.isDissolving) {
            val frameNanos = withFrameNanos { it }
            if (startNanos < 0L) startNanos = frameNanos
            val elapsedSec = (frameNanos - startNanos) / 1_000_000_000f
            val progress = BurnChoreography.progressForElapsed(
                elapsedSec,
                BurnChoreography.CARD_DISSOLVE_DURATION_SEC,
            )
            state.progress = progress
            if (elapsedSec >= BurnChoreography.CARD_DISSOLVE_DURATION_SEC) {
                state.markCompleted(latestOnFinished)
                break
            }
        }
    }

    val activeFire = latchedFireBitmap
        ?: state.fireBitmap?.takeIf { !it.isRecycled }
        ?: FlashpaperAssetCache.cachedFireBitmap?.takeIf { !it.isRecycled }
    val useFadeFallback = when (latchedMode) {
        LatchedDissolveMode.FADE -> true
        LatchedDissolveMode.SHADER -> activeFire == null
        LatchedDissolveMode.PENDING -> reduceMotion || activeFire == null
    }
    val useAgsl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val environment = LocalBurnFxRenderEnvironment.current
    val frameProbe = environment.frameProbe

    val createdAgslShader = remember(activeFire, environment) {
        if (activeFire != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            renderResourceOrNull { environment.cardShaderFactory(activeFire) }
        } else {
            null
        }
    }
    // Latched when uniform upload or RenderEffect creation fails inside the layer block, so the
    // dissolve switches to the legacy LUT/Canvas path instead of crashing every frame.
    var agslFailed by remember(createdAgslShader) { mutableStateOf(false) }
    val agslShader = createdAgslShader.takeUnless { agslFailed }

    val seedBits = remember(cardSeed) {
        cardSeed.coerceIn(BurnChoreography.CARD_SEED_MIN, BurnChoreography.CARD_SEED_MAX)
            .toBits()
            .toUInt()
    }
    val maskPath = remember { Path() }
    val legacyLutHolder = remember { CardRadialIgnitionLutHolder() }

    val progressProvider: () -> Float = remember(state) { { state.progress } }
    val burnTimeProvider: () -> Float = remember(state) { { state.shaderTimeSec } }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged {
                boundsHolder.width = it.width
                boundsHolder.height = it.height
            },
    ) {
        // SINGLE stable composable slot for `content()` across idle, dissolving, fadeFallback,
        // and completed — guarantees ExoPlayer / live camera / media state is never recreated.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    when {
                        completed -> {
                            alpha = 0f
                            renderEffect = null
                            compositingStrategy = CompositingStrategy.Auto
                        }

                        !active -> {
                            alpha = 1f
                            renderEffect = null
                            compositingStrategy = CompositingStrategy.Auto
                        }

                        useFadeFallback || activeFire == null -> {
                            alpha = fadeAlphaState.floatValue
                            renderEffect = null
                            compositingStrategy = CompositingStrategy.Auto
                        }

                        useAgsl && agslShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                            val w = size.width.coerceAtLeast(1f)
                            val h = size.height.coerceAtLeast(1f)
                            val shaderTimeSec = burnTimeProvider()
                            val effect = runCatching {
                                agslShader.setFloatUniform("uFrame", w, h, shaderTimeSec, -cardSeed)
                                RenderEffect
                                    .createRuntimeShaderEffect(agslShader, "uContent")
                                    .asComposeRenderEffect()
                            }.getOrNull()
                            alpha = 1f
                            if (effect != null) {
                                compositingStrategy = CompositingStrategy.Auto
                                renderEffect = effect
                                frameProbe?.onShaderTime(BurnRenderPath.CARD_AGSL, shaderTimeSec)
                            } else {
                                // Prepare the offscreen layer the legacy DstIn mask needs.
                                renderEffect = null
                                compositingStrategy = CompositingStrategy.Offscreen
                                agslFailed = true
                            }
                        }

                        else -> {
                            alpha = 1f
                            renderEffect = null
                            compositingStrategy = CompositingStrategy.Offscreen
                        }
                    }
                }
                .drawWithContent {
                    drawContent()
                    if (active && !completed && !useFadeFallback && activeFire != null &&
                        (!useAgsl || agslShader == null) &&
                        size.width > 0f && size.height > 0f
                    ) {
                        val aspect = size.width / size.height.coerceAtLeast(1f)
                        val lut = legacyLutHolder.getOrBuild(aspect, seedBits)
                        lut.fillRemainingPath(
                            path = maskPath,
                            width = size.width,
                            height = size.height,
                            burnTimeSec = burnTimeProvider(),
                        )
                        drawPath(
                            path = maskPath,
                            color = Color.White,
                            blendMode = BlendMode.DstIn,
                        )
                    }
                },
        ) {
            content()
        }

        // Sibling particle / legacy flame overlay mounted only while actively burning.
        if (active && !completed && !useFadeFallback && activeFire != null) {
            if (useAgsl && agslShader != null) {
                CardDissolveEmberOverlay(
                    cardSeed = cardSeed,
                    progressProvider = progressProvider,
                    frameProbe = frameProbe,
                )
            } else {
                CardDissolveLegacyOverlay(
                    fireBitmap = activeFire,
                    cardSeed = cardSeed,
                    seedBits = seedBits,
                    lutHolder = legacyLutHolder,
                    progressProvider = progressProvider,
                    burnTimeProvider = burnTimeProvider,
                    frameProbe = frameProbe,
                )
            }
        }
    }
}

@Composable
private fun CardDissolveEmberOverlay(
    cardSeed: Float,
    progressProvider: () -> Float,
    frameProbe: BurnFrameProbe?,
) {
    val emberFieldHolder = remember(cardSeed) {
        EmberFieldHolder(
            seed = cardSeed,
            count = BurnChoreography.EMBER_INSTANCE_COUNT,
            cardMode = true,
        )
    }
    val emberDrawer = remember { EmberSpriteDrawer() }

    // 156 card-seeded rising ember sparks synchronized on the same Compose frame, zero allocations.
    Canvas(modifier = Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val aspect = size.width / size.height.coerceAtLeast(1f)
        val field = emberFieldHolder.getOrBuild(aspect)
        val progress = progressProvider()
        emberDrawer.draw(
            drawScope = this,
            field = field,
            progress = progress,
        )
        frameProbe?.onEmberTime(BurnRenderPath.CARD_AGSL, EmberField.emberTimeSec(progress))
    }
}

@Composable
private fun CardDissolveLegacyOverlay(
    fireBitmap: Bitmap,
    cardSeed: Float,
    seedBits: UInt,
    lutHolder: CardRadialIgnitionLutHolder,
    progressProvider: () -> Float,
    burnTimeProvider: () -> Float,
    frameProbe: BurnFrameProbe?,
) {
    var glFailed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val hostView = LocalView.current
    val glSupported = remember(context) { deviceSupportsGlEs3(context) }

    if (glSupported && !glFailed) {
        val surfaceHolder = remember { GlSurfaceViewHolder() }
        val lifecycleOwner = LocalLifecycleOwner.current

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> surfaceHolder.view?.onPause()
                    Lifecycle.Event.ON_RESUME -> surfaceHolder.view?.onResume()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                surfaceHolder.view?.releaseRenderer()
                surfaceHolder.view = null
            }
        }

        // Push burn time to GLSurfaceView on every vsync without recomposing AndroidView.
        LaunchedEffect(burnTimeProvider) {
            var lastTime = -1f
            while (true) {
                withFrameNanos { }
                val t = burnTimeProvider()
                if (t != lastTime) {
                    lastTime = t
                    surfaceHolder.view?.renderAt(t)
                }
            }
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FlashpaperGlSurfaceView(
                    context = ctx,
                    paperBitmap = null,
                    fireBitmap = fireBitmap,
                    cardSeed = cardSeed,
                    maxDrawableEdgePx = BurnChoreography.CARD_MAX_DRAWABLE_EDGE_PX,
                    onGlFailure = {
                        hostView.post { glFailed = true }
                    },
                ).also { view ->
                    surfaceHolder.view = view
                    view.renderAt(burnTimeProvider())
                }
            },
        )
    } else {
        val overlayPath = remember { Path() }
        val emberFieldHolder = remember(cardSeed) {
            EmberFieldHolder(
                seed = cardSeed,
                count = BurnChoreography.EMBER_INSTANCE_COUNT,
                cardMode = true,
            )
        }
        val emberDrawer = remember { EmberSpriteDrawer() }
        val flashCenterX = remember(seedBits) { BurnChoreography.lastPatchX(seedBits) }
        val flashCenterY = remember(seedBits) { BurnChoreography.lastPatchY(seedBits) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val outerStroke = Stroke(width = size.height * 0.024f)
                    val innerStroke = Stroke(width = size.height * 0.007f)
                    val flashCenter = Offset(flashCenterX * size.width, flashCenterY * size.height)
                    val baseFlashRadius = size.minDimension * 0.14f
                    val aspect = if (size.height > 0f) size.width / size.height else 1f
                    val field = emberFieldHolder.getOrBuild(aspect)
                    val lut = lutHolder.getOrBuild(aspect, seedBits)

                    onDrawBehind {
                        if (size.width <= 0f || size.height <= 0f) return@onDrawBehind
                        val burnTimeSec = burnTimeProvider()
                        frameProbe?.onShaderTime(BurnRenderPath.CARD_LEGACY_CANVAS, burnTimeSec)
                        lut.fillRemainingPath(
                            path = overlayPath,
                            width = size.width,
                            height = size.height,
                            burnTimeSec = burnTimeSec,
                        )
                        val heat = BurnChoreography.smoothstep(0f, 0.06f, burnTimeSec) *
                            (1f - BurnChoreography.smoothstep(1.08f, 1.23f, burnTimeSec))
                        if (heat > 0.01f) {
                            drawPath(
                                path = overlayPath,
                                color = CardOuterFlameColor.copy(alpha = 0.65f * heat),
                                style = outerStroke,
                            )
                            drawPath(
                                path = overlayPath,
                                color = CardInnerFlameColor.copy(alpha = 0.92f * heat),
                                style = innerStroke,
                            )
                            // Convergence flash matching `cardFragment` t in [0.79, 1.14].
                            if (burnTimeSec > 0.79f && burnTimeSec < 1.14f) {
                                val flashStrength = BurnChoreography.smoothstep(0.79f, 0.96f, burnTimeSec) *
                                    (1f - BurnChoreography.smoothstep(0.96f, 1.14f, burnTimeSec)) * heat
                                if (flashStrength > 0.01f) {
                                    drawCircle(
                                        color = CardFlashColor.copy(
                                            alpha = (0.85f * flashStrength).coerceIn(0f, 1f),
                                        ),
                                        radius = baseFlashRadius * (0.6f + 0.4f * flashStrength),
                                        center = flashCenter,
                                    )
                                }
                            }
                        }
                        val emberProgress = progressProvider()
                        emberDrawer.draw(
                            drawScope = this,
                            field = field,
                            progress = emberProgress,
                        )
                        frameProbe?.onEmberTime(
                            BurnRenderPath.CARD_LEGACY_CANVAS,
                            EmberField.emberTimeSec(emberProgress),
                        )
                    }
                },
        )
    }
}

private val CardOuterFlameColor = Color(0xFFFF4D06)
private val CardInnerFlameColor = Color(0xFFFFD866)
private val CardFlashColor = Color(0xFFFFF4C2)

internal fun survivingRadialFraction(
    centerIgnition: Float,
    ignitionSamples: FloatArray,
    burnTimeSec: Float,
    offset: Int = 0,
    sampleCount: Int = ignitionSamples.size - offset,
): Float {
    if (sampleCount <= 0 || centerIgnition <= burnTimeSec) return 0f
    val lastIndex = offset + sampleCount - 1
    if (ignitionSamples[lastIndex] >= burnTimeSec) return 1f

    for (index in lastIndex - 1 downTo offset) {
        val innerIgnition = ignitionSamples[index]
        if (innerIgnition < burnTimeSec) continue
        val outerIgnition = ignitionSamples[index + 1]
        val fraction = ((innerIgnition - burnTimeSec) / (innerIgnition - outerIgnition))
            .coerceIn(0f, 1f)
        return (index - offset + 1 + fraction) / sampleCount.toFloat()
    }

    val firstIgnition = ignitionSamples[offset]
    val fraction = ((centerIgnition - burnTimeSec) / (centerIgnition - firstIgnition))
        .coerceIn(0f, 1f)
    return fraction / sampleCount.toFloat()
}

/**
 * Precomputed 64-ray × 32-step radial ignition LUT for legacy API 29-32 card dissolve masking.
 * Built once per `(aspect, seedBits)` so per-frame contour reconstruction performs zero
 * `ignitionAt` FBM evaluations and zero allocations.
 */
internal class CardRadialIgnitionLut(
    val aspect: Float,
    val seedBits: UInt,
    val rayCount: Int = DEFAULT_RAY_COUNT,
    val stepCount: Int = DEFAULT_STEP_COUNT,
) {
    val cx: Float = BurnChoreography.lastPatchX(seedBits)
    val cy: Float = BurnChoreography.lastPatchY(seedBits)
    val centerIgnition: Float

    private val cosRay: FloatArray
    private val sinRay: FloatArray
    private val maxR: FloatArray
    private val ignitionSamples: FloatArray

    init {
        val offX = 13f * BurnChoreography.hash(seedBits + 2u)
        val offY = 13f * BurnChoreography.hash(seedBits + 3u)
        centerIgnition = BurnChoreography.ignitionAtPrecomputed(cx, cy, aspect, cx, cy, offX, offY)

        if (rayCount == DEFAULT_RAY_COUNT) {
            cosRay = DEFAULT_COS_RAYS
            sinRay = DEFAULT_SIN_RAYS
        } else {
            cosRay = FloatArray(rayCount) { i ->
                cos((i.toDouble() / rayCount.toDouble()) * 2.0 * PI).toFloat()
            }
            sinRay = FloatArray(rayCount) { i ->
                sin((i.toDouble() / rayCount.toDouble()) * 2.0 * PI).toFloat()
            }
        }

        maxR = FloatArray(rayCount)
        ignitionSamples = FloatArray(rayCount * stepCount)
        val invSteps = 1f / stepCount.toFloat()

        for (i in 0 until rayCount) {
            val dx = cosRay[i]
            val dy = sinRay[i]
            var rayMax = 2.0f
            if (dx > 1e-4f) rayMax = minOf(rayMax, (1f - cx) / dx)
            if (dx < -1e-4f) rayMax = minOf(rayMax, -cx / dx)
            if (dy > 1e-4f) rayMax = minOf(rayMax, (1f - cy) / dy)
            if (dy < -1e-4f) rayMax = minOf(rayMax, -cy / dy)
            rayMax = rayMax.coerceAtLeast(0f)
            maxR[i] = rayMax

            val baseIdx = i * stepCount
            for (step in 1..stepCount) {
                val r = rayMax * (step * invSteps)
                val u = (cx + dx * r).coerceIn(0f, 1f)
                val v = (cy + dy * r).coerceIn(0f, 1f)
                ignitionSamples[baseIdx + step - 1] =
                    BurnChoreography.ignitionAtPrecomputed(u, v, aspect, cx, cy, offX, offY)
            }
        }
    }

    /**
     * Evaluates the outermost surviving normalized radius along ray [rayIndex] at [burnTimeSec]
     * using linear interpolation across the 32 precomputed radial knots.
     */
    fun radiusAt(rayIndex: Int, burnTimeSec: Float): Float {
        val baseIdx = rayIndex * stepCount
        val fraction = survivingRadialFraction(
            centerIgnition = centerIgnition,
            ignitionSamples = ignitionSamples,
            burnTimeSec = burnTimeSec,
            offset = baseIdx,
            sampleCount = stepCount,
        )
        return maxR[rayIndex] * fraction
    }

    fun fillRemainingPath(
        path: Path,
        width: Float,
        height: Float,
        burnTimeSec: Float,
    ) {
        path.reset()
        if (burnTimeSec <= 0f) {
            path.moveTo(0f, 0f)
            path.lineTo(width, 0f)
            path.lineTo(width, height)
            path.lineTo(0f, height)
            path.close()
            return
        }
        if (centerIgnition <= burnTimeSec) {
            return
        }
        for (i in 0 until rayCount) {
            val r = radiusAt(i, burnTimeSec)
            val px = (cx + cosRay[i] * r).coerceIn(0f, 1f) * width
            val py = (cy + sinRay[i] * r).coerceIn(0f, 1f) * height
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
    }

    companion object {
        const val DEFAULT_RAY_COUNT: Int = 64
        const val DEFAULT_STEP_COUNT: Int = 32

        private val DEFAULT_COS_RAYS: FloatArray = FloatArray(DEFAULT_RAY_COUNT) { i ->
            cos((i.toDouble() / DEFAULT_RAY_COUNT.toDouble()) * 2.0 * PI).toFloat()
        }
        private val DEFAULT_SIN_RAYS: FloatArray = FloatArray(DEFAULT_RAY_COUNT) { i ->
            sin((i.toDouble() / DEFAULT_RAY_COUNT.toDouble()) * 2.0 * PI).toFloat()
        }
    }
}

internal class CardRadialIgnitionLutHolder {
    private var cachedAspect: Float = Float.NaN
    private var cachedSeedBits: UInt = 0u
    private var cachedLut: CardRadialIgnitionLut? = null

    fun getOrBuild(aspect: Float, seedBits: UInt): CardRadialIgnitionLut {
        val existing = cachedLut
        if (existing != null && cachedSeedBits == seedBits && abs(cachedAspect - aspect) < 1e-4f) {
            return existing
        }
        val built = CardRadialIgnitionLut(aspect = aspect, seedBits = seedBits)
        cachedAspect = aspect
        cachedSeedBits = seedBits
        cachedLut = built
        return built
    }
}

/**
 * Traces the surviving inner card contour (`ignitionAt(uv, aspect, seed) >= burnTimeSec`) using
 * the precomputed 64-ray × 32-step radial [CardRadialIgnitionLut]. Used for API 29-32 masking.
 */
internal fun buildCardRemainingMaskPath(
    path: Path,
    width: Float,
    height: Float,
    aspect: Float,
    burnTimeSec: Float,
    seedBits: UInt,
    rayCount: Int = CardRadialIgnitionLut.DEFAULT_RAY_COUNT,
) {
    val lut = CardRadialIgnitionLut(
        aspect = aspect,
        seedBits = seedBits,
        rayCount = rayCount,
    )
    lut.fillRemainingPath(
        path = path,
        width = width,
        height = height,
        burnTimeSec = burnTimeSec,
    )
}
