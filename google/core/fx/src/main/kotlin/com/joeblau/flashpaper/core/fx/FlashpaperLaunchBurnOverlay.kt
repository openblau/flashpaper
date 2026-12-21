package com.joeblau.flashpaper.core.fx

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.joeblau.flashpaper.core.design.isDeviceInDarkTheme
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bundled asset paths shared between `:core:design` assets and `:core:fx` renderers/audio.
 */
object FlashpaperAssetPaths {
    const val IVORY_SHEET: String = "textures/Ivory.jpg"
    const val CHARCOAL_SHEET: String = "textures/Charcoal.jpg"
    const val FIRE_TEXTURE: String = "textures/Fire.png"
}

/**
 * Returns `true` when Android's system-wide Reduce Motion setting (`ANIMATOR_DURATION_SCALE == 0`)
 * is active. Mirrors Apple's `UIAccessibility.isReduceMotionEnabled` gate.
 */
fun isReduceMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f
}.getOrDefault(false)

internal suspend fun loadAssetBitmap(context: Context, assetPath: String): Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(assetPath).use { stream ->
                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeStream(stream, null, options)
            }
        }.getOrNull()
    }

internal fun <T> renderResourceOrNull(factory: () -> T): T? = runCatching(factory).getOrNull()

/** Identifies which renderer reported a frame to a [BurnFrameProbe]. */
internal enum class BurnRenderPath {
    LAUNCH_AGSL,
    LAUNCH_CANVAS,
    CARD_AGSL,
    CARD_LEGACY_CANVAS,
}

/**
 * Observes the exact time values each renderer hands to its burn shader (or shader-equivalent
 * Canvas contour) and to its ember drawer, so tests can prove both run on one time domain.
 */
internal interface BurnFrameProbe {
    fun onShaderTime(path: BurnRenderPath, timeSec: Float) {}
    fun onEmberTime(path: BurnRenderPath, timeSec: Float) {}
}

/**
 * Render-resource seams for the launch burn and card dissolve. Production always uses the
 * default instance; tests provide failing factories or a [BurnFrameProbe].
 */
@SuppressLint("NewApi")
internal class BurnFxRenderEnvironment(
    val launchShaderFactory: (paper: Bitmap, fire: Bitmap) -> RuntimeShader = { paper, fire ->
        FlashpaperAssetCache.getOrCreateLaunchBurnShader(paper, fire)
    },
    val cardShaderFactory: (fire: Bitmap) -> RuntimeShader = { fire ->
        FlashpaperAssetCache.getOrCreateCardDissolveShader(fire)
    },
    val frameProbe: BurnFrameProbe? = null,
)

internal val LocalBurnFxRenderEnvironment = staticCompositionLocalOf { BurnFxRenderEnvironment() }

internal class LaunchEffectClock {
    private var accumulatedNanos = 0L
    private var runningSinceNanos: Long? = null
    private var lastFrameNanos: Long? = null
    private var started = false
    private var paused = false

    fun start(nowNanos: Long) {
        if (started) return
        started = true
        lastFrameNanos = nowNanos
        if (!paused) runningSinceNanos = nowNanos
    }

    fun pause() {
        if (paused) return
        val runningSince = runningSinceNanos
        if (runningSince != null) {
            val lastFrame = lastFrameNanos ?: runningSince
            accumulatedNanos += (lastFrame - runningSince).coerceAtLeast(0L)
            runningSinceNanos = null
        }
        paused = true
    }

    fun resume() {
        paused = false
    }

    fun elapsedSeconds(nowNanos: Long): Float {
        if (!paused) {
            lastFrameNanos = nowNanos
            if (started && runningSinceNanos == null) runningSinceNanos = nowNanos
        }
        val runningSince = runningSinceNanos
        val activeNanos = if (runningSince != null) {
            accumulatedNanos + (nowNanos - runningSince).coerceAtLeast(0L)
        } else {
            accumulatedNanos
        }
        return activeNanos / 1_000_000_000f
    }
}

private val IvoryFallbackBg = Color(0xFFF7F4EE)
private val CharcoalFallbackBg = Color(0xFF121212)
private val LaunchOuterFlameColor = Color(0xFFFF4D08)
private val LaunchMidFlameColor = Color(0xFFFF981A)
private val LaunchInnerFlameColor = Color(0xFFFFE57F)

