package com.joeblau.flashpaper.core.crypto

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Compact Base64 serializer for binary fields inside [VideoEnvelopeManifest] and [WrappedRecipientPacket].
 */
object Base64ByteArraySerializer : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.joeblau.flashpaper.core.crypto.Base64ByteArray", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ByteArray) {
        encoder.encodeString(Base64.getEncoder().encodeToString(value))
    }

    override fun deserialize(decoder: Decoder): ByteArray =
        Base64.getDecoder().decode(decoder.decodeString())
}

/**
 * Domain-specific validation failures thrown during [VideoEnvelopeCodec.seal].
 */
sealed class VideoEnvelopeException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class NoRecipientsInGroup(
        message: String = "There are no other participants in this group yet.",
    ) : VideoEnvelopeException(message)

    class EmptyVideoPayload(
        message: String = "Video payload must not be empty.",
    ) : VideoEnvelopeException(message)

    class VideoTooLarge(
        message: String = "Video payload exceeds the 64 MiB limit.",
    ) : VideoEnvelopeException(message)
}

@Serializable
internal class VideoKeyMaterial(
    @Serializable(with = Base64ByteArraySerializer::class)
    val key: ByteArray,
    val receiptId: String,
)

/**
 * Per-recipient wrapped 256-bit content key packet and capability receipt digest inside [VideoEnvelopeManifest].
 * 1:1 mirror of `VideoEnvelope.Packet` in `apple/Flashpaper/Types/World/CloudKit/VideoEnvelope.swift`.
 */
@Serializable
data class WrappedRecipientPacket(
    @Serializable(with = Base64ByteArraySerializer::class)
    val ephemeralPublicKey: ByteArray,
    @Serializable(with = Base64ByteArraySerializer::class)
    val ciphertext: ByteArray,
    @Serializable(with = Base64ByteArraySerializer::class)
    val signature: ByteArray,
    @Serializable(with = Base64ByteArraySerializer::class)
    val receiptHash: ByteArray,
) {
    fun toSealedPayload(): SealedPayload = SealedPayload(
        ephemeralPublicKey = ephemeralPublicKey.copyOf(),
        ciphertext = ciphertext.copyOf(),
        signature = signature.copyOf(),
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WrappedRecipientPacket) return false
        return ephemeralPublicKey.contentEquals(other.ephemeralPublicKey) &&
            ciphertext.contentEquals(other.ciphertext) &&
            signature.contentEquals(other.signature) &&
            receiptHash.contentEquals(other.receiptHash)
    }

    override fun hashCode(): Int {
        var result = ephemeralPublicKey.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + signature.contentHashCode()
        result = 31 * result + receiptHash.contentHashCode()
        return result
    }

    override fun toString(): String =
        "WrappedRecipientPacket(ephemeralPublicKey=${ephemeralPublicKey.size}B, " +
            "ciphertext=${ciphertext.size}B, signature=${signature.size}B, receiptHash=${receiptHash.size}B)"

    companion object {
        fun from(wrapped: SealedPayload, receiptHash: ByteArray): WrappedRecipientPacket =
            WrappedRecipientPacket(
                ephemeralPublicKey = wrapped.ephemeralPublicKey.copyOf(),
                ciphertext = wrapped.ciphertext.copyOf(),
                signature = wrapped.signature.copyOf(),
                receiptHash = receiptHash.copyOf(),
            )
    }
}

/**
 * Signed manifest committing to the protocol version, target group, sender Ed25519 public key,
 * notification string, SHA-256 digest of the encrypted video blob, and every recipient's wrapped packet.
 * 1:1 mirror of `VideoEnvelope.Manifest` in `apple/Flashpaper/Types/World/CloudKit/VideoEnvelope.swift`.
 */
@Serializable
data class VideoEnvelopeManifest(
    val version: Int = Constants.VIDEO_ENVELOPE_VERSION,
    val groupId: String = "",
    @Serializable(with = Base64ByteArraySerializer::class)
    val senderSigningKey: ByteArray,
    val notification: String = "",
    @Serializable(with = Base64ByteArraySerializer::class)
    val ciphertextHash: ByteArray,
    val packets: Map<String, WrappedRecipientPacket>,
    val aadBound: Boolean? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoEnvelopeManifest) return false
        return version == other.version &&
            groupId == other.groupId &&
            senderSigningKey.contentEquals(other.senderSigningKey) &&
            notification == other.notification &&
            ciphertextHash.contentEquals(other.ciphertextHash) &&
            packets == other.packets &&
            aadBound == other.aadBound
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + groupId.hashCode()
        result = 31 * result + senderSigningKey.contentHashCode()
        result = 31 * result + notification.hashCode()
        result = 31 * result + ciphertextHash.contentHashCode()
        result = 31 * result + packets.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoEnvelopeManifest(version=$version, groupId='$groupId', " +
            "senderSigningKey=${senderSigningKey.size}B, ciphertextHash=${ciphertextHash.size}B, " +
            "recipientCount=${packets.size})"
}

/**
 * Lightweight header-only view of a [SealedVideoEnvelope] for inbox scans without downloading the video blob.
 */
data class VideoEnvelopeHeader(
    val envelopeId: String,
    val groupId: String,
    val manifestBytes: ByteArray,
    val manifestSignature: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoEnvelopeHeader) return false
        return envelopeId == other.envelopeId &&
            groupId == other.groupId &&
            manifestBytes.contentEquals(other.manifestBytes) &&
            manifestSignature.contentEquals(other.manifestSignature)
    }

    override fun hashCode(): Int {
        var result = envelopeId.hashCode()
        result = 31 * result + groupId.hashCode()
        result = 31 * result + manifestBytes.contentHashCode()
        result = 31 * result + manifestSignature.contentHashCode()
        return result
    }

    override fun toString(): String =
        "VideoEnvelopeHeader(envelopeId='$envelopeId', groupId='$groupId', " +
            "manifestBytes=${manifestBytes.size}B, signature=${manifestSignature.size}B)"
}

/**
 * Receipt record metadata used to gate shared video cleanup until every recipient acknowledges delivery.
 */
data class VideoReceiptHeader(
    val receiptId: String,
    val envelopeId: String,
    val groupId: String? = null,
)

/**
 * Complete sealed v1 video envelope ready for Cloud Firestore header + Cloud Storage blob upload.
 */
