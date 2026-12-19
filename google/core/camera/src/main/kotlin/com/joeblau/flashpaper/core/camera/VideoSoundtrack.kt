package com.joeblau.flashpaper.core.camera

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects

/** Local to the camera. The document URI and filename must never go into a message. */
data class VideoSoundtrack(
    val uri: Uri,
    val durationMs: Long,
    val startMs: Long = 0,
    val displayName: String? = null,
) {
    init {
        require(startMs >= 0 && startMs < durationMs)
    }

    companion object {
        /** Only a user-selected audio document, never a streaming provider's track URL. */
        fun open(context: Context, uri: Uri): VideoSoundtrack =
            open(context, uri, ContentResolverDocumentAccess(context.contentResolver))

        /**
         * Drops the persisted read grant of a soundtrack the user removed. Any transient grant
         * from the picker stays valid for a send that is still processing.
         */
        fun releaseAccess(context: Context, uri: Uri) {
            ContentResolverDocumentAccess(context.contentResolver).release(uri)
        }

        internal fun open(context: Context, uri: Uri, access: SoundtrackDocumentAccess): VideoSoundtrack {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            val alreadyPersisted = uri in access.persisted()
            // A FileProvider URI or a picker result without FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            // has no persistable grant; its transient grant still covers processing.
            val persisted = try {
                access.take(uri)
                true
            } catch (_: SecurityException) {
                false
            }
            val soundtrack = try {
                read(context, uri)
            } catch (error: Throwable) {
                if (persisted && !alreadyPersisted) access.release(uri)
                throw error
            }
            // Soundtracks are the only documents this app persists, so any other grant belongs
            // to a song that has been replaced. Release it so grants don't pile up.
            for (stale in access.persisted()) {
                if (stale != uri) access.release(stale)
            }
            return soundtrack
        }

        private fun read(context: Context, uri: Uri): VideoSoundtrack =
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(context, uri)
                require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
                require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes")
                val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                require(duration != null && duration in 1..Int.MAX_VALUE.toLong())
                val name = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
                        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                    }.getOrNull()
                VideoSoundtrack(uri, duration, displayName = name)
            }
    }

    /** Length of song mixed under a movie: from [startMs] for the movie's length, cut at the song's end. */
    internal fun requestedRangeMs(movieDurationMs: Long): Long =
        minOf(durationMs, startMs + movieDurationMs) - startMs

    @OptIn(UnstableApi::class)
    internal fun mixWith(
        camera: EditedMediaItem,
        movieDurationMs: Long,
        gains: FloatArray,
        onFramesProcessed: (frames: Long, sampleRate: Int) -> Unit = { _, _ -> },
    ): Composition {
        require(movieDurationMs > 0)
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(startMs + requestedRangeMs(movieDurationMs))
            .build()
        val source = MediaItem.Builder().setUri(uri).setClippingConfiguration(clip).build()
        val song = EditedMediaItem.Builder(source)
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(SoundtrackGain(gains, onFramesProcessed)), emptyList()))
            .build()
        return Composition.Builder(
            EditedMediaItemSequence.Builder(camera).build(),
            EditedMediaItemSequence.Builder(song).build(),
        ).build()
    }
}

/** Persistable read grants for picked soundtrack documents. */
internal interface SoundtrackDocumentAccess {
    fun persisted(): List<Uri>

    /** Throws [SecurityException] when [uri] carries no persistable grant. */
    fun take(uri: Uri)

    fun release(uri: Uri)
}

internal class ContentResolverDocumentAccess(private val resolver: ContentResolver) : SoundtrackDocumentAccess {
    override fun persisted(): List<Uri> =
        runCatching { resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri } }
            .getOrDefault(emptyList())

    override fun take(uri: Uri) {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    override fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Nothing was persisted for this URI.
        }
    }
}
