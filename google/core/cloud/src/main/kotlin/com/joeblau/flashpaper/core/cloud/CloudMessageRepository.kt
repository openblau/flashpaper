package com.joeblau.flashpaper.core.cloud

import android.content.Context
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.joeblau.flashpaper.core.model.senderDisplayName
import com.joeblau.flashpaper.core.model.FlashUser
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.firebase.Timestamp
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageException
import com.joeblau.flashpaper.core.crypto.DecryptionException
import com.joeblau.flashpaper.core.crypto.DeliveryPlan
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.SealedPayload
import com.joeblau.flashpaper.core.crypto.SealedVideoEnvelope
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeHeader
import com.joeblau.flashpaper.core.crypto.VideoReceiptHeader
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SendMediaOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Encrypted individual `Message` envelope (used for photos, read-only groups, and legacy video fallback).
 */
data class RemoteEncryptedMessage(
    val recordId: String,
    val groupId: String?,
    val scope: CloudDatabaseScope,
    val senderUid: String,
    val recipientUid: String,
    val mediaType: CaptureMediaType,
    val notificationTitle: String,
    val senderSigningPublicKey: ByteArray,
    val ephemeralPublicKey: ByteArray,
    val ciphertext: ByteArray,
    val signature: ByteArray,
    val createdAtEpochMs: Long,
    val recipientKeyFingerprint: String? = null,
)

/**
 * Header + ciphertext bundle for a shared `VideoEnvelope` v1 record.
 */
data class RemoteVideoEnvelopeRecord(
    val envelopeId: String,
    val groupId: String,
    val scope: CloudDatabaseScope,
    val senderUid: String,
    val manifestBytes: ByteArray,
    val manifestSignature: ByteArray,
    val createdAtEpochMs: Long,
    val ciphertext: ByteArray? = null,
    val recipientUids: List<String> = emptyList(),
    val expectedReceiptHashes: List<String> = emptyList(),
) {
    fun toHeader(): VideoEnvelopeHeader = VideoEnvelopeHeader(
        envelopeId = envelopeId,
        groupId = groupId,
        manifestBytes = manifestBytes.copyOf(),
        manifestSignature = manifestSignature.copyOf(),
    )
}

/**
 * Capability receipt persisted in Firestore under `groups/{groupId}/videoReceipts/{receiptId}`.
 */
data class RemoteVideoReceiptRecord(
    val receiptId: String,
    val envelopeId: String,
    val groupId: String,
    val scope: CloudDatabaseScope,
    val createdAtEpochMs: Long,
) {
    fun toHeader(): VideoReceiptHeader = VideoReceiptHeader(
        receiptId = receiptId,
        envelopeId = envelopeId,
        groupId = groupId,
    )
}

internal fun remoteVideoReceiptPayload(receipt: RemoteVideoReceiptRecord): Map<String, Any> = mapOf(
    "receiptId" to receipt.receiptId,
    "recordType" to CloudRecordType.VIDEO_RECEIPT,
    "envelopeId" to receipt.envelopeId,
    CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue to receipt.envelopeId,
    "groupId" to receipt.groupId,
    "createdAtEpochMs" to receipt.createdAtEpochMs,
)

internal suspend fun persistVideoReceiptBatches(
    receipts: List<RemoteVideoReceiptRecord>,
    exists: suspend (RemoteVideoReceiptRecord) -> Boolean,
    writeBatch: suspend (List<RemoteVideoReceiptRecord>) -> Unit,
) {
    val unique = LinkedHashMap<Pair<String, String>, RemoteVideoReceiptRecord>()
    for (receipt in receipts) {
        val key = receipt.groupId to receipt.receiptId
        val previous = unique.putIfAbsent(key, receipt)
        require(previous == null || previous == receipt) { "Conflicting video receipt references." }
    }
    for (chunk in unique.values.chunked(50)) {
        val missing = chunk.filterNot { exists(it) }
        if (missing.isEmpty()) continue
        try {
            writeBatch(missing)
        } catch (batchError: Throwable) {
            if (batchError is CancellationException) throw batchError
            for (receipt in missing) {
                if (exists(receipt)) continue
                try {
                    writeBatch(listOf(receipt))
                } catch (writeError: Throwable) {
                    if (writeError is CancellationException) throw writeError
                    if (!exists(receipt)) throw writeError
                }
            }
        }
    }
}

internal suspend fun collectOrphanedDriveDeliveries(
    deliveries: List<PersonalDrive.Entry>,
    currentUid: String,
    nowEpochMs: Long,
    liveStoragePaths: suspend (String) -> Set<String>?,
    delete: suspend (String) -> Unit,
) {
    val eligible = deliveries.filter { entry ->
        val created = DeliveredMediaCleanup.createdEpochMs(entry)
        created != null &&
            nowEpochMs - created > DeliveredMediaCleanup.ORPHAN_DELIVERY_GRACE_MS &&
            entry.properties["sender"] == currentUid
    }
    for ((folder, files) in eligible.groupBy { it.properties["folder"] }) {
        if (folder == null || !CloudSchema.isSupportedDeliveryFolder(folder)) continue
        val live = liveStoragePaths(folder) ?: continue
        for (file in files) {
            if ("drive:${file.id}" !in live) delete(file.id)
        }
    }
}

/** Scan result returned by a single remote group / public inbox scan pass. */
data class RemoteInboxScanResult(
    val messages: List<RemoteEncryptedMessage> = emptyList(),
    val videoEnvelopeHeaders: List<RemoteVideoEnvelopeRecord> = emptyList(),
    val videoReceipts: List<RemoteVideoReceiptRecord> = emptyList(),
    val failures: List<Throwable> = emptyList(),
    val downloadBudget: InboxDownloadBudget? = null,
    val cleanableMessages: List<Triple<CloudDatabaseScope, String?, String>> = emptyList(),
)

class InboxDownloadBudget internal constructor(
    private val maxAggregateBytes: Long = DEFAULT_AGGREGATE_BYTES,
    maxConcurrentDownloads: Int = DEFAULT_CONCURRENT_DOWNLOADS,
) {
    private val semaphore = Semaphore(maxConcurrentDownloads)
    private val reservedBytes = AtomicLong(0L)

    internal val aggregateBytes: Long get() = reservedBytes.get()

    suspend fun <T> withDownload(limitBytes: Long, download: suspend () -> T): T = semaphore.withPermit {
        reserve(limitBytes)
        try {
            val result = download()
            val actualBytes = (result as? ByteArray)?.size?.toLong() ?: 0L
            reservedBytes.addAndGet(-(limitBytes - actualBytes))
            result
        } catch (t: Throwable) {
            reservedBytes.addAndGet(-limitBytes)
            throw t
        }
    }

    private fun reserve(limitBytes: Long) {
        require(limitBytes >= 0L)
        while (true) {
            val current = reservedBytes.get()
            if (limitBytes > maxAggregateBytes - current) {
                throw IOException("Inbox downloads exceed the aggregate byte limit.")
            }
            if (reservedBytes.compareAndSet(current, current + limitBytes)) return
        }
    }

    companion object {
        internal const val DEFAULT_AGGREGATE_BYTES = 256L * 1024L * 1024L
        internal const val DEFAULT_CONCURRENT_DOWNLOADS = 2
    }
}

/**
 * Pluggable transport backend abstracting Firestore and personal Drive delivery for production
 * and [InMemoryMessageStoreBackend] for offline/demo/emulator/JVM unit tests.
 */
interface RemoteMessageStoreBackend {
    suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> =
        MessageRoutingHelper.recipientUids(group, senderUid).toSet()

    suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>)
    suspend fun uploadVideoEnvelope(record: RemoteVideoEnvelopeRecord, ciphertext: ByteArray)
    suspend fun validateRecipients(groupId: String?, recipientUids: List<String>) = Unit
    suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult
    suspend fun downloadVideoEnvelopeCiphertext(
        groupId: String,
        envelopeId: String,
        downloadBudget: InboxDownloadBudget? = null,
    ): ByteArray?
    suspend fun saveVideoReceipts(receipts: List<RemoteVideoReceiptRecord>)
    suspend fun deleteMessages(scope: CloudDatabaseScope, groupId: String?, recordIds: List<String>): Int
    suspend fun deleteVideoEnvelope(scope: CloudDatabaseScope, groupId: String, envelopeId: String): Boolean
    suspend fun scanFlushableHeaders(groups: List<FlashGroup>, currentUserUid: String): List<FlushableServerRecord>
}

/**
 * Optional extension of [RemoteMessageStoreBackend] that skips sibling-device messages
 * (by `recipientKeyFingerprint` or cached sibling-device record ID) BEFORE downloading
 * ciphertext payloads or charging [InboxDownloadBudget].
 */
interface DeviceScopedInboxScanBackend {
    suspend fun scanInboxForDevice(
        groups: List<FlashGroup>,
        recipientUid: String,
        localKeyFingerprints: Set<String>,
        skipRecordIds: Set<String> = emptySet(),
        processedRecordIds: Set<String> = emptySet(),
    ): RemoteInboxScanResult
}

/**
 * Complete thread-safe in-memory [RemoteMessageStoreBackend] supporting multi-user encrypted
 * photos, legacy videos, shared `VideoEnvelope` v1, capability receipts, collective cleanup,
 * and flush/auto-flush video-protection testing when Firebase is absent.
 */
class InMemoryMessageStoreBackend : RemoteMessageStoreBackend, DeviceScopedInboxScanBackend {
    private val messages = ConcurrentHashMap<String, RemoteEncryptedMessage>()
    private val videoEnvelopes = ConcurrentHashMap<Pair<String, String>, RemoteVideoEnvelopeRecord>()
    private val videoCiphertexts = ConcurrentHashMap<Pair<String, String>, ByteArray>()
    private val videoReceipts = ConcurrentHashMap<Pair<String, String>, RemoteVideoReceiptRecord>()

    override suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>) {
        for (msg in messages) {
            this.messages[msg.recordId] = msg
        }
    }

    override suspend fun uploadVideoEnvelope(record: RemoteVideoEnvelopeRecord, ciphertext: ByteArray) {
        val key = record.groupId to record.envelopeId
        videoEnvelopes[key] = record.copy(ciphertext = null)
        videoCiphertexts[key] = ciphertext.copyOf()
    }

    override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult =
        scanInboxForDevice(groups, recipientUid, localKeyFingerprints = emptySet(), skipRecordIds = emptySet())

    override suspend fun scanInboxForDevice(
        groups: List<FlashGroup>,
        recipientUid: String,
        localKeyFingerprints: Set<String>,
        skipRecordIds: Set<String>,
        processedRecordIds: Set<String>,
    ): RemoteInboxScanResult {
        val groupIds = groups.map { it.id }.toSet()
        val addressedMessages = messages.values.filter { msg ->
            msg.recipientUid == recipientUid &&
                (msg.groupId == null || msg.groupId in groupIds) &&
                msg.recordId !in skipRecordIds &&
                (msg.recipientKeyFingerprint == null ||
                    localKeyFingerprints.isEmpty() ||
                    msg.recipientKeyFingerprint in localKeyFingerprints)
        }
        val (alreadyProcessed, unread) = addressedMessages.partition { it.recordId in processedRecordIds }
        val headers = videoEnvelopes.values.filter { env -> env.groupId in groupIds }
        val receipts = videoReceipts.values.filter { rec -> rec.groupId in groupIds }
        return RemoteInboxScanResult(
            messages = unread,
            videoEnvelopeHeaders = headers,
            videoReceipts = receipts,
            cleanableMessages = alreadyProcessed.map { Triple(it.scope, it.groupId, it.recordId) },
        )
    }

    override suspend fun downloadVideoEnvelopeCiphertext(
        groupId: String,
        envelopeId: String,
        downloadBudget: InboxDownloadBudget?,
    ): ByteArray? = videoCiphertexts[groupId to envelopeId]?.copyOf()

    override suspend fun saveVideoReceipts(receipts: List<RemoteVideoReceiptRecord>) {
        for (receipt in receipts) {
            videoReceipts[receipt.groupId to receipt.receiptId] = receipt
        }
    }

    override suspend fun deleteMessages(
        scope: CloudDatabaseScope,
        groupId: String?,
        recordIds: List<String>,
    ): Int {
        var deleted = 0
        for (id in recordIds) {
            if (messages.remove(id) != null) deleted += 1
        }
        return deleted
    }

    override suspend fun deleteVideoEnvelope(
        scope: CloudDatabaseScope,
        groupId: String,
        envelopeId: String,
    ): Boolean {
        val key = groupId to envelopeId
        val removedHeader = videoEnvelopes.remove(key) != null
        videoCiphertexts.remove(key)
        videoReceipts.values.removeIf { it.groupId == groupId && it.envelopeId == envelopeId }
        return removedHeader
    }

    override suspend fun scanFlushableHeaders(
        groups: List<FlashGroup>,
        currentUserUid: String,
    ): List<FlushableServerRecord> {
        val groupScopeById = groups.associate { group ->
            group.id to if (group.isOwned) CloudDatabaseScope.PRIVATE else CloudDatabaseScope.SHARED
        }
        val records = ArrayList<FlushableServerRecord>()
        for (msg in messages.values) {
            val resolvedScope = if (msg.scope == CloudDatabaseScope.PUBLIC) {
                if (msg.recipientUid != currentUserUid && msg.senderUid != currentUserUid) continue
                CloudDatabaseScope.PUBLIC
            } else {
                val gid = msg.groupId ?: continue
                groupScopeById[gid] ?: continue
            }
            records.add(
                FlushableServerRecord(
                    recordId = msg.recordId,
                    recordType = CloudRecordType.MESSAGE,
                    scope = resolvedScope,
                    groupId = msg.groupId,
                    createdAtEpochMs = msg.createdAtEpochMs,
                    recipientUid = msg.recipientUid,
                    creatorUid = msg.senderUid,
                ),
            )
        }
        for (env in videoEnvelopes.values) {
            val scope = groupScopeById[env.groupId] ?: continue
            records.add(
                FlushableServerRecord(
                    recordId = env.envelopeId,
                    recordType = CloudRecordType.VIDEO_ENVELOPE,
                    scope = scope,
                    groupId = env.groupId,
                    createdAtEpochMs = env.createdAtEpochMs,
                    recipientUid = null,
                    creatorUid = env.senderUid,
                ),
            )
        }
        for (rec in videoReceipts.values) {
            val scope = groupScopeById[rec.groupId] ?: continue
            records.add(
                FlushableServerRecord(
                    recordId = rec.receiptId,
                    recordType = CloudRecordType.VIDEO_RECEIPT,
                    scope = scope,
                    groupId = rec.groupId,
                    createdAtEpochMs = rec.createdAtEpochMs,
                    recipientUid = null,
                    creatorUid = null,
                ),
            )
        }
        return records
    }

    fun allMessageIds(): Set<String> = messages.keys.toSet()
    fun allVideoEnvelopeIds(): Set<String> = videoEnvelopes.values.mapTo(HashSet()) { it.envelopeId }
    fun allVideoReceiptIds(): Set<String> = videoReceipts.values.mapTo(HashSet()) { it.receiptId }
    fun videoEnvelopeRecordForTesting(envelopeId: String): RemoteVideoEnvelopeRecord? =
        videoEnvelopes.values.firstOrNull { it.envelopeId == envelopeId }
    fun hasVideoCiphertext(envelopeId: String): Boolean =
        videoCiphertexts.keys.any { (_, id) -> id == envelopeId }
}

internal object DeliveredMediaCleanup {
    /** Minimum orphan delivery age before Drive cleanup deletes an unreferenced ciphertext blob (F088). */
    const val ORPHAN_DELIVERY_GRACE_MS: Long = 60L * 60L * 1000L

    /** Prefer Drive's server-assigned `createdTime`; fall back to client `appProperties.created` only if absent (F088). */
    fun createdEpochMs(entry: PersonalDrive.Entry): Long? =
        entry.createdTimeEpochMs ?: entry.properties["created"]?.toLongOrNull()

