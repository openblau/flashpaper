package com.joeblau.flashpaper.feature.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure pixel-space rectangle in root overlay coordinates so flight math runs identically
 * on Android and pure JVM unit tests without `android.graphics.RectF`.
 */
@Immutable
data class FlightRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
    val centerX: Float get() = left + width * 0.5f
    val centerY: Float get() = top + height * 0.5f
    val isEmpty: Boolean get() = !width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f

    companion object {
        val ZERO: FlightRect = FlightRect(0f, 0f, 0f, 0f)

        fun fromComposeRect(rect: Rect): FlightRect = FlightRect(
            left = rect.left,
            top = rect.top,
            width = rect.width,
            height = rect.height,
        )
    }
}

/**
 * Active CaptureFlight visual payload emitted immediately after shutter / recording-stop
 * while full-resolution compositing and upload preparation proceed off the UI thread.
 */
internal class CaptureFlightResourceLease<T : Any>(
    primary: T?,
    secondary: T? = null,
    private val recycle: (T) -> Unit,
) {
    private val resources = listOfNotNull(primary, secondary).distinct()
    private val lock = Any()
    private var released = false

    val isReleased: Boolean
        get() = synchronized(lock) { released }

    fun release() {
        val toRelease = synchronized(lock) {
            if (released) return
            released = true
            resources
        }
        toRelease.forEach { resource -> runCatching { recycle(resource) } }
    }
}

