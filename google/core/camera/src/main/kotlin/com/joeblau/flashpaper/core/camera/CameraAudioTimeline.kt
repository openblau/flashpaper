package com.joeblau.flashpaper.core.camera

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import java.io.File
import java.nio.ByteBuffer

/** CameraX recording stats end at the last video packet, even when audio continued during a flip. */
internal fun movieDurationMs(file: File): Long = MediaMetadataRetriever().use { reader ->
    file.inputStream().use { reader.setDataSource(it.fd) }
    requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
}

/**
 * Some players loop only the overlap between tracks. If release happened during a lens
 * change, extend the last picture to cover the microphone, preserving every encoded packet.
 * Run after any Media3 effects, since transcoding can also shorten the last picture.
 */
internal fun holdPictureThroughAudio(movie: File, destination: File): File {
    val source = MediaExtractor()
    try {
        movie.inputStream().use { source.setDataSource(it.fd) }
        val formats = List(source.trackCount) { source.getTrackFormat(it) }
        fun track(kind: String) = formats.indexOfFirst { it.getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true }
        val video = track("video/")
        val audio = track("audio/")
        if (video < 0 || audio < 0) return movie
        val videoFormat = formats[video]
        val audioFormat = formats[audio]
        if (!videoFormat.containsKey(MediaFormat.KEY_DURATION) || !audioFormat.containsKey(MediaFormat.KEY_DURATION)) return movie
        val endUs = audioFormat.getLong(MediaFormat.KEY_DURATION)
        // Ignore normal frame rounding and AAC padding.
        if (endUs - videoFormat.getLong(MediaFormat.KEY_DURATION) < 50_000L) return movie

        val embeddedMetadata = FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(movie)
        destination.parentFile?.mkdirs()
        val output = if (movie == destination) File.createTempFile("held-", ".mp4", movie.parentFile) else destination
        try {
            val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
                }
                val picture = muxer.addTrack(videoFormat)
                val sound = muxer.addTrack(audioFormat)
                source.selectTrack(video)
                source.selectTrack(audio)
                muxer.start()
                val info = MediaCodec.BufferInfo()
                var buffer = ByteBuffer.allocateDirect(64 * 1024)
                while (source.sampleTrackIndex >= 0) {
                    val size = source.sampleSize.toInt()
                    if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect(size)
                    buffer.clear()
                    check(source.readSampleData(buffer, 0) == size)
                    val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, source.sampleTime, flags)
                    muxer.writeSampleData(if (source.sampleTrackIndex == video) picture else sound, buffer, info)
                    source.advance()
                }
                info.set(0, 0, endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                muxer.writeSampleData(picture, buffer, info)
                muxer.stop()
            } finally {
                muxer.release()
            }
            if (output != destination) check(output.renameTo(destination))
            if (embeddedMetadata != null) {
                FlashpaperMetadataCodec.writeVideoMetadata(destination, embeddedMetadata)
            }
            return destination
        } catch (error: Exception) {
            output.delete()
            throw error
        }
    } finally {
        source.release()
    }
}
