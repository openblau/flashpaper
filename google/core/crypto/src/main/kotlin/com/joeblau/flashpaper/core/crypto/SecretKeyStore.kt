package com.joeblau.flashpaper.core.crypto

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Exact 1:1 mirror of Flashpaper's Keychain account identifiers from
 * `apple/Flashpaper/Types/World/Constants.swift` and `GenericPasswordStore.swift`.
 */
object KeyStoreAliases {
    const val PRIVATE_ENCRYPTION_KEY: String = "private_encryption_key"
    const val PUBLIC_ENCRYPTION_KEY: String = "public_encryption_key"
    const val PRIVATE_SIGNING_KEY: String = "private_signing_key"
    const val PUBLIC_SIGNING_KEY: String = "public_signing_key"
    const val LEGACY_PRIVATE_ENCRYPTION_KEY: String = "legacy_private_encryption_key"
    const val PKI_KEY_METADATA: String = "pki_key_metadata"
    const val ROUND_TRIP_TEST_KEY: String = "app.flashpaper.genericpassword.test"
    const val SPOTIFY_REFRESH_TOKEN_PREFIX: String = "com.joeblau.flashpaper.spotify.refresh."

    fun spotifyRefreshTokenAlias(clientId: String): String =
        "$SPOTIFY_REFRESH_TOKEN_PREFIX$clientId"
}

/**
 * 1:1 mirror of Apple's `KeyStoreError` (`apple/Flashpaper/Types/World/Crypto/KeyStoreError.swift`).
 */
class KeyStoreException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Hardware-backed secret persistence contract mirroring Apple's `GenericPasswordStore`.
 *
 * Supports Curve25519 keys, symmetric keys, and arbitrary secrets (such as Spotify OAuth refresh tokens)
 * with clean upsert semantics, idempotent deletion, and redacted byte-count diagnostics.
 */
interface SecretKeyStore {
    /**
     * Stores or replaces [rawBytes] under [alias] (clean upsert; overwriting never fails as duplicate).
     * Implementations must never log raw key material.
     */
    @Throws(KeyStoreException::class)
    fun storeKey(alias: String, rawBytes: ByteArray)

    /**
     * Reads raw secret bytes for [alias], or returns `null` if no entry exists.
     * Returned buffer is an owned copy; callers should zero it when finished with private material.
     */
    @Throws(KeyStoreException::class)
    fun readKey(alias: String): ByteArray?

    /**
     * Removes any stored entry for [alias]. Succeeds cleanly if [alias] does not exist (idempotent).
     */
    @Throws(KeyStoreException::class)
    fun deleteKey(alias: String)

    /**
     * Deletes every key/secret managed by this store.
     */
    @Throws(KeyStoreException::class)
    fun clearAll()

    /**
     * Returns the byte length of the stored secret for [alias], or `0` if not present.
     */
    @Throws(KeyStoreException::class)
    fun keyByteCount(alias: String): Int

    /**
     * Mirrors Apple's `GenericPasswordStore.roundTrip`: deletes, stores, and reads back [rawBytes]
     * to verify hardware keystore persistence integrity.
     */
    @Throws(KeyStoreException::class)
    fun roundTrip(
        rawBytes: ByteArray,
        alias: String = KeyStoreAliases.ROUND_TRIP_TEST_KEY,
    ): ByteArray {
        deleteKey(alias)
        storeKey(alias, rawBytes)
        return readKey(alias)
            ?: throw KeyStoreException("Failed to locate stored key.")
    }

    /**
     * Redacted diagnostic string matching Apple's `GenericPasswordConvertible.keyByteDescription`.
     */
    @Throws(KeyStoreException::class)
    fun keyByteDescription(alias: String): String =
        "Key representation contains ${keyByteCount(alias)} bytes."