data class SealedVideoEnvelope(
    val envelopeId: String,
    val groupId: String,
    val manifest: VideoEnvelopeManifest,
    val manifestBytes: ByteArray,
    val manifestSignature: ByteArray,
    val ciphertext: ByteArray,
) {
    fun toHeader(): VideoEnvelopeHeader = VideoEnvelopeHeader(
        envelopeId = envelopeId,
        groupId = groupId,
        manifestBytes = manifestBytes.copyOf(),
        manifestSignature = manifestSignature.copyOf(),
    )

    fun processedId(recipientUid: String): String =
        VideoEnvelopeCodec.processedId(recipientUid, envelopeId, groupId)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SealedVideoEnvelope) return false
        return envelopeId == other.envelopeId &&
            groupId == other.groupId &&
            manifest == other.manifest &&
            manifestBytes.contentEquals(other.manifestBytes) &&
            manifestSignature.contentEquals(other.manifestSignature) &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = envelopeId.hashCode()
        result = 31 * result + groupId.hashCode()
        result = 31 * result + manifest.hashCode()
        result = 31 * result + manifestBytes.contentHashCode()
        result = 31 * result + manifestSignature.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }

    override fun toString(): String =
        "SealedVideoEnvelope(envelopeId='$envelopeId', groupId='$groupId', " +
            "recipients=${manifest.packets.size}, ciphertext=${ciphertext.size}B)"
}

/**
 * Decrypted video output and recipient-specific receipt capability ID produced by [VideoEnvelopeCodec.open].
 */
data class PersistedVideoEnvelope(
    val envelopeId: String,
    val manifest: VideoEnvelopeManifest,
    val receiptId: String,
)

data class OpenedVideoEnvelope(
    val envelopeId: String,
    val manifest: VideoEnvelopeManifest,
    val receiptId: String,
    val videoBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenedVideoEnvelope) return false
        return envelopeId == other.envelopeId &&
            manifest == other.manifest &&
            receiptId == other.receiptId &&
            videoBytes.contentEquals(other.videoBytes)
    }

    override fun hashCode(): Int {
        var result = envelopeId.hashCode()
        result = 31 * result + manifest.hashCode()
        result = 31 * result + receiptId.hashCode()
        result = 31 * result + videoBytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "OpenedVideoEnvelope(envelopeId='$envelopeId', receiptId='$receiptId', videoBytes=${videoBytes.size}B)"
}

/**
 * Resolved public key metadata for a group participant used for [VideoEnvelopeCodec.planDelivery].
 */
