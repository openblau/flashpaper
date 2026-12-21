package com.joeblau.flashpaper.core.camera

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private val EaseOutCurve = CubicBezierEasing(0.0f, 0.0f, 0.58f, 1.0f)

/**
 * Animation & transition controller for [CameraPreviewSurface].
 * Mirrors `CameraPreviewView.swift` 1:1:
 * - White screen-flash: snaps `alpha = 1f`, eases out to `0f` over `250ms` (`Constants.SCREEN_FLASH_DURATION_MS`).
 * - Blur-only camera flip: leaves preview strictly full-size at identity transform (NO 3D flip/shrink),
 *   fires `HapticCue.CAMERA_FLIP`, blurs in over `55ms` (`0ms` reduced motion), awaits hardware lens switch,
 *   then reveals over `90ms` (`0ms` reduced motion). Rapid flips cancel prior transitions cleanly.
 */
@Stable
class CameraPreviewState internal constructor(
    private val scope: CoroutineScope,
    private val haptics: HapticsEngine?,
) {
    private val flashAnimatable = Animatable(0f)
    private val flipBlurAnimatable = Animatable(0f)

    private var activeFlashJob: Job? = null
    private var activeFlipJob: Job? = null
    private var flipGeneration by mutableLongStateOf(0L)
    private var reduceMotionActive by mutableStateOf(false)

    internal var flipSnapshotProvider: (() -> Bitmap?)? = null
    internal var flipSnapshot by mutableStateOf<Bitmap?>(null)
        private set

    val flashAlpha: Float
        get() = flashAnimatable.value

    val flipBlurProgress: Float
        get() = flipBlurAnimatable.value

    val isFlipBlurVisible: Boolean
        get() = flipBlurAnimatable.value > 0.001f

    val isReducedMotionFlip: Boolean
        get() = reduceMotionActive

    internal val currentFlipGeneration: Long
        get() = flipGeneration

    /**
     * Triggers the exact 0.25s ease-out full-screen white overlay flash (no hardware LED flash).
     */
    fun triggerScreenFlash() {
        activeFlashJob?.cancel()
        activeFlashJob = scope.launch {
            flashAnimatable.snapTo(1f)
            flashAnimatable.animateTo(
                targetValue = 0f,
                animationSpec = tween(
                    durationMillis = Constants.SCREEN_FLASH_DURATION_MS.toInt(),
                    easing = EaseOutCurve,
                ),
            )
        }
    }

    /**
     * Runs Flashpaper's blur-only identity-transform camera flip transition around [performSwitch].
     */
    fun animateCameraFlip(
        reduceMotion: Boolean = false,
        performSwitch: suspend () -> Unit,
    ) {
        activeFlipJob?.cancel()
        flipSnapshot = null
        val generation = ++flipGeneration
        reduceMotionActive = reduceMotion
        haptics?.play(HapticCue.CAMERA_FLIP)

        activeFlipJob = scope.launch {
            try {
                if (!reduceMotion) {
                    val raw = runCatching { flipSnapshotProvider?.invoke() }.getOrNull()
                    if (raw != null) {
                        flipSnapshot = withContext(Dispatchers.Default) {
                            downscaleFlipSnapshot(raw, FLIP_SNAPSHOT_MAX_DIMENSION_PX)
                        }
                    }
                }
                if (flipGeneration != generation) return@launch
                if (reduceMotion) {
                    flipBlurAnimatable.snapTo(1f)
                } else {
                    flipBlurAnimatable.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = FLIP_BLUR_IN_MS,
                            easing = EaseOutCurve,
                        ),
                    )
                }
                performSwitch()
                if (flipGeneration != generation) return@launch
                if (reduceMotion) {
                    flipBlurAnimatable.snapTo(0f)
                } else {
                    flipBlurAnimatable.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(
                            durationMillis = FLIP_BLUR_OUT_MS,
                            easing = EaseOutCurve,
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (flipGeneration == generation) {
                    withContext(NonCancellable) {
                        flipBlurAnimatable.snapTo(0f)
                        flipSnapshot = null
                        activeFlipJob = null
                    }
                }
            }
        }
    }

    companion object {
        const val FLIP_BLUR_IN_MS: Int = 55
        const val FLIP_BLUR_OUT_MS: Int = 90
    }
}

@Composable
fun rememberCameraPreviewState(
    haptics: HapticsEngine? = null,
): CameraPreviewState {
    val scope = rememberCoroutineScope()
    return remember(scope, haptics) {
        CameraPreviewState(scope = scope, haptics = haptics)
    }
}

/**
 * Binds the camera once [owner] and [target] exist, and unbinds then binds again whenever
 * [controller] or [sessionKey] changes, so a restarted capture session always gets a fresh
 * preview binding.
 */
