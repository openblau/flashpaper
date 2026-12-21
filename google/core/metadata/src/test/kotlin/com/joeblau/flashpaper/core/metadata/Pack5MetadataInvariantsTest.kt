package com.joeblau.flashpaper.core.metadata

import androidx.exifinterface.media.ExifInterface
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack5MetadataInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun heifIlocZeroStrideExtentAmplificationIsRejectedImmediately() {
        val itemCount = 1000
        val ilocPayload = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0)) // version 0, flags 0
            write(0x00) // offsetSize = 0, lengthSize = 0
            write(0x00) // baseOffsetSize = 0, reserved = 0
            write(byteArrayOf(((itemCount shr 8) and 0xff).toByte(), (itemCount and 0xff).toByte()))
            for (i in 1..itemCount) {
                write(byteArrayOf(((i shr 8) and 0xff).toByte(), (i and 0xff).toByte())) // itemId
                write(byteArrayOf(0, 0)) // dataReferenceIndex
                write(byteArrayOf(0xFF.toByte(), 0xFF.toByte())) // extentCount = 65535
            }
        }.toByteArray()

        val infeBody = ByteArrayOutputStream().apply {
            write(byteArrayOf(2, 0, 0, 0)) // version 2, flags 0
            write(byteArrayOf(0, 1)) // itemId = 1
            write(byteArrayOf(0, 0)) // itemProtectionIndex
            write("Exif".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()
        val iinfBody = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0)) // version 0, flags 0
            write(byteArrayOf(0, 1)) // entryCount = 1
            write(buildIsoBox("infe", infeBody))
        }.toByteArray()
        val metaBody = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0)) // FullBox header
            write(buildIsoBox("iinf", iinfBody))
            write(buildIsoBox("iloc", ilocPayload))
        }.toByteArray()
        val craftedHeif = buildIsoBox("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray()) +
            buildIsoBox("meta", metaBody)

        val startNanos = System.nanoTime()
        assertNull(HeifExifEditor.locateExifTiff(craftedHeif))
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Zero-stride iloc must be rejected quickly, took ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun heifIlocRejectsInvalidSizeNibblesAndOutOfBoundsExtentCounts() {
        val badNibbleIloc = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0))
            write(0x34) // offsetSize = 3 (invalid), lengthSize = 4
            write(0x00)
            write(byteArrayOf(0, 1)) // itemCount = 1
            write(byteArrayOf(0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0))
        }.toByteArray()
        val infeBody = byteArrayOf(2, 0, 0, 0, 0, 1, 0, 0) + "Exif".toByteArray(StandardCharsets.US_ASCII)
        val iinfBody = byteArrayOf(0, 0, 0, 0, 0, 1) + buildIsoBox("infe", infeBody)
        val crafted = buildIsoBox("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray()) +
            buildIsoBox("meta", byteArrayOf(0, 0, 0, 0) + buildIsoBox("iinf", iinfBody) + buildIsoBox("iloc", badNibbleIloc))

        assertNull(HeifExifEditor.locateExifTiff(crafted))
    }

    @Test(expected = OutOfMemoryError::class)
    fun heifSanitizeDoesNotSwallowVirtualMachineErrors() {
        val validHeif = buildMinimalHeifWithExifUserComment("ASCII\u0000\u0000\u0000{\"group\":\"A\"}".toByteArray(StandardCharsets.UTF_8))
        HeifExifEditor.sanitize(
            bytes = validHeif,
            removeTags = emptySet(),
            rewriteUserComment = { throw OutOfMemoryError("simulated OOM") },
        )
    }

    @Test
    fun jpegDeviceOnlyExportSanitizationPreservesUndefinedType7AndAsciiPrefix() {
        val jpegFile = tempFolder.newFile("device_only_clean_comment.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        val originalMeta = PlaybackMetadata(
            senderName = "Taylor",
            groupName = "Weekend",
            capturedAtEpochMs = 1_797_085_413_000L,
            placeName = "Austin, TX",
            latitude = 30.2672,
            longitude = -97.7431,
        )
        FlashpaperMetadataCodec.writePhotoMetadata(jpegFile, originalMeta)
        // Re-add device fingerprinting tag without any legacy music keys to trigger the hasDeviceMetadata && !hasLegacyMusic branch.
        ExifInterface(jpegFile).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            saveAttributes()
        }

        val exported = FlashpaperMetadataCodec.stripPhotoMetadataForExport(jpegFile.readBytes())
        val entry = inspectJpegUserCommentTiffEntry(exported)
        assertNotNull("Expected EXIF UserComment tag 0x9286 in exported JPEG", entry)
        assertEquals("EXIF UserComment must be TIFF type UNDEFINED (7)", 7, entry!!.tiffType)
        assertTrue(
            "EXIF UserComment must start with 8-byte ASCII\\0\\0\\0 prefix",
            entry.payload.size >= 8 &&
                entry.payload.copyOfRange(0, 8).contentEquals("ASCII\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII)),
        )

        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(exported)
        assertEquals("Taylor", parsed.senderName)
        assertEquals("Weekend", parsed.groupName)
        assertEquals("Austin, TX", parsed.placeName)
        val exportedFile = tempFolder.newFile("exported_device_only.jpg").apply { writeBytes(exported) }
        assertNull(ExifInterface(exportedFile).getAttribute(ExifInterface.TAG_MAKE))
        assertNull(ExifInterface(exportedFile).getAttribute(ExifInterface.TAG_MODEL))
    }

    @Test
    fun jpegExportWithNonAsciiRawJsonCommentStillEncodesTiffType7WithCharsetPrefix() {
        val jpegFile = tempFolder.newFile("non_ascii_legacy.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        val rawNonAsciiJson = """{"group":"Famille 東京","author":"Zoë 李","songTitle":"Old Song"}"""
        val rawUtf8Payload = "ASCII\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII) +
            rawNonAsciiJson.toByteArray(StandardCharsets.UTF_8)
        val placeholder = "P".repeat(rawUtf8Payload.size)
        ExifInterface(jpegFile).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_USER_COMMENT, placeholder)
            saveAttributes()
        }
        // Replace placeholder bytes in-place with raw UTF-8 legacy EXIF UserComment bytes (as produced by non-AndroidX encoders).
        val seededBytes = jpegFile.readBytes()
        val placeholderBytes = placeholder.toByteArray(StandardCharsets.US_ASCII)
        val placeholderIndex = findSubarray(seededBytes, placeholderBytes)
        assertTrue("Expected placeholder in seeded JPEG", placeholderIndex >= 0)
        rawUtf8Payload.copyInto(seededBytes, placeholderIndex)

        val exported = FlashpaperMetadataCodec.stripPhotoMetadataForExport(seededBytes)
        val entry = inspectJpegUserCommentTiffEntry(exported)
        assertNotNull("Expected EXIF UserComment tag 0x9286", entry)
        assertEquals("Non-ASCII UserComment must still be TIFF type UNDEFINED (7)", 7, entry!!.tiffType)
        assertTrue(
            "Non-ASCII UserComment must carry 8-byte UNICODE\\0 prefix",
            entry.payload.size >= 8 &&
                entry.payload.copyOfRange(0, 8).contentEquals("UNICODE\u0000".toByteArray(StandardCharsets.US_ASCII)),
        )

        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(exported)
        assertEquals("Famille 東京", parsed.groupName)
        assertEquals("Zoë 李", parsed.senderName)
        assertNull(parsed.musicTitle)
    }

    private fun findSubarray(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private data class UserCommentEntry(val tiffType: Int, val payload: ByteArray)

    private fun inspectJpegUserCommentTiffEntry(jpeg: ByteArray): UserCommentEntry? {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
        var pos = 2
        while (pos + 4 <= jpeg.size) {
            while (pos < jpeg.size && jpeg[pos] != 0xFF.toByte()) pos++
            while (pos < jpeg.size && jpeg[pos] == 0xFF.toByte()) pos++
            if (pos >= jpeg.size) return null
            val marker = jpeg[pos++].toInt() and 0xff
            if (marker == 0xda || marker == 0xd9) return null
            if (marker == 0x01 || marker in 0xd0..0xd8) continue
            if (pos + 2 > jpeg.size) return null
            val segLen = ((jpeg[pos].toInt() and 0xff) shl 8) or (jpeg[pos + 1].toInt() and 0xff)
            val bodyStart = pos + 2
            val segEnd = bodyStart + segLen - 2
            if (marker == 0xe1 && segLen >= 16 &&
                String(jpeg, bodyStart, 6, StandardCharsets.ISO_8859_1) == "Exif\u0000\u0000"
            ) {
                val tiffStart = bodyStart + 6
                val tiffLen = segLen - 8
                val tiff = ByteBuffer.wrap(jpeg, tiffStart, tiffLen).slice()
                when (tiff.getShort(0).toInt()) {
                    0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN)
                    0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN)
                    else -> return null
                }
                fun findTag(dirOffset: Int, tag: Int): Int? {
                    val count = tiff.getShort(dirOffset).toInt() and 0xffff
                    for (i in 0 until count) {
                        val entryOffset = dirOffset + 2 + 12 * i
                        if (tiff.getShort(entryOffset) == tag.toShort()) return entryOffset
                    }
                    return null
                }
                val exifPtr = findTag(tiff.getInt(4), 0x8769) ?: return null
                val ucEntry = findTag(tiff.getInt(exifPtr + 8), 0x9286) ?: return null
                val type = tiff.getShort(ucEntry + 2).toInt() and 0xffff
                val count = tiff.getInt(ucEntry + 4)
                val valueOffset = tiff.getInt(ucEntry + 8)
                val payload = jpeg.copyOfRange(tiffStart + valueOffset, tiffStart + valueOffset + count)
                return UserCommentEntry(type, payload)
            }
            pos = segEnd
        }
        return null
    }

    private fun buildIsoBox(type: String, body: ByteArray): ByteArray {
        val total = 8 + body.size
        return ByteBuffer.allocate(total)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(total)
            .put(type.toByteArray(StandardCharsets.US_ASCII))
            .put(body)
            .array()
    }

    private fun buildMinimalHeifWithExifUserComment(userComment: ByteArray): ByteArray {
        val tiff = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08)) // Big-endian TIFF, IFD0 @ 8
            // IFD0 @ 8: 1 entry (0x8769 ExifIFD @ 26)
            write(byteArrayOf(0x00, 0x01))
            write(byteArrayOf(0x87.toByte(), 0x69, 0x00, 0x04, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 26))
            write(byteArrayOf(0, 0, 0, 0)) // next IFD
            // ExifIFD @ 26: 1 entry (0x9286 UserComment @ 44)
            write(byteArrayOf(0x00, 0x01))
            val len = userComment.size
            write(byteArrayOf(
                0x92.toByte(), 0x86.toByte(), 0x00, 0x07,
                ((len shr 24) and 0xff).toByte(), ((len shr 16) and 0xff).toByte(),
                ((len shr 8) and 0xff).toByte(), (len and 0xff).toByte(),
                0x00, 0x00, 0x00, 44,
            ))
            write(byteArrayOf(0, 0, 0, 0))
            write(userComment)
        }.toByteArray()
        val exifItemPayload = byteArrayOf(0, 0, 0, 0) + tiff // exif_tiff_header_offset = 0
        val ftyp = buildIsoBox("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray())
        val infe = buildIsoBox("infe", byteArrayOf(2, 0, 0, 0, 0, 1, 0, 0) + "Exif".toByteArray(StandardCharsets.US_ASCII))
        val iinf = buildIsoBox("iinf", byteArrayOf(0, 0, 0, 0, 0, 1) + infe)
        // Compute iloc with 4-byte offset & 4-byte length pointing into trailing mdat.
        fun makeMeta(exifOffset: Int): ByteArray {
            val ilocBody = ByteBuffer.allocate(4 + 2 + 2 + 2 + 2 + 2 + 4 + 4).order(ByteOrder.BIG_ENDIAN)
                .putInt(0) // v0
                .put(0x44) // offsetSize=4, lengthSize=4
                .put(0x00)
                .putShort(1) // itemCount
                .putShort(1) // itemId
                .putShort(0) // dataRef
                .putShort(1) // extentCount
                .putInt(exifOffset)
                .putInt(exifItemPayload.size)
                .array()
            return buildIsoBox("meta", byteArrayOf(0, 0, 0, 0) + iinf + buildIsoBox("iloc", ilocBody))
        }
        val placeholderMeta = makeMeta(0)
        val exifOffset = ftyp.size + placeholderMeta.size + 8
        val realMeta = makeMeta(exifOffset)
        return ftyp + realMeta + buildIsoBox("mdat", exifItemPayload)
    }

    private fun createMinimalJpeg(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43, 0x00,
        *ByteArray(64) { 16 },
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00,
        0xFF.toByte(), 0xC4.toByte(), 0x00, 0x14, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x09,
        0xFF.toByte(), 0xC4.toByte(), 0x00, 0x14, 0x10, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0xD2.toByte(), 0xCF.toByte(), 0x20,
        0xFF.toByte(), 0xD9.toByte(),
    )
}