@Immutable
data class CaptureFlightEvent(
    val sendId: String,
    val recipientGroupId: String,
    val thumbnailBitmap: Bitmap?,
    val watermarkBitmap: Bitmap?,
    val mediaType: CaptureMediaType,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    internal val resourceLease = CaptureFlightResourceLease(thumbnailBitmap, watermarkBitmap) { bitmap ->
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

/**
 * Interpolated visual transform of the flying capture card and landing tile flash at a normalized
 * progress `t in [0f..1f]` along the 300ms Apple CaptureFlight keyframe curve.
 */
@Immutable
data class CaptureFlightFrame(
    val centerX: Float,
    val centerY: Float,
    val scale: Float,
    val rotationRadians: Float,
    val rotationDegrees: Float,
    val cardAlpha: Float,
    val tileFlashAlpha: Float,
)

/**
 * Precomputed Fritsch-Carlson monotone cubic Hermite spline coefficients for a single
 * CaptureFlight arc (`X`, `Y`, `scale`, and `rotation`). Constructed once per flight via
 * `remember(previewRect, targetRect, liftPx)` so every animation frame allocates zero arrays.
 */
@Immutable
class FlightSplinePlan internal constructor(
    private val isEmpty: Boolean,
    private val fallbackCenterX: Float,
    private val fallbackCenterY: Float,
    private val xValues: FloatArray,
    private val xTangents: FloatArray,
    private val yValues: FloatArray,
    private val yTangents: FloatArray,
    private val scaleValues: FloatArray,
    private val scaleTangents: FloatArray,
    private val rotValues: FloatArray,
    private val rotTangents: FloatArray,
) {
    fun evaluateX(progress: Float): Float {
        if (isEmpty) return fallbackCenterX
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return CaptureFlightMath.evaluatePrecomputed(t, CaptureFlightMath.POSITION_TIMES, xValues, xTangents)
    }

    fun evaluateY(progress: Float): Float {
        if (isEmpty) return fallbackCenterY
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return CaptureFlightMath.evaluatePrecomputed(t, CaptureFlightMath.POSITION_TIMES, yValues, yTangents)
    }

    fun evaluateScale(progress: Float): Float {
        if (isEmpty) return 0f
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return CaptureFlightMath.evaluatePrecomputed(t, CaptureFlightMath.SCALE_TIMES, scaleValues, scaleTangents)
            .coerceAtLeast(0.001f)
    }

    fun evaluateRotationRadians(progress: Float): Float {
        if (isEmpty) return 0f
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return CaptureFlightMath.evaluatePrecomputed(t, CaptureFlightMath.ROTATION_TIMES, rotValues, rotTangents)
    }

    fun evaluateRotationDegrees(progress: Float): Float =
        (evaluateRotationRadians(progress) * (180.0 / PI)).toFloat()

    fun evaluate(progress: Float): CaptureFlightFrame {
        if (isEmpty) {
            return CaptureFlightFrame(
                centerX = fallbackCenterX,
                centerY = fallbackCenterY,
                scale = 0f,
                rotationRadians = 0f,
                rotationDegrees = 0f,
                cardAlpha = 0f,
                tileFlashAlpha = 0f,
            )
        }
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        val rotRad = evaluateRotationRadians(t)
        return CaptureFlightFrame(
            centerX = evaluateX(t),
            centerY = evaluateY(t),
            scale = evaluateScale(t),
            rotationRadians = rotRad,
            rotationDegrees = (rotRad * (180.0 / PI)).toFloat(),
            cardAlpha = CaptureFlightMath.evaluateCardAlpha(t),
            tileFlashAlpha = CaptureFlightMath.evaluateTileFlashAlpha(t),
        )
    }
}

/**
 * Exact 1:1 port of Apple `CaptureFlight.swift` parabolic arc keyframes and thumbnail sizing math.
 *
 * Keyframe timeline over `300ms` (`Constants.CAPTURE_FLIGHT_DURATION_MS`):
 * - `0.00 -> 0.22` (`0..66ms`): lift `-10dp` Y, drift `+5% dx` X, scale `1.0 -> 0.86`, tilt `(dx / cardWidth) * 0.12 rad`
 * - `0.22 -> 0.76` (`66..228ms`): arc to `(end.x - 0.04*dx, end.y - 0.80*tileHeight)`, un-rotate to `0`, scale to `fit * 1.55`
 * - `0.76 -> 0.93` (`228..279ms`): drop onto `end`, scale to `fit * 0.82`, landing tile white flash `0 -> 0.24`
 * - `0.88 -> 1.00` (`264..300ms`): card alpha fades `1.0 -> 0.0`
 * - `0.93 -> 1.00` (`279..300ms`): scale `fit * 0.82 -> fit * 0.55`, landing tile flash `0.24 -> 0.0`
 *
 * Reduced-motion / null-thumbnail fallback (`180ms`):
 * - No flying card; flashes the exact landing tile rect from white `alpha = 0.32 -> 0.0`.
 */
object CaptureFlightMath {
    const val FLIGHT_DURATION_MS: Long = Constants.CAPTURE_FLIGHT_DURATION_MS
    const val REDUCED_MOTION_FLASH_DURATION_MS: Long = 180L
    const val MAX_THUMBNAIL_DIMENSION_PX: Int = 896
    const val CARD_CORNER_RADIUS_DP: Float = 24f
    const val LIFT_OFFSET_DP: Float = 10f
    const val TILT_COEFFICIENT_RAD: Float = 0.12f

    const val TILE_FLASH_PEAK_ALPHA: Float = 0.24f
    const val REDUCED_MOTION_FLASH_START_ALPHA: Float = 0.32f

    internal val POSITION_TIMES: FloatArray = floatArrayOf(0.00f, 0.22f, 0.76f, 0.93f, 1.00f)
    internal val SCALE_TIMES: FloatArray = floatArrayOf(0.00f, 0.22f, 0.76f, 0.93f, 1.00f)
    internal val ROTATION_TIMES: FloatArray = floatArrayOf(0.00f, 0.22f, 0.76f, 1.00f)
    private val EMPTY_ARRAY: FloatArray = FloatArray(0)

    /**
     * Precomputes all keyframe values and Fritsch-Carlson Hermite tangents once per flight
     * so per-frame draw/graphicsLayer evaluation allocates zero objects or arrays.
     */
    fun createSplinePlan(
        previewRect: FlightRect,
        targetRect: FlightRect,
        liftPx: Float = LIFT_OFFSET_DP,
    ): FlightSplinePlan {
        if (previewRect.isEmpty || targetRect.isEmpty) {
            return FlightSplinePlan(
                isEmpty = true,
                fallbackCenterX = targetRect.centerX,
                fallbackCenterY = targetRect.centerY,
                xValues = EMPTY_ARRAY,
                xTangents = EMPTY_ARRAY,
                yValues = EMPTY_ARRAY,
                yTangents = EMPTY_ARRAY,
                scaleValues = EMPTY_ARRAY,
                scaleTangents = EMPTY_ARRAY,
                rotValues = EMPTY_ARRAY,
                rotTangents = EMPTY_ARRAY,
            )
        }

        val startX = previewRect.centerX
        val startY = previewRect.centerY
        val endX = targetRect.centerX
        val endY = targetRect.centerY
        val dx = endX - startX
        val tiltRad = (dx / previewRect.width) * TILT_COEFFICIENT_RAD
        val fit = min(targetRect.width / previewRect.width, targetRect.height / previewRect.height)

        val xValues = floatArrayOf(startX, startX + dx * 0.05f, endX - dx * 0.04f, endX, endX)
        val yValues = floatArrayOf(startY, startY - liftPx, endY - targetRect.height * 0.80f, endY, endY)
        val scaleValues = floatArrayOf(1.00f, 0.86f, fit * 1.55f, fit * 0.82f, fit * 0.55f)
        val rotValues = floatArrayOf(0.0f, tiltRad, 0.0f, 0.0f)

        return FlightSplinePlan(
            isEmpty = false,
            fallbackCenterX = endX,
            fallbackCenterY = endY,
            xValues = xValues,
            xTangents = computeMonotoneTangents(POSITION_TIMES, xValues),
            yValues = yValues,
            yTangents = computeMonotoneTangents(POSITION_TIMES, yValues),
            scaleValues = scaleValues,
            scaleTangents = computeMonotoneTangents(SCALE_TIMES, scaleValues),
            rotValues = rotValues,
            rotTangents = computeMonotoneTangents(ROTATION_TIMES, rotValues),
        )
    }

    /**
     * Evaluates the cubic-interpolated card transform and landing flash at normalized time [progress].
     */
    fun evaluate(
        progress: Float,
        previewRect: FlightRect,
        targetRect: FlightRect,
        liftPx: Float = LIFT_OFFSET_DP,
    ): CaptureFlightFrame = createSplinePlan(previewRect, targetRect, liftPx).evaluate(progress)

    fun evaluateCardAlpha(progress: Float): Float {
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return when {
            t <= 0.88f -> 1f
            t >= 1.00f -> 0f
            else -> (1f - ((t - 0.88f) / 0.12f)).coerceIn(0f, 1f)
        }
    }

    fun evaluateTileFlashAlpha(progress: Float): Float {
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return when {
            t <= 0.76f -> 0f
            t <= 0.93f -> (((t - 0.76f) / 0.17f) * TILE_FLASH_PEAK_ALPHA).coerceIn(0f, TILE_FLASH_PEAK_ALPHA)
            t < 1.00f -> ((1f - ((t - 0.93f) / 0.07f)) * TILE_FLASH_PEAK_ALPHA).coerceIn(0f, TILE_FLASH_PEAK_ALPHA)
            else -> 0f
        }
    }

    /**
     * Reduced-motion / no-thumbnail fallback white tile flash alpha (`0.32 -> 0.0` over `180ms`).
     */
    fun evaluateReducedMotionFlash(progress: Float): Float {
        val t = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return (REDUCED_MOTION_FLASH_START_ALPHA * (1f - t)).coerceIn(0f, REDUCED_MOTION_FLASH_START_ALPHA)
    }

    /**
     * Computes power-of-2 `BitmapFactory.Options.inSampleSize` so decoded pixels stay near
     * Apple's `896px` thumbnail cap without wasting heap on full 12MP camera photos.
     */
    fun computeThumbnailSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxDimension: Int = MAX_THUMBNAIL_DIMENSION_PX,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDimension <= 0) return 1
        var sample = 1
        val longest = max(srcWidth, srcHeight)
        while ((longest / (sample * 2)) >= maxDimension) {
            sample *= 2
        }
        return sample
    }

    internal fun computeMonotoneTangents(
        times: FloatArray,
        values: FloatArray,
    ): FloatArray {
        val n = times.size
        require(n >= 2 && n == values.size)
        val secants = FloatArray(n - 1) { i ->
            val dt = times[i + 1] - times[i]
            if (dt > 0f) (values[i + 1] - values[i]) / dt else 0f
        }
        val tangents = FloatArray(n)
        tangents[0] = secants[0]
        tangents[n - 1] = secants[n - 2]
        for (i in 1 until n - 1) {
            val left = secants[i - 1]
            val right = secants[i]
            tangents[i] = if (left == 0f || right == 0f || (left > 0f) != (right > 0f)) {
                0f
            } else {
                val hPrev = times[i] - times[i - 1]
                val hNext = times[i + 1] - times[i]
                val w1 = 2f * hNext + hPrev
                val w2 = hNext + 2f * hPrev
                (w1 + w2) / (w1 / left + w2 / right)
            }
        }
        return tangents
    }

    internal fun evaluatePrecomputed(
        t: Float,
        times: FloatArray,
        values: FloatArray,
        tangents: FloatArray,
    ): Float {
        val n = times.size
        if (t <= times[0]) return values[0]
        if (t >= times[n - 1]) return values[n - 1]

        var seg = 0
        for (i in 0 until n - 1) {
            if (t >= times[i] && t <= times[i + 1]) {
                seg = i
                break
            }
        }

        val h = times[seg + 1] - times[seg]
        if (h <= 0f) return values[seg]
        val u = ((t - times[seg]) / h).coerceIn(0f, 1f)
        val u2 = u * u
        val u3 = u2 * u
        val h00 = 2f * u3 - 3f * u2 + 1f
        val h10 = u3 - 2f * u2 + u
        val h01 = -2f * u3 + 3f * u2
        val h11 = u3 - u2

        return h00 * values[seg] +
            h10 * h * tangents[seg] +
            h01 * values[seg + 1] +
            h11 * h * tangents[seg + 1]
    }

    /**
     * Fritsch-Carlson monotone cubic Hermite interpolation matching UIKit's
     * `.calculationModeCubic` smoothly through every keyframe without unwanted overshoot.
     */
    internal fun evaluateMonotoneCubic(
        t: Float,
        times: FloatArray,
        values: FloatArray,
    ): Float {
        val tangents = computeMonotoneTangents(times, values)
        return evaluatePrecomputed(t, times, values, tangents)
    }
}

