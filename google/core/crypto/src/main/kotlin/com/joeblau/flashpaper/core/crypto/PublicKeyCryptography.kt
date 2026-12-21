package com.joeblau.flashpaper.core.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID

/**
 * Raw 32-byte X25519 key-agreement key pair.
 * Never exposes key material in [toString]; use [keyByteDescription] for redacted diagnostics.
 */
data class AgreementKeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
) {
    init {
        require(privateKey.size == PublicKeyCryptography.KEY_SIZE_BYTES) {
            "X25519 private key must be ${PublicKeyCryptography.KEY_SIZE_BYTES} bytes, got ${privateKey.size}."
        }
        require(publicKey.size == PublicKeyCryptography.KEY_SIZE_BYTES) {
            "X25519 public key must be ${PublicKeyCryptography.KEY_SIZE_BYTES} bytes, got ${publicKey.size}."
        }
        require(PublicKeyCryptography.deriveAgreementPublicKey(privateKey).contentEquals(publicKey)) {
            "X25519 public key must match the key derived from privateKey."
        }
    }

    val keyByteDescription: String
        get() = PublicKeyCryptography.redactedKeyByteDescription(privateKey)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AgreementKeyPair) return false
        return privateKey.contentEquals(other.privateKey) && publicKey.contentEquals(other.publicKey)
    }

    override fun hashCode(): Int {
        var result = privateKey.contentHashCode()
        result = 31 * result + publicKey.contentHashCode()
        return result
    }

    override fun toString(): String =
        "AgreementKeyPair(privateKey=${PublicKeyCryptography.redactedKeyByteDescription(privateKey)}, " +
            "publicKey=${PublicKeyCryptography.redactedKeyByteDescription(publicKey)})"
}

/**
 * Raw 32-byte Ed25519 signing key pair.
 * Never exposes key material in [toString]; use [keyByteDescription] for redacted diagnostics.
 */
data class SigningKeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
) {
    init {
        require(privateKey.size == PublicKeyCryptography.KEY_SIZE_BYTES) {
            "Ed25519 private key must be ${PublicKeyCryptography.KEY_SIZE_BYTES} bytes, got ${privateKey.size}."
        }
        require(publicKey.size == PublicKeyCryptography.KEY_SIZE_BYTES) {
            "Ed25519 public key must be ${PublicKeyCryptography.KEY_SIZE_BYTES} bytes, got ${publicKey.size}."
        }
        require(PublicKeyCryptography.deriveSigningPublicKey(privateKey).contentEquals(publicKey)) {
            "Ed25519 public key must match the key derived from privateKey."
        }
    }

    val keyByteDescription: String
        get() = PublicKeyCryptography.redactedKeyByteDescription(privateKey)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SigningKeyPair) return false
        return privateKey.contentEquals(other.privateKey) && publicKey.contentEquals(other.publicKey)
    }

    override fun hashCode(): Int {
        var result = privateKey.contentHashCode()
        result = 31 * result + publicKey.contentHashCode()
        return result
    }

    override fun toString(): String =
        "SigningKeyPair(privateKey=${PublicKeyCryptography.redactedKeyByteDescription(privateKey)}, " +
            "publicKey=${PublicKeyCryptography.redactedKeyByteDescription(publicKey)})"
}

/**
 * 1:1 mirror of Apple's `SealedMessage` (`apple/Flashpaper/Types/World/Crypto/Aliases.swift`).
 *
 * Wire layout:
 * - [ephemeralPublicKey]: 32-byte X25519 ephemeral public key.
 * - [ciphertext]: `nonce (12B) || encrypted (N B) || poly1305Tag (16B)` (exact CryptoKit `ChaChaPoly.SealedBox.combined` layout).
 * - [signature]: 64-byte detached Ed25519 signature over `ciphertext || ephemeralPublicKey || recipientAgreementPublicKey`.
 */
data class SealedPayload(
    val ephemeralPublicKey: ByteArray,
    val ciphertext: ByteArray,
    val signature: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SealedPayload) return false
        return ephemeralPublicKey.contentEquals(other.ephemeralPublicKey) &&
            ciphertext.contentEquals(other.ciphertext) &&
            signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = ephemeralPublicKey.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }

    override fun toString(): String =
        "SealedPayload(ephemeralPublicKey=${ephemeralPublicKey.size}B, " +
            "ciphertext=${ciphertext.size}B, signature=${signature.size}B)"
}

/** Apple naming alias for [SealedPayload]. */
typealias SealedMessage = SealedPayload

/**
 * 1:1 mirror of Apple's `SealedURL` (`apple/Flashpaper/Types/World/Crypto/Aliases.swift`)
 * for staging encrypted outbox `.dat` assets prior to upload.
 */