    /**
     * Atomically applies a batch of alias updates (`null` deletes the alias; non-null stores it).
     * Hardware-backed stores persist every entry in a single `SharedPreferences.Editor.commit()`,
     * preventing partial-write windows across process death or transient keystore errors.
     */
    @Throws(KeyStoreException::class)
    fun commitMutations(mutations: Map<String, ByteArray?>) {
        if (mutations.isEmpty()) return
        val previous = LinkedHashMap<String, ByteArray?>(mutations.size)
        for (alias in mutations.keys) {
            previous[alias] = readKey(alias)
        }
        try {
            for ((alias, bytes) in mutations) {
                if (bytes == null) deleteKey(alias) else storeKey(alias, bytes)
            }
        } catch (error: Throwable) {
            for ((alias, bytes) in previous) {
                runCatching {
                    if (bytes == null) deleteKey(alias) else storeKey(alias, bytes)
                }.onFailure { rollbackError -> error.addSuppressed(rollbackError) }
            }
            throw error
        } finally {
            previous.values.forEach { it?.fill(0) }
        }
    }

    /** Convenience helper for storing UTF-8 secrets (e.g. Spotify OAuth refresh tokens). */
    @Throws(KeyStoreException::class)
    fun storeString(alias: String, secret: String) {
        storeKey(alias, secret.toByteArray(Charsets.UTF_8))
    }

    /** Convenience helper for reading UTF-8 secrets (e.g. Spotify OAuth refresh tokens). */
    @Throws(KeyStoreException::class)
    fun readString(alias: String): String? =
        readKey(alias)?.toString(Charsets.UTF_8)

    /** Stores both private and public X25519 keys atomically under the standard Flashpaper aliases. */
    @Throws(KeyStoreException::class)
    fun storeAgreementKeyPair(keyPair: AgreementKeyPair) {
        commitMutations(
            mapOf(
                KeyStoreAliases.PRIVATE_ENCRYPTION_KEY to keyPair.privateKey,
                KeyStoreAliases.PUBLIC_ENCRYPTION_KEY to keyPair.publicKey,
            ),
        )
    }

    /**
     * Reads the stored X25519 key pair, always deriving the public key directly from the stored
     * private key so torn or stale public-key blobs can never produce a mismatched pair (F052).
     */
    @Throws(KeyStoreException::class)
    fun readAgreementKeyPair(): AgreementKeyPair? {
        val privateBytes = readKey(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY) ?: return null
        val publicBytes = PublicKeyCryptography.deriveAgreementPublicKey(privateBytes)
        return AgreementKeyPair(privateKey = privateBytes, publicKey = publicBytes)
    }

    /** Stores both private and public Ed25519 keys atomically under the standard Flashpaper aliases. */
    @Throws(KeyStoreException::class)
    fun storeSigningKeyPair(keyPair: SigningKeyPair) {
        commitMutations(
            mapOf(
                KeyStoreAliases.PRIVATE_SIGNING_KEY to keyPair.privateKey,
                KeyStoreAliases.PUBLIC_SIGNING_KEY to keyPair.publicKey,
            ),
        )
    }

    /**
     * Reads the stored Ed25519 key pair, always deriving the public key directly from the stored
     * private key so torn or stale public-key blobs can never produce a mismatched pair (F052).
     */
    @Throws(KeyStoreException::class)
    fun readSigningKeyPair(): SigningKeyPair? {
        val privateBytes = readKey(KeyStoreAliases.PRIVATE_SIGNING_KEY) ?: return null
        val publicBytes = PublicKeyCryptography.deriveSigningPublicKey(privateBytes)
        return SigningKeyPair(privateKey = privateBytes, publicKey = publicBytes)
    }
}

/**
 * Hardware-backed Android Keystore implementation of [SecretKeyStore].
 *
 * Uses a non-exportable AES-256-GCM master wrapping key stored in `AndroidKeyStore`:
 * - Prefers StrongBox (`setIsStrongBoxBacked(true)`) with automatic fallback to TEE (`false`).
 * - Configured for background accessibility after first boot unlock (`setUnlockedDeviceRequired(false)` +
 *   credential-encrypted app-private `SharedPreferences`), matching iOS `kSecAttrAccessibleAfterFirstUnlock`.
 * - Binds each entry's [alias] as AES-GCM AAD so wrapped blobs cannot be swapped across aliases.
 */
