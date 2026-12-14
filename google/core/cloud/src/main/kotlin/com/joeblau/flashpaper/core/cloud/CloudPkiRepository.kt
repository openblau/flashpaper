package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldPath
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
        access.files.read(uid, "keys-v1")?.let { return PrivateKeyBackup.decode(uid, it) }
        // Read-only compatibility for accounts created before personal Drive storage.
        val doc = db.collection(CloudSchema.COLLECTION_USERS)
            .document(uid)
            .collection(CloudSchema.SUBCOLLECTION_PRIVATE_KEYS)
            .document(CloudSchema.PRIVATE_KEY_DOCUMENT_ID)
            .get()
            .await()
        if (!doc.exists()) return null
        val enc = doc.getBlob(CloudSchema.CryptoKey.ENCRYPTION.rawValue)?.toBytes() ?: return null
        val sig = doc.getBlob(CloudSchema.CryptoKey.SIGNING.rawValue)?.toBytes() ?: return null
        return RemotePrivateKeyRecord(
            uid = uid,
            agreementPrivateKey = enc,
            signingPrivateKey = sig,
            updatedAtEpochMs = doc.getLong("updatedAtEpochMs") ?: 0L,
        ).also { savePrivateKey(it) }
    }

    override suspend fun savePrivateKey(record: RemotePrivateKeyRecord) {
        access.files.put(record.uid, "keys-v1", PrivateKeyBackup.encode(record))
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
            CloudSchema.CryptoKey.VIDEO_ENVELOPE_VERSION.rawValue to record.videoEnvelopeVersion,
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
        return RemotePublicKeyRecord(
            documentId = documentId,
            ownerUid = owner,
            creatorUid = creator,
            agreementPublicKey = enc,
            signingPublicKey = sig,
            videoEnvelopeVersion = version,
            updatedAtEpochMs = doc.getLong("updatedAtEpochMs") ?: 0L,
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
    private val onKeysReset: (suspend () -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : PkiRepository {

    constructor(
        context: Context,
        authRepository: GoogleAuthRepository,
        secretKeyStore: SecretKeyStore = AndroidKeyStoreSecretKeyStore(context),
        onKeysReset: (suspend () -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        secretKeyStore = secretKeyStore,
        currentUidProvider = { authRepository.currentUidOrNull() },
        isDemoSessionProvider = { authRepository.isDemoSession() },
        context = context.applicationContext,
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
                // Resolve the signed-in account's backup before using device-wide legacy aliases.
                // An auth/network error must never be treated as an empty backup and rotate keys.
                if (backend is FirestoreRemotePkiStoreBackend && (driveUid != uid ||
                        secretKeyStore.readAgreementKeyPair() == null || secretKeyStore.readSigningKeyPair() == null)) {
                    val backup = backend.fetchPrivateKey(uid)
                    if (backup == null) {
                        val published = backend.fetchPublicKey(uid)
                        if (published == null) {
                            generateAndPublishNewKeys(uid, backend)
                        } else {
                            // A removed backup must not silently rotate the user's published identity.
                            val local = secretKeyStore.readAgreementKeyPair()
                            val signing = secretKeyStore.readSigningKeyPair()
                            check(local != null && signing != null &&
                                local.publicKey.contentEquals(published.agreementPublicKey) &&
                                signing.publicKey.contentEquals(published.signingPublicKey)) {
                                "Use a previously signed-in phone to restore your key backup."
                            }
                            backend.savePrivateKey(RemotePrivateKeyRecord(uid, local.privateKey, signing.privateKey, clockMs()))
                        }
                    } else {
                        check(currentUidProvider() == uid)
                        val agreement = AgreementKeyPair(backup.agreementPrivateKey,
                            PublicKeyCryptography.deriveAgreementPublicKey(backup.agreementPrivateKey))
                        val signing = SigningKeyPair(backup.signingPrivateKey,
                            PublicKeyCryptography.deriveSigningPublicKey(backup.signingPrivateKey))
                        secretKeyStore.storeAgreementKeyPair(agreement)
                        secretKeyStore.storeSigningKeyPair(signing)
                        ensurePublicKeyPublished(uid, agreement.publicKey, signing.publicKey, backend)
                    }
                    check(currentUidProvider() == uid)
                    driveUid = uid
                    rememberPairingIdentity(uid)
                    return@runCatching
                }

                // 1. Check local hardware-backed SecretKeyStore first.
                val localAgreement = runCatching { secretKeyStore.readAgreementKeyPair() }.getOrNull()
                val localSigning = runCatching { secretKeyStore.readSigningKeyPair() }.getOrNull()
                if (localAgreement != null && localSigning != null) {
                    // Keep derived public keys cached locally and ensure remote public key is published.
                    secretKeyStore.storeAgreementKeyPair(localAgreement)
                    secretKeyStore.storeSigningKeyPair(localSigning)
                    ensurePublicKeyPublished(
                        uid = uid,
                        agreementPublicKey = localAgreement.publicKey,
                        signingPublicKey = localSigning.publicKey,
                        backend = backend,
                    )
                    return@runCatching
                }

                // 2. Restore existing private keys from private cloud store (multi-device sync).
                val remotePrivate = backend.fetchPrivateKey(uid)
                if (remotePrivate != null &&
                    remotePrivate.agreementPrivateKey.size == PublicKeyCryptography.KEY_SIZE_BYTES &&
                    remotePrivate.signingPrivateKey.size == PublicKeyCryptography.KEY_SIZE_BYTES
                ) {
                    val agreement = AgreementKeyPair(
                        privateKey = remotePrivate.agreementPrivateKey,
                        publicKey = PublicKeyCryptography.deriveAgreementPublicKey(remotePrivate.agreementPrivateKey),
                    )
                    val signing = SigningKeyPair(
                        privateKey = remotePrivate.signingPrivateKey,
                        publicKey = PublicKeyCryptography.deriveSigningPublicKey(remotePrivate.signingPrivateKey),
                    )
                    secretKeyStore.storeAgreementKeyPair(agreement)
                    secretKeyStore.storeSigningKeyPair(signing)
                    ensurePublicKeyPublished(
                        uid = uid,
                        agreementPublicKey = agreement.publicKey,
                        signingPublicKey = signing.publicKey,
                        backend = backend,
                    )
                    return@runCatching
                }

                // 3. No keys exist anywhere yet; generate and publish a fresh set.
                generateAndPublishNewKeys(uid = uid, backend = backend)
            }
        }
    }

    override suspend fun resetKeys(): Result<Unit> = withContext(ioDispatcher) {
        mutex.withLock {
            runCatching {
                val uid = currentUidProvider()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                generateAndPublishNewKeys(uid = uid, backend = activeBackend())
                if (activeBackend() is FirestoreRemotePkiStoreBackend) rememberPairingIdentity(uid)
            }
        }.onSuccess {
            runCatching { onKeysReset?.invoke() }
        }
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
            runCatching { secretKeyStore.deleteKey("pairing.$uid") }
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

        // Publish remote records BEFORE overwriting local keystore so failure never strands local keys.
        backend.savePrivateKey(
            RemotePrivateKeyRecord(
                uid = uid,
                agreementPrivateKey = agreement.privateKey,
                signingPrivateKey = signing.privateKey,
                updatedAtEpochMs = now,
            ),
        )
        backend.savePublicKey(
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId(uid),
                ownerUid = uid,
                creatorUid = uid,
                agreementPublicKey = agreement.publicKey,
                signingPublicKey = signing.publicKey,
                videoEnvelopeVersion = Constants.VIDEO_ENVELOPE_VERSION,
                updatedAtEpochMs = now,
            ),
        )

        secretKeyStore.storeAgreementKeyPair(agreement)
        secretKeyStore.storeSigningKeyPair(signing)
    }

    private suspend fun ensurePublicKeyPublished(
        uid: String,
        agreementPublicKey: ByteArray,
        signingPublicKey: ByteArray,
        backend: RemotePkiStoreBackend,
    ) {
        val existing = runCatching { backend.fetchPublicKey(uid) }.getOrNull()
        if (existing != null &&
            existing.ownerUid == uid &&
            existing.creatorUid == uid &&
            existing.agreementPublicKey.contentEquals(agreementPublicKey) &&
            existing.signingPublicKey.contentEquals(signingPublicKey)
        ) {
            if (existing.videoEnvelopeVersion != VideoEnvelopeCodec.VERSION) {
                backend.savePublicKey(
                    existing.copy(
                        videoEnvelopeVersion = VideoEnvelopeCodec.VERSION,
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
                videoEnvelopeVersion = VideoEnvelopeCodec.VERSION,
                updatedAtEpochMs = clockMs(),
            ),
        )
    }

    companion object {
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
                    videoEnvelopeVersion = rec.videoEnvelopeVersion,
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
