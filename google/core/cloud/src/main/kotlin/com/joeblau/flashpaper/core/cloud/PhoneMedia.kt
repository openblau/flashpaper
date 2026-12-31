package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER
import com.joeblau.flashpaper.core.model.senderDisplayName
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun normalizeDriveEmail(raw: String?): String? {
    val trimmed = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
    val bytes = trimmed.encodeToByteArray()
    if (bytes.size !in 3..128) return null
    if ('@' !in trimmed) return null
    if (trimmed.any { it.isWhitespace() || Character.isISOControl(it) }) return null
    return trimmed
}

internal fun isValidDriveFileId(id: String): Boolean {
    if (id.length !in 1..128) return false
    return id.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-' }
}

internal fun canonicalTransferId(id: String): String = id.lowercase(Locale.ROOT)
internal fun canonicalTransferId(id: UUID): String = id.toString().lowercase(Locale.ROOT)

internal fun clampUtf8(value: String, limit: Int): String {
    val bytes = value.encodeToByteArray()
    if (bytes.size <= limit) return value.trim()
    var end = limit
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.decodeToString(startIndex = 0, endIndex = end).trim()
}

private fun defaultMonotonicClockMs(): Long =
    if (Build.VERSION.SDK_INT > 0) SystemClock.elapsedRealtime() else System.nanoTime() / 1_000_000L

/** Members who are not the owner never address each other as one. */
private val PhoneMembership.leadsToOwner: Boolean get() = !owned && !coMember

/**
 * Shared wire format with iOS `PhoneMedia.swift` (`FPD0`).
 * Announces the sender's verified Google Drive reader email and optional display name
 * inside the authenticated `PeerChannel` push box.
 */
internal data class PeerDriveInfo(
    val email: String,
    val displayName: String = "",
    val sentAt: Long = System.currentTimeMillis() / 1000,
    val id: UUID = UUID.randomUUID(),
) {
    fun encode(): ByteArray {
        val normalized = requireNotNull(normalizeDriveEmail(email))
        val cleanName = clampUtf8(FlashPreview.from(displayName, 1).sender, 64)
        val emailBytes = normalized.encodeToByteArray()
        val nameBytes = cleanName.encodeToByteArray()
        require(emailBytes.size in 3..128 && nameBytes.size <= 64)
        return ByteBuffer.allocate(30 + emailBytes.size + nameBytes.size)
            .putInt(MAGIC)
            .putLong(sentAt)
            .putLong(id.mostSignificantBits)
            .putLong(id.leastSignificantBits)
            .put(emailBytes.size.toByte())
            .put(emailBytes)
            .put(nameBytes.size.toByte())
            .put(nameBytes)
            .array()
    }

    companion object {
        const val MAGIC: Int = 0x46504430 // "FPD0"

        fun isPacket(bytes: ByteArray): Boolean =
            bytes.size >= 30 && ByteBuffer.wrap(bytes, 0, 4).int == MAGIC

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis() / 1000): PeerDriveInfo {
            require(data.size >= 30)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == MAGIC)
            val sentAt = buf.long
            require(PeerPacketClock.isValidSeconds(sentAt, now))
            val id = UUID(buf.long, buf.long)
            val emailLen = buf.get().toInt() and 0xFF
            require(emailLen in 3..128 && data.size >= 30 + emailLen)
            val rawEmail = ByteArray(emailLen).also { buf.get(it) }.decodeToString(throwOnInvalidSequence = true)
            val normalized = requireNotNull(normalizeDriveEmail(rawEmail))
            require(normalized == rawEmail)
            val nameLen = buf.get().toInt() and 0xFF
            require(nameLen <= 64 && buf.remaining() == nameLen)
            val rawName = ByteArray(nameLen).also { buf.get(it) }.decodeToString(throwOnInvalidSequence = true)
            val cleanName = clampUtf8(FlashPreview.from(rawName, 1).sender, 64)
            return PeerDriveInfo(email = normalized, displayName = cleanName, sentAt = sentAt, id = id)
        }
    }
}

/**
 * Shared wire format with iOS `PhoneMedia.swift` (`FPD1`).
 * Carries the storage ID and fresh 32-byte ChaCha20-Poly1305 content key for an
 * encrypted photo/video stored in iCloud or Google Drive. Zero media transits Flashpaper servers.
 */
internal data class PeerDriveMedia(
    val type: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: UUID,
    val sent: Long,
    val size: Int,
    val contentKey: ByteArray,
    val fileId: String,
    val senderName: String = "",
) {
    val isVideo: Boolean get() = type == 3 || type == 4
    val blobAAD: ByteArray get() = blobAAD(group = group, type = type, id = id, size = size)

    fun matches(row: PhoneMembership, inbound: Boolean): Boolean =
        row.group.equals(group, ignoreCase = true) &&
            row.generation == generation &&
            row.state == MEMBER &&
            if (row.coMember) !toOwner else (row.owned == toOwner) == inbound

    fun forwardingTargets(sender: PhoneMembership, members: List<PhoneMembership>): List<PhoneMembership> {
        if (!sender.owned || !matches(sender, true)) return emptyList()
        val cutoff = if (sent <= Long.MAX_VALUE - DAY_MS) sent + DAY_MS else Long.MAX_VALUE
        return members.filter {
            it.owned && it.peer != sender.peer && it.group.equals(group, ignoreCase = true) &&
                it.state == MEMBER && it.generation <= cutoff
        }
    }

    fun encode(): ByteArray {
        val fileBytes = fileId.encodeToByteArray()
        val cleanSender = clampUtf8(FlashPreview.from(senderName, type).sender, 64)
        val senderBytes = cleanSender.encodeToByteArray()
        require(
            type in 1..4 &&
                generation in 1L..PhoneMembership.MAX_GENERATION &&
                size in 1..MAX_SIZE &&
                contentKey.size == PublicKeyCryptography.KEY_SIZE_BYTES &&
                fileBytes.size in 1..128 &&
                isValidDriveFileId(fileId) &&
                senderBytes.size <= 64,
        )
        val g = UUID.fromString(group)
        return ByteBuffer.allocate(92 + fileBytes.size + senderBytes.size)
            .putInt(MAGIC)
            .put(type.toByte())
            .putLong(g.mostSignificantBits)
            .putLong(g.leastSignificantBits)
            .putLong(generation)
            .put(if (toOwner) 1 else 0)
            .putLong(id.mostSignificantBits)
            .putLong(id.leastSignificantBits)
            .putLong(sent)
            .putInt(size)
            .put(contentKey)
            .put(fileBytes.size.toByte())
            .put(fileBytes)
            .put(senderBytes.size.toByte())
            .put(senderBytes)
            .array()
    }

    fun open(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size == size + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES)
        val plain = PublicKeyCryptography.openSymmetric(ciphertext, contentKey, additionalData = blobAAD)
        require(plain.size == size)
        return plain
    }

    fun openFileToFile(ciphertextFile: File, plaintextFile: File) {
        val expectedCipherSize = size.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES
        require(ciphertextFile.isFile && ciphertextFile.length() == expectedCipherSize) {
            "Ciphertext length mismatch: expected $expectedCipherSize, got ${ciphertextFile.length()}."
        }
        val plainSize = PublicKeyCryptography.openSymmetricFileToFile(
            inputFile = ciphertextFile,
            destinationFile = plaintextFile,
            symmetricKey = contentKey,
            additionalData = blobAAD,
        )
        require(plainSize == size.toLong()) {
            "Plaintext length mismatch: expected $size, got $plainSize."
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerDriveMedia) return false
        return type == other.type &&
            group.equals(other.group, ignoreCase = true) &&
            generation == other.generation &&
            toOwner == other.toOwner &&
            id == other.id &&
            sent == other.sent &&
            size == other.size &&
            contentKey.contentEquals(other.contentKey) &&
            fileId == other.fileId &&
            senderName == other.senderName
    }

    override fun hashCode(): Int {
        var result = type
        result = 31 * result + group.lowercase(Locale.ROOT).hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + toOwner.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + sent.hashCode()
        result = 31 * result + size
        result = 31 * result + contentKey.contentHashCode()
        result = 31 * result + fileId.hashCode()
        result = 31 * result + senderName.hashCode()
        return result
    }

    companion object {
        const val MAGIC: Int = 0x46504431 // "FPD1"
        const val MAX_SIZE: Int = 64 * 1024 * 1024
        const val DAY_MS: Long = 86_400_000L
        val EXTENSIONS: List<String> = listOf("", "jpg", "heic", "mp4", "mov")
        private val AAD_PREFIX = "Flashpaper/drive-media/v1\u0000".encodeToByteArray()

        fun isPacket(bytes: ByteArray): Boolean =
            bytes.size >= 92 && ByteBuffer.wrap(bytes, 0, 4).int == MAGIC

        fun blobAAD(group: String, type: Int, id: UUID, size: Int): ByteArray {
            val g = UUID.fromString(group)
            return ByteBuffer.allocate(AAD_PREFIX.size + 16 + 1 + 16 + 4)
                .put(AAD_PREFIX)
                .putLong(g.mostSignificantBits)
                .putLong(g.leastSignificantBits)
                .put(type.toByte())
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .putInt(size)
                .array()
        }

        fun seal(plaintext: ByteArray, group: String, type: Int, id: UUID): Pair<ByteArray, ByteArray> {
            val key = PublicKeyCryptography.generateSymmetricKey()
            val aad = blobAAD(group = group, type = type, id = id, size = plaintext.size)
            val ciphertext = PublicKeyCryptography.sealSymmetric(plaintext, key, additionalData = aad)
            return ciphertext to key
        }

        fun sealFile(plaintextFile: File, ciphertextFile: File, group: String, type: Int, id: UUID): ByteArray {
            val length = plaintextFile.length()
            require(plaintextFile.isFile && length in 1L..MAX_SIZE.toLong())
            val key = PublicKeyCryptography.generateSymmetricKey()
            val aad = blobAAD(group = group, type = type, id = id, size = length.toInt())
            PublicKeyCryptography.sealSymmetricFileToFile(
                inputFile = plaintextFile,
                outputFile = ciphertextFile,
                symmetricKey = key,
                additionalData = aad,
            )
            return key
        }

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis()): PeerDriveMedia {
            require(data.size >= 92)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == MAGIC)
            val type = buf.get().toInt() and 0xFF
            require(type in 1..4)
            val group = UUID(buf.long, buf.long).toString()
            val generation = buf.long
            val flags = buf.get().toInt() and 0xFF
            require(flags in 0..1)
            val id = UUID(buf.long, buf.long)
            val sent = buf.long
            require(generation in 1L..PhoneMembership.MAX_GENERATION && PeerPacketClock.isValidMilliseconds(sent, now))
            val sizeLong = buf.int.toLong() and 0xFFFF_FFFFL
            require(sizeLong in 1L..MAX_SIZE.toLong())
            val size = sizeLong.toInt()
            val key = ByteArray(PublicKeyCryptography.KEY_SIZE_BYTES).also { buf.get(it) }
            val fileIdLen = buf.get().toInt() and 0xFF
            require(fileIdLen in 1..128 && data.size >= 92 + fileIdLen)
            val fileId = ByteArray(fileIdLen).also { buf.get(it) }.decodeToString(throwOnInvalidSequence = true)
            require(isValidDriveFileId(fileId))
            val senderLen = buf.get().toInt() and 0xFF
            require(senderLen <= 64 && buf.remaining() == senderLen)
            val rawSender = ByteArray(senderLen).also { buf.get(it) }.decodeToString(throwOnInvalidSequence = true)
            return PeerDriveMedia(
                type = type,
                group = group,
                generation = generation,
                toOwner = flags == 1,
                id = id,
                sent = sent,
                size = size,
                contentKey = key,
                fileId = fileId,
                senderName = FlashPreview.from(rawSender, type).sender,
            )
        }
    }
}

