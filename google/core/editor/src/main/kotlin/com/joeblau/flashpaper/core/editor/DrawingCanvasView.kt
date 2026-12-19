package com.joeblau.flashpaper.core.editor

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Default reference canvas width (dp) so strokes maintain identical visual proportions across
 * live preview, Messages compact/expanded resizes, and full-resolution photo/video exports.
 */
const val DEFAULT_DRAWING_REFERENCE_WIDTH_DP: Float = 390f

private const val MIN_POINT_DISTANCE_PX: Float = 1.5f

private class CachedStrokeRender(
    val path: Path?,
    val dotCenter: Offset?,
    val strokeWidthPx: Float,
    val strokeStyle: Stroke?,
    val color: Color,
    val blendMode: BlendMode,
)

private class CompletedStrokeCache {
    var widthPx: Float = -1f
    var heightPx: Float = -1f
    var referenceWidthDp: Float = -1f
    val entries = IdentityHashMap<InkStroke, CachedStrokeRender>()

    fun ensureBounds(width: Float, height: Float, refWidthDp: Float) {
        if (widthPx != width || heightPx != height || referenceWidthDp != refWidthDp) {
            entries.clear()
            widthPx = width
            heightPx = height
            referenceWidthDp = refWidthDp
        }
    }

    fun getOrBuild(
        stroke: InkStroke,
        width: Float,
        height: Float,
        refWidthDp: Float,
    ): CachedStrokeRender? {
        if (!stroke.isValid) return null
        entries[stroke]?.let { return it }

        val strokeWidthPx = computeEffectiveStrokeWidthPx(stroke, width, refWidthDp)
        val isEraser = stroke.tool == InkBrushTool.ERASER
        val blendMode = if (isEraser) BlendMode.Clear else BlendMode.SrcOver
        val strokeColor = if (isEraser) {
            Color.Transparent
        } else {
            Color(stroke.colorArgb).copy(alpha = stroke.alpha.coerceIn(0f, 1f))
        }

        val pts = stroke.points
        val built = if (pts.size == 1) {
            CachedStrokeRender(
                path = null,
                dotCenter = Offset(pts[0].x * width, pts[0].y * height),
                strokeWidthPx = strokeWidthPx,
                strokeStyle = null,
                color = strokeColor,
                blendMode = blendMode,
            )
        } else {
            val cap = if (stroke.tool == InkBrushTool.HIGHLIGHTER) StrokeCap.Square else StrokeCap.Round
            CachedStrokeRender(
                path = buildComposeSmoothPath(pts, width, height),
                dotCenter = null,
                strokeWidthPx = strokeWidthPx,
                strokeStyle = Stroke(
                    width = strokeWidthPx,
                    cap = cap,
                    join = StrokeJoin.Round,
                ),
                color = strokeColor,
                blendMode = blendMode,
            )
        }
        entries[stroke] = built
        return built
    }

    fun pruneIfNeeded(activeStrokes: List<InkStroke>) {
        if (entries.size <= activeStrokes.size + 16) return
        val retain = IdentityHashMap<InkStroke, Boolean>(activeStrokes.size)
        for (index in activeStrokes.indices) {
            retain[activeStrokes[index]] = true
        }
        val iterator = entries.keys.iterator()
        while (iterator.hasNext()) {
            if (!retain.containsKey(iterator.next())) {
                iterator.remove()
            }
        }
    }
}

internal class LiveStrokeBuffer {
    val path: Path = Path()
    val points: ArrayList<NormalizedPoint> = ArrayList(64)
    var colorArgb: Long = EditorSwatchColors.WHITE
    var widthDp: Float = DrawingState.DEFAULT_STROKE_WIDTH_DP
    var tool: InkBrushTool = InkBrushTool.PEN
    var alpha: Float = InkBrushTool.PEN.defaultAlpha
    var isActive: Boolean = false

