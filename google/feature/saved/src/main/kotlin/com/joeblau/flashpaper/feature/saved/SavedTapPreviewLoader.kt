package com.joeblau.flashpaper.feature.saved

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.util.LruCache
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracted thumbnail & card overlay metadata for a single saved tap grid tile,
 * matching `SavedTapCell.preview(url:movie:)` in Apple's `SavedTapCell.swift`.
 */
data class SavedTapPreview(
    val thumbnail: Bitmap? = null,
    val senderName: String? = null,
    val durationLabel: String? = null,
)

/**
 * Abstraction for loading saved-tap thumbnails and playback metadata off the main thread.
 */
interface SavedTapPreviewLoader {
    fun getCachedCardPreview(file: File): SavedTapPreview? = null
    fun getCachedFullPhoto(file: File): Bitmap? = null
    suspend fun loadCardPreview(file: File): SavedTapPreview
    suspend fun loadPlaybackMetadata(file: File): PlaybackMetadata
    suspend fun loadFullPhoto(file: File): Bitmap?
}

/**
 * Production Android preview & metadata loader backed by [MediaMetadataRetriever] (videos),
 * [ImageDecoder] / downsampled [BitmapFactory] (photos), and [FlashpaperMetadataCodec].
 *
 * Caches decoded `512x640` grid thumbnails (16MB) and full-screen photos (24MB) in bounded
 * in-memory [LruCache]s keyed by path with file fingerprint validation off the main thread so
 * recycled cards and pager transitions render synchronously without flashing placeholders.
 */