@Composable
internal fun <O : Any, V : Any> CameraSessionBindingEffect(
    controller: Any,
    owner: O?,
    target: V?,
    sessionKey: Any?,
    bind: suspend (owner: O, target: V) -> Unit,
    unbind: () -> Unit,
) {
    val latestBind by rememberUpdatedState(bind)
    val latestUnbind by rememberUpdatedState(unbind)

    LaunchedEffect(controller, owner, target, sessionKey) {
        val resolvedOwner = owner ?: return@LaunchedEffect
        val resolvedTarget = target ?: return@LaunchedEffect
        latestBind(resolvedOwner, resolvedTarget)
    }

    DisposableEffect(controller, sessionKey) {
        onDispose {
            latestUnbind()
        }
    }
}

/**
 * Full-bleed 4-layer camera preview surface mirroring `CameraPreviewView.swift` 1:1:
 * 1. CameraX `PreviewView` (`FILL_CENTER`, `COMPATIBLE` texture mode for guaranteed Compose overlay z-order,
 *    strictly identity transform — never 3D flipped or scaled down).
 * 2. Blur-only dark material transition layer active only during front/back hardware lens switch.
 * 3. [overlayContent] slot (drawing canvas, text caption, sensor controls, [RecordingMeterBar]).
 * 4. Non-interactive white screen-flash overlay (`alpha 1 -> 0` over `250ms` ease-out).
 *
 * Gesture parity when [gesturesEnabled] is true:
 * - Double-tap flips front/back camera via blur-only transition.
 * - Two-finger pinch continuously zooms via [CameraZoomCommand.Pinch].
 * - Optional single-finger vertical drag continuously zooms via [CameraZoomCommand.VerticalDrag].
 * - Accessibility custom actions expose `"Flip camera"` and `"Cycle camera zoom"`.
 */
@Composable
fun CameraPreviewSurface(
    controller: FlashCameraController,
    modifier: Modifier = Modifier,
    previewState: CameraPreviewState = rememberCameraPreviewState(),
    initialFacing: CameraFacing = CameraFacing.BACK,
    lifecycleOwner: LifecycleOwner? = null,
    sessionKey: Any? = null,
    captureFraming: CaptureFraming = CaptureFraming.FULL_SENSOR_9_16,
    gesturesEnabled: Boolean = true,
    verticalDragZoomEnabled: Boolean = true,
    reduceMotion: Boolean = false,
    onSingleTap: (() -> Unit)? = null,
    onFlipCamera: (() -> Unit)? = null,
    overlayContent: @Composable BoxScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val resolvedLifecycleOwner = remember(lifecycleOwner, view, context) {
        lifecycleOwner ?: view.findViewTreeLifecycleOwner() ?: context.findLifecycleOwner()
    }

    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

    val latestGesturesEnabled by rememberUpdatedState(gesturesEnabled)
    val latestVerticalDragEnabled by rememberUpdatedState(verticalDragZoomEnabled)
    val latestReduceMotion by rememberUpdatedState(reduceMotion)
    val latestOnSingleTap by rememberUpdatedState(onSingleTap)
    val latestOnFlipCamera by rememberUpdatedState(onFlipCamera)

    val triggerFlip: () -> Unit = remember(controller, previewState) {
        {
            val customHandler = latestOnFlipCamera
            if (customHandler != null) {
                customHandler()
            } else {
                previewState.animateCameraFlip(reduceMotion = latestReduceMotion) {
                    controller.toggleCamera(playHaptic = false)
                }
            }
        }
    }

    CameraSessionBindingEffect(
        controller = controller,
        owner = resolvedLifecycleOwner,
        target = previewViewRef,
        sessionKey = sessionKey,
        bind = { owner, targetView ->
            controller.bind(
                lifecycleOwner = owner,
                previewView = targetView,
                initialFacing = initialFacing,
                sessionKey = sessionKey,
                captureFraming = captureFraming,
            )
        },
        unbind = { controller.unbind() },
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
            .semantics {
                contentDescription = "Camera preview"
                customActions = listOf(
                    CustomAccessibilityAction(label = "Flip camera") {
                        if (!latestGesturesEnabled) return@CustomAccessibilityAction false
                        triggerFlip()
                        true
                    },
                    CustomAccessibilityAction(label = "Cycle camera zoom") {
                        if (!latestGesturesEnabled) return@CustomAccessibilityAction false
                        controller.handleZoomCommand(CameraZoomCommand.CyclePreset)
                        true
                    },
                )
            }
            .pointerInput(controller, density) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var verticalDragAccumPx = 0f
                    var verticalDragEngaged = false
                    val touchSlop = viewConfiguration.touchSlop

                    do {
                        val event = awaitPointerEvent()
                        if (!latestGesturesEnabled) continue
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2) {
                            val zoomChange = event.calculateZoom()
                            if (zoomChange.isFinite() && abs(zoomChange - 1f) > 0.001f) {
                                controller.handleZoomCommand(CameraZoomCommand.Pinch(zoomChange))
                                event.changes.forEach { change ->
                                    if (change.pressed) change.consume()
                                }
                            }
                        } else if (pressedCount == 1 && latestVerticalDragEnabled) {
                            val pan = event.calculatePan()
                            if (!verticalDragEngaged) {
                                verticalDragAccumPx += pan.y
                                if (abs(verticalDragAccumPx) > touchSlop && abs(pan.y) >= abs(pan.x)) {
                                    verticalDragEngaged = true
                                    val deltaDp = with(density) { verticalDragAccumPx.toDp().value }
                                    controller.handleZoomCommand(CameraZoomCommand.VerticalDrag(deltaDp))
                                    event.changes.forEach { it.consume() }
                                }
                            } else if (pan.y != 0f) {
                                val deltaDp = with(density) { pan.y.toDp().value }
                                controller.handleZoomCommand(CameraZoomCommand.VerticalDrag(deltaDp))
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(controller, triggerFlip) {
                detectTapGestures(
                    onTap = { latestOnSingleTap?.invoke() },
                    onDoubleTap = {
                        if (latestGesturesEnabled) {
                            triggerFlip()
                        }
                    },
                )
            },
    ) {
        // Layer 1: Full-bleed aspect-fill camera preview strictly at identity transform with a
        // constant modifier chain (never blurred continuously per frame on the live TextureView).
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PreviewView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // COMPATIBLE (TextureView) guarantees Compose overlays, blur, and screen flash
                    // never clip behind SurfaceView hardware punch-through on Android 10-16.
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    setBackgroundColor(android.graphics.Color.BLACK)
                }.also { created ->
                    previewViewRef = created
                }
            },
            update = { viewRef ->
                if (previewViewRef !== viewRef) {
                    previewViewRef = viewRef
                }
            },
        )

        DisposableEffect(previewState, previewViewRef) {
            val targetView = previewViewRef
            previewState.flipSnapshotProvider = { targetView?.bitmap }
            onDispose {
                previewState.flipSnapshotProvider = null
            }
        }

        // Layer 2: Isolated downscaled-snapshot crossfade + frosted dark scrim during lens flip.
        // Reads flipBlurProgress strictly in graphicsLayer/drawBehind so CameraPreviewSurface and
        // overlayContent() never recompose during camera flips.
        CameraFlipBlurOverlay(previewState = previewState)

        // Layer 3: Caller overlay slot (drawing canvas, captions, sensor controls, recording meter).
        overlayContent()

        // Layer 4: Isolated non-interactive 0.25s ease-out white screen-flash leaf overlay.
        CameraScreenFlashOverlay(previewState = previewState)
    }
}

