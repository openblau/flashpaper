package com.joeblau.flashpaper.core.model

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.util.Locale
import kotlin.math.min

/**
 * Allowlist-enforced URL validation for remote profile and group avatar URLs read from Firestore.
 * Prevents arbitrary remote tracking beacons, SSRF/redirect probes, and injected local URIs
 * (`file://`, `content://`, `data:`) from being fetched automatically by Coil.
 */
object AvatarUrlSecurity {
    private val GOOGLE_AVATAR_HOST = Regex("""^lh[0-9]+\.googleusercontent\.com$""")
    private const val FIREBASE_STORAGE_HOST = "firebasestorage.googleapis.com"
    private const val INLINE_JPEG_DATA_PREFIX = "data:image/jpeg;base64,"
    private const val MAX_AVATAR_URL_LENGTH = 2048

    fun isTrustedRemoteAvatarUrl(raw: String?): Boolean = sanitizeRemoteAvatarUrl(raw) != null

    /**
     * Returns the trimmed URL iff it is an HTTPS URL on a trusted avatar host
     * (`lh<N>.googleusercontent.com` or `firebasestorage.googleapis.com`) with no userinfo,
     * standard port, and a non-empty path; otherwise returns `null`.
     */
    fun sanitizeRemoteAvatarUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_AVATAR_URL_LENGTH }
            ?: return null
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val trustedHost = host == FIREBASE_STORAGE_HOST || GOOGLE_AVATAR_HOST.matches(host)
        if (!trustedHost) return null
        val path = uri.rawPath ?: return null
        if (!path.startsWith("/") || path.length <= 1) return null
        return trimmed
    }

    /**
     * Allows either a trusted remote HTTPS avatar URL or an inline base64 JPEG data URI
     * produced locally by encrypted cross-platform phone rosters. Rejects `http://`,
     * arbitrary remote hosts, `file://`, and `content://`.
     */
    fun sanitizeRemoteOrInlineAvatarUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith(INLINE_JPEG_DATA_PREFIX)) return trimmed
        return sanitizeRemoteAvatarUrl(trimmed)
    }

    /**
     * Allows a trusted remote HTTPS avatar URL or a local file path/URI owned by the app
     * (accepting both `file:/...` produced by `File.toURI().toString()` and `file:///...`,
     * never untrusted `content://` or arbitrary remote hosts).
     */
    fun sanitizeDisplayAvatarModel(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("/") || trimmed.startsWith("file:/")) return trimmed
        return sanitizeRemoteOrInlineAvatarUrl(trimmed)
    }
}

/**
 * Image cache key (memory and disk) for a profile avatar.
 *
 * Local avatars are persisted under revisioned filenames and include [FlashUser.updatedAtEpochMs]
 * in the cache key so every surface showing the user's own avatar invalidates cleanly on update.
 */
fun profileAvatarCacheKey(user: FlashUser): String =
    "${user.uid}:${user.updatedAtEpochMs}:${user.localAvatarPath.orEmpty()}:${user.avatarUrl.orEmpty()}"

/**
 * Image cache key (memory and disk) for a group icon.
 *
 * Local group icons are written in place at `<groupId>.png`, so every image loader surface
 * (`GroupAvatarTile`, `GroupIconTile`, `GroupEditorScreen`, `CameraGroupPagerGrid`) keys Coil
 * memory and disk caches by `groupId`, `updatedAtEpochMs`, and `iconUrl` so replacing a group's
 * custom photo locally or syncing one from Google Drive always invalidates stale pixels.
 */
fun groupIconCacheKey(group: FlashGroup): String =
    groupIconCacheKey(
        groupId = group.id,
        updatedAtEpochMs = group.updatedAtEpochMs,
        iconUrl = group.iconUrl,
    )

fun groupIconCacheKey(
    groupId: String?,
    updatedAtEpochMs: Long,
    iconUrl: String?,
): String = "${groupId.orEmpty()}:$updatedAtEpochMs:${iconUrl.orEmpty()}"

/**
 * Result of encoding a custom group photo within [Constants.GROUP_ICON_MAX_BYTES].
 */
class EncodedGroupIconPhoto(
    val bytes: ByteArray,
    val previewBitmap: Bitmap,
)

