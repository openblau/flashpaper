package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER
import com.joeblau.flashpaper.core.model.senderDisplayName
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

internal fun clampUtf8(value: String, limit: Int): String {
    val bytes = value.encodeToByteArray()
    if (bytes.size <= limit) return value.trim()
    var end = limit
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.decodeToString(startIndex = 0, endIndex = end).trim()
}

internal class PeerDriveMissingEmailException(
    val missingCount: Int,
) : CloudSyncError(
    if (missingCount == 1) {
        "Waiting for a cross-platform member to connect Google Drive. Ask them to open Flashpaper and try again."
    } else {
        "Waiting for $missingCount cross-platform members to connect Google Drive. Ask them to open Flashpaper and try again."
    },
)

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
            require(sentAt in now - 86_400..now + 300)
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
 * Carries the Google Drive file ID and fresh 32-byte ChaCha20-Poly1305 content key for an
 * encrypted photo/video stored in the sender's own Google Drive. Zero media transits Flashpaper servers.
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
            (row.owned == toOwner) == inbound

    fun forwardingTargets(sender: PhoneMembership, members: List<PhoneMembership>): List<PhoneMembership> {
        if (!sender.owned || !matches(sender, true)) return emptyList()
        return members.filter {
            it.owned && it.peer != sender.peer && it.group.equals(group, ignoreCase = true) &&
                it.state == MEMBER && it.generation <= sent + DAY_MS
        }
    }

    fun encode(): ByteArray {
        val fileBytes = fileId.encodeToByteArray()
        val cleanSender = clampUtf8(FlashPreview.from(senderName, type).sender, 64)
        val senderBytes = cleanSender.encodeToByteArray()
        require(
            type in 1..4 &&
                generation > 0 &&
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
            require(generation > 0 && sent in now - DAY_MS..now + 300_000L)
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
            (row.owned == toOwner) == inbound

    fun encode(): ByteArray {
        require(generation > 0)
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
            require(generation > 0 && sent in now - PeerDriveMedia.DAY_MS..now + 300_000L)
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
 * Encrypted Google Drive pointer for member profile photo (`kind = 6`) or owner group roster (`kind = 7`).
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
            (kind == PROFILE_KIND || (kind == ROSTER_KIND && !toOwner)) &&
                generation > 0 &&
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
            require(flags in 0..1 && (kind == PROFILE_KIND || (kind == ROSTER_KIND && flags == 0)))
            val id = UUID(buf.long, buf.long)
            val sent = buf.long
            require(generation > 0 && sent in now - PeerDriveMedia.DAY_MS..now + 300_000L)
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
    fun readerEmail(uid: String): String?

    suspend fun upload(
        uid: String,
        recipients: Set<String>,
        ciphertext: ByteArray,
        transferId: String,
        kind: String,
    ): String

    suspend fun download(uid: String, fileId: String, limit: Long): ByteArray

    suspend fun delete(uid: String, fileId: String)

    suspend fun pruneExpired(uid: String, maxAgeMs: Long = PeerDriveMedia.DAY_MS)
}

internal class GoogleDrivePeerTransport(
    private val driveAccess: () -> DriveAccess,
) : PeerDriveTransport {
    override fun readerEmail(uid: String): String? =
        normalizeDriveEmail(driveAccess().readerEmailOrNull(uid))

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
        ownerEmail = readerEmail(uid),
    )

    override suspend fun download(uid: String, fileId: String, limit: Long): ByteArray =
        driveAccess().files.download(uid, fileId, limit)

    override suspend fun delete(uid: String, fileId: String) {
        driveAccess().files.delete(uid, fileId)
    }

    override suspend fun pruneExpired(uid: String, maxAgeMs: Long) {
        driveAccess().files.pruneExpiredPeerDeliveries(uid, maxAgeMs)
    }
}

@Serializable
private data class StoredDriveMediaItem(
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
        fun from(peer: String, route: String, pointer: PeerDriveMedia) = StoredDriveMediaItem(
            peer = peer,
            route = route,
            type = pointer.type,
            group = pointer.group,
            generation = pointer.generation,
            toOwner = pointer.toOwner,
            id = pointer.id.toString(),
            sent = pointer.sent,
            size = pointer.size,
            contentKeyB64 = pointer.contentKey.web64(),
            fileId = pointer.fileId,
            senderName = pointer.senderName,
        )
    }
}