/**
 * Shared wire format with iOS `PhoneMedia.swift` (`FPD2`).
 * Silent delivery receipt ACK (triggers sender Drive deletion) or roster refresh request.
 */
internal data class PeerDriveAck(
    val kind: Kind,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: UUID,
    val sent: Long,
) {
    enum class Kind(val code: Int) {
        MEDIA(1),
        PROFILE(2),
        ROSTER(3),
        ROSTER_REQUEST(4),
        ;

        companion object {
            fun fromCode(code: Int): Kind = entries.first { it.code == code }
        }
    }

    fun matches(row: PhoneMembership, inbound: Boolean): Boolean =
        row.group.equals(group, ignoreCase = true) &&
            row.generation == generation &&
            row.state == MEMBER &&
            if (row.coMember) !toOwner else (row.owned == toOwner) == inbound

    fun encode(): ByteArray {
        require(generation in 1L..PhoneMembership.MAX_GENERATION)
        val g = UUID.fromString(group)
        return ByteBuffer.allocate(SIZE)
            .putInt(MAGIC)
            .put(kind.code.toByte())
            .putLong(g.mostSignificantBits)
            .putLong(g.leastSignificantBits)
            .putLong(generation)
            .put(if (toOwner) 1 else 0)
            .putLong(id.mostSignificantBits)
            .putLong(id.leastSignificantBits)
            .putLong(sent)
            .array()
    }

    companion object {
        const val MAGIC: Int = 0x46504432 // "FPD2"
        const val SIZE: Int = 54

        fun isPacket(bytes: ByteArray): Boolean =
            bytes.size == SIZE && ByteBuffer.wrap(bytes, 0, 4).int == MAGIC

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis()): PeerDriveAck {
            require(data.size == SIZE)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == MAGIC)
            val kind = Kind.fromCode(buf.get().toInt() and 0xFF)
            val group = UUID(buf.long, buf.long).toString()
            val generation = buf.long
            val flags = buf.get().toInt() and 0xFF
            require(flags in 0..1)
            val id = UUID(buf.long, buf.long)
            val sent = buf.long
            require(generation in 1L..PhoneMembership.MAX_GENERATION && PeerPacketClock.isValidMilliseconds(sent, now))
            return PeerDriveAck(
                kind = kind,
                group = group,
                generation = generation,
                toOwner = flags == 1,
                id = id,
                sent = sent,
            )
        }
    }
}

/**
 * Shared wire format with iOS `PhoneMedia.swift` (`FPD3`).
 * Encrypted pointer for a member profile photo (`kind = 6`), the owner's group roster (`kind = 7`) or the owner's
 * group picture (`kind = 8`). Versions before build 34 ignore kind 8.
 */
internal data class PeerDriveSnapshot(
    val kind: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: UUID,
    val sent: Long,
    val size: Int,
    val contentKey: ByteArray,
    val fileId: String,
) {
    val blobAAD: ByteArray get() = blobAAD(group = group, kind = kind, id = id, size = size)

    fun matches(row: PhoneMembership, inbound: Boolean): Boolean =
        row.group.equals(group, ignoreCase = true) &&
            row.generation == generation &&
            row.state == MEMBER &&
            (row.owned == toOwner) == inbound

    fun encode(): ByteArray {
        val fileBytes = fileId.encodeToByteArray()
        require(
            (kind == PROFILE_KIND || (isOwnerKind(kind) && !toOwner)) &&
                generation in 1L..PhoneMembership.MAX_GENERATION &&
                size in 1..PHONE_ROSTER_MAX_PAYLOAD_BYTES &&
                contentKey.size == PublicKeyCryptography.KEY_SIZE_BYTES &&
                fileBytes.size in 1..128 &&
                isValidDriveFileId(fileId),
        )
        val g = UUID.fromString(group)
        return ByteBuffer.allocate(91 + fileBytes.size)
            .putInt(MAGIC)
            .put(kind.toByte())
            .putLong(g.mostSignificantBits)
            .putLong(g.leastSignificantBits)
            .putLong(generation)
            .put(if (toOwner) 1 else 0)
            .putLong(id.mostSignificantBits)
            .putLong(id.leastSignificantBits)
            .putLong(sent)
            .putInt(size)
            .put(contentKey)
            .put(fileBytes.size.toByte())
            .put(fileBytes)
            .array()
    }

    fun open(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size == size + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES)
        val plain = PublicKeyCryptography.openSymmetric(ciphertext, contentKey, additionalData = blobAAD)
        require(plain.size == size)
        return plain
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerDriveSnapshot) return false
        return kind == other.kind &&
            group.equals(other.group, ignoreCase = true) &&
            generation == other.generation &&
            toOwner == other.toOwner &&
            id == other.id &&
            sent == other.sent &&
            size == other.size &&
            contentKey.contentEquals(other.contentKey) &&
            fileId == other.fileId
    }

    override fun hashCode(): Int {
        var result = kind
        result = 31 * result + group.lowercase(Locale.ROOT).hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + toOwner.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + sent.hashCode()
        result = 31 * result + size
        result = 31 * result + contentKey.contentHashCode()
        result = 31 * result + fileId.hashCode()
        return result
    }

    companion object {
        const val MAGIC: Int = 0x46504433 // "FPD3"
        const val PROFILE_KIND: Int = 6
        const val ROSTER_KIND: Int = 7
        const val PICTURE_KIND: Int = 8

        /** Only a group's owner describes the group itself. */
        fun isOwnerKind(kind: Int): Boolean = kind == ROSTER_KIND || kind == PICTURE_KIND

        private val AAD_PREFIX = "Flashpaper/drive-meta/v1\u0000".encodeToByteArray()

        fun isPacket(bytes: ByteArray): Boolean =
            bytes.size >= 92 && ByteBuffer.wrap(bytes, 0, 4).int == MAGIC

        fun blobAAD(group: String, kind: Int, id: UUID, size: Int): ByteArray {
            val g = UUID.fromString(group)
            return ByteBuffer.allocate(AAD_PREFIX.size + 16 + 1 + 16 + 4)
                .put(AAD_PREFIX)
                .putLong(g.mostSignificantBits)
                .putLong(g.leastSignificantBits)
                .put(kind.toByte())
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .putInt(size)
                .array()
        }

        fun seal(plaintext: ByteArray, group: String, kind: Int, id: UUID): Pair<ByteArray, ByteArray> {
            val key = PublicKeyCryptography.generateSymmetricKey()
            val aad = blobAAD(group = group, kind = kind, id = id, size = plaintext.size)
            val ciphertext = PublicKeyCryptography.sealSymmetric(plaintext, key, additionalData = aad)
            return ciphertext to key
        }

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis()): PeerDriveSnapshot {
            require(data.size >= 92)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == MAGIC)
            val kind = buf.get().toInt() and 0xFF
            val group = UUID(buf.long, buf.long).toString()
            val generation = buf.long
            val flags = buf.get().toInt() and 0xFF
            require(flags in 0..1 && (kind == PROFILE_KIND || (isOwnerKind(kind) && flags == 0)))
            val id = UUID(buf.long, buf.long)
            val sent = buf.long
            require(generation in 1L..PhoneMembership.MAX_GENERATION && PeerPacketClock.isValidMilliseconds(sent, now))
            val sizeLong = buf.int.toLong() and 0xFFFF_FFFFL
            require(sizeLong in 1L..PHONE_ROSTER_MAX_PAYLOAD_BYTES.toLong())
            val size = sizeLong.toInt()
            val key = ByteArray(PublicKeyCryptography.KEY_SIZE_BYTES).also { buf.get(it) }
            val fileIdLen = buf.get().toInt() and 0xFF
            require(fileIdLen in 1..128 && buf.remaining() == fileIdLen)
            val fileId = ByteArray(fileIdLen).also { buf.get(it) }.decodeToString(throwOnInvalidSequence = true)
            require(isValidDriveFileId(fileId))
            return PeerDriveSnapshot(
                kind = kind,
                group = group,
                generation = generation,
                toOwner = flags == 1,
                id = id,
                sent = sent,
                size = size,
                contentKey = key,
                fileId = fileId,
            )
        }
    }
}

/**
 * Minimal storage contract for user-owned Google Drive peer transfers.
 * Defaults to [DriveAccess] in production and can be faked directly in JVM tests.
 */
internal interface PeerDriveTransport {

    suspend fun upload(
        uid: String,
        recipients: Set<String>,
        ciphertext: ByteArray,
        transferId: String,
        kind: String,
    ): String

    suspend fun uploadFile(
        uid: String,
        recipients: Set<String>,
        ciphertextFile: File,
        transferId: String,
        kind: String,
    ): String = upload(uid, recipients, ciphertextFile.readBytes(), transferId, kind)

    suspend fun download(uid: String, fileId: String, limit: Long): ByteArray

    suspend fun downloadToFile(uid: String, fileId: String, limit: Long, destinationFile: File) {
        val bytes = download(uid, fileId, limit)
        MediaStoragePaths.writeAtomically(destinationFile, bytes)
    }

    suspend fun delete(uid: String, fileId: String)

    suspend fun pruneExpired(uid: String, maxAgeMs: Long = PeerDriveMedia.DAY_MS)
}

internal class GoogleDrivePeerTransport(
    private val driveAccess: () -> DriveAccess,
) : PeerDriveTransport {
    override suspend fun upload(
        uid: String,
        recipients: Set<String>,
        ciphertext: ByteArray,
        transferId: String,
        kind: String,
    ): String = driveAccess().files.deliverPeer(
        uid = uid,
        addresses = recipients,
        ciphertext = ciphertext,
        transferId = transferId,
        kind = kind,
        linkReader = true,
    )

    override suspend fun uploadFile(
        uid: String,
        recipients: Set<String>,
        ciphertextFile: File,
        transferId: String,
        kind: String,
    ): String = driveAccess().files.deliverPeerFile(
        uid = uid,
        addresses = recipients,
        ciphertextFile = ciphertextFile,
        transferId = transferId,
        kind = kind,
        linkReader = true,
    )

    override suspend fun download(uid: String, fileId: String, limit: Long): ByteArray =
        when (val backend = CloudKitDelivery.parseBackend(fileId)) {
            is CloudKitDelivery.StorageBackend.Unsupported ->
                throw UnsupportedDeliveryFormatException(backend.prefix)
            is CloudKitDelivery.StorageBackend.CloudKitShare,
            is CloudKitDelivery.StorageBackend.CloudKitPublic,
            -> CloudKitDelivery.download(fileId, limit)
            is CloudKitDelivery.StorageBackend.GoogleDrive ->
                driveAccess().files.download(uid, fileId, limit)
        }

    override suspend fun downloadToFile(uid: String, fileId: String, limit: Long, destinationFile: File) {
        when (val backend = CloudKitDelivery.parseBackend(fileId)) {
            is CloudKitDelivery.StorageBackend.Unsupported ->
                throw UnsupportedDeliveryFormatException(backend.prefix)
            is CloudKitDelivery.StorageBackend.CloudKitShare,
            is CloudKitDelivery.StorageBackend.CloudKitPublic,
            -> CloudKitDelivery.downloadToFile(fileId, limit, destinationFile)
            is CloudKitDelivery.StorageBackend.GoogleDrive ->
                driveAccess().files.downloadToFile(uid, fileId, limit, destinationFile)
        }
    }

    override suspend fun delete(uid: String, fileId: String) {
        driveAccess().files.delete(uid, fileId)
    }

    override suspend fun pruneExpired(uid: String, maxAgeMs: Long) {
        driveAccess().files.pruneExpiredPeerDeliveries(uid, maxAgeMs)
    }
}

