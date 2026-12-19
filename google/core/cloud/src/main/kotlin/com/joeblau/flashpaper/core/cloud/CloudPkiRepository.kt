package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.AndroidKeyStoreSecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.RecipientPublicKey
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.crypto.SigningKeyPair
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.PkiRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Private key backup document mirrored to the user's private cloud scope for multi-device sync.
 */
data class RemotePrivateKeyRecord(
    val uid: String,
    val agreementPrivateKey: ByteArray,
    val signingPrivateKey: ByteArray,
    val updatedAtEpochMs: Long,
)

/**
 * Public key record carrying explicit anti-spoofing ownership fields (`ownerUid` and `creatorUid`)
 * and `videoEnvelopeVersion` capability advertisement.
 */
data class RemotePublicKeyRecord(
    val documentId: String,
    val ownerUid: String,
    val creatorUid: String,
    val agreementPublicKey: ByteArray,
    val signingPublicKey: ByteArray,
    val videoEnvelopeVersion: Int?,
    val updatedAtEpochMs: Long,
    val previousSigningPublicKey: ByteArray? = null,
    val cryptoVersion: Int? = null,
)

/**
 * Pluggable remote PKI key store backend allowing production Firestore + offline/test in-memory use.
 */
interface RemotePkiStoreBackend {
    suspend fun fetchPrivateKey(uid: String): RemotePrivateKeyRecord?
    suspend fun savePrivateKey(record: RemotePrivateKeyRecord)
    suspend fun fetchPublicKey(uid: String): RemotePublicKeyRecord?
    suspend fun fetchPublicKeys(uids: List<String>): List<RemotePublicKeyRecord>
    suspend fun savePublicKey(record: RemotePublicKeyRecord)
    suspend fun deleteKeys(uid: String) {}
}

/**
 * Thread-safe in-memory [RemotePkiStoreBackend] used in local/demo/emulator mode when
 * `google-services.json` is absent and in JVM unit tests.
 */
class InMemoryRemotePkiStoreBackend : RemotePkiStoreBackend {
    private val privateKeys = ConcurrentHashMap<String, RemotePrivateKeyRecord>()
    private val publicKeys = ConcurrentHashMap<String, MutableList<RemotePublicKeyRecord>>()

    override suspend fun fetchPrivateKey(uid: String): RemotePrivateKeyRecord? =
        privateKeys[uid]?.let {
            it.copy(
                agreementPrivateKey = it.agreementPrivateKey.copyOf(),
                signingPrivateKey = it.signingPrivateKey.copyOf(),
            )
        }

    override suspend fun savePrivateKey(record: RemotePrivateKeyRecord) {
        privateKeys[record.uid] = record.copy(
            agreementPrivateKey = record.agreementPrivateKey.copyOf(),
            signingPrivateKey = record.signingPrivateKey.copyOf(),
        )
    }

    override suspend fun fetchPublicKey(uid: String): RemotePublicKeyRecord? {
        val docId = CloudSchema.publicKeyDocumentId(uid)
        return publicKeys[uid]?.firstOrNull { it.documentId == docId }?.copyBytes()
    }

    override suspend fun fetchPublicKeys(uids: List<String>): List<RemotePublicKeyRecord> =
        uids.flatMap { uid -> publicKeys[uid].orEmpty().map { it.copyBytes() } }

    override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
        val list = publicKeys.computeIfAbsent(record.creatorUid) { mutableListOf() }
        synchronized(list) {
            list.removeAll { it.documentId == record.documentId }
            list.add(record.copyBytes())
        }
    }

    override suspend fun deleteKeys(uid: String) {
        privateKeys.remove(uid)
        publicKeys.remove(uid)
    }

    /** Inserts a raw record (including potentially spoofed or legacy records) for unit testing. */
    fun putRawPublicKeyForTesting(targetBucketUid: String, record: RemotePublicKeyRecord) {
        val list = publicKeys.computeIfAbsent(targetBucketUid) { mutableListOf() }
        synchronized(list) {
            list.add(record.copyBytes())
        }
    }

    private fun RemotePublicKeyRecord.copyBytes(): RemotePublicKeyRecord = copy(
        agreementPublicKey = agreementPublicKey.copyOf(),
        signingPublicKey = signingPublicKey.copyOf(),
        previousSigningPublicKey = previousSigningPublicKey?.copyOf(),
    )
}