data class SealedFileSet(
    val ephemeralPublicKeyFile: File,
    val ciphertextFile: File,
    val signatureFile: File,
) {
    /** Best-effort cleanup of all staged encrypted `.dat` files. */
    fun deleteAll() {
        ephemeralPublicKeyFile.delete()
        ciphertextFile.delete()
        signatureFile.delete()
    }
}

/**
 * 1:1 mirror of Apple's `PublicKeyCryptography.DecryptionErrors`.
 */
sealed class DecryptionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class AuthenticationError(
        message: String = "Message authentication failed.",
        cause: Throwable? = null,
    ) : DecryptionException(message, cause)

    class InvalidCiphertext(
        message: String = "Ciphertext is malformed or truncated.",
        cause: Throwable? = null,
    ) : DecryptionException(message, cause)
}

/**
 * End-to-end public-key cryptography engine matching Apple CryptoKit's `PublicKeyCryptography.swift`
 * byte-for-byte on the wire:
 *
 * - Ephemeral X25519 key agreement (RFC 7748)
 * - HKDF-SHA256 symmetric key derivation (RFC 5869)
 * - ChaCha20-Poly1305 AEAD with `nonce (12B) || ciphertext (N B) || tag (16B)` combined layout (RFC 8439)
 * - Encrypt-then-Sign Ed25519 authentication binding `ciphertext || ephemeralPublicKey || recipientPublicKey` (RFC 8032)
 * - Verify-before-decrypt enforcement on every incoming payload
 */