/**
 * Size-bounded custom group photo encoder enforcing [Constants.GROUP_ICON_MAX_BYTES] (512 KB)
 * at selection time so `GroupEditorScreen` never previews a photo that `CloudGroupRepository`
 * would later reject on save.
 *
 * Strategy:
 * 1. Normalizes EXIF orientation and center-crops to a square.
 * 2. Tries lossless PNG across descending dimensions (`512 -> 384 -> 256 -> 192`).
 * 3. Falls back to high-quality opaque JPEG (`92 -> 85 -> 75 -> 60`) across the same dimensions
 *    if PNG still exceeds [maxBytes].
 * 4. Returns `null` if encoding cannot meet [maxBytes].
 */
object GroupIconEncoder {
    const val MAX_DIMENSION_PX: Int = Constants.GROUP_ICON_MAX_DIMENSION_PX // 512
    const val MAX_BYTES: Int = Constants.GROUP_ICON_MAX_BYTES // 524,288
    val PNG_DIMENSION_STEPS: List<Int> = listOf(512, 384, 256, 192)
    val JPEG_FALLBACK_QUALITY_STEPS: List<Int> = listOf(92, 85, 75, 60)

    internal fun candidateDimensions(targetSizePx: Int = MAX_DIMENSION_PX): List<Int> = buildList {
        val clampedTarget = targetSizePx.coerceAtLeast(1)
        add(clampedTarget)
        for (dim in PNG_DIMENSION_STEPS) {
            if (dim < clampedTarget) add(dim)
        }
    }

    /**
     * Pure budget solver tested directly on the JVM: tries PNG across [candidateDimensions] first,
     * then falls back to JPEG qualities across [candidateDimensions], guaranteeing `bytes.size <= maxBytes`.
     */
    fun selectWithinBudget(
        targetSizePx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
        encodePng: (dimensionPx: Int) -> ByteArray?,
        encodeJpeg: (dimensionPx: Int, quality: Int) -> ByteArray?,
    ): ByteArray? {
        if (targetSizePx <= 0 || maxBytes <= 0) return null
        val dimensions = candidateDimensions(targetSizePx)
        for (dim in dimensions) {
            val png = encodePng(dim)
            if (png != null && png.isNotEmpty() && png.size <= maxBytes) {
                return png
            }
        }
        for (dim in dimensions) {
            for (quality in JPEG_FALLBACK_QUALITY_STEPS) {
                val jpeg = encodeJpeg(dim, quality)
                if (jpeg != null && jpeg.isNotEmpty() && jpeg.size <= maxBytes) {
                    return jpeg
                }
            }
        }
        return null
    }

