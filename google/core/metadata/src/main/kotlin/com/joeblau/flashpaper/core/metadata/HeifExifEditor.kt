package com.joeblau.flashpaper.core.metadata

import java.nio.charset.StandardCharsets

/**
 * Lossless, in-place EXIF editor for HEIF/HEIC (and other ISO-BMFF still images).
 *
 * AndroidX `ExifInterface` can read HEIF but `saveAttributes()` throws for it, so exports of
 * iPhone HEIC photos used to fail outright. This editor locates the `Exif` item through
 * `meta -> iinf/iloc`, then edits the TIFF structure inside that item without changing its
 * length, so no `iloc` offsets or image data move:
 * - Removed tags are dropped from their IFD (entries shift left, the count shrinks, and the
 *   freed bytes and the tag's out-of-line value are zeroed).
 * - `UserComment` may be rewritten to an equal or shorter value; a longer replacement removes
 *   the comment instead.
 *
 * Returns `null` when the file has no EXIF item or its layout is unsupported or malformed,
 * so the caller can fall back to the original bytes (there is nothing it could safely edit).
 */
internal object HeifExifEditor {
    const val TAG_USER_COMMENT = 0x9286
    private const val TAG_EXIF_IFD_POINTER = 0x8769
    private val VALID_ILOC_SIZES = setOf(0, 4, 8)

    fun isIsoBmffImage(bytes: ByteArray): Boolean =
        bytes.size >= 12 && String(bytes, 4, 4, StandardCharsets.US_ASCII) == "ftyp"

    fun sanitize(
        bytes: ByteArray,
        removeTags: Set<Int>,
        rewriteUserComment: ((ByteArray) -> ByteArray?)?,
    ): ByteArray? = try {
        val range = locateExifTiff(bytes) ?: return null
        val out = bytes.copyOf()
        val tiff = Tiff(out, range.first, range.last + 1)
        val ifd0 = tiff.u32(4).toIntExact()
        val exifIfd = tiff.entries(ifd0).firstOrNull { it.tag == TAG_EXIF_IFD_POINTER }
            ?.let { tiff.u32(it.position + 8).toIntExact() }
        var changed = tiff.removeEntries(ifd0, removeTags)
        if (exifIfd != null) {
            changed = tiff.removeEntries(exifIfd, removeTags) or changed
            if (rewriteUserComment != null) {
                changed = tiff.rewriteUserComment(exifIfd, rewriteUserComment) or changed
            }
        }
        if (changed) out else bytes
    } catch (_: Exception) {
        null
    }

