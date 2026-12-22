package com.joeblau.flashpaper.core.pairing

import android.graphics.Bitmap
import android.graphics.Color
import android.nfc.Tag
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Compact UTF-8 JSON payload served by [FlashpaperNfcHceService] and parsed by [NfcPairingReader]
 * when two non-UWB Android phones tap together via NFC ISO-DEP.
 */
@Serializable
data class NfcInvitePayload(
    val version: Int = PROTOCOL_VERSION,
    val inviteUrl: String,
    val groupName: String,
    val hostName: String,
) {
    companion object {
        const val PROTOCOL_VERSION: Int = 1
    }
}

/**
 * Result of processing a single ISO 7816-4 command APDU in [FlashpaperNfcProtocol].
 */
data class ApduProcessResult(
    val response: ByteArray,
    val isAidSelected: Boolean,
    val completedFullRead: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ApduProcessResult) return false
        return response.contentEquals(other.response) &&
            isAidSelected == other.isAidSelected &&
            completedFullRead == other.completedFullRead
    }

    override fun hashCode(): Int {
        var result = response.contentHashCode()
        result = 31 * result + isAidSelected.hashCode()
        result = 31 * result + completedFullRead.hashCode()
        return result
    }
}

/**
 * Pure ISO 7816-4 APDU protocol engine for Flashpaper NFC Host Card Emulation (HCE).
 *
 * Uses proprietary AID `F0464C4153485041504552` (`0xF0` + ASCII `"FLASHPAPER"`):
 * 1. Reader sends `SELECT AID` (`00 A4 04 00 0B F0464C4153485041504552 00`).
 * 2. Host verifies AID and active offer, replying `90 00` (or `69 85` if not currently sharing).
 * 3. Reader sends `READ BINARY` (`00 B0 <offsetHi> <offsetLo> <Le>`) to stream UTF-8 [NfcInvitePayload] JSON.
 */
object FlashpaperNfcProtocol {
    const val AID_HEX: String = "F0464C4153485041504552"
    val AID_BYTES: ByteArray = hexToBytes(AID_HEX)

    const val CLA_STANDARD: Byte = 0x00
    const val INS_SELECT: Byte = 0xA4.toByte()
    const val INS_READ_BINARY: Byte = 0xB0.toByte()
    const val P1_SELECT_BY_NAME: Byte = 0x04
    const val P2_SELECT_FIRST: Byte = 0x00

    const val DEFAULT_MAX_CHUNK_BYTES: Int = 220
    const val MAX_TOTAL_PAYLOAD_BYTES: Int = 4096

    val SW_OK: ByteArray = byteArrayOf(0x90.toByte(), 0x00.toByte())
    val SW_WRONG_LENGTH: ByteArray = byteArrayOf(0x67.toByte(), 0x00.toByte())
    val SW_CONDITIONS_NOT_SATISFIED: ByteArray = byteArrayOf(0x69.toByte(), 0x85.toByte())
    val SW_FILE_NOT_FOUND: ByteArray = byteArrayOf(0x6A.toByte(), 0x82.toByte())
    val SW_WRONG_P1_P2: ByteArray = byteArrayOf(0x6A.toByte(), 0x86.toByte())
    val SW_INS_NOT_SUPPORTED: ByteArray = byteArrayOf(0x6D.toByte(), 0x00.toByte())
    val SW_CLA_NOT_SUPPORTED: ByteArray = byteArrayOf(0x6E.toByte(), 0x00.toByte())

    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun buildSelectAidApdu(aid: ByteArray = AID_BYTES): ByteArray {
        require(aid.size in 5..16) { "ISO 7816-4 AID length must be 5..16 bytes, got ${aid.size}" }
        val apdu = ByteArray(6 + aid.size)
        apdu[0] = CLA_STANDARD
        apdu[1] = INS_SELECT
        apdu[2] = P1_SELECT_BY_NAME
        apdu[3] = P2_SELECT_FIRST
        apdu[4] = aid.size.toByte()
        aid.copyInto(apdu, destinationOffset = 5)
        apdu[5 + aid.size] = 0x00 // Le = up to 256 bytes
        return apdu
    }

