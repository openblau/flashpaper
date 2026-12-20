package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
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
import java.io.IOException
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
    suspend fun fetchPublicKey(
        uid: String,
        documentId: String = CloudSchema.publicKeyDocumentId(uid),
    ): RemotePublicKeyRecord?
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

    override suspend fun fetchPublicKey(uid: String, documentId: String): RemotePublicKeyRecord? =
        publicKeys[uid]?.firstOrNull { it.documentId == documentId }?.copyBytes()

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
 * - Public keys use the canonical `publicKeys/flashpaper-public-key-{uid}` record plus
 *   deterministic per-device records when another device already owns the canonical record.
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

    override suspend fun fetchPublicKey(uid: String, documentId: String): RemotePublicKeyRecord? {
        val doc = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
            .document(documentId)
            .get(Source.SERVER)
            .await()
        if (!doc.exists()) return null
        return parsePublicKeySnapshot(doc.id, doc.getString("ownerUid"), doc.getString(CloudSchema.CryptoKey.CREATOR.rawValue), doc)
    }

    override suspend fun fetchPublicKeys(uids: List<String>): List<RemotePublicKeyRecord> {
        val validUids = AccountIdentifier.validDistinct(uids)
        if (validUids.isEmpty()) return emptyList()
        val found = LinkedHashMap<String, RemotePublicKeyRecord>()
        val collection = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
        val legacyDocumentIds = validUids.flatMap {
            listOf(CloudSchema.publicKeyDocumentId(it), it)
        }.distinct()
        for (chunk in legacyDocumentIds.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            val snap = collection.whereIn(FieldPath.documentId(), chunk).get(Source.SERVER).await()
            for (doc in snap.documents) {
                parsePublicKeySnapshot(
                    documentId = doc.id,
                    ownerUid = doc.getString("ownerUid"),
                    creatorUid = doc.getString(CloudSchema.CryptoKey.CREATOR.rawValue),
                    doc = doc,
                )?.let { found[doc.id] = it }
            }
        }
        for (chunk in validUids.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            val snap = collection
                .whereIn(CloudSchema.CryptoKey.CREATOR.rawValue, chunk)
                .get(Source.SERVER)
                .await()
            for (doc in snap.documents) {
                parsePublicKeySnapshot(
                    documentId = doc.id,
                    ownerUid = doc.getString("ownerUid"),
                    creatorUid = doc.getString(CloudSchema.CryptoKey.CREATOR.rawValue),
                    doc = doc,
                )?.let { found[doc.id] = it }
            }
        }
        return found.values.toList()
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
        access.files.remove(uid, "keys-v1")
        val publicKeys = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
        val remoteRecords = publicKeys
            .whereEqualTo(CloudSchema.CryptoKey.CREATOR.rawValue, uid)
            .get(Source.SERVER)
            .await()
        val references = remoteRecords.documents.map { it.reference }.toMutableSet()
        references += publicKeys.document(CloudSchema.publicKeyDocumentId(uid))
        references += publicKeys.document(uid)
        for (reference in references) reference.delete().await()
        db.collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
            .document(uid)
            .delete()
            .await()
        val legacyPrivate = db.collection(CloudSchema.COLLECTION_USERS)
            .document(uid)
            .collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
            .get(Source.SERVER)
            .await()
        for (doc in legacyPrivate.documents) doc.reference.delete().await()
        val remaining = publicKeys
            .whereEqualTo(CloudSchema.CryptoKey.CREATOR.rawValue, uid)
            .get(Source.SERVER)
            .await()
        check(remaining.isEmpty) { "Some public identity records could not be deleted." }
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
            runCatching { ensureKeysBootstrappedLocked() }
        }
    }

    private suspend fun ensureKeysBootstrappedLocked() {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                val backend = activeBackend()

                // 1. Private keys stay strictly in the local hardware-backed SecretKeyStore.
                // Key-store read failures propagate: a temporary read error must never regenerate keys.
                var localAgreement = secretKeyStore.readAgreementKeyPair()
                var localSigning = secretKeyStore.readSigningKeyPair()
                val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
                val legacyLocalIdentity = activeUid == null && localAgreement != null && localSigning != null
                val matchesAccount = activeUid == uid || driveUid == uid || legacyLocalIdentity ||
                    secretKeyStore.readKey("pairing.$uid")?.contentEquals(localAgreement?.publicKey) == true ||
                    localAgreement?.let { local ->
                        val documentIds = listOf(
                            CloudSchema.publicKeyDocumentId(uid),
                            CloudSchema.publicKeyDocumentId(uid, local.publicKey),
                        )
                        documentIds.any { documentId ->
                            runCatching { backend.fetchPublicKey(uid, documentId) }.getOrNull()?.let { remote ->
                                remote.ownerUid == uid && remote.creatorUid == uid &&
                                    remote.agreementPublicKey.contentEquals(local.publicKey)
                            } == true
                        }
                    } == true

                if (!matchesAccount || localAgreement == null || localSigning == null) {
                    val restored = activateScopedIdentity(uid)
                    localAgreement = restored?.first
                    localSigning = restored?.second
                    if (restored == null) {
                        localAgreement = null
                        localSigning = null
                        // An incomplete identity in this account's (or an unscoped legacy) slot is
                        // regenerated in place so its grace keys survive; only another account's
                        // active identity is cleared.
                        if (!matchesAccount && activeUid != null) clearActiveIdentitySecrets()
                    }
                }

                if (localAgreement != null && localSigning != null) {
                    val (generation, rotatedAtMs) = readKeyMetadata()
                    // Graceful one-time auto-rotation off pre-hardening keys that may have been backed up in Firestore/Drive.
                    if (generation < CURRENT_KEY_GENERATION) {
                        val now = clockMs()
                        val newAgreement = PublicKeyCryptography.generateAgreementKeyPair()
                        val newSigning = PublicKeyCryptography.generateSigningKeyPair()
                        // Publish the new public key (advertising previousSigning grace) BEFORE switching local keys
                        // so an offline launch keeps operating seamlessly on existing keys until reachable.
                        try {
                            backend.savePublicKey(
                                RemotePublicKeyRecord(
                                    documentId = publicationDocumentId(
                                        uid = uid,
                                        agreementPublicKey = newAgreement.publicKey,
                                        backend = backend,
                                        replacingAgreementPublicKey = localAgreement.publicKey,
                                    ),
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
                        } catch (error: Throwable) {
                            if (isOfflineIdentityFailure(error)) {
                                rememberIdentity(uid, localAgreement, localSigning)
                                return
                            }
                            throw error
                        }
                        // A partial local switch (new agreement key, old signing key, v1 metadata) would make
                        // the next launch rotate again and overwrite the grace slot with the intermediate key,
                        // losing the original private key. Roll every slot back together on failure.
                        withLocalKeyRollback(
                            ACTIVE_KEY_ALIASES + listOf(
                                KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY,
                                "legacyPairing.$uid",
                                KeyStoreAliases.PKI_KEY_METADATA,
                            ),
                        ) {
                            secretKeyStore.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, localAgreement.privateKey)
                            secretKeyStore.storeKey("legacyPairing.$uid", localAgreement.publicKey)
                            secretKeyStore.storeAgreementKeyPair(newAgreement)
                            secretKeyStore.storeSigningKeyPair(newSigning)
                            writeKeyMetadata(CURRENT_KEY_GENERATION, now)
                        }
                        rememberIdentity(uid, newAgreement, newSigning)
                        if (backend is FirestoreRemotePkiStoreBackend) {
                            backend.purgeLegacyPrivateKeys(uid)
                            driveUid = uid
                        }
                        runCatching { onGraceRotationCompleted?.invoke() }
                        return
                    }

                    // Already on hardened v2 keys: retire expired grace keys only after publication succeeds.
                    var clearPreviousSigning = false
                    val hasLegacyKey = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) != null
                    if (hasLegacyKey) {
                        val ageMs = if (rotatedAtMs > 0L) clockMs() - rotatedAtMs else LEGACY_KEY_MAX_GRACE_MS
                        val legacyPeersRemain = hasLegacyPeerRoutes?.invoke() == true
                        clearPreviousSigning = ageMs >= LEGACY_KEY_MAX_GRACE_MS ||
                            (ageMs >= LEGACY_KEY_MIN_GRACE_MS && !legacyPeersRemain)
                    }

                    try {
                        ensurePublicKeyPublished(
                            uid = uid,
                            agreementPublicKey = localAgreement.publicKey,
                            signingPublicKey = localSigning.publicKey,
                            backend = backend,
                            clearPreviousSigning = clearPreviousSigning,
                        )
                    } catch (error: Throwable) {
                        if (isOfflineIdentityFailure(error)) {
                            rememberIdentity(uid, localAgreement, localSigning)
                            return
                        }
                        throw error
                    }
                    if (clearPreviousSigning) {
                        onLegacyGraceExpired?.invoke()
                        secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
                        secretKeyStore.deleteKey("legacyPairing.$uid")
                        writeKeyMetadata(CURRENT_KEY_GENERATION, 0L)
                    }
                    rememberIdentity(uid, localAgreement, localSigning)
                    if (backend is FirestoreRemotePkiStoreBackend) {
                        backend.purgeLegacyPrivateKeys(uid)
                        driveUid = uid
                    }
                    return
                }

                // 2. Fresh device install: generate fresh device-local v2 keys,
                // publish ONLY the public keys, and purge any legacy cloud private key backups.
                // A surviving grace key keeps its original rotation time so every reader agrees on
                // when it expires; without one the metadata records no rotation.
                val (_, graceRotatedAtMs) = readKeyMetadata()
                val keepsGraceKey = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) != null
                generateAndPublishNewKeys(uid = uid, backend = backend)
                writeKeyMetadata(CURRENT_KEY_GENERATION, if (keepsGraceKey) graceRotatedAtMs else 0L)
                rememberIdentity(uid)
                if (backend is FirestoreRemotePkiStoreBackend) {
                    backend.purgeLegacyPrivateKeys(uid)
                    driveUid = uid
                }
    }

    override suspend fun resetKeys(): Result<Unit> = withContext(ioDispatcher) {
        mutex.withLock {
            runCatching {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                runCatching { onBeforeKeysReset?.invoke() }
                val backend = activeBackend()
                // The grace key and its pairing marker are retired only after the new keys are published,
                // so a recoverable publish failure leaves the previous identity fully intact.
                generateAndPublishNewKeys(uid = uid, backend = backend)
                runCatching { secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) }
                runCatching { secretKeyStore.deleteKey("legacyPairing.$uid") }
                writeKeyMetadata(CURRENT_KEY_GENERATION, 0L)
                rememberIdentity(uid)
                if (backend is FirestoreRemotePkiStoreBackend) {
                    backend.purgeLegacyPrivateKeys(uid)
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
    suspend fun localDecryptionKeyPairs(): List<AgreementKeyPair> = withContext(ioDispatcher) {
        mutex.withLock {
            val current = localAgreementKeyPairLocked() ?: return@withLock emptyList()
            val (_, rotatedAtMs) = readKeyMetadata()
            if (rotatedAtMs > 0L && clockMs() - rotatedAtMs >= LEGACY_KEY_MAX_GRACE_MS) {
                return@withLock listOf(current)
            }
            val legacyPriv = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
                ?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
                ?: return@withLock listOf(current)
            val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(legacyPriv)
            // Only a grace key this account rotated away from may decrypt its traffic.
            val uid = currentUidProvider() ?: return@withLock listOf(current)
            val owned = secretKeyStore.readKey("legacyPairing.$uid")?.contentEquals(legacyPub) == true
            if (!owned || legacyPub.contentEquals(current.publicKey)) return@withLock listOf(current)
            listOf(current, AgreementKeyPair(legacyPriv, legacyPub))
        }
    }

    /** Runs [block]; if it throws, restores every alias in [aliases] to its value before the call. */
    private inline fun <T> withLocalKeyRollback(aliases: List<String>, block: () -> T): T {
        val previous = aliases.associateWith { secretKeyStore.readKey(it) }
        try {
            return block()
        } catch (error: Throwable) {
            for ((alias, bytes) in previous) {
                runCatching {
                    if (bytes == null) secretKeyStore.deleteKey(alias) else secretKeyStore.storeKey(alias, bytes)
                }.onFailure { error.addSuppressed(it) }
            }
            throw error
        }
    }

    private fun readKeyMetadata(): Pair<Int, Long> {
        val raw = secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA)
            ?: return 1 to 0L
        val parts = raw.split(":")
        val gen = parts.getOrNull(0)?.removePrefix("v")?.toIntOrNull() ?: 1
        val rotatedAt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        return gen to rotatedAt
    }

    private fun writeKeyMetadata(generation: Int, rotatedAtEpochMs: Long) {
        secretKeyStore.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v$generation:$rotatedAtEpochMs")
    }

    private fun rememberIdentity(
        uid: String,
        agreement: AgreementKeyPair = requireNotNull(secretKeyStore.readAgreementKeyPair()),
        signing: SigningKeyPair = requireNotNull(secretKeyStore.readSigningKeyPair()),
    ) {
        secretKeyStore.storeKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY), agreement.privateKey)
        secretKeyStore.storeKey(scopedAlias(uid, KeyStoreAliases.PUBLIC_ENCRYPTION_KEY), agreement.publicKey)
        secretKeyStore.storeKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY), signing.privateKey)
        secretKeyStore.storeKey(scopedAlias(uid, KeyStoreAliases.PUBLIC_SIGNING_KEY), signing.publicKey)
        secretKeyStore.storeKey("pairing.$uid", agreement.publicKey)

        val metadata = secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA)
        val scopedMetadata = scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA)
        if (metadata == null) secretKeyStore.deleteKey(scopedMetadata) else secretKeyStore.storeString(scopedMetadata, metadata)

        val legacy = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        val scopedLegacy = scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        if (legacy == null) secretKeyStore.deleteKey(scopedLegacy) else secretKeyStore.storeKey(scopedLegacy, legacy)
        secretKeyStore.storeString(ACTIVE_IDENTITY_ALIAS, uid)
    }

    private fun activateScopedIdentity(uid: String): Pair<AgreementKeyPair, SigningKeyPair>? {
        val agreementPrivate = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY))
            ?: return null
        val signingPrivate = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY))
            ?: return null
        val agreementPublic = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PUBLIC_ENCRYPTION_KEY))
            ?: PublicKeyCryptography.deriveAgreementPublicKey(agreementPrivate)
        val signingPublic = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PUBLIC_SIGNING_KEY))
            ?: PublicKeyCryptography.deriveSigningPublicKey(signingPrivate)
        val agreement = runCatching { AgreementKeyPair(agreementPrivate, agreementPublic) }.getOrNull() ?: return null
        val signing = runCatching { SigningKeyPair(signingPrivate, signingPublic) }.getOrNull() ?: return null

        secretKeyStore.storeAgreementKeyPair(agreement)
        secretKeyStore.storeSigningKeyPair(signing)
        val metadata = secretKeyStore.readString(scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA))
        if (metadata == null) {
            secretKeyStore.deleteKey(KeyStoreAliases.PKI_KEY_METADATA)
        } else {
            secretKeyStore.storeString(KeyStoreAliases.PKI_KEY_METADATA, metadata)
        }
        val legacy = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        if (legacy == null) {
            secretKeyStore.deleteKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        } else {
            secretKeyStore.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy)
        }
        return agreement to signing
    }

    private fun clearActiveIdentitySecrets() {
        for (alias in listOf(
            KeyStoreAliases.PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PUBLIC_ENCRYPTION_KEY,
            KeyStoreAliases.PRIVATE_SIGNING_KEY,
            KeyStoreAliases.PUBLIC_SIGNING_KEY,
            KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PKI_KEY_METADATA,
            ACTIVE_IDENTITY_ALIAS,
        )) {
            runCatching { secretKeyStore.deleteKey(alias) }
        }
    }

    private fun scopedAlias(uid: String, alias: String): String = "identity.$uid.$alias"

    // A previously provisioned account can pair nearby without a Firebase or Drive round trip.
    override suspend fun pairingPublicKey(): ByteArray? = withContext(ioDispatcher) {
        mutex.withLock {
            val uid = currentUidProvider() ?: return@withLock null
            if (activeBackend() is FirestoreRemotePkiStoreBackend) {
                val cached = secretKeyStore.readKey("pairing.$uid")
                val active = secretKeyStore.readAgreementKeyPair()?.publicKey
                if (cached != null && cached.contentEquals(active)) return@withLock cached
            }
            localAgreementKeyPairLocked()?.publicKey?.copyOf()?.takeIf { currentUidProvider() == uid }
        }
    }

    override suspend fun keyByteCount(): Int = withContext(ioDispatcher) {
        mutex.withLock {
            secretKeyStore.keyByteCount(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY)
        }
    }

    /**
     * Permanently deletes local and cloud cryptographic keys for [uid] during account deletion.
     */
    suspend fun deleteKeysForAccount(uid: String) = withContext(ioDispatcher) {
        mutex.withLock {
            activeBackend().deleteKeys(uid)
            localFallbackBackend.deleteKeys(uid)
            val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
            val ownsActiveIdentity = activeUid == null || activeUid == uid
            val identityAliases = listOf(
                KeyStoreAliases.PRIVATE_ENCRYPTION_KEY,
                KeyStoreAliases.PUBLIC_ENCRYPTION_KEY,
                KeyStoreAliases.PRIVATE_SIGNING_KEY,
                KeyStoreAliases.PUBLIC_SIGNING_KEY,
                KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY,
                KeyStoreAliases.PKI_KEY_METADATA,
            )
            val aliases = buildList {
                if (ownsActiveIdentity) addAll(identityAliases)
                identityAliases.forEach { add(scopedAlias(uid, it)) }
                add("pairing.$uid")
                add("legacyPairing.$uid")
            }
            for (alias in aliases) secretKeyStore.deleteKey(alias)
            if (ownsActiveIdentity) secretKeyStore.deleteKey(ACTIVE_IDENTITY_ALIAS)
            for (alias in aliases) {
                check(secretKeyStore.readKey(alias) == null) { "A local identity key could not be deleted." }
            }
            if (ownsActiveIdentity) {
                check(secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) == null) {
                    "A local identity key could not be deleted."
                }
            }
            if (driveUid == uid) {
                driveUid = null
            }
        }
    }

    /**
     * Returns the local X25519 key pair, auto-bootstrapping if missing (1:1 `CKContainer.localEncryptionKey()`).
     */
    suspend fun localAgreementKeyPair(): AgreementKeyPair? = withContext(ioDispatcher) {
        mutex.withLock { localAgreementKeyPairLocked() }
    }

    private suspend fun localAgreementKeyPairLocked(): AgreementKeyPair? {
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        if (activeUid != currentUidProvider() ||
            (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != currentUidProvider())
        ) {
            ensureKeysBootstrappedLocked()
        }
        secretKeyStore.readAgreementKeyPair()?.let { return it }
        ensureKeysBootstrappedLocked()
        return secretKeyStore.readAgreementKeyPair()
    }

    /**
     * Returns the local Ed25519 key pair, auto-bootstrapping if missing.
     */
    suspend fun localSigningKeyPair(): SigningKeyPair? = withContext(ioDispatcher) {
        mutex.withLock { localSigningKeyPairLocked() }
    }

    private suspend fun localSigningKeyPairLocked(): SigningKeyPair? {
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        if (activeUid != currentUidProvider() ||
            (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != currentUidProvider())
        ) {
            ensureKeysBootstrappedLocked()
        }
        secretKeyStore.readSigningKeyPair()?.let { return it }
        ensureKeysBootstrappedLocked()
        return secretKeyStore.readSigningKeyPair()
    }

    /**
     * Fetches recipient public keys with strict anti-spoofing enforcement (`ownerUid == uid && creatorUid == uid`).
     * The newest canonical/legacy record and each validated per-device record remain available.
     */
    suspend fun fetchRecipientPublicKeys(recipientUids: List<String>): List<RecipientPublicKey> =
        withContext(ioDispatcher) {
            val validUids = AccountIdentifier.validDistinct(recipientUids)
            if (validUids.isEmpty()) return@withContext emptyList()
            val expectedSet = validUids.toSet()
            val rawRecords = activeBackend().fetchPublicKeys(validUids)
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
        val previousAgreement = secretKeyStore.readAgreementKeyPair()
        val previousSigning = secretKeyStore.readSigningKeyPair()
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        val documentId = publicationDocumentId(
            uid = uid,
            agreementPublicKey = agreement.publicKey,
            backend = backend,
            replacingAgreementPublicKey = previousAgreement?.publicKey,
        )
        val now = clockMs()

        val previousMetadata = secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA)
        val previousLegacy = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        val previousActiveUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        try {
            // Store private keys strictly in local hardware-backed keystore; publish ONLY public keys.
            secretKeyStore.storeAgreementKeyPair(agreement)
            secretKeyStore.storeSigningKeyPair(signing)
            backend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = documentId,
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
        } catch (error: Throwable) {
            fun restore(alias: String, bytes: ByteArray?) {
                runCatching {
                    if (bytes == null) secretKeyStore.deleteKey(alias) else secretKeyStore.storeKey(alias, bytes)
                }.onFailure { error.addSuppressed(it) }
            }
            restore(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY, previousAgreement?.privateKey)
            restore(KeyStoreAliases.PUBLIC_ENCRYPTION_KEY, previousAgreement?.publicKey)
            restore(KeyStoreAliases.PRIVATE_SIGNING_KEY, previousSigning?.privateKey)
            restore(KeyStoreAliases.PUBLIC_SIGNING_KEY, previousSigning?.publicKey)
            restore(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, previousLegacy)
            runCatching {
                if (previousMetadata == null) {
                    secretKeyStore.deleteKey(KeyStoreAliases.PKI_KEY_METADATA)
                } else {
                    secretKeyStore.storeString(KeyStoreAliases.PKI_KEY_METADATA, previousMetadata)
                }
            }.onFailure { error.addSuppressed(it) }
            runCatching {
                if (previousActiveUid == null) {
                    secretKeyStore.deleteKey(ACTIVE_IDENTITY_ALIAS)
                } else {
                    secretKeyStore.storeString(ACTIVE_IDENTITY_ALIAS, previousActiveUid)
                }
            }.onFailure { error.addSuppressed(it) }
            throw error
        }
        if (backend is FirestoreRemotePkiStoreBackend) {
            backend.purgeLegacyPrivateKeys(uid)
        }
    }

    private suspend fun publicationDocumentId(
        uid: String,
        agreementPublicKey: ByteArray,
        backend: RemotePkiStoreBackend,
        replacingAgreementPublicKey: ByteArray? = null,
    ): String {
        val canonical = backend.fetchPublicKey(uid)
        if (canonical == null || canonical.agreementPublicKey.contentEquals(agreementPublicKey) ||
            replacingAgreementPublicKey != null &&
            canonical.agreementPublicKey.contentEquals(replacingAgreementPublicKey)
        ) {
            return canonical?.documentId ?: CloudSchema.publicKeyDocumentId(uid)
        }
        return CloudSchema.publicKeyDocumentId(uid, agreementPublicKey)
    }

    private suspend fun ensurePublicKeyPublished(
        uid: String,
        agreementPublicKey: ByteArray,
        signingPublicKey: ByteArray,
        backend: RemotePkiStoreBackend,
        clearPreviousSigning: Boolean = false,
    ) {
        val documentId = publicationDocumentId(uid, agreementPublicKey, backend)
        val existing = backend.fetchPublicKey(uid, documentId)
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
                documentId = documentId,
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
        private const val ACTIVE_IDENTITY_ALIAS: String = "identity.active"
        private val ACTIVE_KEY_ALIASES: List<String> = listOf(
            KeyStoreAliases.PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PUBLIC_ENCRYPTION_KEY,
            KeyStoreAliases.PRIVATE_SIGNING_KEY,
            KeyStoreAliases.PUBLIC_SIGNING_KEY,
        )
        const val CURRENT_KEY_GENERATION: Int = 2
        const val CURRENT_CRYPTO_VERSION: Int = 2
        const val LEGACY_KEY_MIN_GRACE_MS: Long = 14L * 86_400_000L
        const val LEGACY_KEY_MAX_GRACE_MS: Long = 30L * 86_400_000L

        internal fun isOfflineIdentityFailure(error: Throwable): Boolean {
            var current: Throwable? = error
            while (current != null) {
                if (current is IOException || current is CloudSyncError.NetworkError) return true
                if (current is FirebaseFirestoreException &&
                    current.code == FirebaseFirestoreException.Code.UNAVAILABLE
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }

        /**
         * Anti-spoofing filter with latest canonical/legacy selection and per-device preservation.
         */
        fun filterAndDeduplicateRecipientKeys(
            records: List<RemotePublicKeyRecord>,
            expectedUids: Set<String>,
        ): List<RecipientPublicKey> {
            val latestLegacyByCreator = LinkedHashMap<String, RemotePublicKeyRecord>()
            val latestDeviceRecords = LinkedHashMap<String, RemotePublicKeyRecord>()
            for (record in records) {
                val uid = record.creatorUid
                if (uid !in expectedUids || !AccountIdentifier.isValid(uid)) continue
                if (record.ownerUid != uid) continue
                if (!PublicKeyCryptography.isValidAgreementPublicKey(record.agreementPublicKey) ||
                    !PublicKeyCryptography.isValidSigningPublicKey(record.signingPublicKey)
                ) continue

                val deviceDocumentId = CloudSchema.publicKeyDocumentId(uid, record.agreementPublicKey)
                if (record.documentId == deviceDocumentId) {
                    val existing = latestDeviceRecords[record.documentId]
                    if (existing == null || record.updatedAtEpochMs >= existing.updatedAtEpochMs) {
                        latestDeviceRecords[record.documentId] = record
                    }
                } else {
                    val existing = latestLegacyByCreator[uid]
                    if (existing == null || record.updatedAtEpochMs >= existing.updatedAtEpochMs) {
                        latestLegacyByCreator[uid] = record
                    }
                }
            }
            val selected = mutableListOf<RemotePublicKeyRecord>()
            for (record in latestLegacyByCreator.values + latestDeviceRecords.values) {
                if (selected.none {
                    it.creatorUid == record.creatorUid &&
                        it.agreementPublicKey.contentEquals(record.agreementPublicKey)
                }) {
                    selected += record
                }
            }
            return selected.map { rec ->
                RecipientPublicKey(
                    uid = rec.creatorUid,
                    agreementPublicKey = rec.agreementPublicKey.copyOf(),
                    signingPublicKey = rec.signingPublicKey.copyOf(),
                    previousSigningPublicKey = rec.previousSigningPublicKey
                        ?.takeIf(PublicKeyCryptography::isValidSigningPublicKey)?.copyOf(),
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