/**
 * Off-main-thread thumbnail decoder mirroring Apple's `@concurrent CaptureStill.thumbnail()`
 * with `896px` max pixel dimension and upright EXIF orientation normalization.
 */
object CaptureStillDecoder {
    suspend fun decodePhotoThumbnail(
        photoFile: File,
        maxDimensionPx: Int = CaptureFlightMath.MAX_THUMBNAIL_DIMENSION_PX,
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (!photoFile.exists()) return@withContext null
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(photoFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            val sampleSize = CaptureFlightMath.computeThumbnailSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                maxDimension = maxDimensionPx,
            )
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val sampled = BitmapFactory.decodeFile(photoFile.absolutePath, decodeOpts)
                ?: return@runCatching null

            val orientation = runCatching {
                ExifInterface(photoFile).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val upright = applyExifOrientation(sampled, orientation)
            scaleToMaxDimension(upright, maxDimensionPx)
        }.getOrNull()
    }

    suspend fun decodeVideoLastFrameThumbnail(
        videoFile: File,
        durationMs: Long = 0L,
        maxDimensionPx: Int = CaptureFlightMath.MAX_THUMBNAIL_DIMENSION_PX,
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (!videoFile.exists()) return@withContext null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val effectiveDurationMs = if (durationMs > 0L) {
                durationMs
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
            val targetTimeUs = max(0L, (effectiveDurationMs - 100L) * 1_000L)
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    targetTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDimensionPx,
                    maxDimensionPx,
                ) ?: retriever.getFrameAtTime(targetTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } else {
                retriever.getFrameAtTime(targetTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return@withContext null
            scaleToMaxDimension(frame, maxDimensionPx)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) bitmap.recycle()
        return transformed
    }

    private fun scaleToMaxDimension(bitmap: Bitmap, maxDimensionPx: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxDimensionPx || longest <= 0) return bitmap
        val ratio = maxDimensionPx.toFloat() / longest.toFloat()
        val dstW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val dstH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, dstW, dstH, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }
}