class AndroidKeyStoreSecretKeyStore(
    context: Context,
    private val masterKeyAlias: String = DEFAULT_MASTER_KEY_ALIAS,
    preferencesName: String = DEFAULT_PREFERENCES_NAME,
) : SecretKeyStore {
    private val lock = Any()
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    @Volatile
    private var strongBoxBacked: Boolean = false

    @Volatile
    private var cachedMasterKey: SecretKey? = null

    /** Indicates whether the currently initialized wrapping key is backed by StrongBox hardware. */
    val isStrongBoxBacked: Boolean
        get() = strongBoxBacked

    override fun storeKey(alias: String, rawBytes: ByteArray) {
        commitMutations(mapOf(alias to rawBytes))
    }

    override fun commitMutations(mutations: Map<String, ByteArray?>) {
        if (mutations.isEmpty()) return
        for (alias in mutations.keys) validateAlias(alias)
        synchronized(lock) {
            try {
                // Encrypt all entries before opening the editor so any cipher failure leaves storage untouched.
                val encodedEntries = LinkedHashMap<String, String?>(mutations.size)
                for ((alias, rawBytes) in mutations) {
                    if (rawBytes == null) {
                        encodedEntries[storageKey(alias)] = null
                    } else {
                        val cipher = initEncryptCipher()
                        cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
                        val iv = cipher.iv
                            ?: throw KeyStoreException("Android Keystore did not provide a GCM IV.")
                        if (iv.size > 0xFF) {
                            throw KeyStoreException("Unexpected GCM IV length: ${iv.size}.")
                        }
                        val ciphertext = cipher.doFinal(rawBytes)
                        val blob = ByteArray(2 + iv.size + ciphertext.size)
                        blob[0] = BLOB_VERSION
                        blob[1] = iv.size.toByte()
                        System.arraycopy(iv, 0, blob, 2, iv.size)
                        System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)
                        encodedEntries[storageKey(alias)] = Base64.getEncoder().encodeToString(blob)
                    }
                }
                val editor = preferences.edit()
                for ((key, encoded) in encodedEntries) {
                    if (encoded == null) editor.remove(key) else editor.putString(key, encoded)
                }
                if (!editor.commit()) {
                    throw KeyStoreException("Unable to commit encrypted secret batch to storage.")
                }
            } catch (e: KeyStoreException) {
                throw e
            } catch (e: Exception) {
                throw KeyStoreException("Unable to commit secret keystore batch.", e)
            }
        }
    }

    override fun storeAgreementKeyPair(keyPair: AgreementKeyPair) = commitMutations(
        mapOf(
            KeyStoreAliases.PRIVATE_ENCRYPTION_KEY to keyPair.privateKey,
            KeyStoreAliases.PUBLIC_ENCRYPTION_KEY to keyPair.publicKey,
        ),
    )

    override fun readAgreementKeyPair(): AgreementKeyPair? = synchronized(lock) {
        super<SecretKeyStore>.readAgreementKeyPair()
    }

    override fun storeSigningKeyPair(keyPair: SigningKeyPair) = commitMutations(
        mapOf(
            KeyStoreAliases.PRIVATE_SIGNING_KEY to keyPair.privateKey,
            KeyStoreAliases.PUBLIC_SIGNING_KEY to keyPair.publicKey,
        ),
    )

    override fun readSigningKeyPair(): SigningKeyPair? = synchronized(lock) {
        super<SecretKeyStore>.readSigningKeyPair()
    }

    override fun readKey(alias: String): ByteArray? {
        validateAlias(alias)
        synchronized(lock) {
            val encoded = preferences.getString(storageKey(alias), null) ?: return null
            return try {
                val blob = Base64.getDecoder().decode(encoded)
                if (blob.size < 2 || blob[0] != BLOB_VERSION) {
                    throw KeyStoreException("Corrupted or unsupported wrapped key format for alias '$alias'.")
                }
                val ivLength = blob[1].toInt() and 0xFF
                if (ivLength < MIN_GCM_IV_BYTES || blob.size < 2 + ivLength + GCM_TAG_BYTES) {
                    throw KeyStoreException("Truncated wrapped key payload for alias '$alias'.")
                }
                val iv = blob.copyOfRange(2, 2 + ivLength)
                val ciphertext = blob.copyOfRange(2 + ivLength, blob.size)
                val cipher = initDecryptCipher(alias, iv)
                cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
                cipher.doFinal(ciphertext)
            } catch (e: KeyStoreException) {
                throw e
            } catch (e: Exception) {
                throw KeyStoreException("Keystore read failed for alias '$alias'.", e)
            }
        }
    }

    override fun deleteKey(alias: String) {
        validateAlias(alias)
        synchronized(lock) {
            val key = storageKey(alias)
            if (!preferences.contains(key)) return
            val committed = preferences.edit().remove(key).commit()
            if (!committed) {
                throw KeyStoreException("Unexpected deletion error for alias '$alias'.")
            }
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            val committed = preferences.edit().clear().commit()
            if (!committed) {
                throw KeyStoreException("Failed to clear secret store.")
            }
        }
    }

    override fun keyByteCount(alias: String): Int {
        val bytes = readKey(alias) ?: return 0
        return try {
            bytes.size
        } finally {
            bytes.fill(0)
        }
    }

    private fun initEncryptCipher(): Cipher {
        val hadCachedKey = cachedMasterKey != null
        val masterKey = getOrCreateMasterKey()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        return try {
            cipher.init(Cipher.ENCRYPT_MODE, masterKey)
            cipher
        } catch (e: GeneralSecurityException) {
            if (!hadCachedKey) throw e
            cachedMasterKey = null
            val reloaded = getOrCreateMasterKey()
            Cipher.getInstance(AES_GCM_TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, reloaded)
            }
        } catch (e: ProviderException) {
            if (!hadCachedKey) throw e
            cachedMasterKey = null
            val reloaded = getOrCreateMasterKey()
            Cipher.getInstance(AES_GCM_TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, reloaded)
            }
        }
    }

    private fun initDecryptCipher(alias: String, iv: ByteArray): Cipher {
        val hadCachedKey = cachedMasterKey != null
        val masterKey = getExistingMasterKey()
            ?: throw KeyStoreException("Android Keystore wrapping key missing for alias '$alias'.")
        val spec = GCMParameterSpec(GCM_TAG_BITS, iv)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        return try {
            cipher.init(Cipher.DECRYPT_MODE, masterKey, spec)
            cipher
        } catch (e: GeneralSecurityException) {
            if (!hadCachedKey) throw e
            cachedMasterKey = null
            val reloaded = getExistingMasterKey()
                ?: throw KeyStoreException("Android Keystore wrapping key missing for alias '$alias'.")
            Cipher.getInstance(AES_GCM_TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, reloaded, spec)
            }
        } catch (e: ProviderException) {
            if (!hadCachedKey) throw e
            cachedMasterKey = null
            val reloaded = getExistingMasterKey()
                ?: throw KeyStoreException("Android Keystore wrapping key missing for alias '$alias'.")
            Cipher.getInstance(AES_GCM_TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, reloaded, spec)
            }
        }
    }

    private fun getExistingMasterKey(): SecretKey? {
        cachedMasterKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (!keyStore.containsAlias(masterKeyAlias)) return null
        return (keyStore.getKey(masterKeyAlias, null) as? SecretKey)?.also {
            cachedMasterKey = it
        }
    }

    private fun getOrCreateMasterKey(): SecretKey {
        cachedMasterKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(masterKeyAlias)) {
            val existing = keyStore.getKey(masterKeyAlias, null) as? SecretKey
            if (existing != null) {
                cachedMasterKey = existing
                return existing
            }
            keyStore.deleteEntry(masterKeyAlias)
        }

        // Prefer StrongBox hardware security module, falling back gracefully to TEE.
        return try {
            generateMasterKey(useStrongBox = true).also {
                strongBoxBacked = true
                cachedMasterKey = it
            }
        } catch (_: StrongBoxUnavailableException) {
            generateMasterKey(useStrongBox = false).also {
                strongBoxBacked = false
                cachedMasterKey = it
            }
        } catch (_: ProviderException) {
            generateMasterKey(useStrongBox = false).also {
                strongBoxBacked = false
                cachedMasterKey = it
            }
        } catch (_: GeneralSecurityException) {
            generateMasterKey(useStrongBox = false).also {
                strongBoxBacked = false
                cachedMasterKey = it
            }
        }
    }

    private fun generateMasterKey(useStrongBox: Boolean): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER,
        )
        val spec = KeyGenParameterSpec.Builder(
            masterKeyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(AES_KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .setUnlockedDeviceRequired(false)
            .setIsStrongBoxBacked(useStrongBox)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        const val DEFAULT_MASTER_KEY_ALIAS: String = "com.joeblau.flashpaper.keystore.master.v1"
        const val DEFAULT_PREFERENCES_NAME: String = "com.joeblau.flashpaper.secret_keystore"

        private const val ANDROID_KEYSTORE_PROVIDER: String = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val AES_KEY_BITS: Int = 256
        private const val GCM_TAG_BITS: Int = 128
        private const val GCM_TAG_BYTES: Int = GCM_TAG_BITS / 8
        private const val MIN_GCM_IV_BYTES: Int = 12
        private const val BLOB_VERSION: Byte = 1

        private fun storageKey(alias: String): String {
            val encodedAlias = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(alias.toByteArray(Charsets.UTF_8))
            return "k_$encodedAlias"
        }

        private fun validateAlias(alias: String) {
            if (alias.isBlank()) {
                throw KeyStoreException("Key alias must not be blank.")
            }
        }
    }
}

