package com.joeblau.flashpaper.feature.saved

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Exports a saved Flashpaper photo or video into the device Photos / Gallery via MediaStore.
 */
interface SavedTapMediaExporter {
    suspend fun exportToPhotos(file: File): Result<Unit>

    /**
     * Exports [file] to Photos and invokes [onSourceCaptured] as soon as the source file's bytes
     * or hard-link/copy snapshot have been secured, so concurrent removal can safely unlink [file]
     * without racing the in-flight MediaStore write (F201).
     */
    suspend fun exportToPhotos(
        file: File,
        onSourceCaptured: () -> Unit,
    ): Result<Unit> = try {
        exportToPhotos(file)
    } finally {
        onSourceCaptured()
    }
}

internal object SavedTapExportSnapshots {
    fun create(source: File, tempDirectory: File): File {
        if (!source.exists() || !source.isFile) {
            throw IOException("Saved tap file no longer exists.")
        }
        if (!tempDirectory.exists() && !tempDirectory.mkdirs() && !tempDirectory.isDirectory) {
            throw IOException("Unable to create export snapshot directory.")
        }
        val extension = source.extension.takeIf { it.isNotBlank() } ?: "media"
        val target = File(tempDirectory, "${UUID.randomUUID()}.$extension")
        return try {
            try {
                Files.createLink(target.toPath(), source.toPath())
            } catch (_: Throwable) {
                Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }
}

/**
 * Android API 29+ scoped-storage MediaStore exporter mirroring Apple's
 * `PlaybackViewController.saveToPhotos()` behavior:
 * - Photos are stripped of legacy music and device metadata via
 *   [FlashpaperMetadataCodec.stripPhotoMetadataForExport] before publishing.
 * - Videos are streamed from a temporary hard-link or copied snapshot to `Movies/Flashpaper`
 *   without buffering into memory, so concurrent saved-tap removal cannot interrupt the export.
 * - Both use `IS_PENDING = 1` -> atomic write -> `IS_PENDING = 0` and clean up incomplete
 *   MediaStore rows on failure.
 */
class AndroidMediaStoreExporter(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SavedTapMediaExporter {

    override suspend fun exportToPhotos(file: File): Result<Unit> =
        exportToPhotos(file, onSourceCaptured = {})

    override suspend fun exportToPhotos(
        file: File,
        onSourceCaptured: () -> Unit,
    ): Result<Unit> = withContext(ioDispatcher) {
        val capturedNotified = AtomicBoolean(false)
        fun notifyCapturedOnce() {
            if (capturedNotified.compareAndSet(false, true)) {
                onSourceCaptured()
            }
        }
        try {
            if (!file.exists() || !file.isFile) {
                throw IOException("Saved tap file no longer exists.")
            }
            if (SavedTapMedia.isVideo(file)) {
                exportVideo(file, ::notifyCapturedOnce)
            } else {
                exportPhoto(file, ::notifyCapturedOnce)
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        } finally {
            notifyCapturedOnce()
        }
    }

    private fun exportPhoto(file: File, onSourceCaptured: () -> Unit) {
        val rawBytes = file.readBytes()
        onSourceCaptured()
        val cleanedBytes = FlashpaperMetadataCodec.stripPhotoMetadataForExport(rawBytes)
        val mimeType = SavedTapMedia.mimeType(file)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create Photos entry for ${file.name}")

        publishAtomically(uri) {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(cleanedBytes)
                out.flush()
            } ?: throw IOException("Unable to open output stream for $uri")
        }
    }

    private fun exportVideo(file: File, onSourceCaptured: () -> Unit) {
        val snapshot = SavedTapExportSnapshots.create(
            source = file,
            tempDirectory = File(context.cacheDir, "export_snapshots"),
        )
        onSourceCaptured()
        try {
            val mimeType = SavedTapMedia.mimeType(file)
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$ALBUM_NAME")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Unable to create MediaStore video entry for ${file.name}")

            publishAtomically(uri) {
                snapshot.inputStream().use { input ->
                    resolver.openOutputStream(uri)?.use { output ->
                        input.copyTo(output, bufferSize = STREAM_BUFFER_BYTES)
                        output.flush()
                    } ?: throw IOException("Unable to open output stream for $uri")
                }
            }
        } finally {
            snapshot.delete()
        }
    }

    private fun publishAtomically(uri: Uri, writeBlock: () -> Unit) {
        val resolver = context.contentResolver
        try {
            writeBlock()
            val finalized = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updatedRows = resolver.update(uri, finalized, null, null)
            if (updatedRows != 1) {
                throw IOException("MediaStore did not confirm publication.")
            }
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    companion object {
        const val ALBUM_NAME: String = "Flashpaper"
        private const val STREAM_BUFFER_BYTES: Int = 64 * 1024
    }
}