    // Incremental stroke geometry & pressure/velocity accumulators (O(1) per sample)
    var firstX: Float = 0f
    var firstY: Float = 0f
    var prevX: Float = 0f
    var prevY: Float = 0f
    var lastMidX: Float = 0f
    var lastMidY: Float = 0f
    var prevNormX: Float = 0f
    var prevNormY: Float = 0f
    var firstTimestampMs: Long = 0L
    var lastTimestampMs: Long = 0L
    var pressureSum: Float = 0f
    var validPressureCount: Int = 0
    var totalNormDist: Float = 0f

    // Cached Stroke object to avoid per-frame allocations
    var cachedStyle: Stroke? = null
    var cachedStyleWidthPx: Float = -1f
    var cachedStyleCap: StrokeCap = StrokeCap.Round

    fun begin(
        snapshotState: DrawingState,
        xPx: Float,
        yPx: Float,
        widthPx: Float,
        heightPx: Float,
        pressure: Float,
        timeMs: Long,
    ) {
        points.clear()
        path.reset()
        colorArgb = snapshotState.selectedColorArgb
        widthDp = snapshotState.strokeWidthDp
        tool = snapshotState.selectedTool
        alpha = snapshotState.selectedTool.defaultAlpha
        isActive = true

        val normX = (xPx / widthPx).coerceIn(
            InkStroke.MIN_NORMALIZED_COORDINATE,
            InkStroke.MAX_NORMALIZED_COORDINATE,
        )
        val normY = (yPx / heightPx).coerceIn(
            InkStroke.MIN_NORMALIZED_COORDINATE,
            InkStroke.MAX_NORMALIZED_COORDINATE,
        )
        val safePressure = if (pressure.isFinite() && pressure > 0f) pressure else 1f
        points.add(NormalizedPoint(normX, normY, safePressure, timeMs))

        path.moveTo(xPx, yPx)
        firstX = xPx
        firstY = yPx
        prevX = xPx
        prevY = yPx
        lastMidX = xPx
        lastMidY = yPx
        prevNormX = normX
        prevNormY = normY
        firstTimestampMs = timeMs
        lastTimestampMs = timeMs
        pressureSum = safePressure.coerceIn(0.1f, 1.0f)
        validPressureCount = 1
        totalNormDist = 0f
    }

    fun append(
        xPx: Float,
        yPx: Float,
        widthPx: Float,
        heightPx: Float,
        pressure: Float,
        timeMs: Long,
    ): Boolean {
        if (hypot(xPx - prevX, yPx - prevY) < MIN_POINT_DISTANCE_PX) {
            return false
        }
        val normX = (xPx / widthPx).coerceIn(
            InkStroke.MIN_NORMALIZED_COORDINATE,
            InkStroke.MAX_NORMALIZED_COORDINATE,
        )
        val normY = (yPx / heightPx).coerceIn(
            InkStroke.MIN_NORMALIZED_COORDINATE,
            InkStroke.MAX_NORMALIZED_COORDINATE,
        )
        val safePressure = if (pressure.isFinite() && pressure > 0f) pressure else 1f
        points.add(NormalizedPoint(normX, normY, safePressure, timeMs))

        val midX = (prevX + xPx) * 0.5f
        val midY = (prevY + yPx) * 0.5f
        path.quadraticTo(prevX, prevY, midX, midY)

        totalNormDist += hypot(normX - prevNormX, normY - prevNormY)
        prevNormX = normX
        prevNormY = normY
        prevX = xPx
        prevY = yPx
        lastMidX = midX
        lastMidY = midY
        lastTimestampMs = timeMs
        pressureSum += safePressure.coerceIn(0.1f, 1.0f)
        validPressureCount++
        return true
    }