/**
 * Thread-safe in-memory [SecretKeyStore] for JVM unit tests and offline previews.
 * Copies key buffers defensively on both writes and reads and zeroes discarded buffers.
 */
class InMemorySecretKeyStore : SecretKeyStore {
    private val lock = Any()
    private val entries = LinkedHashMap<String, ByteArray>()

    override fun storeKey(alias: String, rawBytes: ByteArray) {
        if (alias.isBlank()) {
            throw KeyStoreException("Key alias must not be blank.")
        }
        synchronized(lock) {
            entries.put(alias, rawBytes.copyOf())?.fill(0)
        }
    }

    override fun commitMutations(mutations: Map<String, ByteArray?>) {
        if (mutations.isEmpty()) return
        for (alias in mutations.keys) {
            if (alias.isBlank()) throw KeyStoreException("Key alias must not be blank.")
        }
        val copies = LinkedHashMap<String, ByteArray?>(mutations.size)
        for ((alias, bytes) in mutations) {
            copies[alias] = bytes?.copyOf()
        }
        synchronized(lock) {
            for ((alias, bytes) in copies) {
                val old = if (bytes == null) entries.remove(alias) else entries.put(alias, bytes)
                old?.fill(0)
            }
        }
    }

    override fun storeAgreementKeyPair(keyPair: AgreementKeyPair) = synchronized(lock) {
        super<SecretKeyStore>.storeAgreementKeyPair(keyPair)
    }

