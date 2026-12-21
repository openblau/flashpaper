package com.joeblau.flashpaper.core.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.MusicTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Overlay fitting strategy matching Apple's photo and video watermarks:
 * - [FIT_WIDTH_CENTER_VERTICAL]: matches `PhotoCompositor.compositeWatermark` (fills target width, centered vertically).
 * - [FIT_INSIDE_CENTER]: matches `AVVideoComposition.overlay` (aspect-fits inside render size, centered on both axes).
 */
enum class OverlayFitMode {
    FIT_WIDTH_CENTER_VERTICAL,
    FIT_INSIDE_CENTER,
}

/**
 * Upright render geometry computed from a video track's natural dimensions and rotation metadata.
 * Mirrors `AVAssetTrack.normalizedLayout` in `AVAssetTrack+Extensions.swift`.
 */
data class UprightVideoLayout(
    val renderWidth: Int,
    val renderHeight: Int,
    val rotationDegrees: Int,
    val isPortrait9By16: Boolean,
)

data class VideoOutputSize(
    val width: Int,
    val height: Int,
)

/**
 * Pure floating-point overlay placement rectangle (JVM unit-testable without `android.graphics.RectF`).
 */
data class OverlayRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

/**
 * Pure video-track orientation and overlay placement geometry matching `AVAssetTrack+Extensions.swift`
 * and `PhotoCompositor` (`CameraViewController+AVCapturePhotoCaptureDelegate.swift`).
 */
object VideoTrackLayout {
    /**
     * Computes upright render dimensions from raw encoded track dimensions and rotation metadata.
     */
    fun computeUprightLayout(
        naturalWidth: Int,
        naturalHeight: Int,
        rotationDegrees: Int,
    ): UprightVideoLayout {
        val safeW = max(0, naturalWidth)
        val safeH = max(0, naturalHeight)
        val normalizedRotation = CameraOrientationPolicy.normalizedAngle(rotationDegrees.toFloat())
        val swapsAxes = (normalizedRotation == 90 || normalizedRotation == 270)
        val renderW = if (swapsAxes) safeH else safeW
        val renderH = if (swapsAxes) safeW else safeH
        val isPortrait9x16 = renderW > 0 && renderH > 0 && renderH > renderW &&
            abs(renderW * 16 - renderH * 9) <= max(16, renderW / 64)
        return UprightVideoLayout(
            renderWidth = renderW,
            renderHeight = renderH,
            rotationDegrees = normalizedRotation,
            isPortrait9By16 = isPortrait9x16,
        )
    }

    fun computeCropMatchedSize(
        canvasWidth: Float,
        canvasHeight: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): VideoOutputSize {
        if (sourceWidth <= 0 || sourceHeight <= 0) return VideoOutputSize(2, 2)
        if (!canvasWidth.isFinite() || !canvasHeight.isFinite() || canvasWidth <= 0f || canvasHeight <= 0f) {
            return VideoOutputSize(
                width = max(2, (sourceWidth / 2) * 2),
                height = max(2, (sourceHeight / 2) * 2),
            )
        }
        val scale = min(sourceWidth.toFloat() / canvasWidth, sourceHeight.toFloat() / canvasHeight)
        val fitW = canvasWidth * scale
        val fitH = canvasHeight * scale
        return VideoOutputSize(
            width = max(2, (floor((fitW / 2f).toDouble()) * 2.0).toInt()),
            height = max(2, (floor((fitH / 2f).toDouble()) * 2.0).toInt()),
        )
    }

    /**
     * Computes the exact destination rectangle for an overlay bitmap on a target photo or video frame.
     */
    fun computeCenteredOverlayRect(
        canvasWidth: Int,
        canvasHeight: Int,
        overlayWidth: Int,
        overlayHeight: Int,
        fitMode: OverlayFitMode,
    ): OverlayRect {
        if (canvasWidth <= 0 || canvasHeight <= 0 || overlayWidth <= 0 || overlayHeight <= 0) {
            return OverlayRect(0f, 0f, 0f, 0f)
        }
        val cw = canvasWidth.toFloat()
        val ch = canvasHeight.toFloat()
        val ow = overlayWidth.toFloat()
        val oh = overlayHeight.toFloat()

        return when (fitMode) {
            OverlayFitMode.FIT_WIDTH_CENTER_VERTICAL -> {
                val widthRatio = cw / ow
                val scaledH = oh * widthRatio
                val yOffset = (ch - scaledH) / 2f
                OverlayRect(left = 0f, top = yOffset, width = cw, height = scaledH)
            }
            OverlayFitMode.FIT_INSIDE_CENTER -> {
                val scale = min(cw / ow, ch / oh)
                val scaledW = ow * scale
                val scaledH = oh * scale
                val xOffset = (cw - scaledW) / 2f
                val yOffset = (ch - scaledH) / 2f
                OverlayRect(left = xOffset, top = yOffset, width = scaledW, height = scaledH)
            }
        }
    }
}