    /**
     * Decodes a picked photo stream with EXIF orientation normalization, center-crops to a square,
     * and encodes within [maxBytes] (512 KB). Returns the encoded bytes and a preview [Bitmap]
     * (caller owns the bitmap), or `null` if unreadable or unable to fit within [maxBytes].
     */
    fun decodeAndEncode(
        openStream: () -> InputStream?,
        targetSizePx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
        postProcessPng: (ByteArray) -> ByteArray = { it },
    ): EncodedGroupIconPhoto? {
        if (targetSizePx <= 0 || maxBytes <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasBounds = runCatching {
            openStream()?.use { stream -> BitmapFactory.decodeStream(stream, null, bounds) }
            bounds.outWidth > 0 && bounds.outHeight > 0
        }.getOrDefault(false)
        if (!hasBounds) return null

        val orientation = runCatching {
            openStream()?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val sampleSize = ProfileAvatarProcessor.computeInSampleSize(
            sourceWidth = bounds.outWidth,
            sourceHeight = bounds.outHeight,
            targetSize = targetSizePx,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            openStream()?.use { stream -> BitmapFactory.decodeStream(stream, null, decodeOpts) }
        }.getOrNull() ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }

        val upright = ProfileAvatarProcessor.applyExifOrientation(decoded, orientation)
        if (upright !== decoded) decoded.recycle()

        val squareSide = min(upright.width, upright.height)
        val startX = (upright.width - squareSide) / 2
        val startY = (upright.height - squareSide) / 2
        val cropped = Bitmap.createBitmap(upright, startX, startY, squareSide, squareSide)
        if (cropped !== upright) upright.recycle()

        var winningBitmap: Bitmap? = null
        val scaledCache = LinkedHashMap<Int, Bitmap>()
        val out = ByteArrayOutputStream()
        try {
            fun scaledFor(dimensionPx: Int): Bitmap = scaledCache.getOrPut(dimensionPx) {
                if (cropped.width == dimensionPx && cropped.height == dimensionPx) {
                    cropped.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    Bitmap.createScaledBitmap(cropped, dimensionPx, dimensionPx, true)
                }
            }

            val encoded = selectWithinBudget(
                targetSizePx = targetSizePx,
                maxBytes = maxBytes,
                encodePng = { dim ->
                    val candidate = scaledFor(dim)
                    out.reset()
                    if (candidate.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        val processed = postProcessPng(out.toByteArray())
                        if (processed.isNotEmpty() && processed.size <= maxBytes) {
                            winningBitmap = candidate
                        }
                        processed
                    } else {
                        null
                    }
                },
                encodeJpeg = { dim, quality ->
                    val candidate = scaledFor(dim)
                    val opaque = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(opaque)
                        canvas.drawColor(AndroidColor.BLACK)
                        canvas.drawBitmap(candidate, 0f, 0f, null)
                        out.reset()
                        if (opaque.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                            val jpeg = out.toByteArray()
                            if (jpeg.isNotEmpty() && jpeg.size <= maxBytes) {
                                winningBitmap = candidate
                            }
                            jpeg
                        } else {
                            null
                        }
                    } finally {
                        opaque.recycle()
                    }
                },
            ) ?: return null

            val preview = winningBitmap ?: return null
            return EncodedGroupIconPhoto(bytes = encoded, previewBitmap = preview)
        } finally {
            for (bmp in scaledCache.values) {
                if (bmp !== winningBitmap && bmp !== cropped && !bmp.isRecycled) {
                    bmp.recycle()
                }
            }
            if (cropped !== winningBitmap && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    fun decodeAndEncode(
        contentResolver: ContentResolver,
        uri: Uri,
        targetSizePx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
        postProcessPng: (ByteArray) -> ByteArray = { it },
    ): EncodedGroupIconPhoto? = decodeAndEncode(
        openStream = { contentResolver.openInputStream(uri) },
        targetSizePx = targetSizePx,
        maxBytes = maxBytes,
        postProcessPng = postProcessPng,
    )
}

/**
 * Center-square crop coordinates for 1:1 avatar framing across profile, map pins, and media artwork.
 */
data class SquareCropRect(
    val srcLeft: Int,
    val srcTop: Int,
    val srcSize: Int,
    val outputSize: Int,
)

/**
 * Single canonical profile-avatar processor shared by `:feature:auth` (Photo Picker / Contact Card)
 * and `:core:cloud` (`CloudUserRepository.updateProfile` / `AvatarImageProcessor`):
 * - Applies EXIF orientation transforms before center-cropping so portrait camera photos stay upright.
 * - Preserves `< 256px` inputs without upscaling (`outputSide = min(cropSide, maxDimensionPx)`).
 * - Enforces the unified `32_000`-byte EXIF-safe JPEG limit using identical quality steps and
 *   downscale fallbacks across UI preview and cloud upload.
 * - Skips redundant lossy re-encoding when the input is already a valid upright EXIF-free square
 *   JPEG within `<= 256x256` and `<= 32_000` bytes.
 */
object ProfileAvatarProcessor {
    const val MAX_DIMENSION_PX: Int = Constants.AVATAR_MAX_DIMENSION_PX // 256
    const val MAX_BYTES: Int = Constants.AVATAR_EXIF_SAFE_MAX_BYTES // 32,000
    const val MIN_FALLBACK_DIMENSION_PX: Int = 64

    val QUALITY_STEPS: List<Int> = listOf(82, 65, 45, 25, 15, 10)
    val FALLBACK_DIMENSIONS: List<Int> = listOf(256, 192, 128, 96, 64)

    /**
     * Computes a center-square crop rectangle scaled to at most [targetSize] pixels per edge
     * without upscaling smaller inputs. Returns `null` for non-positive dimensions.
     */
    fun computeCenterSquareCrop(
        sourceWidth: Int,
        sourceHeight: Int,
        targetSize: Int = MAX_DIMENSION_PX,
    ): SquareCropRect? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetSize <= 0) return null
        val cropSide = min(sourceWidth, sourceHeight)
        val srcLeft = (sourceWidth - cropSide) / 2
        val srcTop = (sourceHeight - cropSide) / 2
        val outputSide = min(cropSide, targetSize)
        return SquareCropRect(
            srcLeft = srcLeft,
            srcTop = srcTop,
            srcSize = cropSide,
            outputSize = outputSide,
        )
    }

    /**
     * Power-of-two `BitmapFactory.Options.inSampleSize` preventing OOM when decoding large gallery photos.
     */
    fun computeInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        targetSize: Int = MAX_DIMENSION_PX,
    ): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetSize <= 0) return 1
        var inSampleSize = 1
        val minEdge = min(sourceWidth, sourceHeight)
        while ((minEdge / (inSampleSize * 2)) >= targetSize) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    /**
     * Pure iterative quality selector enforcing strict `bytes.size <= maxBytes`.
     */
    fun selectEncodedBytesWithinBudget(
        maxBytes: Int = MAX_BYTES,
        qualitySteps: List<Int> = QUALITY_STEPS,
        encoder: (quality: Int) -> ByteArray?,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        for (quality in qualitySteps) {
            val clampedQuality = quality.coerceIn(1, 100)
            val bytes = encoder(clampedQuality) ?: continue
            if (bytes.isNotEmpty() && bytes.size <= maxBytes) {
                return bytes
            }
        }
        return null
    }

    private fun buildCandidateDimensions(
        initialDimension: Int,
        minDimension: Int,
    ): List<Int> = buildList {
        add(initialDimension)
        for (dim in FALLBACK_DIMENSIONS) {
            if (dim < initialDimension && dim >= minDimension) {
                add(dim)
            }
        }
        if (minDimension in 1 until initialDimension && !contains(minDimension)) {
            add(minDimension)
        }
    }

    /**
     * Pure quality + downscale budget solver: tries [qualitySteps] at [initialDimension] first,
     * then steps down square dimensions down to [minDimension] if an ultra-high-entropy image
     * still exceeds [maxBytes]. Guarantees returned bytes are strictly `<= maxBytes`.
     */
    fun selectWithDownscaleFallback(
        initialDimension: Int = MAX_DIMENSION_PX,
        minDimension: Int = MIN_FALLBACK_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
        qualitySteps: List<Int> = QUALITY_STEPS,
        encoder: (dimensionPx: Int, quality: Int) -> ByteArray?,
    ): ByteArray? {
        if (initialDimension <= 0 || maxBytes <= 0) return null
        val candidateDimensions = buildCandidateDimensions(initialDimension, minDimension)
        for (dimension in candidateDimensions) {
            val encoded = selectEncodedBytesWithinBudget(
                maxBytes = maxBytes,
                qualitySteps = qualitySteps,
            ) { quality ->
                encoder(dimension, quality)
            }
            if (encoded != null) return encoded
        }
        return null
    }

    /**
     * Returns `true` when [bytes] starts with a JPEG SOI marker (`0xFF 0xD8`) and contains no
     * APP1 (`0xFFE1`) EXIF/XMP metadata segment before SOS (`0xFFDA`).
     */
    internal fun isCleanExifFreeJpeg(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        if ((bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) return false
        var pos = 2
        while (pos + 1 < bytes.size) {
            if ((bytes[pos].toInt() and 0xFF) != 0xFF) return false
            while (pos < bytes.size && (bytes[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= bytes.size) return false
            val marker = bytes[pos].toInt() and 0xFF
            pos++
            when {
                marker == 0xD9 || marker == 0xDA -> return true // EOI or Start Of Scan
                marker == 0x01 || marker in 0xD0..0xD7 -> continue // standalone markers
                marker == 0xE1 -> return false // APP1 (EXIF/XMP) present; must re-encode upright & strip
            }
            if (pos + 1 >= bytes.size) return false
            val segmentLength = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            if (segmentLength < 2 || pos + segmentLength > bytes.size) return false
            pos += segmentLength
        }
        return true
    }

    /**
     * Applies EXIF orientation transform to [bitmap], returning either [bitmap] unchanged when
     * already upright or a newly transformed bitmap (caller is responsible for recycling).
     */
    fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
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
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun readExifOrientation(openStream: () -> InputStream?): Int = runCatching {
        openStream()?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    /**
     * Scales and center-crops an already-upright [bitmap] to at most [maxDimensionPx] (256px)
     * without upscaling smaller bitmaps, and iteratively compresses JPEG bytes to strictly
     * `<= maxBytes` (`32_000` bytes). Does not recycle the caller's [bitmap].
     */
    fun compressBitmap(
        bitmap: Bitmap,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        val initialCrop = computeCenterSquareCrop(
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            targetSize = maxDimensionPx,
        ) ?: return null

        val srcRect = Rect(
            initialCrop.srcLeft,
            initialCrop.srcTop,
            initialCrop.srcLeft + initialCrop.srcSize,
            initialCrop.srcTop + initialCrop.srcSize,
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val candidateDimensions = buildCandidateDimensions(
            initialDimension = initialCrop.outputSize,
            minDimension = min(MIN_FALLBACK_DIMENSION_PX, initialCrop.outputSize),
        )
        val out = ByteArrayOutputStream()

        for (dimensionPx in candidateDimensions) {
            val square = Bitmap.createBitmap(dimensionPx, dimensionPx, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(square)
                // Opaque backdrop matching iOS format.opaque = true so transparent PNGs encode cleanly to JPEG.
                canvas.drawColor(AndroidColor.BLACK)
                val dstRect = Rect(0, 0, dimensionPx, dimensionPx)
                canvas.drawBitmap(bitmap, srcRect, dstRect, paint)
                val encoded = selectEncodedBytesWithinBudget(
                    maxBytes = maxBytes,
                    qualitySteps = QUALITY_STEPS,
                ) { quality ->
                    out.reset()
                    val ok = square.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (ok) out.toByteArray() else null
                }
                if (encoded != null) return encoded
            } finally {
                square.recycle()
            }
        }
        return null
    }

    /**
     * Decodes raw image bytes with EXIF orientation normalization, center-crops without upscaling,
     * and compresses to a `<= maxBytes` (`32_000`) JPEG. If [rawImageBytes] is already a valid
     * upright EXIF-free square JPEG within `[1..maxDimensionPx]` and `<= maxBytes`, returns a copy
     * directly without double lossy re-encoding.
     */
    fun compressProfileAvatar(
        rawImageBytes: ByteArray,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? {
        if (rawImageBytes.isEmpty() || maxDimensionPx <= 0 || maxBytes <= 0) return null

        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasBounds = runCatching {
            BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, boundsOptions)
            boundsOptions.outWidth > 0 && boundsOptions.outHeight > 0
        }.getOrDefault(false)
        if (!hasBounds) return null

        val orientation = readExifOrientation { ByteArrayInputStream(rawImageBytes) }
        val isUpright = orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED

        if (isUpright &&
            rawImageBytes.size <= maxBytes &&
            boundsOptions.outWidth == boundsOptions.outHeight &&
            boundsOptions.outWidth in 1..maxDimensionPx &&
            isCleanExifFreeJpeg(rawImageBytes)
        ) {
            // Confirm the JPEG payload actually decodes before passing it through without re-encoding.
            val verifyDecoded = runCatching {
                BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size)
            }.getOrNull() ?: return null
            val valid = verifyDecoded.width == boundsOptions.outWidth &&
                verifyDecoded.height == boundsOptions.outHeight &&
                verifyDecoded.width in 1..maxDimensionPx
            verifyDecoded.recycle()
            if (valid) return rawImageBytes.copyOf()
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(
                sourceWidth = boundsOptions.outWidth,
                sourceHeight = boundsOptions.outHeight,
                targetSize = maxDimensionPx,
            )
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, decodeOptions)
        }.getOrNull() ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }

        val upright = applyExifOrientation(decoded, orientation)
        return try {
            compressBitmap(
                bitmap = upright,
                maxDimensionPx = maxDimensionPx,
                maxBytes = maxBytes,
            )
        } finally {
            if (upright !== decoded) upright.recycle()
            decoded.recycle()
        }
    }

    /**
     * Safely decodes an image from a reopenable stream supplier (Photo Picker URI or Contact Card
     * photo stream) with EXIF orientation normalization and bounds-precheck subsampling, then
     * compresses to `<= maxBytes` (`32_000`) JPEG.
     */
    fun decodeAndCompress(
        openStream: () -> InputStream?,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? {
        if (maxDimensionPx <= 0 || maxBytes <= 0) return null
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasUsableBounds = runCatching {
            openStream()?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOptions)
            }
            boundsOptions.outWidth > 0 && boundsOptions.outHeight > 0
        }.getOrDefault(false)
        if (!hasUsableBounds) return null

        val orientation = readExifOrientation(openStream)
        val sampleSize = computeInSampleSize(
            sourceWidth = boundsOptions.outWidth,
            sourceHeight = boundsOptions.outHeight,
            targetSize = maxDimensionPx,
        )
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            openStream()?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        }.getOrNull() ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }

        val upright = applyExifOrientation(decoded, orientation)
        return try {
            compressBitmap(
                bitmap = upright,
                maxDimensionPx = maxDimensionPx,
                maxBytes = maxBytes,
            )
        } finally {
            if (upright !== decoded) upright.recycle()
            decoded.recycle()
        }
    }

    /**
     * Safely decodes an image [uri] using EXIF orientation normalization and bounds-precheck
     * subsampling and compresses it to `<= 32_000` bytes.
     */
    fun decodeAndCompress(
        contentResolver: ContentResolver,
        uri: Uri,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? = decodeAndCompress(
        openStream = { contentResolver.openInputStream(uri) },
        maxDimensionPx = maxDimensionPx,
        maxBytes = maxBytes,
    )
}