/**
 * Drive and Firestore implementation of [RemotePkiStoreBackend].
 * - Private keys are backed up to Drive app data. Legacy Firestore backups are read during setup.
 * - Public keys are published under `publicKeys/flashpaper-public-key-{uid}`
 */
class FirestoreRemotePkiStoreBackend(private val access: DriveAccess) : RemotePkiStoreBackend {
    private val db: FirebaseFirestore
        get() = FirebaseFirestore.getInstance()

    override suspend fun fetchPrivateKey(uid: String): RemotePrivateKeyRecord? {
        // Private keys stay strictly device-local; never import raw private keys from cloud storage.
        return null
    }

    override suspend fun savePrivateKey(record: RemotePrivateKeyRecord) {
        // Never upload plaintext private keys to Google Drive or Firestore.
    }

    /** Purges any legacy unencrypted private key backups from Google Drive appDataFolder and Firestore. */
    suspend fun purgeLegacyPrivateKeys(uid: String) {
        runCatching { access.files.remove(uid, "keys-v1") }
        runCatching {
            db.collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
                .document(uid)
                .delete()
                .await()
        }
        runCatching {
            val legacyPrivate = db.collection(CloudSchema.COLLECTION_USERS)
                .document(uid)
                .collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
                .get()
                .await()
            for (doc in legacyPrivate.documents) {
                runCatching { doc.reference.delete().await() }
            }
        }
    }

    override suspend fun fetchPublicKey(uid: String): RemotePublicKeyRecord? {
        val docId = CloudSchema.publicKeyDocumentId(uid)
        val doc = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
            .document(docId)
            .get()
            .await()
        if (!doc.exists()) return null
        return parsePublicKeySnapshot(doc.id, doc.getString("ownerUid"), doc.getString(CloudSchema.CryptoKey.CREATOR.rawValue), doc)
    }

    override suspend fun fetchPublicKeys(uids: List<String>): List<RemotePublicKeyRecord> {
        if (uids.isEmpty()) return emptyList()
        val found = ArrayList<RemotePublicKeyRecord>(uids.size)
        val docIds = uids.map { CloudSchema.publicKeyDocumentId(it) }
        for (chunk in docIds.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            val snap = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
                .whereIn(FieldPath.documentId(), chunk)
                .get()
                .await()
            for (doc in snap.documents) {
                parsePublicKeySnapshot(
                    documentId = doc.id,
                    ownerUid = doc.getString("ownerUid"),
                    creatorUid = doc.getString(CloudSchema.CryptoKey.CREATOR.rawValue),
                    doc = doc,
                )?.let(found::add)
            }
        }
        return found
    }