    fun computeLiveWidthPx(canvasWidthPx: Float, referenceWidthDp: Float): Float {
        if (!canvasWidthPx.isFinite() || canvasWidthPx <= 0f || widthDp <= 0f || !widthDp.isFinite()) {
            return 1f
        }
        val safeRefWidth = if (referenceWidthDp.isFinite() && referenceWidthDp > 0f) {
            referenceWidthDp
        } else {
            DEFAULT_DRAWING_REFERENCE_WIDTH_DP
        }
        val basePx = widthDp * tool.widthMultiplier * (canvasWidthPx / safeRefWidth)
        val responseFactor = if (tool == InkBrushTool.PEN && validPressureCount > 0) {
            val avgPressure = pressureSum / validPressureCount
            val pressureAdjustment = (avgPressure - 1.0f) * 0.35f
            val dtMs = lastTimestampMs - firstTimestampMs
            val speedAdjustment = if (points.size >= 2 && dtMs > 5L) {
                val avgSpeedPerSec = totalNormDist / (dtMs / 1000f)
                -(avgSpeedPerSec * 0.06f).coerceIn(0f, 0.18f)
            } else {
                0f
            }
            (1.0f + pressureAdjustment + speedAdjustment).coerceIn(0.65f, 1.15f)
        } else {
            1.0f
        }
        return maxOf(1f, basePx * responseFactor)
    }

    fun strokeStyleFor(widthPx: Float, cap: StrokeCap): Stroke {
        val existing = cachedStyle
        if (existing != null && cachedStyleCap == cap && abs(cachedStyleWidthPx - widthPx) <= 0.25f) {
            return existing
        }
        val created = Stroke(width = widthPx, cap = cap, join = StrokeJoin.Round)
        cachedStyle = created
        cachedStyleWidthPx = widthPx
        cachedStyleCap = cap
        return created
    }

    fun finishAndReset(completed: Boolean): InkStroke? {
        val result = if (completed && isActive && points.isNotEmpty() && widthDp > 0f && widthDp.isFinite()) {
            InkStroke(
                points = points.toList(),
                colorArgb = colorArgb,
                widthDp = widthDp,
                tool = tool,
                alpha = alpha,
            )
        } else {
            null
        }
        reset()
        return result
    }

    fun reset() {
        isActive = false
        points.clear()
        path.reset()
        pressureSum = 0f
        validPressureCount = 0
        totalNormDist = 0f
    }
}

/**
 * Hardware-accelerated, non-focusing transparent freehand ink canvas mirroring Apple's
 * NonFocusingCanvasView (`DrawingToolsView.swift` & `CameraOverlayView.swift`).
 *
 * - Never steals keyboard or accessibility focus (`focusable(false)`).
 * - Preserves light-mode ink color values verbatim even in dark mode (matching Apple's
 *   `overrideUserInterfaceStyle = .light`).
 * - Early-returns with zero offscreen FBO overhead whenever drawing is disabled and empty,
 *   and enables `CompositingStrategy.Offscreen` strictly when an [InkBrushTool.ERASER] stroke
 *   is present or active so erasing cuts cleanly back to transparent.
 * - Touches pass completely through whenever [isDrawingEnabled] is `false`.
 * - [referenceWidthDp] has no default: it must be the same value the host's export uses, or
 *   preview and exported stroke thickness disagree. Pass the measured preview width in dp.
 */
