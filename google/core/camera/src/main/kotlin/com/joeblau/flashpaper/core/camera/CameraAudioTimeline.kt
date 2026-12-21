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

internal const val MIN_HOLD_EXTENSION_US: Long = 50_000L
private const val MAX_ESTIMATED_SAMPLE_DURATION_US: Long = 100_000L

/**
 * Tracks the two highest distinct presentation timestamps observed on a track so the true track
 * end timestamp is computed from sample PTS (including B-frame reordering and non-zero start
 * offsets / `elst` edits) rather than container `mdhd` `KEY_DURATION`.
 */
internal class TrackSampleEndTracker {
    var maxSampleTimeUs: Long = Long.MIN_VALUE
        private set
    private var secondMaxSampleTimeUs: Long = Long.MIN_VALUE

    fun record(sampleTimeUs: Long) {
        if (sampleTimeUs < 0L) return
        if (sampleTimeUs > maxSampleTimeUs) {
            secondMaxSampleTimeUs = maxSampleTimeUs
            maxSampleTimeUs = sampleTimeUs
        } else if (sampleTimeUs < maxSampleTimeUs && sampleTimeUs > secondMaxSampleTimeUs) {
            secondMaxSampleTimeUs = sampleTimeUs
        }
    }

    val hasSamples: Boolean
        get() = maxSampleTimeUs != Long.MIN_VALUE

    fun estimatedEndUs(): Long {
        if (!hasSamples) return Long.MIN_VALUE
        val trailingDurationUs = if (secondMaxSampleTimeUs != Long.MIN_VALUE) {
            (maxSampleTimeUs - secondMaxSampleTimeUs).coerceIn(0L, MAX_ESTIMATED_SAMPLE_DURATION_US)
        } else {
            0L
        }
        return maxSampleTimeUs + trailingDurationUs
    }
}

internal fun shouldExtendVideoToAudioEnd(
    videoEndUs: Long,
    audioEndUs: Long,
    minExtensionUs: Long = MIN_HOLD_EXTENSION_US,
): Boolean = videoEndUs >= 0L && audioEndUs >= 0L && (audioEndUs - videoEndUs) >= minExtensionUs

internal fun shouldEmitVideoEndOfStreamHold(
    targetEndUs: Long,
    maxWrittenVideoSampleTimeUs: Long,
): Boolean = maxWrittenVideoSampleTimeUs >= 0L && targetEndUs > maxWrittenVideoSampleTimeUs

/**
 * Some players loop only the overlap between tracks. If release happened during a lens
 * change, extend the last picture to cover the microphone, preserving every encoded packet.
 * Run after any Media3 effects, since transcoding can also shorten the last picture.
 */
internal fun holdPictureThroughAudio(movie: File, destination: File): File {
    val probe = MediaExtractor()
    val videoIndex: Int
    val audioIndex: Int
    val videoFormat: MediaFormat
    val audioFormat: MediaFormat
    val targetEndUs: Long
    try {
        movie.inputStream().use { probe.setDataSource(it.fd) }
        val formats = List(probe.trackCount) { probe.getTrackFormat(it) }
        fun track(kind: String) = formats.indexOfFirst { it.getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true }
        videoIndex = track("video/")
        audioIndex = track("audio/")
        if (videoIndex < 0 || audioIndex < 0) return movie
        videoFormat = formats[videoIndex]
        audioFormat = formats[audioIndex]

        probe.selectTrack(videoIndex)
        probe.selectTrack(audioIndex)
        val videoTracker = TrackSampleEndTracker()
        val audioTracker = TrackSampleEndTracker()
        while (probe.sampleTrackIndex >= 0) {
            val sampleTime = probe.sampleTime
            when (probe.sampleTrackIndex) {
                videoIndex -> videoTracker.record(sampleTime)
                audioIndex -> audioTracker.record(sampleTime)
            }
            probe.advance()
        }
        if (!videoTracker.hasSamples || !audioTracker.hasSamples) return movie
        val videoEndUs = videoTracker.estimatedEndUs()
        val audioEndUs = audioTracker.estimatedEndUs()
        // Ignore normal frame rounding and AAC padding; also never extend when video already
        // covers or outruns audio (e.g., positive elst video start delay).
        if (!shouldExtendVideoToAudioEnd(videoEndUs = videoEndUs, audioEndUs = audioEndUs)) {
            return movie
        }
        if (!shouldEmitVideoEndOfStreamHold(targetEndUs = audioEndUs, maxWrittenVideoSampleTimeUs = videoTracker.maxSampleTimeUs)) {
            return movie
        }
        targetEndUs = audioEndUs
    } finally {
        probe.release()
    }

    val source = MediaExtractor()
    try {
        movie.inputStream().use { source.setDataSource(it.fd) }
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
                source.selectTrack(videoIndex)
                source.selectTrack(audioIndex)
                muxer.start()
                val info = MediaCodec.BufferInfo()
                var buffer = ByteBuffer.allocateDirect(64 * 1024)
                var maxWrittenVideoSampleTimeUs = Long.MIN_VALUE
                while (source.sampleTrackIndex >= 0) {
                    val sampleTrack = source.sampleTrackIndex
                    val size = source.sampleSize.toInt()
                    if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect(size)
                    buffer.clear()
                    check(source.readSampleData(buffer, 0) == size)
                    val sampleTimeUs = source.sampleTime
                    val flags = if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, sampleTimeUs, flags)
                    if (sampleTrack == videoIndex) {
                        maxWrittenVideoSampleTimeUs = maxOf(maxWrittenVideoSampleTimeUs, sampleTimeUs)
                        muxer.writeSampleData(picture, buffer, info)
                    } else {
                        muxer.writeSampleData(sound, buffer, info)
                    }
                    source.advance()
                }
                if (shouldEmitVideoEndOfStreamHold(targetEndUs = targetEndUs, maxWrittenVideoSampleTimeUs = maxWrittenVideoSampleTimeUs)) {
                    info.set(0, 0, targetEndUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    muxer.writeSampleData(picture, buffer, info)
                }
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
