package com.joeblau.flashpaper.feature.playback

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.CaptureMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Pure scoped-storage destination metadata for exporting photos and videos to Android `MediaStore`.
 */
data class MediaExportSpec(
    val relativePath: String,
    val mimeType: String,
    val displayName: String,
    val extension: String,
)

/**
 * Outcome of exporting a received or saved tap to the device Photos / Gallery (`MediaStore`).
 */
sealed interface ExportResult {
    data class Success(val uriString: String) : ExportResult

    data class PermissionDenied(
        val message: String = PERMISSION_DENIED_MESSAGE,
    ) : ExportResult

    data class Failure(
        val message: String,
        val cause: Throwable? = null,
    ) : ExportResult

    companion object {
        const val PERMISSION_DENIED_MESSAGE: String =
            "Allow Flashpaper to add photos and videos in Settings, then try again."
    }
}

/**
 * Clean abstraction over scoped-storage `MediaStore` export so [PlaybackViewModel] can be
 * thoroughly verified in pure JVM unit tests.
 */
interface PlaybackMediaExporter {
    suspend fun export(file: File, mediaType: CaptureMediaType): ExportResult
}

/**
 * Scoped-storage Android `MediaStore` exporter mirroring `PhotoLibraryAsset.swift` and
 * `PlaybackViewController.saveToPhotos`:
 * - Writes photos into `Pictures/Flashpaper` using `IS_PENDING = 1 -> 0` and ALWAYS runs
 *   [FlashpaperMetadataCodec.stripPhotoMetadataForExport] losslessly before saving (no pixel recompression).
 * - Writes videos into `Movies/Flashpaper` using `IS_PENDING = 1 -> 0` from a temporary hard-link
 *   snapshot (falling back to a temp copy across filesystems) so swiping away and deleting the
 *   ephemeral inbox file mid-export never truncates or aborts the save.
 * - Cleans up orphaned pending `MediaStore` rows if writing throws.
 */