@Composable
fun DrawingCanvasView(
    state: DrawingState,
    isDrawingEnabled: Boolean,
    onStrokeCompleted: (InkStroke) -> Unit,
    referenceWidthDp: Float,
    modifier: Modifier = Modifier,
    onStrokeStarted: (() -> Unit)? = null,
    onStrokeCancelled: (() -> Unit)? = null,
) {
    val currentState by rememberUpdatedState(state)
    val currentOnStrokeCompleted by rememberUpdatedState(onStrokeCompleted)
    val currentOnStrokeStarted by rememberUpdatedState(onStrokeStarted)
    val currentOnStrokeCancelled by rememberUpdatedState(onStrokeCancelled)

    val liveBuffer = remember { LiveStrokeBuffer() }
    val strokeCache = remember { CompletedStrokeCache() }
    val drawTick = remember { mutableIntStateOf(0) }
    var activeStrokeTool by remember { mutableStateOf<InkBrushTool?>(null) }

    DisposableEffect(isDrawingEnabled) {
        if (!isDrawingEnabled && liveBuffer.isActive) {
            liveBuffer.reset()
            activeStrokeTool = null
            currentOnStrokeCancelled?.invoke()
            drawTick.intValue++
        }
        onDispose {
            if (liveBuffer.isActive) {
                liveBuffer.reset()
                activeStrokeTool = null
                currentOnStrokeCancelled?.invoke()
            }
        }
    }

    // Never allocate a full-screen Canvas or offscreen FBO over the live camera preview when
    // drawing is disabled and no ink strokes exist.
    if (!isDrawingEnabled && state.strokes.isEmpty() && activeStrokeTool == null) {
        return
    }

    val needsOffscreenLayer = remember(state.strokes, activeStrokeTool) {
        activeStrokeTool == InkBrushTool.ERASER ||
            state.strokes.any { it.tool == InkBrushTool.ERASER }
    }

    val gestureModifier = if (isDrawingEnabled) {
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val width = size.width.toFloat()
                val height = size.height.toFloat()
                if (width <= 0f || height <= 0f) return@awaitEachGesture

                down.consume()
                currentOnStrokeStarted?.invoke()

                val snapshotState = currentState
                liveBuffer.begin(
                    snapshotState = snapshotState,
                    xPx = down.position.x,
                    yPx = down.position.y,
                    widthPx = width,
                    heightPx = height,
                    pressure = down.pressure,
                    timeMs = down.uptimeMillis,
                )
                activeStrokeTool = snapshotState.selectedTool
                drawTick.intValue++

                var completedGesture = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        val historical = change.historical
                        var addedAny = false
                        for (index in historical.indices) {
                            val sample = historical[index]
                            if (liveBuffer.append(
                                    xPx = sample.position.x,
                                    yPx = sample.position.y,
                                    widthPx = width,
                                    heightPx = height,
                                    pressure = change.pressure,
                                    timeMs = sample.uptimeMillis,
                                )
                            ) {
                                addedAny = true
                            }
                        }
                        if (liveBuffer.append(
                                xPx = change.position.x,
                                yPx = change.position.y,
                                widthPx = width,
                                heightPx = height,
                                pressure = change.pressure,
                                timeMs = change.uptimeMillis,
                            )
                        ) {
                            addedAny = true
                        }
                        change.consume()

                        if (addedAny) {
                            drawTick.intValue++
                        }
                        if (!change.pressed) {
                            completedGesture = true
                            break
                        }
                    }
                } finally {
                    val finished = liveBuffer.finishAndReset(completedGesture)
                    activeStrokeTool = null
                    drawTick.intValue++
                    if (finished != null && finished.isValid) {
                        currentOnStrokeCompleted(finished)
                    } else {
                        currentOnStrokeCancelled?.invoke()
                    }
                }
            }
        }
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .focusable(false)
            .graphicsLayer {
                compositingStrategy = if (needsOffscreenLayer) {
                    CompositingStrategy.Offscreen
                } else {
                    CompositingStrategy.Auto
                }
            }
            .then(gestureModifier),
    ) {
        // Subscribe draw phase to incremental live stroke updates with zero recomposition.
        @Suppress("UNUSED_VARIABLE")
        val tick = drawTick.intValue

        val widthPx = size.width
        val heightPx = size.height
        if (widthPx <= 0f || heightPx <= 0f) return@Canvas

        strokeCache.ensureBounds(widthPx, heightPx, referenceWidthDp)
        strokeCache.pruneIfNeeded(state.strokes)

        for (index in state.strokes.indices) {
            val cached = strokeCache.getOrBuild(
                stroke = state.strokes[index],
                width = widthPx,
                height = heightPx,
                refWidthDp = referenceWidthDp,
            ) ?: continue
            val path = cached.path
            val style = cached.strokeStyle
            if (path != null && style != null) {
                drawPath(
                    path = path,
                    color = cached.color,
                    style = style,
                    blendMode = cached.blendMode,
                )
            } else {
                val center = cached.dotCenter ?: continue
                drawCircle(
                    color = cached.color,
                    radius = cached.strokeWidthPx * 0.5f,
                    center = center,
                    blendMode = cached.blendMode,
                )
            }
        }

        if (liveBuffer.isActive && liveBuffer.points.isNotEmpty()) {
            val isEraser = liveBuffer.tool == InkBrushTool.ERASER
            val blendMode = if (isEraser) BlendMode.Clear else BlendMode.SrcOver
            val strokeColor = if (isEraser) {
                Color.Transparent
            } else {
                Color(liveBuffer.colorArgb).copy(alpha = liveBuffer.alpha.coerceIn(0f, 1f))
            }
            val liveWidthPx = liveBuffer.computeLiveWidthPx(widthPx, referenceWidthDp)
            if (liveBuffer.points.size == 1) {
                drawCircle(
                    color = strokeColor,
                    radius = liveWidthPx * 0.5f,
                    center = Offset(liveBuffer.firstX, liveBuffer.firstY),
                    blendMode = blendMode,
                )
            } else {
                val cap = if (liveBuffer.tool == InkBrushTool.HIGHLIGHTER) StrokeCap.Square else StrokeCap.Round
                val style = liveBuffer.strokeStyleFor(liveWidthPx, cap)
                drawPath(
                    path = liveBuffer.path,
                    color = strokeColor,
                    style = style,
                    blendMode = blendMode,
                )
                drawLine(
                    color = strokeColor,
                    start = Offset(liveBuffer.lastMidX, liveBuffer.lastMidY),
                    end = Offset(liveBuffer.prevX, liveBuffer.prevY),
                    strokeWidth = liveWidthPx,
                    cap = cap,
                    blendMode = blendMode,
                )
            }
        }
    }
}