@Serializable
internal data class StoredDriveMediaItem(
    val peer: String,
    val route: String,
    val type: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: String,
    val sent: Long,
    val size: Int,
    val contentKeyB64: String,
    val fileId: String,
    val senderName: String = "",
    val committedToInbox: Boolean = false,
    val forwardedToPeers: Boolean = false,
    val bridgedToCloud: Boolean = false,
    val firstSeenMs: Long = 0L,
) {
    val canonicalId: String get() = canonicalTransferId(id)

    fun toPointer(): PeerDriveMedia? = runCatching {
        PeerDriveMedia(
            type = type,
            group = group,
            generation = generation,
            toOwner = toOwner,
            id = UUID.fromString(id),
            sent = sent,
            size = size,
            contentKey = Base64.getUrlDecoder().decode(contentKeyB64),
            fileId = fileId,
            senderName = senderName,
        )
    }.getOrNull()

    companion object {
        fun from(peer: String, route: String, pointer: PeerDriveMedia, nowMs: Long) = StoredDriveMediaItem(
            peer = peer,
            route = route,
            type = pointer.type,
            group = membershipGroupId(pointer.group),
            generation = pointer.generation,
            toOwner = pointer.toOwner,
            id = canonicalTransferId(pointer.id),
            sent = pointer.sent,
            size = pointer.size,
            contentKeyB64 = pointer.contentKey.web64(),
            fileId = pointer.fileId,
            senderName = pointer.senderName,
            firstSeenMs = nowMs,
        )
    }
}

@Serializable
internal data class StoredDriveSnapshotItem(
    val peer: String,
    val route: String = "",
    val kind: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: String,
    val sent: Long,
    val size: Int,
    val contentKeyB64: String,
    val fileId: String,
    val firstSeenMs: Long = 0L,
) {
    val canonicalId: String get() = canonicalTransferId(id)
    val scopeKey: String get() = route.ifEmpty { peer }

    fun toPointer(): PeerDriveSnapshot? = runCatching {
        PeerDriveSnapshot(
            kind = kind,
            group = group,
            generation = generation,
            toOwner = toOwner,
            id = UUID.fromString(id),
            sent = sent,
            size = size,
            contentKey = Base64.getUrlDecoder().decode(contentKeyB64),
            fileId = fileId,
        )
    }.getOrNull()

    companion object {
        fun from(peer: String, route: String, pointer: PeerDriveSnapshot, nowMs: Long) = StoredDriveSnapshotItem(
            peer = peer,
            route = route,
            kind = pointer.kind,
            group = membershipGroupId(pointer.group),
            generation = pointer.generation,
            toOwner = pointer.toOwner,
            id = canonicalTransferId(pointer.id),
            sent = pointer.sent,
            size = pointer.size,
            contentKeyB64 = pointer.contentKey.web64(),
            fileId = pointer.fileId,
            firstSeenMs = nowMs,
        )
    }
}

@Serializable
internal data class TrackedDriveUpload(
    val transferId: String,
    val fileId: String,
    val pendingPeers: Set<String>,
    val createdAtMs: Long,
)

/** Durable retry entry for an undelivered per-recipient `FPD1` pointer after a partial multi-recipient send (F074). */
@Serializable
internal data class StoredOutboundPointer(
    val fileId: String,
    val peer: String,
    val type: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: String,
    val sent: Long,
    val size: Int,
    val contentKeyB64: String,
    val senderName: String = "",
    val createdAtMs: Long,
    /** For [ROOM_PEER]: everybody this flash was sent to while the room could not be read. */
    val known: Set<String> = emptySet(),
) {
    fun toPointer(): PeerDriveMedia? = runCatching {
        PeerDriveMedia(
            type = type,
            group = group,
            generation = generation,
            toOwner = toOwner,
            id = UUID.fromString(id),
            sent = sent,
            size = size,
            contentKey = Base64.getUrlDecoder().decode(contentKeyB64),
            fileId = fileId,
            senderName = senderName,
        )
    }.getOrNull()

    companion object {
        /** Stands for members who may have joined before a flash was sent without a look at the room. */
        const val ROOM_PEER = "room"

        fun from(fileId: String, peer: String, pointer: PeerDriveMedia, createdAtMs: Long) = StoredOutboundPointer(
            fileId = fileId,
            peer = peer,
            type = pointer.type,
            group = membershipGroupId(pointer.group),
            generation = pointer.generation,
            toOwner = pointer.toOwner,
            id = canonicalTransferId(pointer.id),
            sent = pointer.sent,
            size = pointer.size,
            contentKeyB64 = pointer.contentKey.web64(),
            senderName = pointer.senderName,
            createdAtMs = createdAtMs,
        )
    }
}

/**
 * Encrypted delivery engine for cross-platform (iPhone ↔ Android) paired groups.
 * Senders upload one sealed blob per group to their native cloud,
 * notify peers via encrypted `peerPush` pointers (`FPD1`/`FPD3`), and delete blobs once all
 * recipients return silent `FPD2` delivery receipts (or after 24 hours).
 */