    fun buildReadBinaryApdu(offset: Int = 0, maxLength: Int = DEFAULT_MAX_CHUNK_BYTES): ByteArray {
        require(offset in 0..0x7FFF) { "READ BINARY offset must be in 0..32767, got $offset" }
        require(maxLength in 0..256) { "READ BINARY Le must be in 0..256, got $maxLength" }
        val p1 = ((offset ushr 8) and 0x7F).toByte()
        val p2 = (offset and 0xFF).toByte()
        val le = (if (maxLength == 256) 0 else maxLength).toByte()
        return byteArrayOf(CLA_STANDARD, INS_READ_BINARY, p1, p2, le)
    }

    fun encodePayload(payload: NfcInvitePayload): ByteArray {
        require(PairingQrCodec.isValidInviteUrl(payload.inviteUrl)) {
            "Refusing to encode invalid Flashpaper invite URL for NFC pairing"
        }
        return json.encodeToString(NfcInvitePayload.serializer(), payload).encodeToByteArray()
    }

    fun decodePayload(bytes: ByteArray): NfcInvitePayload {
        val payload = json.decodeFromString(NfcInvitePayload.serializer(), bytes.decodeToString())
        require(PairingQrCodec.isValidInviteUrl(payload.inviteUrl)) {
            "Decoded NFC payload contains invalid Flashpaper invite URL"
        }
        return payload
    }

    fun isSuccessResponse(response: ByteArray): Boolean =
        response.size >= 2 &&
            response[response.size - 2] == SW_OK[0] &&
            response[response.size - 1] == SW_OK[1]

    fun extractResponseData(response: ByteArray): ByteArray? =
        if (!isSuccessResponse(response)) null else response.copyOfRange(0, response.size - 2)

    fun processApdu(
        commandApdu: ByteArray?,
        currentlySelected: Boolean,
        activePayload: NfcInvitePayload?,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
    ): ApduProcessResult {
        if (commandApdu == null || commandApdu.size < 4) {
            return ApduProcessResult(SW_WRONG_LENGTH.copyOf(), currentlySelected)
        }

        val cla = commandApdu[0]
        if (cla != CLA_STANDARD) {
            return ApduProcessResult(SW_CLA_NOT_SUPPORTED.copyOf(), currentlySelected)
        }

        val ins = commandApdu[1]
        val p1 = commandApdu[2]
        val p2 = commandApdu[3]

        return when (ins) {
            INS_SELECT -> handleSelect(commandApdu, p1, p2, activePayload)
            INS_READ_BINARY -> handleReadBinary(commandApdu, p1, p2, currentlySelected, activePayload, maxChunkBytes)
            else -> ApduProcessResult(SW_INS_NOT_SUPPORTED.copyOf(), currentlySelected)
        }
    }

    private fun handleSelect(
        apdu: ByteArray,
        p1: Byte,
        p2: Byte,
        activePayload: NfcInvitePayload?,
    ): ApduProcessResult {
        if (p1 != P1_SELECT_BY_NAME || p2 != P2_SELECT_FIRST) {
            return ApduProcessResult(SW_WRONG_P1_P2.copyOf(), isAidSelected = false)
        }
        if (apdu.size < 5) {
            return ApduProcessResult(SW_WRONG_LENGTH.copyOf(), isAidSelected = false)
        }
        val lc = apdu[4].toInt() and 0xFF
        val validLength = apdu.size == 5 + lc || apdu.size == 6 + lc
        if (!validLength) {
            return ApduProcessResult(SW_WRONG_LENGTH.copyOf(), isAidSelected = false)
        }

        val requestedAid = apdu.copyOfRange(5, 5 + lc)
        if (!requestedAid.contentEquals(AID_BYTES)) {
            return ApduProcessResult(SW_FILE_NOT_FOUND.copyOf(), isAidSelected = false)
        }

        if (activePayload == null || !PairingQrCodec.isValidInviteUrl(activePayload.inviteUrl)) {
            return ApduProcessResult(SW_CONDITIONS_NOT_SATISFIED.copyOf(), isAidSelected = false)
        }

        return ApduProcessResult(SW_OK.copyOf(), isAidSelected = true)
    }