class PublicKeyCryptography(
    protocolSalt: ByteArray = defaultProtocolSalt(),
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val defaultProtocolSaltBytes: ByteArray = protocolSalt.copyOf()

    /** Defensive copy of the configured protocol salt. */
    val protocolSalt: ByteArray
        get() = defaultProtocolSaltBytes.copyOf()

    fun generateAgreementKeyPair(): AgreementKeyPair =
        Companion.generateAgreementKeyPair(secureRandom)

    fun generateSigningKeyPair(): SigningKeyPair =
        Companion.generateSigningKeyPair(secureRandom)

    fun generateSymmetricKey(): ByteArray =
        Companion.generateSymmetricKey(secureRandom)

    /**
     * Generates a fresh ephemeral X25519 key, derives a 32-byte symmetric key via HKDF-SHA256,
     * seals [plaintext] with ChaCha20-Poly1305, and computes a detached Ed25519 signature over
     * `ciphertext || ephemeralPublicKey || recipientAgreementPublicKey`.
     */
    fun encrypt(
        plaintext: ByteArray,
        recipientAgreementPublicKey: ByteArray,
        senderSigningPrivateKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
        additionalData: ByteArray? = null,
    ): SealedPayload {
        val ephemeral = generateAgreementKeyPair()
        val nonce = ByteArray(NONCE_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        return try {
            encryptDeterministic(
                plaintext = plaintext,
                recipientAgreementPublicKey = recipientAgreementPublicKey,
                senderSigningPrivateKey = senderSigningPrivateKey,
                ephemeralPrivateKey = ephemeral.privateKey,
                nonce = nonce,
                salt = salt,
                additionalData = additionalData,
            )
        } finally {
            ephemeral.privateKey.fill(0)
        }
    }

    /**
     * Internal deterministic entrypoint allowing exact cross-platform golden-vector verification
     * against Apple CryptoKit with fixed ephemeral key and nonce.
     */
    internal fun encryptDeterministic(
        plaintext: ByteArray,
        recipientAgreementPublicKey: ByteArray,
        senderSigningPrivateKey: ByteArray,
        ephemeralPrivateKey: ByteArray,
        nonce: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
        additionalData: ByteArray? = null,
    ): SealedPayload {
        require(recipientAgreementPublicKey.size == KEY_SIZE_BYTES) {
            "Recipient X25519 public key must be $KEY_SIZE_BYTES bytes."
        }
        require(senderSigningPrivateKey.size == KEY_SIZE_BYTES) {
            "Sender Ed25519 private key must be $KEY_SIZE_BYTES bytes."
        }
        require(ephemeralPrivateKey.size == KEY_SIZE_BYTES) {
            "Ephemeral X25519 private key must be $KEY_SIZE_BYTES bytes."
        }
        require(nonce.size == NONCE_SIZE_BYTES) {
            "ChaCha20-Poly1305 nonce must be $NONCE_SIZE_BYTES bytes."
        }

        val ephemeralPublicKey = deriveAgreementPublicKey(ephemeralPrivateKey)
        val senderSigningPublicKey = deriveSigningPublicKey(senderSigningPrivateKey)
        val sharedSecret = x25519SharedSecret(ephemeralPrivateKey, recipientAgreementPublicKey)
        val sharedInfo = concat(ephemeralPublicKey, recipientAgreementPublicKey, senderSigningPublicKey)
        val symmetricKey = hkdfSha256(
            ikm = sharedSecret,
            salt = salt,
            info = sharedInfo,
            outputLength = KEY_SIZE_BYTES,
        )

        return try {
            val aad = additionalData?.takeIf { it.isNotEmpty() }
            val ciphertext = sealSymmetric(plaintext, symmetricKey, nonce, secureRandom, aad)
            // Feed segments piecewise to Ed25519Signer without allocating a duplicate ciphertext buffer (F112).
            val signature = if (aad == null) {
                signSegments(senderSigningPrivateKey, ciphertext, ephemeralPublicKey, recipientAgreementPublicKey)
            } else {
                signSegments(
                    senderSigningPrivateKey,
                    AAD_SIGNATURE_DOMAIN,
                    salt,
                    aad,
                    ciphertext,
                    ephemeralPublicKey,
                    recipientAgreementPublicKey,
                )
            }
            SealedPayload(
                ephemeralPublicKey = ephemeralPublicKey,
                ciphertext = ciphertext,
                signature = signature,
            )
        } finally {
            sharedSecret.fill(0)
            symmetricKey.fill(0)
        }
    }

    /**
     * Verifies the sender's Ed25519 signature BEFORE performing X25519 key agreement or decryption,
     * derives the shared symmetric key via HKDF-SHA256, and opens the ChaCha20-Poly1305 sealed box.
     *
     * @throws DecryptionException.AuthenticationError if the signature, key agreement, or Poly1305 tag fails.
     * @throws DecryptionException.InvalidCiphertext if the authenticated ciphertext is truncated (< 28 bytes).
     */
    @Throws(DecryptionException::class)
    fun decrypt(
        payload: SealedPayload,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
        additionalData: ByteArray? = null,
    ): ByteArray {
        require(recipientAgreementPrivateKey.size == KEY_SIZE_BYTES) {
            "Recipient X25519 private key must be $KEY_SIZE_BYTES bytes."
        }

        val recipientPublicKey = deriveAgreementPublicKey(recipientAgreementPrivateKey)
        val aad = additionalData?.takeIf { it.isNotEmpty() }

        // Verify-before-decrypt piecewise without duplicating ciphertext in memory (F112).
        val verified = if (aad == null) {
            verifySegments(
                payload.signature,
                senderSigningPublicKey,
                payload.ciphertext,
                payload.ephemeralPublicKey,
                recipientPublicKey,
            )
        } else {
            verifySegments(
                payload.signature,
                senderSigningPublicKey,
                AAD_SIGNATURE_DOMAIN,
                salt,
                aad,
                payload.ciphertext,
                payload.ephemeralPublicKey,
                recipientPublicKey,
            )
        }
        if (!verified) {
            throw DecryptionException.AuthenticationError("Ed25519 signature verification failed.")
        }

        if (payload.ephemeralPublicKey.size != KEY_SIZE_BYTES) {
            throw DecryptionException.AuthenticationError("Invalid ephemeral X25519 public key length.")
        }

        val sharedSecret = try {
            x25519SharedSecret(recipientAgreementPrivateKey, payload.ephemeralPublicKey)
        } catch (e: RuntimeException) {
            throw DecryptionException.AuthenticationError("X25519 key agreement failed.", e)
        }

        val sharedInfo = concat(payload.ephemeralPublicKey, recipientPublicKey, senderSigningPublicKey)
        val symmetricKey = hkdfSha256(
            ikm = sharedSecret,
            salt = salt,
            info = sharedInfo,
            outputLength = KEY_SIZE_BYTES,
        )

        return try {
            openSymmetric(payload.ciphertext, symmetricKey, aad)
        } finally {
            sharedSecret.fill(0)
            symmetricKey.fill(0)
        }
    }

    /**
     * Encrypts [inputFile] and stages the ephemeral public key, ciphertext, and signature atomically
     * as `.dat` files in [outputDirectory]. Cleans up partial files on any failure.
     */
    @Throws(IOException::class)
    fun encryptFile(
        inputFile: File,
        outputDirectory: File,
        recipientAgreementPublicKey: ByteArray,
        senderSigningPrivateKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
        filePrefix: String = UUID.randomUUID().toString(),
    ): SealedFileSet {
        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) {
            throw IOException("Unable to create output directory: ${outputDirectory.path}")
        }
        val payload = encrypt(
            plaintext = inputFile.readBytes(),
            recipientAgreementPublicKey = recipientAgreementPublicKey,
            senderSigningPrivateKey = senderSigningPrivateKey,
            salt = salt,
        )
        val fileSet = SealedFileSet(
            ephemeralPublicKeyFile = File(outputDirectory, "$filePrefix-ephemeral.dat"),
            ciphertextFile = File(outputDirectory, "$filePrefix-ciphertext.dat"),
            signatureFile = File(outputDirectory, "$filePrefix-signature.dat"),
        )
        try {
            writeFileAtomically(fileSet.ephemeralPublicKeyFile, payload.ephemeralPublicKey)
            writeFileAtomically(fileSet.ciphertextFile, payload.ciphertext)
            writeFileAtomically(fileSet.signatureFile, payload.signature)
            return fileSet
        } catch (e: Throwable) {
            fileSet.deleteAll()
            throw e
        }
    }

    /**
     * Reads [inputFile] and returns an in-memory [SealedPayload].
     */
    @Throws(IOException::class)
    fun encryptFile(
        inputFile: File,
        recipientAgreementPublicKey: ByteArray,
        senderSigningPrivateKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
    ): SealedPayload = encrypt(
        plaintext = inputFile.readBytes(),
        recipientAgreementPublicKey = recipientAgreementPublicKey,
        senderSigningPrivateKey = senderSigningPrivateKey,
        salt = salt,
    )

    /**
     * Reads staged `.dat` assets from [sealedFiles], verifies and decrypts them,
     * and writes the plaintext atomically to [outputFile].
     */
    @Throws(DecryptionException::class, IOException::class)
    fun decryptFile(
        sealedFiles: SealedFileSet,
        outputFile: File,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
    ): File {
        val payload = SealedPayload(
            ephemeralPublicKey = sealedFiles.ephemeralPublicKeyFile.readBytes(),
            ciphertext = sealedFiles.ciphertextFile.readBytes(),
            signature = sealedFiles.signatureFile.readBytes(),
        )
        return decryptToFile(
            payload = payload,
            outputFile = outputFile,
            recipientAgreementPrivateKey = recipientAgreementPrivateKey,
            senderSigningPublicKey = senderSigningPublicKey,
            salt = salt,
        )
    }

    /**
     * Verifies and decrypts [payload], writing the plaintext atomically to [outputFile].
     * Guarantees [outputFile] is never created or partially written if authentication fails.
     */
    @Throws(DecryptionException::class, IOException::class)
    fun decryptToFile(
        payload: SealedPayload,
        outputFile: File,
        recipientAgreementPrivateKey: ByteArray,
        senderSigningPublicKey: ByteArray,
        salt: ByteArray = defaultProtocolSaltBytes,
        additionalData: ByteArray? = null,
    ): File {
        val plaintext = decrypt(
            payload = payload,
            recipientAgreementPrivateKey = recipientAgreementPrivateKey,
            senderSigningPublicKey = senderSigningPublicKey,
            salt = salt,
            additionalData = additionalData,
        )
        writeFileAtomically(outputFile, plaintext)
        return outputFile
    }

    companion object {
        /**
         * Exact 64-byte UTF-8 protocol salt from `apple/Flashpaper/Types/World/Crypto/PublicKeyCryptography.swift`.
         * Note: `"deepend"` intentionally has no space.
         */
        const val DEFAULT_PROTOCOL_SALT_STRING: String =
            "Working on the weekend as usual, way off in the deepend as usual"

        const val KEY_SIZE_BYTES: Int = 32
        const val SIGNATURE_SIZE_BYTES: Int = 64
        const val NONCE_SIZE_BYTES: Int = 12
        const val TAG_SIZE_BYTES: Int = 16
        const val SEALED_BOX_OVERHEAD_BYTES: Int = NONCE_SIZE_BYTES + TAG_SIZE_BYTES

        private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()

        fun defaultProtocolSalt(): ByteArray =
            DEFAULT_PROTOCOL_SALT_STRING.toByteArray(Charsets.UTF_8)

        /**
         * Exact mirror of Apple's `GenericPasswordConvertible.keyByteDescription` (`L10n.keyByteCount`).
         * Never logs raw key material.
         */
        fun redactedKeyByteDescription(keyBytes: ByteArray): String =
            "Key representation contains ${keyBytes.size} bytes."

        fun generateAgreementKeyPair(secureRandom: SecureRandom = SecureRandom()): AgreementKeyPair {
            val privateParams = X25519PrivateKeyParameters(secureRandom)
            val publicParams = privateParams.generatePublicKey()
            return AgreementKeyPair(
                privateKey = privateParams.encoded,
                publicKey = publicParams.encoded,
            )
        }

        fun generateSigningKeyPair(secureRandom: SecureRandom = SecureRandom()): SigningKeyPair {
            val privateParams = Ed25519PrivateKeyParameters(secureRandom)
            val publicParams = privateParams.generatePublicKey()
            return SigningKeyPair(
                privateKey = privateParams.encoded,
                publicKey = publicParams.encoded,
            )
        }

        fun generateSymmetricKey(secureRandom: SecureRandom = SecureRandom()): ByteArray =
            ByteArray(KEY_SIZE_BYTES).also { secureRandom.nextBytes(it) }

        fun deriveAgreementPublicKey(privateKey: ByteArray): ByteArray {
            require(privateKey.size == KEY_SIZE_BYTES) {
                "X25519 private key must be $KEY_SIZE_BYTES bytes, got ${privateKey.size}."
            }
            return X25519PrivateKeyParameters(privateKey).generatePublicKey().encoded
        }

        fun deriveSigningPublicKey(privateKey: ByteArray): ByteArray {
            require(privateKey.size == KEY_SIZE_BYTES) {
                "Ed25519 private key must be $KEY_SIZE_BYTES bytes, got ${privateKey.size}."
            }
            return Ed25519PrivateKeyParameters(privateKey).generatePublicKey().encoded
        }

        fun isValidAgreementPublicKey(bytes: ByteArray): Boolean {
            if (bytes.size != KEY_SIZE_BYTES) return false
            var secret: ByteArray? = null
            return try {
                val agreement = X25519Agreement()
                agreement.init(X25519PrivateKeyParameters(ByteArray(KEY_SIZE_BYTES) { 1 }))
                val output = ByteArray(agreement.agreementSize)
                secret = output
                agreement.calculateAgreement(X25519PublicKeyParameters(bytes), output, 0)
                output.any { it != 0.toByte() }
            } catch (_: RuntimeException) {
                false
            } finally {
                secret?.fill(0)
            }
        }

        fun isValidSigningPublicKey(bytes: ByteArray): Boolean {
            if (bytes.size != KEY_SIZE_BYTES) return false
            return runCatching { Ed25519PublicKeyParameters(bytes) }.isSuccess
        }

        /**
         * Computes the 32-byte RFC 7748 X25519 shared secret.
         * Rejects low-order peer public keys that produce an all-zero shared secret.
         */
        fun x25519SharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
            require(privateKey.size == KEY_SIZE_BYTES) {
                "X25519 private key must be $KEY_SIZE_BYTES bytes."
            }
            require(peerPublicKey.size == KEY_SIZE_BYTES) {
                "X25519 peer public key must be $KEY_SIZE_BYTES bytes."
            }
            val agreement = X25519Agreement()
            agreement.init(X25519PrivateKeyParameters(privateKey))
            val secret = ByteArray(agreement.agreementSize)
            agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey), secret, 0)
            return secret
        }

        /**
         * Derives [outputLength] key bytes using RFC 5869 HKDF-SHA256.
         */
        fun hkdfSha256(
            ikm: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            outputLength: Int = KEY_SIZE_BYTES,
        ): ByteArray {
            require(outputLength > 0) { "HKDF output length must be positive." }
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(ikm, salt, info))
            val derived = ByteArray(outputLength)
            hkdf.generateBytes(derived, 0, outputLength)
            return derived
        }

        private val AAD_SIGNATURE_DOMAIN = "Flashpaper/aad/v2".toByteArray(Charsets.UTF_8)

        fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        /**
         * Seals [plaintext] with RFC 8439 ChaCha20-Poly1305 (256-bit key, 96-bit nonce, 128-bit tag, optional AAD).
         * Returns the exact CryptoKit `ChaChaPoly.SealedBox.combined` wire format:
         * `nonce (12B) || ciphertext (N B) || tag (16B)` (length `plaintext.size + 28`).
         */
        fun sealSymmetric(
            plaintext: ByteArray,
            symmetricKey: ByteArray,
            nonce: ByteArray? = null,
            secureRandom: SecureRandom = SecureRandom(),
            additionalData: ByteArray? = null,
        ): ByteArray {
            require(symmetricKey.size == KEY_SIZE_BYTES) {
                "ChaCha20-Poly1305 key must be $KEY_SIZE_BYTES bytes."
            }
            val iv = if (nonce != null) {
                require(nonce.size == NONCE_SIZE_BYTES) {
                    "ChaCha20-Poly1305 nonce must be $NONCE_SIZE_BYTES bytes."
                }
                nonce.copyOf()
            } else {
                ByteArray(NONCE_SIZE_BYTES).also { secureRandom.nextBytes(it) }
            }

            val aad = additionalData?.takeIf { it.isNotEmpty() }
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(symmetricKey), TAG_SIZE_BYTES * 8, iv, aad))
            val outputSize = cipher.getOutputSize(plaintext.size)
            val combined = ByteArray(NONCE_SIZE_BYTES + outputSize)
            System.arraycopy(iv, 0, combined, 0, NONCE_SIZE_BYTES)

            var offset = NONCE_SIZE_BYTES
            offset += cipher.processBytes(plaintext, 0, plaintext.size, combined, offset)
            offset += cipher.doFinal(combined, offset)
            return if (offset == combined.size) combined else combined.copyOf(offset)
        }

        /**
         * Opens a ChaCha20-Poly1305 combined box (`nonce (12B) || ciphertext (N B) || tag (16B)`).
         *
         * @throws DecryptionException.InvalidCiphertext if [combined] is shorter than 28 bytes.
         * @throws DecryptionException.AuthenticationError if Poly1305 tag verification fails.
         */
        @Throws(DecryptionException::class)
        fun openSymmetric(
            combined: ByteArray,
            symmetricKey: ByteArray,
            additionalData: ByteArray? = null,
        ): ByteArray {
            require(symmetricKey.size == KEY_SIZE_BYTES) {
                "ChaCha20-Poly1305 key must be $KEY_SIZE_BYTES bytes."
            }
            if (combined.size < SEALED_BOX_OVERHEAD_BYTES) {
                throw DecryptionException.InvalidCiphertext(
                    "Ciphertext too short (${combined.size} bytes; minimum $SEALED_BOX_OVERHEAD_BYTES bytes).",
                )
            }

            val nonce = combined.copyOfRange(0, NONCE_SIZE_BYTES)
            val ciphertextAndTagLength = combined.size - NONCE_SIZE_BYTES
            val aad = additionalData?.takeIf { it.isNotEmpty() }
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(symmetricKey), TAG_SIZE_BYTES * 8, nonce, aad))

            val output = ByteArray(cipher.getOutputSize(ciphertextAndTagLength))
            return try {
                var written = cipher.processBytes(combined, NONCE_SIZE_BYTES, ciphertextAndTagLength, output, 0)
                written += cipher.doFinal(output, written)
                if (written == output.size) output else output.copyOf(written)
            } catch (e: InvalidCipherTextException) {
                output.fill(0)
                throw DecryptionException.AuthenticationError("ChaCha20-Poly1305 authentication failed.", e)
            }
        }

        @Throws(DecryptionException::class, IOException::class)
        internal fun openSymmetricToFile(
            combined: ByteArray,
            symmetricKey: ByteArray,
            additionalData: ByteArray? = null,
            destinationFile: File,
        ) {
            require(symmetricKey.size == KEY_SIZE_BYTES)
            if (combined.size < SEALED_BOX_OVERHEAD_BYTES) throw DecryptionException.InvalidCiphertext()
            val parent = destinationFile.parentFile ?: throw IOException("Target file has no parent directory")
            if (!parent.isDirectory) throw IOException("Parent directory does not exist: ${parent.path}")
            val temp = File(parent, ".${destinationFile.name}.${UUID.randomUUID()}.tmp")
            val nonce = combined.copyOfRange(0, NONCE_SIZE_BYTES)
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(symmetricKey), TAG_SIZE_BYTES * 8, nonce,
                additionalData?.takeIf { it.isNotEmpty() }))
            val buffer = ByteArray(128 * 1024 + 32)
            try {
                FileOutputStream(temp).use { output ->
                    var offset = NONCE_SIZE_BYTES
                    while (offset < combined.size) {
                        val length = minOf(buffer.size - 32, combined.size - offset)
                        val written = cipher.processBytes(combined, offset, length, buffer, 0)
                        if (written > 0) output.write(buffer, 0, written)
                        offset += length
                    }
                    val final = cipher.doFinal(buffer, 0)
                    if (final > 0) output.write(buffer, 0, final)
                    output.flush()
                    try { output.fd.sync() } catch (_: IOException) {}
                }
                try {
                    Files.move(temp.toPath(), destinationFile.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), destinationFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (error: InvalidCipherTextException) {
                throw DecryptionException.AuthenticationError("ChaCha20-Poly1305 authentication failed.", error)
            } finally {
                buffer.fill(0)
                temp.delete()
            }
        }

        /**
         * Streaming file-to-file ChaCha20-Poly1305 seal producing exact CryptoKit combined format
         * (`nonce (12B) || ciphertext || tag (16B)`) with O(1) JVM heap allocation (F112).
         * Returns the exact total ciphertext byte count written to [outputFile].
         */
        @Throws(IOException::class)
        fun sealSymmetricFileToFile(
            inputFile: File,
            outputFile: File,
            symmetricKey: ByteArray,
            nonce: ByteArray? = null,
            secureRandom: SecureRandom = SecureRandom(),
            additionalData: ByteArray? = null,
        ): Long {
            require(symmetricKey.size == KEY_SIZE_BYTES) {
                "ChaCha20-Poly1305 key must be $KEY_SIZE_BYTES bytes."
            }
            val iv = if (nonce != null) {
                require(nonce.size == NONCE_SIZE_BYTES) {
                    "ChaCha20-Poly1305 nonce must be $NONCE_SIZE_BYTES bytes."
                }
                nonce.copyOf()
            } else {
                ByteArray(NONCE_SIZE_BYTES).also { secureRandom.nextBytes(it) }
            }
            val parent = outputFile.parentFile ?: throw IOException("Target file has no parent directory")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Unable to create parent directory: ${parent.path}")
            }
            val temp = File(parent, ".${outputFile.name}.${UUID.randomUUID()}.tmp")
            val cipher = ChaCha20Poly1305()
            cipher.init(
                true,
                AEADParameters(KeyParameter(symmetricKey), TAG_SIZE_BYTES * 8, iv, additionalData?.takeIf { it.isNotEmpty() }),
            )
            val inBuf = ByteArray(128 * 1024)
            val outBuf = ByteArray(128 * 1024 + 64)
            var totalWritten = 0L
            try {
                FileInputStream(inputFile).use { input ->
                    FileOutputStream(temp).use { output ->
                        output.write(iv)
                        totalWritten += iv.size
                        while (true) {
                            val read = input.read(inBuf)
                            if (read <= 0) break
                            val written = cipher.processBytes(inBuf, 0, read, outBuf, 0)
                            if (written > 0) {
                                output.write(outBuf, 0, written)
                                totalWritten += written
                            }
                        }
                        val finalBytes = cipher.doFinal(outBuf, 0)
                        if (finalBytes > 0) {
                            output.write(outBuf, 0, finalBytes)
                            totalWritten += finalBytes
                        }
                        output.flush()
                        try { output.fd.sync() } catch (_: IOException) {}
                    }
                }
                try {
                    Files.move(
                        temp.toPath(),
                        outputFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                return totalWritten
            } finally {
                inBuf.fill(0)
                outBuf.fill(0)
                temp.delete()
            }
        }

        /**
         * Streaming file-to-file ChaCha20-Poly1305 decryption with O(1) JVM heap allocation (F112).
         * Guarantees [destinationFile] is never created or modified if authentication fails.
         * Returns the exact plaintext byte count written to [destinationFile].
         */
        @Throws(DecryptionException::class, IOException::class)
        fun openSymmetricFileToFile(
            inputFile: File,
            destinationFile: File,
            symmetricKey: ByteArray,
            additionalData: ByteArray? = null,
        ): Long {
            require(symmetricKey.size == KEY_SIZE_BYTES) {
                "ChaCha20-Poly1305 key must be $KEY_SIZE_BYTES bytes."
            }
            if (!inputFile.isFile || inputFile.length() < SEALED_BOX_OVERHEAD_BYTES) {
                throw DecryptionException.InvalidCiphertext(
                    "Ciphertext too short (${inputFile.length()} bytes; minimum $SEALED_BOX_OVERHEAD_BYTES bytes).",
                )
            }
            val parent = destinationFile.parentFile ?: throw IOException("Target file has no parent directory")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Unable to create parent directory: ${parent.path}")
            }
            val temp = File(parent, ".${destinationFile.name}.${UUID.randomUUID()}.tmp")
            val inBuf = ByteArray(128 * 1024)
            val outBuf = ByteArray(128 * 1024 + 64)
            var totalPlain = 0L
            try {
                FileInputStream(inputFile).use { input ->
                    val nonce = ByteArray(NONCE_SIZE_BYTES)
                    var nonceRead = 0
                    while (nonceRead < NONCE_SIZE_BYTES) {
                        val n = input.read(nonce, nonceRead, NONCE_SIZE_BYTES - nonceRead)
                        if (n <= 0) throw DecryptionException.InvalidCiphertext()
                        nonceRead += n
                    }
                    val cipher = ChaCha20Poly1305()
                    cipher.init(
                        false,
                        AEADParameters(
                            KeyParameter(symmetricKey),
                            TAG_SIZE_BYTES * 8,
                            nonce,
                            additionalData?.takeIf { it.isNotEmpty() },
                        ),
                    )
                    FileOutputStream(temp).use { output ->
                        while (true) {
                            val read = input.read(inBuf)
                            if (read <= 0) break
                            val written = cipher.processBytes(inBuf, 0, read, outBuf, 0)
                            if (written > 0) {
                                output.write(outBuf, 0, written)
                                totalPlain += written
                            }
                        }
                        val finalBytes = cipher.doFinal(outBuf, 0)
                        if (finalBytes > 0) {
                            output.write(outBuf, 0, finalBytes)
                            totalPlain += finalBytes
                        }
                        output.flush()
                        try { output.fd.sync() } catch (_: IOException) {}
                    }
                }
                try {
                    Files.move(
                        temp.toPath(),
                        destinationFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), destinationFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                return totalPlain
            } catch (error: InvalidCipherTextException) {
                throw DecryptionException.AuthenticationError("ChaCha20-Poly1305 authentication failed.", error)
            } finally {
                inBuf.fill(0)
                outBuf.fill(0)
                temp.delete()
            }
        }

        /**
         * Computes a 64-byte RFC 8032 PureEdDSA Ed25519 signature over [data].
         */
        fun sign(data: ByteArray, signingPrivateKey: ByteArray): ByteArray =
            signSegments(signingPrivateKey, data)

        internal fun signSegments(signingPrivateKey: ByteArray, vararg segments: ByteArray): ByteArray {
            require(signingPrivateKey.size == KEY_SIZE_BYTES) {
                "Ed25519 private key must be $KEY_SIZE_BYTES bytes."
            }
            val signer = Ed25519Signer()
            signer.init(true, Ed25519PrivateKeyParameters(signingPrivateKey))
            for (segment in segments) {
                if (segment.isNotEmpty()) signer.update(segment, 0, segment.size)
            }
            return signer.generateSignature()
        }

        /**
         * Verifies a 64-byte RFC 8032 Ed25519 signature over [data].
         * Returns `false` cleanly for invalid key lengths, signature lengths, or mismatched signatures.
         */
        fun verify(
            signature: ByteArray,
            data: ByteArray,
            signingPublicKey: ByteArray,
        ): Boolean = verifySegments(signature, signingPublicKey, data)

        internal fun verifySegments(
            signature: ByteArray,
            signingPublicKey: ByteArray,
            vararg segments: ByteArray,
        ): Boolean {
            if (signature.size != SIGNATURE_SIZE_BYTES || signingPublicKey.size != KEY_SIZE_BYTES) {
                return false
            }
            return try {
                val verifier = Ed25519Signer()
                verifier.init(false, Ed25519PublicKeyParameters(signingPublicKey))
                for (segment in segments) {
                    if (segment.isNotEmpty()) verifier.update(segment, 0, segment.size)
                }
                verifier.verifySignature(signature)
            } catch (_: RuntimeException) {
                false
            }
        }

        /** Computes a 32-byte SHA-256 digest. */
        fun sha256(data: ByteArray): ByteArray {
            val digest = SHA256Digest()
            digest.update(data, 0, data.size)
            val output = ByteArray(digest.digestSize)
            digest.doFinal(output, 0)
            return output
        }

        /** Computes a 64-character lowercase hex SHA-256 digest. */
        fun sha256Hex(data: ByteArray): String = toHex(sha256(data))

        internal fun toHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }

        internal fun concat(vararg arrays: ByteArray): ByteArray {
            var totalLength = 0
            for (array in arrays) {
                totalLength += array.size
            }
            val result = ByteArray(totalLength)
            var position = 0
            for (array in arrays) {
                System.arraycopy(array, 0, result, position, array.size)
                position += array.size
            }
            return result
        }

        /**
         * Writes [bytes] to a sibling temp file and atomically moves it into place at [target].
         * Fails without creating partial output if [target]'s parent directory does not exist.
         */
        @Throws(IOException::class)
        internal fun writeFileAtomically(target: File, bytes: ByteArray) {
            val parent = target.parentFile
                ?: throw IOException("Target file has no parent directory: ${target.path}")
            if (!parent.exists() || !parent.isDirectory) {
                throw IOException("Parent directory does not exist: ${parent.path}")
            }
            val tempFile = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tempFile).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: IOException) {
                        // Some filesystems (e.g. tmpfs / test sandboxes) do not support fsync.
                    }
                }
                try {
                    Files.move(
                        tempFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: IOException) {
                    Files.move(
                        tempFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } catch (e: Throwable) {
                tempFile.delete()
                throw e
            }
        }
    }
}