/**
 * Photo & video overlay compositor matching Apple `PhotoCompositor` and `VideoWatermarkCompositor`.
 *
 * Performance & parity guarantees:
 * - Unedited videos (no drawing, text, or music badge) take a strict ZERO-REENCODE fast path,
 *   returning the original MP4 untouched for instant encryption and upload.
 * - Edited videos run a single hardware GPU Media3 `Transformer` pass with `OverlayEffect` + `BitmapOverlay`.
 * - Portrait photos decode EXIF orientation cleanly before compositing drawing, text, and optional
 *   music badge overlays, writing atomically at JPEG quality 92.
 */
object MediaOverlayCompositor {
    const val DEFAULT_JPEG_QUALITY: Int = 92
    const val MAX_PHOTO_DIMENSION_PX: Int = 4096

    /** Returns true when at least one visual overlay layer requires compositing. */
    fun hasEdits(
        drawingBitmap: Bitmap? = null,
        textBitmap: Bitmap? = null,
        musicBadgeBitmap: Bitmap? = null,
        musicTrack: MusicTrack? = null,
    ): Boolean = drawingBitmap != null || textBitmap != null || musicBadgeBitmap != null || musicTrack != null

    /**
     * Computes power-of-two `BitmapFactory.Options.inSampleSize` when downscaling large camera
     * captures to stay within [maxDimensionPx].
     */
    internal fun computeSampleSize(srcWidth: Int, srcHeight: Int, maxDimensionPx: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDimensionPx <= 0) return 1
        var sample = 1
        val longest = max(srcWidth, srcHeight)
        while ((longest.toLong() + sample - 1L) / sample > maxDimensionPx && sample <= Int.MAX_VALUE / 2) {
            sample *= 2
        }
        return sample
    }

    /**
     * Decodes a JPEG/HEIC photo file into an upright [Bitmap], honoring EXIF rotation and mirroring tags.
     * Supports `inJustDecodeBounds` + power-of-two `inSampleSize` downscaling when [maxDimensionPx] > 0,
     * and optional mutable allocation ([inMutable] = true) for zero-copy in-place overlay drawing.
     */
    fun decodeUprightBitmap(
        file: File,
        maxDimensionPx: Int = 0,
        inMutable: Boolean = false,
    ): Bitmap? {
        if (!file.exists()) return null
        val sampleSize = if (maxDimensionPx > 0) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            computeSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx)
        } else {
            1
        }
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            this.inMutable = inMutable
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOptions) ?: return null
        val orientation = runCatching {
            ExifInterface(file).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = orientationToMatrix(orientation) ?: return decoded
        val transformed = Bitmap.createBitmap(
            decoded,
            0,
            0,
            decoded.width,
            decoded.height,
            matrix,
            true,
        )
        if (transformed !== decoded) {
            decoded.recycle()
        }
        if (inMutable && !transformed.isMutable) {
            val mutableCopy = transformed.copy(Bitmap.Config.ARGB_8888, true)
            transformed.recycle()
            return mutableCopy
        }
        return transformed
    }

    /**
     * Composites optional drawing, text, and music badge layers onto an upright portrait [baseBitmap].
     * Returns [baseBitmap] untouched when no overlays are provided. When [inPlace] is `true` and
     * [baseBitmap] is mutable, draws directly onto [baseBitmap] without allocating another full-res bitmap.
     */
    fun compositePhotoOverlays(
        baseBitmap: Bitmap,
        drawingBitmap: Bitmap? = null,
        textBitmap: Bitmap? = null,
        musicBadgeBitmap: Bitmap? = null,
        musicTrack: MusicTrack? = null,
        inPlace: Boolean = false,
    ): Bitmap {
        if (!hasEdits(drawingBitmap, textBitmap, musicBadgeBitmap, musicTrack)) {
            return baseBitmap
        }
        val output = if (inPlace && baseBitmap.isMutable) {
            baseBitmap
        } else {
            Bitmap.createBitmap(baseBitmap.width, baseBitmap.height, Bitmap.Config.ARGB_8888)
        }
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (output !== baseBitmap) {
            canvas.drawBitmap(baseBitmap, 0f, 0f, paint)
        }
        drawOverlayLayer(canvas, drawingBitmap, OverlayFitMode.FIT_WIDTH_CENTER_VERTICAL, paint)
        drawOverlayLayer(canvas, textBitmap, OverlayFitMode.FIT_WIDTH_CENTER_VERTICAL, paint)

        val badge = musicBadgeBitmap ?: musicTrack?.let { renderMusicBadgeBitmap(it, baseBitmap.width) }
        if (badge != null) {
            drawMusicBadgeOnCanvas(canvas, badge, paint)
            if (musicBadgeBitmap == null) {
                badge.recycle()
            }
        }
        return output
    }

    /**
     * Composites optional overlays onto a captured portrait JPEG file and writes the result atomically
     * to [outputFile]. Skips re-encoding when no overlays exist and the image is already upright.
     */
    suspend fun compositePhotoFile(
        inputFile: File,
        outputFile: File,
        drawingBitmap: Bitmap? = null,
        textBitmap: Bitmap? = null,
        musicBadgeBitmap: Bitmap? = null,
        musicTrack: MusicTrack? = null,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            require(inputFile.exists()) { "Input photo does not exist: ${inputFile.absolutePath}" }
            val editsPresent = hasEdits(drawingBitmap, textBitmap, musicBadgeBitmap, musicTrack)
            val orientation = runCatching {
                ExifInterface(inputFile).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val alreadyUpright = orientation == ExifInterface.ORIENTATION_NORMAL ||
                orientation == ExifInterface.ORIENTATION_UNDEFINED

            if (!editsPresent && alreadyUpright) {
                if (inputFile.canonicalPath != outputFile.canonicalPath) {
                    replaceFileAtomically(outputFile) { tempFile ->
                        inputFile.copyTo(tempFile, overwrite = true)
                    }
                }
                return@withContext Result.success(outputFile)
            }

            // Decode upright & mutable so overlays draw in-place without holding 3 full-res ARGB_8888 bitmaps.
            val upright = decodeUprightBitmap(
                file = inputFile,
                maxDimensionPx = MAX_PHOTO_DIMENSION_PX,
                inMutable = editsPresent,
            ) ?: error("Failed to decode captured photo: ${inputFile.absolutePath}")
            val composited = try {
                compositePhotoOverlays(
                    baseBitmap = upright,
                    drawingBitmap = drawingBitmap,
                    textBitmap = textBitmap,
                    musicBadgeBitmap = musicBadgeBitmap,
                    musicTrack = musicTrack,
                    inPlace = true,
                )
            } catch (error: Throwable) {
                upright.recycle()
                throw error
            }

            try {
                replaceFileAtomically(outputFile) { tempFile ->
                    FileOutputStream(tempFile).use { stream ->
                        val ok = composited.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(50, 100), stream)
                        check(ok) { "Failed to encode composited JPEG." }
                        stream.flush()
                        stream.fd.sync()
                    }
                }
                Result.success(outputFile)
            } finally {
                if (composited !== upright) composited.recycle()
                upright.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /**
     * Renders a crisp dark frosted-glass music pill badge for optional compositing onto captures.
     */
    fun renderMusicBadgeBitmap(
        track: MusicTrack,
        targetCanvasWidthPx: Int,
    ): Bitmap {
        val width = (targetCanvasWidthPx * 0.72f).roundToInt().coerceIn(240, 820)
        val height = (width * 0.16f).roundToInt().coerceIn(56, 128)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val cornerRadius = height / 2f
        val rect = RectF(1.5f, 1.5f, width - 1.5f, height - 1.5f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB81C1C1E.toInt()
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x45FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = max(1.5f, height * 0.02f)
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, strokePaint)

        val badgeCircleRadius = height * 0.30f
        val badgeCx = height * 0.52f
        val badgeCy = height / 2f
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF3B30.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(badgeCx, badgeCy, badgeCircleRadius, accentPaint)

        val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = height * 0.34f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val noteBaseline = badgeCy - (notePaint.descent() + notePaint.ascent()) / 2f
        canvas.drawText("♪", badgeCx, noteBaseline, notePaint)

        val textLeft = badgeCx + badgeCircleRadius + height * 0.22f
        val textMaxWidth = (width - textLeft - height * 0.35f).coerceAtLeast(40f)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = height * 0.30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            textSize = height * 0.23f
            typeface = Typeface.DEFAULT
        }

        val subtitle = track.displaySubtitle
        val ellipsizedTitle = TextUtils.ellipsize(track.title, titlePaint, textMaxWidth, TextUtils.TruncateAt.END).toString()
        if (subtitle.isBlank()) {
            val baseline = height / 2f - (titlePaint.descent() + titlePaint.ascent()) / 2f
            canvas.drawText(ellipsizedTitle, textLeft, baseline, titlePaint)
        } else {
            val ellipsizedSub = TextUtils.ellipsize(subtitle, subtitlePaint, textMaxWidth, TextUtils.TruncateAt.END).toString()
            val titleY = height * 0.44f
            val subY = height * 0.76f
            canvas.drawText(ellipsizedTitle, textLeft, titleY, titlePaint)
            canvas.drawText(ellipsizedSub, textLeft, subY, subtitlePaint)
        }
        return bitmap
    }

    /**
     * Builds a Media3 [OverlayEffect] wrapping a full-frame static [BitmapOverlay].
     * Exposed so downstream video composition pipelines can combine this effect with additional effects.
     */
    @OptIn(UnstableApi::class)
    fun buildVideoOverlayEffect(overlayBitmap: Bitmap): OverlayEffect {
        val settings = StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(0f, 0f)
            .setOverlayFrameAnchor(0f, 0f)
            .setScale(1f, 1f)
            .setAlphaScale(1f)
            .build()
        val bitmapOverlay = BitmapOverlay.createStaticBitmapOverlay(overlayBitmap, settings)
        return OverlayEffect(ImmutableList.of<TextureOverlay>(bitmapOverlay))
    }

    /**
     * Composites optional drawing, text, and music badge overlays onto a recorded MP4 video using
     * Media3 `Transformer` + `OverlayEffect` + `BitmapOverlay`.
     *
     * An optional local soundtrack is mixed before sending. With no edits or soundtrack the
     * captured video passes through without decoding or transcoding. When [cropToOverlay] is true,
     * the video is center-cropped to [drawingBitmap]'s aspect before the overlay is applied.
     */
    @OptIn(UnstableApi::class)
    suspend fun compositeVideoFile(
        context: Context,
        inputVideoFile: File,
        outputVideoFile: File,
        drawingBitmap: Bitmap? = null,
        textBitmap: Bitmap? = null,
        musicBadgeBitmap: Bitmap? = null,
        musicTrack: MusicTrack? = null,
        soundtrack: VideoSoundtrack? = null,
        cropToOverlay: Boolean = false,
    ): Result<File> = compositeVideoFile(
        context = context,
        inputVideoFile = inputVideoFile,
        outputVideoFile = outputVideoFile,
        drawingBitmap = drawingBitmap,
        textBitmap = textBitmap,
        musicBadgeBitmap = musicBadgeBitmap,
        musicTrack = musicTrack,
        soundtrack = soundtrack,
        cropToOverlay = cropToOverlay,
        transform = ::runMedia3OverlayTransform,
    )

    /** [transform] is the Media3 pass; tests substitute it to exercise failure and cancellation. */
    internal suspend fun compositeVideoFile(
        context: Context,
        inputVideoFile: File,
        outputVideoFile: File,
        drawingBitmap: Bitmap?,
        textBitmap: Bitmap?,
        musicBadgeBitmap: Bitmap?,
        musicTrack: MusicTrack?,
        soundtrack: VideoSoundtrack?,
        cropToOverlay: Boolean,
        transform: VideoOverlayTransform,
    ): Result<File> {
        val inputExists = withContext(Dispatchers.IO) { inputVideoFile.exists() }
        if (!inputExists) {
            return Result.failure(IllegalArgumentException("Input video does not exist: ${inputVideoFile.absolutePath}"))
        }

        var combinedOverlay: Bitmap? = null
        var outputTouched = false
        var succeeded = false
        val soundtrackUri = soundtrack?.uri
        if (soundtrackUri != null) {
            VideoSoundtrack.acquireExportUse(soundtrackUri)
        }
        return try {
            validateMovieExportPaths(inputVideoFile, outputVideoFile)
            val hasOverlay = hasEdits(drawingBitmap, textBitmap, musicBadgeBitmap, musicTrack)
            if (!hasOverlay && soundtrack == null) {
                val fastPath = withContext(Dispatchers.IO) {
                    val extended = runCatching { holdPictureThroughAudio(inputVideoFile, outputVideoFile) }
                    if (extended.isSuccess) {
                        val file = extended.getOrThrow()
                        outputTouched = (file == outputVideoFile)
                        Result.success(file)
                    } else {
                        // Optional freeze-frame extension failed; fall back cleanly to the already-valid input MP4.
                        if (outputVideoFile.exists() && outputVideoFile != inputVideoFile) {
                            runCatching { outputVideoFile.delete() }
                        }
                        Result.success(inputVideoFile)
                    }
                }
                succeeded = fastPath.isSuccess
                fastPath
            } else {
                val (durationMs, overlay, outputSize) = withContext(Dispatchers.IO) {
                    val duration = if (soundtrack != null) movieDurationMs(inputVideoFile) else 0L
                    if (!hasOverlay) return@withContext Triple(duration, null, null)
                    val layout = inspectVideoLayout(inputVideoFile)
                    val width = layout.renderWidth.takeIf { it > 0 } ?: 1080
                    val height = layout.renderHeight.takeIf { it > 0 } ?: 1920
                    // #104 (C0438): crop edited video to the editor aspect before the full-frame overlay.
                    val targetSize = if (cropToOverlay && drawingBitmap != null) {
                        VideoTrackLayout.computeCropMatchedSize(
                            canvasWidth = drawingBitmap.width.toFloat(),
                            canvasHeight = drawingBitmap.height.toFloat(),
                            sourceWidth = width,
                            sourceHeight = height,
                        )
                    } else {
                        null
                    }
                    Triple(
                        duration,
                        buildCombinedTransparentOverlay(
                            canvasWidth = targetSize?.width ?: width,
                            canvasHeight = targetSize?.height ?: height,
                            drawingBitmap = drawingBitmap,
                            textBitmap = textBitmap,
                            musicBadgeBitmap = musicBadgeBitmap,
                            musicTrack = musicTrack,
                        ),
                        targetSize,
                    )
                }
                combinedOverlay = overlay
                // Media3 writes a fresh container, which drops an app envelope already on the input.
                val inputMetadata = withContext(Dispatchers.IO) {
                    FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(inputVideoFile)
                }
                val gains = if (soundtrack != null) withContext(Dispatchers.IO) {
                    MusicDucking.analyze(inputVideoFile)
                } else null
                withContext(Dispatchers.IO) {
                    outputVideoFile.parentFile?.mkdirs()
                    outputTouched = true
                    if (outputVideoFile.exists()) outputVideoFile.delete()
                }
                val result = withContext(Dispatchers.Main) {
                    transform.run(
                        musicGains = gains,
                        context = context.applicationContext,
                        inputVideoFile = inputVideoFile,
                        outputVideoFile = outputVideoFile,
                        combinedOverlay = combinedOverlay,
                        soundtrack = soundtrack,
                        durationMs = durationMs,
                        outputSize = outputSize,
                    )
                }
                val finalMovie = withContext(Dispatchers.IO) {
                    result.mapCatching { transformed ->
                        val movie = runCatching {
                            holdPictureThroughAudio(transformed, outputVideoFile)
                        }.getOrElse {
                            // Optional freeze-frame extension failed; keep the already-valid transformed MP4.
                            transformed
                        }
                        if (inputMetadata != null &&
                            FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(movie) == null
                        ) {
                            FlashpaperMetadataCodec.writeVideoMetadata(movie, inputMetadata)
                        }
                        movie
                    }
                }
                succeeded = finalMovie.isSuccess
                finalMovie
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        } finally {
            combinedOverlay?.recycle()
            if (soundtrackUri != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { VideoSoundtrack.releaseExportUse(context, soundtrackUri) }
                }
            }
            if (outputTouched && !succeeded) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { if (outputVideoFile.exists()) outputVideoFile.delete() }
                }
            }
        }
    }

    // MARK: - Internal Helpers

    @OptIn(UnstableApi::class)
    private suspend fun runMedia3OverlayTransform(
        context: Context,
        inputVideoFile: File,
        outputVideoFile: File,
        combinedOverlay: Bitmap?,
        soundtrack: VideoSoundtrack?,
        musicGains: FloatArray?,
        durationMs: Long,
        outputSize: VideoOutputSize?,
    ): Result<File> {
        val soundtrackProgress = soundtrack?.let { SoundtrackProcessingTracker() }
        val videoEffects = listOfNotNull(
            outputSize?.let {
                Presentation.createForWidthAndHeight(
                    it.width,
                    it.height,
                    Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
                )
            },
            combinedOverlay?.let { buildVideoOverlayEffect(it) },
        )
        val effects = Effects(
            if (soundtrack != null) listOf(SoundtrackGain(floatArrayOf(MusicDucking.MICROPHONE_GAIN))) else emptyList(),
            videoEffects,
        )
        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(inputVideoFile)))
            .setEffects(effects)
            .build()
        val exportResult = CompletableDeferred<Result<File>>()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(MAX_VIDEO_EXPORT_BITRATE_BPS)
                    .build(),
            )
            .build()
        val transformer = Transformer.Builder(context)
            .setEncoderFactory(encoderFactory)
            .addListener(
                object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) {
                        val failure = soundtrackExportFailure(
                            soundtrack = soundtrack,
                            movieDurationMs = durationMs,
                            audioMimeType = result.audioMimeType,
                            processedSoundtrackMs = soundtrackProgress?.processedDurationMs ?: 0L,
                        )
                        exportResult.complete(
                            if (failure == null) Result.success(outputVideoFile) else Result.failure(failure),
                        )
                    }

                    override fun onError(
                        composition: Composition,
                        result: ExportResult,
                        exportException: ExportException,
                    ) {
                        exportResult.complete(Result.failure(exportException))
                    }
                },
            )
            .build()

        return awaitCancellableExport(
            result = exportResult,
            start = {
                if (soundtrack == null) {
                    transformer.start(editedMediaItem, outputVideoFile.absolutePath)
                } else {
                    val composition = soundtrack.mixWith(
                        camera = editedMediaItem,
                        movieDurationMs = durationMs,
                        gains = requireNotNull(musicGains),
                        onFramesProcessed = requireNotNull(soundtrackProgress)::recordFrames,
                    )
                    transformer.start(composition, outputVideoFile.absolutePath)
                }
            },
            cancel = transformer::cancel,
        )
    }

    private fun inspectVideoLayout(videoFile: File): UprightVideoLayout {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            VideoTrackLayout.computeUprightLayout(width, height, rotation)
        } catch (_: Throwable) {
            UprightVideoLayout(renderWidth = 1080, renderHeight = 1920, rotationDegrees = 0, isPortrait9By16 = true)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun buildCombinedTransparentOverlay(
        canvasWidth: Int,
        canvasHeight: Int,
        drawingBitmap: Bitmap?,
        textBitmap: Bitmap?,
        musicBadgeBitmap: Bitmap?,
        musicTrack: MusicTrack?,
    ): Bitmap {
        val overlay = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlay)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        drawOverlayLayer(canvas, drawingBitmap, OverlayFitMode.FIT_INSIDE_CENTER, paint)
        drawOverlayLayer(canvas, textBitmap, OverlayFitMode.FIT_INSIDE_CENTER, paint)

        val badge = musicBadgeBitmap ?: musicTrack?.let { renderMusicBadgeBitmap(it, canvasWidth) }
        if (badge != null) {
            drawMusicBadgeOnCanvas(canvas, badge, paint)
            if (musicBadgeBitmap == null) {
                badge.recycle()
            }
        }
        return overlay
    }

    private fun drawOverlayLayer(
        canvas: Canvas,
        overlay: Bitmap?,
        fitMode: OverlayFitMode,
        paint: Paint,
    ) {
        if (overlay == null || overlay.width <= 0 || overlay.height <= 0) return
        val rect = VideoTrackLayout.computeCenteredOverlayRect(
            canvasWidth = canvas.width,
            canvasHeight = canvas.height,
            overlayWidth = overlay.width,
            overlayHeight = overlay.height,
            fitMode = fitMode,
        )
        canvas.drawBitmap(
            overlay,
            null,
            RectF(rect.left, rect.top, rect.right, rect.bottom),
            paint,
        )
    }

    private fun drawMusicBadgeOnCanvas(
        canvas: Canvas,
        badge: Bitmap,
        paint: Paint,
    ) {
        if (badge.width <= 0 || badge.height <= 0) return
        val maxBadgeWidth = canvas.width * 0.78f
        val scale = if (badge.width > maxBadgeWidth) maxBadgeWidth / badge.width.toFloat() else 1f
        val drawW = badge.width * scale
        val drawH = badge.height * scale
        val left = (canvas.width - drawW) / 2f
        val bottomMargin = canvas.height * 0.055f
        val top = (canvas.height - drawH - bottomMargin).coerceAtLeast(0f)
        canvas.drawBitmap(badge, null, RectF(left, top, left + drawW, top + drawH), paint)
    }

    private fun orientationToMatrix(exifOrientation: Int): Matrix? {
        val matrix = Matrix()
        when (exifOrientation) {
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
            else -> return null
        }
        return matrix
    }
}