internal class PhoneMedia(
    private val context: Context,
    private val scope: CoroutineScope,
    private val push: PeerPush,
    private val uid: () -> String?,
    private val onInbox: (String) -> Unit,
    private val drive: PeerDriveTransport? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = ::defaultMonotonicClockMs,
    private val bridgePeerMediaToCloud: (suspend (uid: String, groupId: String, mediaFile: File, type: Int, senderName: String?) -> Unit)? = null,
) {
    private val files = context.filesDir
    private val root = File(context.noBackupFilesDir, "peer-media")
    private val stagingDir = File(context.cacheDir, "peer-media-staging")
    private val history = context.getSharedPreferences("peer_media_receipts", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val queueLock = Any()
    private val syncMutex = Mutex()
    private val housekeepingMutex = Mutex()
    private val syncGeneration = AtomicLong(0L)
    private val activeDownloads = MutableStateFlow(emptySet<String>())
    val isReceiving = activeDownloads.map { it.isNotEmpty() }.distinctUntilChanged()
    private val inFlightDeletions = ConcurrentHashMap.newKeySet<String>()
    private val backgroundWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val lastProfileDigest = ConcurrentHashMap<String, String>()
    private val lastRosterDigest = ConcurrentHashMap<String, String>()
    private val lastPictureDigest = ConcurrentHashMap<String, String>()
    private val lastRosterRequestMs = ConcurrentHashMap<String, Long>()
    private val lastDuplicateAckMs = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastDrivePruneMonotonicMs: Long? = null
    @Volatile
    private var syncJob: Job? = null

    private fun activeKey(route: String, kind: String, id: String): String =
        "$route:$kind:${canonicalTransferId(id)}"

    fun foreground(value: Boolean) {
        if (value) refresh()
    }

    fun requestRoster(row: PhoneMembership) {
        if (row.owned || row.state != MEMBER) return
        val user = uid() ?: return
        scope.launch(Dispatchers.IO) {
            val ack = PeerDriveAck(
                kind = PeerDriveAck.Kind.ROSTER_REQUEST,
                group = row.group,
                generation = row.generation,
                toOwner = true,
                id = UUID.randomUUID(),
                sent = clockMs(),
            )
            runCatching { push.sendSilentControl(user, row.peer, ack.encode(), row.group) }
        }
    }

    @Synchronized
    fun stop() {
        syncGeneration.incrementAndGet()
        syncJob?.cancel()
        syncJob = null
    }

    @Synchronized
    fun onAccountTransition() {
        syncGeneration.incrementAndGet()
        syncJob?.cancel()
        syncJob = null
        val waiters = backgroundWaiters.values.toList()
        backgroundWaiters.clear()
        waiters.forEach { it.cancel() }
        inFlightDeletions.clear()
        lastProfileDigest.clear()
        lastRosterDigest.clear()
        lastPictureDigest.clear()
        lastRosterRequestMs.clear()
        lastDuplicateAckMs.clear()
        lastDrivePruneMonotonicMs = null
    }

    /**
     * Atomically clears all route receipts AND account-scoped pending/tracked Drive queues for [user]
     * on account deletion or destructive key reset, returning tracked Drive file IDs for remote deletion (F078).
     */
    @Synchronized
    fun deleteAccountTransferData(user: String, routes: Set<String>): List<String> {
        onAccountTransition()
        val trackedFileIds: List<String>
        synchronized(queueLock) {
            trackedFileIds = loadTrackedUploadsLocked(user).map { it.fileId }.distinct()
            val editor = history.edit()
            for (route in routes) {
                val directory = File(root, route)
                if (directory.exists() && !directory.deleteRecursively()) {
                    throw IOException("Unable to delete account peer media.")
                }
                editor.remove("ids.$route").remove(route).remove("updated.$route")
            }
            val pMedia = pendingMediaKey(user)
            val pSnaps = pendingSnapshotsKey(user)
            val tUploads = trackedUploadsKey(user)
            val oPointers = outboundPointersKey(user)
            editor.remove(pMedia).remove(pSnaps).remove(tUploads).remove(oPointers)
            check(editor.commit()) { "Unable to delete account peer transfer receipts." }
            check(
                !history.contains(pMedia) &&
                    !history.contains(pSnaps) &&
                    !history.contains(tUploads) &&
                    !history.contains(oPointers),
            ) { "Account peer transfer queues were not cleared." }
        }
        return trackedFileIds
    }

    /** Like [refresh], but a sync that already read the old data doesn't make this one a no-op. */
    fun refreshAfterCurrent() {
        val current = synchronized(this) { syncJob }
        scope.launch(Dispatchers.IO) {
            current?.join()
            refresh()
        }
    }

    @Synchronized
    fun refresh() {
        pruneRouteMetadata(clockMs())
        val current = syncJob
        if (current?.isActive == true) return
        val generation = syncGeneration.incrementAndGet()
        syncJob = scope.launch(Dispatchers.IO) {
            val user = uid() ?: return@launch
            if (syncGeneration.get() != generation) return@launch
            syncMutex.withLock {
                if (syncGeneration.get() != generation || user != uid()) return@withLock
                pruneExpiredLocalState(user)
                retryPendingDeletions(user, generation)
                retryPendingOutboundPointers(user, generation)
                syncPendingDownloadsLocked(user, generation = generation)
            }
            if (syncGeneration.get() != generation || user != uid()) return@launch
            housekeepingMutex.withLock {
                if (syncGeneration.get() != generation || user != uid()) return@withLock
                publishPendingProfilesAndRosters(user, generation)
                val nowMono = monotonicClockMs()
                val lastPrune = lastDrivePruneMonotonicMs
                if (drive != null && (lastPrune == null || nowMono - lastPrune >= PRUNE_INTERVAL_MS)) {
                    val pruned = runCatching { drive.pruneExpired(user) }.isSuccess
                    if (pruned && syncGeneration.get() == generation && user == uid()) {
                        lastDrivePruneMonotonicMs = monotonicClockMs()
                    }
                }
            }
        }
    }

    private fun readOrderedReceipts(route: String): LinkedHashSet<String> {
        val ordered = LinkedHashSet<String>()
        val csv = history.getString("ids.$route", null)
        if (!csv.isNullOrEmpty()) {
            csv.split(",").filter { it.isNotEmpty() }.mapTo(ordered) { canonicalTransferId(it) }
        }
        runCatching { history.getStringSet(route, null) }.getOrNull()?.let { legacy ->
            legacy.mapTo(ordered) { canonicalTransferId(it) }
        }
        return ordered
    }

    fun alreadyReceived(route: String, id: String): Boolean = synchronized(queueLock) {
        canonicalTransferId(id) in readOrderedReceipts(route)
    }

    internal fun shouldSendDuplicateAck(route: String, kind: String, id: String): Boolean {
        val key = activeKey(route, kind, id)
        val nowMono = monotonicClockMs()
        val prev = lastDuplicateAckMs[key]
        if (prev != null && nowMono - prev < DUPLICATE_ACK_THROTTLE_MS) return false
        lastDuplicateAckMs[key] = nowMono
        return true
    }

    private fun recordReceipt(route: String, id: String) {
        val canonical = canonicalTransferId(id)
        synchronized(queueLock) {
            val receipts = readOrderedReceipts(route)
            receipts.add(canonical)
            val trimmed = receipts.toList().takeLast(2048)
            history.edit()
                .putString("ids.$route", trimmed.joinToString(","))
                .putLong("updated.$route", clockMs())
                .remove(route)
                .commit()
        }
    }

    internal fun retireRoute(route: String) {
        val user = uid()
        val discardedMediaIds = mutableListOf<String>()
        synchronized(queueLock) {
            val editor = history.edit()
                .remove("ids.$route")
                .remove(route)
                .remove("updated.$route")
            if (user != null) {
                val media = loadPendingMediaLocked(user)
                val (dropping, keeping) = media.partition { it.route == route }
                if (dropping.isNotEmpty()) {
                    dropping.mapTo(discardedMediaIds) { it.canonicalId }
                    writePendingMediaToEditor(editor, user, keeping)
                }
                val snaps = loadPendingSnapshotsLocked(user)
                val keepingSnaps = snaps.filterNot { it.route == route }
                if (keepingSnaps.size != snaps.size) {
                    writePendingSnapshotsToEditor(editor, user, keepingSnaps)
                }
            }
            editor.commit()
        }
        runCatching { File(root, route).deleteRecursively() }
        if (user != null && discardedMediaIds.isNotEmpty()) {
            for (mediaId in discardedMediaIds) {
                push.markPendingPeerMediaResolved(user, mediaId, route = route)
            }
            push.notifyNotificationsChanged(user, alertNewArrival = false)
        }
    }

    internal fun retireChannel(channel: PeerChannel) {
        retireRoute(channel.incoming)
        refresh()
    }

    /**
     * Prunes queued downloads, outbound pointer retries, and tracked upload expectations for an
     * unpaired/removed peer, triggering blob deletion when a tracked upload's pendingPeers empties (F074, F166).
     */
    internal fun retirePeer(user: String, peer: String) {
        val droppedMedia = mutableListOf<Pair<String, String>>()
        val emptiedFileIds = mutableListOf<String>()
        synchronized(queueLock) {
            val editor = history.edit()
            val media = loadPendingMediaLocked(user)
            val (dropMedia, keepMedia) = media.partition { it.peer == peer }
            if (dropMedia.isNotEmpty()) {
                dropMedia.mapTo(droppedMedia) { it.route to it.canonicalId }
                writePendingMediaToEditor(editor, user, keepMedia)
            }
            val snaps = loadPendingSnapshotsLocked(user)
            val keepSnaps = snaps.filterNot { it.peer == peer }
            if (keepSnaps.size != snaps.size) {
                writePendingSnapshotsToEditor(editor, user, keepSnaps)
            }
            val outbound = loadOutboundPointersLocked(user)
            val keepOutbound = outbound.filterNot { it.peer == peer }
            if (keepOutbound.size != outbound.size) {
                writeOutboundPointersToEditor(editor, user, keepOutbound)
            }
            val uploads = loadTrackedUploadsLocked(user)
            var uploadsChanged = false
            val nextUploads = uploads.map { upload ->
                if (peer in upload.pendingPeers) {
                    uploadsChanged = true
                    val remaining = upload.pendingPeers - peer
                    if (remaining.isEmpty()) emptiedFileIds += upload.fileId
                    upload.copy(pendingPeers = remaining)
                } else {
                    upload
                }
            }
            if (uploadsChanged) {
                writeTrackedUploadsToEditor(editor, user, nextUploads)
            }
            editor.commit()
        }
        if (droppedMedia.isNotEmpty()) {
            for ((route, mediaId) in droppedMedia) {
                push.markPendingPeerMediaResolved(user, mediaId, route = route)
            }
            push.notifyNotificationsChanged(user, alertNewArrival = false)
        }
        for (fileId in emptiedFileIds) {
            scope.launch(Dispatchers.IO) { deleteDelivery(user, fileId) }
        }
    }

    /**
     * Synchronously migrates receipts, pending media, pending snapshots, tracked upload pendingPeers,
     * and outbound pointer retries across an FPK1/FPK2 key rotation BEFORE `PeerPush.store()` triggers `refresh()` (F015).
     */
    internal fun migrateChannel(
        user: String,
        oldPeer: String,
        newPeer: String,
        old: PeerChannel,
        new: PeerChannel,
        triggerRefresh: Boolean = true,
    ) {
        val routeChanged = old.incoming != new.incoming
        val peerChanged = oldPeer.isNotEmpty() && newPeer.isNotEmpty() && oldPeer != newPeer
        if (!routeChanged && !peerChanged) return
        synchronized(queueLock) {
            val change = history.edit()
            if (routeChanged) {
                val migrated = LinkedHashSet<String>()
                migrated.addAll(readOrderedReceipts(old.incoming))
                migrated.addAll(readOrderedReceipts(new.incoming))
                change.putString("ids.${new.incoming}", migrated.toList().takeLast(2048).joinToString(","))
                    .remove("ids.${old.incoming}")
                    .remove(old.incoming)
                val updated = history.getLong("updated.${old.incoming}", 0L)
                if (updated > history.getLong("updated.${new.incoming}", 0L)) {
                    change.putLong("updated.${new.incoming}", updated)
                }
                change.remove("updated.${old.incoming}")
            }

            val media = loadPendingMediaLocked(user)
            val migratedMedia = media.map { item ->
                val matchesRoute = routeChanged && item.route == old.incoming
                val matchesPeer = peerChanged && item.peer == oldPeer
                if (!matchesRoute && !matchesPeer) {
                    item
                } else {
                    item.copy(
                        peer = if (matchesPeer) newPeer else item.peer,
                        route = if (matchesRoute || (routeChanged && matchesPeer)) new.incoming else item.route,
                    )
                }
            }
            if (migratedMedia != media) {
                writePendingMediaToEditor(change, user, migratedMedia)
            }

            val snaps = loadPendingSnapshotsLocked(user)
            val migratedSnaps = snaps.map { item ->
                val matchesRoute = routeChanged && item.route == old.incoming
                val matchesPeer = peerChanged && item.peer == oldPeer
                if (!matchesRoute && !matchesPeer) {
                    item
                } else {
                    item.copy(
                        peer = if (matchesPeer) newPeer else item.peer,
                        route = if (matchesRoute || (routeChanged && matchesPeer) || (routeChanged && item.route.isEmpty() && item.peer == oldPeer)) {
                            new.incoming
                        } else {
                            item.route
                        },
                    )
                }
            }
            if (migratedSnaps != snaps) {
                writePendingSnapshotsToEditor(change, user, migratedSnaps)
            }

            if (peerChanged) {
                val uploads = loadTrackedUploadsLocked(user)
                val migratedUploads = uploads.map { upload ->
                    if (oldPeer in upload.pendingPeers) {
                        upload.copy(pendingPeers = (upload.pendingPeers - oldPeer) + newPeer)
                    } else {
                        upload
                    }
                }
                if (migratedUploads != uploads) {
                    writeTrackedUploadsToEditor(change, user, migratedUploads)
                }

                val outbound = loadOutboundPointersLocked(user)
                val migratedOutbound = outbound.map { ptr ->
                    if (ptr.peer == oldPeer) ptr.copy(peer = newPeer) else ptr
                }
                if (migratedOutbound != outbound) {
                    writeOutboundPointersToEditor(change, user, migratedOutbound)
                }
            }
            check(change.commit())
        }
        if (routeChanged) {
            runCatching { File(root, old.incoming).deleteRecursively() }
        }
        if (triggerRefresh) refresh()
    }

    internal fun migrateChannel(old: PeerChannel, new: PeerChannel) {
        val user = uid()
        if (user != null) {
            migrateChannel(user = user, oldPeer = "", newPeer = "", old = old, new = new, triggerRefresh = true)
            return
        }
        if (old.incoming == new.incoming) return
        synchronized(queueLock) {
            val migrated = LinkedHashSet<String>()
            migrated.addAll(readOrderedReceipts(old.incoming))
            migrated.addAll(readOrderedReceipts(new.incoming))
            val change = history.edit()
                .putString("ids.${new.incoming}", migrated.toList().takeLast(2048).joinToString(","))
                .remove("ids.${old.incoming}").remove(old.incoming)
            val updated = history.getLong("updated.${old.incoming}", 0L)
            if (updated > history.getLong("updated.${new.incoming}", 0L)) {
                change.putLong("updated.${new.incoming}", updated)
            }
            change.remove("updated.${old.incoming}").commit()
        }
        runCatching { File(root, old.incoming).deleteRecursively() }
        refresh()
    }

    internal fun pruneRouteMetadata(now: Long) {
        synchronized(queueLock) {
            val changes = history.edit()
            val all = history.all
            for ((key, value) in all) {
                if (key.startsWith("updated.") && value is Long) {
                    val effective = minOf(value, now)
                    if (effective < now - 2 * PeerDriveMedia.DAY_MS) {
                        val route = key.removePrefix("updated.")
                        changes.remove(key).remove("ids.$route").remove(route)
                    } else if (effective != value) {
                        changes.putLong(key, effective)
                    }
                } else if (key.startsWith("ids.") || value is Set<*>) {
                    val route = if (key.startsWith("ids.")) key.removePrefix("ids.") else key
                    if ("updated.$route" !in all) changes.putLong("updated.$route", now)
                }
            }
            changes.apply()
        }
    }

    /**
     * Runs a bounded background Drive pull when woken by an incoming `FPD1` push pointer.
     */
    suspend fun syncInBackground(
        peerId: String?,
        expectedMediaId: String? = null,
        timeoutMs: Long = 90_000L,
    ): Boolean = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext false
        if (drive == null) return@withContext false
        val expectedCanonical = expectedMediaId?.let(::canonicalTransferId)

        if (expectedCanonical != null) {
            val pending = loadPendingMedia(user)
            val matching = pending.firstOrNull {
                it.canonicalId == expectedCanonical && (peerId.isNullOrBlank() || it.peer == peerId)
            }
            if (matching != null && alreadyReceived(matching.route, matching.canonicalId)) {
                discardPendingMedia(user, matching.route, matching.canonicalId)
                return@withContext true
            }
        }

        val result = withTimeoutOrNull(timeoutMs) {
            syncMutex.withLock {
                if (user != uid()) return@withLock false
                if (expectedCanonical != null) {
                    // Process the expected item first in its own slice so queued bursts cannot starve it (F113).
                    val mediaItems = loadPendingMedia(user)
                        .filter { peerId.isNullOrBlank() || it.peer == peerId }
                    val expectedItem = mediaItems.firstOrNull { it.canonicalId == expectedCanonical }
                    if (expectedItem != null) {
                        downloadMediaItem(user, drive, expectedItem)
                    }
                    val remainingExpected = loadPendingMedia(user).any {
                        it.canonicalId == expectedCanonical && (peerId.isNullOrBlank() || it.peer == peerId)
                    }
                    if (!remainingExpected) {
                        // Also drain other queued items if budget remains without failing the completed item.
                        for (other in mediaItems.filterNot { it.canonicalId == expectedCanonical }) {
                            if (user != uid()) break
                            downloadMediaItem(user, drive, other)
                        }
                        true
                    } else {
                        false
                    }
                } else {
                    syncPendingDownloadsLocked(user, filterPeerId = peerId, expectedMediaId = null)
                    true
                }
            }
        }
        result == true
    }

    /** Runs a bounded suspending snapshot sync (awaited inside FCM followUps; F075). */
    internal suspend fun syncPendingSnapshots(
        user: String,
        filterPeerId: String? = null,
    ) = withContext(Dispatchers.IO) {
        val transport = drive ?: return@withContext
        syncMutex.withLock {
            if (user != uid()) return@withLock
            val snapshots = loadPendingSnapshots(user)
                .filter { filterPeerId.isNullOrBlank() || it.peer == filterPeerId }
            for (item in snapshots) {
                coroutineContext.ensureActive()
                if (user != uid()) return@withLock
                downloadSnapshotItem(user, transport, item)
            }
        }
    }

    /**
     * One unlisted ciphertext per group. Only the encrypted peer pointer contains its key.
     */
    suspend fun enqueue(
        bytes: ByteArray,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID = UUID.randomUUID(),
        sent: Long = clockMs(),
        sender: String? = null,
        expectedUser: String? = null,
        allowActiveSubset: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        require(bytes.size in 1..PeerDriveMedia.MAX_SIZE && type in 1..4 && targets.isNotEmpty())
        stagingDir.mkdirs()
        val tempPlain = File(stagingDir, "plain-${UUID.randomUUID()}.bin")
        try {
            MediaStoragePaths.writeAtomically(tempPlain, bytes)
            enqueueFile(
                file = tempPlain,
                type = type,
                targets = targets,
                id = id,
                sent = sent,
                sender = sender,
                expectedUser = expectedUser,
                allowActiveSubset = allowActiveSubset,
            )
        } finally {
            tempPlain.delete()
        }
    }

    /**
     * Streaming file-backed peer media enqueue keeping 64 MiB video payloads off the JVM heap (F112),
     * re-verifying account and membership across suspensions (F081), stamping upload clock (F176),
     * and persisting durable outbound pointer retries for partial multi-recipient failures (F074).
     */
    suspend fun enqueueFile(
        file: File,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID = UUID.randomUUID(),
        sent: Long = clockMs(),
        sender: String? = null,
        expectedUser: String? = null,
        allowActiveSubset: Boolean = false,
        /** Sends to everybody who is in the group once the upload is done, not only to [targets]. */
        wholeGroup: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val plainLength = file.length()
        require(file.isFile && plainLength in 1L..PeerDriveMedia.MAX_SIZE.toLong() && type in 1..4 && targets.isNotEmpty())
        val user = expectedUser ?: requireNotNull(uid())
        if (uid() != user) throw CloudSyncError.AccountUnavailable("Signed-in account changed during peer media send.")
        val transport = drive ?: throw CloudSyncError.PermissionDenied("Allow Google Drive access to share media.")
        val initialMembers = push.deliveryMemberships()
        val validatedTargets = if (allowActiveSubset) {
            targets.filter { it.state == MEMBER && it in initialMembers }.also {
                if (it.isEmpty()) return@withContext
            }
        } else {
            require(targets.all { it.state == MEMBER && it in initialMembers })
            targets
        }

        val byGroup = validatedTargets.groupBy { membershipGroupId(it.group) }
        val cleanSender = clampUtf8(FlashPreview.from(sender, type).sender, 64)
        stagingDir.mkdirs()

        for ((index, groupTargets) in byGroup.values.withIndex()) {
            coroutineContext.ensureActive()
            if (uid() != user) throw CloudSyncError.AccountUnavailable("Signed-in account changed during peer media send.")
            val transferId = if (index == 0) id else UUID.randomUUID()
            val canonicalId = canonicalTransferId(transferId)
            val groupId = groupTargets.first().group
            val cipherFile = File(stagingDir, "cipher-$canonicalId-${UUID.randomUUID()}.bin")
            val contentKey: ByteArray
            val fileId: String
            try {
                contentKey = PeerDriveMedia.sealFile(
                    plaintextFile = file,
                    ciphertextFile = cipherFile,
                    group = groupId,
                    type = type,
                    id = transferId,
                )
                fileId = transport.uploadFile(
                    uid = user,
                    recipients = emptySet(),
                    ciphertextFile = cipherFile,
                    transferId = canonicalId,
                    kind = if (type >= 3) "video" else "photo",
                )
            } finally {
                cipherFile.delete()
            }

            // Re-verify active account and active memberships after upload suspension (F081).
            if (uid() != user) {
                withContext(NonCancellable) {
                    recordTrackedUpload(
                        user,
                        TrackedDriveUpload(
                            transferId = canonicalId,
                            fileId = fileId,
                            pendingPeers = emptySet(),
                            createdAtMs = clockMs(),
                        ),
                    )
                    deleteDelivery(user, fileId)
                }
                throw CloudSyncError.AccountUnavailable("Signed-in account changed during peer media send.")
            }
            val roomOutcome = if (wholeGroup) push.rooms.freshen(user, groupId, groupTargets.first().owned) else null
            val currentMembers = push.deliveryMemberships()
            val activeTargets = if (wholeGroup) {
                val canonicalGroup = membershipGroupId(groupId)
                currentMembers.filter {
                    it.state == MEMBER && membershipGroupId(it.group) == canonicalGroup &&
                        (it.coMember || it.owned && groupTargets.first().owned || it in groupTargets)
                }
            } else {
                groupTargets.filter { it.state == MEMBER && it in currentMembers }
            }
            val mayHaveMissedMembers = roomOutcome == GroupRooms.Outcome.FAILED
            if (activeTargets.isEmpty()) {
                withContext(NonCancellable) {
                    recordTrackedUpload(
                        user,
                        TrackedDriveUpload(
                            transferId = canonicalId,
                            fileId = fileId,
                            pendingPeers = emptySet(),
                            createdAtMs = clockMs(),
                        ),
                    )
                    deleteDelivery(user, fileId)
                }
                if (allowActiveSubset) continue
                throw IllegalArgumentException("No active group members remain for peer delivery.")
            }

            // Always stamp TrackedDriveUpload.createdAtMs from current upload time, NEVER stale forwarded sent (F176).
            val uploadNow = clockMs()
            recordTrackedUpload(
                user,
                TrackedDriveUpload(
                    transferId = canonicalId,
                    fileId = fileId,
                    pendingPeers = activeTargets.map { it.peer }.toSet() +
                        if (mayHaveMissedMembers) setOf(StoredOutboundPointer.ROOM_PEER) else emptySet(),
                    createdAtMs = uploadNow,
                ),
            )

            var sentCount = 0
            val permanentlyPrunedPeers = mutableSetOf<String>()
            val retryablePointers = mutableListOf<StoredOutboundPointer>()

            for ((rowIndex, row) in activeTargets.withIndex()) {
                if (uid() != user) {
                    withContext(NonCancellable) {
                        if (sentCount > 0) {
                            for (remaining in activeTargets.subList(rowIndex, activeTargets.size)) {
                                val remPointer = PeerDriveMedia(
                                    type = type,
                                    group = remaining.group,
                                    generation = remaining.generation,
                                    toOwner = remaining.leadsToOwner,
                                    id = transferId,
                                    sent = sent,
                                    size = plainLength.toInt(),
                                    contentKey = contentKey,
                                    fileId = fileId,
                                    senderName = cleanSender,
                                )
                                retryablePointers += StoredOutboundPointer.from(fileId, remaining.peer, remPointer, uploadNow)
                            }
                            enqueueOutboundPointers(user, retryablePointers)
                        } else {
                            removeOutboundPointersForFile(user, fileId)
                            deleteDelivery(user, fileId)
                        }
                    }
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during peer media send.")
                }
                if (row !in push.deliveryMemberships()) {
                    permanentlyPrunedPeers += row.peer
                    continue
                }
                val pointer = PeerDriveMedia(
                    type = type,
                    group = row.group,
                    generation = row.generation,
                    toOwner = row.leadsToOwner,
                    id = transferId,
                    sent = sent,
                    size = plainLength.toInt(),
                    contentKey = contentKey,
                    fileId = fileId,
                    senderName = cleanSender,
                )
                try {
                    push.sendMediaPointer(user, row.peer, pointer)
                    sentCount++
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        if (sentCount > 0) {
                            retryablePointers += StoredOutboundPointer.from(fileId, row.peer, pointer, uploadNow)
                            for (remaining in activeTargets.subList(rowIndex + 1, activeTargets.size)) {
                                val remPointer = PeerDriveMedia(
                                    type = type,
                                    group = remaining.group,
                                    generation = remaining.generation,
                                    toOwner = remaining.leadsToOwner,
                                    id = transferId,
                                    sent = sent,
                                    size = plainLength.toInt(),
                                    contentKey = contentKey,
                                    fileId = fileId,
                                    senderName = cleanSender,
                                )
                                retryablePointers += StoredOutboundPointer.from(fileId, remaining.peer, remPointer, uploadNow)
                            }
                            enqueueOutboundPointers(user, retryablePointers)
                        } else {
                            removeOutboundPointersForFile(user, fileId)
                            deleteDelivery(user, fileId)
                        }
                    }
                    throw cancelled
                } catch (_: IllegalArgumentException) {
                    permanentlyPrunedPeers += row.peer
                } catch (_: NoSuchElementException) {
                    permanentlyPrunedPeers += row.peer
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Peer media pointer delivery queued for durable retry")
                    retryablePointers += StoredOutboundPointer.from(fileId, row.peer, pointer, uploadNow)
                }
            }

            if (permanentlyPrunedPeers.isNotEmpty()) {
                prunePendingPeersFromUpload(user, fileId, permanentlyPrunedPeers)
            }

            if (sentCount == 0) {
                removeOutboundPointersForFile(user, fileId)
                // Durable deletion: keep TrackedDriveUpload (with empty pendingPeers) until Drive delete succeeds (F163).
                withContext(NonCancellable) { deleteDelivery(user, fileId) }
                throw IOException("Couldn’t deliver this flash to any group member. Check your connection and try again.")
            }

            if (mayHaveMissedMembers) {
                val pointer = PeerDriveMedia(
                    type = type,
                    group = groupId,
                    generation = groupTargets.first().generation,
                    toOwner = groupTargets.first().leadsToOwner,
                    id = transferId,
                    sent = sent,
                    size = plainLength.toInt(),
                    contentKey = contentKey,
                    fileId = fileId,
                    senderName = cleanSender,
                )
                retryablePointers += StoredOutboundPointer.from(fileId, StoredOutboundPointer.ROOM_PEER, pointer, uploadNow)
                    .copy(known = activeTargets.mapTo(HashSet()) { it.peer })
            }
            if (retryablePointers.isNotEmpty()) {
                enqueueOutboundPointers(user, retryablePointers)
            }
        }
    }

    internal fun enqueuePendingMedia(user: String, peer: String, route: String, pointer: PeerDriveMedia) {
        val canonicalId = canonicalTransferId(pointer.id)
        synchronized(queueLock) {
            // Scope pending media deduplication by composite (route, canonicalId) so distinct peers never collide (F161).
            val list = loadPendingMediaLocked(user).filterNot {
                it.route == route && it.canonicalId == canonicalId
            }
            val next = (list + StoredDriveMediaItem.from(peer, route, pointer, clockMs())).takeLast(128)
            savePendingMediaLocked(user, next)
        }
    }

    internal fun enqueueIncomingSnapshot(user: String, peer: String, route: String, pointer: PeerDriveSnapshot) {
        val canonicalId = canonicalTransferId(pointer.id)
        val scope = route.ifEmpty { peer }
        synchronized(queueLock) {
            val list = loadPendingSnapshotsLocked(user).filterNot {
                it.scopeKey == scope && it.kind == pointer.kind && it.canonicalId == canonicalId
            }
            val next = (list + StoredDriveSnapshotItem.from(peer, route, pointer, clockMs())).takeLast(64)
            savePendingSnapshotsLocked(user, next)
        }
    }

    internal fun handleIncomingSnapshot(user: String, peer: String, pointer: PeerDriveSnapshot, route: String = "") {
        enqueueIncomingSnapshot(user, peer, route, pointer)
        refresh()
    }

    /**
     * Structured suspend handler for `FPD2` delivery ACKs and `ROSTER_REQUEST`s awaited inside
     * `FlashpaperMessagingService` followUps (F075), retaining `TrackedDriveUpload` until Drive delete succeeds (F163).
     */
    internal suspend fun handleAck(user: String, peer: String, ack: PeerDriveAck) = withContext(Dispatchers.IO) {
        if (user != uid()) return@withContext
        val row = push.deliveryMemberships().firstOrNull { it.peer == peer && ack.matches(it, inbound = true) }
            ?: return@withContext
        if (ack.kind == PeerDriveAck.Kind.ROSTER_REQUEST) {
            if (!row.owned) return@withContext
            val key = "${membershipGroupId(row.group)}:${row.peer}"
            // Monotonic 5-second throttle immune to backward wall-clock steps (F193).
            val nowMono = monotonicClockMs()
            val prev = lastRosterRequestMs[key]
            if (prev != null && nowMono - prev < ROSTER_REQUEST_THROTTLE_MS) return@withContext
            lastRosterRequestMs[key] = nowMono
            publishRoster(user, row, force = true)
            publishPicture(user, row, force = true)
            return@withContext
        }

        val canonicalAckId = canonicalTransferId(ack.id)
        val emptiedFileIds = mutableListOf<String>()
        synchronized(queueLock) {
            val uploads = loadTrackedUploadsLocked(user).toMutableList()
            var changed = false
            val outbound = loadOutboundPointersLocked(user).toMutableList()
            var outboundChanged = false
            for (idx in uploads.indices) {
                val item = uploads[idx]
                if (canonicalTransferId(item.transferId) == canonicalAckId && peer in item.pendingPeers) {
                    val remaining = item.pendingPeers - peer
                    // Keep the TrackedDriveUpload entry with empty pendingPeers until drive.delete succeeds (F163).
                    uploads[idx] = item.copy(pendingPeers = remaining)
                    changed = true
                    if (outbound.removeAll { it.fileId == item.fileId && it.peer == peer }) {
                        outboundChanged = true
                    }
                    if (remaining.isEmpty()) {
                        emptiedFileIds += item.fileId
                    }
                }
            }
            if (changed || outboundChanged) {
                val editor = history.edit()
                if (changed) writeTrackedUploadsToEditor(editor, user, uploads)
                if (outboundChanged) writeOutboundPointersToEditor(editor, user, outbound)
                editor.commit()
            }
        }
        for (fileId in emptiedFileIds) {
            deleteDelivery(user, fileId)
        }
    }

    private suspend fun sendMediaAck(user: String, sender: PhoneMembership, pointer: PeerDriveMedia) {
        val ack = PeerDriveAck(
            kind = PeerDriveAck.Kind.MEDIA,
            group = pointer.group,
            generation = pointer.generation,
            toOwner = sender.leadsToOwner,
            id = pointer.id,
            sent = clockMs(),
        )
        runCatching { push.sendSilentControl(user, sender.peer, ack.encode(), pointer.group) }
    }

    /**
     * Marks `pendingPeers = emptySet()` durably, awaits `drive.delete(user, fileId)`, and removes
     * the `TrackedDriveUpload` entry ONLY after deletion succeeds (F163).
     */
    private suspend fun deleteDelivery(user: String, fileId: String) {
        val transport = drive ?: return
        synchronized(queueLock) {
            val uploads = loadTrackedUploadsLocked(user)
            val updated = uploads.map { if (it.fileId == fileId) it.copy(pendingPeers = emptySet()) else it }
            if (updated != uploads) saveTrackedUploadsLocked(user, updated)
        }
        if (!inFlightDeletions.add(fileId)) return
        try {
            transport.delete(user, fileId)
            removeTrackedUploadByFileId(user, fileId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Drive delivery deletion deferred for retry")
        } finally {
            inFlightDeletions.remove(fileId)
        }
    }

    private suspend fun retryPendingDeletions(user: String, generation: Long) {
        if (drive == null) return
        val now = clockMs()
        val pending = synchronized(queueLock) { loadTrackedUploadsLocked(user) }
        for (entry in pending) {
            coroutineContext.ensureActive()
            if (syncGeneration.get() != generation || user != uid()) return
            val elapsed = WallClock.elapsed(entry.createdAtMs, now)
            if (elapsed >= MAX_DELETE_RETRY_AGE_MS) {
                removeTrackedUploadByFileId(user, entry.fileId)
                removeOutboundPointersForFile(user, entry.fileId)
                continue
            }
            if (entry.pendingPeers.isEmpty() || elapsed >= PeerDriveMedia.DAY_MS) {
                removeOutboundPointersForFile(user, entry.fileId)
                deleteDelivery(user, entry.fileId)
            }
        }
    }

    private suspend fun retryPendingOutboundPointers(user: String, generation: Long) {
        val now = clockMs()
        for (item in loadOutboundPointers(user)) {
            coroutineContext.ensureActive()
            if (syncGeneration.get() != generation || user != uid()) return
            if (item.peer == StoredOutboundPointer.ROOM_PEER) addMissedMembers(user, item)
        }
        val pending = loadOutboundPointers(user).filter { it.peer != StoredOutboundPointer.ROOM_PEER }
        for (item in pending) {
            coroutineContext.ensureActive()
            if (syncGeneration.get() != generation || user != uid()) return
            if (WallClock.elapsed(item.createdAtMs, now) >= PeerDriveMedia.DAY_MS) {
                removeOutboundPointer(user, item.fileId, item.peer)
                continue
            }
            val uploadStillWaiting = synchronized(queueLock) {
                loadTrackedUploadsLocked(user).any { it.fileId == item.fileId && item.peer in it.pendingPeers }
            }
            if (!uploadStillWaiting) {
                removeOutboundPointer(user, item.fileId, item.peer)
                continue
            }
            val pointer = item.toPointer()
            val isStillMember = pointer != null && push.deliveryMemberships().any {
                it.peer == item.peer && pointer.matches(it, inbound = false)
            }
            if (pointer == null || !isStillMember) {
                removeOutboundPointer(user, item.fileId, item.peer)
                prunePendingPeersFromUpload(user, item.fileId, setOf(item.peer))
                continue
            }
            try {
                push.sendMediaPointer(user, item.peer, pointer)
                removeOutboundPointer(user, item.fileId, item.peer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalArgumentException) {
                removeOutboundPointer(user, item.fileId, item.peer)
                prunePendingPeersFromUpload(user, item.fileId, setOf(item.peer))
            } catch (_: NoSuchElementException) {
                removeOutboundPointer(user, item.fileId, item.peer)
                prunePendingPeersFromUpload(user, item.fileId, setOf(item.peer))
            } catch (_: Exception) {
                FirebaseRuntime.safeLogWarn("PeerMedia", "Outbound peer media pointer retry deferred")
            }
        }
    }

    /** Queues a flash for members it missed because the room could not be read when it was sent. */
    private suspend fun addMissedMembers(user: String, item: StoredOutboundPointer) {
        val isOwned = !item.toOwner
        val pointer = item.toPointer()
        if (pointer != null && push.rooms.freshen(user, item.group, isOwned) == GroupRooms.Outcome.FAILED) return
        val missed = push.deliveryMemberships().filter {
            pointer != null && it.state == MEMBER && membershipGroupId(it.group) == item.group && it.peer !in item.known &&
                if (isOwned) it.owned else it.coMember
        }
        synchronized(queueLock) {
            val uploads = loadTrackedUploadsLocked(user)
            // Without the upload everybody has the flash already, or it is too old.
            if (uploads.any { it.fileId == item.fileId && it.pendingPeers.isNotEmpty() }) {
                saveTrackedUploadsLocked(
                    user,
                    uploads.map { if (it.fileId == item.fileId) it.copy(pendingPeers = it.pendingPeers + missed.map { row -> row.peer }) else it },
                )
                enqueueOutboundPointers(
                    user,
                    missed.map { row ->
                        item.copy(peer = row.peer, generation = row.generation, toOwner = row.leadsToOwner, known = emptySet())
                    },
                )
            }
            removeOutboundPointer(user, item.fileId, item.peer)
        }
        prunePendingPeersFromUpload(user, item.fileId, setOf(item.peer))
    }

    /** True while a member's flash for the rest of an owned group is still waiting on this phone. */
    fun isForwarding(user: String, group: String): Boolean =
        loadPendingMedia(user).any { it.toOwner && membershipGroupId(it.group) == membershipGroupId(group) }

    private suspend fun prunePendingPeersFromUpload(user: String, fileId: String, peersToRemove: Set<String>) {
        if (peersToRemove.isEmpty()) return
        var becameEmpty = false
        synchronized(queueLock) {
            val uploads = loadTrackedUploadsLocked(user).toMutableList()
            val idx = uploads.indexOfFirst { it.fileId == fileId }
            if (idx >= 0) {
                val remaining = uploads[idx].pendingPeers - peersToRemove
                if (remaining != uploads[idx].pendingPeers) {
                    uploads[idx] = uploads[idx].copy(pendingPeers = remaining)
                    saveTrackedUploadsLocked(user, uploads)
                    if (remaining.isEmpty()) becameEmpty = true
                }
            }
        }
        if (becameEmpty) {
            deleteDelivery(user, fileId)
        }
    }

    private suspend fun syncPendingDownloadsLocked(
        user: String,
        filterPeerId: String? = null,
        expectedMediaId: String? = null,
        generation: Long? = null,
    ) {
        val transport = drive ?: return
        val expectedCanonical = expectedMediaId?.let(::canonicalTransferId)
        val mediaItems = loadPendingMedia(user)
            .filter { filterPeerId.isNullOrBlank() || it.peer == filterPeerId }
            .sortedByDescending { expectedCanonical != null && it.canonicalId == expectedCanonical }
        for (item in mediaItems) {
            coroutineContext.ensureActive()
            if (user != uid() || (generation != null && syncGeneration.get() != generation)) return
            downloadMediaItem(user, transport, item)
        }
        val snapshots = loadPendingSnapshots(user)
            .filter { filterPeerId.isNullOrBlank() || it.peer == filterPeerId }
        for (item in snapshots) {
            coroutineContext.ensureActive()
            if (user != uid() || (generation != null && syncGeneration.get() != generation)) return
            downloadSnapshotItem(user, transport, item)
        }
    }

    /** Single discard helper ensuring `pending.media.<uid>` and notification badges always stay in sync (F015, F166). */
    private fun discardPendingMedia(user: String, route: String, id: String) {
        val canonical = canonicalTransferId(id)
        removePendingMedia(user, route, canonical)
        push.markPendingPeerMediaResolved(user, canonical, route = route)
        push.notifyNotificationsChanged(user, alertNewArrival = false)
    }

    private suspend fun downloadMediaItem(
        user: String,
        transport: PeerDriveTransport,
        item: StoredDriveMediaItem,
    ) {
        val canonicalId = item.canonicalId
        val pointer = item.toPointer()
        if (pointer == null) {
            discardPendingMedia(user, item.route, canonicalId)
            return
        }
        val members = push.deliveryMemberships()
        val sender = members.firstOrNull { it.peer == item.peer && pointer.matches(it, inbound = true) }
        if (sender == null) {
            discardPendingMedia(user, item.route, canonicalId)
            return
        }
        if (alreadyReceived(item.route, canonicalId)) {
            discardPendingMedia(user, item.route, canonicalId)
            if (shouldSendDuplicateAck(item.route, "media", canonicalId)) {
                sendMediaAck(user, sender, pointer)
            }
            return
        }

        val key = activeKey(item.route, "media", canonicalId)
        if (key in activeDownloads.value) return
        activeDownloads.update { it + key }
        stagingDir.mkdirs()
        val cipherFile = File(stagingDir, "dl-cipher-$canonicalId-${UUID.randomUUID()}.bin")
        val plainFile = File(stagingDir, "dl-plain-$canonicalId-${UUID.randomUUID()}.bin")
        var mutableItem = item
        try {
            // Stream ciphertext to disk & decrypt file-to-file to stay well within JVM heap ceiling (F112).
            transport.downloadToFile(
                uid = user,
                fileId = pointer.fileId,
                limit = pointer.size.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES,
                destinationFile = cipherFile,
            )
            pointer.openFileToFile(cipherFile, plainFile)
            cipherFile.delete()

            // Re-verify active account and sender membership post-download BEFORE inbox commit or forwarding (F081).
            coroutineContext.ensureActive()
            if (user != uid()) return
            val postMembers = push.deliveryMemberships()
            val postSender = postMembers.firstOrNull { it.peer == item.peer && pointer.matches(it, inbound = true) }
            if (postSender == null) {
                discardPendingMedia(user, item.route, canonicalId)
                return
            }

            if (!mutableItem.committedToInbox) {
                // Once downloaded and verified, persist the local inbox copy atomically under NonCancellable (F113)
                // so timeout right after download does not discard bytes or write duplicates on forwarding retry (F022).
                withContext(NonCancellable) {
                    if (user != uid()) return@withContext
                    val inbox = MediaStoragePaths.inboxDirectory(files, user).apply { mkdirs() }
                    val ext = PeerDriveMedia.EXTENSIONS[pointer.type]
                    val target = File(inbox, "${MediaStoragePaths.sortableTimestampUuid()}.$ext")
                    val tempInbox = File(inbox, ".${target.name}.${UUID.randomUUID()}.tmp")
                    try {
                        plainFile.copyTo(tempInbox, overwrite = true)
                        try {
                            Files.move(
                                tempInbox.toPath(),
                                target.toPath(),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                            Files.move(tempInbox.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        }
                    } finally {
                        tempInbox.delete()
                    }
                    mutableItem = mutableItem.copy(committedToInbox = true)
                    updatePendingMediaItem(user, mutableItem)
                    val wasPending = push.markPendingPeerMediaResolved(user, canonicalId, route = item.route)
                    onInbox(user)
                    push.notifyNotificationsChanged(user, alertNewArrival = !wasPending)
                }
            }

            // Owner-to-member forwarding (cross-platform peers + native cloud recipients) MUST succeed
            // before marking received, deleting pendingMedia, and sending FPD2 ACK (F022, F045, F081).
            if (postSender.owned) {
                coroutineContext.ensureActive()
                if (user != uid()) return
                // People who joined while this phone was off, and whether the sender reached them itself.
                if (!mutableItem.forwardedToPeers) push.rooms.freshen(user, pointer.group, owned = true)
                val currentMembers = push.memberships()
                val currentSender = currentMembers.firstOrNull {
                    it.peer == item.peer && pointer.matches(it, inbound = true)
                } ?: return
                // Use published profile name or verified senderName — NEVER private local nickname (F076).
                val verifiedSender = push.publishedProfileName(user, currentSender) ?: pointer.senderName.ifBlank { null }

                if (!mutableItem.forwardedToPeers) {
                    val others = pointer.forwardingTargets(currentSender, currentMembers)
                        .filterNot { push.rooms.areConnected(user, it.group, currentSender.peer, it.peer) }
                    if (others.isNotEmpty()) {
                        // Fresh local UUID (F161) and fresh local clock (F176); never swallow errors or CancellationException (F022).
                        enqueueFile(
                            file = plainFile,
                            type = pointer.type,
                            targets = others,
                            id = UUID.randomUUID(),
                            sent = clockMs(),
                            sender = verifiedSender,
                            expectedUser = user,
                            allowActiveSubset = true,
                        )
                    }
                    mutableItem = mutableItem.copy(forwardedToPeers = true)
                    updatePendingMediaItem(user, mutableItem)
                }

                if (!mutableItem.bridgedToCloud) {
                    coroutineContext.ensureActive()
                    if (user != uid()) return
                    bridgePeerMediaToCloud?.invoke(user, pointer.group, plainFile, pointer.type, verifiedSender)
                    mutableItem = mutableItem.copy(bridgedToCloud = true)
                    updatePendingMediaItem(user, mutableItem)
                }
            }

            coroutineContext.ensureActive()
            if (user != uid()) return

            recordReceipt(item.route, canonicalId)
            removePendingMedia(user, item.route, canonicalId)
            sendMediaAck(user, postSender, pointer)
            backgroundWaiters.remove(key)?.complete(Unit)
        } catch (cancelled: CancellationException) {
            // Never swallow cancellation into a premature ACK; keep pendingMedia intact for retry (F022).
            throw cancelled
        } catch (_: UnsupportedDeliveryFormatException) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Peer media uses an unsupported delivery format; waiting for app update")
            push.markPendingPeerMediaResolved(user, canonicalId, route = item.route)
            push.notifyNotificationsChanged(user, alertNewArrival = false)
        } catch (_: CloudKitEnvironmentMismatchException) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Peer media CloudKit environment mismatch; keeping pending")
            push.markPendingPeerMediaResolved(user, canonicalId, route = item.route)
            push.notifyNotificationsChanged(user, alertNewArrival = false)
        } catch (_: DriveFileNotFoundException) {
            discardPendingMedia(user, item.route, canonicalId)
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Drive media download or forwarding deferred")
        } finally {
            cipherFile.delete()
            plainFile.delete()
            activeDownloads.update { it - key }
        }
    }

    private suspend fun downloadSnapshotItem(
        user: String,
        transport: PeerDriveTransport,
        item: StoredDriveSnapshotItem,
    ) {
        val canonicalId = item.canonicalId
        val pointer = item.toPointer()
        if (pointer == null) {
            removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
            return
        }
        val row = push.memberships().firstOrNull { it.peer == item.peer && pointer.matches(it, inbound = true) }
        if (row == null) {
            removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
            return
        }

        val kindTag = if (PeerDriveSnapshot.isOwnerKind(pointer.kind)) "roster" else "profile"
        val key = activeKey(item.scopeKey, kindTag, canonicalId)
        if (key in activeDownloads.value) return
        activeDownloads.update { it + key }
        try {
            val ciphertext = transport.download(
                uid = user,
                fileId = pointer.fileId,
                limit = pointer.size.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES,
            )
            val plaintext = pointer.open(ciphertext)
            coroutineContext.ensureActive()
            if (user != uid()) return

            if (pointer.kind == PeerDriveSnapshot.ROSTER_KIND) {
                if (row.owned || !push.storeRoster(user, row, pointer.sent, plaintext)) {
                    // Reject corrupt roster payloads explicitly instead of silently ACKing them (F168).
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Rejected corrupt FPD3 roster snapshot")
                    removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
                    return
                }
            } else if (pointer.kind == PeerDriveSnapshot.PICTURE_KIND) {
                if (row.owned || !push.storePicture(user, row, plaintext)) {
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Rejected corrupt FPD3 group picture")
                    removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
                    return
                }
            } else if (pointer.kind == PeerDriveSnapshot.PROFILE_KIND) {
                val decoded = decodePeerProfile(plaintext, pointer.sent)
                if (decoded == null) {
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Rejected corrupt FPD3 profile snapshot")
                    removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
                    return
                }
                push.storePeerProfile(user, row, decoded)
                if (row.owned) {
                    // Fan out updated roster to ALL OTHER active cross-platform members of this group (F167).
                    fanOutRoster(user, row.group, excludingPeer = row.peer)
                }
            } else {
                removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
                return
            }

            if (item.route.isNotEmpty()) {
                recordReceipt(item.route, "snap:$canonicalId")
            }
            removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
            val ack = PeerDriveAck(
                kind = if (PeerDriveSnapshot.isOwnerKind(pointer.kind)) PeerDriveAck.Kind.ROSTER else PeerDriveAck.Kind.PROFILE,
                group = pointer.group,
                generation = pointer.generation,
                toOwner = !pointer.toOwner,
                id = pointer.id,
                sent = clockMs(),
            )
            runCatching { push.sendSilentControl(user, item.peer, ack.encode(), pointer.group) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsupportedDeliveryFormatException) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Peer snapshot uses an unsupported delivery format; waiting for app update")
        } catch (_: CloudKitEnvironmentMismatchException) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Peer snapshot CloudKit environment mismatch; keeping pending")
        } catch (_: DriveFileNotFoundException) {
            removePendingSnapshot(user, item.scopeKey, item.kind, canonicalId)
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Drive snapshot download deferred")
        } finally {
            activeDownloads.update { it - key }
        }
    }

    private suspend fun fanOutRoster(user: String, groupId: String, excludingPeer: String) {
        val canonicalGroup = membershipGroupId(groupId)
        val siblings = push.memberships().filter {
            it.owned && it.state == MEMBER &&
                membershipGroupId(it.group) == canonicalGroup &&
                it.peer != excludingPeer
        }
        for (sibling in siblings) {
            coroutineContext.ensureActive()
            if (user != uid()) return
            publishRoster(user, sibling, force = false)
        }
    }

    private suspend fun publishPendingProfilesAndRosters(user: String, generation: Long? = null) {
        val transport = drive ?: return
        val profile = (push.authState.value as? AuthState.SignedIn)
            ?.takeIf { !it.needsProfileSetup && it.user.uid == user }
            ?.user ?: return
        val photo = runCatching { profile.profileJPEG(context) }.getOrNull()
        val nameBytes = clampUtf8(FlashPreview.from(profile.displayName, 1).sender.senderDisplayName().orEmpty(), 109)
            .encodeToByteArray()
        val photoBytes = photo?.takeIf { it.size <= 32_768 } ?: byteArrayOf()
        val profilePayload = byteArrayOf(nameBytes.size.toByte()) + nameBytes + photoBytes
        val digest = sha256Hex(profilePayload)

        for (row in push.memberships()) {
            coroutineContext.ensureActive()
            if (row.state != MEMBER || user != uid() || (generation != null && syncGeneration.get() != generation)) continue
            val key = "${membershipGroupId(row.group)}:${row.peer}:${row.owned}:${row.generation}"
            if (lastProfileDigest[key] != digest) {
                if (uploadAndSendSnapshot(
                        user = user,
                        transport = transport,
                        plaintext = profilePayload,
                        kind = PeerDriveSnapshot.PROFILE_KIND,
                        row = row,
                        toOwner = !row.owned,
                    )
                ) {
                    if (generation == null || syncGeneration.get() == generation) {
                        lastProfileDigest[key] = digest
                    }
                }
            }
            if (row.owned) {
                publishRoster(user, row, force = false, generation = generation)
                publishPicture(user, row, force = false, generation = generation)
            }
        }
    }

    /** Sends the owner's group picture when it is new to this member. The roster says when to draw a member grid instead. */
    private suspend fun publishPicture(
        user: String,
        row: PhoneMembership,
        force: Boolean,
        generation: Long? = null,
    ) {
        if (!row.owned || row.state != MEMBER || user != uid()) return
        val transport = drive ?: return
        val picture = push.pictureSnapshot(user, row) ?: return
        if (generation != null && syncGeneration.get() != generation) return
        val digest = sha256Hex(picture)
        val key = "${membershipGroupId(row.group)}:${row.peer}:${row.generation}"
        if (!force && lastPictureDigest[key] == digest) return
        if (uploadAndSendSnapshot(user, transport, picture, PeerDriveSnapshot.PICTURE_KIND, row, toOwner = false) &&
            (generation == null || syncGeneration.get() == generation)
        ) {
            lastPictureDigest[key] = digest
        }
    }

    private suspend fun publishRoster(
        user: String,
        row: PhoneMembership,
        force: Boolean,
        generation: Long? = null,
    ) {
        if (!row.owned || row.state != MEMBER || user != uid()) return
        val transport = drive ?: return
        // Single canonical encoder preserving showMembers style, member avatars, exact count header, and published names only (F076, F168).
        val snapshot = push.rosterSnapshot(user, row) ?: return
        if (generation != null && syncGeneration.get() != generation) return
        val digest = sha256Hex(snapshot)
        val key = "${membershipGroupId(row.group)}:${row.peer}:${row.generation}"
        if (!force && lastRosterDigest[key] == digest) return
        if (uploadAndSendSnapshot(
                user = user,
                transport = transport,
                plaintext = snapshot,
                kind = PeerDriveSnapshot.ROSTER_KIND,
                row = row,
                toOwner = false,
            )
        ) {
            if (generation == null || syncGeneration.get() == generation) {
                lastRosterDigest[key] = digest
            }
        }
    }

    private suspend fun uploadAndSendSnapshot(
        user: String,
        transport: PeerDriveTransport,
        plaintext: ByteArray,
        kind: Int,
        row: PhoneMembership,
        toOwner: Boolean,
    ): Boolean {
        val id = UUID.randomUUID()
        val canonicalId = canonicalTransferId(id)
        val now = clockMs()
        var uploadedFileId: String? = null
        return try {
            val (ciphertext, key) = PeerDriveSnapshot.seal(
                plaintext = plaintext,
                group = row.group,
                kind = kind,
                id = id,
            )
            val fileId = transport.upload(
                uid = user,
                recipients = emptySet(),
                ciphertext = ciphertext,
                transferId = canonicalId,
                kind = if (PeerDriveSnapshot.isOwnerKind(kind)) "roster" else "profile",
            )
            uploadedFileId = fileId
            recordTrackedUpload(
                user,
                TrackedDriveUpload(
                    transferId = canonicalId,
                    fileId = fileId,
                    pendingPeers = setOf(row.peer),
                    createdAtMs = now,
                ),
            )
            val pointer = PeerDriveSnapshot(
                kind = kind,
                group = row.group,
                generation = row.generation,
                toOwner = toOwner,
                id = id,
                sent = now,
                size = plaintext.size,
                contentKey = key,
                fileId = fileId,
            )
            push.sendSilentControl(user, row.peer, pointer.encode(), row.group)
            true
        } catch (cancelled: CancellationException) {
            if (uploadedFileId != null) {
                withContext(NonCancellable) { deleteDelivery(user, requireNotNull(uploadedFileId)) }
            }
            throw cancelled
        } catch (_: Exception) {
            if (uploadedFileId != null) {
                // Keep TrackedDriveUpload (with empty pendingPeers) until Drive deletion succeeds (F163).
                deleteDelivery(user, requireNotNull(uploadedFileId))
            }
            false
        }
    }

    private fun pruneExpiredLocalState(user: String) {
        if (user != uid()) return
        val now = clockMs()
        val cutoff = now - PeerDriveMedia.DAY_MS
        val expiredMedia = mutableListOf<Pair<String, String>>()
        synchronized(queueLock) {
            val editor = history.edit()
            val media = loadPendingMediaLocked(user)
            val (validMedia, staleMedia) = media.partition { item ->
                val seenAt = minOf(if (item.firstSeenMs > 0L) item.firstSeenMs else item.sent, now)
                seenAt >= cutoff
            }
            if (staleMedia.isNotEmpty()) {
                staleMedia.mapTo(expiredMedia) { it.route to it.canonicalId }
                writePendingMediaToEditor(editor, user, validMedia)
            }

            val snaps = loadPendingSnapshotsLocked(user)
            val validSnaps = snaps.filter { item ->
                val seenAt = minOf(if (item.firstSeenMs > 0L) item.firstSeenMs else item.sent, now)
                seenAt >= cutoff
            }
            if (validSnaps.size != snaps.size) {
                writePendingSnapshotsToEditor(editor, user, validSnaps)
            }

            val outbound = loadOutboundPointersLocked(user)
            val validOutbound = outbound.filter { minOf(it.createdAtMs, now) >= cutoff }
            if (validOutbound.size != outbound.size) {
                writeOutboundPointersToEditor(editor, user, validOutbound)
            }

            // Never drop expired TrackedDriveUploads before remote Drive delete succeeds; retryPendingDeletions deletes them (F163).
            val uploads = loadTrackedUploadsLocked(user)
            val updatedUploads = uploads.map { upload ->
                if (WallClock.elapsed(upload.createdAtMs, now) >= PeerDriveMedia.DAY_MS && upload.pendingPeers.isNotEmpty()) {
                    upload.copy(pendingPeers = emptySet())
                } else {
                    upload
                }
            }
            if (updatedUploads != uploads) {
                writeTrackedUploadsToEditor(editor, user, updatedUploads)
            }
            editor.commit()
        }
        if (expiredMedia.isNotEmpty()) {
            for ((route, mediaId) in expiredMedia) {
                push.markPendingPeerMediaResolved(user, mediaId, route = route)
            }
            push.notifyNotificationsChanged(user, alertNewArrival = false)
        }
    }

    internal fun pendingMediaKey(user: String) = "drive.pending.media.$user"
    internal fun pendingSnapshotsKey(user: String) = "drive.pending.snapshots.$user"
    internal fun trackedUploadsKey(user: String) = "drive.tracked.uploads.$user"
    internal fun outboundPointersKey(user: String) = "drive.outbound.pointers.$user"

    internal fun loadPendingMedia(user: String): List<StoredDriveMediaItem> =
        synchronized(queueLock) { loadPendingMediaLocked(user) }

    private fun loadPendingMediaLocked(user: String): List<StoredDriveMediaItem> {
        val raw = history.getString(pendingMediaKey(user), null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<StoredDriveMediaItem>>(raw) }.getOrDefault(emptyList())
    }

    private fun writePendingMediaToEditor(
        editor: android.content.SharedPreferences.Editor,
        user: String,
        items: List<StoredDriveMediaItem>,
    ) {
        if (items.isEmpty()) editor.remove(pendingMediaKey(user))
        else editor.putString(pendingMediaKey(user), json.encodeToString(items))
    }

    private fun savePendingMediaLocked(user: String, items: List<StoredDriveMediaItem>) {
        val editor = history.edit()
        writePendingMediaToEditor(editor, user, items)
        editor.commit()
    }

    private fun updatePendingMediaItem(user: String, updated: StoredDriveMediaItem) {
        synchronized(queueLock) {
            val current = loadPendingMediaLocked(user)
            val next = current.map {
                if (it.route == updated.route && it.canonicalId == updated.canonicalId) updated else it
            }
            savePendingMediaLocked(user, next)
        }
    }

    private fun removePendingMedia(user: String, route: String, id: String) {
        val canonical = canonicalTransferId(id)
        synchronized(queueLock) {
            val remaining = loadPendingMediaLocked(user).filterNot {
                it.route == route && it.canonicalId == canonical
            }
            savePendingMediaLocked(user, remaining)
        }
    }

    internal fun loadPendingSnapshots(user: String): List<StoredDriveSnapshotItem> =
        synchronized(queueLock) { loadPendingSnapshotsLocked(user) }

    private fun loadPendingSnapshotsLocked(user: String): List<StoredDriveSnapshotItem> {
        val raw = history.getString(pendingSnapshotsKey(user), null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<StoredDriveSnapshotItem>>(raw) }.getOrDefault(emptyList())
    }

    private fun writePendingSnapshotsToEditor(
        editor: android.content.SharedPreferences.Editor,
        user: String,
        items: List<StoredDriveSnapshotItem>,
    ) {
        if (items.isEmpty()) editor.remove(pendingSnapshotsKey(user))
        else editor.putString(pendingSnapshotsKey(user), json.encodeToString(items))
    }

    private fun savePendingSnapshotsLocked(user: String, items: List<StoredDriveSnapshotItem>) {
        val editor = history.edit()
        writePendingSnapshotsToEditor(editor, user, items)
        editor.commit()
    }

    private fun removePendingSnapshot(user: String, scopeKey: String, kind: Int, id: String) {
        val canonical = canonicalTransferId(id)
        synchronized(queueLock) {
            val remaining = loadPendingSnapshotsLocked(user).filterNot {
                it.scopeKey == scopeKey && it.kind == kind && it.canonicalId == canonical
            }
            savePendingSnapshotsLocked(user, remaining)
        }
    }

    internal fun loadTrackedUploads(user: String): List<TrackedDriveUpload> =
        synchronized(queueLock) { loadTrackedUploadsLocked(user) }

    private fun loadTrackedUploadsLocked(user: String): List<TrackedDriveUpload> {
        val raw = history.getString(trackedUploadsKey(user), null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<TrackedDriveUpload>>(raw) }.getOrDefault(emptyList())
    }

    private fun writeTrackedUploadsToEditor(
        editor: android.content.SharedPreferences.Editor,
        user: String,
        items: List<TrackedDriveUpload>,
    ) {
        if (items.isEmpty()) editor.remove(trackedUploadsKey(user))
        else editor.putString(trackedUploadsKey(user), json.encodeToString(items.takeLast(256)))
    }

    private fun saveTrackedUploadsLocked(user: String, items: List<TrackedDriveUpload>) {
        val editor = history.edit()
        writeTrackedUploadsToEditor(editor, user, items)
        editor.commit()
    }

    private fun recordTrackedUpload(user: String, upload: TrackedDriveUpload) {
        synchronized(queueLock) {
            // Key TrackedDriveUpload by fileId so colliding transferIds can never overwrite an unrelated upload (F161).
            val existing = loadTrackedUploadsLocked(user).filterNot { it.fileId == upload.fileId }
            saveTrackedUploadsLocked(user, existing + upload)
        }
    }

    private fun removeTrackedUploadByFileId(user: String, fileId: String) {
        synchronized(queueLock) {
            val remaining = loadTrackedUploadsLocked(user).filterNot { it.fileId == fileId }
            saveTrackedUploadsLocked(user, remaining)
        }
    }

    internal fun loadOutboundPointers(user: String): List<StoredOutboundPointer> =
        synchronized(queueLock) { loadOutboundPointersLocked(user) }

    private fun loadOutboundPointersLocked(user: String): List<StoredOutboundPointer> {
        val raw = history.getString(outboundPointersKey(user), null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<StoredOutboundPointer>>(raw) }.getOrDefault(emptyList())
    }

    private fun writeOutboundPointersToEditor(
        editor: android.content.SharedPreferences.Editor,
        user: String,
        items: List<StoredOutboundPointer>,
    ) {
        if (items.isEmpty()) editor.remove(outboundPointersKey(user))
        else editor.putString(outboundPointersKey(user), json.encodeToString(items.takeLast(256)))
    }

    private fun enqueueOutboundPointers(user: String, additions: List<StoredOutboundPointer>) {
        if (additions.isEmpty()) return
        synchronized(queueLock) {
            val existing = loadOutboundPointersLocked(user).toMutableList()
            for (addition in additions) {
                existing.removeAll { it.fileId == addition.fileId && it.peer == addition.peer }
                existing.add(addition)
            }
            val editor = history.edit()
            writeOutboundPointersToEditor(editor, user, existing)
            editor.commit()
        }
    }

    private fun removeOutboundPointer(user: String, fileId: String, peer: String) {
        synchronized(queueLock) {
            val existing = loadOutboundPointersLocked(user)
            val remaining = existing.filterNot { it.fileId == fileId && it.peer == peer }
            if (remaining.size != existing.size) {
                val editor = history.edit()
                writeOutboundPointersToEditor(editor, user, remaining)
                editor.commit()
            }
        }
    }

    private fun removeOutboundPointersForFile(user: String, fileId: String) {
        synchronized(queueLock) {
            val existing = loadOutboundPointersLocked(user)
            val remaining = existing.filterNot { it.fileId == fileId }
            if (remaining.size != existing.size) {
                val editor = history.edit()
                writeOutboundPointersToEditor(editor, user, remaining)
                editor.commit()
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val PRUNE_INTERVAL_MS: Long = 6L * 3_600_000L
        private const val ROSTER_REQUEST_THROTTLE_MS: Long = 5_000L
        private const val DUPLICATE_ACK_THROTTLE_MS: Long = 5_000L
        private const val MAX_DELETE_RETRY_AGE_MS: Long = 7L * 86_400_000L
    }
}