    /** Absolute byte range of the TIFF header and IFDs inside the HEIF `Exif` item. */
    internal fun locateExifTiff(bytes: ByteArray): IntRange? {
        if (!isIsoBmffImage(bytes)) return null
        val meta = boxes(bytes, 0, bytes.size).firstOrNull { it.type == "meta" } ?: return null
        if (meta.body + 4 > meta.end) return null
        val metaChildren = boxes(bytes, meta.body + 4, meta.end)
        val iinf = metaChildren.firstOrNull { it.type == "iinf" } ?: return null
        val iloc = metaChildren.firstOrNull { it.type == "iloc" } ?: return null
        val idat = metaChildren.firstOrNull { it.type == "idat" }

        if (iinf.body + 4 > iinf.end) return null
        val iinfVersion = bytes[iinf.body].toInt() and 0xff
        val infeStart = iinf.body + 4 + if (iinfVersion == 0) 2 else 4
        if (infeStart > iinf.end) return null
        val exifItems = boxes(bytes, infeStart, iinf.end).filter { it.type == "infe" }.mapNotNull { infe ->
            if (infe.body + 4 > infe.end) return@mapNotNull null
            val version = bytes[infe.body].toInt() and 0xff
            if (version < 2) return@mapNotNull null
            var pos = infe.body + 4
            val idBytes = if (version == 2) 2 else 4
            if (pos + idBytes + 6 > infe.end) return@mapNotNull null
            val id = if (version == 2) u16(bytes, pos).also { pos += 2 }.toLong() else u32(bytes, pos).also { pos += 4 }
            pos += 2 // item_protection_index
            if (pos + 4 > infe.end) return@mapNotNull null
            id.takeIf { String(bytes, pos, 4, StandardCharsets.US_ASCII) == "Exif" }
        }.toSet()
        if (exifItems.isEmpty()) return null

        if (iloc.body + 6 > iloc.end) return null
        val version = bytes[iloc.body].toInt() and 0xff
        if (version !in 0..2) return null
        var pos = iloc.body + 4
        val offsetSize = (bytes[pos].toInt() shr 4) and 0xf
        val lengthSize = bytes[pos].toInt() and 0xf
        val baseOffsetSize = (bytes[pos + 1].toInt() shr 4) and 0xf
        val indexSize = if (version == 1 || version == 2) bytes[pos + 1].toInt() and 0xf else 0
        if (offsetSize !in VALID_ILOC_SIZES ||
            lengthSize !in VALID_ILOC_SIZES ||
            baseOffsetSize !in VALID_ILOC_SIZES ||
            indexSize !in VALID_ILOC_SIZES
        ) return null
        pos += 2
        val itemCountBytes = if (version < 2) 2 else 4
        if (pos + itemCountBytes > iloc.end) return null
        val itemCount = if (version < 2) u16(bytes, pos).toLong().also { pos += 2 } else u32(bytes, pos).also { pos += 4 }
        val itemIdBytes = if (version < 2) 2 else 4
        val constructionBytes = if (version == 1 || version == 2) 2 else 0
        val fixedItemHeaderBytes = itemIdBytes + constructionBytes + 2 + baseOffsetSize + 2
        if (itemCount > (iloc.end - pos).toLong() / fixedItemHeaderBytes.toLong()) return null
        val extentStride = indexSize + offsetSize + lengthSize

        for (i in 0 until itemCount) {
            if (iloc.end - pos < fixedItemHeaderBytes) return null
            val itemId = if (version < 2) u16(bytes, pos).toLong().also { pos += 2 } else u32(bytes, pos).also { pos += 4 }
            val construction = if (version == 1 || version == 2) (u16(bytes, pos) and 0xf).also { pos += 2 } else 0
            val dataReference = u16(bytes, pos).also { pos += 2 }
            val baseOffset = uN(bytes, pos, baseOffsetSize).also { pos += baseOffsetSize }
            val extentCount = u16(bytes, pos).also { pos += 2 }
            if (extentCount > 0) {
                if (extentStride <= 0) return null
                val extentBytes = extentCount.toLong() * extentStride.toLong()
                if (extentBytes > (iloc.end - pos).toLong()) return null
            }
            if (itemId !in exifItems) {
                pos += (extentCount.toLong() * extentStride.toLong()).toInt()
                continue
            }
            if (dataReference != 0 || extentCount != 1) return null
            pos += indexSize
            val extentOffset = uN(bytes, pos, offsetSize).also { pos += offsetSize }
            val extentLength = uN(bytes, pos, lengthSize).also { pos += lengthSize }
            val origin = when (construction) {
                0 -> 0L
                1 -> (idat ?: return null).body.toLong()
                else -> return null
            }
            if (baseOffset > bytes.size || extentOffset > bytes.size || extentLength > bytes.size) return null
            val start = origin + baseOffset + extentOffset
            val end = start + extentLength
            if (extentLength < 4 || start < 0 || end < start || end > bytes.size) return null
            val tiffOffsetInItem = u32(bytes, start.toInt())
            val tiffStart = start + 4L + tiffOffsetInItem
            if (tiffStart < start + 4L || tiffStart + 8L > end) return null
            return tiffStart.toInt() until end.toInt()
        }
        return null
    }

