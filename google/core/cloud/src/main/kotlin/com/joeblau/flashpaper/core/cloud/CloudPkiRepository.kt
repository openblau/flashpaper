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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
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
    suspend fun deletePublicKey(uid: String, documentId: String) {}
    suspend fun deleteOtherPublicKeys(uid: String, keepDocumentId: String) {}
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

    override suspend fun deletePublicKey(uid: String, documentId: String) {
        val list = publicKeys[uid] ?: return
        synchronized(list) {
            list.removeAll { it.documentId == documentId }
        }
    }

    override suspend fun deleteOtherPublicKeys(uid: String, keepDocumentId: String) {
        val list = publicKeys[uid] ?: return
        synchronized(list) {
            list.removeAll { it.documentId != keepDocumentId }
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
 * - Private keys remain strictly device-local.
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
        return parsePublicKeySnapshotSafely(doc)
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
                parsePublicKeySnapshotSafely(doc)?.let { found[doc.id] = it }
            }
        }
        for (chunk in validUids.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            val snap = collection
                .whereIn(CloudSchema.CryptoKey.CREATOR.rawValue, chunk)
                .get(Source.SERVER)
                .await()
            for (doc in snap.documents) {
                parsePublicKeySnapshotSafely(doc)?.let { found[doc.id] = it }
            }
        }
        return found.values.toList()
    }

    override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
        require(record.ownerUid == record.creatorUid && CloudSchema.isOwnedPublicKeyDoc(record.documentId, record.ownerUid)) {
            "Public key document ${record.documentId} must be bound to owner/creator ${record.ownerUid}."
        }
        val payload = hashMapOf<String, Any?>(
            "ownerUid" to record.ownerUid,
            CloudSchema.CryptoKey.CREATOR.rawValue to record.creatorUid,
            CloudSchema.CryptoKey.ENCRYPTION.rawValue to Blob.fromBytes(record.agreementPublicKey),
            CloudSchema.CryptoKey.SIGNING.rawValue to Blob.fromBytes(record.signingPublicKey),
            CloudSchema.CryptoKey.PREVIOUS_SIGNING.rawValue to (
                record.previousSigningPublicKey?.let(Blob::fromBytes) ?: FieldValue.delete()
                ),
            CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue to (
                record.videoEnvelopeVersion ?: Constants.VIDEO_ENVELOPE_VERSION
                ),
            CloudSchema.CryptoKey.CRYPTO_VERSION.rawValue to (record.cryptoVersion ?: CloudPkiRepository.CURRENT_CRYPTO_VERSION),
            "updatedAtEpochMs" to record.updatedAtEpochMs,
        )
        db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
            .document(record.documentId)
            .set(payload, SetOptions.merge())
            .await()
    }

    override suspend fun deletePublicKey(uid: String, documentId: String) {
        if (!CloudSchema.isOwnedPublicKeyDoc(documentId, uid)) return
        db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
            .document(documentId)
            .delete()
            .await()
    }

    override suspend fun deleteOtherPublicKeys(uid: String, keepDocumentId: String) {
        val publicKeys = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
        val remoteRecords = publicKeys
            .whereEqualTo(CloudSchema.CryptoKey.CREATOR.rawValue, uid)
            .get(Source.SERVER)
            .await()
        val references = remoteRecords.documents
            .filter { it.id != keepDocumentId && CloudSchema.isOwnedPublicKeyDoc(it.id, uid) }
            .map { it.reference }
            .toMutableSet()
        val canonicalId = CloudSchema.publicKeyDocumentId(uid)
        if (canonicalId != keepDocumentId) references += publicKeys.document(canonicalId)
        if (uid != keepDocumentId) references += publicKeys.document(uid)
        for (reference in references) {
            reference.delete().await()
        }
    }

    override suspend fun deleteKeys(uid: String) {
        access.files.remove(uid, "keys-v1")
        val publicKeys = db.collection(CloudSchema.COLLECTION_PUBLIC_KEYS)
        val remoteRecords = publicKeys
            .whereEqualTo(CloudSchema.CryptoKey.CREATOR.rawValue, uid)
            .get(Source.SERVER)
            .await()
        // Only delete documents bound to uid so a forged foreign doc can never wedge account deletion.
        val references = remoteRecords.documents
            .filter { CloudSchema.isOwnedPublicKeyDoc(it.id, uid) }
            .map { it.reference }
            .toMutableSet()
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
            .documents
            .filter { CloudSchema.isOwnedPublicKeyDoc(it.id, uid) }
        check(remaining.isEmpty()) { "Some public identity records could not be deleted." }
    }

    private fun parsePublicKeySnapshotSafely(
        doc: com.google.firebase.firestore.DocumentSnapshot,
    ): RemotePublicKeyRecord? = try {
        parsePublicKeyData(doc.id, doc.data.orEmpty())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val FIRESTORE_WHERE_IN_LIMIT = 30

        private fun decodeKeyBytes(vararg candidates: Any?): ByteArray? {
            for (value in candidates) {
                when (value) {
                    is Blob -> return value.toBytes()
                    is ByteArray -> return value.copyOf()
                    is String -> {
                        val trimmed = value.trim()
                        if (trimmed.isNotEmpty()) {
                            runCatching { Base64.getDecoder().decode(trimmed) }
                                .getOrNull()
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { return it }
                        }
                    }
                }
            }
            return null
        }

        /**
         * Defensively parses a Firestore `publicKeys/{docId}` field map without throwing on
         * unexpected or legacy field types so a single malformed document can never abort key
         * resolution for other participants in a batch.
         */
        internal fun parsePublicKeyData(
            documentId: String,
            data: Map<String, Any?>,
        ): RemotePublicKeyRecord? {
            val ownerUid = data["ownerUid"] as? String
            val creatorUid = (data[CloudSchema.CryptoKey.CREATOR.rawValue] as? String)
                ?: (data["creatorUid"] as? String)
            val enc = decodeKeyBytes(
                data[CloudSchema.CryptoKey.ENCRYPTION.rawValue],
                data["encryptionKey"],
                data["encryptionKeyBase64"],
            ) ?: return null
            val sig = decodeKeyBytes(
                data[CloudSchema.CryptoKey.SIGNING.rawValue],
                data["signingKey"],
                data["signingKeyBase64"],
            ) ?: return null
            val prevSig = decodeKeyBytes(data[CloudSchema.CryptoKey.PREVIOUS_SIGNING.rawValue])
            val videoEnvelopeVersion = (data[CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue] as? Number)?.toInt()
            val updatedAtEpochMs = (data["updatedAtEpochMs"] as? Number)?.toLong() ?: 0L
            val cryptoVersion = (data[CloudSchema.CryptoKey.CRYPTO_VERSION.rawValue] as? Number)?.toInt()
            return parsePublicKeyFields(
                documentId = documentId,
                ownerUid = ownerUid,
                creatorUid = creatorUid,
                agreementPublicKey = enc,
                signingPublicKey = sig,
                videoEnvelopeVersion = videoEnvelopeVersion,
                updatedAtEpochMs = updatedAtEpochMs,
                previousSigningPublicKey = prevSig,
                cryptoVersion = cryptoVersion,
            )
        }

        /**
         * Validates strict document ownership binding (`ownerUid == creatorUid` and
         * `CloudSchema.isOwnedPublicKeyDoc(documentId, creatorUid)`), rejecting records with
         * missing or mismatched `ownerUid`.
         */
        internal fun parsePublicKeyFields(
            documentId: String,
            ownerUid: String?,
            creatorUid: String?,
            agreementPublicKey: ByteArray,
            signingPublicKey: ByteArray,
            videoEnvelopeVersion: Int?,
            updatedAtEpochMs: Long,
            previousSigningPublicKey: ByteArray? = null,
            cryptoVersion: Int? = null,
        ): RemotePublicKeyRecord? {
            val owner = ownerUid?.takeIf { it.isNotBlank() } ?: return null
            val creator = creatorUid?.takeIf { it.isNotBlank() } ?: return null
            if (owner != creator) return null
            if (!CloudSchema.isOwnedPublicKeyDoc(documentId, creator)) return null
            val validPrevSig = previousSigningPublicKey
                ?.takeIf { PublicKeyCryptography.isValidSigningPublicKey(it) }
            return RemotePublicKeyRecord(
                documentId = documentId,
                ownerUid = owner,
                creatorUid = creator,
                agreementPublicKey = agreementPublicKey,
                signingPublicKey = signingPublicKey,
                videoEnvelopeVersion = videoEnvelopeVersion,
                updatedAtEpochMs = updatedAtEpochMs,
                previousSigningPublicKey = validPrevSig,
                cryptoVersion = cryptoVersion,
            )
        }
    }
}