class AndroidSavedTapPreviewLoader(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    maxCacheBytes: Int = DEFAULT_CACHE_BYTES,
    maxFullPhotoCacheBytes: Int = DEFAULT_FULL_PHOTO_CACHE_BYTES,
) : SavedTapPreviewLoader {

    private data class CachedPreview(
        val fingerprint: String,
        val preview: SavedTapPreview,
    )

    private data class CachedBitmap(
        val fingerprint: String,
        val bitmap: Bitmap,
    )

    private val previewCache = object : LruCache<String, CachedPreview>(maxCacheBytes.coerceAtLeast(1024 * 1024)) {
        override fun sizeOf(key: String, value: CachedPreview): Int {
            val bitmapBytes = value.preview.thumbnail?.allocationByteCount ?: 0
            return maxOf(1024, bitmapBytes)
        }
    }

    private val fullPhotoCache = object : LruCache<String, CachedBitmap>(maxFullPhotoCacheBytes.coerceAtLeast(1024 * 1024)) {
        override fun sizeOf(key: String, value: CachedBitmap): Int {
            return maxOf(1024, value.bitmap.allocationByteCount)
        }
    }

    override fun getCachedCardPreview(file: File): SavedTapPreview? =
        previewCache.get(file.absolutePath)?.preview

    override fun getCachedFullPhoto(file: File): Bitmap? =
        fullPhotoCache.get(file.absolutePath)?.bitmap

    override suspend fun loadCardPreview(file: File): SavedTapPreview = withContext(ioDispatcher) {
        val path = file.absolutePath
        val fingerprint = fingerprintFor(file)
        previewCache.get(path)?.takeIf { it.fingerprint == fingerprint }?.preview?.let {
            return@withContext it
        }

        val preview = if (SavedTapMedia.isVideo(file)) {
            loadVideoPreview(file)
        } else {
            loadPhotoPreview(file)
        }
        previewCache.put(path, CachedPreview(fingerprint = fingerprint, preview = preview))
        preview
    }

    override suspend fun loadPlaybackMetadata(file: File): PlaybackMetadata = withContext(ioDispatcher) {
        if (SavedTapMedia.isVideo(file)) {
            FlashpaperMetadataCodec.readVideoMetadata(file)
        } else {
            FlashpaperMetadataCodec.readPhotoMetadata(file)
        }
    }

    override suspend fun loadFullPhoto(file: File): Bitmap? = withContext(ioDispatcher) {
        val path = file.absolutePath
        val fingerprint = fingerprintFor(file)
        fullPhotoCache.get(path)?.takeIf { it.fingerprint == fingerprint }?.bitmap?.let {
            return@withContext it
        }

        val bitmap = decodeDownsampledBitmap(file, FULL_PHOTO_MAX_DIMENSION, FULL_PHOTO_MAX_DIMENSION)
        if (bitmap != null) {
            fullPhotoCache.put(path, CachedBitmap(fingerprint = fingerprint, bitmap = bitmap))
        }
        bitmap
    }

    fun clearCache() {
        previewCache.evictAll()
        fullPhotoCache.evictAll()
    }

    private fun loadVideoPreview(file: File): SavedTapPreview {
        var bitmap: Bitmap? = null
        var durationLabel: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            bitmap = runCatching {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    THUMBNAIL_MAX_WIDTH,
                    THUMBNAIL_MAX_HEIGHT,
                )
            }.getOrNull() ?: runCatching {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull()

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
            if (durationMs != null && durationMs > 0L) {
                durationLabel = Formatters.formatVideoDuration(durationMs / 1000.0)
            }
        } catch (_: RuntimeException) {
            // Corrupted or unsupported media file; fall back to placeholder icon.
        } finally {
            runCatching { retriever.release() }
        }

        val author = sanitizeSenderName(
            runCatching { FlashpaperMetadataCodec.readVideoMetadata(file).senderName }.getOrNull(),
        )
        return SavedTapPreview(
            thumbnail = bitmap,
            senderName = author,
            durationLabel = durationLabel,
        )
    }

    private fun loadPhotoPreview(file: File): SavedTapPreview {
        val author = sanitizeSenderName(
            runCatching { FlashpaperMetadataCodec.readPhotoMetadata(file).senderName }.getOrNull(),
        )
        val bitmap = decodeDownsampledBitmap(file, THUMBNAIL_MAX_WIDTH, THUMBNAIL_MAX_HEIGHT)
        return SavedTapPreview(
            thumbnail = bitmap,
            senderName = author,
            durationLabel = null,
        )
    }

    private fun decodeDownsampledBitmap(file: File, maxWidth: Int, maxHeight: Int): Bitmap? {
        if (!file.exists() || !file.isFile) return null
        val decoded = runCatching {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val srcWidth = info.size.width
                val srcHeight = info.size.height
                if (srcWidth > 0 && srcHeight > 0) {
                    val scale = min(
                        1f,
                        min(maxWidth.toFloat() / srcWidth, maxHeight.toFloat() / srcHeight),
                    )
                    if (scale < 1f) {
                        decoder.setTargetSize(
                            (srcWidth * scale).roundToInt().coerceAtLeast(1),
                            (srcHeight * scale).roundToInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        }.getOrNull()

        if (decoded != null) return decoded

        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val sampleSize = computeInSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                reqWidth = maxWidth,
                reqHeight = maxHeight,
            )
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }

    private fun fingerprintFor(file: File): String =
        "${file.lastModified()}:${file.length()}"

    companion object {
        const val THUMBNAIL_MAX_WIDTH: Int = 512
        const val THUMBNAIL_MAX_HEIGHT: Int = 640
        const val FULL_PHOTO_MAX_DIMENSION: Int = 2048
        const val DEFAULT_CACHE_BYTES: Int = 16 * 1024 * 1024
        const val DEFAULT_FULL_PHOTO_CACHE_BYTES: Int = 24 * 1024 * 1024

        fun sanitizeSenderName(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed == "-") return null
            return trimmed
        }

        fun buildCardAccessibilityLabel(
            isVideo: Boolean,
            senderName: String?,
            durationLabel: String?,
        ): String {
            val kind = if (isVideo) "Video" else "Photo"
            return listOfNotNull(
                kind,
                sanitizeSenderName(senderName),
                durationLabel?.takeIf { it.isNotBlank() },
            ).joinToString(separator = ", ")
        }

        internal fun computeInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            reqWidth: Int,
            reqHeight: Int,
        ): Int {
            var sampleSize = 1
            if (srcWidth > reqWidth || srcHeight > reqHeight) {
                val halfWidth = srcWidth / 2
                val halfHeight = srcHeight / 2
                while ((halfWidth / sampleSize) >= reqWidth && (halfHeight / sampleSize) >= reqHeight) {
                    sampleSize *= 2
                }
            }
            return sampleSize.coerceAtLeast(1)
        }
    }
}