data class RecipientPublicKey(
    val uid: String,
    val agreementPublicKey: ByteArray,
    val signingPublicKey: ByteArray? = null,
    val previousSigningPublicKey: ByteArray? = null,
    val videoEnvelopeVersion: Int? = null,
    val cryptoVersion: Int? = null,
) {
    val validSigningKeys: List<ByteArray>
        get() = listOfNotNull(signingPublicKey, previousSigningPublicKey)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RecipientPublicKey) return false
        return uid == other.uid &&
            agreementPublicKey.contentEquals(other.agreementPublicKey) &&
            (signingPublicKey == null && other.signingPublicKey == null ||
                signingPublicKey != null && other.signingPublicKey != null &&
                signingPublicKey.contentEquals(other.signingPublicKey)) &&
            (previousSigningPublicKey == null && other.previousSigningPublicKey == null ||
                previousSigningPublicKey != null && other.previousSigningPublicKey != null &&
                previousSigningPublicKey.contentEquals(other.previousSigningPublicKey)) &&
            videoEnvelopeVersion == other.videoEnvelopeVersion &&
            cryptoVersion == other.cryptoVersion
    }

    override fun hashCode(): Int {
        var result = uid.hashCode()
        result = 31 * result + agreementPublicKey.contentHashCode()
        result = 31 * result + (signingPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (previousSigningPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (videoEnvelopeVersion ?: 0)
        result = 31 * result + (cryptoVersion ?: 0)
        return result
    }

    override fun toString(): String =
        "RecipientPublicKey(uid='$uid', agreementPublicKey=${agreementPublicKey.size}B, " +
            "videoEnvelopeVersion=$videoEnvelopeVersion)"
}

/**
 * Outgoing delivery strategy negotiated from capture media type, share permissions,
 * key completeness, and recipient `videoEnvelopeVersion` advertisements.
 * 1:1 mirror of `MessageRecipients.encryptionKeys` + `usesVideoEnvelope(for:)` in Apple's `CKContainer+Messages.swift`.
 */
sealed interface DeliveryPlan {
    data class SharedVideoEnvelope(
        val recipientAgreementKeys: Map<String, ByteArray>,
    ) : DeliveryPlan {
        override fun equals(other: Any?): Boolean =
            this === other || (other is SharedVideoEnvelope && byteArrayMapsEqual(recipientAgreementKeys, other.recipientAgreementKeys))

        override fun hashCode(): Int = byteArrayMapHashCode(recipientAgreementKeys)

        override fun toString(): String =
            "SharedVideoEnvelope(recipients=${recipientAgreementKeys.keys})"
    }

    data class LegacyPerRecipient(
        val recipientAgreementKeys: Map<String, ByteArray>,
        val recipientDeviceKeys: List<RecipientPublicKey> = emptyList(),
    ) : DeliveryPlan {
        override fun equals(other: Any?): Boolean =
            this === other || (other is LegacyPerRecipient &&
                byteArrayMapsEqual(recipientAgreementKeys, other.recipientAgreementKeys) &&
                recipientDeviceKeys == other.recipientDeviceKeys)

        override fun hashCode(): Int = 31 * byteArrayMapHashCode(recipientAgreementKeys) + recipientDeviceKeys.hashCode()

        override fun toString(): String =
            "LegacyPerRecipient(recipients=${recipientAgreementKeys.keys}, deviceRecords=${recipientDeviceKeys.size})"
    }

    data class MissingRecipientKeys(
        val expectedCount: Int,
        val resolvedCount: Int,
    ) : DeliveryPlan

    data object NoRecipients : DeliveryPlan
}

/**
 * Offline-safe inbox sync plan mirroring Apple's `VideoEnvelope.InboxPlan`:
 * - [downloads]: unread envelopes needing full ciphertext download.
 * - [receiptRetries]: already-decrypted headers whose receipt write still needs retry (no blob re-download).
 * - [completed]: envelopes where every distinct recipient receipt proof is present and cleanup is authorized.
 *
 * Envelopes are identified by group and record ID together, so a record with the same ID in
 * another group is never downloaded or cleaned up on behalf of this one.
 */
data class InboxDeliveryPlan(
    val downloads: List<VideoEnvelopeKey> = emptyList(),
    val receiptRetries: List<VideoEnvelopeHeader> = emptyList(),
    val completed: List<VideoEnvelopeKey> = emptyList(),
)

/** Identity of one stored `VideoEnvelope` record: its group plus its envelope ID. */
data class VideoEnvelopeKey(val groupId: String, val envelopeId: String)

/**
 * 1:1 port of `apple/Flashpaper/Types/World/CloudKit/VideoEnvelope.swift` for Android + Google Cloud.
 *
 * Encrypts a group video once with a random 256-bit ChaCha20-Poly1305 content key, wraps that key +
 * a per-recipient random `"receipt-<UUID>"` capability independently for each recipient using
 * domain-separated `PublicKeyCryptography("Flashpaper/video-key/v1")`, binds the content-addressed
 * manifest ID `"video-" + sha256Hex(manifestBytes)`, and signs `"Flashpaper/video-manifest/v1" || manifestBytes`
 * with the sender's Ed25519 private key. Manifests and key packets use Apple's binary property-list
 * representation; Android's earlier JSON representation remains accepted when reading existing envelopes.
 */
class VideoEnvelopeCodec(
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val keyWrapper = PublicKeyCryptography(
        protocolSalt = KEY_WRAP_SALT.toByteArray(Charsets.UTF_8),
        secureRandom = secureRandom,
    )

    /**
     * Seals [videoBytes] once for all [recipients] (`uid -> 32-byte X25519 public key`).
     *
     * @throws VideoEnvelopeException.NoRecipientsInGroup if [recipients] is empty.
     * @throws VideoEnvelopeException.EmptyVideoPayload if [videoBytes] is empty.
     */
    @Throws(VideoEnvelopeException::class)
    fun seal(
        videoBytes: ByteArray,
        recipients: Map<String, ByteArray>,
        senderSigningPrivateKey: ByteArray,
        groupId: String = "",
        notification: String = "",
        bindContext: Boolean = true,
    ): SealedVideoEnvelope {
        if (recipients.isEmpty()) {
            throw VideoEnvelopeException.NoRecipientsInGroup()
        }
        if (videoBytes.isEmpty()) {
            throw VideoEnvelopeException.EmptyVideoPayload()
        }
        if (videoBytes.size > MAX_VIDEO_BYTES) throw VideoEnvelopeException.VideoTooLarge()
        require(senderSigningPrivateKey.size == PublicKeyCryptography.KEY_SIZE_BYTES) {
            "Sender Ed25519 private key must be ${PublicKeyCryptography.KEY_SIZE_BYTES} bytes."
        }

        val senderSigningPublicKey = PublicKeyCryptography.deriveSigningPublicKey(senderSigningPrivateKey)
        val contentKey = PublicKeyCryptography.generateSymmetricKey(secureRandom)

        val aad = if (bindContext) PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, groupId.toByteArray(Charsets.UTF_8)) else null
        return try {
            val ciphertext = PublicKeyCryptography.sealSymmetric(
                plaintext = videoBytes,
                symmetricKey = contentKey,
                secureRandom = secureRandom,
                additionalData = aad,
            )
            val ciphertextHash = PublicKeyCryptography.sha256(ciphertext)

            val packets = LinkedHashMap<String, WrappedRecipientPacket>(recipients.size)
            for ((uid, recipientPublicKey) in recipients.toSortedMap()) {
                require(uid.isNotBlank()) { "Recipient UID must not be blank." }
                require(PublicKeyCryptography.isValidAgreementPublicKey(recipientPublicKey)) {
                    "Recipient '$uid' X25519 public key is invalid."
                }
                val receiptId = RECEIPT_ID_PREFIX + UUID.randomUUID().toString().uppercase(Locale.US)
                val material = VideoKeyMaterial(key = contentKey.copyOf(), receiptId = receiptId)
                val materialBytes = encodeKeyMaterial(material)
                val wrapped = try {
                    keyWrapper.encrypt(
                        plaintext = materialBytes,
                        recipientAgreementPublicKey = recipientPublicKey,
                        senderSigningPrivateKey = senderSigningPrivateKey,
                        additionalData = aad,
                    )
                } finally {
                    material.key.fill(0)
                    materialBytes.fill(0)
                }
                packets[uid] = WrappedRecipientPacket.from(
                    wrapped = wrapped,
                    receiptHash = receiptHash(receiptId),
                )
            }

            val manifest = VideoEnvelopeManifest(
                version = VERSION,
                groupId = groupId,
                senderSigningKey = senderSigningPublicKey,
                notification = notification,
                ciphertextHash = ciphertextHash,
                packets = packets,
                aadBound = if (bindContext) true else null,
            )
            val manifestBytes = encodeManifest(manifest)
            val envelopeId = envelopeIdFor(manifestBytes)
            val signatureInput = PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, manifestBytes)
            val manifestSignature = PublicKeyCryptography.sign(signatureInput, senderSigningPrivateKey)

            SealedVideoEnvelope(
                envelopeId = envelopeId,
                groupId = groupId,
                manifest = manifest,
                manifestBytes = manifestBytes,
                manifestSignature = manifestSignature,
                ciphertext = ciphertext,
            )
        } finally {
            contentKey.fill(0)
        }
    }

    /**
     * Authenticates a header-only [VideoEnvelopeHeader] without downloading the encrypted video blob.
     *
     * Verifies:
     * 1. Content-addressed ID (`envelopeId == "video-" + sha256Hex(manifestBytes)`)
     * 2. Manifest schema decoding & `version == 1`
     * 3. Group binding (`manifest.groupId == header.groupId`)
     * 4. Non-empty recipient packet table with distinct 32-byte receipt hashes
     * 5. Valid 32-byte `senderSigningKey` (and exact match to [expectedSenderSigningPublicKey] if provided)
     * 6. Ed25519 signature over `"Flashpaper/video-manifest/v1" || manifestBytes`
     */
    @Throws(DecryptionException::class)
    fun verifyHeader(
        header: VideoEnvelopeHeader,
        expectedSenderSigningPublicKey: ByteArray? = null,
        expectedSenderSigningPublicKeys: List<ByteArray>? = null,
    ): VideoEnvelopeManifest {
        if (header.manifestBytes.isEmpty()) {
            throw DecryptionException.AuthenticationError("Manifest bytes must not be empty.")
        }
        if (header.manifestBytes.size > MAX_MANIFEST_BYTES) {
            throw DecryptionException.AuthenticationError("Manifest exceeds the maximum allowed size.")
        }
        val expectedEnvelopeId = envelopeIdFor(header.manifestBytes)
        if (header.envelopeId != expectedEnvelopeId) {
            throw DecryptionException.AuthenticationError("Envelope ID does not match manifest digest.")
        }
        if (header.manifestSignature.size != PublicKeyCryptography.SIGNATURE_SIZE_BYTES) {
            throw DecryptionException.AuthenticationError("Manifest signature length is invalid.")
        }

        val manifest = try {
            decodeManifest(header.manifestBytes)
        } catch (e: RuntimeException) {
            throw DecryptionException.AuthenticationError("Manifest decoding failed.", e)
        }

        if (manifest.version != VERSION) {
            throw DecryptionException.AuthenticationError("Unsupported video envelope version: ${manifest.version}.")
        }
        if (manifest.groupId != header.groupId) {
            throw DecryptionException.AuthenticationError("Manifest group binding mismatch.")
        }
        if (manifest.packets.isEmpty()) {
            throw DecryptionException.AuthenticationError("Manifest contains no recipient packets.")
        }
        if (manifest.senderSigningKey.size != PublicKeyCryptography.KEY_SIZE_BYTES ||
            !PublicKeyCryptography.isValidSigningPublicKey(manifest.senderSigningKey)
        ) {
            throw DecryptionException.AuthenticationError("Invalid sender signing key in manifest.")
        }
        val allowedSigners = expectedSenderSigningPublicKeys
            ?: expectedSenderSigningPublicKey?.let { listOf(it) }
        if (allowedSigners != null &&
            allowedSigners.none { MessageDigest.isEqual(manifest.senderSigningKey, it) }
        ) {
            throw DecryptionException.AuthenticationError("Manifest sender signing key does not match expected sender.")
        }
        if (manifest.ciphertextHash.size != SHA256_BYTES) {
            throw DecryptionException.AuthenticationError("Invalid ciphertext hash length in manifest.")
        }

        val distinctReceiptHashes = HashSet<ByteArrayKey>(manifest.packets.size)
        for ((uid, packet) in manifest.packets) {
            if (uid.isBlank() || packet.receiptHash.size != SHA256_BYTES) {
                throw DecryptionException.AuthenticationError("Malformed recipient packet in manifest.")
            }
            if (!distinctReceiptHashes.add(ByteArrayKey(packet.receiptHash))) {
                throw DecryptionException.AuthenticationError("Duplicate receipt hashes in manifest.")
            }
        }

        val signedPayload = PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, header.manifestBytes)
        if (!PublicKeyCryptography.verify(header.manifestSignature, signedPayload, manifest.senderSigningKey)) {
            throw DecryptionException.AuthenticationError("Manifest Ed25519 signature verification failed.")
        }

        return manifest
    }

    /**
     * Header-verified, key-unwrapped access handle for a [VideoEnvelopeHeader].
     *
     * Callers verify the sender's authoritative signing key and unwrap the recipient's key packet
     * BEFORE downloading up to 64 MiB of ciphertext, then pass this handle to [openCiphertextToFile]
     * inside a `use { ... }` block so the symmetric content key is always zeroed on exit.
     */
    class VerifiedVideoEnvelopeAccess internal constructor(
        val envelopeId: String,
        val groupId: String,
        val manifest: VideoEnvelopeManifest,
        private val material: VideoKeyMaterial,
    ) : AutoCloseable {
        val receiptId: String get() = material.receiptId

        @Volatile
        private var closed: Boolean = false

        internal fun keyBytes(): ByteArray {
            check(!closed) { "VerifiedVideoEnvelopeAccess has already been closed." }
            return material.key
        }

        override fun close() {
            if (!closed) {
                closed = true
                material.key.fill(0)
            }
        }
    }

    /**
     * Authenticates [header] against authoritative [senderSigningPublicKeys] / [senderSigningPublicKey]
     * AND unwraps [recipientUid]'s wrapped key packet BEFORE any ciphertext download occurs.
     */
    @Throws(DecryptionException::class)
    fun verifyAndUnwrapHeader(
        header: VideoEnvelopeHeader,
        recipientUid: String,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray? = null,
        senderSigningPublicKeys: List<ByteArray>? = null,
        fallbackAgreementPrivateKeys: List<ByteArray> = emptyList(),
    ): VerifiedVideoEnvelopeAccess {
        val manifest = verifyHeader(
            header = header,
            expectedSenderSigningPublicKey = senderSigningPublicKey,
            expectedSenderSigningPublicKeys = senderSigningPublicKeys,
        )
        val material = unwrapKeyMaterial(
            manifest = manifest,
            recipientUid = recipientUid,
            recipientAgreementPrivateKeys = listOf(recipientAgreementPrivateKey) + fallbackAgreementPrivateKeys,
        )
        return VerifiedVideoEnvelopeAccess(
            envelopeId = header.envelopeId,
            groupId = header.groupId,
            manifest = manifest,
            material = material,
        )
    }

    /**
     * Decrypts [ciphertext] using an already-authenticated [VerifiedVideoEnvelopeAccess], verifying
     * ciphertext bounds, SHA-256 digest against the signed manifest, and ChaCha20-Poly1305 AEAD tag,
     * and persists the decrypted video atomically to [destinationFile].
     */
    @Throws(DecryptionException::class, IOException::class)
    fun openCiphertextToFile(
        access: VerifiedVideoEnvelopeAccess,
        ciphertext: ByteArray,
        destinationFile: File,
    ): PersistedVideoEnvelope {
        if (ciphertext.size !in PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES..
            MAX_VIDEO_BYTES + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES) {
            throw DecryptionException.InvalidCiphertext("Encrypted video exceeds the 64 MiB limit.")
        }
        val actualDigest = PublicKeyCryptography.sha256(ciphertext)
        if (!MessageDigest.isEqual(actualDigest, access.manifest.ciphertextHash)) {
            throw DecryptionException.AuthenticationError("Encrypted video digest does not match manifest.")
        }
        val aad = if (access.manifest.aadBound == true) {
            PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, access.manifest.groupId.toByteArray(Charsets.UTF_8))
        } else null
        PublicKeyCryptography.openSymmetricToFile(
            combined = ciphertext,
            symmetricKey = access.keyBytes(),
            additionalData = aad,
            destinationFile = destinationFile,
        )
        return PersistedVideoEnvelope(access.envelopeId, access.manifest, access.receiptId)
    }

    /**
     * Unwraps only [recipientUid]'s small key packet from a header-only envelope to recover the
     * deterministic capability receipt ID during offline retry without re-downloading the video blob.
     */
    @Throws(DecryptionException::class)
    fun unwrapReceiptId(
        header: VideoEnvelopeHeader,
        recipientUid: String,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray? = null,
        senderSigningPublicKeys: List<ByteArray>? = null,
        fallbackAgreementPrivateKeys: List<ByteArray> = emptyList(),
    ): String {
        val manifest = verifyHeader(
            header = header,
            expectedSenderSigningPublicKey = senderSigningPublicKey,
            expectedSenderSigningPublicKeys = senderSigningPublicKeys,
        )
        val material = unwrapKeyMaterial(
            manifest = manifest,
            recipientUid = recipientUid,
            recipientAgreementPrivateKeys = listOf(recipientAgreementPrivateKey) + fallbackAgreementPrivateKeys,
        )
        return try {
            material.receiptId
        } finally {
            material.key.fill(0)
        }
    }

    /**
     * Authenticates the envelope ID, manifest signature, recipient key packet, receipt capability hash,
     * ciphertext SHA-256 digest, and ChaCha20-Poly1305 AEAD tag, returning the decrypted video bytes
     * and the recipient's capability receipt ID.
     */
    @Throws(DecryptionException::class)
    fun open(
        envelope: SealedVideoEnvelope,
        recipientUid: String,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray? = null,
        senderSigningPublicKeys: List<ByteArray>? = null,
        fallbackAgreementPrivateKeys: List<ByteArray> = emptyList(),
    ): OpenedVideoEnvelope {
        if (envelope.ciphertext.size !in PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES..MAX_VIDEO_BYTES + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES) {
            throw DecryptionException.InvalidCiphertext("Encrypted video exceeds the 64 MiB limit.")
        }
        val manifest = verifyHeader(
            header = envelope.toHeader(),
            expectedSenderSigningPublicKey = senderSigningPublicKey,
            expectedSenderSigningPublicKeys = senderSigningPublicKeys,
        )
        val material = unwrapKeyMaterial(
            manifest = manifest,
            recipientUid = recipientUid,
            recipientAgreementPrivateKeys = listOf(recipientAgreementPrivateKey) + fallbackAgreementPrivateKeys,
        )
        return try {
            val actualDigest = PublicKeyCryptography.sha256(envelope.ciphertext)
            if (!MessageDigest.isEqual(actualDigest, manifest.ciphertextHash)) {
                throw DecryptionException.AuthenticationError("Encrypted video digest does not match manifest.")
            }
            val aad = if (manifest.aadBound == true) {
                PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, manifest.groupId.toByteArray(Charsets.UTF_8))
            } else null
            val videoBytes = PublicKeyCryptography.openSymmetric(envelope.ciphertext, material.key, aad)
            OpenedVideoEnvelope(
                envelopeId = envelope.envelopeId,
                manifest = manifest,
                receiptId = material.receiptId,
                videoBytes = videoBytes,
            )
        } finally {
            material.key.fill(0)
        }
    }

    /**
     * Opens [envelope] and atomically persists the decrypted video to [destinationFile] BEFORE returning
     * the [OpenedVideoEnvelope] containing the delivery receipt ID.
     */
    @Throws(DecryptionException::class, IOException::class)
    fun openToFile(
        envelope: SealedVideoEnvelope,
        recipientUid: String,
        recipientAgreementPrivateKey: ByteArray,
        destinationFile: File,
        senderSigningPublicKey: ByteArray? = null,
        senderSigningPublicKeys: List<ByteArray>? = null,
        fallbackAgreementPrivateKeys: List<ByteArray> = emptyList(),
    ): PersistedVideoEnvelope {
        if (envelope.ciphertext.size !in PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES..
            MAX_VIDEO_BYTES + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES) {
            throw DecryptionException.InvalidCiphertext("Encrypted video exceeds the 64 MiB limit.")
        }
        val manifest = verifyHeader(
            header = envelope.toHeader(),
            expectedSenderSigningPublicKey = senderSigningPublicKey,
            expectedSenderSigningPublicKeys = senderSigningPublicKeys,
        )
        val material = unwrapKeyMaterial(
            manifest = manifest,
            recipientUid = recipientUid,
            recipientAgreementPrivateKeys = listOf(recipientAgreementPrivateKey) + fallbackAgreementPrivateKeys,
        )
        return try {
            val actualDigest = PublicKeyCryptography.sha256(envelope.ciphertext)
            if (!MessageDigest.isEqual(actualDigest, manifest.ciphertextHash)) {
                throw DecryptionException.AuthenticationError("Encrypted video digest does not match manifest.")
            }
            val aad = if (manifest.aadBound == true) {
                PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, manifest.groupId.toByteArray(Charsets.UTF_8))
            } else null
            PublicKeyCryptography.openSymmetricToFile(
                combined = envelope.ciphertext,
                symmetricKey = material.key,
                additionalData = aad,
                destinationFile = destinationFile,
            )
            PersistedVideoEnvelope(envelope.envelopeId, manifest, material.receiptId)
        } finally {
            material.key.fill(0)
        }
    }

    private fun unwrapKeyMaterial(
        manifest: VideoEnvelopeManifest,
        recipientUid: String,
        recipientAgreementPrivateKeys: List<ByteArray>,
    ): VideoKeyMaterial {
        val packet = manifest.packets[recipientUid]
            ?: throw DecryptionException.AuthenticationError("No packet addressed to recipient '$recipientUid'.")

        val aad = if (manifest.aadBound == true) {
            PublicKeyCryptography.concat(MANIFEST_DOMAIN_BYTES, manifest.groupId.toByteArray(Charsets.UTF_8))
        } else null
        var unwrapped: ByteArray? = null
        var lastError: DecryptionException? = null
        for (privKey in recipientAgreementPrivateKeys) {
            try {
                unwrapped = keyWrapper.decrypt(
                    payload = packet.toSealedPayload(),
                    recipientAgreementPrivateKey = privKey,
                    senderSigningPublicKey = manifest.senderSigningKey,
                    additionalData = aad,
                )
                break
            } catch (e: DecryptionException) {
                lastError = e
            }
        }
        val materialBytes = unwrapped ?: throw (lastError ?: DecryptionException.AuthenticationError())
        val material = try {
            decodeKeyMaterial(materialBytes)
        } catch (e: RuntimeException) {
            throw DecryptionException.AuthenticationError("Failed to decode wrapped key material.", e)
        } finally {
            materialBytes.fill(0)
        }

        if (material.key.size != PublicKeyCryptography.KEY_SIZE_BYTES) {
            material.key.fill(0)
            throw DecryptionException.AuthenticationError("Unwrapped content key must be 32 bytes.")
        }
        if (!isValidReceiptId(material.receiptId)) {
            material.key.fill(0)
            throw DecryptionException.AuthenticationError("Unwrapped receipt ID is malformed.")
        }
        if (!MessageDigest.isEqual(receiptHash(material.receiptId), packet.receiptHash)) {
            material.key.fill(0)
            throw DecryptionException.AuthenticationError("Unwrapped receipt ID does not match manifest receipt hash.")
        }
        return material
    }

    /**
     * Negotiates [DeliveryPlan] following Apple's exact capability rules (`MessageRecipients`):
     * - Rejects empty groups ([DeliveryPlan.NoRecipients]).
     * - Never publishes a partial snapshot when any expected recipient key is missing, duplicated, or invalid
     *   ([DeliveryPlan.MissingRecipientKeys]).
     * - Chooses [DeliveryPlan.SharedVideoEnvelope] ONLY when:
     *   1. [captureMediaType] == [CaptureMediaType.VIDEO] (photos always use per-recipient encryption),
     *   2. ![isReadOnly] (read-only shares fall back to per-recipient encryption), AND
     *   3. Every recipient advertises `videoEnvelopeVersion == 1`.
     */
    fun planDelivery(
        captureMediaType: CaptureMediaType,
        isReadOnly: Boolean,
        recipientKeys: List<RecipientPublicKey>,
        expectedCount: Int,
    ): DeliveryPlan = Companion.planDelivery(captureMediaType, isReadOnly, recipientKeys, expectedCount)

    /**
     * Returns `true` ONLY when every single expected recipient receipt hash in [manifest] is matched
     * by a capability receipt ID in [presentReceiptIds]. Partial, duplicate, or forged receipt IDs
     * can never authorize deletion.
     */
    fun canCleanupEnvelope(
        manifest: VideoEnvelopeManifest,
        presentReceiptIds: Collection<String>,
    ): Boolean = Companion.canCleanupEnvelope(manifest, presentReceiptIds)

    /**
     * Offline-safe inbox sync planner matching Apple's `VideoEnvelope.plan(headers:recipient:processed:)`.
     */
    fun planInbox(
        headers: List<VideoEnvelopeHeader>,
        receipts: List<VideoReceiptHeader>,
        recipientUid: String,
        processedIds: Set<String>,
    ): InboxDeliveryPlan = Companion.planInbox(headers, receipts, recipientUid, processedIds)

    companion object {
        const val VERSION: Int = Constants.VIDEO_ENVELOPE_VERSION
        const val MAX_VIDEO_BYTES: Int = 64 * 1024 * 1024
        const val MAX_MANIFEST_BYTES: Int = 256 * 1024
        const val MANIFEST_DOMAIN: String = Constants.VIDEO_MANIFEST_DOMAIN
        const val KEY_WRAP_SALT: String = Constants.VIDEO_KEY_WRAP_SALT
        const val ENVELOPE_ID_PREFIX: String = "video-"
        const val RECEIPT_ID_PREFIX: String = "receipt-"

        /**
         * Header fields fetched during lightweight inbox scans; explicitly excludes `"ciphertext"`.
         */
        val ROUTING_KEYS: List<String> = listOf("videoManifest", "manifestSignature", "videoReference")

        private const val SHA256_BYTES: Int = 32
        private val MANIFEST_DOMAIN_BYTES: ByteArray = MANIFEST_DOMAIN.toByteArray(Charsets.UTF_8)
        private val defaultCodec: VideoEnvelopeCodec by lazy { VideoEnvelopeCodec() }

        private val manifestJson: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = false
        }

        /** Content-addressed envelope identifier: `"video-" + sha256Hex(manifestBytes)` (70 chars). */
        fun envelopeIdFor(manifestBytes: ByteArray): String =
            ENVELOPE_ID_PREFIX + PublicKeyCryptography.sha256Hex(manifestBytes)

        fun processedId(recipientUid: String, envelopeId: String, groupId: String? = null): String =
            if (groupId == null) "$recipientUid/$envelopeId" else "$recipientUid/$groupId/$envelopeId"

        fun isValidReceiptId(receiptId: String): Boolean {
            if (receiptId.length != RECEIPT_ID_PREFIX.length + 36 || !receiptId.startsWith(RECEIPT_ID_PREFIX)) return false
            val value = receiptId.substring(RECEIPT_ID_PREFIX.length)
            val parsed = runCatching { UUID.fromString(value) }.getOrNull() ?: return false
            return parsed.toString().equals(value, ignoreCase = true)
        }

        /** SHA-256 digest of a capability receipt ID (`SHA256(UTF8(receiptId))`, 32 bytes). */
        fun receiptHash(receiptId: String): ByteArray =
            PublicKeyCryptography.sha256(receiptId.toByteArray(Charsets.UTF_8))

        // C0224 (accepted): v1 manifests are binary plist on both platforms; Apple has always written
        // binary plist at version 1. decodeManifest keeps the JSON branch only as a read fallback for
        // envelopes sealed by earlier Android builds. Older Android builds that read JSON only cannot open
        // new envelopes; this is intentionally unsupported (users update). No capability flag or version bump.
        fun encodeManifest(manifest: VideoEnvelopeManifest): ByteArray {
            val packets = LinkedHashMap<String, Any?>(manifest.packets.size)
            for ((uid, packet) in manifest.packets.toSortedMap()) {
                packets[uid] = linkedMapOf<String, Any?>(
                    "wrapped" to linkedMapOf(
                        "ephemeralPublicKeyData" to packet.ephemeralPublicKey,
                        "ciphertextData" to packet.ciphertext,
                        "signatureData" to packet.signature,
                    ),
                    "receiptHash" to packet.receiptHash,
                )
            }
            val root = linkedMapOf<String, Any?>(
                "version" to manifest.version.toLong(),
                "group" to manifest.groupId,
                "senderSigningKey" to manifest.senderSigningKey,
                "notification" to manifest.notification,
                "ciphertextHash" to manifest.ciphertextHash,
                "packets" to packets,
            )
            if (manifest.aadBound != null) root["aadBound"] = manifest.aadBound
            return BinaryPropertyList.encode(root)
        }

        fun decodeManifest(manifestBytes: ByteArray): VideoEnvelopeManifest {
            require(manifestBytes.size <= MAX_MANIFEST_BYTES) {
                "Manifest exceeds the maximum allowed size."
            }
            // Read-only fallback for legacy Android JSON manifests (C0224); the encoder never writes JSON.
            if (!BinaryPropertyList.isBinary(manifestBytes)) {
                return manifestJson.decodeFromString(
                    VideoEnvelopeManifest.serializer(),
                    manifestBytes.toString(Charsets.UTF_8),
                )
            }
            val root = BinaryPropertyList.decodeRootDictionary(manifestBytes)
            val packets = LinkedHashMap<String, WrappedRecipientPacket>()
            for ((uid, rawPacket) in root.requiredMap("packets")) {
                val packet = rawPacket.asPropertyListMap()
                val wrapped = packet.requiredMap("wrapped")
                packets[uid] = WrappedRecipientPacket(
                    ephemeralPublicKey = wrapped.requiredBytes("ephemeralPublicKeyData"),
                    ciphertext = wrapped.requiredBytes("ciphertextData"),
                    signature = wrapped.requiredBytes("signatureData"),
                    receiptHash = packet.requiredBytes("receiptHash"),
                )
            }
            return VideoEnvelopeManifest(
                version = root.requiredLong("version").toInt(),
                groupId = root.requiredString("group"),
                senderSigningKey = root.requiredBytes("senderSigningKey"),
                notification = root.requiredString("notification"),
                ciphertextHash = root.requiredBytes("ciphertextHash"),
                packets = packets,
                aadBound = root["aadBound"] as? Boolean,
            )
        }

        @Throws(VideoEnvelopeException::class)
        fun seal(
            videoBytes: ByteArray,
            recipients: Map<String, ByteArray>,
            senderSigningPrivateKey: ByteArray,
            groupId: String = "",
            notification: String = "",
        ): SealedVideoEnvelope = defaultCodec.seal(
            videoBytes = videoBytes,
            recipients = recipients,
            senderSigningPrivateKey = senderSigningPrivateKey,
            groupId = groupId,
            notification = notification,
        )

        @Throws(DecryptionException::class)
        fun verifyHeader(
            header: VideoEnvelopeHeader,
            expectedSenderSigningPublicKey: ByteArray? = null,
        ): VideoEnvelopeManifest = defaultCodec.verifyHeader(
            header = header,
            expectedSenderSigningPublicKey = expectedSenderSigningPublicKey,
        )

        @Throws(DecryptionException::class)
        fun unwrapReceiptId(
            header: VideoEnvelopeHeader,
            recipientUid: String,
            recipientAgreementPrivateKey: ByteArray,
            senderSigningPublicKey: ByteArray? = null,
        ): String = defaultCodec.unwrapReceiptId(
            header = header,
            recipientUid = recipientUid,
            recipientAgreementPrivateKey = recipientAgreementPrivateKey,
            senderSigningPublicKey = senderSigningPublicKey,
        )

        @Throws(DecryptionException::class)
        fun open(
            envelope: SealedVideoEnvelope,
            recipientUid: String,
            recipientAgreementPrivateKey: ByteArray,
            senderSigningPublicKey: ByteArray? = null,
        ): OpenedVideoEnvelope = defaultCodec.open(
            envelope = envelope,
            recipientUid = recipientUid,
            recipientAgreementPrivateKey = recipientAgreementPrivateKey,
            senderSigningPublicKey = senderSigningPublicKey,
        )

        @Throws(DecryptionException::class, IOException::class)
        fun openToFile(
            envelope: SealedVideoEnvelope,
            recipientUid: String,
            recipientAgreementPrivateKey: ByteArray,
            destinationFile: File,
            senderSigningPublicKey: ByteArray? = null,
        ): PersistedVideoEnvelope = defaultCodec.openToFile(
            envelope = envelope,
            recipientUid = recipientUid,
            recipientAgreementPrivateKey = recipientAgreementPrivateKey,
            destinationFile = destinationFile,
            senderSigningPublicKey = senderSigningPublicKey,
        )

        fun planDelivery(
            captureMediaType: CaptureMediaType,
            isReadOnly: Boolean,
            recipientKeys: List<RecipientPublicKey>,
            expectedCount: Int,
        ): DeliveryPlan {
            if (expectedCount <= 0) {
                return DeliveryPlan.NoRecipients
            }

            val validatedKeys = LinkedHashMap<String, ByteArray>(recipientKeys.size)
            val deviceKeys = mutableListOf<RecipientPublicKey>()
            val agreementsByUid = mutableMapOf<String, MutableList<ByteArray>>()
            var malformed = false
            for (recipient in recipientKeys) {
                if (recipient.uid.isBlank() ||
                    !PublicKeyCryptography.isValidAgreementPublicKey(recipient.agreementPublicKey)
                ) {
                    malformed = true
                    continue
                }
                val agreements = agreementsByUid.getOrPut(recipient.uid) { mutableListOf() }
                if (agreements.any { it.contentEquals(recipient.agreementPublicKey) }) continue
                agreements += recipient.agreementPublicKey
                validatedKeys.putIfAbsent(recipient.uid, recipient.agreementPublicKey.copyOf())
                deviceKeys += recipient
            }

            if (malformed || validatedKeys.size != expectedCount) {
                return DeliveryPlan.MissingRecipientKeys(
                    expectedCount = expectedCount,
                    resolvedCount = validatedKeys.size,
                )
            }

            val hasMultipleDeviceKeys = deviceKeys.size != validatedKeys.size
            val allSupportVideoEnvelope = deviceKeys.all { it.videoEnvelopeVersion == VERSION }
            val useSharedEnvelope = captureMediaType == CaptureMediaType.VIDEO &&
                !isReadOnly &&
                !hasMultipleDeviceKeys &&
                allSupportVideoEnvelope

            return if (useSharedEnvelope) {
                DeliveryPlan.SharedVideoEnvelope(validatedKeys)
            } else {
                DeliveryPlan.LegacyPerRecipient(
                    recipientAgreementKeys = validatedKeys,
                    recipientDeviceKeys = deviceKeys.takeIf { hasMultipleDeviceKeys }.orEmpty(),
                )
            }
        }

        fun canCleanupEnvelope(
            manifest: VideoEnvelopeManifest,
            presentReceiptIds: Collection<String>,
        ): Boolean {
            if (manifest.packets.isEmpty()) return false
            val expectedHashes = HashSet<ByteArrayKey>(manifest.packets.size)
            for (packet in manifest.packets.values) {
                if (packet.receiptHash.size != SHA256_BYTES) return false
                if (!expectedHashes.add(ByteArrayKey(packet.receiptHash))) return false
            }

            val presentHashes = HashSet<ByteArrayKey>(presentReceiptIds.size)
            for (receiptId in presentReceiptIds) {
                if (isValidReceiptId(receiptId)) {
                    presentHashes.add(ByteArrayKey(receiptHash(receiptId)))
                }
            }
            return expectedHashes.all { it in presentHashes }
        }

        fun planInbox(
            headers: List<VideoEnvelopeHeader>,
            receipts: List<VideoReceiptHeader>,
            recipientUid: String,
            processedIds: Set<String>,
        ): InboxDeliveryPlan {
            val downloads = ArrayList<VideoEnvelopeKey>()
            val receiptRetries = ArrayList<VideoEnvelopeHeader>()
            val completed = ArrayList<VideoEnvelopeKey>()

            for (header in headers) {
                val manifest = runCatching { verifyHeader(header) }.getOrNull() ?: continue
                val validReceiptIds = receipts
                    .asSequence()
                    .filter { receipt ->
                        receipt.envelopeId == header.envelopeId &&
                            (receipt.groupId == null || receipt.groupId == header.groupId)
                    }
                    .map { it.receiptId }
                    .filter { isValidReceiptId(it) }
                    .toList()

                val packet = manifest.packets[recipientUid] ?: continue
                if (canCleanupEnvelope(manifest, validReceiptIds)) {
                    completed.add(VideoEnvelopeKey(header.groupId, header.envelopeId))
                    continue
                }

                val deliveredHashes = validReceiptIds
                    .mapTo(HashSet(validReceiptIds.size)) { ByteArrayKey(receiptHash(it)) }

                if (ByteArrayKey(packet.receiptHash) !in deliveredHashes) {
                    if (processedId(recipientUid, header.envelopeId, header.groupId) in processedIds) {
                        receiptRetries.add(header)
                    } else {
                        downloads.add(VideoEnvelopeKey(header.groupId, header.envelopeId))
                    }
                }
            }

            return InboxDeliveryPlan(
                downloads = downloads,
                receiptRetries = receiptRetries,
                completed = completed,
            )
        }
    }
}