    fun orphanedDeliveryIds(
        files: List<PersonalDrive.Entry>,
        senderUid: String,
        liveStoragePaths: Set<String>,
        nowEpochMs: Long,
    ): List<String> = files.mapNotNull { file ->
        val created = createdEpochMs(file) ?: return@mapNotNull null
        val eligible = nowEpochMs - created > ORPHAN_DELIVERY_GRACE_MS && file.properties["sender"] == senderUid
        file.id.takeIf { eligible && "drive:${file.id}" !in liveStoragePaths }
    }
}

internal fun FlashGroup.isReceivedPhoneGroup(): Boolean =
    !isOwned && (id.startsWith("phone.") || ownerUid.startsWith("phone."))

internal fun FlashGroup.hasCloudGroupDocument(): Boolean =
    !isReceivedPhoneGroup() && (
        hasCloudDocument || !isOwned || shareUrl != null || members.any { it.uid != ownerUid }
    )

/**
 * Personal Drive ciphertext with Firestore delivery records and read-only legacy downloads.
 */
class FirestoreMessageStoreBackend(private val auth: GoogleAuthRepository) :
    RemoteMessageStoreBackend,
    DeviceScopedInboxScanBackend {
    private val db: FirebaseFirestore
        get() = FirebaseFirestore.getInstance()
    private val storage: FirebaseStorage
        get() = FirebaseStorage.getInstance()

    private suspend fun activeRoster(groupId: String): Pair<com.google.firebase.firestore.DocumentSnapshot, Set<String>> {
        val group = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
            .get(com.google.firebase.firestore.Source.SERVER).await()
        if (!group.exists()) throw CloudSyncError.PermissionDenied("The group is no longer active.")
        return group to DeliveryRoster.participants(group.data.orEmpty())
    }

    override suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> {
        if (!group.hasCloudGroupDocument()) return emptySet()
        val (_, participants) = activeRoster(group.id)
        if (senderUid !in participants) throw CloudSyncError.PermissionDenied("You are no longer a member of this group.")
        return participants - senderUid
    }

    private suspend fun addresses(groupId: String?, uids: List<String>): Map<String, String> {
        val id = groupId ?: throw CloudSyncError.PermissionDenied("The group is unavailable.")
        val groupRef = db.collection(CloudSchema.COLLECTION_GROUPS).document(id)
        val (roster, participants) = activeRoster(id)
        val resolved = LinkedHashMap<String, String>()
        val groupData = roster.data.orEmpty()
        for (uid in uids.distinct()) {
            DeliveryRoster.requireParticipant(uid, participants)
            val ownerEmail = DeliveryRoster.ownerAddress(uid, groupData)
            val member = if (ownerEmail == null) {
                runCatching { groupRef.collection("members").document(uid).get(com.google.firebase.firestore.Source.SERVER).await() }
                    .getOrNull()
            } else null
            val address = ownerEmail
                ?: DeliveryRoster.memberAddress(uid, member?.takeIf { it.exists() }?.data)
                ?: db.collection(CloudSchema.COLLECTION_USERS).document(uid)
                    .get(com.google.firebase.firestore.Source.SERVER).await().getString("email")
            resolved[uid] = DeliveryRoster.usable(address)
        }
        return resolved
    }

    override suspend fun validateRecipients(groupId: String?, recipientUids: List<String>) {
        if (recipientUids.isNotEmpty()) addresses(groupId, recipientUids)
    }

    private suspend fun download(path: String, limit: Long): ByteArray {
        require(!path.contains("..")) { "Invalid ciphertext path." }
        if (!path.startsWith("drive:")) return storage.reference.child(path).getBytes(limit).await()
        require(isValidDriveCiphertextPath(path)) { "Invalid Drive ciphertext path." }
        val uid = auth.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
        return auth.drive.download(uid, path.removePrefix("drive:"), limit)
    }

    // Only the Drive owner can remove a delivery. Confirm receipt cleanup against the server,
    // never a stale offline cache, and only consider files this app created for this account.
    suspend fun collectDeliveredFiles(uid: String, deletedGroupId: String? = null) = auth.drive.withDeliveryLock {
        check(auth.currentUidOrNull() == uid)
        val listing = auth.drive.deliveriesWithServerTime(uid)
        collectOrphanedDriveDeliveries(
            deliveries = listing.entries,
            currentUid = uid,
            nowEpochMs = listing.serverNowEpochMs ?: System.currentTimeMillis(),
            liveStoragePaths = { folder ->
                val pending = runCatching {
                    db.collection(folder).whereEqualTo("creatorUid", uid).get(Source.SERVER).await()
                }.getOrNull()
                if (pending == null) {
                    if (deletedGroupId != null && folder.startsWith("groups/$deletedGroupId/")) {
                        emptySet()
                    } else {
                        null
                    }
                } else if (pending.metadata.hasPendingWrites() || pending.metadata.isFromCache) {
                    null
                } else {
                    pending.documents.flatMap {
                        listOfNotNull(it.getString("ciphertextStoragePath"), it.getString("ciphertextPath"))
                    }.toSet()
                }
            },
            delete = {
                check(auth.currentUidOrNull() == uid)
                auth.drive.delete(uid, it)
            },
        )
    }

    override suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>) {
        val addressesByGroup = messages.groupBy { it.groupId }.mapValues { (groupId, records) ->
            addresses(groupId, records.map { it.recipientUid })
        }
        for (chunk in messages.chunked(BATCH_CHUNK_SIZE)) {
            for (msg in chunk) {
                val payload = remoteEncryptedMessagePayload(msg)

                val docRef = if (msg.groupId != null && msg.scope != CloudDatabaseScope.PUBLIC) {
                    db.collection(CloudSchema.COLLECTION_GROUPS)
                        .document(msg.groupId)
                        .collection(CloudSchema.SUBCOLLECTION_MESSAGES)
                        .document(msg.recordId)
                } else {
                    db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
                        .document(msg.recordId)
                }
                val recipientAddress = addressesByGroup.getValue(msg.groupId).getValue(msg.recipientUid)
                auth.drive.deliver(
                    uid = msg.senderUid,
                    addresses = setOf(recipientAddress),
                    ciphertext = msg.ciphertext,
                    documentPath = docRef.path,
                    publish = { path ->
                        payload["ciphertextStoragePath"] = path
                        docRef.set(payload, SetOptions.merge()).await()
                    },
                    reconcilePublication = { path ->
                        val snapshot = docRef.get(com.google.firebase.firestore.Source.SERVER).await()
                        snapshot.exists() && snapshot.getString("ciphertextStoragePath") == path
                    },
                )
            }
        }
    }

    override suspend fun uploadVideoEnvelope(record: RemoteVideoEnvelopeRecord, ciphertext: ByteArray) {
        val payload = remoteVideoEnvelopePayload(record)
        val doc = db.collection(CloudSchema.COLLECTION_GROUPS)
            .document(record.groupId)
            .collection(CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES)
            .document(record.envelopeId)
        val recipientAddresses = addresses(record.groupId, record.recipientUids).values.toSet()
        auth.drive.deliver(
            uid = record.senderUid,
            addresses = recipientAddresses,
            ciphertext = ciphertext,
            documentPath = doc.path,
            publish = { path ->
                payload["ciphertextStoragePath"] = path
                doc.set(payload, SetOptions.merge()).await()
            },
            reconcilePublication = { path ->
                val snapshot = doc.get(com.google.firebase.firestore.Source.SERVER).await()
                snapshot.exists() && snapshot.getString("ciphertextStoragePath") == path
            },
        )
    }

    private data class ScanItems<T>(
        val items: List<T>,
        val failures: List<Throwable> = emptyList(),
        val cleanable: List<Triple<CloudDatabaseScope, String?, String>> = emptyList(),
    )

    private suspend fun <T> captureScan(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private suspend fun scanAddressedMessages(
        collection: com.google.firebase.firestore.CollectionReference,
        recipientUid: String,
        scope: CloudDatabaseScope,
        groupId: (com.google.firebase.firestore.DocumentSnapshot) -> String?,
        budget: InboxDownloadBudget,
        localKeyFingerprints: Set<String>,
        skipRecordIds: Set<String>,
        processedRecordIds: Set<String>,
    ): ScanItems<RemoteEncryptedMessage> = coroutineScope {
        val queries = RECIPIENT_QUERY_FIELDS.map { field ->
            async { captureScan { collection.whereEqualTo(field, recipientUid).get(com.google.firebase.firestore.Source.SERVER).await() } }
        }.awaitAll()
        val documents = queries.mapNotNull { it.getOrNull() }
            .flatMap { it.documents }
            .distinctBy { it.reference.path }
            .filterNot { doc ->
                if (doc.id in skipRecordIds) {
                    true
                } else {
                    val docFingerprint = (doc.data?.get(RECIPIENT_KEY_FINGERPRINT_FIELD) as? String)?.trim()
                    !docFingerprint.isNullOrBlank() &&
                        localKeyFingerprints.isNotEmpty() &&
                        docFingerprint !in localKeyFingerprints
                }
            }
        val batch = scanAddressedDocumentBatch(
            documents = documents,
            recordId = { it.id },
            scope = scope,
            groupId = groupId,
            processedRecordIds = processedRecordIds,
            parseAndDownload = { doc, resolvedGroupId ->
                parseMessageDoc(doc, resolvedGroupId, scope, budget)
            },
        )
        ScanItems(
            items = batch.items,
            failures = queries.mapNotNull { it.exceptionOrNull() } + batch.failures,
            cleanable = batch.cleanable,
        )
    }

    override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult =
        scanInboxForDevice(
            groups = groups,
            recipientUid = recipientUid,
            localKeyFingerprints = emptySet(),
            skipRecordIds = emptySet(),
            processedRecordIds = emptySet(),
        )

    override suspend fun scanInboxForDevice(
        groups: List<FlashGroup>,
        recipientUid: String,
        localKeyFingerprints: Set<String>,
        skipRecordIds: Set<String>,
        processedRecordIds: Set<String>,
    ): RemoteInboxScanResult =
        coroutineScope {
            val budget = InboxDownloadBudget()
            val eligibleGroups = groups.filter { it.hasCloudGroupDocument() }
            val groupScans = eligibleGroups.map { group ->
                async {
                    val scope = if (group.isOwned) CloudDatabaseScope.PRIVATE else CloudDatabaseScope.SHARED
                    val groupRef = db.collection(CloudSchema.COLLECTION_GROUPS).document(group.id)
                    val server = com.google.firebase.firestore.Source.SERVER

                    val messagesDeferred = async {
                        scanAddressedMessages(
                            collection = groupRef.collection(CloudSchema.SUBCOLLECTION_MESSAGES),
                            recipientUid = recipientUid,
                            scope = scope,
                            groupId = { group.id },
                            budget = budget,
                            localKeyFingerprints = localKeyFingerprints,
                            skipRecordIds = skipRecordIds,
                            processedRecordIds = processedRecordIds,
                        )
                    }
                    val envelopesDeferred = async {
                        val queryResult = captureScan {
                            groupRef.collection(CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES).get(server).await()
                        }
                        val snap = queryResult.getOrNull()
                        if (snap == null) {
                            ScanItems(emptyList(), listOfNotNull(queryResult.exceptionOrNull()))
                        } else {
                            val now = System.currentTimeMillis()
                            val items = ArrayList<RemoteVideoEnvelopeRecord>(snap.documents.size)
                            val docFailures = ArrayList<Throwable>()
                            for (doc in snap.documents) {
                                val parsed = captureScan {
                                    parseVideoEnvelopeDocData(
                                        envelopeId = doc.id,
                                        groupId = group.id,
                                        scope = scope,
                                        data = doc.data.orEmpty(),
                                        nowEpochMs = now,
                                    )
                                }
                                parsed.getOrNull()?.let(items::add)
                                parsed.exceptionOrNull()?.let(docFailures::add)
                            }
                            ScanItems(items, docFailures)
                        }
                    }
                    val receiptsDeferred = async {
                        val queryResult = captureScan {
                            groupRef.collection(CloudSchema.SUBCOLLECTION_VIDEO_RECEIPTS).get(server).await()
                        }
                        val snap = queryResult.getOrNull()
                        if (snap == null) {
                            ScanItems(emptyList(), listOfNotNull(queryResult.exceptionOrNull()))
                        } else {
                            val items = ArrayList<RemoteVideoReceiptRecord>(snap.documents.size)
                            val docFailures = ArrayList<Throwable>()
                            for (doc in snap.documents) {
                                val parsed = captureScan {
                                    parseVideoReceiptDocData(
                                        receiptId = doc.id,
                                        groupId = group.id,
                                        scope = scope,
                                        data = doc.data.orEmpty(),
                                    )
                                }
                                parsed.getOrNull()?.let(items::add)
                                parsed.exceptionOrNull()?.let(docFailures::add)
                            }
                            ScanItems(items, docFailures)
                        }
                    }
                    Triple(messagesDeferred.await(), envelopesDeferred.await(), receiptsDeferred.await())
                }
            }

            val publicMessagesDeferred = async {
                scanAddressedMessages(
                    collection = db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES),
                    recipientUid = recipientUid,
                    scope = CloudDatabaseScope.PUBLIC,
                    groupId = { doc -> doc.data?.get("groupId") as? String },
                    budget = budget,
                    localKeyFingerprints = localKeyFingerprints,
                    skipRecordIds = skipRecordIds,
                    processedRecordIds = processedRecordIds,
                )
            }

            val groupResults = groupScans.awaitAll()
            val collectedMessages = ArrayList<RemoteEncryptedMessage>()
            val collectedEnvelopes = ArrayList<RemoteVideoEnvelopeRecord>()
            val collectedReceipts = ArrayList<RemoteVideoReceiptRecord>()
            val cleanableMessages = ArrayList<Triple<CloudDatabaseScope, String?, String>>()
            val failures = ArrayList<Throwable>()
            for ((messages, envelopes, receipts) in groupResults) {
                collectedMessages.addAll(messages.items)
                collectedEnvelopes.addAll(envelopes.items)
                collectedReceipts.addAll(receipts.items)
                cleanableMessages.addAll(messages.cleanable)
                failures.addAll(messages.failures + envelopes.failures + receipts.failures)
            }
            val publicMessages = publicMessagesDeferred.await()
            collectedMessages.addAll(publicMessages.items)
            cleanableMessages.addAll(publicMessages.cleanable)
            failures.addAll(publicMessages.failures)

            RemoteInboxScanResult(
                messages = collectedMessages,
                videoEnvelopeHeaders = collectedEnvelopes,
                videoReceipts = collectedReceipts,
                failures = failures,
                downloadBudget = budget,
                cleanableMessages = cleanableMessages,
            )
        }

    override suspend fun downloadVideoEnvelopeCiphertext(
        groupId: String,
        envelopeId: String,
        downloadBudget: InboxDownloadBudget?,
    ): ByteArray? {
        val snapshot = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
            .collection(CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES).document(envelopeId)
            .get(com.google.firebase.firestore.Source.SERVER).await()
        if (!snapshot.exists()) return null
        val data = snapshot.data.orEmpty()
        val path = resolveValidatedVideoCiphertextPath(
            ciphertextStoragePath = data["ciphertextStoragePath"] as? String,
            ciphertextPath = data["ciphertextPath"] as? String,
            groupId = groupId,
            envelopeId = envelopeId,
            allowDefaultLegacyFallback = true,
        ) ?: return null
        return (downloadBudget ?: InboxDownloadBudget()).withDownload(MAX_VIDEO_DOWNLOAD_BYTES) {
            download(path, MAX_VIDEO_DOWNLOAD_BYTES)
        }
    }

    override suspend fun saveVideoReceipts(receipts: List<RemoteVideoReceiptRecord>) {
        fun reference(receipt: RemoteVideoReceiptRecord) = db.collection(CloudSchema.COLLECTION_GROUPS)
            .document(receipt.groupId)
            .collection(CloudSchema.SUBCOLLECTION_VIDEO_RECEIPTS)
            .document(receipt.receiptId)

        persistVideoReceiptBatches(
            receipts = receipts,
            exists = { receipt ->
                val document = reference(receipt).get(Source.SERVER).await()
                if (!document.exists()) {
                    false
                } else {
                    val envelopeId = document.getString("envelopeId")
                        ?: document.getString(CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue)
                    check(envelopeId == receipt.envelopeId) { "Conflicting video receipt reference." }
                    true
                }
            },
            writeBatch = { chunk ->
                val batch = db.batch()
                for (receipt in chunk) {
                    batch.set(reference(receipt), remoteVideoReceiptPayload(receipt), SetOptions.merge())
                }
                batch.commit().await()
            },
        )
    }

    private suspend fun authorizedPublicMessageExists(messageId: String, currentUid: String): Boolean {
        val collection = db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
        val filterFields = RECIPIENT_QUERY_FIELDS + "creatorUid"
        for (field in filterFields) {
            val snap = collection
                .whereEqualTo(FieldPath.documentId(), messageId)
                .whereEqualTo(field, currentUid)
                .limit(1)
                .get(Source.SERVER)
                .await()
            if (snap.documents.isNotEmpty()) return true
        }
        return false
    }

    override suspend fun deleteMessages(
        scope: CloudDatabaseScope,
        groupId: String?,
        recordIds: List<String>,
    ): Int = coroutineScope {
        val currentUid = auth.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
        fun docRefFor(id: String) = if (groupId != null && scope != CloudDatabaseScope.PUBLIC) {
            db.collection(CloudSchema.COLLECTION_GROUPS)
                .document(groupId)
                .collection(CloudSchema.SUBCOLLECTION_MESSAGES)
                .document(id)
        } else {
            db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES).document(id)
        }

        var deleted = 0
        for (chunk in recordIds.chunked(BATCH_CHUNK_SIZE)) {
            deleted += deleteMessageChunk(
                scope = scope,
                groupId = groupId,
                recordIds = chunk,
                currentUid = currentUid,
                fetchDoc = { id ->
                    val snap = docRefFor(id).get(Source.SERVER).await()
                    if (!snap.exists()) null else snap.data.orEmpty()
                },
                confirmStillExists = { id ->
                    if (groupId != null && scope != CloudDatabaseScope.PUBLIC) {
                        docRefFor(id).get(Source.SERVER).await().exists()
                    } else {
                        authorizedPublicMessageExists(id, currentUid)
                    }
                },
                deleteLegacyStorage = { pointer ->
                    try {
                        storage.reference.child(pointer).delete().await()
                    } catch (error: StorageException) {
                        if (error.errorCode != StorageException.ERROR_OBJECT_NOT_FOUND) throw error
                    }
                },
                commitBatchDelete = { ids ->
                    val batch = db.batch()
                    for (id in ids) batch.delete(docRefFor(id))
                    batch.commit().await()
                },
                deleteSingleDoc = { id ->
                    docRefFor(id).delete().await()
                },
            )
        }
        deleted
    }

    override suspend fun deleteVideoEnvelope(
        scope: CloudDatabaseScope,
        groupId: String,
        envelopeId: String,
    ): Boolean {
        // This method is called only after the signed manifest has a complete receipt set.
        // The retried receipt trigger performs the authoritative parent-first Firestore and
        // legacy Storage cleanup; direct clients cannot delete a shared envelope early.
        return true
    }

    override suspend fun scanFlushableHeaders(
        groups: List<FlashGroup>,
        currentUserUid: String,
    ): List<FlushableServerRecord> = coroutineScope {
        val eligibleGroups = groups.filter { it.hasCloudGroupDocument() }
        val groupDeferreds = eligibleGroups.map { group ->
            async {
                val scope = if (group.isOwned) CloudDatabaseScope.PRIVATE else CloudDatabaseScope.SHARED
                val groupRef = db.collection(CloudSchema.COLLECTION_GROUPS).document(group.id)
                val msgSnap = groupRef.collection(CloudSchema.SUBCOLLECTION_MESSAGES)
                    .get(com.google.firebase.firestore.Source.SERVER).await()
                msgSnap.documents.map { doc ->
                    flushableHeader(recordId = doc.id, scope = scope, groupId = group.id, field = doc::get)
                }
            }
        }
        val publicDeferred = async {
            val queryFields = RECIPIENT_QUERY_FIELDS + "creatorUid"
            val snapshots = queryFields.map { field ->
                db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
                    .whereEqualTo(field, currentUserUid)
                    .get(com.google.firebase.firestore.Source.SERVER)
                    .await()
            }
            snapshots.flatMap { it.documents }.distinctBy { it.reference.path }.map { doc ->
                flushableHeader(
                    recordId = doc.id,
                    scope = CloudDatabaseScope.PUBLIC,
                    groupId = doc.data?.get("groupId") as? String,
                    field = doc::get,
                )
            }
        }
        val headers = ArrayList<FlushableServerRecord>()
        for (groupHeaders in groupDeferreds.awaitAll()) {
            headers.addAll(groupHeaders)
        }
        headers.addAll(publicDeferred.await())
        headers
    }

    private suspend fun parseMessageDoc(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        groupId: String?,
        scope: CloudDatabaseScope,
        budget: InboxDownloadBudget,
    ): RemoteEncryptedMessage? {
        val data = doc.data.orEmpty()
        val senderSigning = readBinaryField(
            data[CloudSchema.MessageKey.SENDER_SIGNING_KEY.rawValue],
            data["senderSigningKeyBase64"],
        ) ?: return null
        val ephemeral = readBinaryField(data[CloudSchema.MessageKey.MEDIA.rawValue]) ?: return null
        val signature = readBinaryField(data[CloudSchema.MessageKey.SIGNATURE.rawValue]) ?: return null
        val storagePath = resolveValidatedMessageCiphertextPath(
            ciphertextStoragePath = data["ciphertextStoragePath"] as? String,
            ciphertextPath = data["ciphertextPath"] as? String,
            scope = scope,
            groupId = groupId,
            messageId = doc.id,
        ) ?: return null
        val recipientRecordName = (data[CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue] as? String)
            ?.takeIf { it.isNotBlank() }
        val recipientUidField = (data[LEGACY_RECIPIENT_UID_FIELD] as? String)
            ?.takeIf { it.isNotBlank() }
        if (recipientRecordName != null && recipientUidField != null && recipientRecordName != recipientUidField) {
            return null
        }
        val recipientUid = recipientUidField ?: recipientRecordName ?: return null
        // Parse mediaType BEFORE downloading so legacy `movie-*` and VIDEO messages use the full 64 MiB+overhead cap (F061).
        val mediaType = runCatching {
            CaptureMediaType.valueOf((data["mediaType"] as? String) ?: CaptureMediaType.PHOTO.name)
        }.getOrDefault(CaptureMediaType.PHOTO)
        val downloadLimit = messageDownloadLimitBytes(doc.id, mediaType)
        val ciphertext = budget.withDownload(downloadLimit) {
            download(storagePath, downloadLimit)
        }

        return RemoteEncryptedMessage(
            recordId = doc.id,
            groupId = groupId,
            scope = scope,
            senderUid = (data["creatorUid"] as? String).orEmpty(),
            recipientUid = recipientUid,
            mediaType = mediaType,
            notificationTitle = (data[CloudSchema.MessageKey.NOTIFICATION.rawValue] as? String).orEmpty(),
            senderSigningPublicKey = senderSigning,
            ephemeralPublicKey = ephemeral,
            ciphertext = ciphertext,
            signature = signature,
            createdAtEpochMs = (data["createdAtEpochMs"] as? Number)?.toLong() ?: System.currentTimeMillis(),
            recipientKeyFingerprint = (data[RECIPIENT_KEY_FINGERPRINT_FIELD] as? String)?.takeIf { it.isNotBlank() },
        )
    }

    companion object {
        private const val BATCH_CHUNK_SIZE = 50
        internal const val MAX_MEDIA_DOWNLOAD_BYTES: Long = 50L * 1024L * 1024L
        internal const val MAX_PHOTO_UPLOAD_PLAINTEXT_BYTES: Long =
            MAX_MEDIA_DOWNLOAD_BYTES - PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES.toLong()
        internal const val MAX_VIDEO_DOWNLOAD_BYTES: Long =
            VideoEnvelopeCodec.MAX_VIDEO_BYTES.toLong() + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES.toLong()
        internal const val VIDEO_ENVELOPE_TTL_MS: Long = 30L * 86_400_000L
        private const val LEGACY_RECIPIENT_UID_FIELD = "recipientUid"
        internal const val RECIPIENT_KEY_FINGERPRINT_FIELD = "recipientKeyFingerprint"
        private val DRIVE_CIPHERTEXT_PATH_REGEX = Regex("^drive:[A-Za-z0-9_-]{1,200}$")
        internal val RECIPIENT_QUERY_FIELDS = listOf(
            CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue,
            LEGACY_RECIPIENT_UID_FIELD,
        )

        internal fun messageDownloadLimitBytes(recordId: String, mediaType: CaptureMediaType): Long =
            if (mediaType == CaptureMediaType.VIDEO || recordId.startsWith(MessageRoutingHelper.LEGACY_MOVIE_PREFIX)) {
                MAX_VIDEO_DOWNLOAD_BYTES
            } else {
                MAX_MEDIA_DOWNLOAD_BYTES
            }

        internal data class AddressedBatchResult<T>(
            val items: List<T>,
            val cleanable: List<Triple<CloudDatabaseScope, String?, String>>,
            val failures: List<Throwable>,
        )

        /**
         * Processes addressed message documents while skipping ciphertext downloads for any record already in
         * [processedRecordIds] and routing terminal missing/oversized Drive blobs directly to [AddressedBatchResult.cleanable]
         * without failing the inbox sync pass (F061, F064).
         */
        internal suspend fun <D, T> scanAddressedDocumentBatch(
            documents: List<D>,
            recordId: (D) -> String,
            scope: CloudDatabaseScope,
            groupId: (D) -> String?,
            processedRecordIds: Set<String>,
            parseAndDownload: suspend (D, String?) -> T?,
        ): AddressedBatchResult<T> = coroutineScope {
            val cleanable = ArrayList<Triple<CloudDatabaseScope, String?, String>>()
            val toDownload = ArrayList<D>()
            for (doc in documents) {
                val id = recordId(doc)
                if (id in processedRecordIds) {
                    cleanable.add(Triple(scope, groupId(doc), id))
                } else {
                    toDownload.add(doc)
                }
            }
            val outcomes = toDownload.map { doc ->
                val id = recordId(doc)
                val gid = groupId(doc)
                async {
                    try {
                        Triple(parseAndDownload(doc, gid), null as Throwable?, null as Triple<CloudDatabaseScope, String?, String>?)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: DriveFileNotFoundException) {
                        Triple(null, null, Triple(scope, gid, id))
                    } catch (_: DriveFileTooLargeException) {
                        Triple(null, null, Triple(scope, gid, id))
                    } catch (error: Throwable) {
                        Triple(null, error, null)
                    }
                }
            }.awaitAll()
            val items = ArrayList<T>(outcomes.size)
            val failures = ArrayList<Throwable>()
            for ((item, err, terminalCleanable) in outcomes) {
                if (item != null) items.add(item)
                if (err != null) failures.add(err)
                if (terminalCleanable != null) cleanable.add(terminalCleanable)
            }
            AddressedBatchResult(items = items, cleanable = cleanable, failures = failures)
        }

        internal fun isValidDriveCiphertextPath(path: String): Boolean =
            DRIVE_CIPHERTEXT_PATH_REGEX.matches(path)

        internal fun isValidMessageCiphertextPath(
            path: String,
            scope: CloudDatabaseScope,
            groupId: String?,
            messageId: String,
        ): Boolean {
            if (isValidDriveCiphertextPath(path)) return true
            if (path.contains("..") || messageId.isBlank() || '/' in messageId || ".." in messageId) return false
            val expectedPrefix = if (scope == CloudDatabaseScope.PUBLIC) {
                "groups/public/messages/$messageId/"
            } else {
                val gid = groupId?.takeIf(CloudSchema::isValidGroupId) ?: return false
                "groups/$gid/messages/$messageId/"
            }
            if (!path.startsWith(expectedPrefix)) return false
            val leaf = path.removePrefix(expectedPrefix)
            return leaf.isNotEmpty() && '/' !in leaf
        }

        internal fun isValidVideoEnvelopeCiphertextPath(
            path: String,
            groupId: String,
            envelopeId: String,
        ): Boolean {
            if (isValidDriveCiphertextPath(path)) return true
            if (path.contains("..") || !CloudSchema.isValidGroupId(groupId) ||
                envelopeId.isBlank() || '/' in envelopeId || ".." in envelopeId
            ) {
                return false
            }
            if (path == "groups/$groupId/videoEnvelopes/$envelopeId.bin") return true
            val prefix = "groups/$groupId/video-envelopes/$envelopeId/"
            if (!path.startsWith(prefix)) return false
            val leaf = path.removePrefix(prefix)
            return leaf.isNotEmpty() && '/' !in leaf
        }

        internal fun resolveValidatedMessageCiphertextPath(
            ciphertextStoragePath: String?,
            ciphertextPath: String?,
            scope: CloudDatabaseScope,
            groupId: String?,
            messageId: String,
        ): String? {
            val primary = ciphertextStoragePath?.takeIf { it.isNotBlank() }
            val fallback = ciphertextPath?.takeIf { it.isNotBlank() }
            if (primary != null && fallback != null && primary != fallback) return null
            val candidate = primary ?: fallback ?: return null
            return candidate.takeIf { isValidMessageCiphertextPath(it, scope, groupId, messageId) }
        }

        internal fun resolveValidatedVideoCiphertextPath(
            ciphertextStoragePath: String?,
            ciphertextPath: String?,
            groupId: String,
            envelopeId: String,
            allowDefaultLegacyFallback: Boolean = false,
        ): String? {
            val primary = ciphertextStoragePath?.takeIf { it.isNotBlank() }
            val fallback = ciphertextPath?.takeIf { it.isNotBlank() }
            if (primary != null && fallback != null && primary != fallback) return null
            val candidate = primary ?: fallback
            if (candidate == null) {
                return if (allowDefaultLegacyFallback && CloudSchema.isValidGroupId(groupId)) {
                    CloudSchema.videoEnvelopeStoragePath(groupId, envelopeId)
                } else {
                    null
                }
            }
            return candidate.takeIf { isValidVideoEnvelopeCiphertextPath(it, groupId, envelopeId) }
        }

        internal fun readBinaryField(primary: Any?, base64Fallback: Any? = null): ByteArray? {
            when (primary) {
                is Blob -> return primary.toBytes()
                is ByteArray -> return primary.copyOf()
                is String -> {
                    val trimmed = primary.trim()
                    if (trimmed.isNotEmpty()) {
                        runCatching { Base64.getDecoder().decode(trimmed) }
                            .getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { return it }
                    }
                }
            }
            val fallbackStr = (base64Fallback as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching { Base64.getDecoder().decode(fallbackStr) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }

        internal fun parseVideoEnvelopeDocData(
            envelopeId: String,
            groupId: String,
            scope: CloudDatabaseScope,
            data: Map<String, Any?>,
            nowEpochMs: Long = System.currentTimeMillis(),
        ): RemoteVideoEnvelopeRecord? {
            val manifest = readBinaryField(
                data[CloudSchema.MessageKey.VIDEO_MANIFEST.rawValue],
                data["videoManifestBase64"],
            ) ?: return null
            val signature = readBinaryField(
                data[CloudSchema.MessageKey.MANIFEST_SIGNATURE.rawValue],
                data["manifestSignatureBase64"],
            ) ?: return null
            return RemoteVideoEnvelopeRecord(
                envelopeId = envelopeId,
                groupId = groupId,
                scope = scope,
                senderUid = (data["creatorUid"] as? String).orEmpty(),
                manifestBytes = manifest,
                manifestSignature = signature,
                createdAtEpochMs = (data["createdAtEpochMs"] as? Number)?.toLong() ?: nowEpochMs,
            )
        }

        internal fun parseVideoReceiptDocData(
            receiptId: String,
            groupId: String,
            scope: CloudDatabaseScope,
            data: Map<String, Any?>,
        ): RemoteVideoReceiptRecord? {
            val envId = (data[CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue] as? String)?.takeIf { it.isNotBlank() }
                ?: (data["envelopeId"] as? String)?.takeIf { it.isNotBlank() }
                ?: return null
            return RemoteVideoReceiptRecord(
                receiptId = receiptId,
                envelopeId = envId,
                groupId = groupId,
                scope = scope,
                createdAtEpochMs = (data["createdAtEpochMs"] as? Number)?.toLong() ?: 0L,
            )
        }

        internal fun remoteEncryptedMessagePayload(
            msg: RemoteEncryptedMessage,
            ciphertextStoragePath: String? = null,
        ): HashMap<String, Any?> = hashMapOf<String, Any?>(
            "recordId" to msg.recordId,
            "recordType" to CloudRecordType.MESSAGE,
            "groupId" to msg.groupId,
            "creatorUid" to msg.senderUid,
            LEGACY_RECIPIENT_UID_FIELD to msg.recipientUid,
            CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue to msg.recipientUid,
            CloudSchema.MessageKey.NOTIFICATION.rawValue to msg.notificationTitle,
            CloudSchema.MessageKey.SENDER_SIGNING_KEY.rawValue to Blob.fromBytes(msg.senderSigningPublicKey),
            CloudSchema.MessageKey.MEDIA.rawValue to Blob.fromBytes(msg.ephemeralPublicKey),
            CloudSchema.MessageKey.SIGNATURE.rawValue to Blob.fromBytes(msg.signature),
            "mediaType" to msg.mediaType.name,
            "createdAtEpochMs" to msg.createdAtEpochMs,
        ).apply {
            if (!msg.recipientKeyFingerprint.isNullOrBlank()) {
                put(RECIPIENT_KEY_FINGERPRINT_FIELD, msg.recipientKeyFingerprint)
            }
            if (!ciphertextStoragePath.isNullOrBlank()) {
                put("ciphertextStoragePath", ciphertextStoragePath)
            }
        }

        internal fun remoteVideoEnvelopePayload(
            record: RemoteVideoEnvelopeRecord,
            ciphertextStoragePath: String? = null,
        ): HashMap<String, Any?> = hashMapOf<String, Any?>(
            "envelopeId" to record.envelopeId,
            "recordType" to CloudRecordType.VIDEO_ENVELOPE,
            "groupId" to record.groupId,
            "creatorUid" to record.senderUid,
            CloudSchema.MessageKey.VIDEO_MANIFEST.rawValue to Blob.fromBytes(record.manifestBytes),
            CloudSchema.MessageKey.MANIFEST_SIGNATURE.rawValue to Blob.fromBytes(record.manifestSignature),
            "recipientUids" to record.recipientUids,
            "expectedReceiptHashes" to record.expectedReceiptHashes,
            "version" to 1,
            "createdAtEpochMs" to record.createdAtEpochMs,
            "expiresAt" to Timestamp(Date(record.createdAtEpochMs + VIDEO_ENVELOPE_TTL_MS)),
        ).apply {
            if (!ciphertextStoragePath.isNullOrBlank()) {
                put("ciphertextStoragePath", ciphertextStoragePath)
            }
        }

        private enum class DeletePrepOutcome {
            ALREADY_DELETED,
            SKIP_PROTECTED_OR_FAILED,
            READY_FOR_FIRESTORE_DELETE,
        }

        private fun isFirestoreCode(error: Throwable, code: FirebaseFirestoreException.Code): Boolean =
            error is FirebaseFirestoreException && error.code == code

        /**
         * Idempotently cleans up one chunk of message records:
         * - Already-deleted documents (either `!exists` or `PERMISSION_DENIED`/`NOT_FOUND` confirmed
         *   absent via an authorized query) count as deleted without attempting unauthorized Storage
         *   or Firestore deletes.
         * - Out-of-scope legacy Storage pointers are skipped (never passed to Storage delete) so a
         *   poisoned record can still be deleted from Firestore.
         * - Individual delete races where a document vanishes between read and delete are confirmed
         *   absent and counted as deleted.
         */
        internal suspend fun deleteMessageChunk(
            scope: CloudDatabaseScope,
            groupId: String?,
            recordIds: List<String>,
            currentUid: String,
            fetchDoc: suspend (id: String) -> Map<String, Any?>?,
            confirmStillExists: suspend (id: String) -> Boolean,
            deleteLegacyStorage: suspend (pointer: String) -> Unit,
            commitBatchDelete: suspend (ids: List<String>) -> Unit,
            deleteSingleDoc: suspend (id: String) -> Unit,
        ): Int = coroutineScope {
            val prepared = recordIds.map { id ->
                async {
                    try {
                        val data = try {
                            fetchDoc(id)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            if (isFirestoreCode(error, FirebaseFirestoreException.Code.NOT_FOUND)) {
                                return@async id to DeletePrepOutcome.ALREADY_DELETED
                            }
                            if (isFirestoreCode(error, FirebaseFirestoreException.Code.PERMISSION_DENIED)) {
                                val stillExists = try {
                                    confirmStillExists(id)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Throwable) {
                                    true
                                }
                                return@async id to if (!stillExists) {
                                    DeletePrepOutcome.ALREADY_DELETED
                                } else {
                                    DeletePrepOutcome.SKIP_PROTECTED_OR_FAILED
                                }
                            }
                            return@async id to DeletePrepOutcome.SKIP_PROTECTED_OR_FAILED
                        }

                        if (data == null) {
                            return@async id to DeletePrepOutcome.ALREADY_DELETED
                        }

                        val recipientUid = (data[CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue] as? String)
                            ?: (data[LEGACY_RECIPIENT_UID_FIELD] as? String)
                        if (id.startsWith(MessageRoutingHelper.LEGACY_MOVIE_PREFIX) &&
                            recipientUid != currentUid
                        ) {
                            return@async id to DeletePrepOutcome.SKIP_PROTECTED_OR_FAILED
                        }

                        val rawStoragePath = (data["ciphertextStoragePath"] as? String)?.takeIf { it.isNotBlank() }
                        val rawLegacyPath = (data["ciphertextPath"] as? String)?.takeIf { it.isNotBlank() }
                        val pointerToDelete: String? = if (rawStoragePath == null && rawLegacyPath == null) {
                            val fallback = CloudSchema.messageAssetStoragePath(groupId ?: "public", id, "ciphertext")
                            fallback.takeIf { isValidMessageCiphertextPath(it, scope, groupId, id) }
                        } else {
                            resolveValidatedMessageCiphertextPath(
                                ciphertextStoragePath = rawStoragePath,
                                ciphertextPath = rawLegacyPath,
                                scope = scope,
                                groupId = groupId,
                                messageId = id,
                            )?.takeUnless { it.startsWith("drive:") }
                        }
                        if (pointerToDelete != null) {
                            deleteLegacyStorage(pointerToDelete)
                        }
                        id to DeletePrepOutcome.READY_FOR_FIRESTORE_DELETE
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        id to DeletePrepOutcome.SKIP_PROTECTED_OR_FAILED
                    }
                }
            }.awaitAll()

            var deleted = prepared.count { it.second == DeletePrepOutcome.ALREADY_DELETED }
            val readyIds = prepared.filter { it.second == DeletePrepOutcome.READY_FOR_FIRESTORE_DELETE }.map { it.first }
            if (readyIds.isEmpty()) return@coroutineScope deleted

            val batchOk = try {
                commitBatchDelete(readyIds)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (batchOk) {
                deleted += readyIds.size
            } else {
                for (id in readyIds) {
                    val singleDeleted = try {
                        deleteSingleDoc(id)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        when {
                            isFirestoreCode(error, FirebaseFirestoreException.Code.NOT_FOUND) -> true
                            isFirestoreCode(error, FirebaseFirestoreException.Code.PERMISSION_DENIED) -> {
                                try {
                                    !confirmStillExists(id)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Throwable) {
                                    false
                                }
                            }
                            else -> false
                        }
                    }
                    if (singleDeleted) deleted += 1
                }
            }
            deleted
        }

        /**
         * Maps one scanned message document to its flush header. Records written before
         * `recipientRecordName` existed carry only the legacy `recipientUid` field.
         */
        internal fun flushableHeader(
            recordId: String,
            scope: CloudDatabaseScope,
            groupId: String?,
            field: (String) -> Any?,
        ) = FlushableServerRecord(
            recordId = recordId,
            recordType = field("recordType") as? String ?: CloudRecordType.MESSAGE,
            scope = scope,
            groupId = groupId,
            createdAtEpochMs = (field("createdAtEpochMs") as? Number)?.toLong(),
            recipientUid = field(CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue) as? String
                ?: field(LEGACY_RECIPIENT_UID_FIELD) as? String,
            creatorUid = field("creatorUid") as? String,
        )
    }
}

/**
 * End-to-end encrypted messaging, shared group `VideoEnvelope` v1, push-coalesced atomic inbox,
 * and video-protected server flush implementation of [MessageRepository].
 *
 * 1:1 port of `apple/Flashpaper/Types/World/CloudKit/CKContainer+Messages.swift`:
 * - All-or-nothing recipient public key verification (never sends a partial group snapshot).
 * - Shared group `VideoEnvelope` v1 single-upload optimization when media is VIDEO, group is
 *   read-write, and every recipient advertises `videoEnvelopeVersion == 1`; automatic fallback
 *   to `"movie-*"`-prefixed per-recipient encrypted `Message` records otherwise.
 * - Single-flight push-coalesced inbox sync (`InboxRefreshCoordinator`) + 500-ID FIFO deduplication
 *   (`ProcessedMessageStore`) + atomic inbox persistence (`filesDir/inbox/<uid>/`).
 * - Fires [HapticCue.TAP] once per delivery batch when foregrounded (suppressed on retries & empty refreshes)
 *   and posts localized notifications (`"Photo from %s"` / `"Video from %s"` / `"%d New Taps"`) when backgrounded.
 * - Direct Firestore persistence of `VideoEnvelope` & `VideoReceipt` records and trusted,
 *   retried server cleanup once every expected receipt hash in the signed manifest is present.
 *   The in-memory backend mirrors the same delivery gate for local tests.
 * - Silent FCM push delivery triggered automatically by the Firestore `onDocumentCreated` Cloud Function.
 * - Manual flush & 6-hour throttled auto-flush unconditionally protecting `VideoEnvelope`,
 *   `VideoReceipt`, and legacy `"movie-*"` records.
 */
class CloudMessageRepository(
    private val dataStore: DataStore<Preferences>,
    private val rootDir: File,
    private val authRepository: GoogleAuthRepository,
    private val pkiRepository: CloudPkiRepository,
    private val groupsProvider: () -> List<FlashGroup>,
    private val peerPush: PeerPush? = null,
    private val hapticsEngine: HapticsEngine? = null,
    private val notificationHelper: NotificationHelper? = null,
    private val isAppInForeground: () -> Boolean = { true },
    private val context: Context? = null,
    private val remoteBackendOverride: RemoteMessageStoreBackend? = null,
    private val localFallbackBackend: InMemoryMessageStoreBackend = InMemoryMessageStoreBackend(),
    private val pkiCrypto: PublicKeyCryptography = PublicKeyCryptography(),
    private val videoEnvelopeCodec: VideoEnvelopeCodec = VideoEnvelopeCodec(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : MessageRepository {

    constructor(
        context: Context,
        authRepository: GoogleAuthRepository,
        pkiRepository: CloudPkiRepository,
        groupRepository: CloudGroupRepository,
        hapticsEngine: HapticsEngine? = null,
        notificationHelper: NotificationHelper? = null,
        isAppInForeground: () -> Boolean = { true },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        rootDir = context.applicationContext.filesDir,
        authRepository = authRepository,
        pkiRepository = pkiRepository,
        groupsProvider = { groupRepository.groups.value },
        hapticsEngine = hapticsEngine,
        notificationHelper = notificationHelper,
        isAppInForeground = isAppInForeground,
        context = context.applicationContext,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        scope = scope,
    )

    private data class InboxFileCacheKey(
        val filePath: String,
        val lastModifiedEpochMs: Long,
        val fileLength: Long,
    )

    private class TapFileRetention {
        var count: Int = 0
        var released: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { complete(Unit) }
    }

    private val repositoryScope: CoroutineScope = scope
    private val processedStore = ProcessedMessageStore(dataStore)
    private val siblingDeviceStore = ProcessedMessageStore(dataStore, keyName = SIBLING_DEVICE_KEY_NAME)
    private val refreshCoordinator = InboxRefreshCoordinator(scope)
    private val firestoreBackend: FirestoreMessageStoreBackend by lazy { FirestoreMessageStoreBackend(authRepository) }
    private val parsedInboxTapCache = ConcurrentHashMap<InboxFileCacheKey, InboxTap>()
    // Ephemeral in-memory tap -> group metadata for notification copy without ever writing IDs into EXIF/MP4.
    private val tapGroupNameById = ConcurrentHashMap<String, String>()
    private val tapGroupIdById = ConcurrentHashMap<String, String>()
    private val consumedTapIds = ConcurrentHashMap.newKeySet<String>()

    private val tapRetentionLock = Any()
    private val tapRetentions = HashMap<String, TapFileRetention>()

    private val autoFlushMutex = Mutex()
    private val autoFlushJobLock = Any()
    private var activeAutoFlushJob: Job? = null
    private val autoFlushPolicyVersion = AtomicLong(0L)

    override val supportsFileRetention: Boolean = true

    override fun retainLocalTapFile(tapId: String): () -> Unit {
        synchronized(tapRetentionLock) {
            val state = tapRetentions.getOrPut(tapId) { TapFileRetention() }
            if (state.count == 0) {
                state.released = CompletableDeferred()
            }
            state.count += 1
        }
        val releasedOnce = AtomicBoolean(false)
        return {
            if (releasedOnce.compareAndSet(false, true)) {
                synchronized(tapRetentionLock) {
                    val state = tapRetentions[tapId]
                    if (state != null) {
                        state.count = (state.count - 1).coerceAtLeast(0)
                        if (state.count == 0) {
                            state.released.complete(Unit)
                            tapRetentions.remove(tapId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitTapFileReleased(tapId: String) {
        while (true) {
            val gate = synchronized(tapRetentionLock) {
                tapRetentions[tapId]?.takeIf { it.count > 0 }?.released
            } ?: return
            gate.await()
        }
    }

    suspend fun clearSiblingDeviceCache(accountUid: String) {
        siblingDeviceStore.clear(accountUid)
    }

    @Volatile
    private var loadedInboxUid: String? = null

    @Volatile
    private var autoFlushPolicyAccountUid: String? =
        (authRepository.authState.value as? AuthState.SignedIn)?.user?.uid

    private val _inboxTaps = MutableStateFlow<List<InboxTap>>(emptyList())
    override val inboxTaps: StateFlow<List<InboxTap>> = _inboxTaps.asStateFlow()

    private val _isUploading = MutableStateFlow(false)
    override val isUploading: StateFlow<Boolean> = _isUploading.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    override val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val downloadingCloudMedia = MutableStateFlow(false)
    override val isDownloadingMedia = combine(
        downloadingCloudMedia, peerPush?.media?.isReceiving ?: flowOf(false),
    ) { cloud, peer -> cloud || peer }

    private val _autoFlushPolicy = MutableStateFlow(AutoFlushPolicy.OFF)
    val autoFlushPolicy: StateFlow<AutoFlushPolicy> = _autoFlushPolicy.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { error ->
                    if (error is java.io.IOException) emit(emptyPreferences()) else throw error
                }
                .collect { prefs ->
                    val uid = activeAutoFlushAccountUid()
                    _autoFlushPolicy.value = if (uid == null) {
                        AutoFlushPolicy.OFF
                    } else {
                        AutoFlushPolicy.fromRaw(prefs[autoFlushPolicyKey(uid)])
                    }
                }
        }
        scope.launch {
            var previousAccountUid: String? = null
            var observedAccount = false
            authRepository.authState.collect { state ->
                if (state is AuthState.Loading) return@collect
                val user = (state as? AuthState.SignedIn)?.user
                val nextUid = user?.uid
                val accountChanged = nextUid != previousAccountUid
                autoFlushPolicyAccountUid = nextUid
                if (accountChanged) {
                    previousAccountUid = nextUid
                    // On a slow start this account's inbox may already be loaded, and a flash viewed, before the
                    // first event arrives. Clearing then would bring the viewed flash back.
                    val loadedUid = loadedInboxUid
                    if (observedAccount || (loadedUid != null && loadedUid != nextUid)) {
                        loadedInboxUid = null
                        parsedInboxTapCache.clear()
                        tapGroupNameById.clear()
                        tapGroupIdById.clear()
                        consumedTapIds.clear()
                        _inboxTaps.value = emptyList()
                    }
                    notificationHelper?.reconcileInboxNotifications(emptyList(), alertNewArrival = false)
                }
                observedAccount = true
                if (user == null) {
                    _autoFlushPolicy.value = AutoFlushPolicy.OFF
                } else {
                    migrateAutoFlushPolicyIfNeeded(user.uid)
                    val policyVersion = autoFlushPolicyVersion.toLong()
                    val prefs = safeReadPreferences()
                    if (authRepository.currentUidOrNull() != user.uid) return@collect
                    // The user may have picked another policy during a slow read. Don't show the old one again.
                    if (autoFlushPolicyVersion.toLong() == policyVersion) {
                        _autoFlushPolicy.value = AutoFlushPolicy.fromRaw(prefs[autoFlushPolicyKey(user.uid)])
                    }
                    loadLocalInbox(user.uid)
                    if (accountChanged) {
                        reconcileInboxNotifications(alertNewArrival = false, uid = user.uid)
                    }
                }
            }
        }
    }

    suspend fun collectDeliveredFiles(uid: String, deletedGroupId: String? = null) = withContext(ioDispatcher) {
        authRepository.awaitSessionRestored()
        if (!authRepository.isDemoSession() && authRepository.currentUidOrNull() == uid) {
            firestoreBackend.collectDeliveredFiles(uid, deletedGroupId)
        }
    }

    private fun activeBackend(): RemoteMessageStoreBackend {
        if (remoteBackendOverride != null) return remoteBackendOverride
        val useFirebase = FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()
        return if (useFirebase) firestoreBackend else localFallbackBackend
    }

    override suspend fun sendMedia(
        file: File,
        mediaType: CaptureMediaType,
        group: FlashGroup,
        metadata: PlaybackMetadata,
    ): Result<Unit> = when (val outcome = sendMediaWithOutcome(file, mediaType, group, metadata, transferId = null)) {
        SendMediaOutcome.Sent -> Result.success(Unit)
        is SendMediaOutcome.Partial -> Result.failure(outcome.failure)
        is SendMediaOutcome.Failed -> Result.failure(outcome.failure)
    }

    /**
     * Typed send path isolating native cloud delivery and cross-platform `PhoneMedia` delivery (F162),
     * running all sealing/validation/account checks before any network dispatch, uploading to native cloud
     * FIRST, enforcing pre-upload size caps (F061), streaming per-recipient ciphertexts (F112), and passing
     * a stable caller-scoped transfer UUID to prevent duplicate cross-platform retries.
     */
    override suspend fun sendMediaWithOutcome(
        file: File,
        mediaType: CaptureMediaType,
        group: FlashGroup,
        metadata: PlaybackMetadata,
        transferId: String?,
    ): SendMediaOutcome = withContext(ioDispatcher) {
        if (!file.exists() || !file.isFile) {
            return@withContext SendMediaOutcome.Failed(
                CloudSyncError.ValidationError("Media file does not exist: ${file.path}"),
            )
        }

        val user = authRepository.currentUserOrNull()
            ?: return@withContext SendMediaOutcome.Failed(CloudSyncError.AccountUnavailable())
        _isUploading.value = true
        val workingFile = File(
            MediaStoragePaths.outboxDirectory(rootDir, user.uid).apply { mkdirs() },
            "${MediaStoragePaths.sortableTimestampUuid(clockMs())}.${if (mediaType == CaptureMediaType.PHOTO) "jpg" else "mp4"}",
        )
        try {
            val backend = activeBackend()
            val recipientUids = if (group.hasCloudGroupDocument()) {
                backend.refreshRecipientUids(group, user.uid)
            } else {
                emptySet()
            }
            val groupName = group.name.trim().ifEmpty { "Group" }
            suspend fun phonesInGroup() = peerPush?.memberships().orEmpty().filter {
                it.state == PhoneMembership.State.MEMBER &&
                    it.owned == group.isOwned && (if (it.owned) group.ownerUid == user.uid && group.id.equals(it.group, true)
                    else it.cameraId == group.id)
            }
            var phones = phonesInGroup()
            if (phones.isEmpty() && group.isOwned) {
                // Somebody may have used a link while this phone was off.
                peerPush?.rooms?.freshen(user.uid, group.id, owned = true)
                phones = phonesInGroup()
            }
            if (recipientUids.isEmpty() && phones.isEmpty()) {
                throw CloudSyncError.NoRecipientsInGroup(groupName = groupName)
            }

            val enrichedMetadata = metadata.copy(
                avatarData = if (metadata.hasExactLocation) {
                    user.profileJPEG(context)?.let { Base64.getEncoder().encodeToString(it) }
                } else null,
                senderName = metadata.senderName.senderDisplayName() ?: user.displayName.senderDisplayName(),
                senderUid = null,
                groupId = null,
                groupName = groupName,
                capturedAtEpochMs = metadata.capturedAtEpochMs.takeIf { it > 0L } ?: clockMs(),
            )

            // Copy & embed cross-platform EXIF/MP4 metadata without mutating caller's source file.
            file.copyTo(workingFile, overwrite = true)
            val payloadBytes = embedMetadataOrFallback(workingFile, mediaType, enrichedMetadata)
            validateUploadSize(payloadBytes.size.toLong(), mediaType)

            val phoneTransferUuid = transferId?.takeIf { it.isNotBlank() }?.let {
                deterministicSendTransferId(group.id, it)
            } ?: UUID.randomUUID()

            suspend fun dispatchPhones(): Throwable? {
                if (phones.isEmpty()) return null
                return try {
                    requireNotNull(peerPush).media.enqueueFile(
                        file = workingFile,
                        type = if (mediaType == CaptureMediaType.PHOTO) 1 else 3,
                        targets = phones,
                        id = phoneTransferUuid,
                        sent = clockMs(),
                        sender = enrichedMetadata.senderName,
                        expectedUser = user.uid,
                        wholeGroup = true,
                    )
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (accountError: CloudSyncError.AccountUnavailable) {
                    throw accountError
                } catch (error: Throwable) {
                    error
                }
            }

            if (recipientUids.isEmpty()) {
                val phoneFailure = dispatchPhones()
                return@withContext if (phoneFailure == null) {
                    SendMediaOutcome.Sent
                } else {
                    SendMediaOutcome.Failed(phoneFailure)
                }
            }

            // Prepare & validate native cloud delivery BEFORE any network dispatch (F162).
            val preparedCloud = prepareNativeCloudDelivery(
                uid = user.uid,
                group = group,
                mediaType = mediaType,
                payloadBytes = payloadBytes,
                recipientUids = recipientUids,
                backend = backend,
            )

            // 1. Dispatch native cloud upload FIRST so a cloud failure never preemptively fires phones.
            val cloudFailure: Throwable? = try {
                executeNativeCloudDelivery(
                    uid = user.uid,
                    prepared = preparedCloud,
                    payloadBytes = payloadBytes,
                    backend = backend,
                )
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (accountError: CloudSyncError.AccountUnavailable) {
                throw accountError
            } catch (error: Throwable) {
                error
            }

            // 2. Dispatch cross-platform phones independently (if present) with stable transfer UUID.
            val phoneFailure: Throwable? = dispatchPhones()

            when {
                cloudFailure == null && phoneFailure == null -> SendMediaOutcome.Sent
                phones.isEmpty() -> SendMediaOutcome.Failed(requireNotNull(cloudFailure))
                cloudFailure != null && phoneFailure != null -> SendMediaOutcome.Failed(cloudFailure)
                else -> SendMediaOutcome.Partial(cloudFailure ?: requireNotNull(phoneFailure))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            SendMediaOutcome.Failed(error)
        } finally {
            workingFile.delete()
            MediaStoragePaths.cleanUpEncryptedOutbox(rootDir, user.uid)
            _isUploading.value = false
        }
    }

    private fun validateUploadSize(sizeBytes: Long, mediaType: CaptureMediaType) {
        when (mediaType) {
            CaptureMediaType.VIDEO -> if (sizeBytes > VideoEnvelopeCodec.MAX_VIDEO_BYTES) {
                throw CloudSyncError.ValidationError("Video is too large to send (maximum 64 MB).")
            }
            CaptureMediaType.PHOTO -> if (sizeBytes > FirestoreMessageStoreBackend.MAX_PHOTO_UPLOAD_PLAINTEXT_BYTES) {
                throw CloudSyncError.ValidationError("Photo is too large to send.")
            }
        }
    }

    private data class PreparedNativeCloudDelivery(
        val group: FlashGroup,
        val mediaType: CaptureMediaType,
        val targetScope: CloudDatabaseScope,
        val signingPair: com.joeblau.flashpaper.core.crypto.SigningKeyPair,
        val recipientKeys: List<com.joeblau.flashpaper.core.crypto.RecipientPublicKey>,
        val plan: DeliveryPlan,
        val sealedEnvelope: Pair<RemoteVideoEnvelopeRecord, ByteArray>?,
        val createdAtEpochMs: Long,
    )

    private suspend fun prepareNativeCloudDelivery(
        uid: String,
        group: FlashGroup,
        mediaType: CaptureMediaType,
        payloadBytes: ByteArray,
        recipientUids: Set<String>,
        backend: RemoteMessageStoreBackend,
    ): PreparedNativeCloudDelivery {
        val groupName = group.name.trim().ifEmpty { "Group" }
        val signingPair = pkiRepository.localSigningKeyPair()
            ?: throw CloudSyncError.MissingSigningKeys()
        val recipientKeys = pkiRepository.fetchRecipientPublicKeys(recipientUids.toList())
        val plan = videoEnvelopeCodec.planDelivery(
            captureMediaType = mediaType,
            isReadOnly = group.isReadOnly,
            recipientKeys = recipientKeys,
            expectedCount = recipientUids.size,
        )
        when (plan) {
            is DeliveryPlan.NoRecipients ->
                throw CloudSyncError.NoRecipientsInGroup(groupName = groupName)
            is DeliveryPlan.MissingRecipientKeys ->
                throw CloudSyncError.MissingRecipientKeys(
                    groupName = groupName,
                    expectedCount = plan.expectedCount,
                    resolvedCount = plan.resolvedCount,
                )
            else -> Unit
        }
        val targetScope = when {
            group.isReadOnly -> CloudDatabaseScope.PUBLIC
            group.isOwned -> CloudDatabaseScope.PRIVATE
            else -> CloudDatabaseScope.SHARED
        }
        if (authRepository.currentUidOrNull() != uid) {
            throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
        }
        backend.validateRecipients(group.id, recipientUids.toList())
        if (authRepository.currentUidOrNull() != uid) {
            throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
        }
        val now = clockMs()
        val allSupportContextAad = recipientKeys.isNotEmpty() &&
            recipientKeys.all { (it.cryptoVersion ?: 1) >= CloudPkiRepository.CURRENT_CRYPTO_VERSION }
        val sealedEnvelope = if (plan is DeliveryPlan.SharedVideoEnvelope) {
            val sealed: SealedVideoEnvelope = videoEnvelopeCodec.seal(
                videoBytes = payloadBytes,
                recipients = plan.recipientAgreementKeys,
                senderSigningPrivateKey = signingPair.privateKey,
                groupId = group.id,
                notification = "",
                bindContext = allSupportContextAad,
            )
            val orderedPackets = sealed.manifest.packets.entries.sortedBy { it.key }
            val record = RemoteVideoEnvelopeRecord(
                envelopeId = sealed.envelopeId,
                groupId = group.id,
                scope = targetScope,
                senderUid = uid,
                manifestBytes = sealed.manifestBytes,
                manifestSignature = sealed.manifestSignature,
                recipientUids = orderedPackets.map { it.key },
                expectedReceiptHashes = orderedPackets.map { (_, packet) ->
                    packet.receiptHash.joinToString("") { byte ->
                        "%02x".format(Locale.US, byte.toInt() and 0xff)
                    }
                },
                createdAtEpochMs = now,
            )
            record to sealed.ciphertext
        } else {
            null
        }
        return PreparedNativeCloudDelivery(
            group = group,
            mediaType = mediaType,
            targetScope = targetScope,
            signingPair = signingPair,
            recipientKeys = recipientKeys,
            plan = plan,
            sealedEnvelope = sealedEnvelope,
            createdAtEpochMs = now,
        )
    }

    private suspend fun executeNativeCloudDelivery(
        uid: String,
        prepared: PreparedNativeCloudDelivery,
        payloadBytes: ByteArray,
        backend: RemoteMessageStoreBackend,
    ) {
        when (val plan = prepared.plan) {
            is DeliveryPlan.SharedVideoEnvelope -> {
                val (record, ciphertext) = requireNotNull(prepared.sealedEnvelope)
                if (authRepository.currentUidOrNull() != uid) {
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                }
                backend.uploadVideoEnvelope(record, ciphertext)
            }
            is DeliveryPlan.LegacyPerRecipient -> {
                // Stream encrypt & upload one recipient at a time so N-member groups never hold N ciphertexts in RAM (F112).
                val deliveryKeys = plan.recipientDeviceKeys.ifEmpty { prepared.recipientKeys }
                for (recipientKey in deliveryKeys) {
                    if (authRepository.currentUidOrNull() != uid) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                    }
                    val recipientUid = recipientKey.uid
                    val supportsAad = (recipientKey.cryptoVersion ?: 1) >= CloudPkiRepository.CURRENT_CRYPTO_VERSION
                    val aad = if (supportsAad) messageContextAad(groupId = prepared.group.id, recipientUid = recipientUid) else null
                    val sealed = pkiCrypto.encrypt(
                        plaintext = payloadBytes,
                        recipientAgreementPublicKey = recipientKey.agreementPublicKey,
                        senderSigningPrivateKey = prepared.signingPair.privateKey,
                        additionalData = aad,
                    )
                    val rawId = UUID.randomUUID().toString().uppercase(Locale.US)
                    val recordId = if (prepared.mediaType == CaptureMediaType.VIDEO) {
                        MessageRoutingHelper.LEGACY_MOVIE_PREFIX + rawId
                    } else {
                        rawId
                    }
                    val record = RemoteEncryptedMessage(
                        recordId = recordId,
                        groupId = prepared.group.id,
                        scope = prepared.targetScope,
                        senderUid = uid,
                        recipientUid = recipientUid,
                        mediaType = prepared.mediaType,
                        notificationTitle = "",
                        senderSigningPublicKey = prepared.signingPair.publicKey,
                        ephemeralPublicKey = sealed.ephemeralPublicKey,
                        ciphertext = sealed.ciphertext,
                        signature = sealed.signature,
                        createdAtEpochMs = prepared.createdAtEpochMs,
                        recipientKeyFingerprint = PublicKeyCryptography.sha256Hex(recipientKey.agreementPublicKey),
                    )
                    if (authRepository.currentUidOrNull() != uid) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                    }
                    backend.uploadEncryptedMessages(listOf(record))
                }
            }
            else -> Unit
        }
    }

    /**
     * Owner-hub cross-transport bridge: forwards a decrypted photo/video received from a cross-platform
     * `PhoneMembership` peer to native Firestore cloud recipients in the same owned group ONLY
     * (never echoes back to `PhoneMedia`), preserving verified sender metadata and read-only rules (F045).
     */
    internal suspend fun bridgePeerMediaToCloud(
        uid: String,
        groupId: String,
        mediaFile: File,
        type: Int,
        senderName: String?,
    ) = withContext(ioDispatcher) {
        ensureActiveAccount(uid)
        val canonicalGroupId = membershipGroupId(groupId)
        val group = groupsProvider().firstOrNull {
            it.isOwned && it.ownerUid == uid && membershipGroupId(it.id) == canonicalGroupId
        } ?: return@withContext
        if (group.isReadOnly || !group.hasCloudGroupDocument()) return@withContext
        val backend = activeBackend()
        val recipientUids = backend.refreshRecipientUids(group, uid)
        if (recipientUids.isEmpty()) return@withContext

        val mediaType = if (type >= 3) CaptureMediaType.VIDEO else CaptureMediaType.PHOTO
        val existingMeta = runCatching {
            when (mediaType) {
                CaptureMediaType.PHOTO -> FlashpaperMetadataCodec.readPhotoMetadata(mediaFile)
                CaptureMediaType.VIDEO -> FlashpaperMetadataCodec.readVideoMetadata(mediaFile)
            }
        }.getOrDefault(PlaybackMetadata())
        val bridgedMetadata = existingMeta.copy(
            senderName = senderName.senderDisplayName() ?: existingMeta.senderName.senderDisplayName(),
            senderUid = null,
            groupId = null,
            groupName = group.name.trim().ifEmpty { "Group" },
            capturedAtEpochMs = existingMeta.capturedAtEpochMs.takeIf { it > 0L } ?: clockMs(),
        )
        val workingFile = File(
            MediaStoragePaths.outboxDirectory(rootDir, uid).apply { mkdirs() },
            "bridge-${MediaStoragePaths.sortableTimestampUuid(clockMs())}.${if (mediaType == CaptureMediaType.PHOTO) "jpg" else "mp4"}",
        )
        try {
            mediaFile.copyTo(workingFile, overwrite = true)
            val payloadBytes = embedMetadataOrFallback(workingFile, mediaType, bridgedMetadata)
            validateUploadSize(payloadBytes.size.toLong(), mediaType)
            val prepared = prepareNativeCloudDelivery(
                uid = uid,
                group = group,
                mediaType = mediaType,
                payloadBytes = payloadBytes,
                recipientUids = recipientUids,
                backend = backend,
            )
            executeNativeCloudDelivery(
                uid = uid,
                prepared = prepared,
                payloadBytes = payloadBytes,
                backend = backend,
            )
        } finally {
            workingFile.delete()
        }
    }

    override suspend fun syncInbox(): Result<List<InboxTap>> =
        syncInbox(silent = false, triggeredByPush = false)

    suspend fun syncInbox(
        silent: Boolean = false,
        triggeredByPush: Boolean = false,
    ): Result<List<InboxTap>> = withContext(ioDispatcher) {
        authRepository.awaitSessionRestored()
        val uid = authRepository.currentUidOrNull()
            ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())

        val result = refreshCoordinator.requestResult(accountUid = uid, triggeredByPush = triggeredByPush) {
            if (!silent) _isSyncing.value = true
            if (triggeredByPush) downloadingCloudMedia.value = true
            var passOutcome = InboxSyncOutcome.FAILED
            try {
                val passResult = performSyncPass(uid)
                passOutcome = passResult.outcome
                passResult
            } catch (t: Throwable) {
                InboxSyncResult(InboxSyncOutcome.FAILED, t)
            } finally {
                downloadingCloudMedia.value = false
                // performSyncPass() already called loadLocalInbox(uid) on NEW_DATA; skip redundant
                // disk rescans on NO_DATA once this account's inbox has been loaded.
                if (passOutcome != InboxSyncOutcome.NEW_DATA &&
                    loadedInboxUid != uid &&
                    authRepository.currentUidOrNull() == uid
                ) {
                    loadLocalInbox(uid)
                }
                if (!silent) _isSyncing.value = false
            }
        }

        val failure = result.failure
        if (failure != null) {
            Result.failure(failure)
        } else if (result.outcome == InboxSyncOutcome.FAILED) {
            Result.failure(IOException("Inbox synchronization failed."))
        } else {
            Result.success(_inboxTaps.value)
        }
    }

    /**
     * Suppresses the tap immediately, then waits for any in-flight save/export file retention
     * tokens before deleting the inbox media file, reloading the inbox, and reconciling
     * notifications on [repositoryScope] so UI route exit / `viewModelScope` cancellation can
     * never abort on-disk deletion or notification cleanup.
     */
    override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
        consumedTapIds.add(tapId)
        val target = _inboxTaps.value.firstOrNull { it.id == tapId }
        val activeUidAtCall = authRepository.currentUidOrNull()
        _inboxTaps.update { taps -> taps.filterNot { it.id == tapId } }
        val cleanupJob = repositoryScope.async(ioDispatcher) {
            withContext(NonCancellable) {
                try {
                    awaitTapFileReleased(tapId)
                    if (target != null) {
                        parsedInboxTapCache.keys.removeIf { it.filePath == target.filePath }
                        val mediaFile = File(target.filePath)
                        if (mediaFile.exists()) {
                            mediaFile.delete()
                        }
                    }
                    tapGroupNameById.remove(tapId)
                    tapGroupIdById.remove(tapId)
                    val uid = authRepository.currentUidOrNull()
                    if (uid != null && (activeUidAtCall == null || uid == activeUidAtCall)) {
                        loadLocalInbox(uid)
                    } else {
                        _inboxTaps.update { taps -> taps.filterNot { it.id == tapId } }
                    }
                    reconcileInboxNotifications(alertNewArrival = false, uid = uid)
                    Result.success(Unit)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }
        return cleanupJob.await()
    }

    /**
     * Implements [MessageRepository.flushUndownloadedMessages]:
     * - `manual == true`: flushes all eligible undownloaded non-video messages ([MessageFlushWindow.ALL]).
     * - `manual == false`: runs the 6-hour throttled automatic flush policy.
     */
    override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> =
        if (manual) {
            flushUndownloadedMessagesCompletely(MessageFlushWindow.ALL)
        } else {
            autoFlushExpiredMessagesIfEnabled().mapCatching { it?.requireCompleteCleanup() ?: 0 }
        }

    /**
     * User-initiated flush for one [window]. Returns the deleted count only when every matched
     * record was removed; any failed deletion is reported as [CloudSyncError.PartialCleanup].
     */
    suspend fun flushUndownloadedMessagesCompletely(window: MessageFlushWindow): Result<Int> =
        flushUndownloadedMessages(window = window).mapCatching { it.requireCompleteCleanup() }

    private fun MessageFlushReport.requireCompleteCleanup(): Int {
        if (failedCount > 0) throw CloudSyncError.PartialCleanup(deletedCount, failedCount)
        return deletedCount
    }

    private fun ensureActiveAccount(uid: String) {
        if (authRepository.currentUidOrNull() != uid) {
            throw CloudSyncError.AccountUnavailable("The signed-in account changed. Sync again for the current account.")
        }
    }

    /**
     * Full Apple-parity manual flush with exact Gregorian window cutoffs, scope ownership checks,
     * metadata-only scanning, 50-record non-atomic chunk deletion, and unconditional video protection.
     */
    suspend fun flushUndownloadedMessages(
        window: MessageFlushWindow,
        nowEpochMs: Long = clockMs(),
        groupsOverride: List<FlashGroup>? = null,
        includeIncomingLegacyMovies: Boolean = false,
    ): Result<MessageFlushReport> = flushUndownloadedMessagesInternal(
        window = window,
        nowEpochMs = nowEpochMs,
        groupsOverride = groupsOverride,
        includeIncomingLegacyMovies = includeIncomingLegacyMovies,
        expectedPolicyVersion = null,
    )

    private suspend fun flushUndownloadedMessagesInternal(
        window: MessageFlushWindow,
        nowEpochMs: Long,
        groupsOverride: List<FlashGroup>?,
        includeIncomingLegacyMovies: Boolean,
        expectedPolicyVersion: Long?,
    ): Result<MessageFlushReport> = withContext(ioDispatcher) {
        try {
            fun ensurePolicyUnchanged() {
                if (expectedPolicyVersion != null && autoFlushPolicyVersion.toLong() != expectedPolicyVersion) {
                    throw CancellationException("Auto-flush policy changed during flush.")
                }
            }
            ensurePolicyUnchanged()
            authRepository.awaitSessionRestored()
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val backend = activeBackend()
            val headers = backend.scanFlushableHeaders(
                groups = groupsOverride ?: groupsProvider(),
                currentUserUid = uid,
            )
            ensureActiveAccount(uid)
            ensurePolicyUnchanged()

            val seen = HashSet<Triple<CloudDatabaseScope, String?, String>>(headers.size)
            var scannedCount = 0
            val matchedByBucket = LinkedHashMap<Pair<CloudDatabaseScope, String?>, MutableList<String>>()

            for (header in headers) {
                if (!seen.add(Triple(header.scope, header.groupId, header.recordId))) continue
                scannedCount += 1
                if (MessageRoutingHelper.shouldFlush(
                        record = header,
                        currentUserUid = uid,
                        window = window,
                        nowEpochMs = nowEpochMs,
                        includeIncomingLegacyMoviesForAccountDeletion = includeIncomingLegacyMovies,
                    )
                ) {
                    val bucket = header.scope to header.groupId
                    matchedByBucket.getOrPut(bucket) { mutableListOf() }.add(header.recordId)
                }
            }

            val matchedCount = matchedByBucket.values.sumOf { it.size }
            if (matchedCount == 0) {
                return@withContext Result.success(
                    MessageFlushReport(
                        scannedCount = scannedCount,
                        matchedCount = 0,
                        deletedCount = 0,
                        failedCount = 0,
                    ),
                )
            }

            var deletedCount = 0
            var failedCount = 0
            for ((bucket, ids) in matchedByBucket) {
                val (scope, groupId) = bucket
                for (chunk in ids.chunked(BATCH_CHUNK_SIZE)) {
                    ensureActiveAccount(uid)
                    ensurePolicyUnchanged()
                    val deleted = try {
                        backend.deleteMessages(scope = scope, groupId = groupId, recordIds = chunk)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        0
                    }
                    deletedCount += deleted
                    failedCount += (chunk.size - deleted).coerceAtLeast(0)
                }
            }

            Result.success(
                MessageFlushReport(
                    scannedCount = scannedCount,
                    matchedCount = matchedCount,
                    deletedCount = deletedCount,
                    failedCount = failedCount,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Runs the configured [AutoFlushPolicy] at most once every 6 hours ([Constants.AUTO_FLUSH_AGE_MS]).
     * Serialized with [setAutoFlushPolicy] under [autoFlushMutex] so a policy change cancels any
     * in-flight automatic flush and prevents deleting with a superseded retention window.
     * Returns `Result.success(null)` when disabled (`OFF`) or still inside the 6-hour throttle window.
     */
    suspend fun autoFlushExpiredMessagesIfEnabled(
        nowEpochMs: Long = clockMs(),
    ): Result<MessageFlushReport?> = withContext(ioDispatcher) {
        autoFlushMutex.withLock {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(autoFlushJobLock) { activeAutoFlushJob = currentJob }
            try {
                val expectedVersion = autoFlushPolicyVersion.toLong()
                authRepository.awaitSessionRestored()
                val uid = authRepository.currentUidOrNull()
                    ?: return@withLock Result.failure(CloudSyncError.AccountUnavailable())
                val prefs = safeReadPreferences()
                val policy = AutoFlushPolicy.fromRaw(prefs[autoFlushPolicyKey(uid)])
                val window = policy.flushWindow ?: return@withLock Result.success(null)

                val lastRun = prefs[autoFlushLastRunKey(uid)]
                if (lastRun != null && nowEpochMs >= lastRun &&
                    nowEpochMs - lastRun < Constants.AUTO_FLUSH_AGE_MS
                ) {
                    return@withLock Result.success(null)
                }

                val reportResult = flushUndownloadedMessagesInternal(
                    window = window,
                    nowEpochMs = nowEpochMs,
                    groupsOverride = null,
                    includeIncomingLegacyMovies = false,
                    expectedPolicyVersion = expectedVersion,
                )
                val report = reportResult.getOrNull()
                if (report != null &&
                    report.failedCount == 0 &&
                    authRepository.currentUidOrNull() == uid &&
                    autoFlushPolicyVersion.toLong() == expectedVersion
                ) {
                    dataStore.edit { mutable ->
                        mutable[autoFlushLastRunKey(uid)] = nowEpochMs
                    }
                }
                reportResult
            } finally {
                synchronized(autoFlushJobLock) {
                    if (activeAutoFlushJob === currentJob) activeAutoFlushJob = null
                }
            }
        }
    }

    suspend fun setAutoFlushPolicy(policy: AutoFlushPolicy) {
        autoFlushPolicyVersion.incrementAndGet()
        synchronized(autoFlushJobLock) { activeAutoFlushJob }?.cancel()
        autoFlushMutex.withLock {
            authRepository.awaitSessionRestored()
            val uid = authRepository.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
            dataStore.edit { prefs ->
                prefs[autoFlushPolicyKey(uid)] = policy.rawValue
                prefs.remove(autoFlushLastRunKey(uid))
            }
            if (authRepository.currentUidOrNull() == uid) _autoFlushPolicy.value = policy
        }
    }

    private fun activeAutoFlushAccountUid(): String? = when (val state = authRepository.authState.value) {
        is AuthState.SignedIn -> state.user.uid
        AuthState.SignedOut -> null
        AuthState.Loading -> autoFlushPolicyAccountUid
    }

    suspend fun clearAutoFlushPolicy(accountUid: String) {
        autoFlushPolicyVersion.incrementAndGet()
        synchronized(autoFlushJobLock) { activeAutoFlushJob }?.cancel()
        autoFlushMutex.withLock {
            dataStore.edit { prefs ->
                prefs.remove(autoFlushPolicyKey(accountUid))
                prefs.remove(autoFlushLastRunKey(accountUid))
                prefs.remove(autoFlushMigrationKey(accountUid))
            }
            if (activeAutoFlushAccountUid() == accountUid) {
                _autoFlushPolicy.value = AutoFlushPolicy.OFF
            }
        }
    }

    private suspend fun migrateAutoFlushPolicyIfNeeded(accountUid: String) {
        dataStore.edit { prefs ->
            val migrationKey = autoFlushMigrationKey(accountUid)
            if (prefs[migrationKey] == true) return@edit
            if (prefs[KEY_AUTO_FLUSH_LEGACY_OWNER] == null) {
                prefs[KEY_AUTO_FLUSH_POLICY]?.let { legacyPolicy ->
                    prefs[autoFlushPolicyKey(accountUid)] = legacyPolicy
                }
                prefs[KEY_LAST_AUTO_FLUSH_EPOCH_MS]?.let { legacyLastRun ->
                    prefs[autoFlushLastRunKey(accountUid)] = legacyLastRun
                }
                prefs[KEY_AUTO_FLUSH_LEGACY_OWNER] = accountUid
            }
            prefs[migrationKey] = true
        }
    }

    /**
     * Ensures local decrypted inbox taps for [uid] have been hydrated from disk on [ioDispatcher]
     * before cold-launch offline callers inspect [inboxTaps].
     */
    suspend fun ensureLocalInboxLoaded(uid: String? = authRepository.currentUidOrNull()): List<InboxTap> =
        withContext(ioDispatcher) {
            authRepository.awaitSessionRestored()
            val targetUid = uid ?: authRepository.currentUidOrNull() ?: return@withContext emptyList()
            if (authRepository.currentUidOrNull() != targetUid) return@withContext emptyList()
            if (loadedInboxUid == targetUid) return@withContext _inboxTaps.value
            loadLocalInbox(targetUid)
        }

    private val inboxLoadLock = Any()

    /** One load at a time, so an older directory listing can never overwrite a newer one and hide a new flash. */
    fun loadLocalInbox(uid: String? = authRepository.currentUidOrNull()): List<InboxTap> =
        synchronized(inboxLoadLock) { loadLocalInboxLocked(uid) }

    private fun loadLocalInboxLocked(uid: String?): List<InboxTap> {
        if (uid != authRepository.currentUidOrNull()) return _inboxTaps.value
        val inboxDir = MediaStoragePaths.inboxDirectory(rootDir, uid)
        if (!inboxDir.exists()) {
            inboxDir.mkdirs()
            loadedInboxUid = uid
            _inboxTaps.value = emptyList()
            return emptyList()
        }

        val files = inboxDir.listFiles().orEmpty()
        // Discard files left by older builds without reading or merging their contents.
        for (file in files) {
            if (LEGACY_INBOX_METADATA.matches(file.name) && file.isFile) file.delete()
        }

        val mediaFiles = files
            .filter { file ->
                file.isFile && !file.name.startsWith(".") && (
                    file.extension.equals("jpg", ignoreCase = true) ||
                        file.extension.equals("jpeg", ignoreCase = true) ||
                        file.extension.equals("heic", ignoreCase = true) ||
                        file.extension.equals("mp4", ignoreCase = true) ||
                        file.extension.equals("mov", ignoreCase = true)
                    )
            }
            .sortedByDescending { it.name }

        val activeKeys = HashSet<InboxFileCacheKey>(mediaFiles.size)
        val taps = mediaFiles.map { file ->
            val key = InboxFileCacheKey(
                filePath = file.absolutePath,
                lastModifiedEpochMs = file.lastModified(),
                fileLength = file.length(),
            )
            activeKeys.add(key)
            parsedInboxTapCache.computeIfAbsent(key) { buildInboxTapFromFile(file) }
        }.filterNot { it.id in consumedTapIds }

        val dirPrefix = inboxDir.absolutePath + File.separator
        parsedInboxTapCache.keys.removeIf { key ->
            key.filePath.startsWith(dirPrefix) && key !in activeKeys
        }

        loadedInboxUid = uid
        _inboxTaps.value = taps
        // A flash viewed while the files were being read must not come back.
        _inboxTaps.update { current -> current.filterNot { it.id in consumedTapIds } }
        val activeTapIds = taps.mapTo(HashSet(taps.size)) { it.id }
        tapGroupNameById.keys.retainAll(activeTapIds)
        tapGroupIdById.keys.retainAll(activeTapIds)
        return taps
    }

    /**
     * Reconciles Android's grouped tap notifications and launcher badge directly from all local
     * unread [inboxTaps] plus any undownloaded cross-platform peer media hints.
     */
    fun reconcileInboxNotifications(
        alertNewArrival: Boolean,
        uid: String? = authRepository.currentUidOrNull(),
    ) {
        val helper = notificationHelper ?: return
        if (uid != authRepository.currentUidOrNull()) return
        if (uid != null && loadedInboxUid != uid) {
            loadLocalInbox(uid)
        }
        val groupsById = groupsProvider().associateBy { it.id }
        val localItems = _inboxTaps.value.map { tap ->
            val groupId = tap.groupId ?: tapGroupIdById[tap.id]
            // The current group name wins; the name captured at decrypt time may predate a rename (C0322).
            val groupName = groupId?.let { groupsById[it]?.name?.takeIf(String::isNotBlank) }
                ?: tapGroupNameById[tap.id]
                ?: NotificationHelper.INBOX_BODY
            InboxNotificationItem(
                id = tap.id,
                title = formatNotificationTitle(tap),
                body = groupName,
                groupId = groupId,
                timestampMs = tap.receivedAtEpochMs,
            )
        }
        val foreground = isAppInForeground()
        if (foreground && uid != null) peerPush?.acknowledgePeerAlerts(uid)
        val peerItems = if (foreground) emptyList() else peerPush?.activePendingNotificationItems(uid).orEmpty()
        helper.reconcileInboxNotificationsSync(
            items = localItems + peerItems,
            alertNewArrival = alertNewArrival && !foreground,
        )
    }

    private fun formatNotificationTitle(tap: InboxTap): String {
        val sender = tap.metadata.senderName.senderDisplayName()
        if (sender != null) {
            return when (tap.mediaType) {
                CaptureMediaType.PHOTO -> NotificationHelper.formatPhotoFrom(sender)
                CaptureMediaType.VIDEO -> NotificationHelper.formatVideoFrom(sender)
            }
        }
        return when (tap.mediaType) {
            CaptureMediaType.PHOTO -> "New Photo"
            CaptureMediaType.VIDEO -> "New Video"
        }
    }

    private suspend fun performSyncPass(uid: String): InboxSyncResult {
        ensureActiveAccount(uid)
        val decryptionKeys = pkiRepository.localDecryptionKeyPairs()
        val agreementPair = decryptionKeys.firstOrNull()
            ?: throw CloudSyncError.MissingEncryptionKey()
        val fallbackPrivateKeys = decryptionKeys.drop(1).map { it.privateKey }
        val localKeyFingerprints = decryptionKeys.mapTo(HashSet(decryptionKeys.size)) {
            PublicKeyCryptography.sha256Hex(it.publicKey)
        }
        val backend = activeBackend()
        val groups = groupsProvider()
        val processed = processedStore.recordNames(uid).toMutableSet()
        val siblingDeviceIds = siblingDeviceStore.recordNames(uid).toMutableSet()
        val newlyDetectedSiblingIds = mutableListOf<String>()
        var accountHasMultipleKeysCached: Boolean? = null
        val scan = if (backend is DeviceScopedInboxScanBackend) {
            backend.scanInboxForDevice(
                groups = groups,
                recipientUid = uid,
                localKeyFingerprints = localKeyFingerprints,
                skipRecordIds = siblingDeviceIds,
                processedRecordIds = processed,
            )
        } else {
            backend.scanInbox(groups, uid)
        }
        ensureActiveAccount(uid)
        val failures = scan.failures.toMutableList()

        val newlyProcessedIds = mutableListOf<String>()
        val decryptedNotifications = mutableListOf<String>()
        val groupsById = groups.associateBy { it.id }
        val groupNameById = groups.associate { it.id to it.name }
        val messagesToDelete = LinkedHashMap<Pair<CloudDatabaseScope, String?>, MutableList<String>>()
        for ((cleanScope, cleanGroupId, cleanRecordId) in scan.cleanableMessages) {
            messagesToDelete.getOrPut(cleanScope to cleanGroupId) { mutableListOf() }.add(cleanRecordId)
        }
        val receiptsToSave = mutableListOf<RemoteVideoReceiptRecord>()
        val completedEnvelopesToCleanup = mutableListOf<Pair<CloudDatabaseScope, Pair<String, String>>>()

        suspend fun bridgeCloudMediaToPhonesIfNeeded(
            groupId: String?,
            senderUid: String,
            recordId: String,
            createdAtEpochMs: Long,
            destFile: File,
            mediaType: CaptureMediaType,
        ) {
            val activePeerPush = peerPush ?: return
            if (groupId.isNullOrBlank()) return
            val group = groupsById[groupId] ?: return
            val targets = bridgeTargetMemberships(
                group = group,
                ownerUid = uid,
                senderUid = senderUid,
                createdAtEpochMs = createdAtEpochMs,
                memberships = activePeerPush.memberships(),
            )
            if (targets.isEmpty()) return
            val verifiedSenderName = group.members.firstOrNull { it.uid == senderUid }?.displayName.senderDisplayName()
                ?: runCatching {
                    when (mediaType) {
                        CaptureMediaType.PHOTO -> FlashpaperMetadataCodec.readPhotoMetadata(destFile).senderName
                        CaptureMediaType.VIDEO -> FlashpaperMetadataCodec.readVideoMetadata(destFile).senderName
                    }
                }.getOrNull().senderDisplayName()
            activePeerPush.media.enqueueFile(
                file = destFile,
                type = if (mediaType == CaptureMediaType.VIDEO) 3 else 1,
                targets = targets,
                id = deterministicBridgeTransferId(group.id, recordId),
                sent = clockMs(),
                sender = verifiedSenderName,
                expectedUser = uid,
                allowActiveSubset = true,
            )
        }

        // Resolve authoritative sender signing keys (including grace previousSigning) & group membership before decrypting.
        val authorizedMembersByGroup: Map<String, Set<String>> = groups.associate { group ->
            val members = HashSet<String>()
            if (group.ownerUid.isNotBlank()) members.add(group.ownerUid)
            for (member in group.members) {
                if (member.uid.isNotBlank() && (member.isAccepted || member.isOwner)) {
                    members.add(member.uid)
                }
            }
            group.id to members
        }
        val candidateSenderUids = buildSet {
            for (env in scan.videoEnvelopeHeaders) {
                if (env.senderUid.isNotBlank()) add(env.senderUid)
            }
            for (msg in scan.messages) {
                if (msg.senderUid.isNotBlank()) add(msg.senderUid)
            }
        }.toList()
        val senderResult = if (candidateSenderUids.isEmpty()) {
            Result.success(emptyList<com.joeblau.flashpaper.core.crypto.RecipientPublicKey>())
        } else {
            runCatching { pkiRepository.fetchRecipientPublicKeys(candidateSenderUids) }
        }
        senderResult.exceptionOrNull()?.let(failures::add)
        val authoritativeSenders: Map<String, List<com.joeblau.flashpaper.core.crypto.RecipientPublicKey>> =
            senderResult.getOrDefault(emptyList())
                .filter { it.validSigningKeys.isNotEmpty() }
                .groupBy { it.uid }

        // 1. Plan VideoEnvelope downloads, receipt retries, and completed envelope cleanups.
        val envelopeById = scan.videoEnvelopeHeaders.associateBy { it.groupId to it.envelopeId }
        val videoPlan = videoEnvelopeCodec.planInbox(
            headers = scan.videoEnvelopeHeaders.map { it.toHeader() },
            receipts = scan.videoReceipts.map { it.toHeader() },
            recipientUid = uid,
            processedIds = processed,
        )

        for (key in videoPlan.completed.distinct()) {
            val env = envelopeById[key.groupId to key.envelopeId] ?: continue
            completedEnvelopesToCleanup.add(env.scope to (env.groupId to env.envelopeId))
        }

        // Receipt retries unwrap ONLY the capability receipt ID from the header — zero blob re-download,
        // and strictly NEVER trigger haptics or notifications!
        for (retryHeader in videoPlan.receiptRetries) {
            val env = envelopeById[retryHeader.groupId to retryHeader.envelopeId] ?: continue
            val allowedSenders = authorizedMembersByGroup[env.groupId] ?: continue
            if (env.senderUid !in allowedSenders) continue
            val senderKey = authoritativeSenders[env.senderUid] ?: continue
            runCatching {
                ensureActiveAccount(uid)
                val receiptId = videoEnvelopeCodec.unwrapReceiptId(
                    header = retryHeader,
                    recipientUid = uid,
                    recipientAgreementPrivateKey = agreementPair.privateKey,
                    senderSigningPublicKeys = senderKey.flatMap { it.validSigningKeys },
                    fallbackAgreementPrivateKeys = fallbackPrivateKeys,
                )
                receiptsToSave.add(
                    RemoteVideoReceiptRecord(
                        receiptId = receiptId,
                        envelopeId = env.envelopeId,
                        groupId = env.groupId,
                        scope = env.scope,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }.onFailure(failures::add)
        }

        // Unread VideoEnvelopes: authenticate header against authoritative sender keys AND confirm
        // local decryption keys unwrap the recipient packet BEFORE downloading up to 64 MiB ciphertext.
        for (key in videoPlan.downloads.distinct()) {
            val env = envelopeById[key.groupId to key.envelopeId] ?: continue
            val allowedSenders = authorizedMembersByGroup[env.groupId] ?: continue
            if (env.senderUid !in allowedSenders) continue
            val senderKey = authoritativeSenders[env.senderUid] ?: continue
            runCatching {
                ensureActiveAccount(uid)
                videoEnvelopeCodec.verifyAndUnwrapHeader(
                    header = env.toHeader(),
                    recipientUid = uid,
                    recipientAgreementPrivateKey = agreementPair.privateKey,
                    senderSigningPublicKeys = senderKey.flatMap { it.validSigningKeys },
                    fallbackAgreementPrivateKeys = fallbackPrivateKeys,
                ).use { verifiedAccess ->
                    ensureActiveAccount(uid)
                    downloadingCloudMedia.value = true
                    val ciphertext = backend.downloadVideoEnvelopeCiphertext(
                        groupId = env.groupId,
                        envelopeId = env.envelopeId,
                        downloadBudget = scan.downloadBudget,
                    ) ?: return@runCatching
                    val destFile = MediaStoragePaths.nextInboxFile(
                        rootDir = rootDir,
                        uid = uid,
                        mediaType = CaptureMediaType.VIDEO,
                        capturedAtEpochMs = env.createdAtEpochMs,
                    )
                    val opened = videoEnvelopeCodec.openCiphertextToFile(
                        access = verifiedAccess,
                        ciphertext = ciphertext,
                        destinationFile = destFile,
                    )

                    // Bridge incoming native cloud VideoEnvelope to cross-platform phone peers BEFORE acknowledging receipt (F045).
                    try {
                        bridgeCloudMediaToPhonesIfNeeded(
                            groupId = env.groupId,
                            senderUid = env.senderUid,
                            recordId = env.envelopeId,
                            createdAtEpochMs = env.createdAtEpochMs,
                            destFile = destFile,
                            mediaType = CaptureMediaType.VIDEO,
                        )
                    } catch (bridgeError: Throwable) {
                        destFile.delete()
                        throw bridgeError
                    }

                    rememberMovieSender(destFile, env.senderUid, env.groupId)
                    tapGroupIdById[destFile.nameWithoutExtension] = env.groupId
                    groupNameById[env.groupId]?.takeIf { it.isNotBlank() }?.let {
                        tapGroupNameById[destFile.nameWithoutExtension] = it
                    }
                    val procId = VideoEnvelopeCodec.processedId(uid, env.envelopeId, env.groupId)
                    processed.add(procId)
                    newlyProcessedIds.add(procId)
                    val bannerTitle = decryptedNotificationTitle(
                        file = destFile,
                        mediaType = CaptureMediaType.VIDEO,
                        fallback = opened.manifest.notification,
                    )
                    decryptedNotifications.add(bannerTitle)
                    receiptsToSave.add(
                        RemoteVideoReceiptRecord(
                            receiptId = opened.receiptId,
                            envelopeId = env.envelopeId,
                            groupId = env.groupId,
                            scope = env.scope,
                            createdAtEpochMs = clockMs(),
                        ),
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                failures.add(error)
            }
        }

        // 2. Process individual encrypted Message records (photos & legacy videos).
        for (msg in scan.messages) {
            val deleteBucket = msg.scope to msg.groupId
            if (msg.recordId in processed) {
                messagesToDelete.getOrPut(deleteBucket) { mutableListOf() }.add(msg.recordId)
                continue
            }
            if (msg.recordId in siblingDeviceIds) continue
            if (!msg.recipientKeyFingerprint.isNullOrBlank() &&
                msg.recipientKeyFingerprint !in localKeyFingerprints
            ) {
                continue
            }
            if (msg.senderUid.isBlank()) continue
            val senderKey = authoritativeSenders[msg.senderUid] ?: continue
            val matchedSigner = senderKey.flatMap { it.validSigningKeys }.firstOrNull {
                java.security.MessageDigest.isEqual(msg.senderSigningPublicKey, it)
            } ?: continue
            if (!MessageRoutingHelper.isAuthorizedSender(
                    scope = msg.scope,
                    groupId = msg.groupId,
                    senderUid = msg.senderUid,
                    acceptedMembersByGroup = authorizedMembersByGroup,
                )
            ) continue

            runCatching {
                ensureActiveAccount(uid)
                downloadingCloudMedia.value = true
                val sealed = SealedPayload(
                    ephemeralPublicKey = msg.ephemeralPublicKey,
                    ciphertext = msg.ciphertext,
                    signature = msg.signature,
                )
                val destFile = MediaStoragePaths.nextInboxFile(
                    rootDir = rootDir,
                    uid = uid,
                    mediaType = msg.mediaType,
                    capturedAtEpochMs = msg.createdAtEpochMs,
                )
                val aad = messageContextAad(groupId = msg.groupId, recipientUid = uid)
                val isPreviousKey = senderKey.any { key ->
                    key.previousSigningPublicKey?.let {
                        java.security.MessageDigest.isEqual(matchedSigner, it)
                    } == true
                }
                val allowLegacyUnbound = senderKey.any { (it.cryptoVersion ?: 1) < CloudPkiRepository.CURRENT_CRYPTO_VERSION } ||
                    isPreviousKey ||
                    pkiRepository.isWithinRollingUpgradeGrace()
                val aadCandidates = if (allowLegacyUnbound) listOf<ByteArray?>(aad, null) else listOf<ByteArray?>(aad)
                val keyCandidates = listOf(agreementPair.privateKey) + fallbackPrivateKeys
                var decrypted = false
                var lastErr: Throwable? = null
                outer@ for (candidateAad in aadCandidates) {
                    for (candidateKey in keyCandidates) {
                        val attempt = runCatching {
                            pkiCrypto.decryptToFile(
                                payload = sealed,
                                outputFile = destFile,
                                recipientAgreementPrivateKey = candidateKey,
                                senderSigningPublicKey = matchedSigner,
                                additionalData = candidateAad,
                            )
                        }
                        if (attempt.isSuccess) {
                            decrypted = true
                            break@outer
                        }
                        lastErr = attempt.exceptionOrNull()
                    }
                }
                if (!decrypted) {
                    if (msg.recipientKeyFingerprint == null && lastErr is DecryptionException) {
                        val hasMultipleKeys = accountHasMultipleKeysCached ?: runCatching {
                            pkiRepository.hasMultiplePublishedKeys(uid)
                        }.getOrDefault(false).also { accountHasMultipleKeysCached = it }
                        if (hasMultipleKeys) {
                            siblingDeviceIds.add(msg.recordId)
                            newlyDetectedSiblingIds.add(msg.recordId)
                            return@runCatching
                        }
                    }
                    throw (lastErr ?: IllegalStateException("Decryption failed"))
                }

                // Bridge incoming native cloud Message to cross-platform phone peers BEFORE deleting source record (F045).
                try {
                    bridgeCloudMediaToPhonesIfNeeded(
                        groupId = msg.groupId,
                        senderUid = msg.senderUid,
                        recordId = msg.recordId,
                        createdAtEpochMs = msg.createdAtEpochMs,
                        destFile = destFile,
                        mediaType = msg.mediaType,
                    )
                } catch (bridgeError: Throwable) {
                    destFile.delete()
                    throw bridgeError
                }

                if (msg.mediaType == CaptureMediaType.VIDEO) rememberMovieSender(destFile, msg.senderUid, msg.groupId)
                msg.groupId?.takeIf { it.isNotBlank() }?.let { gid ->
                    tapGroupIdById[destFile.nameWithoutExtension] = gid
                    groupNameById[gid]?.takeIf { it.isNotBlank() }?.let {
                        tapGroupNameById[destFile.nameWithoutExtension] = it
                    }
                }
                processed.add(msg.recordId)
                newlyProcessedIds.add(msg.recordId)
                decryptedNotifications.add(
                    decryptedNotificationTitle(
                        file = destFile,
                        mediaType = msg.mediaType,
                        fallback = msg.notificationTitle,
                    ),
                )
                messagesToDelete.getOrPut(deleteBucket) { mutableListOf() }.add(msg.recordId)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                failures.add(error)
            }
        }

        processedStore.markProcessed(newlyProcessedIds, accountUid = uid)
        siblingDeviceStore.markProcessed(newlyDetectedSiblingIds, accountUid = uid)
        ensureActiveAccount(uid)

        // Make newly decrypted taps available to the UI immediately BEFORE server ack/delete round trips.
        if (decryptedNotifications.isNotEmpty()) {
            loadLocalInbox(uid)
            if (isAppInForeground()) {
                // One light foreground cue per delivery batch (1:1 CKContainer+Messages.swift:584).
                hapticsEngine?.play(HapticCue.TAP)
            } else {
                reconcileInboxNotifications(alertNewArrival = true, uid = uid)
            }
        } else if (failures.isEmpty()) {
            notificationHelper?.clearPendingSyncPlaceholder()
        }

        // 3. Persist VideoReceipts directly to Firestore and run collective VideoEnvelope cleanup
        //    only once every expected receipt hash in the signed manifest is persisted (1:1 Apple parity).
        //    Never delete an envelope if receipt persistence failed.
        val receiptResult = if (receiptsToSave.isEmpty()) null else runCatching {
            ensureActiveAccount(uid)
            backend.saveVideoReceipts(receiptsToSave)
        }
        receiptResult?.onFailure(failures::add)
        val receiptsPersistedOnServer = receiptResult?.isSuccess == true

        // Only evaluate newly written receipts for cleanup after confirming server persistence succeeded.
        if (receiptsPersistedOnServer) {
            val allKnownReceipts = scan.videoReceipts + receiptsToSave
            val postReceiptPlan = videoEnvelopeCodec.planInbox(
                headers = scan.videoEnvelopeHeaders.map { it.toHeader() },
                receipts = allKnownReceipts.map { it.toHeader() },
                recipientUid = uid,
                processedIds = processed,
            )
            for (key in postReceiptPlan.completed) {
                val env = envelopeById[key.groupId to key.envelopeId] ?: continue
                val pair = env.scope to (env.groupId to env.envelopeId)
                if (pair !in completedEnvelopesToCleanup) {
                    completedEnvelopesToCleanup.add(pair)
                }
            }
        }

        for ((scope, groupAndEnv) in completedEnvelopesToCleanup) {
            val (groupId, envelopeId) = groupAndEnv
            val deleted = runCatching {
                ensureActiveAccount(uid)
                backend.deleteVideoEnvelope(scope = scope, groupId = groupId, envelopeId = envelopeId)
            }
            deleted.onFailure(failures::add)
            if (deleted.getOrNull() == false) {
                failures += IOException("Video envelope cleanup failed.")
            }
        }

        // 4. Delete delivered individual Message records in chunks of 50.
        for ((bucket, ids) in messagesToDelete) {
            val (scope, groupId) = bucket
            for (chunk in ids.chunked(BATCH_CHUNK_SIZE)) {
                val deleted = runCatching {
                    ensureActiveAccount(uid)
                    backend.deleteMessages(scope = scope, groupId = groupId, recordIds = chunk)
                }
                deleted.onFailure(failures::add)
                val deletedCount = deleted.getOrDefault(0)
                if (deletedCount < chunk.size) {
                    failures += CloudSyncError.PartialCleanup(deletedCount, chunk.size - deletedCount)
                }
            }
        }

        val outcome = when {
            decryptedNotifications.isNotEmpty() -> InboxSyncOutcome.NEW_DATA
            failures.isNotEmpty() -> InboxSyncOutcome.FAILED
            else -> InboxSyncOutcome.NO_DATA
        }
        return InboxSyncResult(outcome, failures.firstOrNull())
    }

    private fun embedMetadataOrFallback(
        workingFile: File,
        mediaType: CaptureMediaType,
        metadata: PlaybackMetadata,
    ): ByteArray {
        when (mediaType) {
            CaptureMediaType.PHOTO -> runCatching {
                try {
                    FlashpaperMetadataCodec.writePhotoMetadata(workingFile, metadata)
                } catch (error: Exception) {
                    if (metadata.avatarData == null) throw error
                    // A large camera EXIF segment can leave too little space for a portrait.
                    FlashpaperMetadataCodec.writePhotoMetadata(workingFile, metadata.copy(avatarData = null))
                }
            }
            CaptureMediaType.VIDEO -> runCatching {
                FlashpaperMetadataCodec.writeVideoMetadata(workingFile, metadata)
            }
        }
        return workingFile.readBytes()
    }

    // Retain the delivery record's IDs even if an older phone omitted the movie tags.
    // The local file hint never changes the encrypted payload or exported movie bytes.
    private fun rememberMovieSender(file: File, uid: String, group: String?) {
        if (uid.isBlank()) return
        runCatching {
            android.system.Os.setxattr(file.path, "user.flashpaper.sender", uid.encodeToByteArray(), 0)
            if (!group.isNullOrBlank()) android.system.Os.setxattr(file.path, "user.flashpaper.group", group.encodeToByteArray(), 0)
        }
    }

    private fun buildInboxTapFromFile(file: File): InboxTap {
        val mediaType = if (
            file.extension.equals("mp4", ignoreCase = true) ||
            file.extension.equals("mov", ignoreCase = true)
        ) {
            CaptureMediaType.VIDEO
        } else {
            CaptureMediaType.PHOTO
        }

        val embedded = runCatching {
            when (mediaType) {
                CaptureMediaType.PHOTO -> FlashpaperMetadataCodec.readPhotoMetadata(file)
                CaptureMediaType.VIDEO -> FlashpaperMetadataCodec.readVideoMetadata(file)
            }
        }.getOrElse {
            PlaybackMetadata(capturedAtEpochMs = file.lastModified().takeIf { it > 0L } ?: clockMs())
        }

        fun hint(field: String) = runCatching {
            android.system.Os.getxattr(file.path, "user.flashpaper.$field").decodeToString()
        }.getOrNull()
        val metadata = if (mediaType == CaptureMediaType.VIDEO && embedded.senderName.senderDisplayName() == null) {
            embedded.copy(senderUid = hint("sender") ?: embedded.senderUid, groupId = hint("group") ?: embedded.groupId)
        } else embedded

        return InboxTap(
            id = file.nameWithoutExtension,
            filePath = file.absolutePath,
            mediaType = mediaType,
            groupId = metadata.groupId,
            senderUid = metadata.senderUid,
            receivedAtEpochMs = metadata.capturedAtEpochMs,
            metadata = metadata,
        )
    }

    private fun decryptedNotificationTitle(
        file: File,
        mediaType: CaptureMediaType,
        fallback: String,
    ): String {
        val embedded = runCatching {
            when (mediaType) {
                CaptureMediaType.PHOTO -> FlashpaperMetadataCodec.readPhotoMetadata(file)
                CaptureMediaType.VIDEO -> FlashpaperMetadataCodec.readVideoMetadata(file)
            }
        }.getOrNull()
        val sender = embedded?.senderName.senderDisplayName()
        if (sender != null) {
            return when (mediaType) {
                CaptureMediaType.PHOTO -> NotificationHelper.formatPhotoFrom(sender)
                CaptureMediaType.VIDEO -> NotificationHelper.formatVideoFrom(sender)
            }
        }
        return fallback.ifBlank {
            when (mediaType) {
                CaptureMediaType.PHOTO -> "New Photo"
                CaptureMediaType.VIDEO -> "New Video"
            }
        }
    }

    private suspend fun safeReadPreferences(): Preferences = dataStore.data
        .catch { error ->
            if (error is java.io.IOException) emit(emptyPreferences()) else throw error
        }
        .first()

    companion object {
        private const val BATCH_CHUNK_SIZE = 50
        private const val SIBLING_DEVICE_KEY_NAME = "sibling_device_message_record_names"
        private val LEGACY_INBOX_METADATA = Regex("""\..+\.(?:jpg|mp4)\.meta\.json""")

        internal fun messageContextAad(groupId: String?, recipientUid: String): ByteArray =
            "Flashpaper/message/v2\u0000${groupId.orEmpty()}\u0000$recipientUid".toByteArray(Charsets.UTF_8)

        /**
         * Returns confirmed cross-platform phone members of an owned non-read-only group eligible to receive
         * bridged cloud media from a non-owner sender (matches iOS `CKContainer+Messages.bridgeTargetMemberships`; F045).
         */
        internal fun bridgeTargetMemberships(
            group: FlashGroup,
            ownerUid: String,
            senderUid: String,
            createdAtEpochMs: Long,
            memberships: List<PhoneMembership>,
        ): List<PhoneMembership> {
            if (!group.isOwned || group.ownerUid != ownerUid || group.isReadOnly) return emptyList()
            if (senderUid.isBlank() || senderUid == ownerUid) return emptyList()
            val canonicalGroup = membershipGroupId(group.id)
            val cutoff = if (createdAtEpochMs <= Long.MAX_VALUE - PeerDriveMedia.DAY_MS) {
                createdAtEpochMs + PeerDriveMedia.DAY_MS
            } else {
                Long.MAX_VALUE
            }
            return memberships.filter { row ->
                row.owned &&
                    row.state == PhoneMembership.State.MEMBER &&
                    membershipGroupId(row.group) == canonicalGroup &&
                    row.generation <= cutoff
            }
        }

        /** Deterministic UUIDv5 matching iOS `deterministicBridgeTransferID(groupID:recordName:)` (F045). */
        internal fun deterministicBridgeTransferId(groupId: String, recordId: String): UUID =
            deterministicUuidV5("Flashpaper/cloud-to-phone-bridge/v1\u0000${membershipGroupId(groupId)}\u0000$recordId")

        /** Stable per-send transfer UUID preventing duplicate iPhone deliveries on retry (F162). */
        internal fun deterministicSendTransferId(groupId: String, sendId: String): UUID =
            runCatching { UUID.fromString(sendId) }.getOrElse {
                deterministicUuidV5("Flashpaper/send-media/v1\u0000${membershipGroupId(groupId)}\u0000$sendId")
            }

        private fun deterministicUuidV5(input: String): UUID {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            digest[6] = ((digest[6].toInt() and 0x0F) or 0x50).toByte()
            digest[8] = ((digest[8].toInt() and 0x3F) or 0x80).toByte()
            val buf = java.nio.ByteBuffer.wrap(digest, 0, 16)
            return UUID(buf.long, buf.long)
        }

        val KEY_AUTO_FLUSH_POLICY: Preferences.Key<String> =
            stringPreferencesKey("auto_flush_server_messages_policy")
        val KEY_LAST_AUTO_FLUSH_EPOCH_MS: Preferences.Key<Long> =
            longPreferencesKey("last_auto_flush_server_messages_date")
        private val KEY_AUTO_FLUSH_LEGACY_OWNER =
            stringPreferencesKey("auto_flush_server_messages_legacy_owner")

        internal fun autoFlushPolicyKey(accountUid: String): Preferences.Key<String> =
            stringPreferencesKey("${KEY_AUTO_FLUSH_POLICY.name}.$accountUid")

        internal fun autoFlushLastRunKey(accountUid: String): Preferences.Key<Long> =
            longPreferencesKey("${KEY_LAST_AUTO_FLUSH_EPOCH_MS.name}.$accountUid")

        private fun autoFlushMigrationKey(accountUid: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("auto_flush_server_messages_migrated.$accountUid")
    }
}

/** The same bounded, processed profile picture for flashes and confirmed phone members. */
internal suspend fun FlashUser.profileJPEG(context: Context?): ByteArray? {
    val local = localAvatarPath?.let(::File)
    if (local != null && local.isFile && local.length() in 1L..32_768L) {
        runCatching { local.readBytes() }.getOrNull()?.let { return it }
    }
    val app = context ?: return null
    val url = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(avatarUrl) ?: return null
    return kotlinx.coroutines.withTimeoutOrNull(1800) {
        val request = ImageRequest.Builder(app).data(url).size(256).allowHardware(false).build()
        val image = app.imageLoader.execute(request).image ?: return@withTimeoutOrNull null
        val output = java.io.ByteArrayOutputStream()
        image.toBitmap().compress(android.graphics.Bitmap.CompressFormat.JPEG, 87, output)
        AvatarImageProcessor.compressProfileAvatar(output.toByteArray())
    }
}