    override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
        val payload = hashMapOf<String, Any?>(
            "ownerUid" to record.ownerUid,
            CloudSchema.CryptoKey.CREATOR.rawValue to record.creatorUid,
            CloudSchema.CryptoKey.ENCRYPTION.rawValue to Blob.fromBytes(record.agreementPublicKey),
            CloudSchema.CryptoKey.SIGNING.rawValue to Blob.fromBytes(record.signingPublicKey),
            CloudSchema.CryptoKey.PREVIOUS_SIGNING.rawValue to (
                record.previousSigningPublicKey?.let(Blob::fromBytes) ?: FieldValue.delete()
                ),
            CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue to record.videoEnvelopeVersion,
            CloudSchema.CryptoKey.CRYPTO_VERSION.rawValue to (record.cryptoVersion ?: CloudPkiRepository.CURRENT_CRYPTO_VERSION),
            "updatedAtEpochMs" to record.updatedAtEpochMs,
        )
        db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
            .document(record.documentId)
            .set(payload, SetOptions.merge())
            .await()
    }

    override suspend fun deleteKeys(uid: String) {
        runCatching { access.files.remove(uid, "keys-v1") }
        runCatching {
            db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
                .document(CloudSchema.publicKeyDocumentId(uid))
                .delete()
                .await()
        }
        runCatching {
            db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
                .document(uid)
                .delete()
                .await()
        }
        runCatching {
            db.collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
                .document(uid)
                .delete()
                .await()
        }
        runCatching {
            val legacyPrivate = db.collection(CloudSchema.COLLECTION_USERS)
                .document(uid)
                .collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
                .get()
                .await()
            for (doc in legacyPrivate.documents) {
                runCatching { doc.reference.delete().await() }
            }
        }
    }

    private fun parsePublicKeySnapshot(
        documentId: String,
        ownerUid: String?,
        creatorUid: String?,
        doc: com.google.firebase.firestore.DocumentSnapshot,
    ): RemotePublicKeyRecord? {
        val enc = doc.getBlob(CloudSchema.CryptoKey.ENCRYPTION.rawValue)?.toBytes() ?: return null
        val sig = doc.getBlob(CloudSchema.CryptoKey.SIGNING.rawValue)?.toBytes() ?: return null
        val owner = ownerUid ?: creatorUid ?: return null
        val creator = creatorUid ?: return null
        val version = doc.getLong(CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue)?.toInt()
        val cryptoVersion = doc.getLong(CloudSchema.CryptoKey.CRYPTO_VERSION.rawValue)?.toInt()
        val previousSig = doc.getBlob(CloudSchema.CryptoKey.PREVIOUS_SIGNING.rawValue)?.toBytes()
            ?.takeIf { PublicKeyCryptography.isValidSigningPublicKey(it) }
        return RemotePublicKeyRecord(
            documentId = documentId,
            ownerUid = owner,
            creatorUid = creator,
            agreementPublicKey = enc,
            signingPublicKey = sig,
            videoEnvelopeVersion = version,
            updatedAtEpochMs = doc.getLong("updatedAtEpochMs") ?: 0L,
            previousSigningPublicKey = previousSig,
            cryptoVersion = cryptoVersion,
        )
    }

    companion object {
        private const val FIRESTORE_WHERE_IN_LIMIT = 30
    }
}

/**
 * 1:1 port of `apple/Flashpaper/Types/World/CloudKit/CKContainer+PKI.swift` implementing [PkiRepository].
 *
 * - Stores X25519 agreement + Ed25519 signing keypairs in hardware-backed [SecretKeyStore].
 * - Supports 3-step bootstrap: local keystore -> private cloud restore (multi-device sync) -> fresh generation.
 * - Publishes public keys with `videoEnvelopeVersion = 1` ([Constants.VIDEO_ENVELOPE_VERSION]).
 * - Enforces anti-spoofing ownership checks on all fetched recipient public keys.
 * - Supports destructive [resetKeys] replacing local and remote keypairs atomically.
 */
