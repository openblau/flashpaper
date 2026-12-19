package com.joeblau.flashpaper.core.metadata

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import android.icu.text.BreakIterator
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure-JVM layout & deterministic roster helper mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Groups/Controller/GroupMemberGrid.swift`.
 */
object GroupMemberGridLayout {
    const val CAPACITY: Int = 16

    fun columnsForCount(count: Int): Int = when {
        count <= 1 -> 1
        count <= 4 -> 2
        count <= 9 -> 3
        else -> 4
    }

    /**
     * Filters to accepted members or owners excluding [excludingUid], sorts deterministically
     * (owners first, then UID / display name ascending), deduplicates by UID, and caps at 16.
     */
    fun roster(members: List<GroupMember>, excludingUid: String?): List<GroupMember> {
        val seen = HashSet<String>(members.size)
        return members
            .asSequence()
            .filter { (it.isOwner || it.isAccepted) && it.uid != excludingUid }
            .sortedWith(
                compareByDescending<GroupMember> { it.isOwner }
                    .thenBy { it.uid.ifEmpty { it.displayName } },
            )
            .filter { member ->
                if (member.uid.isEmpty()) true else seen.add(member.uid)
            }
            .take(CAPACITY)
            .toList()
    }

    /**
     * Extracts up to 2 uppercase initials (first word + last word) matching Apple's
     * `GroupMemberGrid.draw`.
     */
    fun initials(displayName: String?): String {
        val parts = displayName?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()
        if (parts.isEmpty()) return ""
        val firstChar = firstGraphemeCluster(parts.first())
        val lastChar = if (parts.size > 1) firstGraphemeCluster(parts.last()) else null
        return buildString {
            append(firstChar)
            if (lastChar != null) append(lastChar)
        }.uppercase(Locale.US)
    }

    /**
     * Swift's `Substring.first` is a whole `Character` (extended grapheme cluster), so flags,
     * ZWJ sequences, skin-tone modifiers, and combining accents must stay intact.
     */
    private fun firstGraphemeCluster(word: String): String {
        val iterator = runCatching { BreakIterator.getCharacterInstance(Locale.ROOT) }.getOrNull()
        if (iterator != null) {
            iterator.setText(word)
            val end = iterator.following(0)
            if (end != BreakIterator.DONE && end in 1..word.length) return word.substring(0, end)
        }
        return String(Character.toChars(word.codePointAt(0)))
    }
}

/**
 * Cross-platform GroupIcon PNG `tEXt` metadata codec and Android Canvas renderer matching
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Groups/Controller/GroupIcon.swift` 1:1.
 *
 * Wire format embedded in the PNG `tEXt` chunk with keyword `"Description"`:
 * ```
 * FlashpaperIcon/1 <Base64(UTF-8 JSON)>
 * ```
 * JSON matches Swift's synthesized `Codable` schema:
 * - `{"mark":{"symbol":{"_0":"heart.fill"}},"tint":"teal"}`
 * - `{"mark":{"emoji":{"_0":"🔥"}},"tint":"orange"}`
 * - `{"mark":{"members":{}},"tint":"blue"}`
 */
object GroupIconCodec {

    const val PNG_DESCRIPTION_KEYWORD: String = "Description"
    const val DEFAULT_ICON_SIZE_PX: Int = 512
    const val THUMBNAIL_ICON_SIZE_PX: Int = 144