private val legacyKeyMaterialJson: Json = Json {
    ignoreUnknownKeys = false
}

internal fun encodeKeyMaterial(material: VideoKeyMaterial): ByteArray {
    val receiptUuid = UUID.fromString(material.receiptId.removePrefix(VideoEnvelopeCodec.RECEIPT_ID_PREFIX))
    return BinaryPropertyList.encode(
        linkedMapOf(
            "key" to material.key,
            "receiptID" to receiptUuid.toString().uppercase(Locale.US),
        ),
    )
}

internal fun decodeKeyMaterial(bytes: ByteArray): VideoKeyMaterial {
    if (!BinaryPropertyList.isBinary(bytes)) {
        return legacyKeyMaterialJson.decodeFromString(
            VideoKeyMaterial.serializer(),
            bytes.toString(Charsets.UTF_8),
        )
    }
    val root = BinaryPropertyList.decodeRootDictionary(bytes)
    val receiptUuid = UUID.fromString(root.requiredString("receiptID"))
    return VideoKeyMaterial(
        key = root.requiredBytes("key"),
        receiptId = VideoEnvelopeCodec.RECEIPT_ID_PREFIX + receiptUuid.toString().uppercase(Locale.US),
    )
}

@Suppress("UNCHECKED_CAST")
private fun Any?.asPropertyListMap(): Map<String, Any?> =
    this as? Map<String, Any?> ?: throw IllegalArgumentException("Expected a property-list dictionary.")

private fun Map<String, Any?>.requiredMap(key: String): Map<String, Any?> =
    get(key).asPropertyListMap()

private fun Map<String, Any?>.requiredBytes(key: String): ByteArray =
    get(key) as? ByteArray ?: throw IllegalArgumentException("Expected binary property-list data for '$key'.")

private fun Map<String, Any?>.requiredString(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("Expected a property-list string for '$key'.")

private fun Map<String, Any?>.requiredLong(key: String): Long =
    get(key) as? Long ?: throw IllegalArgumentException("Expected a property-list integer for '$key'.")

private class ByteArrayKey(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ByteArrayKey && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()
}

private fun byteArrayMapsEqual(a: Map<String, ByteArray>, b: Map<String, ByteArray>): Boolean {
    if (a.size != b.size) return false
    for ((key, value) in a) {
        val other = b[key] ?: return false
        if (!value.contentEquals(other)) return false
    }
    return true
}

private fun byteArrayMapHashCode(map: Map<String, ByteArray>): Int {
    var result = 0
    for ((key, value) in map) {
        result += key.hashCode() xor value.contentHashCode()
    }
    return result
}