    private class Box(val type: String, val body: Int, val end: Int)

    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val found = ArrayList<Box>()
        var pos = start
        while (pos + 8 <= end && found.size < 4096) {
            val size32 = u32(bytes, pos)
            val type = String(bytes, pos + 4, 4, StandardCharsets.US_ASCII)
            val (header, size) = when (size32) {
                1L -> if (pos + 16 <= end) 16 to uN(bytes, pos + 8, 8) else return found
                0L -> 8 to (end - pos).toLong()
                else -> 8 to size32
            }
            if (size < header || size > (end - pos).toLong()) return found
            found += Box(type, pos + header, pos + size.toInt())
            pos += size.toInt()
        }
        return found
    }

    private class Entry(val tag: Int, val position: Int)

    /** Relative-offset view of a TIFF structure at [base] until [limit] in [data]. */
    private class Tiff(val data: ByteArray, val base: Int, val limit: Int) {
        private val littleEndian = when (u16Raw(0)) {
            0x4949 -> true
            0x4d4d -> false
            else -> throw IllegalArgumentException("Not a TIFF header")
        }
        private val length = limit - base

        private fun u16Raw(offset: Int): Int = u16(data, base + offset)

        fun u16(offset: Int): Int {
            require(offset in 0..length - 2)
            val a = data[base + offset].toInt() and 0xff
            val b = data[base + offset + 1].toInt() and 0xff
            return if (littleEndian) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(offset: Int): Long {
            require(offset in 0..length - 4)
            val hi = u16(if (littleEndian) offset + 2 else offset).toLong()
            val lo = u16(if (littleEndian) offset else offset + 2).toLong()
            return (hi shl 16) or lo
        }

        fun put16(offset: Int, value: Int) {
            require(offset in 0..length - 2)
            val a = (value and 0xff).toByte()
            val b = ((value shr 8) and 0xff).toByte()
            data[base + offset] = if (littleEndian) a else b
            data[base + offset + 1] = if (littleEndian) b else a
        }

        fun put32(offset: Int, value: Long) {
            put16(if (littleEndian) offset else offset + 2, (value and 0xffff).toInt())
            put16(if (littleEndian) offset + 2 else offset, ((value shr 16) and 0xffff).toInt())
        }

        fun zero(offset: Int, count: Int) {
            require(offset >= 0 && count >= 0 && offset + count <= length)
            data.fill(0, base + offset, base + offset + count)
        }

        fun entries(ifd: Int): List<Entry> {
            val count = u16(ifd)
            require(ifd + 2 + 12 * count + 4 <= length)
            return List(count) { Entry(u16(ifd + 2 + 12 * it), ifd + 2 + 12 * it) }
        }

        /** Byte range of an entry's value: inline in the entry or out of line. */
        fun valueRange(entry: Entry): Pair<Int, Int> {
            val unit = when (u16(entry.position + 2)) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11, 13 -> 4
                5, 10, 12 -> 8
                else -> throw IllegalArgumentException("Unknown TIFF type")
            }
            val size = u32(entry.position + 4) * unit
            require(size <= length)
            if (size <= 4) return (entry.position + 8) to size.toInt()
            val offset = u32(entry.position + 8)
            require(offset + size <= length)
            return offset.toInt() to size.toInt()
        }

        fun removeEntries(ifd: Int, tags: Set<Int>): Boolean {
            if (tags.isEmpty()) return false
            val all = entries(ifd)
            val removed = all.filter { it.tag in tags }
            if (removed.isEmpty()) return false
            val kept = all.filterNot { it.tag in tags }
            for (entry in removed) {
                val (offset, size) = valueRange(entry)
                if (offset != entry.position + 8) zero(offset, size)
            }
            val nextIfd = u32(ifd + 2 + 12 * all.size)
            val keptBytes = kept.map { data.copyOfRange(base + it.position, base + it.position + 12) }
            keptBytes.forEachIndexed { index, entry ->
                entry.copyInto(data, base + ifd + 2 + 12 * index)
            }
            put16(ifd, kept.size)
            put32(ifd + 2 + 12 * kept.size, nextIfd)
            zero(ifd + 2 + 12 * kept.size + 4, 12 * removed.size)
            return true
        }

        fun rewriteUserComment(ifd: Int, rewrite: (ByteArray) -> ByteArray?): Boolean {
            val entry = entries(ifd).firstOrNull { it.tag == TAG_USER_COMMENT } ?: return false
            val (offset, size) = valueRange(entry)
            val replacement = rewrite(data.copyOfRange(base + offset, base + offset + size)) ?: return false
            // ASCII (type 2) values keep their NUL terminator; UNDEFINED values carry a prefix.
            val value = if (u16(entry.position + 2) == 2 && replacement.lastOrNull() != 0.toByte()) {
                replacement + 0
            } else {
                replacement
            }
            if (value.size <= 4 || value.size > size || offset == entry.position + 8) {
                return removeEntries(ifd, setOf(TAG_USER_COMMENT))
            }
            value.copyInto(data, base + offset)
            zero(offset + value.size, size - value.size)
            put32(entry.position + 4, value.size.toLong())
            return true
        }
    }

    private fun Long.toIntExact(): Int = Math.toIntExact(this)

    private fun u16(bytes: ByteArray, pos: Int): Int =
        ((bytes[pos].toInt() and 0xff) shl 8) or (bytes[pos + 1].toInt() and 0xff)

    private fun u32(bytes: ByteArray, pos: Int): Long = uN(bytes, pos, 4)

    private fun uN(bytes: ByteArray, pos: Int, size: Int): Long {
        require(size in 0..8 && pos >= 0 && pos + size <= bytes.size)
        var value = 0L
        for (i in 0 until size) value = (value shl 8) or (bytes[pos + i].toLong() and 0xff)
        require(value >= 0)
        return value
    }
}