    private val PNG_SIGNATURE: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47,
        0x0D, 0x0A, 0x1A, 0x0A,
    )

    // Fixed appearance-invariant sRGB colors matching Apple's GroupIcon.Tint.color
    private const val COLOR_ROSE_ARGB: Int = 0xFFF53B63.toInt()
    private const val COLOR_ORANGE_ARGB: Int = 0xFFFF8014.toInt()
    private const val COLOR_GREEN_ARGB: Int = 0xFF2BB861.toInt()
    private const val COLOR_TEAL_ARGB: Int = 0xFF05ABB8.toInt()
    private const val COLOR_BLUE_ARGB: Int = 0xFF0D7DFF.toInt()
    private const val COLOR_INDIGO_ARGB: Int = 0xFF5C57F0.toInt()
    private const val COLOR_PURPLE_ARGB: Int = 0xFFB347EB.toInt()

    private const val COLOR_MEMBERS_BG_ARGB: Int = 0xFF171717.toInt()
    private const val COLOR_MEMBERS_TILE_ARGB: Int = 0xFF47546B.toInt()
    private const val COLOR_WHITE_ARGB: Int = 0xFFFFFFFF.toInt()
    private const val COLOR_GLOSS_TOP_ARGB: Int = 0x29FFFFFF
    private const val COLOR_TRANSPARENT_ARGB: Int = 0x00000000
    private const val COLOR_GLOSS_BOTTOM_ARGB: Int = 0x40000000
    private const val COLOR_SCRIM_BOTTOM_ARGB: Int = 0xB8000000.toInt()

    /** Exact shared symbol set accepted by both Android and Apple's `GroupIcon.symbols`. */
    val ALLOWED_SYMBOLS: Set<String> = GroupIconSpec.CURATED_SYMBOLS.toSet()

    val CURATED_SYMBOL_LABELS: Map<String, String> = mapOf(
        "person.2.fill" to "Friends",
        "heart.fill" to "Heart",
        "house.fill" to "Home",
        "star.fill" to "Star",
        "flame.fill" to "Flame",
        "bolt.fill" to "Lightning",
        "pawprint.fill" to "Paw",
        "gamecontroller.fill" to "Games",
        "music.note" to "Music",
        "airplane" to "Travel",
    )

    private val json: Json = Json {
        ignoreUnknownKeys = true
    }

    // -------------------------------------------------------------------------
    // Tint, Symbol & Emoji Validation (1:1 Apple parity)
    // -------------------------------------------------------------------------

    fun appleTintArgb(tint: GroupIconTint): Int = when (tint) {
        GroupIconTint.PINK -> COLOR_ROSE_ARGB
        GroupIconTint.ORANGE -> COLOR_ORANGE_ARGB
        GroupIconTint.GREEN -> COLOR_GREEN_ARGB
        GroupIconTint.TEAL -> COLOR_TEAL_ARGB
        GroupIconTint.BLUE -> COLOR_BLUE_ARGB
        GroupIconTint.INDIGO -> COLOR_INDIGO_ARGB
        GroupIconTint.PURPLE -> COLOR_PURPLE_ARGB
    }

    /**
     * Maps [GroupIconTint] to Apple's exact `GroupIcon.Tint` raw wire string (`"rose"` for [GroupIconTint.PINK]).
     */
    fun wireTintName(tint: GroupIconTint): String = when (tint) {
        GroupIconTint.PINK -> "rose"
        GroupIconTint.ORANGE -> "orange"
        GroupIconTint.GREEN -> "green"
        GroupIconTint.TEAL -> "teal"
        GroupIconTint.BLUE -> "blue"
        GroupIconTint.INDIGO -> "indigo"
        GroupIconTint.PURPLE -> "purple"
    }

    /**
     * Decodes Apple's `GroupIcon.Tint` wire string (`"rose"`, `"orange"`, `"green"`, `"teal"`,
     * `"blue"`, `"indigo"`, `"purple"`) as well as Android's `"pink"` alias. Unknown tints return `null`.
     */
    fun tintFromWireName(raw: String): GroupIconTint? = when (raw.lowercase(Locale.US)) {
        "rose", "pink" -> GroupIconTint.PINK
        "orange" -> GroupIconTint.ORANGE
        "green" -> GroupIconTint.GREEN
        "teal" -> GroupIconTint.TEAL
        "blue" -> GroupIconTint.BLUE
        "indigo" -> GroupIconTint.INDIGO
        "purple" -> GroupIconTint.PURPLE
        else -> null
    }

    /**
     * Validates that [value] is a single user-perceived emoji grapheme cluster (including
     * flags, skin-tone modifiers, keycaps like `"1️⃣"`, ZWJ sequences like `"👩🏾‍🚀"` / `"🏳️‍🌈"`,
     * and Unicode 14+ emoji like `"🪩"`), rejecting plain ASCII, CJK, text-presentation `U+FE0E`,
     * and multi-emoji strings like `"🌵🌵"`. Mirrors `GroupIcon.isEmoji` + `value.count == 1`.
     */
    fun isValidEmoji(value: String): Boolean {
        if (value.isEmpty() || !isSingleGraphemeCluster(value)) return false
        val codePoints = extractCodePoints(value)
        if (codePoints.isEmpty()) return false

        // Reject text presentation selector U+FE0E anywhere in the sequence.
        if (codePoints.any { it == 0xFE0E }) return false

        val first = codePoints[0]
        if (!isEmojiBaseCodePoint(first)) return false

        // Case 1: ASCII emoji base ('#', '*', '0'..'9') MUST be a single keycap sequence with U+20E3.
        if (first <= 0x7F) {
            return when (codePoints.size) {
                2 -> codePoints[1] == 0x20E3
                3 -> codePoints[1] == 0xFE0F && codePoints[2] == 0x20E3
                else -> false
            }
        }

        // Case 2: Regional Indicator symbol or flag pair, with no extra joined code points.
        if (isRegionalIndicator(first)) {
            return codePoints.size in 1..2 && codePoints.all(::isRegionalIndicator)
        }

        // Case 3: Subdivision tag flag (U+1F3F4 + tag chars U+E0020..U+E007E + cancel tag U+E007F).
        if (first == 0x1F3F4 && codePoints.size >= 3 && codePoints[1] in 0xE0020..0xE007E) {
            for (i in 1 until codePoints.lastIndex) {
                if (codePoints[i] !in 0xE0020..0xE007E) return false
            }
            return codePoints.last() == 0xE007F
        }

        // Case 4: Standard emoji, skin-tone modified emoji, or ZWJ sequence — must consume ALL code points.
        var idx = 0
        while (idx < codePoints.size) {
            val base = codePoints[idx]
            if (!isNonAsciiEmojiBase(base)) return false
            idx++

            // Optional variation selector-16 (U+FE0F) and/or Fitzpatrick skin-tone modifier
            while (idx < codePoints.size && (codePoints[idx] == 0xFE0F || isSkinToneModifier(codePoints[idx]))) {
                idx++
            }

            if (idx == codePoints.size) return true

            // Only a ZWJ (U+200D) may link another emoji base into the same grapheme cluster.
            if (codePoints[idx] == 0x200D) {
                idx++
                if (idx >= codePoints.size) return false // Trailing ZWJ is invalid
            } else {
                // Extra unjoined code point (e.g. "🌵🌵" or "👍a") -> more than one grapheme!
                return false
            }
        }
        return false
    }

    fun isValidSpec(spec: GroupIconSpec): Boolean = when (val mark = spec.mark) {
        is GroupIconMark.Members -> true
        is GroupIconMark.Symbol -> mark.symbolId in ALLOWED_SYMBOLS
        is GroupIconMark.Emoji -> isValidEmoji(mark.emoji)
        is GroupIconMark.CustomPhoto -> false
    }

    // -------------------------------------------------------------------------
    // FlashpaperIcon/1 Wire Metadata Codec (1:1 Swift Codable parity)
    // -------------------------------------------------------------------------

    /**
     * Encodes [spec] as `"FlashpaperIcon/1 " + Base64(SwiftCodableJSON)`.
     * Returns `null` for [GroupIconMark.CustomPhoto] because custom photos do not carry
     * editable icon metadata.
     */
    fun encodeSpecMetadata(spec: GroupIconSpec): String? {
        val markObject: JsonObject = when (val mark = spec.mark) {
            is GroupIconMark.CustomPhoto -> return null
            is GroupIconMark.Members -> buildJsonObject {
                put("members", buildJsonObject { })
            }
            is GroupIconMark.Symbol -> buildJsonObject {
                put("symbol", buildJsonObject { put("_0", mark.symbolId) })
            }
            is GroupIconMark.Emoji -> buildJsonObject {
                put("emoji", buildJsonObject { put("_0", mark.emoji) })
            }
        }

        val root = buildJsonObject {
            put("mark", markObject)
            put("tint", wireTintName(spec.tint))
        }
        val encoded = Base64.getEncoder().encodeToString(
            root.toString().toByteArray(StandardCharsets.UTF_8),
        )
        return Constants.GROUP_ICON_METADATA_PREFIX + encoded
    }

    /**
     * Decodes a PNG `"Description"` value into a validated [GroupIconSpec].
     *
     * Enforces exact `"FlashpaperIcon/1 "` prefix, valid Base64, valid JSON, valid tint,
     * curated symbol allowlist, and single-emoji validation. Returns `null` for regular
     * photo descriptions or unsupported/tampered payloads.
     */
    fun decodeSpecMetadata(description: String): GroupIconSpec? {
        if (!description.startsWith(Constants.GROUP_ICON_METADATA_PREFIX)) return null
        val base64Part = description.substring(Constants.GROUP_ICON_METADATA_PREFIX.length)
        if (base64Part.isEmpty()) return null

        val jsonBytes = runCatching { Base64.getMimeDecoder().decode(base64Part) }.getOrNull()
            ?: return null
        val jsonText = String(jsonBytes, StandardCharsets.UTF_8)
        val root = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
            ?: return null

        val tintRaw = (root["tint"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val tint = tintFromWireName(tintRaw) ?: return null
        val markObj = root["mark"] as? JsonObject ?: return null

        val mark: GroupIconMark = parseMarkObject(markObj) ?: return null
        val spec = GroupIconSpec(mark = mark, tint = tint)
        return if (isValidSpec(spec)) spec else null
    }

    private fun parseMarkObject(markObj: JsonObject): GroupIconMark? {
        // Swift Codable format: {"members":{}}
        if ("members" in markObj) {
            return GroupIconMark.Members
        }

        // Swift Codable format: {"symbol":{"_0":"heart.fill"}} (also accepts {"symbol":"heart.fill"})
        markObj["symbol"]?.let { symElem ->
            val symbolId = when (symElem) {
                is JsonObject -> (symElem["_0"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                is JsonPrimitive -> symElem.takeIf { it.isString }?.content
                else -> null
            } ?: return null
            return GroupIconMark.Symbol(symbolId)
        }

        // Swift Codable format: {"emoji":{"_0":"🔥"}} (also accepts {"emoji":"🔥"})
        markObj["emoji"]?.let { emojiElem ->
            val emojiVal = when (emojiElem) {
                is JsonObject -> (emojiElem["_0"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                is JsonPrimitive -> emojiElem.takeIf { it.isString }?.content
                else -> null
            } ?: return null
            return GroupIconMark.Emoji(emojiVal)
        }

        // Fallback for Kotlin kotlinx.serialization sealed class format if encountered
        val typeDiscriminator = (markObj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (typeDiscriminator != null) {
            return when {
                typeDiscriminator.endsWith("Members") -> GroupIconMark.Members
                typeDiscriminator.endsWith("Symbol") -> {
                    val symbolId = (markObj["symbolId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return null
                    GroupIconMark.Symbol(symbolId)
                }
                typeDiscriminator.endsWith("Emoji") -> {
                    val emojiVal = (markObj["emoji"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return null
                    GroupIconMark.Emoji(emojiVal)
                }
                else -> null
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Pure-JVM PNG Chunk Injector, Extractor & CRC-32 Validator
    // -------------------------------------------------------------------------

    /**
     * Injects a standard ISO/IEC 15948 PNG `tEXt` chunk (`keyword + 0x00 + text`) with a
     * verified IEEE 802.3 CRC-32 cleanly right before `IEND`. Any pre-existing `tEXt`, `iTXt`,
     * or `zTXt` chunk carrying the same [keyword] is replaced so duplicates never accumulate.
     */
    fun injectPngTextChunk(
        pngBytes: ByteArray,
        keyword: String,
        text: String,
    ): ByteArray {
        require(hasPngSignature(pngBytes)) { "Input bytes are not a valid PNG (missing signature)." }
        validatePngKeyword(keyword)

        val keywordBytes = keyword.toByteArray(StandardCharsets.ISO_8859_1)
        val textBytes = text.toByteArray(StandardCharsets.ISO_8859_1)
        val chunkData = ByteArray(keywordBytes.size + 1 + textBytes.size)
        System.arraycopy(keywordBytes, 0, chunkData, 0, keywordBytes.size)
        chunkData[keywordBytes.size] = 0
        System.arraycopy(textBytes, 0, chunkData, keywordBytes.size + 1, textBytes.size)

        val textChunk = buildPngChunk("tEXt", chunkData)

        val out = ByteArrayOutputStream(pngBytes.size + textChunk.size)
        out.write(PNG_SIGNATURE)

        var pos = PNG_SIGNATURE.size
        var foundIend = false
        while (pos + 12 <= pngBytes.size) {
            val length = readUInt32BE(pngBytes, pos)
            if (length < 0L || length > Int.MAX_VALUE.toLong()) {
                throw IllegalArgumentException("Corrupt PNG chunk length at offset $pos.")
            }
            val dataLen = length.toInt()
            val chunkTotal = 12L + dataLen
            if (chunkTotal > (pngBytes.size - pos).toLong()) {
                throw IllegalArgumentException("Truncated PNG chunk at offset $pos.")
            }

            val chunkType = String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val dataStart = pos + 8

            if (chunkType == "IEND") {
                out.write(textChunk)
                out.write(pngBytes, pos, chunkTotal.toInt())
                foundIend = true
                break
            }

            val isDuplicateKeyword = (chunkType == "tEXt" || chunkType == "iTXt" || chunkType == "zTXt") &&
                extractChunkKeyword(pngBytes, dataStart, dataLen) == keyword

            if (!isDuplicateKeyword) {
                out.write(pngBytes, pos, chunkTotal.toInt())
            }

            pos += chunkTotal.toInt()
        }

        require(foundIend) { "Input PNG is missing terminating IEND chunk." }
        return out.toByteArray()
    }

    /**
     * Strips any existing `tEXt`, `iTXt`, or `zTXt` chunk matching [keyword] from [pngBytes].
     */
    fun removePngTextChunk(pngBytes: ByteArray, keyword: String): ByteArray {
        if (!hasPngSignature(pngBytes)) return pngBytes
        val out = ByteArrayOutputStream(pngBytes.size)
        out.write(PNG_SIGNATURE)

        var pos = PNG_SIGNATURE.size
        var foundIend = false
        while (pos + 12 <= pngBytes.size) {
            val length = readUInt32BE(pngBytes, pos)
            if (length < 0L || length > Int.MAX_VALUE.toLong()) return pngBytes
            val dataLen = length.toInt()
            val chunkTotal = 12L + dataLen
            if (chunkTotal > (pngBytes.size - pos).toLong()) return pngBytes

            val chunkType = String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val dataStart = pos + 8

            val matchesKeyword = (chunkType == "tEXt" || chunkType == "iTXt" || chunkType == "zTXt") &&
                extractChunkKeyword(pngBytes, dataStart, dataLen) == keyword
            if (!matchesKeyword) {
                out.write(pngBytes, pos, chunkTotal.toInt())
            }
            if (chunkType == "IEND") {
                foundIend = true
                break
            }
            pos += chunkTotal.toInt()
        }
        return if (foundIend) out.toByteArray() else pngBytes
    }

    /**
     * Pure-JVM PNG text chunk extractor supporting `tEXt`, `iTXt` (uncompressed/deflated),
     * and `zTXt` (deflated). Verifies chunk bounds and IEEE 802.3 CRC-32 before returning
     * the decoded text value; returns `null` if missing or corrupted.
     */
    fun extractPngTextChunk(pngBytes: ByteArray, keyword: String): String? {
        if (!hasPngSignature(pngBytes)) return null

        var pos = PNG_SIGNATURE.size
        while (pos + 12 <= pngBytes.size) {
            val length = readUInt32BE(pngBytes, pos)
            if (length < 0L || length > Int.MAX_VALUE.toLong()) return null
            val dataLen = length.toInt()
            val chunkTotal = 12L + dataLen
            if (chunkTotal > (pngBytes.size - pos).toLong()) return null

            val chunkType = String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val dataStart = pos + 8
            val crcOffset = dataStart + dataLen

            if (chunkType == "tEXt" || chunkType == "iTXt" || chunkType == "zTXt") {
                val storedCrc = readInt32BE(pngBytes, crcOffset)
                val computedCrc = computePngChunkCrc(pngBytes, pos + 4, 4 + dataLen)
                if (storedCrc == computedCrc) {
                    val decoded = when (chunkType) {
                        "tEXt" -> decodeTextChunk(pngBytes, dataStart, dataLen, keyword)
                        "iTXt" -> decodeInternationalTextChunk(pngBytes, dataStart, dataLen, keyword)
                        "zTXt" -> decodeCompressedTextChunk(pngBytes, dataStart, dataLen, keyword)
                        else -> null
                    }
                    if (decoded != null) return decoded
                }
            }

            if (chunkType == "IEND") break
            pos += chunkTotal.toInt()
        }
        return null
    }

    /**
     * Verifies PNG signature, leading `IHDR`, terminating `IEND`, and CRC-32 integrity of
     * every chunk in [pngBytes].
     */
    fun validatePngChunks(pngBytes: ByteArray): Boolean {
        if (!hasPngSignature(pngBytes)) return false
        var pos = PNG_SIGNATURE.size
        var chunkIndex = 0
        var sawIhdr = false
        var sawIend = false

        while (pos + 12 <= pngBytes.size) {
            val length = readUInt32BE(pngBytes, pos)
            if (length < 0L || length > Int.MAX_VALUE.toLong()) return false
            val dataLen = length.toInt()
            val chunkTotal = 12L + dataLen
            if (chunkTotal > (pngBytes.size - pos).toLong()) return false

            val chunkType = String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val storedCrc = readInt32BE(pngBytes, pos + 8 + dataLen)
            val computedCrc = computePngChunkCrc(pngBytes, pos + 4, 4 + dataLen)
            if (storedCrc != computedCrc) return false

            if (chunkIndex == 0) {
                if (chunkType != "IHDR" || dataLen != 13) return false
                sawIhdr = true
            }
            if (chunkType == "IEND") {
                sawIend = true
                return sawIhdr && dataLen == 0 && (pos.toLong() + chunkTotal == pngBytes.size.toLong())
            }
            pos += chunkTotal.toInt()
            chunkIndex++
        }
        return sawIhdr && sawIend
    }

    /**
     * Embeds [spec] into an existing valid PNG's `"Description"` `tEXt` chunk.
     * For [GroupIconMark.CustomPhoto], strips any prior `"Description"` icon tag.
     */
    fun encodeGroupIconMetadataIntoPng(pngBytes: ByteArray, spec: GroupIconSpec): ByteArray {
        val description = encodeSpecMetadata(spec)
            ?: return removePngTextChunk(pngBytes, PNG_DESCRIPTION_KEYWORD)
        return injectPngTextChunk(pngBytes, PNG_DESCRIPTION_KEYWORD, description)
    }

    /**
     * Reads and validates a [GroupIconSpec] from a PNG's `"Description"` metadata chunk.
     * Mirrors `GroupIcon.read(from:)` 1:1.
     */
    fun readGroupIconSpec(pngBytes: ByteArray): GroupIconSpec? {
        val description = extractPngTextChunk(pngBytes, PNG_DESCRIPTION_KEYWORD) ?: return null
        return decodeSpecMetadata(description)
    }

    /**
     * Pure-JVM minimal valid RGB PNG generator (`IHDR` + zlib `IDAT` + `IEND` with verified CRC-32s).
     * Used as a fallback when Android `Bitmap` rendering is unavailable in plain JVM tests.
     */
    fun createMinimalSolidPng(width: Int, height: Int, argb: Int): ByteArray {
        require(width > 0 && height > 0) { "PNG dimensions must be positive." }
        val r = ((argb ushr 16) and 0xFF).toByte()
        val g = ((argb ushr 8) and 0xFF).toByte()
        val b = (argb and 0xFF).toByte()

        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8.toByte()) // bit depth
            put(2.toByte()) // color type: Truecolor RGB
            put(0.toByte()) // compression: deflate
            put(0.toByte()) // filter method: adaptive
            put(0.toByte()) // interlace: none
        }.array()

        val rowBytes = 1 + width * 3
        val rawScanlines = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val rowOffset = y * rowBytes
            rawScanlines[rowOffset] = 0 // filter type 0 (None)
            var p = rowOffset + 1
            for (x in 0 until width) {
                rawScanlines[p++] = r
                rawScanlines[p++] = g
                rawScanlines[p++] = b
            }
        }

        val compressed = deflateZlib(rawScanlines)
        val out = ByteArrayOutputStream(8 + 25 + 12 + compressed.size + 12)
        out.write(PNG_SIGNATURE)
        out.write(buildPngChunk("IHDR", ihdr))
        out.write(buildPngChunk("IDAT", compressed))
        out.write(buildPngChunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // Android Bitmap GroupIcon Renderer (1:1 Apple GroupIcon.image + pngData)
    // -------------------------------------------------------------------------

    /**
     * Renders [spec] onto a crisp `sizePx x sizePx` Android [Bitmap], compresses to PNG,
     * and embeds the `"FlashpaperIcon/1 ..."` PNG `tEXt` `"Description"` chunk.
     *
     * - For [GroupIconMark.Members], draws Apple's privacy-safe neutral silhouette placeholder
     *   (never embeds member faces in the shared PNG asset).
     * - For [GroupIconMark.Symbol] and [GroupIconMark.Emoji], fills Apple's fixed sRGB tint,
     *   overlays the 3-stop vertical gloss gradient (`white@16% -> clear -> black@25%`), and
     *   centers the white vector symbol or emoji at `(256, 202)` (tile) or `(256, 256)` (thumbnail).
     * - Falls back cleanly to a pure-JVM solid PNG when invoked under plain JVM unit tests.
     */
    fun renderGroupIconPng(
        spec: GroupIconSpec,
        sizePx: Int = DEFAULT_ICON_SIZE_PX,
        thumbnail: Boolean = false,
    ): ByteArray {
        require(sizePx in 1..2048) { "sizePx must be between 1 and 2048." }
        val baseColor = if (spec.mark is GroupIconMark.Members) {
            COLOR_MEMBERS_TILE_ARGB
        } else {
            appleTintArgb(spec.tint)
        }

        val renderedPng: ByteArray? = renderWithAndroidBitmap(spec, sizePx, thumbnail)
        val basePng = if (renderedPng != null && hasPngSignature(renderedPng)) {
            renderedPng
        } else {
            createMinimalSolidPng(sizePx, sizePx, baseColor)
        }
        return encodeGroupIconMetadataIntoPng(basePng, spec)
    }

    private fun renderWithAndroidBitmap(
        spec: GroupIconSpec,
        sizePx: Int,
        thumbnail: Boolean,
    ): ByteArray? = runCatching {
        val bitmap: Bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val size = sizePx.toFloat()

            if (spec.mark is GroupIconMark.Members) {
                drawPrivacySafeMembersPlaceholder(canvas, size, thumbnail)
            } else {
                drawTintedBackdrop(canvas, size, appleTintArgb(spec.tint))
                val cx = size * 0.5f
                val cy = if (thumbnail) size * 0.5f else size * (202f / 512f)
                when (val mark = spec.mark) {
                    is GroupIconMark.Symbol -> {
                        val maxW = size * (258f / 512f)
                        val maxH = size * (214f / 512f)
                        drawCuratedSymbol(canvas, mark.symbolId, cx, cy, maxW, maxH)
                    }
                    is GroupIconMark.Emoji -> {
                        drawCenteredEmoji(canvas, mark.emoji, cx, cy, size * (222f / 512f))
                    }
                    is GroupIconMark.Members, is GroupIconMark.CustomPhoto -> Unit
                }
            }

            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (ok && out.size() >= PNG_SIGNATURE.size) out.toByteArray() else null
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()

    private fun drawTintedBackdrop(canvas: Canvas, size: Float, tintArgb: Int) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tintArgb
        }
        canvas.drawRect(0f, 0f, size, size, bgPaint)

        val gradientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f,
                0f,
                0f,
                size,
                intArrayOf(COLOR_GLOSS_TOP_ARGB, COLOR_TRANSPARENT_ARGB, COLOR_GLOSS_BOTTOM_ARGB),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, size, size, gradientPaint)
    }

    private fun drawPrivacySafeMembersPlaceholder(canvas: Canvas, size: Float, thumbnail: Boolean) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_MEMBERS_BG_ARGB
        }
        canvas.drawRect(0f, 0f, size, size, bgPaint)

        val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_MEMBERS_TILE_ARGB
        }
        canvas.drawRect(0f, 0f, size, size, tilePaint)

        val cx = size * 0.5f
        val cy = size * 0.5f * (if (thumbnail) 1f else 0.83f)
        drawCuratedSymbol(canvas, "person.2.fill", cx, cy, size * 0.48f, size * 0.36f)

        if (!thumbnail) {
            val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    size * 0.58f,
                    0f,
                    size,
                    intArrayOf(COLOR_TRANSPARENT_ARGB, COLOR_SCRIM_BOTTOM_ARGB),
                    null,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, size * 0.58f, size, size, scrimPaint)
        }
    }

    private fun drawCenteredEmoji(canvas: Canvas, emoji: String, cx: Float, cy: Float, textSizePx: Float) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = textSizePx
            typeface = Typeface.DEFAULT
            color = COLOR_WHITE_ARGB
        }
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(emoji, cx, baseline, textPaint)
    }

    private fun drawCuratedSymbol(
        canvas: Canvas,
        symbolId: String,
        cx: Float,
        cy: Float,
        maxW: Float,
        maxH: Float,
    ) {
        val side = min(maxW, maxH)
        val half = side * 0.5f
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_WHITE_ARGB
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = COLOR_WHITE_ARGB
            strokeWidth = side * 0.085f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        when (symbolId) {
            "heart.fill" -> {
                val path = Path().apply {
                    moveTo(cx, cy + half * 0.82f)
                    cubicTo(cx - half * 1.08f, cy + half * 0.16f, cx - half * 1.02f, cy - half * 0.88f, cx, cy - half * 0.28f)
                    cubicTo(cx + half * 1.02f, cy - half * 0.88f, cx + half * 1.08f, cy + half * 0.16f, cx, cy + half * 0.82f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "star.fill" -> {
                val path = Path()
                val outerR = half * 0.96f
                val innerR = outerR * 0.40f
                for (i in 0 until 10) {
                    val angle = -PI / 2.0 + i * PI / 5.0
                    val r = if (i % 2 == 0) outerR else innerR
                    val x = cx + (r * cos(angle)).toFloat()
                    val y = cy + (r * sin(angle)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                canvas.drawPath(path, fillPaint)
            }
            "flame.fill" -> {
                val path = Path().apply {
                    moveTo(cx + half * 0.06f, cy - half * 0.92f)
                    cubicTo(cx + half * 0.62f, cy - half * 0.35f, cx + half * 0.82f, cy + half * 0.10f, cx + half * 0.62f, cy + half * 0.56f)
                    cubicTo(cx + half * 0.44f, cy + half * 0.94f, cx - half * 0.46f, cy + half * 0.94f, cx - half * 0.64f, cy + half * 0.52f)
                    cubicTo(cx - half * 0.80f, cy + half * 0.12f, cx - half * 0.50f, cy - half * 0.24f, cx - half * 0.24f, cy - half * 0.42f)
                    cubicTo(cx - half * 0.24f, cy - half * 0.12f, cx - half * 0.08f, cy - half * 0.02f, cx - half * 0.04f, cy - half * 0.20f)
                    cubicTo(cx - half * 0.02f, cy - half * 0.52f, cx + half * 0.02f, cy - half * 0.72f, cx + half * 0.06f, cy - half * 0.92f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "bolt.fill" -> {
                val path = Path().apply {
                    moveTo(cx + half * 0.18f, cy - half * 0.94f)
                    lineTo(cx - half * 0.62f, cy + half * 0.10f)
                    lineTo(cx - half * 0.04f, cy + half * 0.10f)
                    lineTo(cx - half * 0.22f, cy + half * 0.94f)
                    lineTo(cx + half * 0.62f, cy - half * 0.14f)
                    lineTo(cx + half * 0.04f, cy - half * 0.14f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "house.fill" -> {
                val path = Path().apply {
                    moveTo(cx, cy - half * 0.88f)
                    lineTo(cx + half * 0.92f, cy - half * 0.06f)
                    lineTo(cx + half * 0.68f, cy - half * 0.06f)
                    lineTo(cx + half * 0.68f, cy + half * 0.82f)
                    lineTo(cx - half * 0.68f, cy + half * 0.82f)
                    lineTo(cx - half * 0.68f, cy - half * 0.06f)
                    lineTo(cx - half * 0.92f, cy - half * 0.06f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "airplane" -> {
                val path = Path().apply {
                    moveTo(cx + half * 0.92f, cy)
                    lineTo(cx + half * 0.30f, cy - half * 0.14f)
                    lineTo(cx - half * 0.18f, cy - half * 0.88f)
                    lineTo(cx - half * 0.40f, cy - half * 0.88f)
                    lineTo(cx - half * 0.12f, cy - half * 0.14f)
                    lineTo(cx - half * 0.62f, cy - half * 0.10f)
                    lineTo(cx - half * 0.84f, cy - half * 0.40f)
                    lineTo(cx - half * 0.96f, cy - half * 0.40f)
                    lineTo(cx - half * 0.80f, cy)
                    lineTo(cx - half * 0.96f, cy + half * 0.40f)
                    lineTo(cx - half * 0.84f, cy + half * 0.40f)
                    lineTo(cx - half * 0.62f, cy + half * 0.10f)
                    lineTo(cx - half * 0.12f, cy + half * 0.14f)
                    lineTo(cx - half * 0.40f, cy + half * 0.88f)
                    lineTo(cx - half * 0.18f, cy + half * 0.88f)
                    lineTo(cx + half * 0.30f, cy + half * 0.14f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "music.note" -> {
                val headRect = RectF(cx - half * 0.56f, cy + half * 0.24f, cx + half * 0.06f, cy + half * 0.78f)
                canvas.drawOval(headRect, fillPaint)
                val stemX = cx + half * 0.02f
                val stemPath = Path().apply {
                    moveTo(stemX, cy + half * 0.46f)
                    lineTo(stemX, cy - half * 0.80f)
                    cubicTo(stemX + half * 0.54f, cy - half * 0.66f, stemX + half * 0.56f, cy - half * 0.20f, stemX + half * 0.24f, cy + half * 0.02f)
                }
                canvas.drawPath(stemPath, strokePaint)
            }
            "gamecontroller.fill" -> {
                val body = RectF(cx - half * 0.94f, cy - half * 0.46f, cx + half * 0.94f, cy + half * 0.48f)
                canvas.drawRoundRect(body, half * 0.44f, half * 0.44f, fillPaint)
                val leftGrip = RectF(cx - half * 0.96f, cy - half * 0.02f, cx - half * 0.38f, cy + half * 0.72f)
                val rightGrip = RectF(cx + half * 0.38f, cy - half * 0.02f, cx + half * 0.96f, cy + half * 0.72f)
                canvas.drawOval(leftGrip, fillPaint)
                canvas.drawOval(rightGrip, fillPaint)
            }
            "cup.and.saucer.fill" -> {
                val cup = RectF(cx - half * 0.72f, cy - half * 0.56f, cx + half * 0.42f, cy + half * 0.42f)
                canvas.drawRoundRect(cup, half * 0.18f, half * 0.18f, fillPaint)
                val handle = RectF(cx + half * 0.32f, cy - half * 0.36f, cx + half * 0.78f, cy + half * 0.18f)
                canvas.drawArc(handle, -90f, 180f, false, strokePaint)
                val saucer = RectF(cx - half * 0.88f, cy + half * 0.52f, cx + half * 0.70f, cy + half * 0.72f)
                canvas.drawRoundRect(saucer, half * 0.10f, half * 0.10f, fillPaint)
            }
            "pawprint.fill" -> {
                val mainPad = RectF(cx - half * 0.48f, cy - half * 0.04f, cx + half * 0.48f, cy + half * 0.78f)
                canvas.drawOval(mainPad, fillPaint)
                val toeR = half * 0.21f
                canvas.drawCircle(cx - half * 0.62f, cy - half * 0.16f, toeR, fillPaint)
                canvas.drawCircle(cx - half * 0.24f, cy - half * 0.54f, toeR, fillPaint)
                canvas.drawCircle(cx + half * 0.24f, cy - half * 0.54f, toeR, fillPaint)
                canvas.drawCircle(cx + half * 0.62f, cy - half * 0.16f, toeR, fillPaint)
            }
            else -> {
                // Default "person.2.fill" dual-person silhouette
                val frontHeadR = half * 0.30f
                val frontX = cx - half * 0.18f
                canvas.drawCircle(frontX, cy - half * 0.36f, frontHeadR, fillPaint)
                val frontBody = RectF(frontX - half * 0.58f, cy + half * 0.04f, frontX + half * 0.58f, cy + half * 0.94f)
                canvas.drawArc(frontBody, 180f, 180f, true, fillPaint)

                val backHeadR = half * 0.24f
                val backX = cx + half * 0.44f
                canvas.drawCircle(backX, cy - half * 0.28f, backHeadR, fillPaint)
                val backBody = RectF(backX - half * 0.44f, cy + half * 0.08f, backX + half * 0.44f, cy + half * 0.82f)
                canvas.drawArc(backBody, 180f, 180f, true, fillPaint)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal PNG & Unicode Helpers
    // -------------------------------------------------------------------------

    private fun hasPngSignature(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_SIGNATURE.size) return false
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    private fun validatePngKeyword(keyword: String) {
        require(keyword.length in 1..79) { "PNG tEXt keyword must be 1..79 bytes." }
        require(!keyword.startsWith(' ') && !keyword.endsWith(' ')) {
            "PNG tEXt keyword must not have leading or trailing spaces."
        }
        for (ch in keyword) {
            val code = ch.code
            require(code in 0x20..0x7E || code in 0xA1..0xFF) {
                "PNG tEXt keyword contains invalid Latin-1 character: U+${code.toString(16)}"
            }
        }
    }

    private fun buildPngChunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
        require(typeBytes.size == 4) { "PNG chunk type must be 4 bytes." }
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()

        val buffer = ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(data.size)
        buffer.put(typeBytes)
        buffer.put(data)
        buffer.putInt(crc)
        return buffer.array()
    }

    fun computePngChunkCrc(bytes: ByteArray, offset: Int, length: Int): Int =
        CRC32().apply { update(bytes, offset, length) }.value.toInt()

    private fun extractChunkKeyword(bytes: ByteArray, dataStart: Int, dataLen: Int): String? {
        val nulIdx = findByte(bytes, dataStart, dataStart + dataLen, 0)
        if (nulIdx <= dataStart) return null
        return String(bytes, dataStart, nulIdx - dataStart, StandardCharsets.ISO_8859_1)
    }

    private fun decodeTextChunk(bytes: ByteArray, dataStart: Int, dataLen: Int, keyword: String): String? {
        val nulIdx = findByte(bytes, dataStart, dataStart + dataLen, 0)
        if (nulIdx <= dataStart) return null
        val chunkKeyword = String(bytes, dataStart, nulIdx - dataStart, StandardCharsets.ISO_8859_1)
        if (chunkKeyword != keyword) return null
        val textStart = nulIdx + 1
        val textLen = (dataStart + dataLen) - textStart
        if (textLen < 0) return null
        return String(bytes, textStart, textLen, StandardCharsets.ISO_8859_1)
    }

    private fun decodeCompressedTextChunk(bytes: ByteArray, dataStart: Int, dataLen: Int, keyword: String): String? {
        val end = dataStart + dataLen
        val nulIdx = findByte(bytes, dataStart, end, 0)
        if (nulIdx <= dataStart || nulIdx + 2 > end) return null
        val chunkKeyword = String(bytes, dataStart, nulIdx - dataStart, StandardCharsets.ISO_8859_1)
        if (chunkKeyword != keyword) return null
        val compressionMethod = bytes[nulIdx + 1].toInt() and 0xFF
        if (compressionMethod != 0) return null
        val compressedStart = nulIdx + 2
        val inflated = inflateZlib(bytes, compressedStart, end - compressedStart) ?: return null
        return String(inflated, StandardCharsets.ISO_8859_1)
    }

    private fun decodeInternationalTextChunk(bytes: ByteArray, dataStart: Int, dataLen: Int, keyword: String): String? {
        val end = dataStart + dataLen
        val nul1 = findByte(bytes, dataStart, end, 0)
        if (nul1 <= dataStart || nul1 + 3 > end) return null
        val chunkKeyword = String(bytes, dataStart, nul1 - dataStart, StandardCharsets.ISO_8859_1)
        if (chunkKeyword != keyword) return null

        val compressionFlag = bytes[nul1 + 1].toInt() and 0xFF
        val compressionMethod = bytes[nul1 + 2].toInt() and 0xFF
        val langStart = nul1 + 3
        val nul2 = findByte(bytes, langStart, end, 0)
        if (nul2 < 0) return null
        val translatedStart = nul2 + 1
        val nul3 = findByte(bytes, translatedStart, end, 0)
        if (nul3 < 0) return null

        val textStart = nul3 + 1
        val textLen = end - textStart
        if (textLen < 0) return null

        return when (compressionFlag) {
            0 -> String(bytes, textStart, textLen, StandardCharsets.UTF_8)
            1 -> {
                if (compressionMethod != 0) return null
                val inflated = inflateZlib(bytes, textStart, textLen) ?: return null
                String(inflated, StandardCharsets.UTF_8)
            }
            else -> null
        }
    }

    private fun deflateZlib(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) out.write(buf, 0, count) else break
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateZlib(data: ByteArray, offset: Int, length: Int): ByteArray? {
        if (length <= 0) return ByteArray(0)
        val inflater = Inflater()
        return try {
            inflater.setInput(data, offset, length)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                total += count
                if (total > 256 * 1024) return null // Guard against zip bombs
                out.write(buf, 0, count)
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun findByte(bytes: ByteArray, start: Int, end: Int, target: Byte): Int {
        for (i in start until end) {
            if (bytes[i] == target) return i
        }
        return -1
    }

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)

    private fun readInt32BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun isSingleGraphemeCluster(value: String): Boolean {
        val iterator = runCatching { BreakIterator.getCharacterInstance(Locale.ROOT) }.getOrNull()
            ?: return true
        iterator.setText(value)
        if (iterator.first() != 0) return false
        return iterator.next() == value.length && iterator.next() == BreakIterator.DONE
    }

    private fun extractCodePoints(value: String): IntArray {
        val count = value.codePointCount(0, value.length)
        val result = IntArray(count)
        var i = 0
        var outIdx = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            result[outIdx++] = cp
            i += Character.charCount(cp)
        }
        return result
    }

    private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

    private fun isSkinToneModifier(cp: Int): Boolean = cp in 0x1F3FB..0x1F3FF

    private fun isEmojiBaseCodePoint(cp: Int): Boolean {
        if (cp == 0x0023 || cp == 0x002A || cp in 0x0030..0x0039) return true
        return isNonAsciiEmojiBase(cp)
    }

    private fun isNonAsciiEmojiBase(cp: Int): Boolean {
        if (isSkinToneModifier(cp)) return false
        return when (cp) {
            0x00A9, 0x00AE,
            0x203C, 0x2049, 0x2122, 0x2139,
            in 0x2194..0x2199, 0x21A9, 0x21AA,
            0x231A, 0x231B, 0x2328, 0x23CF,
            in 0x23E9..0x23F3, in 0x23F8..0x23FA,
            0x24C2, 0x25AA, 0x25AB, 0x25B6, 0x25C0,
            in 0x25FB..0x25FE,
            in 0x2600..0x27BF,
            0x2934, 0x2935,
            in 0x2B05..0x2B07, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55,
            0x3030, 0x303D, 0x3297, 0x3299,
            in 0x1F000..0x1FAFF,
            -> true
            else -> false
        }
    }
}