/**
 * Computes resolution-independent pixel width for an [InkStroke] with organic pressure/velocity
 * response on [InkBrushTool.PEN] and uniform precision on Marker, Highlighter, and Eraser.
 */
fun computeEffectiveStrokeWidthPx(
    stroke: InkStroke,
    canvasWidthPx: Float,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
): Float {
    if (!stroke.isValid || !canvasWidthPx.isFinite() || canvasWidthPx <= 0f) return 1f
    val safeRefWidth = if (referenceWidthDp.isFinite() && referenceWidthDp > 0f) {
        referenceWidthDp
    } else {
        DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    val pxPerDp = canvasWidthPx / safeRefWidth
    val basePx = stroke.widthDp * stroke.tool.widthMultiplier * pxPerDp

    val responseFactor = if (stroke.tool == InkBrushTool.PEN && stroke.points.isNotEmpty()) {
        var pressureSum = 0f
        var validPressureCount = 0
        for (p in stroke.points) {
            if (p.pressure.isFinite() && p.pressure > 0f) {
                pressureSum += p.pressure.coerceIn(0.1f, 1.0f)
                validPressureCount++
            }
        }
        val avgPressure = if (validPressureCount > 0) pressureSum / validPressureCount else 1f
        val pressureAdjustment = (avgPressure - 1.0f) * 0.35f

        var speedAdjustment = 0f
        if (stroke.points.size >= 2) {
            val dtMs = stroke.points.last().timestampMs - stroke.points.first().timestampMs
            if (dtMs > 5L) {
                var totalDist = 0f
                for (i in 1 until stroke.points.size) {
                    totalDist += hypot(
                        stroke.points[i].x - stroke.points[i - 1].x,
                        stroke.points[i].y - stroke.points[i - 1].y,
                    )
                }
                val avgSpeedPerSec = totalDist / (dtMs / 1000f)
                speedAdjustment = -(avgSpeedPerSec * 0.06f).coerceIn(0f, 0.18f)
            }
        }
        (1.0f + pressureAdjustment + speedAdjustment).coerceIn(0.65f, 1.15f)
    } else {
        1.0f
    }

    return maxOf(1f, basePx * responseFactor)
}

internal inline fun traceSmoothStroke(
    points: List<NormalizedPoint>,
    widthPx: Float,
    heightPx: Float,
    moveTo: (Float, Float) -> Unit,
    quadraticTo: (Float, Float, Float, Float) -> Unit,
    lineTo: (Float, Float) -> Unit,
) {
    if (points.isEmpty()) return
    var prevX = points[0].x * widthPx
    var prevY = points[0].y * heightPx
    moveTo(prevX, prevY)

    for (index in 1 until points.size) {
        val currentX = points[index].x * widthPx
        val currentY = points[index].y * heightPx
        val midX = (prevX + currentX) * 0.5f
        val midY = (prevY + currentY) * 0.5f
        quadraticTo(prevX, prevY, midX, midY)
        prevX = currentX
        prevY = currentY
    }
    if (points.size > 1) {
        lineTo(prevX, prevY)
    }
}

private fun buildComposeSmoothPath(
    points: List<NormalizedPoint>,
    widthPx: Float,
    heightPx: Float,
): Path {
    val path = Path()
    traceSmoothStroke(
        points = points,
        widthPx = widthPx,
        heightPx = heightPx,
        moveTo = path::moveTo,
        quadraticTo = path::quadraticTo,
        lineTo = path::lineTo,
    )
    return path
}

/**
 * Renders [DrawingState] onto an offscreen ARGB_8888 [Bitmap] for photo/video watermark compositing.
 * Returns `null` when [state] has no strokes or dimensions are invalid.
 */
fun renderDrawingToBitmap(
    state: DrawingState,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
): Bitmap? {
    if (state.isEmpty || !areEditorBitmapDimensionsValid(widthPx, heightPx)) return null
    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    renderDrawingOntoCanvas(
        canvas = canvas,
        state = state,
        widthPx = widthPx,
        heightPx = heightPx,
        referenceWidthDp = referenceWidthDp,
    )
    return bitmap
}

/**
 * Renders [DrawingState] strokes onto an existing Android [android.graphics.Canvas] inside an
 * isolated layer so [InkBrushTool.ERASER] only erases drawing ink and never background content.
 */
fun renderDrawingOntoCanvas(
    canvas: android.graphics.Canvas,
    state: DrawingState,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
) {
    if (state.isEmpty || widthPx <= 0 || heightPx <= 0) return

    val layerCount = canvas.saveLayer(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), null)
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.FILL
    }
    val clearXfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    val path = android.graphics.Path()

    val widthF = widthPx.toFloat()
    val heightF = heightPx.toFloat()

    try {
        for (stroke in state.strokes) {
            if (!stroke.isValid) continue
            val strokeWidthPx = computeEffectiveStrokeWidthPx(stroke, widthF, referenceWidthDp)
            val isEraser = stroke.tool == InkBrushTool.ERASER
            val opaqueRgb = (stroke.colorArgb.toInt() or 0xFF000000.toInt())
            val alphaInt = (stroke.alpha.coerceIn(0f, 1f) * 255f).roundToInt()

            val pts = stroke.points
            if (pts.size == 1) {
                if (isEraser) {
                    dotPaint.xfermode = clearXfermode
                    dotPaint.color = android.graphics.Color.TRANSPARENT
                } else {
                    dotPaint.xfermode = null
                    dotPaint.color = opaqueRgb
                    dotPaint.alpha = alphaInt
                }
                canvas.drawCircle(
                    pts[0].x * widthF,
                    pts[0].y * heightF,
                    strokeWidthPx * 0.5f,
                    dotPaint,
                )
                continue
            }

            if (isEraser) {
                strokePaint.xfermode = clearXfermode
                strokePaint.color = android.graphics.Color.TRANSPARENT
            } else {
                strokePaint.xfermode = null
                strokePaint.color = opaqueRgb
                strokePaint.alpha = alphaInt
            }
            strokePaint.strokeWidth = strokeWidthPx
            strokePaint.strokeCap = if (stroke.tool == InkBrushTool.HIGHLIGHTER) {
                Paint.Cap.SQUARE
            } else {
                Paint.Cap.ROUND
            }

            path.reset()
            traceSmoothStroke(
                points = pts,
                widthPx = widthF,
                heightPx = heightF,
                moveTo = path::moveTo,
                quadraticTo = path::quadTo,
                lineTo = path::lineTo,
            )
            canvas.drawPath(path, strokePaint)
        }
    } finally {
        canvas.restoreToCount(layerCount)
    }
}