    override fun readAgreementKeyPair(): AgreementKeyPair? = synchronized(lock) {
        super<SecretKeyStore>.readAgreementKeyPair()
    }

    override fun storeSigningKeyPair(keyPair: SigningKeyPair) = synchronized(lock) {
        super<SecretKeyStore>.storeSigningKeyPair(keyPair)
    }

    override fun readSigningKeyPair(): SigningKeyPair? = synchronized(lock) {
        super<SecretKeyStore>.readSigningKeyPair()
    }

    override fun readKey(alias: String): ByteArray? {
        if (alias.isBlank()) {
            throw KeyStoreException("Key alias must not be blank.")
        }
        synchronized(lock) {
            return entries[alias]?.copyOf()
        }
    }

    override fun deleteKey(alias: String) {
        if (alias.isBlank()) {
            throw KeyStoreException("Key alias must not be blank.")
        }
        synchronized(lock) {
            entries.remove(alias)?.fill(0)
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            entries.values.forEach { it.fill(0) }
            entries.clear()
        }
    }

    override fun keyByteCount(alias: String): Int {
        if (alias.isBlank()) {
            throw KeyStoreException("Key alias must not be blank.")
        }
        synchronized(lock) {
            return entries[alias]?.size ?: 0
        }
    }

    /** Snapshot of currently stored key aliases (for diagnostics and testing). */
    fun aliases(): Set<String> = synchronized(lock) {
        entries.keys.toSet()
    }
}