internal fun replaceFileAtomically(outputFile: File, writeTempFile: (File) -> Unit): File {
    val destination = outputFile.absoluteFile
    val parent = destination.parentFile ?: throw IOException("Output photo has no parent directory.")
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Unable to create output directory: ${parent.absolutePath}")
    }
    val tempFile = File.createTempFile(".${destination.name}.", ".tmp", parent)
    var committed = false
    return try {
        writeTempFile(tempFile)
        Files.move(
            tempFile.toPath(),
            destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        committed = true
        destination
    } finally {
        if (!committed) tempFile.delete()
    }
}

/** The Media3 overlay/soundtrack pass of [MediaOverlayCompositor.compositeVideoFile]. */
internal fun interface VideoOverlayTransform {
    suspend fun run(
        context: Context,
        inputVideoFile: File,
        outputVideoFile: File,
        combinedOverlay: Bitmap?,
        soundtrack: VideoSoundtrack?,
        musicGains: FloatArray?,
        durationMs: Long,
        outputSize: VideoOutputSize?,
    ): Result<File>
}

/**
 * Starts an export and waits for its listener to complete [result].
 *
 * Media3 `Transformer.cancel()` is synchronous and terminal: it never calls `onCompleted` or
 * `onError`. On coroutine cancellation, cancel the export and rethrow straight away instead of
 * awaiting a callback that will never come, so callers' cleanup (`finally`) always runs.
 */