/**
 * 1:1 port of `apple/Flashpaper/Types/World/CloudKit/CKContainer+PKI.swift` implementing [PkiRepository].
 *
 * - Stores X25519 agreement + Ed25519 signing keypairs in hardware-backed [SecretKeyStore].
 * - Enforces strict per-account tenancy and atomic active-slot transitions via [SecretKeyStore.commitMutations].
 * - Durably stages v1->v2 rotations in a pre-publish journal so crashes or keystore failures never
 *   orphan canonical Firestore keys or lose the original grace decryption key.
 * - Enforces anti-spoofing ownership and document-ID binding on all fetched recipient public keys.
 * - Supports single-flight destructive [resetKeys] so concurrent/re-entry resets join the active reset.
 */
class CloudPkiRepository(
    private val secretKeyStore: SecretKeyStore,
    private val currentUidProvider: () -> String?,
    private val isDemoSessionProvider: () -> Boolean = { false },
    private val context: Context? = null,
    private val remoteBackendOverride: RemotePkiStoreBackend? = null,
    private val localFallbackBackend: InMemoryRemotePkiStoreBackend = InMemoryRemotePkiStoreBackend(),
    private val onAfterKeysReset: (suspend (uid: String, oldIdentities: List<AgreementKeyPair>) -> Unit)? = null,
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
        onAfterKeysReset: (suspend (uid: String, oldIdentities: List<AgreementKeyPair>) -> Unit)? = null,
        onKeysReset: (suspend () -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        secretKeyStore = secretKeyStore,
        currentUidProvider = { authRepository.currentUidOrNull() },
        isDemoSessionProvider = { authRepository.isDemoSession() },
        context = context.applicationContext,
        onAfterKeysReset = onAfterKeysReset,
        onKeysReset = onKeysReset,
        ioDispatcher = ioDispatcher,
    )

    private val mutex = Mutex()
    private val resetScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val resetLock = Any()
    private var inFlightReset: Pair<String, Deferred<Result<Unit>>>? = null

    private val _isResettingKeys = MutableStateFlow(false)
    override val isResettingKeys: StateFlow<Boolean> = _isResettingKeys.asStateFlow()

    private val firestoreBackend: FirestoreRemotePkiStoreBackend by lazy { FirestoreRemotePkiStoreBackend(DriveAccess(requireNotNull(context))) }

    @Volatile private var driveUid: String? = null

    /** Clears in-memory per-account bootstrap cache on sign-out or identity transitions. */
    fun onIdentityChanged() {
        driveUid = null
    }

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
        if (backend !is FirestoreRemotePkiStoreBackend) {
            driveUid = null
        } else if (driveUid != uid) {
            driveUid = null
        }

        // 0. Recover any interrupted v1->v2 rotation before inspecting or generating keys so a
        //    previously published canonical key is never orphaned and the original grace key is kept.
        readPendingRotationJournal(uid)?.let { journal ->
            completePendingRotationLocked(
                uid = uid,
                backend = backend,
                journal = journal,
                fallbackAgreement = null,
                fallbackSigning = null,
            )
            return
        }

        // 1. Private keys stay strictly in the local hardware-backed SecretKeyStore.
        // Key-store read failures propagate: a temporary read error must never regenerate keys.
        var localAgreement = secretKeyStore.readAgreementKeyPair()
        var localSigning = secretKeyStore.readSigningKeyPair()
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        if (activeUid != uid) {
            driveUid = null
        }

        // Unscoped legacy keys (activeUid == null) require explicit ownership proof for uid
        // via pairing.<uid> or (for real cloud accounts) a matching Firestore publicKeys record.
        val matchesAccount = when {
            activeUid == uid -> true
            activeUid != null -> false
            localAgreement == null -> false
            secretKeyStore.readKey("pairing.$uid")?.contentEquals(localAgreement.publicKey) == true -> true
            !isDemoSessionProvider() -> {
                val documentIds = listOf(
                    CloudSchema.publicKeyDocumentId(uid),
                    CloudSchema.publicKeyDocumentId(uid, localAgreement.publicKey),
                )
                documentIds.any { documentId ->
                    runCatching { backend.fetchPublicKey(uid, documentId) }.getOrNull()?.let { remote ->
                        remote.ownerUid == uid && remote.creatorUid == uid &&
                            remote.agreementPublicKey.contentEquals(localAgreement.publicKey)
                    } == true
                }
            }
            else -> false
        }

        if (!matchesAccount || localAgreement == null || localSigning == null) {
            val restored = activateScopedIdentity(uid)
            localAgreement = restored?.first
            localSigning = restored?.second
            if (restored == null) {
                localAgreement = null
                localSigning = null
                // Clear foreign active secrets (or unproven unscoped slots) so this account never
                // inherits another account's active keys, grace key, or metadata.
                if (!matchesAccount) clearActiveIdentitySecrets()
            }
        }

        if (localAgreement != null && localSigning != null) {
            val (generation, rotatedAtMs) = readKeyMetadata()
            // Graceful one-time auto-rotation off pre-hardening keys that may have been backed up in Firestore/Drive.
            if (generation < CURRENT_KEY_GENERATION) {
                val now = clockMs()
                val newAgreement = PublicKeyCryptography.generateAgreementKeyPair()
                val newSigning = PublicKeyCryptography.generateSigningKeyPair()
                val journal = PendingRotationJournal(
                    oldAgreementPrivateKey = localAgreement.privateKey,
                    oldSigningPublicKey = localSigning.publicKey,
                    newAgreementPrivateKey = newAgreement.privateKey,
                    newSigningPrivateKey = newSigning.privateKey,
                    generation = CURRENT_KEY_GENERATION,
                    rotatedAtMs = now,
                )
                // Durably stage the rotated private keys BEFORE overwriting canonical Firestore publicKeys.
                secretKeyStore.storeKey(rotationJournalAlias(uid), journal.encode())
                completePendingRotationLocked(
                    uid = uid,
                    backend = backend,
                    journal = journal,
                    fallbackAgreement = localAgreement,
                    fallbackSigning = localSigning,
                )
                return
            }

            // Already on hardened v2 keys: retire expired grace keys only after publication succeeds.
            var clearPreviousSigning = false
            val hasLegacyKey = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY) != null
            if (hasLegacyKey) {
                val ageMs = if (rotatedAtMs > 0L) WallClock.elapsed(rotatedAtMs, clockMs()) else LEGACY_KEY_MAX_GRACE_MS
                val legacyPeersRemain = hasLegacyPeerRoutes?.invoke() == true
                clearPreviousSigning = isLegacyGraceExpired(rotatedAtMs, clockMs()) ||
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
                commitIdentityAtomically(
                    uid = uid,
                    agreement = localAgreement,
                    signing = localSigning,
                    metadata = formatKeyMetadata(CURRENT_KEY_GENERATION, 0L),
                    legacyPrivateKey = null,
                    legacyPairingPublicKey = null,
                    clearLegacyGrace = true,
                )
            } else {
                rememberIdentity(uid, localAgreement, localSigning)
            }
            if (backend is FirestoreRemotePkiStoreBackend) {
                backend.purgeLegacyPrivateKeys(uid)
                driveUid = uid
            }
            return
        }

        // 2. Fresh device install: generate fresh device-local v2 keys,
        // publish ONLY the public keys, commit active + scoped + metadata atomically,
        // and purge any legacy cloud private key backups.
        val (_, graceRotatedAtMs) = readKeyMetadata()
        val existingGracePrivate = if (matchesAccount) {
            secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        } else {
            null
        }
        val keepsGraceKey = existingGracePrivate != null &&
            secretKeyStore.readKey("legacyPairing.$uid") != null
        val metadata = formatKeyMetadata(
            generation = CURRENT_KEY_GENERATION,
            rotatedAtEpochMs = if (keepsGraceKey) graceRotatedAtMs else 0L,
        )
        generateAndPublishNewKeys(
            uid = uid,
            backend = backend,
            metadata = metadata,
            clearLegacyGrace = !keepsGraceKey,
            existingLegacyPrivateKey = if (keepsGraceKey) existingGracePrivate else null,
        )
        if (backend is FirestoreRemotePkiStoreBackend) {
            driveUid = uid
        }
    }

    private suspend fun completePendingRotationLocked(
        uid: String,
        backend: RemotePkiStoreBackend,
        journal: PendingRotationJournal,
        fallbackAgreement: AgreementKeyPair?,
        fallbackSigning: SigningKeyPair?,
    ) {
        val oldAgreement = journal.oldAgreementKeyPair()
        val newAgreement = journal.newAgreementKeyPair()
        val newSigning = journal.newSigningKeyPair()
        val newDocumentId: String
        try {
            newDocumentId = publicationDocumentId(
                uid = uid,
                agreementPublicKey = newAgreement.publicKey,
                backend = backend,
                replacingAgreementPublicKey = oldAgreement.publicKey,
            )
            backend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = newDocumentId,
                    ownerUid = uid,
                    creatorUid = uid,
                    agreementPublicKey = newAgreement.publicKey,
                    signingPublicKey = newSigning.publicKey,
                    previousSigningPublicKey = journal.oldSigningPublicKey,
                    videoEnvelopeVersion = Constants.VIDEO_ENVELOPE_VERSION,
                    cryptoVersion = CURRENT_CRYPTO_VERSION,
                    updatedAtEpochMs = journal.rotatedAtMs,
                ),
            )
        } catch (error: Throwable) {
            if (isOfflineIdentityFailure(error)) {
                if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) {
                    activateScopedIdentity(uid)
                }
                val activeAgreement = fallbackAgreement ?: secretKeyStore.readAgreementKeyPair()
                val activeSigning = fallbackSigning ?: secretKeyStore.readSigningKeyPair()
                if (activeAgreement != null && activeSigning != null &&
                    (activeAgreement.publicKey.contentEquals(oldAgreement.publicKey) ||
                        secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) == uid)
                ) {
                    rememberIdentity(uid, activeAgreement, activeSigning)
                }
                return
            }
            throw error
        }

        // Atomically commit new active + scoped keys, original grace key, v2 metadata, active UID,
        // and delete the staged journal in one single KeyStore commit.
        commitIdentityAtomically(
            uid = uid,
            agreement = newAgreement,
            signing = newSigning,
            metadata = formatKeyMetadata(journal.generation, journal.rotatedAtMs),
            legacyPrivateKey = oldAgreement.privateKey,
            legacyPairingPublicKey = oldAgreement.publicKey,
            clearLegacyGrace = false,
            clearRotationJournal = true,
        )
        // Remove any superseded per-device public key document now that the rotated key is published.
        val oldDeviceDocId = CloudSchema.publicKeyDocumentId(uid, oldAgreement.publicKey)
        if (oldDeviceDocId != newDocumentId) {
            runCatching { backend.deletePublicKey(uid, oldDeviceDocId) }
        }
        if (backend is FirestoreRemotePkiStoreBackend) {
            backend.purgeLegacyPrivateKeys(uid)
            driveUid = uid
        }
        runCatching { onGraceRotationCompleted?.invoke() }
    }

    override suspend fun resetKeys(): Result<Unit> {
        val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
            ?: return Result.failure(CloudSyncError.AccountUnavailable())

        val operation: Deferred<Result<Unit>> = synchronized(resetLock) {
            val existing = inFlightReset
            if (existing != null && existing.first == uid && existing.second.isActive) {
                existing.second
            } else {
                _isResettingKeys.value = true
                val started = resetScope.async {
                    try {
                        withContext(NonCancellable) {
                            executeResetKeysForUid(uid)
                        }
                    } finally {
                        synchronized(resetLock) {
                            if (inFlightReset?.first == uid) {
                                inFlightReset = null
                            }
                            if (inFlightReset == null) {
                                _isResettingKeys.value = false
                            }
                        }
                    }
                }
                inFlightReset = uid to started
                started
            }
        }
        return operation.await()
    }

    private fun captureOwnedAgreementIdentitiesLocked(uid: String): List<AgreementKeyPair> {
        val result = mutableListOf<AgreementKeyPair>()
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        val expectedCurrentPub = secretKeyStore.readKey("pairing.$uid")
        val current = runCatching {
            val active = if (activeUid == uid || expectedCurrentPub != null) {
                secretKeyStore.readAgreementKeyPair()
            } else {
                null
            }
            when {
                active != null && (expectedCurrentPub == null || active.publicKey.contentEquals(expectedCurrentPub)) -> active
                else -> {
                    secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY))
                        ?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
                        ?.let { priv ->
                            AgreementKeyPair(priv, PublicKeyCryptography.deriveAgreementPublicKey(priv))
                        }
                }
            }
        }.getOrNull()
        if (current != null) result += current

        val expectedLegacyPub = secretKeyStore.readKey("legacyPairing.$uid")
        val legacyPriv = runCatching {
            secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
                ?: secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
        if (legacyPriv != null && expectedLegacyPub != null) {
            runCatching {
                val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(legacyPriv)
                if (legacyPub.contentEquals(expectedLegacyPub) &&
                    result.none { it.publicKey.contentEquals(legacyPub) }
                ) {
                    result += AgreementKeyPair(legacyPriv, legacyPub)
                }
            }
        }
        return result
    }

    private suspend fun executeResetKeysForUid(expectedUid: String): Result<Unit> {
        var retiredUid: String? = null
        var oldIdentities: List<AgreementKeyPair> = emptyList()
        val result = mutex.withLock {
            runCatching {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                if (uid != expectedUid) {
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during key reset.")
                }
                // Capture old identities BEFORE publishing replacement keys, and revoke PeerPush
                // routes/state ONLY AFTER replacement keys are durably committed and published (F011).
                val capturedIdentities = captureOwnedAgreementIdentitiesLocked(uid)
                val backend = activeBackend()
                // The grace key and its pairing marker are retired only after the new keys are published,
                // so a recoverable publish failure leaves the previous identity fully intact.
                // Destructive reset overwrites the canonical key doc and deletes all other owned docs.
                generateAndPublishNewKeys(
                    uid = uid,
                    backend = backend,
                    metadata = formatKeyMetadata(CURRENT_KEY_GENERATION, 0L),
                    clearLegacyGrace = true,
                    existingLegacyPrivateKey = null,
                    replaceAllAccountKeys = true,
                )
                if (backend is FirestoreRemotePkiStoreBackend) {
                    driveUid = uid
                }
                retiredUid = uid
                oldIdentities = capturedIdentities
            }
        }
        if (result.isSuccess) {
            val uid = retiredUid
            if (uid != null && oldIdentities.isNotEmpty()) {
                runCatching { onAfterKeysReset?.invoke(uid, oldIdentities) }
            }
            runCatching { onKeysReset?.invoke() }
        }
        return result
    }

    /**
     * Returns `true` while this device is within the rolling v1 -> v2 migration grace window
     * (allowing decryption of in-flight messages encrypted to our pre-upgrade record before
     * `cryptoVersion = 2` was visible to senders).
     */
    fun isWithinRollingUpgradeGrace(): Boolean {
        val (_, rotatedAtMs) = readKeyMetadata()
        return !isLegacyGraceExpired(rotatedAtMs, clockMs())
    }

    /** Returns `[current, legacy?]` X25519 key pairs for seamless decryption during graceful key rotation. */
    suspend fun localDecryptionKeyPairs(): List<AgreementKeyPair> = withContext(ioDispatcher) {
        mutex.withLock {
            val current = localAgreementKeyPairLocked() ?: return@withLock emptyList()
            val (_, rotatedAtMs) = readKeyMetadata()
            if (rotatedAtMs > 0L && isLegacyGraceExpired(rotatedAtMs, clockMs())) {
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

    private fun readKeyMetadata(): Pair<Int, Long> {
        val raw = secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA)
            ?: return 1 to 0L
        val parts = raw.split(":")
        val gen = parts.getOrNull(0)?.removePrefix("v")?.toIntOrNull() ?: 1
        val rotatedAt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        return gen to rotatedAt
    }

    private fun formatKeyMetadata(generation: Int, rotatedAtEpochMs: Long): String =
        "v$generation:$rotatedAtEpochMs"

    private fun commitIdentityAtomically(
        uid: String,
        agreement: AgreementKeyPair,
        signing: SigningKeyPair,
        metadata: String?,
        legacyPrivateKey: ByteArray?,
        legacyPairingPublicKey: ByteArray?,
        clearLegacyGrace: Boolean,
        clearRotationJournal: Boolean = false,
    ) {
        val mutations = LinkedHashMap<String, ByteArray?>()
        mutations[KeyStoreAliases.PRIVATE_ENCRYPTION_KEY] = agreement.privateKey
        mutations[KeyStoreAliases.PUBLIC_ENCRYPTION_KEY] = agreement.publicKey
        mutations[KeyStoreAliases.PRIVATE_SIGNING_KEY] = signing.privateKey
        mutations[KeyStoreAliases.PUBLIC_SIGNING_KEY] = signing.publicKey
        mutations[KeyStoreAliases.PKI_KEY_METADATA] = metadata?.toByteArray(Charsets.UTF_8)

        mutations[scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY)] = agreement.privateKey
        mutations[scopedAlias(uid, KeyStoreAliases.PUBLIC_ENCRYPTION_KEY)] = agreement.publicKey
        mutations[scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY)] = signing.privateKey
        mutations[scopedAlias(uid, KeyStoreAliases.PUBLIC_SIGNING_KEY)] = signing.publicKey
        mutations[scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA)] = metadata?.toByteArray(Charsets.UTF_8)
        mutations["pairing.$uid"] = agreement.publicKey

        if (clearLegacyGrace) {
            mutations[KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY] = null
            mutations[scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)] = null
            mutations["legacyPairing.$uid"] = null
        } else if (legacyPrivateKey != null) {
            mutations[KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY] = legacyPrivateKey
            mutations[scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)] = legacyPrivateKey
            if (legacyPairingPublicKey != null) {
                mutations["legacyPairing.$uid"] = legacyPairingPublicKey
            }
        }
        if (clearRotationJournal) {
            mutations[rotationJournalAlias(uid)] = null
        }
        mutations[ACTIVE_IDENTITY_ALIAS] = uid.toByteArray(Charsets.UTF_8)
        secretKeyStore.commitMutations(mutations)
    }

    private fun rememberIdentity(
        uid: String,
        agreement: AgreementKeyPair = requireNotNull(secretKeyStore.readAgreementKeyPair()),
        signing: SigningKeyPair = requireNotNull(secretKeyStore.readSigningKeyPair()),
    ) {
        val metadata = secretKeyStore.readString(KeyStoreAliases.PKI_KEY_METADATA)
        val legacy = secretKeyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        val mutations = LinkedHashMap<String, ByteArray?>()
        mutations[scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY)] = agreement.privateKey
        mutations[scopedAlias(uid, KeyStoreAliases.PUBLIC_ENCRYPTION_KEY)] = agreement.publicKey
        mutations[scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY)] = signing.privateKey
        mutations[scopedAlias(uid, KeyStoreAliases.PUBLIC_SIGNING_KEY)] = signing.publicKey
        mutations["pairing.$uid"] = agreement.publicKey
        mutations[scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA)] = metadata?.toByteArray(Charsets.UTF_8)
        mutations[scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)] = legacy
        mutations[ACTIVE_IDENTITY_ALIAS] = uid.toByteArray(Charsets.UTF_8)
        secretKeyStore.commitMutations(mutations)
    }

    private fun activateScopedIdentity(uid: String): Pair<AgreementKeyPair, SigningKeyPair>? {
        val agreementPrivate = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY))
            ?: return null
        val signingPrivate = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY))
            ?: return null
        // Always derive public keys from private keys rather than trusting separate persisted blobs (F052).
        val agreement = runCatching {
            AgreementKeyPair(agreementPrivate, PublicKeyCryptography.deriveAgreementPublicKey(agreementPrivate))
        }.getOrNull() ?: return null
        val signing = runCatching {
            SigningKeyPair(signingPrivate, PublicKeyCryptography.deriveSigningPublicKey(signingPrivate))
        }.getOrNull() ?: return null

        val metadata = secretKeyStore.readString(scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA))
        val legacy = secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))

        // Commit every active slot together with ACTIVE_IDENTITY_ALIAS in one atomic keystore transaction
        // so crash or subsequent network failure can never leave active slots tagged with a prior UID.
        val mutations = LinkedHashMap<String, ByteArray?>()
        mutations[KeyStoreAliases.PRIVATE_ENCRYPTION_KEY] = agreement.privateKey
        mutations[KeyStoreAliases.PUBLIC_ENCRYPTION_KEY] = agreement.publicKey
        mutations[KeyStoreAliases.PRIVATE_SIGNING_KEY] = signing.privateKey
        mutations[KeyStoreAliases.PUBLIC_SIGNING_KEY] = signing.publicKey
        mutations[KeyStoreAliases.PKI_KEY_METADATA] = metadata?.toByteArray(Charsets.UTF_8)
        mutations[KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY] = legacy
        mutations[ACTIVE_IDENTITY_ALIAS] = uid.toByteArray(Charsets.UTF_8)
        secretKeyStore.commitMutations(mutations)
        driveUid = null
        return agreement to signing
    }

    private fun clearActiveIdentitySecrets() {
        driveUid = null
        val mutations = LinkedHashMap<String, ByteArray?>()
        for (alias in listOf(
            KeyStoreAliases.PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PUBLIC_ENCRYPTION_KEY,
            KeyStoreAliases.PRIVATE_SIGNING_KEY,
            KeyStoreAliases.PUBLIC_SIGNING_KEY,
            KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PKI_KEY_METADATA,
            ACTIVE_IDENTITY_ALIAS,
        )) {
            mutations[alias] = null
        }
        runCatching { secretKeyStore.commitMutations(mutations) }
    }

    private fun scopedAlias(uid: String, alias: String): String = "identity.$uid.$alias"

    private fun rotationJournalAlias(uid: String): String = "rotation_journal.$uid"

    private fun readPendingRotationJournal(uid: String): PendingRotationJournal? {
        val raw = secretKeyStore.readKey(rotationJournalAlias(uid)) ?: return null
        return PendingRotationJournal.decode(raw)
    }

    // A previously provisioned account can pair nearby without a Firebase or Drive round trip.
    override suspend fun pairingPublicKey(): ByteArray? = withContext(ioDispatcher) {
        mutex.withLock {
            val uid = currentUidProvider() ?: return@withLock null
            if (activeBackend() is FirestoreRemotePkiStoreBackend) {
                val cached = secretKeyStore.readKey("pairing.$uid")
                val active = if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) == uid) {
                    secretKeyStore.readAgreementKeyPair()?.publicKey
                } else {
                    null
                }
                if (cached != null && cached.contentEquals(active)) return@withLock cached
            }
            localAgreementKeyPairLocked()?.publicKey?.copyOf()?.takeIf { currentUidProvider() == uid }
        }
    }

    override suspend fun keyByteCount(): Int = withContext(ioDispatcher) {
        mutex.withLock {
            val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
            val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
            if (uid != null && activeUid != null && activeUid != uid) {
                secretKeyStore.keyByteCount(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY))
            } else {
                secretKeyStore.keyByteCount(KeyStoreAliases.PRIVATE_ENCRYPTION_KEY)
            }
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
            val ownsActiveIdentity = when {
                activeUid == uid -> true
                activeUid != null -> false
                else -> {
                    // Only clear unscoped active slots when ownership for uid is explicitly verified.
                    val activeAgreement = secretKeyStore.readAgreementKeyPair()
                    activeAgreement != null && (
                        secretKeyStore.readKey("pairing.$uid")?.contentEquals(activeAgreement.publicKey) == true ||
                            secretKeyStore.readKey(scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY))
                                ?.contentEquals(activeAgreement.privateKey) == true
                        )
                }
            }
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
                add(rotationJournalAlias(uid))
            }
            val deletions = LinkedHashMap<String, ByteArray?>(aliases.size + 1)
            for (alias in aliases) deletions[alias] = null
            if (ownsActiveIdentity) deletions[ACTIVE_IDENTITY_ALIAS] = null
            secretKeyStore.commitMutations(deletions)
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
        val uid = currentUidProvider()?.takeIf { it.isNotBlank() } ?: return null
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        if (activeUid != uid ||
            (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != uid)
        ) {
            ensureKeysBootstrappedLocked()
        }
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) {
            ensureKeysBootstrappedLocked()
        }
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) return null
        secretKeyStore.readAgreementKeyPair()?.let { return it }
        ensureKeysBootstrappedLocked()
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) return null
        return secretKeyStore.readAgreementKeyPair()
    }

    /**
     * Returns the local Ed25519 key pair, auto-bootstrapping if missing.
     */
    suspend fun localSigningKeyPair(): SigningKeyPair? = withContext(ioDispatcher) {
        mutex.withLock { localSigningKeyPairLocked() }
    }

    private suspend fun localSigningKeyPairLocked(): SigningKeyPair? {
        val uid = currentUidProvider()?.takeIf { it.isNotBlank() } ?: return null
        val activeUid = secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS)
        if (activeUid != uid ||
            (activeBackend() is FirestoreRemotePkiStoreBackend && driveUid != uid)
        ) {
            ensureKeysBootstrappedLocked()
        }
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) {
            ensureKeysBootstrappedLocked()
        }
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) return null
        secretKeyStore.readSigningKeyPair()?.let { return it }
        ensureKeysBootstrappedLocked()
        if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) != uid) return null
        return secretKeyStore.readSigningKeyPair()
    }

    /**
     * Fetches recipient public keys with strict anti-spoofing enforcement (`ownerUid == uid && creatorUid == uid`
     * and owned document ID). The newest canonical/legacy record and each validated per-device record remain available.
     */
    suspend fun fetchRecipientPublicKeys(recipientUids: List<String>): List<RecipientPublicKey> =
        withContext(ioDispatcher) {
            val validUids = AccountIdentifier.validDistinct(recipientUids)
            if (validUids.isEmpty()) return@withContext emptyList()
            val expectedSet = validUids.toSet()
            val rawRecords = activeBackend().fetchPublicKeys(validUids)
            filterAndDeduplicateRecipientKeys(rawRecords, expectedSet)
        }

    /** Returns `true` when [uid] currently has more than one distinct published encryption key. */
    suspend fun hasMultiplePublishedKeys(uid: String): Boolean =
        fetchRecipientPublicKeys(listOf(uid)).size > 1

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
        metadata: String,
        clearLegacyGrace: Boolean,
        existingLegacyPrivateKey: ByteArray?,
        replaceAllAccountKeys: Boolean = false,
    ) {
        val previousAgreement = if (secretKeyStore.readString(ACTIVE_IDENTITY_ALIAS) == uid ||
            secretKeyStore.readKey("pairing.$uid") != null
        ) {
            secretKeyStore.readAgreementKeyPair()
        } else {
            null
        }
        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        val documentId = if (replaceAllAccountKeys) {
            CloudSchema.publicKeyDocumentId(uid)
        } else {
            publicationDocumentId(
                uid = uid,
                agreementPublicKey = agreement.publicKey,
                backend = backend,
                replacingAgreementPublicKey = previousAgreement?.publicKey,
            )
        }
        val now = clockMs()

        // Snapshot all local aliases before mutating so a publish failure restores the exact
        // previous identity atomically, while a local commit failure never publishes an orphaned key.
        val snapshotAliases = listOf(
            KeyStoreAliases.PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PUBLIC_ENCRYPTION_KEY,
            KeyStoreAliases.PRIVATE_SIGNING_KEY,
            KeyStoreAliases.PUBLIC_SIGNING_KEY,
            KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY,
            KeyStoreAliases.PKI_KEY_METADATA,
            scopedAlias(uid, KeyStoreAliases.PRIVATE_ENCRYPTION_KEY),
            scopedAlias(uid, KeyStoreAliases.PUBLIC_ENCRYPTION_KEY),
            scopedAlias(uid, KeyStoreAliases.PRIVATE_SIGNING_KEY),
            scopedAlias(uid, KeyStoreAliases.PUBLIC_SIGNING_KEY),
            scopedAlias(uid, KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY),
            scopedAlias(uid, KeyStoreAliases.PKI_KEY_METADATA),
            "pairing.$uid",
            "legacyPairing.$uid",
            rotationJournalAlias(uid),
            ACTIVE_IDENTITY_ALIAS,
        )
        val previousSnapshot = LinkedHashMap<String, ByteArray?>(snapshotAliases.size).apply {
            for (alias in snapshotAliases) {
                this[alias] = secretKeyStore.readKey(alias)
            }
        }

        // Commit local active + scoped keypairs, metadata, and ACTIVE_IDENTITY_ALIAS atomically FIRST
        // so a local KeyStore write failure never publishes an unrecoverable orphaned key to Firestore.
        commitIdentityAtomically(
            uid = uid,
            agreement = agreement,
            signing = signing,
            metadata = metadata,
            legacyPrivateKey = existingLegacyPrivateKey,
            legacyPairingPublicKey = null,
            clearLegacyGrace = clearLegacyGrace,
            clearRotationJournal = true,
        )

        try {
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
            runCatching { secretKeyStore.commitMutations(previousSnapshot) }
            throw error
        }
        if (replaceAllAccountKeys) {
            backend.deleteOtherPublicKeys(uid = uid, keepDocumentId = documentId)
        } else if (previousAgreement != null) {
            val oldDeviceDocId = CloudSchema.publicKeyDocumentId(uid, previousAgreement.publicKey)
            if (oldDeviceDocId != documentId) {
                runCatching { backend.deletePublicKey(uid, oldDeviceDocId) }
            }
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
        internal const val ACTIVE_IDENTITY_ALIAS: String = "identity.active"
        const val CURRENT_KEY_GENERATION: Int = 2
        const val CURRENT_CRYPTO_VERSION: Int = 2
        const val LEGACY_KEY_MIN_GRACE_MS: Long = 14L * 86_400_000L
        const val LEGACY_KEY_MAX_GRACE_MS: Long = 30L * 86_400_000L

        /** Shared rolling-grace expiry check immune to backward wall-clock steps (F160). */
        internal fun isLegacyGraceExpired(rotatedAtMs: Long, nowMs: Long): Boolean =
            rotatedAtMs <= 0L || WallClock.elapsed(rotatedAtMs, nowMs) >= LEGACY_KEY_MAX_GRACE_MS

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
         * Anti-spoofing filter enforcing `ownerUid == creatorUid`, valid document-ID binding
         * (`uid`, `publicKeyDocumentId(uid)`, or `publicKeyDocumentId(uid, agreementPublicKey)`),
         * latest canonical/legacy selection, and per-device preservation.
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

                val canonicalDocumentId = CloudSchema.publicKeyDocumentId(uid)
                val deviceDocumentId = CloudSchema.publicKeyDocumentId(uid, record.agreementPublicKey)
                if (record.documentId != uid &&
                    record.documentId != canonicalDocumentId &&
                    record.documentId != deviceDocumentId
                ) {
                    continue
                }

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

/**
 * Durable pre-publish v1->v2 key-rotation journal mirroring iOS `IdentityUpdateJournal`.
 * Staged atomically into [SecretKeyStore] BEFORE publishing rotated public keys to Firestore so
 * crashes or keystore errors can replay the exact same keypair without orphaning canonical docs.
 */
internal class PendingRotationJournal(
    val oldAgreementPrivateKey: ByteArray,
    val oldSigningPublicKey: ByteArray,
    val newAgreementPrivateKey: ByteArray,
    val newSigningPrivateKey: ByteArray,
    val generation: Int,
    val rotatedAtMs: Long,
) {
    fun oldAgreementKeyPair(): AgreementKeyPair = AgreementKeyPair(
        privateKey = oldAgreementPrivateKey.copyOf(),
        publicKey = PublicKeyCryptography.deriveAgreementPublicKey(oldAgreementPrivateKey),
    )

    fun newAgreementKeyPair(): AgreementKeyPair = AgreementKeyPair(
        privateKey = newAgreementPrivateKey.copyOf(),
        publicKey = PublicKeyCryptography.deriveAgreementPublicKey(newAgreementPrivateKey),
    )

    fun newSigningKeyPair(): SigningKeyPair = SigningKeyPair(
        privateKey = newSigningPrivateKey.copyOf(),
        publicKey = PublicKeyCryptography.deriveSigningPublicKey(newSigningPrivateKey),
    )

    fun encode(): ByteArray {
        require(oldAgreementPrivateKey.size == 32 && oldSigningPublicKey.size == 32)
        require(newAgreementPrivateKey.size == 32 && newSigningPrivateKey.size == 32)
        return ByteBuffer.allocate(ENCODED_SIZE)
            .put(VERSION)
            .put(oldAgreementPrivateKey)
            .put(oldSigningPublicKey)
            .put(newAgreementPrivateKey)
            .put(newSigningPrivateKey)
            .putInt(generation)
            .putLong(rotatedAtMs)
            .array()
    }

    companion object {
        private const val VERSION: Byte = 1
        private const val ENCODED_SIZE: Int = 1 + 32 + 32 + 32 + 32 + 4 + 8

        fun decode(bytes: ByteArray): PendingRotationJournal? {
            if (bytes.size != ENCODED_SIZE || bytes[0] != VERSION) return null
            val buffer = ByteBuffer.wrap(bytes)
            buffer.get() // version
            val oldAgreementPriv = ByteArray(32).also { buffer.get(it) }
            val oldSigningPub = ByteArray(32).also { buffer.get(it) }
            val newAgreementPriv = ByteArray(32).also { buffer.get(it) }
            val newSigningPriv = ByteArray(32).also { buffer.get(it) }
            val generation = buffer.int
            val rotatedAtMs = buffer.long
            return PendingRotationJournal(
                oldAgreementPrivateKey = oldAgreementPriv,
                oldSigningPublicKey = oldSigningPub,
                newAgreementPrivateKey = newAgreementPriv,
                newSigningPrivateKey = newSigningPriv,
                generation = generation,
                rotatedAtMs = rotatedAtMs,
            )
        }
    }
}

internal object PrivateKeyBackup {
    fun encode(record: RemotePrivateKeyRecord): ByteArray {
        require(record.agreementPrivateKey.size == 32 && record.signingPrivateKey.size == 32)
        return ByteBuffer.allocate(72).putLong(record.updatedAtEpochMs)
            .put(record.agreementPrivateKey).put(record.signingPrivateKey).array()
    }

    fun decode(uid: String, bytes: ByteArray): RemotePrivateKeyRecord {
        require(bytes.size == 72) { "Incomplete private key backup. Key recovery stopped." }
        val data = ByteBuffer.wrap(bytes)
        val timestamp = data.long
        return RemotePrivateKeyRecord(uid, ByteArray(32).also { data.get(it) },
            ByteArray(32).also { data.get(it) }, timestamp)
    }
}