private val FlightCardShape = RoundedCornerShape(CaptureFlightMath.CARD_CORNER_RADIUS_DP.dp)

/**
 * Full-screen non-interactive CaptureFlight parabolic card animation overlay mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Camera/Views/CaptureFlight.swift` 1:1.
 *
 * Layered above both the live camera preview and the 4×2 recipient tile grid so the captured
 * still + watermark smoothly arcs over `300ms` from [previewRect] into the exact [targetRect]
 * of the tapped recipient tile (or runs the `180ms` white tile flash under Reduced Motion).
 */
@Composable
fun CaptureFlightOverlay(
    event: CaptureFlightEvent?,
    previewRect: FlightRect,
    targetRect: FlightRect?,
    reduceMotion: Boolean,
    onFlightFinished: (sendId: String) -> Unit,
    onFlightRenderingChanged: (CaptureFlightEvent, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    if (event == null) return

    val latestOnFinished by rememberUpdatedState(onFlightFinished)
    val latestOnRenderingChanged by rememberUpdatedState(onFlightRenderingChanged)
    DisposableEffect(event) {
        latestOnRenderingChanged(event, true)
        onDispose {
            latestOnFinished(event.sendId)
            event.resourceLease.release()
            latestOnRenderingChanged(event, false)
        }
    }

    if (targetRect == null || previewRect.isEmpty || targetRect.isEmpty) {
        LaunchedEffect(event.sendId) {
            latestOnFinished(event.sendId)
        }
        return
    }

    val density = LocalDensity.current
    val progress = remember(event.sendId) { Animatable(0f) }
    val useReducedFlash = reduceMotion || event.thumbnailBitmap == null

    LaunchedEffect(event.sendId, useReducedFlash) {
        progress.snapTo(0f)
        val durationMs = if (useReducedFlash) {
            CaptureFlightMath.REDUCED_MOTION_FLASH_DURATION_MS.toInt()
        } else {
            CaptureFlightMath.FLIGHT_DURATION_MS.toInt()
        }
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = durationMs,
                easing = LinearEasing,
            ),
        )
        latestOnFinished(event.sendId)
    }

    val targetWidthDp = with(density) { targetRect.width.toDp() }
    val targetHeightDp = with(density) { targetRect.height.toDp() }
    val targetOffset = remember(targetRect) {
        IntOffset(targetRect.left.roundToInt(), targetRect.top.roundToInt())
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics { },
    ) {
        if (useReducedFlash) {
            Box(
                modifier = Modifier
                    .offset { targetOffset }
                    .size(width = targetWidthDp, height = targetHeightDp)
                    .drawBehind {
                        val flashAlpha = CaptureFlightMath.evaluateReducedMotionFlash(progress.value)
                        if (flashAlpha > 0.001f) {
                            drawRect(Color.White.copy(alpha = flashAlpha))
                        }
                    },
            )
        } else {
            val liftPx = with(density) { CaptureFlightMath.LIFT_OFFSET_DP.dp.toPx() }
            val splinePlan = remember(previewRect, targetRect, liftPx) {
                CaptureFlightMath.createSplinePlan(
                    previewRect = previewRect,
                    targetRect = targetRect,
                    liftPx = liftPx,
                )
            }

            // Landing tile white confirmation flash (mounted for full 300ms; alpha driven in drawBehind)
            Box(
                modifier = Modifier
                    .offset { targetOffset }
                    .size(width = targetWidthDp, height = targetHeightDp)
                    .drawBehind {
                        val flashAlpha = CaptureFlightMath.evaluateTileFlashAlpha(progress.value)
                        if (flashAlpha > 0.001f) {
                            drawRect(Color.White.copy(alpha = flashAlpha))
                        }
                    },
            )

            // Flying captured card (mounted for full 300ms; transform & alpha driven purely in graphicsLayer)
            val thumbnailImage = remember(event.sendId, event.thumbnailBitmap) {
                event.thumbnailBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
            }
            val watermarkImage = remember(event.sendId, event.watermarkBitmap) {
                event.watermarkBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
            }
            val cardWidthDp = with(density) { previewRect.width.toDp() }
            val cardHeightDp = with(density) { previewRect.height.toDp() }

            if (thumbnailImage != null) {
                Box(
                    modifier = Modifier
                        .size(width = cardWidthDp, height = cardHeightDp)
                        .graphicsLayer {
                            val t = progress.value
                            val cardAlpha = CaptureFlightMath.evaluateCardAlpha(t)
                            alpha = cardAlpha
                            if (cardAlpha > 0.001f) {
                                transformOrigin = TransformOrigin.Center
                                translationX = splinePlan.evaluateX(t) - previewRect.width * 0.5f
                                translationY = splinePlan.evaluateY(t) - previewRect.height * 0.5f
                                val s = splinePlan.evaluateScale(t)
                                scaleX = s
                                scaleY = s
                                rotationZ = splinePlan.evaluateRotationDegrees(t)
                            }
                        }
                        .shadow(
                            elevation = 18.dp,
                            shape = FlightCardShape,
                            ambientColor = Color.Black.copy(alpha = 0.35f),
                            spotColor = Color.Black.copy(alpha = 0.35f),
                        )
                        .clip(FlightCardShape)
                        .border(
                            width = 1.dp,
                            color = Color.White.copy(alpha = 0.45f),
                            shape = FlightCardShape,
                        ),
                ) {
                    Image(
                        bitmap = thumbnailImage,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (watermarkImage != null) {
                        Image(
                            bitmap = watermarkImage,
                            contentDescription = null,
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}