class MediaStoreExporter(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : PlaybackMediaExporter {
    private val appContext: Context = context.applicationContext

    override suspend fun export(file: File, mediaType: CaptureMediaType): ExportResult =
        withContext(ioDispatcher) {
            if (!file.exists() || !file.isFile || file.length() <= 0L) {
                return@withContext ExportResult.Failure("Media file is no longer available.")
            }
            val spec = buildExportSpec(file = file, mediaType = mediaType, nowEpochMs = clockMs())
            try {
                when (mediaType) {
                    CaptureMediaType.PHOTO -> exportPhoto(file, spec)
                    CaptureMediaType.VIDEO -> exportVideo(file, spec)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (sec: SecurityException) {
                ExportResult.PermissionDenied()
            } catch (t: Throwable) {
                ExportResult.Failure(
                    message = t.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "Unable to save media to Photos.",
                    cause = t,
                )
            }
        }

    private fun exportPhoto(file: File, spec: MediaExportSpec): ExportResult {
        val rawBytes = file.readBytes()
        if (rawBytes.isEmpty()) {
            return ExportResult.Failure("Photo file was empty.")
        }
        val cleanedBytes = FlashpaperMetadataCodec.stripPhotoMetadataForExport(rawBytes)

        val resolver = appContext.contentResolver
        val collection: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val pendingValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, spec.displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, spec.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, spec.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(collection, pendingValues)
            ?: return ExportResult.Failure("MediaStore rejected photo insert.")

        return try {
            val stream = resolver.openOutputStream(itemUri)
                ?: throw IOException("Unable to open MediaStore output stream for photo.")
            stream.use { out ->
                out.write(cleanedBytes)
                out.flush()
            }
            val completeValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val publishedRows = resolver.update(itemUri, completeValues, null, null)
            if (!isPublicationConfirmed(publishedRows)) {
                throw IOException("MediaStore did not confirm photo publication.")
            }
            ExportResult.Success(itemUri.toString())
        } catch (cancelled: CancellationException) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw cancelled
        } catch (t: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            if (t is SecurityException) {
                ExportResult.PermissionDenied()
            } else {
                ExportResult.Failure(
                    message = t.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "Failed writing photo to MediaStore.",
                    cause = t,
                )
            }
        }
    }

    private fun exportVideo(file: File, spec: MediaExportSpec): ExportResult {
        // Keep the video intact if the user advances and deletes the ephemeral inbox tap mid-save.
        val tempSnapshot = createSafeTempSnapshot(file, spec.extension)
        try {
            val resolver = appContext.contentResolver
            val collection: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val pendingValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, spec.displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, spec.mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, spec.relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val itemUri = resolver.insert(collection, pendingValues)
                ?: return ExportResult.Failure("MediaStore rejected video insert.")

            return try {
                val outStream = resolver.openOutputStream(itemUri)
                    ?: throw IOException("Unable to open MediaStore output stream for video.")
                FileInputStream(tempSnapshot).use { input ->
                    outStream.use { output ->
                        val buffer = ByteArray(STREAM_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
                val completeValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                val publishedRows = resolver.update(itemUri, completeValues, null, null)
                if (!isPublicationConfirmed(publishedRows)) {
                    throw IOException("MediaStore did not confirm video publication.")
                }
                ExportResult.Success(itemUri.toString())
            } catch (cancelled: CancellationException) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw cancelled
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                if (t is SecurityException) {
                    ExportResult.PermissionDenied()
                } else {
                    ExportResult.Failure(
                        message = t.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Failed writing video to MediaStore.",
                        cause = t,
                    )
                }
            }
        } finally {
            runCatching { tempSnapshot.delete() }
        }
    }

    private fun createSafeTempSnapshot(source: File, extension: String): File {
        val tempDir = File(appContext.cacheDir, "export_snapshots").apply { mkdirs() }
        val target = File(tempDir, "${UUID.randomUUID()}.$extension")
        return materializeMovieExportSnapshot(source, target)
    }

    companion object {
        const val PHOTO_RELATIVE_PATH: String = "Pictures/Flashpaper"
        const val VIDEO_RELATIVE_PATH: String = "Movies/Flashpaper"
        private const val STREAM_BUFFER_BYTES: Int = 64 * 1024

        internal fun isPublicationConfirmed(updatedRows: Int): Boolean = updatedRows == 1

        /**
         * Pure scoped-storage spec builder used by [MediaStoreExporter] and JVM unit tests.
         * Guarantees photos land in `Pictures/Flashpaper` and videos in `Movies/Flashpaper`.
         */
        fun buildExportSpec(
            file: File,
            mediaType: CaptureMediaType,
            nowEpochMs: Long = System.currentTimeMillis(),
        ): MediaExportSpec {
            val rawExt = file.extension.lowercase(Locale.US)
            val timestamp = formatExportTimestamp(nowEpochMs)
            return when (mediaType) {
                CaptureMediaType.PHOTO -> {
                    val (ext, mime) = when (rawExt) {
                        "heic", "heif" -> "heic" to "image/heic"
                        "png" -> "png" to "image/png"
                        "webp" -> "webp" to "image/webp"
                        else -> "jpg" to "image/jpeg"
                    }
                    MediaExportSpec(
                        relativePath = PHOTO_RELATIVE_PATH,
                        mimeType = mime,
                        displayName = "Flashpaper_$timestamp.$ext",
                        extension = ext,
                    )
                }
                CaptureMediaType.VIDEO -> {
                    val (ext, mime) = detectVideoContainerFormat(file) ?: when (rawExt) {
                        "mov" -> "mov" to "video/quicktime"
                        else -> "mp4" to "video/mp4"
                    }
                    MediaExportSpec(
                        relativePath = VIDEO_RELATIVE_PATH,
                        mimeType = mime,
                        displayName = "Flashpaper_$timestamp.$ext",
                        extension = ext,
                    )
                }
            }
        }

        /**
         * Sniffs the ISO BMFF `ftyp` major brand from the first 12 bytes of [file] so exported
         * videos receive the container extension and MIME type matching their actual payload
         * (QuickTime `qt  ` vs ISO MP4), rather than trusting the filename suffix alone.
         */
        internal fun detectVideoContainerFormat(file: File): Pair<String, String>? {
            if (!file.isFile || file.length() < 12L) return null
            val header = ByteArray(12)
            val bytesRead = runCatching {
                FileInputStream(file).use { input ->
                    var offset = 0
                    while (offset < header.size) {
                        val read = input.read(header, offset, header.size - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    offset
                }
            }.getOrDefault(0)
            if (bytesRead < 12) return null
            val boxType = String(header, 4, 4, Charsets.US_ASCII)
            if (boxType != "ftyp") return null
            return when (String(header, 8, 4, Charsets.US_ASCII)) {
                "qt  " -> "mov" to "video/quicktime"
                "mp41", "mp42", "isom", "iso2", "M4V ", "avc1", "mp71", "MSNV", "3gp4", "3gp5", "3gp6" ->
                    "mp4" to "video/mp4"
                else -> null
            }
        }

        private fun formatExportTimestamp(epochMs: Long): String {
            val formatter = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return formatter.format(Date(epochMs))
        }
    }
}

internal fun materializeMovieExportSnapshot(
    source: File,
    target: File,
    link: (File, File) -> Unit = { src, dst -> Files.createLink(dst.toPath(), src.toPath()).let { } },
    copy: (File, File) -> Unit = { src, dst -> src.copyTo(dst, overwrite = true).let { } },
): File {
    try {
        try {
            link(source, target)
        } catch (_: Throwable) {
            copy(source, target)
        }
        return target
    } catch (error: Throwable) {
        runCatching { target.delete() }
        throw error
    }
}