class CloudPkiRepository(
    private val secretKeyStore: SecretKeyStore,
    private val currentUidProvider: () -> String?,
    private val isDemoSessionProvider: () -> Boolean = { false },
    private val context: Context? = null,
    private val remoteBackendOverride: RemotePkiStoreBackend? = null,
    private val localFallbackBackend: InMemoryRemotePkiStoreBackend = InMemoryRemotePkiStoreBackend(),
    private val onBeforeKeysReset: (suspend () -> Unit)? = null,
    private val onKeysReset: (suspend () -> Unit)? = null,
    private val hasLegacyPeerRoutes: (() -> Boolean)? = null,
    private val onGraceRotationCompleted: (suspend () -> Unit)? = null,
    private val onLegacyGraceExpired: (suspend () -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : PkiRepository {

    constructor(
        context: Context,
        authRepository: GoogleAuthRepository,
        secretKeyStore: SecretKeyStore = AndroidKeyStoreSecretKeyStore(context),
        onBeforeKeysReset: (suspend () -> Unit)? = null,
        onKeysReset: (suspend () -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        secretKeyStore = secretKeyStore,
        currentUidProvider = { authRepository.currentUidOrNull() },
        isDemoSessionProvider = { authRepository.isDemoSession() },
        context = context.applicationContext,
        onBeforeKeysReset = onBeforeKeysReset,
        onKeysReset = onKeysReset,
        ioDispatcher = ioDispatcher,
    )

    private val mutex = Mutex()
    private val firestoreBackend: FirestoreRemotePkiStoreBackend by lazy { FirestoreRemotePkiStoreBackend(DriveAccess(requireNotNull(context))) }

    @Volatile private var driveUid: String? = null

    private fun activeBackend(): RemotePkiStoreBackend {
        if (remoteBackendOverride != null) return remoteBackendOverride
        val useFirebase = FirebaseRuntime.isConfigured(context) && !isDemoSessionProvider()
        return if (useFirebase) firestoreBackend else localFallbackBackend
    }

    override suspend fun ensureKeysBootstrapped(): Result<Unit> = withContext(ioDispatcher) {
        mutex.withLock {
            runCatching {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                val backend = activeBackend()

                // 1. Private keys stay strictly in the local hardware-backed SecretKeyStore.
                val localAgreement = runCatching { secretKeyStore.readAgreementKeyPair() }.getOrNull()
                val localSigning = runCatching { secretKeyStore.readSigningKeyPair() }.getOrNull()
                val matchesAccount = backend !is FirestoreRemotePkiStoreBackend ||
                    secretKeyStore.readKey("pairing.$uid")?.contentEquals(localAgreement?.publicKey) == true ||
                    driveUid == uid

                if (localAgreement != null && localSigning != null && matchesAccount) {
                    val (generation, rotatedAtMs) = readKeyMetadata()
                    // Graceful one-time auto-rotation off pre-hardening keys that may have been backed up in Firestore/Drive.
                    if (generation < CURRENT_KEY_GENERATION) {
                        val now = clockMs()
                        val newAgreement = PublicKeyCryptography.generateAgreementKeyPair()
                        val newSigning = PublicKeyCryptography.generateSigningKeyPair()
                        // Publish the new public key (advertising previousSigning grace) BEFORE switching local keys
                        // so an offline launch keeps operating seamlessly on existing keys until reachable.
                        backend.savePublicKey(
                            RemotePublicKeyRecord(
                                documentId = CloudSchema.publicKeyDocumentId(uid),
                                ownerUid = uid,
                                creatorUid = uid,
                                agreementPublicKey = newAgreement.publicKey,
                                signingPublicKey = newSigning.publicKey,
                                previousSigningPublicKey = localSigning.publicKey,
                                videoEnvelopeVersion = Constants.VIDEO_ENVELOPE_VERSION,
                                cryptoVersion = CURRENT_CRYPTO_VERSION,
                                updatedAtEpochMs = now,
                            ),
                        )
                        secretKeyStore.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, localAgreement.privateKey)
                        secretKeyStore.storeKey("legacyPairing.$uid", localAgreement.publicKey)
                        secretKeyStore.storeAgreementKeyPair(newAgreement)
                        secretKeyStore.storeSigningKeyPair(newSigning)
                        writeKeyMetadata(CURRENT_KEY_GENERATION, now)
                        if (backend is FirestoreRemotePkiStoreBackend) {
                            backend.purgeLegacyPrivateKeys(uid)
                            driveUid = uid
                            rememberPairingIdentity(uid)
                        }
                        runCatching { onGraceRotationCompleted?.invoke() }
                        return@runCatching
                    }

                    // Already on hardened v2 keys: retire expired grace keys cleanly.
                    secretKeyStore.storeAgreementKeyPair(localAgreement)
                    secretKeyStore.storeSigningKeyPair(localSigning)
                    var clearPreviousSigning = false
                    val hasLegacyKey = runCatching {
                        secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
                    }.getOrNull() != null
                    if (hasLegacyKey) {
                        val ageMs = if (rotatedAtMs > 0L) clockMs() - rotatedAtMs else LEGACY_KEY_MAX_GRACE_MS
                        val legacyPeersRemain = hasLegacyPeerRoutes?.invoke() == true
                        if (ageMs >= LEGACY_KEY_MAX_GRACE_MS || (ageMs >= LEGACY_KEY_MIN_GRACE_MS && !legacyPeersRemain)) {
                            runCatching { onLegacyGraceExpired?.invoke() }
                            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) }
                            runCatching { secretKeyStore.deleteKey("legacyPairing.$uid") }
                            writeKeyMetadata(CURRENT_KEY_GENERATION, 0L)
                            clearPreviousSigning = true
                        }
                    }

                    ensurePublicKeyPublished(
                        uid = uid,
                        agreementPublicKey = localAgreement.publicKey,
                        signingPublicKey = localSigning.publicKey,
                        backend = backend,
                        clearPreviousSigning = clearPreviousSigning,
                    )
                    if (backend is FirestoreRemotePkiStoreBackend) {
                        backend.purgeLegacyPrivateKeys(uid)
                        driveUid = uid
                        rememberPairingIdentity(uid)
                    }
                    return@runCatching
                }

                // 2. Fresh device install: generate fresh device-local v2 keys,
                // publish ONLY the public keys, and purge any legacy cloud private key backups.
                generateAndPublishNewKeys(uid = uid, backend = backend)
                writeKeyMetadata(CURRENT_KEY_GENERATION, 0L)
                if (backend is FirestoreRemotePkiStoreBackend) {
                    backend.purgeLegacyPrivateKeys(uid)
                    driveUid = uid
                    rememberPairingIdentity(uid)
                }
            }
        }
    }

    override suspend fun resetKeys(): Result<Unit> = withContext(ioDispatcher) {
        mutex.withLock {
            runCatching {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                runCatching { onBeforeKeysReset?.invoke() }
                runCatching { secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) }
                runCatching { secretKeyStore.deleteKey("legacyPairing.$uid") }
                val backend = activeBackend()
                generateAndPublishNewKeys(uid = uid, backend = backend)
                writeKeyMetadata(CURRENT_KEY_GENERATION, 0L)
                if (backend is FirestoreRemotePkiStoreBackend) {
                    backend.purgeLegacyPrivateKeys(uid)
                    rememberPairingIdentity(uid)
                }
            }
        }.onSuccess {
            runCatching { onKeysReset?.invoke() }
        }
    }

    /**
     * Returns `true` while this device is within the rolling v1 -> v2 migration grace window
     * (allowing decryption of in-flight messages encrypted to our pre-upgrade record before
     * `cryptoVersion = 2` was visible to senders).
     */
    fun isWithinRollingUpgradeGrace(): Boolean {
        val (_, rotatedAtMs) = readKeyMetadata()
        return rotatedAtMs > 0L && (clockMs() - rotatedAtMs) < LEGACY_KEY_MAX_GRACE_MS
    }

    /** Returns `[current, legacy?]` X25519 key pairs for seamless decryption during graceful key rotation. */
    suspend fun localDecryptionKeyPairs(): List<AgreementKeyPair> {
        val current = localAgreementKeyPair() ?: return emptyList()
        val (_, rotatedAtMs) = readKeyMetadata()
        if (rotatedAtMs > 0L && clockMs() - rotatedAtMs >= LEGACY_KEY_MAX_GRACE_MS) {
            return listOf(current)
        }
        val legacyPriv = runCatching {
            secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
            ?: return listOf(current)
        val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(legacyPriv)
        val uid = currentUidProvider() ?: return listOf(current)
        val owned = secretKeyStore.readKey("legacyPairing.$uid")?.contentEquals(legacyPub) == true
        if (!owned || legacyPub.contentEquals(current.publicKey)) return listOf(current)
        return listOf(current, AgreementKeyPair(legacyPriv, legacyPub))
    }

    private fun readKeyMetadata(): Pair<Int, Long> {
        val raw = runCatching { secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA) }.getOrNull()
            ?: return 1 to 0L
        val parts = raw.split(":")
        val gen = parts.getOrNull(0)?.removePrefix("v")?.toIntOrNull() ?: 1
        val rotatedAt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        return gen to rotatedAt
    }

    private fun writeKeyMetadata(generation: Int, rotatedAtEpochMs: Long) {
        secretKeyStore.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v$generation:$rotatedAtEpochMs")
    }

    private fun rememberPairingIdentity(uid: String) {
        val key = requireNotNull(secretKeyStore.readAgreementKeyPair()).publicKey
        secretKeyStore.storeKey("pairing.$uid", key)
    }

    // A previously provisioned account can pair nearby without a Firebase or Drive round trip.
    override suspend fun pairingPublicKey(): ByteArray? = withContext(ioDispatcher) {
        val uid = currentUidProvider() ?: return@withContext null
        if (activeBackend() is FirestoreRemotePkiStoreBackend) {
            val cached = secretKeyStore.readKey("pairing.$uid")
            val active = secretKeyStore.readAgreementKeyPair()?.publicKey
            if (cached != null && cached.contentEquals(active)) return@withContext cached
        }
        localAgreementKeyPair()?.publicKey?.copyOf()?.takeIf { currentUidProvider() == uid }
    }

    override suspend fun keyByteCount(): Int = withContext(ioDispatcher) {
        runCatching {
            secretKeyStore.keyByteCount(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY)
        }.getOrDefault(0)
    }

    /**
     * Permanently deletes local and cloud cryptographic keys for [uid] during account deletion.
     */
    suspend fun deleteKeysForAccount(uid: String) = withContext(ioDispatcher) {
        mutex.withLock {
            runCatching { activeBackend().deleteKeys(uid) }
            runCatching { localFallbackBackend.deleteKeys(uid) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.PUBLIC_ENCRYPTION_KEY) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.PRIVATE_SIGNING_KEY) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.PUBLIC_SIGNING_KEY) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) }
            runCatching { secretKeyStore.deleteKey(KeyStoreAliases.PKI_KEY_METADATA) }
            runCatching { secretKeyStore.deleteKey("pairing.$uid") }
            runCatching { secretKeyStore.deleteKey("legacyPairing.$uid") }
            if (driveUid == uid) {
                driveUid = null
            }
        }
    }

    /**
     * Returns the local X25519 key pair, auto-bootstrapping if missing (1:1 `CKContainer.localEncryptionKey()`).
     */
    suspend fun localAgreementKeyPair(): AgreementKeyPair? {
        if (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != currentUidProvider()) {
            ensureKeysBootstrapped().getOrThrow()
        }
        runCatching { secretKeyStore.readAgreementKeyPair() }.getOrNull()?.let { return it }
        ensureKeysBootstrapped()
        return runCatching { secretKeyStore.readAgreementKeyPair() }.getOrNull()
    }

    /**
     * Returns the local Ed25519 key pair, auto-bootstrapping if missing.
     */
    suspend fun localSigningKeyPair(): SigningKeyPair? {
        if (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != currentUidProvider()) {
            ensureKeysBootstrapped().getOrThrow()
        }
        runCatching { secretKeyStore.readSigningKeyPair() }.getOrNull()?.let { return it }
        ensureKeysBootstrapped()
        return runCatching { secretKeyStore.readSigningKeyPair() }.getOrNull()
    }

    /**
     * Fetches recipient public keys with strict anti-spoofing enforcement (`ownerUid == uid && creatorUid == uid`)
     * and latest-by-`updatedAtEpochMs` deduplication mirroring `CKContainer+Messages.swift:fetchRecipientKeys`.
     */
    suspend fun fetchRecipientPublicKeys(recipientUids: List<String>): List<RecipientPublicKey> =
        withContext(ioDispatcher) {
            if (recipientUids.isEmpty()) return@withContext emptyList()
            val expectedSet = recipientUids.toSet()
            val rawRecords = activeBackend().fetchPublicKeys(recipientUids)
            filterAndDeduplicateRecipientKeys(rawRecords, expectedSet)
        }

    /**
     * Publishes a recipient's public key in the offline/demo backend (used in local multi-user testing
     * and demo group messaging).
     */
    suspend fun registerRecipientPublicKeyForLocalMode(key: RecipientPublicKey) {
        val signingKey = key.signingPublicKey ?: PublicKeyCryptography.generateSigningKeyPair().publicKey
        localFallbackBackend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(key.uid),
                ownerUid = key.uid,
                creatorUid = key.uid,
                agreementPublicKey = key.agreementPublicKey.copyOf(),
                signingPublicKey = signingKey.copyOf(),
                videoEnvelopeVersion = key.videoEnvelopeVersion,
                updatedAtEpochMs = clockMs(),
            ),
        )
    }

    private suspend fun generateAndPublishNewKeys(
        uid: String,
        backend: RemotePkiStoreBackend,
    ) {
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        val now = clockMs()

        // Store private keys strictly in local hardware-backed keystore; publish ONLY public keys.
        secretKeyStore.storeAgreementKeyPair(agreement)
        secretKeyStore.storeSigningKeyPair(signing)
        backend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(uid),
                ownerUid = uid,
                creatorUid = uid,
                agreementPublicKey = agreement.publicKey,
                signingPublicKey = signing.publicKey,
                previousSigningPublicKey = null,
                videoEnvelopeVersion = Constants.VIDEO_ENVELOPE_VERSION,
                cryptoVersion = CURRENT_CRYPTO_VERSION,
                updatedAtEpochMs = now,
            ),
        )
        if (backend is FirestoreRemotePkiStoreBackend) {
            backend.purgeLegacyPrivateKeys(uid)
        }
    }

    private suspend fun ensurePublicKeyPublished(
        uid: String,
        agreementPublicKey: ByteArray,
        signingPublicKey: ByteArray,
        backend: RemotePkiStoreBackend,
        clearPreviousSigning: Boolean = false,
    ) {
        val existing = runCatching { backend.fetchPublicKey(uid) }.getOrNull()
        if (existing != null &&
            existing.ownerUid == uid &&
            existing.creatorUid == uid &&
            existing.agreementPublicKey.contentEquals(agreementPublicKey) &&
            existing.signingPublicKey.contentEquals(signingPublicKey)
        ) {
            val needsUpgrade = existing.videoEnvelopeVersion != VideoEnvelopeCodec.VERSION ||
                (existing.cryptoVersion ?: 1) != CURRENT_CRYPTO_VERSION ||
                (clearPreviousSigning && existing.previousSigningPublicKey != null)
            if (needsUpgrade) {
                backend.savePublicKey(
                    existing.copy(
                        videoEnvelopeVersion = VideoEnvelopeCodec.VERSION,
                        cryptoVersion = CURRENT_CRYPTO_VERSION,
                        previousSigningPublicKey = if (clearPreviousSigning) null else existing.previousSigningPublicKey,
                        updatedAtEpochMs = clockMs(),
                    ),
                )
            }
            return
        }

        backend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(uid),
                ownerUid = uid,
                creatorUid = uid,
                agreementPublicKey = agreementPublicKey.copyOf(),
                signingPublicKey = signingPublicKey.copyOf(),
                previousSigningPublicKey = null,
                videoEnvelopeVersion = VideoEnvelopeCodec.VERSION,
                cryptoVersion = CURRENT_CRYPTO_VERSION,
                updatedAtEpochMs = clockMs(),
            ),
        )
    }

    companion object {
        const val CURRENT_KEY_GENERATION: Int = 2
        const val CURRENT_CRYPTO_VERSION: Int = 2
        const val LEGACY_KEY_MIN_GRACE_MS: Long = 14L * 86_400_000L
        const val LEGACY_KEY_MAX_GRACE_MS: Long = 30L * 86_400_000L

        /**
         * Anti-spoofing filter + latest-by-modification deduplication mirroring
         * `CKContainer+Messages.swift:fetchRecipientKeys` + `latestPublicKeyRecordsByCreator`.
         */
        fun filterAndDeduplicateRecipientKeys(
            records: List<RemotePublicKeyRecord>,
            expectedUids: Set<String>,
        ): List<RecipientPublicKey> {
            val latestByCreator = LinkedHashMap<String, RemotePublicKeyRecord>()
            for (record in records) {
                val uid = record.creatorUid
                if (uid !in expectedUids) continue
                if (record.ownerUid != uid) continue
                if (!PublicKeyCryptography.isValidAgreementPublicKey(record.agreementPublicKey)) continue

                val existing = latestByCreator[uid]
                if (existing == null || record.updatedAtEpochMs >= existing.updatedAtEpochMs) {
                    latestByCreator[uid] = record
                }
            }
            return latestByCreator.values.map { rec ->
                RecipientPublicKey(
                    uid = rec.creatorUid,
                    agreementPublicKey = rec.agreementPublicKey.copyOf(),
                    signingPublicKey = rec.signingPublicKey.copyOf(),
                    previousSigningPublicKey = rec.previousSigningPublicKey?.copyOf(),
                    videoEnvelopeVersion = rec.videoEnvelopeVersion,
                    cryptoVersion = rec.cryptoVersion,
                )
            }
        }
    }
}


internal object PrivateKeyBackup {
    fun encode(record: RemotePrivateKeyRecord): ByteArray {
        require(record.agreementPrivateKey.size == 32 && record.signingPrivateKey.size == 32)
        return java.nio.ByteBuffer.allocate(72).putLong(record.updatedAtEpochMs)
            .put(record.agreementPrivateKey).put(record.signingPrivateKey).array()
    }

    fun decode(uid: String, bytes: ByteArray): RemotePrivateKeyRecord {
        require(bytes.size == 72) { "Incomplete private key backup. Key recovery stopped." }
        val data = java.nio.ByteBuffer.wrap(bytes)
        val timestamp = data.long
        return RemotePrivateKeyRecord(uid, ByteArray(32).also { data.get(it) },
            ByteArray(32).also { data.get(it) }, timestamp)
    }
}