    private fun handleReadBinary(
        apdu: ByteArray,
        p1: Byte,
        p2: Byte,
        currentlySelected: Boolean,
        activePayload: NfcInvitePayload?,
        maxChunkBytes: Int,
    ): ApduProcessResult {
        if (!currentlySelected || activePayload == null || !PairingQrCodec.isValidInviteUrl(activePayload.inviteUrl)) {
            return ApduProcessResult(SW_CONDITIONS_NOT_SATISFIED.copyOf(), isAidSelected = currentlySelected)
        }

        val offset = ((p1.toInt() and 0x7F) shl 8) or (p2.toInt() and 0xFF)
        val requestedLen = if (apdu.size >= 5) {
            val le = apdu[4].toInt() and 0xFF
            if (le == 0) 256 else le
        } else {
            maxChunkBytes
        }

        val payloadBytes = encodePayload(activePayload)
        if (offset > payloadBytes.size) {
            return ApduProcessResult(SW_WRONG_P1_P2.copyOf(), isAidSelected = true)
        }
        if (offset == payloadBytes.size) {
            return ApduProcessResult(SW_OK.copyOf(), isAidSelected = true, completedFullRead = false)
        }

        val effectiveMax = maxChunkBytes.coerceIn(1, 254)
        val chunkLen = minOf(requestedLen, effectiveMax, payloadBytes.size - offset)
        val response = ByteArray(chunkLen + 2)
        payloadBytes.copyInto(response, destinationOffset = 0, startIndex = offset, endIndex = offset + chunkLen)
        response[chunkLen] = SW_OK[0]
        response[chunkLen + 1] = SW_OK[1]

        val completed = (offset + chunkLen) >= payloadBytes.size
        return ApduProcessResult(response, isAidSelected = true, completedFullRead = completed)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { index ->
            val high = Character.digit(clean[index * 2], 16)
            val low = Character.digit(clean[index * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "Invalid hex character in '$clean'" }
            ((high shl 4) or low).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789ABCDEF"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}

internal class FlashpaperNfcReadSession {
    private var aidSelected = false
    private var selectedPayload: NfcInvitePayload? = null

    @Synchronized
    fun process(commandApdu: ByteArray?, activePayload: NfcInvitePayload?): ApduProcessResult {
        val isSelect = commandApdu?.getOrNull(1) == FlashpaperNfcProtocol.INS_SELECT
        if (!isSelect && aidSelected && activePayload == null) {
            reset()
            return ApduProcessResult(FlashpaperNfcProtocol.SW_CONDITIONS_NOT_SATISFIED.copyOf(), isAidSelected = false)
        }
        val result = FlashpaperNfcProtocol.processApdu(
            commandApdu = commandApdu,
            currentlySelected = aidSelected,
            activePayload = if (isSelect) activePayload else selectedPayload,
        )
        aidSelected = result.isAidSelected
        if (isSelect) selectedPayload = activePayload.takeIf { result.isAidSelected }
        if (!aidSelected) selectedPayload = null
        return result
    }

    @Synchronized
    fun reset() {
        aidSelected = false
        selectedPayload = null
    }
}

/**
 * Process-scoped thread-safe holder bridging [ProximityPairingCoordinator] (when sharing a group)
 * with Android's system-instantiated [FlashpaperNfcHceService].
 *
 * Cleared immediately when the Tap-to-Pair modal stops or switches to Join mode so invite URLs
 * are never served over NFC outside an active Share session.
 */
object FlashpaperNfcHceRegistry {
    private val activeOffer = AtomicReference<NfcInvitePayload?>(null)
    private val onOfferServed = AtomicReference<(() -> Unit)?>(null)

    fun publishActiveOffer(
        inviteUrl: String,
        groupName: String,
        hostName: String,
        onServed: (() -> Unit)? = null,
    ) {
        require(PairingQrCodec.isValidInviteUrl(inviteUrl)) {
            "Cannot publish invalid Flashpaper invite URL to NFC HCE registry"
        }
        activeOffer.set(
            NfcInvitePayload(
                inviteUrl = inviteUrl,
                groupName = groupName.trim().ifEmpty { "Flashpaper Group" },
                hostName = hostName.trim().ifEmpty { "Flashpaper User" },
            ),
        )
        onOfferServed.set(onServed)
    }

    fun currentOffer(): NfcInvitePayload? = activeOffer.get()

    fun clearActiveOffer() {
        activeOffer.set(null)
        onOfferServed.set(null)
    }

    internal fun notifyInviteServed() {
        onOfferServed.get()?.invoke()
    }
}

/**
 * Android NFC Host Card Emulation (HCE) responder for ISO-DEP AID `F0464C4153485041504552`.
 * Enables physical phone-to-phone Tap-to-Pair group invites on non-UWB Android devices.
 */
class FlashpaperNfcHceService : HostApduService() {
    private val readSession = FlashpaperNfcReadSession()

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val result = readSession.process(commandApdu, FlashpaperNfcHceRegistry.currentOffer())
        if (result.completedFullRead) {
            FlashpaperNfcHceRegistry.notifyInviteServed()
        }
        return result.response
    }

    override fun onDeactivated(reason: Int) {
        readSession.reset()
    }
}

/**
 * ISO-DEP reader used by a Joiner phone (via `NfcAdapter.enableReaderMode`) to fetch the
 * [NfcInvitePayload] from a Host phone running [FlashpaperNfcHceService].
 */
object NfcPairingReader {
    const val DEFAULT_TIMEOUT_MS: Int = 3_000

    fun readInvite(tag: Tag, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Result<NfcInvitePayload> {
        val isoDep = IsoDep.get(tag)
            ?: return Result.failure(IllegalArgumentException("NFC tag does not support ISO-DEP"))

        return try {
            isoDep.timeout = timeoutMs
            isoDep.connect()
            readFromTransceiver { apdu -> isoDep.transceive(apdu) }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { isoDep.close() }
        }
    }

    /**
     * Pure APDU exchange loop decoupled from Android [IsoDep] so the complete SELECT + chunked
     * READ BINARY handshake can be deterministically verified on the JVM.
     */
    fun readFromTransceiver(
        maxChunkBytes: Int = FlashpaperNfcProtocol.DEFAULT_MAX_CHUNK_BYTES,
        transceive: (ByteArray) -> ByteArray,
    ): Result<NfcInvitePayload> = runCatching {
        val selectResponse = transceive(FlashpaperNfcProtocol.buildSelectAidApdu())
        if (!FlashpaperNfcProtocol.isSuccessResponse(selectResponse)) {
            error("NFC SELECT AID rejected with status ${FlashpaperNfcProtocol.bytesToHex(selectResponse)}")
        }

        val chunkLimit = maxChunkBytes.coerceIn(1, 254)
        val buffer = ByteArrayOutputStream()
        var offset = 0

        while (offset < FlashpaperNfcProtocol.MAX_TOTAL_PAYLOAD_BYTES) {
            val readResponse = transceive(
                FlashpaperNfcProtocol.buildReadBinaryApdu(offset = offset, maxLength = chunkLimit),
            )
            val chunk = FlashpaperNfcProtocol.extractResponseData(readResponse)
                ?: error("NFC READ BINARY failed at offset $offset with status ${FlashpaperNfcProtocol.bytesToHex(readResponse)}")

            if (chunk.isEmpty()) break
            buffer.write(chunk)
            offset += chunk.size
            if (chunk.size < chunkLimit) break
        }

        if (buffer.size() == 0) {
            error("NFC host returned an empty pairing payload")
        }

        FlashpaperNfcProtocol.decodePayload(buffer.toByteArray())
    }
}

/**
 * QR code generator, decoder, and strict URL validator for Flashpaper group invite URLs
 * (`https://flashpaper.joeblau.com/invite/{token}`).
 */
object PairingQrCodec {
    const val DEFAULT_QR_SIZE_PX: Int = 512
    const val MIN_QR_SIZE_PX: Int = 64
    const val MAX_QR_SIZE_PX: Int = 2048

    private val TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{6,128}$")
    private val ACCEPTED_INVITE_HOSTS = Constants.ACCEPTED_INVITE_HOSTS.mapTo(HashSet()) { it.lowercase(Locale.US) }

    /**
     * Strictly validates that [rawUrl] is an HTTPS Flashpaper invite link
     * (`https://flashpaper.joeblau.com/invite/{token}`) with no phishing host, userinfo,
     * non-standard port, whitespace, or path traversal.
     */
    fun isValidInviteUrl(rawUrl: String): Boolean = extractInviteToken(rawUrl) != null

    /**
     * Extracts the validated invite token from [rawUrl], or returns `null` if invalid.
     */
    fun extractInviteToken(rawUrl: String): String? {
        if (rawUrl.isEmpty() || rawUrl.any { it.isWhitespace() || it.isISOControl() }) {
            return null
        }

        val uri = try {
            URI(rawUrl)
        } catch (_: Throwable) {
            return null
        }

        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.port != -1 || !uri.userInfo.isNullOrEmpty()) return null

        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host !in ACCEPTED_INVITE_HOSTS) return null

        val rawPath = uri.rawPath ?: return null
        if (!rawPath.startsWith(Constants.INVITE_PATH_PREFIX)) return null

        val token = rawPath.removePrefix(Constants.INVITE_PATH_PREFIX).trimEnd('/')
        if (token.isEmpty() || '/' in token || !TOKEN_REGEX.matches(token)) return null
        return token
    }

    /**
     * Builds a canonical `https://flashpaper.joeblau.com/invite/{token}` invite URL.
     */
    fun buildInviteUrl(token: String): String {
        val clean = token.trim()
        require(TOKEN_REGEX.matches(clean)) {
            "Invalid Flashpaper invite token"
        }
        return "https://${Constants.INVITE_HOST}${Constants.INVITE_PATH_PREFIX}$clean"
    }

    /**
     * Normalizes raw QR scanner output and returns the canonical invite URL if valid, else `null`.
     */
    fun parseScannedPayload(rawText: String): String? {
        val trimmed = rawText.trim()
        val token = extractInviteToken(trimmed) ?: return null
        return buildInviteUrl(token)
    }

    /**
     * Encodes a validated Flashpaper invite URL into a ZXing [BitMatrix].
     */
    fun encodeMatrix(
        inviteUrl: String,
        sizePx: Int = DEFAULT_QR_SIZE_PX,
        marginModules: Int = 2,
        normalizePayload: (String) -> String? = PairingQrCodec::parseScannedPayload,
    ): BitMatrix {
        val normalizedPayload = normalizePayload(inviteUrl)
        require(normalizedPayload != null) { "Invalid Flashpaper invite URL: $inviteUrl" }
        require(sizePx in MIN_QR_SIZE_PX..MAX_QR_SIZE_PX) {
            "QR sizePx must be in $MIN_QR_SIZE_PX..$MAX_QR_SIZE_PX, got $sizePx"
        }
        require(marginModules in 0..8) { "QR marginModules must be in 0..8, got $marginModules" }

        val hints = EnumMap<EncodeHintType, Any>(EncodeHintType::class.java).apply {
            put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M)
            put(EncodeHintType.CHARACTER_SET, "UTF-8")
            put(EncodeHintType.MARGIN, marginModules)
        }
        return QRCodeWriter().encode(normalizedPayload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    }

    /**
     * Converts a ZXing [BitMatrix] into row-major ARGB_8888 pixels (pure JVM testable).
     */
    fun matrixToArgbPixels(
        matrix: BitMatrix,
        foregroundColor: Int = 0xFF000000.toInt(),
        backgroundColor: Int = 0xFFFFFFFF.toInt(),
    ): IntArray {
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) foregroundColor else backgroundColor
            }
        }
        return pixels
    }

    /**
     * Encodes a validated Flashpaper invite URL directly into an Android [Bitmap] (`ARGB_8888`).
     */
    fun encodeBitmap(
        inviteUrl: String,
        sizePx: Int = DEFAULT_QR_SIZE_PX,
        foregroundColor: Int = Color.BLACK,
        backgroundColor: Int = Color.WHITE,
        marginModules: Int = 2,
        normalizePayload: (String) -> String? = PairingQrCodec::parseScannedPayload,
    ): Bitmap {
        val matrix = encodeMatrix(
            inviteUrl = inviteUrl,
            sizePx = sizePx,
            marginModules = marginModules,
            normalizePayload = normalizePayload,
        )
        val pixels = matrixToArgbPixels(
            matrix = matrix,
            foregroundColor = foregroundColor,
            backgroundColor = backgroundColor,
        )
        return Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
        }
    }

    /**
     * Decodes an ARGB pixel buffer containing a QR code and returns the validated Flashpaper
     * invite URL, or `null` if no valid Flashpaper invite QR code was found.
     */
    fun decodePixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        normalizePayload: (String) -> String? = PairingQrCodec::parseScannedPayload,
    ): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
            put(DecodeHintType.TRY_HARDER, true)
            put(DecodeHintType.CHARACTER_SET, "UTF-8")
        }
        return try {
            val decodedText = QRCodeReader().decode(binaryBitmap, hints).text
            normalizePayload(decodedText)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Decodes an Android [Bitmap] containing a QR code into a validated Flashpaper invite URL.
     */
    fun decodeBitmap(
        bitmap: Bitmap,
        normalizePayload: (String) -> String? = PairingQrCodec::parseScannedPayload,
    ): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return decodePixels(
            pixels = pixels,
            width = width,
            height = height,
            normalizePayload = normalizePayload,
        )
    }
}