@Serializable
private data class StoredDriveSnapshotItem(
    val peer: String,
    val kind: Int,
    val group: String,
    val generation: Long,
    val toOwner: Boolean,
    val id: String,
    val sent: Long,
    val size: Int,
    val contentKeyB64: String,
    val fileId: String,
) {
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
        fun from(peer: String, pointer: PeerDriveSnapshot) = StoredDriveSnapshotItem(
            peer = peer,
            kind = pointer.kind,
            group = pointer.group,
            generation = pointer.generation,
            toOwner = pointer.toOwner,
            id = pointer.id.toString(),
            sent = pointer.sent,
            size = pointer.size,
            contentKeyB64 = pointer.contentKey.web64(),
            fileId = pointer.fileId,
        )
    }
}

@Serializable
private data class TrackedDriveUpload(
    val transferId: String,
    val fileId: String,
    val pendingPeers: Set<String>,
    val createdAtMs: Long,
)

/**
 * User-owned Google Drive delivery engine for cross-platform (iPhone ↔ Android) paired groups.
 * Senders upload encrypted blobs ONCE to their own Google Drive with named reader permissions,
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
) {
    private val files = context.filesDir
    private val root = File(context.noBackupFilesDir, "peer-media")
    private val history = context.getSharedPreferences("peer_media_receipts", Context.MODE_PRIVATE)
    private val queueLock = Any()
    private val syncMutex = Mutex()
    private val activeDownloads = MutableStateFlow(emptySet<String>())
    val isReceiving = activeDownloads.map { it.isNotEmpty() }.distinctUntilChanged()
    private val backgroundWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val lastProfileDigest = ConcurrentHashMap<String, String>()
    private val lastRosterDigest = ConcurrentHashMap<String, String>()
    private val lastRosterRequestMs = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastDrivePruneMs: Long = 0L
    @Volatile
    private var syncJob: Job? = null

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
                sent = System.currentTimeMillis(),
            )
            runCatching { push.sendSilentControl(user, row.peer, ack.encode()) }
        }
    }

    @Synchronized fun stop() {
        syncJob?.cancel()
        syncJob = null
    }

    @Synchronized
    fun onAccountTransition() {
        syncJob?.cancel()
        syncJob = null
        val waiters = backgroundWaiters.values.toList()
        backgroundWaiters.clear()
        waiters.forEach { it.cancel() }
        lastProfileDigest.clear()
        lastRosterDigest.clear()
        lastRosterRequestMs.clear()
    }

    @Synchronized
    fun deleteAccountTransferData(routes: Set<String>) {
        onAccountTransition()
        synchronized(queueLock) {
            val editor = history.edit()
            for (route in routes) {
                val directory = File(root, route)
                if (directory.exists() && !directory.deleteRecursively()) {
                    throw IOException("Unable to delete account peer media.")
                }
                editor.remove("ids.$route").remove(route).remove("updated.$route")
            }
            check(editor.commit()) { "Unable to delete account peer transfer receipts." }
        }
    }

    fun refresh() {
        pruneRouteMetadata(System.currentTimeMillis())
        val current = syncJob
        if (current?.isActive == true) return
        syncJob = scope.launch(Dispatchers.IO) {
            val user = uid() ?: return@launch
            pruneExpiredLocalState(user)
            syncPendingDownloads(user)
            publishPendingProfilesAndRosters(user)
            val now = System.currentTimeMillis()
            if (drive != null && now - lastDrivePruneMs >= PRUNE_INTERVAL_MS) {
                lastDrivePruneMs = now
                runCatching { drive.pruneExpired(user) }
            }
        }
    }

    private fun readOrderedReceipts(route: String): LinkedHashSet<String> {
        val ordered = LinkedHashSet<String>()
        val csv = history.getString("ids.$route", null)
        if (!csv.isNullOrEmpty()) {
            csv.split(",").filterTo(ordered) { it.isNotEmpty() }
        }
        runCatching { history.getStringSet(route, null) }.getOrNull()?.let { legacy ->
            ordered.addAll(legacy)
        }
        return ordered
    }

    fun alreadyReceived(route: String, id: String): Boolean = synchronized(queueLock) {
        id in readOrderedReceipts(route)
    }

    private fun recordReceipt(route: String, id: String) {
        synchronized(queueLock) {
            val receipts = readOrderedReceipts(route)
            receipts.add(id)
            val trimmed = receipts.toList().takeLast(2048)
            history.edit()
                .putString("ids.$route", trimmed.joinToString(","))
                .putLong("updated.$route", System.currentTimeMillis())
                .remove(route)
                .commit()
        }
    }

    internal fun retireRoute(route: String) {
        synchronized(queueLock) {
            history.edit().remove("ids.$route").remove(route).remove("updated.$route").commit()
        }
        runCatching { File(root, route).deleteRecursively() }
    }

    internal fun retireChannel(channel: PeerChannel) {
        retireRoute(channel.incoming)
        refresh()
    }

    internal fun migrateChannel(old: PeerChannel, new: PeerChannel) {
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
                if (key.startsWith("updated.") && value is Long && value < now - 2 * PeerDriveMedia.DAY_MS) {
                    val route = key.removePrefix("updated.")
                    changes.remove(key).remove("ids.$route").remove(route)
                } else if (key.startsWith("ids.") || value is Set<*>) {
                    // Histories written before route stamps existed start their retention now (#85 C0141).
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
        timeoutMs: Long = 15_000L,
    ): Boolean = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext false
        if (drive == null) return@withContext false

        if (expectedMediaId != null) {
            val pending = loadPendingMedia(user)
            val matching = pending.firstOrNull { it.id.equals(expectedMediaId, ignoreCase = true) }
            if (matching != null && alreadyReceived(matching.route, matching.id)) {
                removePendingMedia(user, matching.id)
                return@withContext true
            }
        }

        val result = withTimeoutOrNull(timeoutMs) {
            syncPendingDownloads(user, filterPeerId = peerId, expectedMediaId = expectedMediaId)
            if (expectedMediaId == null) {
                true
            } else {
                loadPendingMedia(user).none { it.id.equals(expectedMediaId, ignoreCase = true) }
            }
        }
        result == true
    }

    /**
     * Uploads one encrypted blob per group to the sender's own Google Drive, grants named reader
     * access to every target peer's verified Google Drive email, and delivers `FPD1` pointers over `peerPush`.
     */
    suspend fun enqueue(
        bytes: ByteArray,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID = UUID.randomUUID(),
        sent: Long = System.currentTimeMillis(),
        sender: String? = null,
    ) = withContext(Dispatchers.IO) {
        require(bytes.size in 1..PeerDriveMedia.MAX_SIZE && type in 1..4 && targets.isNotEmpty())
        val user = requireNotNull(uid())
        val transport = drive ?: throw CloudSyncError.PermissionDenied("Allow Google Drive access to share media.")
        val current = push.memberships()
        require(targets.all { it.state == MEMBER && it in current })

        val byGroup = targets.groupBy { it.group.lowercase(Locale.ROOT) }
        for ((_, groupTargets) in byGroup) {
            val groupId = groupTargets.first().group
            val recipientEmails = LinkedHashSet<String>(groupTargets.size)
            var missingDriveCount = 0
            for (row in groupTargets) {
                val email = push.driveEmail(user, row.peer)
                if (email != null) {
                    recipientEmails.add(email)
                } else {
                    missingDriveCount++
                }
            }
            if (missingDriveCount > 0) {
                scope.launch(Dispatchers.IO) { runCatching { push.announceDriveInfoToPeers(force = true) } }
                throw PeerDriveMissingEmailException(missingDriveCount)
            }

            val (ciphertext, contentKey) = PeerDriveMedia.seal(
                plaintext = bytes,
                group = groupId,
                type = type,
                id = id,
            )
            val fileId = transport.upload(
                uid = user,
                recipients = recipientEmails,
                ciphertext = ciphertext,
                transferId = id.toString(),
                kind = if (type >= 3) "video" else "photo",
            )

            recordTrackedUpload(
                user,
                TrackedDriveUpload(
                    transferId = id.toString(),
                    fileId = fileId,
                    pendingPeers = groupTargets.map { it.peer }.toSet(),
                    createdAtMs = sent,
                ),
            )

            var sentCount = 0
            val cleanSender = clampUtf8(FlashPreview.from(sender, type).sender, 64)
            for (row in groupTargets) {
                val pointer = PeerDriveMedia(
                    type = type,
                    group = row.group,
                    generation = row.generation,
                    toOwner = !row.owned,
                    id = id,
                    sent = sent,
                    size = bytes.size,
                    contentKey = contentKey,
                    fileId = fileId,
                    senderName = cleanSender,
                )
                try {
                    push.sendMediaPointer(user, row.peer, pointer)
                    sentCount++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Peer media pointer delivery deferred for one recipient")
                }
            }

            if (sentCount == 0) {
                removeTrackedUpload(user, id.toString())
                runCatching { transport.delete(user, fileId) }
                throw IOException("Couldn’t deliver this flash to any group member. Check your connection and try again.")
            }
        }
    }

    internal fun enqueuePendingMedia(user: String, peer: String, route: String, pointer: PeerDriveMedia) {
        synchronized(queueLock) {
            val list = loadPendingMediaLocked(user).filterNot { it.id.equals(pointer.id.toString(), ignoreCase = true) }
            val next = (list + StoredDriveMediaItem.from(peer, route, pointer)).takeLast(128)
            savePendingMediaLocked(user, next)
        }
    }

    internal fun handleIncomingSnapshot(user: String, peer: String, pointer: PeerDriveSnapshot) {
        synchronized(queueLock) {
            val list = loadPendingSnapshotsLocked(user).filterNot { it.id.equals(pointer.id.toString(), ignoreCase = true) }
            val next = (list + StoredDriveSnapshotItem.from(peer, pointer)).takeLast(64)
            savePendingSnapshotsLocked(user, next)
        }
        refresh()
    }

    internal fun handleAck(user: String, peer: String, ack: PeerDriveAck) {
        scope.launch(Dispatchers.IO) {
            if (user != uid()) return@launch
            val row = push.memberships().firstOrNull { it.peer == peer && ack.matches(it, inbound = true) } ?: return@launch
            if (ack.kind == PeerDriveAck.Kind.ROSTER_REQUEST) {
                if (!row.owned) return@launch
                val key = "${row.group}:${row.peer}"
                val now = System.currentTimeMillis()
                val prev = lastRosterRequestMs[key] ?: 0L
                if (now - prev < 5_000L) return@launch
                lastRosterRequestMs[key] = now
                publishRoster(user, row, force = true)
                return@launch
            }

            var fileToDelete: String? = null
            synchronized(queueLock) {
                val uploads = loadTrackedUploadsLocked(user).toMutableList()
                val idx = uploads.indexOfFirst { it.transferId.equals(ack.id.toString(), ignoreCase = true) }
                if (idx >= 0) {
                    val item = uploads[idx]
                    val remaining = item.pendingPeers - peer
                    if (remaining.isEmpty()) {
                        fileToDelete = item.fileId
                        uploads.removeAt(idx)
                    } else {
                        uploads[idx] = item.copy(pendingPeers = remaining)
                    }
                    saveTrackedUploadsLocked(user, uploads)
                }
            }
            if (fileToDelete != null) {
                runCatching { drive?.delete(user, requireNotNull(fileToDelete)) }
            }
        }
    }

    internal suspend fun sendMediaAck(user: String, peer: String, pointer: PeerDriveMedia) {
        val ack = PeerDriveAck(
            kind = PeerDriveAck.Kind.MEDIA,
            group = pointer.group,
            generation = pointer.generation,
            toOwner = !pointer.toOwner,
            id = pointer.id,
            sent = System.currentTimeMillis(),
        )
        runCatching { push.sendSilentControl(user, peer, ack.encode()) }
    }

    private suspend fun syncPendingDownloads(
        user: String,
        filterPeerId: String? = null,
        expectedMediaId: String? = null,
    ) = syncMutex.withLock {
        val transport = drive ?: return@withLock
        val mediaItems = loadPendingMedia(user)
            .filter { filterPeerId.isNullOrBlank() || it.peer == filterPeerId }
            .sortedByDescending { expectedMediaId != null && it.id.equals(expectedMediaId, ignoreCase = true) }
        for (item in mediaItems) {
            if (user != uid()) return@withLock
            downloadMediaItem(user, transport, item)
        }
        val snapshots = loadPendingSnapshots(user)
            .filter { filterPeerId.isNullOrBlank() || it.peer == filterPeerId }
        for (item in snapshots) {
            if (user != uid()) return@withLock
            downloadSnapshotItem(user, transport, item)
        }
    }

    private suspend fun downloadMediaItem(
        user: String,
        transport: PeerDriveTransport,
        item: StoredDriveMediaItem,
    ) {
        val pointer = item.toPointer()
        if (pointer == null) {
            removePendingMedia(user, item.id)
            return
        }
        val members = push.memberships()
        val sender = members.firstOrNull { it.peer == item.peer && pointer.matches(it, inbound = true) }
        if (sender == null) {
            removePendingMedia(user, item.id)
            return
        }
        if (alreadyReceived(item.route, item.id)) {
            removePendingMedia(user, item.id)
            sendMediaAck(user, item.peer, pointer)
            return
        }

        activeDownloads.update { it + item.id }
        try {
            val ciphertext = transport.download(
                uid = user,
                fileId = pointer.fileId,
                limit = pointer.size.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES,
            )
            val plaintext = pointer.open(ciphertext)

            val others = pointer.forwardingTargets(sender, members)
            if (sender.owned && others.isNotEmpty()) {
                val verifiedSender = push.labelForPeer(user, item.peer) ?: pointer.senderName.ifBlank { null }
                runCatching {
                    enqueue(plaintext, pointer.type, others, pointer.id, pointer.sent, sender = verifiedSender)
                }.onFailure {
                    FirebaseRuntime.safeLogWarn("PeerMedia", "Forwarding member flash to other paired peers deferred")
                }
            }

            if (user != uid() || sender !in push.memberships()) return
            val inbox = MediaStoragePaths.inboxDirectory(files, user).apply { mkdirs() }
            val ext = PeerDriveMedia.EXTENSIONS[pointer.type]
            val target = File(inbox, "${MediaStoragePaths.sortableTimestampUuid()}.$ext")
            MediaStoragePaths.writeAtomically(target, plaintext)

            recordReceipt(item.route, item.id)
            removePendingMedia(user, item.id)

            val wasPending = push.markPendingPeerMediaResolved(user, item.id)
            onInbox(user)
            push.notifyNotificationsChanged(user, alertNewArrival = !wasPending)

            sendMediaAck(user, item.peer, pointer)
            backgroundWaiters.remove(item.id)?.complete(Unit)
        } catch (_: DriveFileNotFoundException) {
            removePendingMedia(user, item.id)
            push.markPendingPeerMediaResolved(user, item.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Drive media download deferred")
        } finally {
            activeDownloads.update { it - item.id }
        }
    }

    private suspend fun downloadSnapshotItem(
        user: String,
        transport: PeerDriveTransport,
        item: StoredDriveSnapshotItem,
    ) {
        val pointer = item.toPointer()
        if (pointer == null) {
            removePendingSnapshot(user, item.id)
            return
        }
        val row = push.memberships().firstOrNull { it.peer == item.peer && pointer.matches(it, inbound = true) }
        if (row == null) {
            removePendingSnapshot(user, item.id)
            return
        }

        activeDownloads.update { it + item.id }
        try {
            val ciphertext = transport.download(
                uid = user,
                fileId = pointer.fileId,
                limit = pointer.size.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES,
            )
            val plaintext = pointer.open(ciphertext)
            if (pointer.kind == PeerDriveSnapshot.ROSTER_KIND && !row.owned) {
                push.storeRoster(user, row, pointer.sent, plaintext)
            } else if (pointer.kind == PeerDriveSnapshot.PROFILE_KIND) {
                push.storePeerProfileSnapshot(user, row, plaintext)
                if (row.owned) publishRoster(user, row, force = false)
            }
            removePendingSnapshot(user, item.id)
            val ack = PeerDriveAck(
                kind = if (pointer.kind == PeerDriveSnapshot.ROSTER_KIND) PeerDriveAck.Kind.ROSTER else PeerDriveAck.Kind.PROFILE,
                group = pointer.group,
                generation = pointer.generation,
                toOwner = !pointer.toOwner,
                id = pointer.id,
                sent = System.currentTimeMillis(),
            )
            runCatching { push.sendSilentControl(user, item.peer, ack.encode()) }
        } catch (_: DriveFileNotFoundException) {
            removePendingSnapshot(user, item.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerMedia", "Drive snapshot download deferred")
        } finally {
            activeDownloads.update { it - item.id }
        }
    }

    private suspend fun publishPendingProfilesAndRosters(user: String) {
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
            if (row.state != MEMBER || user != uid()) continue
            val email = push.driveEmail(user, row.peer) ?: continue
            val key = "${row.group}:${row.peer}:${row.owned}:${row.generation}"
            if (lastProfileDigest[key] != digest) {
                if (uploadAndSendSnapshot(
                        user = user,
                        transport = transport,
                        plaintext = profilePayload,
                        kind = PeerDriveSnapshot.PROFILE_KIND,
                        row = row,
                        toOwner = !row.owned,
                        recipientEmail = email,
                    )
                ) {
                    lastProfileDigest[key] = digest
                }
            }
            if (row.owned) {
                publishRoster(user, row, force = false)
            }
        }
    }

    private suspend fun publishRoster(user: String, row: PhoneMembership, force: Boolean) {
        if (!row.owned || row.state != MEMBER || user != uid()) return
        val transport = drive ?: return
        val email = push.driveEmail(user, row.peer) ?: return
        val snapshot = buildOwnerRosterPayload(user, row) ?: return
        val digest = sha256Hex(snapshot)
        val key = "${row.group}:${row.peer}:${row.generation}"
        if (!force && lastRosterDigest[key] == digest) return
        if (uploadAndSendSnapshot(
                user = user,
                transport = transport,
                plaintext = snapshot,
                kind = PeerDriveSnapshot.ROSTER_KIND,
                row = row,
                toOwner = false,
                recipientEmail = email,
            )
        ) {
            lastRosterDigest[key] = digest
        }
    }

    private suspend fun buildOwnerRosterPayload(user: String, viewer: PhoneMembership): ByteArray? {
        val owner = (push.authState.value as? AuthState.SignedIn)
            ?.takeIf { it.user.uid == user }
            ?.user ?: return null
        val ownerPhoto = runCatching { owner.profileJPEG(context) }.getOrNull()?.takeIf { it.size <= 32_768 } ?: byteArrayOf()
        val people = mutableListOf<Pair<String, ByteArray>>()
        people += clampUtf8(FlashPreview.from(owner.displayName, 1).sender.senderDisplayName().orEmpty(), 109) to ownerPhoto

        val group = push.ownedGroupSnapshot(viewer.group)
        if (group != null) {
            for (member in group.members) {
                if (member.isOwner || !member.isAccepted || member.uid == user) continue
                val clean = clampUtf8(FlashPreview.from(member.displayName, 1).sender.senderDisplayName().orEmpty(), 109)
                people += clean to byteArrayOf()
            }
        }
        for (other in push.memberships()) {
            if (!other.owned || !other.group.equals(viewer.group, ignoreCase = true) ||
                other.state != MEMBER || other.peer == viewer.peer
            ) continue
            val name = push.labelForPeer(user, other.peer) ?: "Member"
            val clean = clampUtf8(FlashPreview.from(name, 1).sender.senderDisplayName().orEmpty(), 109)
            people += clean to byteArrayOf()
        }

        val capped = people.take(1024)
        val out = ByteArrayOutputStream()
        out.write(0) // style = 0
        out.write((capped.size ushr 8) and 0xFF)
        out.write(capped.size and 0xFF)
        for ((name, jpeg) in capped) {
            val nameBytes = name.encodeToByteArray()
            val photoBytes = if (out.size() + 3 + nameBytes.size + jpeg.size <= PHONE_ROSTER_MAX_PAYLOAD_BYTES) {
                jpeg
            } else {
                byteArrayOf()
            }
            if (out.size() + 3 + nameBytes.size + photoBytes.size > PHONE_ROSTER_MAX_PAYLOAD_BYTES) break
            out.write(nameBytes.size and 0xFF)
            out.write(nameBytes)
            out.write((photoBytes.size ushr 8) and 0xFF)
            out.write(photoBytes.size and 0xFF)
            out.write(photoBytes)
        }
        return out.toByteArray().takeIf { it.size in 6..PHONE_ROSTER_MAX_PAYLOAD_BYTES }
    }

    private suspend fun uploadAndSendSnapshot(
        user: String,
        transport: PeerDriveTransport,
        plaintext: ByteArray,
        kind: Int,
        row: PhoneMembership,
        toOwner: Boolean,
        recipientEmail: String,
    ): Boolean {
        val id = UUID.randomUUID()
        val now = System.currentTimeMillis()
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
                recipients = setOf(recipientEmail),
                ciphertext = ciphertext,
                transferId = id.toString(),
                kind = if (kind == PeerDriveSnapshot.ROSTER_KIND) "roster" else "profile",
            )
            uploadedFileId = fileId
            recordTrackedUpload(
                user,
                TrackedDriveUpload(
                    transferId = id.toString(),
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
            push.sendSilentControl(user, row.peer, pointer.encode())
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (uploadedFileId != null) {
                removeTrackedUpload(user, id.toString())
                runCatching { transport.delete(user, requireNotNull(uploadedFileId)) }
            }
            false
        }
    }

    private fun pruneExpiredLocalState(user: String) {
        val cutoff = System.currentTimeMillis() - PeerDriveMedia.DAY_MS
        val expiredFiles = mutableListOf<String>()
        synchronized(queueLock) {
            val validMedia = loadPendingMediaLocked(user).filter { it.sent >= cutoff }
            savePendingMediaLocked(user, validMedia)

            val validSnaps = loadPendingSnapshotsLocked(user).filter { it.sent >= cutoff }
            savePendingSnapshotsLocked(user, validSnaps)

            val (expired, active) = loadTrackedUploadsLocked(user).partition { it.createdAtMs < cutoff }
            if (expired.isNotEmpty()) {
                saveTrackedUploadsLocked(user, active)
                expired.mapTo(expiredFiles) { it.fileId }
            }
        }
        for (fileId in expiredFiles) {
            scope.launch(Dispatchers.IO) { runCatching { drive?.delete(user, fileId) } }
        }
    }

    private fun pendingMediaKey(user: String) = "drive.pending.media.$user"
    private fun pendingSnapshotsKey(user: String) = "drive.pending.snapshots.$user"
    private fun trackedUploadsKey(user: String) = "drive.tracked.uploads.$user"

    private fun loadPendingMedia(user: String): List<StoredDriveMediaItem> =
        synchronized(queueLock) { loadPendingMediaLocked(user) }

    private fun loadPendingMediaLocked(user: String): List<StoredDriveMediaItem> {
        val raw = history.getString(pendingMediaKey(user), null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<StoredDriveMediaItem>>(raw) }.getOrDefault(emptyList())
    }

    private fun savePendingMediaLocked(user: String, items: List<StoredDriveMediaItem>) {
        if (items.isEmpty()) {
            history.edit().remove(pendingMediaKey(user)).commit()
        } else {
            history.edit().putString(pendingMediaKey(user), Json.encodeToString(items)).commit()
        }
    }

    private fun removePendingMedia(user: String, id: String) {
        synchronized(queueLock) {
            val remaining = loadPendingMediaLocked(user).filterNot { it.id.equals(id, ignoreCase = true) }
            savePendingMediaLocked(user, remaining)
        }
    }

    private fun loadPendingSnapshots(user: String): List<StoredDriveSnapshotItem> =
        synchronized(queueLock) { loadPendingSnapshotsLocked(user) }

    private fun loadPendingSnapshotsLocked(user: String): List<StoredDriveSnapshotItem> {
        val raw = history.getString(pendingSnapshotsKey(user), null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<StoredDriveSnapshotItem>>(raw) }.getOrDefault(emptyList())
    }

    private fun savePendingSnapshotsLocked(user: String, items: List<StoredDriveSnapshotItem>) {
        if (items.isEmpty()) {
            history.edit().remove(pendingSnapshotsKey(user)).commit()
        } else {
            history.edit().putString(pendingSnapshotsKey(user), Json.encodeToString(items)).commit()
        }
    }

    private fun removePendingSnapshot(user: String, id: String) {
        synchronized(queueLock) {
            val remaining = loadPendingSnapshotsLocked(user).filterNot { it.id.equals(id, ignoreCase = true) }
            savePendingSnapshotsLocked(user, remaining)
        }
    }

    private fun loadTrackedUploadsLocked(user: String): List<TrackedDriveUpload> {
        val raw = history.getString(trackedUploadsKey(user), null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<TrackedDriveUpload>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveTrackedUploadsLocked(user: String, items: List<TrackedDriveUpload>) {
        if (items.isEmpty()) {
            history.edit().remove(trackedUploadsKey(user)).commit()
        } else {
            history.edit().putString(trackedUploadsKey(user), Json.encodeToString(items.takeLast(256))).commit()
        }
    }

    private fun recordTrackedUpload(user: String, upload: TrackedDriveUpload) {
        synchronized(queueLock) {
            val existing = loadTrackedUploadsLocked(user).filterNot { it.transferId == upload.transferId }
            saveTrackedUploadsLocked(user, existing + upload)
        }
    }

    private fun removeTrackedUpload(user: String, transferId: String) {
        synchronized(queueLock) {
            val remaining = loadTrackedUploadsLocked(user).filterNot { it.transferId == transferId }
            saveTrackedUploadsLocked(user, remaining)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val PRUNE_INTERVAL_MS: Long = 6L * 3_600_000L
    }
}