/**
 * Full-screen launch burn reveal overlay mirroring `FlashpaperLaunchView` (`FlashpaperLaunchView.swift`):
 * - Continues the system SplashScreen pixel-for-pixel using `Ivory.jpg` (system light mode) or
 *   `Charcoal.jpg` (system dark mode), independent of Flashpaper's forced-dark controls.
 * - Publishes the static paper sheet immediately once decoded without waiting on `Fire.png` or audio.
 * - Pre-warms `Fire.png`, AGSL `RuntimeShader`, and 9-stem spatial audio concurrently off the main
 *   thread via [FlashpaperAssetCache] while UI builds underneath.
 * - Drives frame-accurate `withFrameNanos` choreography anchored after GPU frame 0 completes, reading
 *   `burnTimeSec` exclusively in the Draw phase (zero per-frame recompositions).
 * - Triggers hardware-timed `780ms` burn haptics at `0.07s`, hands off touch interaction at `0.86s`
 *   (with `60ms` audio fade-out if the camera mic is waiting), supports tap-to-skip, enforces a
 *   `1.65s` active-time safety deadline, and degrades to a `180ms` ease-out alpha fade under Reduce Motion.
 */
@Composable
fun FlashpaperLaunchBurnOverlay(
    visible: Boolean = true,
    hapticsEngine: HapticsEngine? = null,
    audioEngine: FlashpaperLaunchAudioEngine? = null,
    followSystemAppearance: Boolean = true,
    darkSheetOverride: Boolean? = null,
    reduceMotionOverride: Boolean? = null,
    fadeAudioForCameraHandoff: Boolean = false,
    bitmapLoader: suspend (Context, String) -> Bitmap? = ::loadAssetBitmap,
    onInteractionReady: () -> Unit = {},
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    val context = LocalContext.current
    // The device setting, not the enclosing forced-dark FlashpaperTheme's override.
    val systemDark = darkSheetOverride ?: if (followSystemAppearance) isDeviceInDarkTheme() else true
    val reduceMotion = remember(context, reduceMotionOverride) {
        reduceMotionOverride ?: isReduceMotionEnabled(context)
    }

    val latestOnFinished by rememberUpdatedState(onFinished)
    val latestOnInteractionReady by rememberUpdatedState(onInteractionReady)
    val latestBitmapLoader by rememberUpdatedState(bitmapLoader)

    val ownedAudioEngine = remember(audioEngine, context, reduceMotion, systemDark) {
        if (reduceMotion) null else audioEngine ?: FlashpaperLaunchAudioEngine(context.applicationContext)
    }
    val hapticController = remember(hapticsEngine, systemDark) {
        BurnHapticController(hapticsEngine)
    }

    var paperBitmap by remember(systemDark) { mutableStateOf<Bitmap?>(null) }
    var fireBitmap by remember(systemDark) {
        mutableStateOf(FlashpaperAssetCache.cachedFireBitmap?.takeIf { !it.isRecycled })
    }
    var assetsPrepared by remember(systemDark, reduceMotion) { mutableStateOf(false) }
    var firstBurnFrameRendered by remember(systemDark, reduceMotion) { mutableStateOf(false) }
    val burnTimeState = remember { mutableFloatStateOf(0f) }
    val fallbackAlphaState = remember(systemDark) { mutableFloatStateOf(1f) }
    var runningFadeFallback by remember(systemDark, reduceMotion) { mutableStateOf(reduceMotion) }
    var interactionHandedOff by remember(systemDark, reduceMotion) { mutableStateOf(reduceMotion) }
    var finished by remember { mutableStateOf(false) }
    val burnClock = remember(systemDark) { LaunchEffectClock() }
    val fallbackClock = remember(systemDark) { LaunchEffectClock() }
    val safetyClock = remember(systemDark) { LaunchEffectClock() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var effectsPaused by remember(lifecycleOwner) {
        mutableStateOf(!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    val finishOnce: () -> Unit = remember(hapticController, ownedAudioEngine) {
        {
            if (!finished) {
                finished = true
                hapticController.stop()
                ownedAudioEngine?.finish()
                latestOnFinished()
            }
        }
    }

    val handleFirstFrame: () -> Unit = remember(hapticController, ownedAudioEngine) {
        {
            if (!firstBurnFrameRendered && !finished) {
                firstBurnFrameRendered = true
                if (!effectsPaused) ownedAudioEngine?.start()
            }
        }
    }

    DisposableEffect(lifecycleOwner, hapticController, ownedAudioEngine, burnClock, fallbackClock, safetyClock) {
        fun pauseEffects() {
            burnClock.pause()
            fallbackClock.pause()
            safetyClock.pause()
            ownedAudioEngine?.pause()
            hapticController.stop()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    effectsPaused = true
                    pauseEffects()
                }
                Lifecycle.Event.ON_RESUME -> {
                    burnClock.resume()
                    fallbackClock.resume()
                    safetyClock.resume()
                    effectsPaused = false
                    ownedAudioEngine?.resume()
                    if (firstBurnFrameRendered) ownedAudioEngine?.start()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (effectsPaused) pauseEffects()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            hapticController.stop()
        }
    }

    // Finish the engine only when this overlay stops using it. Restarting the lifecycle effect
    // (for example on a theme change that rebuilds the clocks) must not finish a reused engine.
    DisposableEffect(ownedAudioEngine) {
        onDispose { ownedAudioEngine?.finish() }
    }

    LaunchedEffect(ownedAudioEngine, fadeAudioForCameraHandoff) {
        if (fadeAudioForCameraHandoff) {
            ownedAudioEngine?.setFadeOutBeforeInteraction(true)
        }
    }

    // Active wall-clock safety deadline (1650ms) so cold GPU driver init can never trap the user.
    LaunchedEffect(finishOnce, effectsPaused) {
        if (effectsPaused) return@LaunchedEffect
        while (!finished) {
            val frameNanos = withFrameNanos { it }
            safetyClock.start(frameNanos)
            if (safetyClock.elapsedSeconds(frameNanos) * 1000f >=
                BurnChoreography.LAUNCH_SAFETY_DEADLINE_MS.toFloat()
            ) {
                finishOnce()
            }
        }
    }

    // Parallel off-main-thread texture decode, AGSL shader warmup, and 9-stem spatial audio prep.
    LaunchedEffect(systemDark, reduceMotion) {
        assetsPrepared = false
        firstBurnFrameRendered = false
        burnTimeState.floatValue = 0f
        fallbackAlphaState.floatValue = 1f
        runningFadeFallback = reduceMotion
        interactionHandedOff = reduceMotion
        val sheetPath = if (systemDark) {
            FlashpaperAssetPaths.CHARCOAL_SHEET
        } else {
            FlashpaperAssetPaths.IVORY_SHEET
        }
        if (reduceMotion) {
            paperBitmap = latestBitmapLoader(context, sheetPath)
            assetsPrepared = true
            runningFadeFallback = true
            return@LaunchedEffect
        }

        coroutineScope {
            val paperDeferred = async { latestBitmapLoader(context, sheetPath) }
            val fireDeferred = async { FlashpaperAssetCache.getOrLoadFireBitmap(context) }
            val audioDeferred = async { ownedAudioEngine?.prepare() }

            // Assign paperBitmap immediately so the static splash sheet displays without waiting
            // on Fire.png decode or audio preparation.
            val decodedPaper = paperDeferred.await()
            paperBitmap = decodedPaper

            val decodedFire = fireDeferred.await()
            fireBitmap = decodedFire

            if (decodedPaper != null && decodedFire != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                FlashpaperAssetCache.prepareLaunchBurnShader(decodedPaper, decodedFire)
            }

            audioDeferred.await()
            hapticController.prepare(supportsHardwareHaptics = hapticsEngine != null)
            assetsPrepared = true
            if (decodedPaper == null || decodedFire == null) {
                runningFadeFallback = true
            }
        }
    }

    // Frame-accurate animation clock (`withFrameNanos`): 1.26s fire reveal or 0.18s Reduce Motion fade.
    LaunchedEffect(assetsPrepared, runningFadeFallback, effectsPaused) {
        if (!assetsPrepared || finished || effectsPaused) return@LaunchedEffect

        if (runningFadeFallback) {
            ownedAudioEngine?.finish()
            hapticController.stop()
            if (!interactionHandedOff) {
                interactionHandedOff = true
                latestOnInteractionReady()
            }
            while (!finished) {
                val frameNanos = withFrameNanos { it }
                fallbackClock.start(frameNanos)
                val elapsedSec = fallbackClock.elapsedSeconds(frameNanos)
                fallbackAlphaState.floatValue = BurnChoreography.reduceMotionAlpha(elapsedSec)
                if (elapsedSec >= BurnChoreography.REDUCE_MOTION_FADE_DURATION_SEC) {
                    finishOnce()
                    break
                }
            }
            return@LaunchedEffect
        }

        while (!finished) {
            val frameNanos = withFrameNanos { it }
            if (!firstBurnFrameRendered) {
                // Hold burnTimeSec at 0f during cold GPU/shader compile; the active-time
                // safety deadline remains active independently.
                burnTimeState.floatValue = 0f
                continue
            }
            burnClock.start(frameNanos)
            val elapsedSec = burnClock.elapsedSeconds(frameNanos)
            if (elapsedSec >= BurnChoreography.LAUNCH_DURATION_SEC) {
                finishOnce()
                break
            }
            burnTimeState.floatValue = elapsedSec
            val remaining = BurnChoreography.timeUntilInteraction(elapsedSec)
            ownedAudioEngine?.update(remaining)
            if (remaining <= 0f && !interactionHandedOff) {
                interactionHandedOff = true
                latestOnInteractionReady()
            }
            hapticController.update(elapsedSec)
        }
    }

    if (finished) return

    val tapSkipModifier = if (!interactionHandedOff && !runningFadeFallback) {
        Modifier.pointerInput(finishOnce) {
            detectTapGestures { finishOnce() }
        }
    } else {
        Modifier
    }

    val paperImageBitmap = remember(paperBitmap) { paperBitmap?.asImageBitmap() }
    val burnTimeProvider: () -> Float = remember(burnTimeState) { { burnTimeState.floatValue } }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics { }
            .then(tapSkipModifier),
    ) {
        // Static splash continuity layer stays visible until GPU frame 0 completes (zero flicker)
        // or fades cleanly over 180ms under Reduce Motion.
        if (!firstBurnFrameRendered || runningFadeFallback) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = if (runningFadeFallback) fallbackAlphaState.floatValue else 1f
                    }
                    .background(if (systemDark) CharcoalFallbackBg else IvoryFallbackBg),
            ) {
                if (paperImageBitmap != null) {
                    Image(
                        bitmap = paperImageBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Active GPU burn surface (reads burnTimeProvider exclusively in Draw phase).
        val paper = paperBitmap
        val fire = fireBitmap
        if (assetsPrepared && !runningFadeFallback && paper != null && fire != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                LaunchBurnAgslSurface(
                    paperBitmap = paper,
                    fireBitmap = fire,
                    burnTimeProvider = burnTimeProvider,
                    onFirstFrameRendered = handleFirstFrame,
                )
            } else {
                LaunchBurnLegacySurface(
                    paperBitmap = paper,
                    fireBitmap = fire,
                    burnTimeProvider = burnTimeProvider,
                    onFirstFrameRendered = handleFirstFrame,
                )
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun LaunchBurnAgslSurface(
    paperBitmap: Bitmap,
    fireBitmap: Bitmap,
    burnTimeProvider: () -> Float,
    onFirstFrameRendered: () -> Unit,
) {
    val environment = LocalBurnFxRenderEnvironment.current
    val shader = remember(paperBitmap, fireBitmap, environment) {
        renderResourceOrNull { environment.launchShaderFactory(paperBitmap, fireBitmap) }
    }
    // Latched when the shader fails at draw time (uniform upload or native draw), so the next
    // composition swaps to the Canvas fallback instead of crashing every frame.
    var shaderFailed by remember(shader) { mutableStateOf(false) }
    if (shader == null || shaderFailed) {
        LaunchBurnCanvasFallback(
            paperBitmap = paperBitmap,
            burnTimeProvider = burnTimeProvider,
            onFirstFrameRendered = onFirstFrameRendered,
        )
    } else {
        val nativePaint = remember(shader) {
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
            }
        }
        val sheetAspect = remember(paperBitmap) {
            paperBitmap.width.toFloat() / paperBitmap.height.coerceAtLeast(1).toFloat()
        }
        val emberFieldHolder = remember {
            EmberFieldHolder(
                seed = 0f,
                count = BurnChoreography.EMBER_INSTANCE_COUNT,
                cardMode = false,
            )
        }
        val emberDrawer = remember { EmberSpriteDrawer() }
        val view = LocalView.current
        val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
        val dispatchedFirstFrame = remember { AtomicBoolean(false) }

        Canvas(modifier = Modifier.fillMaxSize()) {
            if (size.width <= 0f || size.height <= 0f || shaderFailed) return@Canvas
            val burnTimeSec = burnTimeProvider()
            val shaderDrawn = runCatching {
                shader.setFloatUniform("uFrame", size.width, size.height, burnTimeSec, sheetAspect)
                drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, nativePaint)
            }.isSuccess
            if (!shaderDrawn) {
                shaderFailed = true
                return@Canvas
            }
            environment.frameProbe?.onShaderTime(BurnRenderPath.LAUNCH_AGSL, burnTimeSec)

            val progress = BurnChoreography.progressForElapsed(burnTimeSec)
            val aspect = size.width / size.height.coerceAtLeast(1f)
            val field = emberFieldHolder.getOrBuild(aspect)
            emberDrawer.draw(
                drawScope = this,
                field = field,
                progress = progress,
            )
            environment.frameProbe?.onEmberTime(
                BurnRenderPath.LAUNCH_AGSL,
                EmberField.emberTimeSec(progress),
            )

            if (dispatchedFirstFrame.compareAndSet(false, true)) {
                view.post { latestOnFirstFrame() }
            }
        }
    }
}

@Composable
private fun LaunchBurnLegacySurface(
    paperBitmap: Bitmap,
    fireBitmap: Bitmap,
    burnTimeProvider: () -> Float,
    onFirstFrameRendered: () -> Unit,
) {
    var glFailed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val hostView = LocalView.current
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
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
                    paperBitmap = paperBitmap,
                    fireBitmap = fireBitmap,
                    cardSeed = null,
                    maxDrawableEdgePx = BurnChoreography.LAUNCH_MAX_DRAWABLE_EDGE_PX,
                    onFirstFrameRendered = {
                        hostView.post { latestOnFirstFrame() }
                    },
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
        LaunchBurnCanvasFallback(
            paperBitmap = paperBitmap,
            burnTimeProvider = burnTimeProvider,
            onFirstFrameRendered = onFirstFrameRendered,
        )
    }
}

@Composable
private fun LaunchBurnCanvasFallback(
    paperBitmap: Bitmap,
    burnTimeProvider: () -> Float,
    onFirstFrameRendered: () -> Unit,
) {
    val imageBitmap = remember(paperBitmap) { paperBitmap.asImageBitmap() }
    val clipPathObj = remember { Path() }
    val edgePathObj = remember { Path() }
    val emberFieldHolder = remember {
        EmberFieldHolder(
            seed = 0f,
            count = BurnChoreography.EMBER_INSTANCE_COUNT,
            cardMode = false,
        )
    }
    val emberDrawer = remember { EmberSpriteDrawer() }
    val view = LocalView.current
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
    val dispatchedFirstFrame = remember { AtomicBoolean(false) }
    val frameProbe = LocalBurnFxRenderEnvironment.current.frameProbe

    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                val aspect = if (size.height > 0f) size.width / size.height else 1f
                val sheetAspect = imageBitmap.width.toFloat() / imageBitmap.height.coerceAtLeast(1).toFloat()
                val dstW: Int
                val dstH: Int
                if (aspect > sheetAspect) {
                    dstW = size.width.roundToInt()
                    dstH = (size.width / sheetAspect).roundToInt()
                } else {
                    dstH = size.height.roundToInt()
                    dstW = (size.height * sheetAspect).roundToInt()
                }
                val dstOffset = IntOffset(
                    ((size.width - dstW) * 0.5f).roundToInt(),
                    ((size.height - dstH) * 0.5f).roundToInt(),
                )
                val dstSize = IntSize(dstW.coerceAtLeast(1), dstH.coerceAtLeast(1))
                val outerStroke = Stroke(width = size.height * 0.032f)
                val midStroke = Stroke(width = size.height * 0.014f)
                val innerStroke = Stroke(width = size.height * 0.005f)
                val emberField = emberFieldHolder.getOrBuild(aspect)

                onDrawBehind {
                    if (size.width <= 0f || size.height <= 0f) return@onDrawBehind
                    val burnTimeSec = burnTimeProvider()
                    frameProbe?.onShaderTime(BurnRenderPath.LAUNCH_CANVAS, burnTimeSec)
                    val segments = 40
                    clipPathObj.reset()
                    edgePathObj.reset()

                    for (i in 0..segments) {
                        val u = i.toFloat() / segments.toFloat()
                        val x = u * size.width
                        val y = BurnChoreography.front(u * aspect, burnTimeSec) * size.height
                        if (i == 0) {
                            clipPathObj.moveTo(x, y)
                            edgePathObj.moveTo(x, y)
                        } else {
                            clipPathObj.lineTo(x, y)
                            edgePathObj.lineTo(x, y)
                        }
                    }
                    clipPathObj.lineTo(size.width, size.height * 2f)
                    clipPathObj.lineTo(0f, size.height * 2f)
                    clipPathObj.close()

                    clipPath(clipPathObj) {
                        drawImage(
                            image = imageBitmap,
                            dstOffset = dstOffset,
                            dstSize = dstSize,
                        )
                    }

                    val heat = BurnChoreography.smoothstep(0.03f, 0.124f, burnTimeSec)
                    if (heat > 0.01f) {
                        drawPath(
                            path = edgePathObj,
                            color = LaunchOuterFlameColor.copy(alpha = 0.55f * heat),
                            style = outerStroke,
                        )
                        drawPath(
                            path = edgePathObj,
                            color = LaunchMidFlameColor.copy(alpha = 0.85f * heat),
                            style = midStroke,
                        )
                        drawPath(
                            path = edgePathObj,
                            color = LaunchInnerFlameColor.copy(alpha = 0.95f * heat),
                            style = innerStroke,
                        )
                    }

                    val emberProgress = BurnChoreography.progressForElapsed(burnTimeSec)
                    emberDrawer.draw(
                        drawScope = this,
                        field = emberField,
                        progress = emberProgress,
                    )
                    frameProbe?.onEmberTime(
                        BurnRenderPath.LAUNCH_CANVAS,
                        EmberField.emberTimeSec(emberProgress),
                    )

                    if (dispatchedFirstFrame.compareAndSet(false, true)) {
                        view.post { latestOnFirstFrame() }
                    }
                }
            },
    )
}

/**
 * Renders velocity-stretched shimmering ember particles matching `emberFragment` in `Flashpaper.metal`
 * (`exp(-r2 * 90)` white-gold core + `exp(-r2 * 10) * 0.48` crimson-orange halo) with zero per-frame
 * shader/brush allocations.
 */
internal fun DrawScope.drawEmberParticles(particles: List<EmberParticle>) {
    if (particles.isEmpty() || size.width <= 0f || size.height <= 0f) return
    val outerGlowColor = Color(0xFFFF2E04)
    val midGlowColor = Color(0xFFFF7A12)
    val hotCoreColor = Color(0xFFFFDF73)

    for (p in particles) {
        val alpha = p.brightness
        if (alpha <= 0.01f) continue
        val cx = p.normalizedX * size.width
        val cy = p.normalizedY * size.height
        val baseRadius = max(1.4f, p.size * size.height)
        val halfW = baseRadius * 1.15f
        val halfH = baseRadius * 1.7f * p.stretch
        val angleDeg = (atan2(p.tangentY.toDouble(), p.tangentX.toDouble()) * 180.0 / Math.PI).toFloat() - 90f

        withTransform({
            translate(left = cx, top = cy)
            rotate(degrees = angleDeg, pivot = Offset.Zero)
        }) {
            drawOval(
                color = outerGlowColor.copy(alpha = (0.34f * alpha).coerceIn(0f, 1f)),
                topLeft = Offset(-halfW * 1.35f, -halfH * 1.35f),
                size = Size(halfW * 2.7f, halfH * 2.7f),
                blendMode = BlendMode.SrcOver,
            )
            drawOval(
                color = midGlowColor.copy(alpha = (0.58f * alpha).coerceIn(0f, 1f)),
                topLeft = Offset(-halfW * 0.85f, -halfH * 0.9f),
                size = Size(halfW * 1.7f, halfH * 1.8f),
                blendMode = BlendMode.SrcOver,
            )
            drawOval(
                color = hotCoreColor.copy(alpha = (0.95f * alpha).coerceIn(0f, 1f)),
                topLeft = Offset(-halfW * 0.42f, -halfH * 0.48f),
                size = Size(halfW * 0.84f, halfH * 0.96f),
                blendMode = BlendMode.SrcOver,
            )
        }
    }
}