internal suspend fun <T> awaitCancellableExport(
    result: CompletableDeferred<T>,
    start: () -> Unit,
    cancel: () -> Unit,
): T {
    start()
    try {
        return result.await()
    } catch (cancelled: CancellationException) {
        if (!result.isCompleted) {
            withContext(NonCancellable) { runCatching(cancel) }
        }
        throw cancelled
    }
}

/**
 * Decides whether a finished soundtrack export really carries the requested song. The song's
 * processor must have seen at least half of the requested range
 * (`startMs ..< startMs + movieDurationMs`, cut at the song's end), not just any frame.
 */
internal fun soundtrackExportFailure(
    soundtrack: VideoSoundtrack?,
    movieDurationMs: Long,
    audioMimeType: String?,
    processedSoundtrackMs: Long,
): Throwable? {
    if (soundtrack == null) return null
    if (audioMimeType == null) return IllegalStateException("Missing exported audio")
    if (processedSoundtrackMs <= 0L) return IllegalStateException("Requested soundtrack was not processed")
    val requestedMs = soundtrack.requestedRangeMs(movieDurationMs)
    if (processedSoundtrackMs * 2 < requestedMs) {
        return IllegalStateException(
            "Only $processedSoundtrackMs of $requestedMs ms of the requested soundtrack reached the mix",
        )
    }
    return null
}

internal fun validateMovieExportPaths(inputVideoFile: File, outputVideoFile: File) {
    require(inputVideoFile.canonicalFile != outputVideoFile.canonicalFile) {
        "Movie export input and output must be different files."
    }
}

/** Bounds Media3 Transformer video export bitrate so 10-second clips stay well below the 64 MiB transport cap (F061). */
internal const val MAX_VIDEO_EXPORT_BITRATE_BPS: Int = 8_000_000
