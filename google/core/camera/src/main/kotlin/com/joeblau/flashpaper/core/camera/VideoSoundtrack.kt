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
        fun open(context: Context, uri: Uri): VideoSoundtrack {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return MediaMetadataRetriever().use { reader ->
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
    }

    @OptIn(UnstableApi::class)
    internal fun mixWith(
        camera: EditedMediaItem,
        movieDurationMs: Long,
        gains: FloatArray,
        onFramesProcessed: (Long) -> Unit = {},
    ): Composition {
        require(movieDurationMs > 0)
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(minOf(durationMs, startMs + movieDurationMs))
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