private const val FLIP_SNAPSHOT_MAX_DIMENSION_PX: Int = 180

@Composable
private fun CameraFlipBlurOverlay(previewState: CameraPreviewState) {
    val currentSnapshot = previewState.flipSnapshot
    val snapshotImage = remember(currentSnapshot) {
        if (currentSnapshot != null && !currentSnapshot.isRecycled) {
            currentSnapshot.asImageBitmap()
        } else {
            null
        }
    }
    DisposableEffect(currentSnapshot) {
        onDispose {
            if (currentSnapshot != null && !currentSnapshot.isRecycled) {
                currentSnapshot.recycle()
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (snapshotImage != null) {
            Image(
                bitmap = snapshotImage,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = previewState.flipBlurProgress.coerceIn(0f, 1f)
                    }
                    .blur(10.dp),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val progress = previewState.flipBlurProgress
                    if (progress > 0.001f) {
                        val scrimMaxAlpha = if (previewState.isReducedMotionFlip) 0.55f else 0.72f
                        drawRect(
                            color = Color.Black.copy(alpha = (scrimMaxAlpha * progress).coerceIn(0f, 1f)),
                        )
                    }
                },
        )
    }
}

@Composable
private fun CameraScreenFlashOverlay(previewState: CameraPreviewState) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val alpha = previewState.flashAlpha
                if (alpha > 0.001f) {
                    drawRect(color = Color.White.copy(alpha = alpha.coerceIn(0f, 1f)))
                }
            },
    )
}

private fun downscaleFlipSnapshot(source: Bitmap, maxDimensionPx: Int): Bitmap {
    val longest = max(source.width, source.height)
    if (longest <= maxDimensionPx || longest <= 0) return source
    val scale = maxDimensionPx.toFloat() / longest.toFloat()
    val dstW = (source.width * scale).roundToInt().coerceAtLeast(1)
    val dstH = (source.height * scale).roundToInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(source, dstW, dstH, true)
    if (scaled !== source && !source.isRecycled) {
        source.recycle()
    }
    return scaled
}

internal fun Context.findLifecycleOwner(): LifecycleOwner? {
    val visited = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
    var current: Context? = this
    var steps = 0
    while (current != null && steps < 64 && visited.add(current)) {
        if (current is LifecycleOwner) return current
        current = (current as? ContextWrapper)?.baseContext
        steps += 1
    }
    return null
}
