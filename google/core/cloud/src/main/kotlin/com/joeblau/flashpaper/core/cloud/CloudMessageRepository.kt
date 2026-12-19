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
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageException
import com.joeblau.flashpaper.core.crypto.DeliveryPlan
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.SealedPayload
import com.joeblau.flashpaper.core.crypto.SealedVideoEnvelope
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeHeader
import com.joeblau.flashpaper.core.crypto.VideoReceiptHeader
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
        val created = entry.properties["created"]?.toLongOrNull()
        created != null && nowEpochMs - created > 60_000 && entry.properties["sender"] == currentUid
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
 * Complete thread-safe in-memory [RemoteMessageStoreBackend] supporting multi-user encrypted
 * photos, legacy videos, shared `VideoEnvelope` v1, capability receipts, collective cleanup,
 * and flush/auto-flush video-protection testing when Firebase is absent.
 */
class InMemoryMessageStoreBackend : RemoteMessageStoreBackend {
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

    override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult {
        val groupIds = groups.map { it.id }.toSet()
        val addressedMessages = messages.values.filter { msg ->
            msg.recipientUid == recipientUid && (msg.groupId == null || msg.groupId in groupIds)
        }
        val headers = videoEnvelopes.values.filter { env -> env.groupId in groupIds }
        val receipts = videoReceipts.values.filter { rec -> rec.groupId in groupIds }
        return RemoteInboxScanResult(
            messages = addressedMessages,
            videoEnvelopeHeaders = headers,
            videoReceipts = receipts,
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
            val scope = msg.groupId?.let { groupScopeById[it] } ?: msg.scope
            records.add(
                FlushableServerRecord(
                    recordId = msg.recordId,
                    recordType = CloudRecordType.MESSAGE,
                    scope = scope,
                    groupId = msg.groupId,
                    createdAtEpochMs = msg.createdAtEpochMs,
                    recipientUid = msg.recipientUid,
                    creatorUid = msg.senderUid,
                ),
            )
        }
        for (env in videoEnvelopes.values) {
            val scope = groupScopeById[env.groupId] ?: env.scope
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
            val scope = groupScopeById[rec.groupId] ?: rec.scope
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
    fun orphanedDeliveryIds(
        files: List<PersonalDrive.Entry>,
        senderUid: String,
        liveStoragePaths: Set<String>,
        nowEpochMs: Long,
    ): List<String> = files.mapNotNull { file ->
        val created = file.properties["created"]?.toLongOrNull() ?: return@mapNotNull null
        val eligible = nowEpochMs - created > 60_000 && file.properties["sender"] == senderUid
        file.id.takeIf { eligible && "drive:${file.id}" !in liveStoragePaths }
    }
}

/**
 * Personal Drive ciphertext with Firestore delivery records and read-only legacy downloads.
 */
class FirestoreMessageStoreBackend(private val auth: GoogleAuthRepository) : RemoteMessageStoreBackend {
    private val db: FirebaseFirestore
        get() = FirebaseFirestore.getInstance()
    private val storage: FirebaseStorage
        get() = FirebaseStorage.getInstance()

    private suspend fun activeRoster(groupId: String): Pair<com.google.firebase.firestore.DocumentSnapshot, Set<String>> {
        val group = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
            .get(com.google.firebase.firestore.Source.SERVER).await()
        if (!group.exists()) throw CloudSyncError.PermissionDenied("The group is no longer active.")
        val ownerUid = group.getString("ownerUid")?.takeIf { it.isNotBlank() }
            ?: throw CloudSyncError.PermissionDenied("The group owner is unavailable.")
        val memberUids = (group.get("memberUids") as? List<*>)?.map {
            it as? String ?: throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
        } ?: throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
        val rawMembers = group.get("members") as? List<*>
            ?: throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
        val rosterUids = rawMembers.map { entry ->
            val member = entry as? Map<*, *> ?: throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
            val uid = member["uid"] as? String ?: throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
            val accepted = member["isAccepted"] == true || member["isOwner"] == true
            if (!accepted || (uid == ownerUid) != (member["isOwner"] == true)) {
                throw CloudSyncError.PermissionDenied("The group roster is unavailable.")
            }
            uid
        }
        if (ownerUid !in memberUids || memberUids.size != memberUids.toSet().size ||
            rosterUids.size != rosterUids.toSet().size || memberUids.toSet() != rosterUids.toSet() ||
            group.getLong("userCount")?.toInt()?.let { it != memberUids.size } == true
        ) {
            throw CloudSyncError.PermissionDenied("The group membership changed. Refresh the group and try again.")
        }
        return group to memberUids.toSet()
    }

    override suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> {
        val (_, participants) = activeRoster(group.id)
        if (senderUid !in participants) throw CloudSyncError.PermissionDenied("You are no longer a member of this group.")
        return participants - senderUid
    }

    private suspend fun addresses(groupId: String?, uids: List<String>): Map<String, String> {
        val id = groupId ?: throw CloudSyncError.PermissionDenied("The group is unavailable.")
        val groupRef = db.collection(CloudSchema.COLLECTION_GROUPS).document(id)
        val (roster, participants) = activeRoster(id)
        val resolved = LinkedHashMap<String, String>()
        for (uid in uids.distinct()) {
            if (uid !in participants) {
                throw CloudSyncError.PermissionDenied("The group membership changed. Refresh the group and try again.")
            }
            val ownerEmail = roster.takeIf { it.getString("ownerUid") == uid }?.getString("ownerDriveEmail")
            val member = if (ownerEmail == null) {
                runCatching { groupRef.collection("members").document(uid).get(com.google.firebase.firestore.Source.SERVER).await() }
                    .getOrNull()
            } else null
            val address = ownerEmail
                ?: member?.takeIf { it.exists() && it.getBoolean("isAccepted") == true && it.getString("uid") == uid }
                    ?.getString("driveEmail")
                ?: db.collection(CloudSchema.COLLECTION_USERS).document(uid)
                    .get(com.google.firebase.firestore.Source.SERVER).await().getString("email")
            resolved[uid] = address?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw CloudSyncError.PermissionDenied("A recipient needs to reconnect their Google account.")
        }
        return resolved
    }

    override suspend fun validateRecipients(groupId: String?, recipientUids: List<String>) {
        if (recipientUids.isNotEmpty()) addresses(groupId, recipientUids)
    }

    private suspend fun download(path: String, limit: Long): ByteArray {
        if (!path.startsWith("drive:")) return storage.reference.child(path).getBytes(limit).await()
        val uid = auth.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
        return auth.drive.download(uid, path.removePrefix("drive:"), limit)
    }

    // Only the Drive owner can remove a delivery. Confirm receipt cleanup against the server,
    // never a stale offline cache, and only consider files this app created for this account.
    suspend fun collectDeliveredFiles(uid: String, deletedGroupId: String? = null) = auth.drive.withDeliveryLock {
        check(auth.currentUidOrNull() == uid)
        collectOrphanedDriveDeliveries(
            deliveries = auth.drive.deliveries(uid),
            currentUid = uid,
            nowEpochMs = System.currentTimeMillis(),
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
                val payload = hashMapOf<String, Any?>(
                    "recordId" to msg.recordId,
                    "recordType" to CloudRecordType.MESSAGE,
                    "groupId" to msg.groupId,
                    "creatorUid" to msg.senderUid,
                    CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue to msg.recipientUid,
                    CloudSchema.MessageKey.NOTIFICATION.rawValue to msg.notificationTitle,
                    CloudSchema.MessageKey.SENDER_SIGNING_KEY.rawValue to Blob.fromBytes(msg.senderSigningPublicKey),
                    CloudSchema.MessageKey.MEDIA.rawValue to Blob.fromBytes(msg.ephemeralPublicKey),
                    CloudSchema.MessageKey.SIGNATURE.rawValue to Blob.fromBytes(msg.signature),
                    "mediaType" to msg.mediaType.name,
                    "createdAtEpochMs" to msg.createdAtEpochMs,
                )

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
        val payload = hashMapOf<String, Any?>(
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
        )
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
    ): ScanItems<RemoteEncryptedMessage> = coroutineScope {
        val queries = RECIPIENT_QUERY_FIELDS.map { field ->
            async { captureScan { collection.whereEqualTo(field, recipientUid).get(com.google.firebase.firestore.Source.SERVER).await() } }
        }.awaitAll()
        val documents = queries.mapNotNull { it.getOrNull() }
            .flatMap { it.documents }
            .distinctBy { it.reference.path }
        val parsed = documents.map { doc ->
            async { captureScan { parseMessageDoc(doc, groupId(doc), scope, budget) } }
        }.awaitAll()
        ScanItems(
            items = parsed.mapNotNull { it.getOrNull() },
            failures = queries.mapNotNull { it.exceptionOrNull() } + parsed.mapNotNull { it.exceptionOrNull() },
        )
    }

    override suspend fun scanInbox(groups: List<FlashGroup>, recipientUid: String): RemoteInboxScanResult =
        coroutineScope {
            val budget = InboxDownloadBudget()
            val eligibleGroups = groups.filterNot {
                it.isOwned && it.shareUrl == null && it.members.none { m -> m.uid != it.ownerUid }
            }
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
                        )
                    }
                    val envelopesDeferred = async {
                        val result = captureScan {
                            groupRef.collection(CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES).get(server).await()
                                .documents.mapNotNull { doc ->
                                    val manifest = doc.getBlob(CloudSchema.MessageKey.VIDEO_MANIFEST.rawValue)?.toBytes()
                                        ?: return@mapNotNull null
                                    val signature = doc.getBlob(CloudSchema.MessageKey.MANIFEST_SIGNATURE.rawValue)?.toBytes()
                                        ?: return@mapNotNull null
                                    RemoteVideoEnvelopeRecord(
                                        envelopeId = doc.id,
                                        groupId = group.id,
                                        scope = scope,
                                        senderUid = doc.getString("creatorUid").orEmpty(),
                                        manifestBytes = manifest,
                                        manifestSignature = signature,
                                        createdAtEpochMs = doc.getLong("createdAtEpochMs") ?: System.currentTimeMillis(),
                                    )
                                }
                        }
                        ScanItems(result.getOrDefault(emptyList()), listOfNotNull(result.exceptionOrNull()))
                    }
                    val receiptsDeferred = async {
                        val result = captureScan {
                            groupRef.collection(CloudSchema.SUBCOLLECTION_VIDEO_RECEIPTS).get(server).await()
                                .documents.mapNotNull { doc ->
                                    val envId = doc.getString(CloudSchema.MessageKey.VIDEO_REFERENCE.rawValue)
                                        ?: doc.getString("envelopeId")
                                        ?: return@mapNotNull null
                                    RemoteVideoReceiptRecord(
                                        receiptId = doc.id,
                                        envelopeId = envId,
                                        groupId = group.id,
                                        scope = scope,
                                        createdAtEpochMs = doc.getLong("createdAtEpochMs") ?: 0L,
                                    )
                                }
                        }
                        ScanItems(result.getOrDefault(emptyList()), listOfNotNull(result.exceptionOrNull()))
                    }
                    Triple(messagesDeferred.await(), envelopesDeferred.await(), receiptsDeferred.await())
                }
            }

            val publicMessagesDeferred = async {
                scanAddressedMessages(
                    collection = db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES),
                    recipientUid = recipientUid,
                    scope = CloudDatabaseScope.PUBLIC,
                    groupId = { doc -> doc.getString("groupId") },
                    budget = budget,
                )
            }

            val groupResults = groupScans.awaitAll()
            val collectedMessages = ArrayList<RemoteEncryptedMessage>()
            val collectedEnvelopes = ArrayList<RemoteVideoEnvelopeRecord>()
            val collectedReceipts = ArrayList<RemoteVideoReceiptRecord>()
            val failures = ArrayList<Throwable>()
            for ((messages, envelopes, receipts) in groupResults) {
                collectedMessages.addAll(messages.items)
                collectedEnvelopes.addAll(envelopes.items)
                collectedReceipts.addAll(receipts.items)
                failures.addAll(messages.failures + envelopes.failures + receipts.failures)
            }
            val publicMessages = publicMessagesDeferred.await()
            collectedMessages.addAll(publicMessages.items)
            failures.addAll(publicMessages.failures)

            RemoteInboxScanResult(
                messages = collectedMessages,
                videoEnvelopeHeaders = collectedEnvelopes,
                videoReceipts = collectedReceipts,
                failures = failures,
                downloadBudget = budget,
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
        val path = snapshot.getString("ciphertextStoragePath")
            ?: CloudSchema.videoEnvelopeStoragePath(groupId, envelopeId)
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

    override suspend fun deleteMessages(
        scope: CloudDatabaseScope,
        groupId: String?,
        recordIds: List<String>,
    ): Int = coroutineScope {
        val currentUid = auth.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
        var deleted = 0
        for (chunk in recordIds.chunked(BATCH_CHUNK_SIZE)) {
            val candidates = chunk.map { id ->
                id to if (groupId != null && scope != CloudDatabaseScope.PUBLIC) {
                    db.collection(CloudSchema.COLLECTION_GROUPS)
                        .document(groupId)
                        .collection(CloudSchema.SUBCOLLECTION_MESSAGES)
                        .document(id)
                } else {
                    db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES).document(id)
                }
            }
            val docRefs = candidates.map { (id, docRef) ->
                async {
                    runCatching {
                        val document = docRef.get(Source.SERVER).await()
                        val recipientUid = document.getString(CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue)
                            ?: document.getString("recipientUid")
                        if (document.exists() && id.startsWith(MessageRoutingHelper.LEGACY_MOVIE_PREFIX) &&
                            recipientUid != currentUid
                        ) {
                            return@runCatching null
                        }
                        val pointer = document.getString("ciphertextStoragePath")
                            ?: document.getString("ciphertextPath")
                            ?: CloudSchema.messageAssetStoragePath(groupId ?: "public", id, "ciphertext")
                        if (!pointer.startsWith("drive:")) {
                            try {
                                storage.reference.child(pointer).delete().await()
                            } catch (error: StorageException) {
                                if (error.errorCode != StorageException.ERROR_OBJECT_NOT_FOUND) throw error
                            }
                        }
                        docRef
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()

            if (docRefs.isEmpty()) continue
            val batchOk = runCatching {
                val batch = db.batch()
                for (docRef in docRefs) batch.delete(docRef)
                batch.commit().await()
            }.isSuccess
            if (batchOk) {
                deleted += docRefs.size
            } else {
                for (docRef in docRefs) {
                    if (runCatching { docRef.delete().await() }.isSuccess) deleted += 1
                }
            }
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
        val eligibleGroups = groups.filterNot {
            it.isOwned && it.shareUrl == null && it.members.none { m -> m.uid != it.ownerUid }
        }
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
            val snapshots = RECIPIENT_QUERY_FIELDS.map { field ->
                db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
                    .whereEqualTo(field, currentUserUid)
                    .get(com.google.firebase.firestore.Source.SERVER)
                    .await()
            }
            snapshots.flatMap { it.documents }.distinctBy { it.reference.path }.map { doc ->
                flushableHeader(
                    recordId = doc.id,
                    scope = CloudDatabaseScope.PUBLIC,
                    groupId = doc.getString("groupId"),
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
        val senderSigning = doc.getBlob(CloudSchema.MessageKey.SENDER_SIGNING_KEY.rawValue)?.toBytes() ?: return null
        val ephemeral = doc.getBlob(CloudSchema.MessageKey.MEDIA.rawValue)?.toBytes() ?: return null
        val signature = doc.getBlob(CloudSchema.MessageKey.SIGNATURE.rawValue)?.toBytes() ?: return null
        val storagePath = doc.getString("ciphertextStoragePath") ?: return null
        val ciphertext = budget.withDownload(MAX_MEDIA_DOWNLOAD_BYTES) {
            download(storagePath, MAX_MEDIA_DOWNLOAD_BYTES)
        }
        val mediaType = runCatching {
            CaptureMediaType.valueOf(doc.getString("mediaType") ?: CaptureMediaType.PHOTO.name)
        }.getOrDefault(CaptureMediaType.PHOTO)

        return RemoteEncryptedMessage(
            recordId = doc.id,
            groupId = groupId,
            scope = scope,
            senderUid = doc.getString("creatorUid").orEmpty(),
            recipientUid = doc.getString(CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue)
                ?: doc.getString(LEGACY_RECIPIENT_UID_FIELD).orEmpty(),
            mediaType = mediaType,
            notificationTitle = doc.getString(CloudSchema.MessageKey.NOTIFICATION.rawValue).orEmpty(),
            senderSigningPublicKey = senderSigning,
            ephemeralPublicKey = ephemeral,
            ciphertext = ciphertext,
            signature = signature,
            createdAtEpochMs = doc.getLong("createdAtEpochMs") ?: System.currentTimeMillis(),
        )
    }

    companion object {
        private const val BATCH_CHUNK_SIZE = 50
        private const val MAX_MEDIA_DOWNLOAD_BYTES = 50L * 1024L * 1024L
        private const val MAX_VIDEO_DOWNLOAD_BYTES = VideoEnvelopeCodec.MAX_VIDEO_BYTES + 28L
        private const val LEGACY_RECIPIENT_UID_FIELD = "recipientUid"
        internal val RECIPIENT_QUERY_FIELDS = listOf(
            CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue,
            LEGACY_RECIPIENT_UID_FIELD,
        )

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

    private val processedStore = ProcessedMessageStore(dataStore)
    private val refreshCoordinator = InboxRefreshCoordinator(scope)
    private val firestoreBackend: FirestoreMessageStoreBackend by lazy { FirestoreMessageStoreBackend(authRepository) }
    private val parsedInboxTapCache = ConcurrentHashMap<InboxFileCacheKey, InboxTap>()
    // Ephemeral in-memory tap -> group metadata for notification copy without ever writing IDs into EXIF/MP4.
    private val tapGroupNameById = ConcurrentHashMap<String, String>()
    private val tapGroupIdById = ConcurrentHashMap<String, String>()
    private val consumedTapIds = ConcurrentHashMap.newKeySet<String>()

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
            authRepository.authState.collect { state ->
                if (state is AuthState.Loading) return@collect
                val user = (state as? AuthState.SignedIn)?.user
                autoFlushPolicyAccountUid = user?.uid
                if (user == null) {
                    _autoFlushPolicy.value = AutoFlushPolicy.OFF
                    loadedInboxUid = null
                    parsedInboxTapCache.clear()
                    tapGroupNameById.clear()
                    tapGroupIdById.clear()
                    consumedTapIds.clear()
                    _inboxTaps.value = emptyList()
                    _autoFlushPolicy.value = AutoFlushPolicy.OFF
                    notificationHelper?.reconcileInboxNotifications(emptyList(), alertNewArrival = false)
                } else {
                    migrateAutoFlushPolicyIfNeeded(user.uid)
                    val prefs = safeReadPreferences()
                    if (authRepository.currentUidOrNull() != user.uid) return@collect
                    _autoFlushPolicy.value = AutoFlushPolicy.fromRaw(prefs[autoFlushPolicyKey(user.uid)])
                    loadLocalInbox(user.uid)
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
    ): Result<Unit> = withContext(ioDispatcher) {
        if (!file.exists() || !file.isFile) {
            return@withContext Result.failure(
                CloudSyncError.ValidationError("Media file does not exist: ${file.path}"),
            )
        }

        val user = authRepository.currentUserOrNull()
            ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())
        _isUploading.value = true
        val workingFile = File(
            MediaStoragePaths.outboxDirectory(rootDir, user.uid).apply { mkdirs() },
            "${MediaStoragePaths.sortableTimestampUuid(clockMs())}.${if (mediaType == CaptureMediaType.PHOTO) "jpg" else "mp4"}",
        )
        try {
            runCatching {
                val backend = activeBackend()
                val recipientUids = backend.refreshRecipientUids(group, user.uid)
                val groupName = group.name.trim().ifEmpty { "Group" }
                val phones = peerPush?.memberships().orEmpty().filter {
                    it.state == com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER &&
                        it.owned == group.isOwned && (if (it.owned) group.ownerUid == user.uid && group.id.equals(it.group, true)
                        else it.cameraId == group.id)
                }
                if (recipientUids.isEmpty() && phones.isEmpty()) {
                    throw CloudSyncError.NoRecipientsInGroup(groupName = groupName)
                }

                val enrichedMetadata = metadata.copy(
                    avatarData = if (metadata.hasExactLocation) {
                        user.profileJPEG(context)?.let { java.util.Base64.getEncoder().encodeToString(it) }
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

                suspend fun queuePhones() {
                    requireNotNull(peerPush).media.enqueue(
                        payloadBytes, if (mediaType == CaptureMediaType.PHOTO) 1 else 3, phones,
                        sender = enrichedMetadata.senderName,
                    )
                }
                if (recipientUids.isEmpty()) return@runCatching queuePhones()

                val signingPair = pkiRepository.localSigningKeyPair()
                    ?: throw CloudSyncError.MissingSigningKeys()
                val recipientKeys = pkiRepository.fetchRecipientPublicKeys(recipientUids.toList())
                val plan = videoEnvelopeCodec.planDelivery(
                    captureMediaType = mediaType,
                    isReadOnly = group.isReadOnly,
                    recipientKeys = recipientKeys,
                    expectedCount = recipientUids.size,
                )
                val senderDisplayName = enrichedMetadata.senderName ?: "Flashpaper"
                val notificationTitle = when (mediaType) {
                    CaptureMediaType.PHOTO -> NotificationHelper.formatPhotoFrom(senderDisplayName)
                    CaptureMediaType.VIDEO -> NotificationHelper.formatVideoFrom(senderDisplayName)
                }

                val targetScope = when {
                    group.isReadOnly -> CloudDatabaseScope.PUBLIC
                    group.isOwned -> CloudDatabaseScope.PRIVATE
                    else -> CloudDatabaseScope.SHARED
                }

                if (authRepository.currentUidOrNull() != user.uid) {
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                }
                if (plan !is DeliveryPlan.MissingRecipientKeys && plan !is DeliveryPlan.NoRecipients) {
                    backend.validateRecipients(group.id, recipientUids.toList())
                    if (phones.isNotEmpty()) queuePhones()
                }
                val now = clockMs()
                val allSupportContextAad = recipientKeys.isNotEmpty() &&
                    recipientKeys.all { (it.cryptoVersion ?: 1) >= CloudPkiRepository.CURRENT_CRYPTO_VERSION }

                when (plan) {
                    is DeliveryPlan.NoRecipients ->
                        throw CloudSyncError.NoRecipientsInGroup(groupName = groupName)

                    is DeliveryPlan.MissingRecipientKeys ->
                        throw CloudSyncError.MissingRecipientKeys(
                            groupName = groupName,
                            expectedCount = plan.expectedCount,
                            resolvedCount = plan.resolvedCount,
                        )

                    is DeliveryPlan.SharedVideoEnvelope -> {
                        val sealed: SealedVideoEnvelope = videoEnvelopeCodec.seal(
                            videoBytes = payloadBytes,
                            recipients = plan.recipientAgreementKeys,
                            senderSigningPrivateKey = signingPair.privateKey,
                            groupId = group.id,
                            // Never place plaintext sender names or media titles in Firestore's videoManifest.
                            notification = "",
                            // Bind context AAD automatically once every recipient advertises cryptoVersion >= 2.
                            bindContext = allSupportContextAad,
                        )
                        val record = RemoteVideoEnvelopeRecord(
                            envelopeId = sealed.envelopeId,
                            groupId = group.id,
                            scope = targetScope,
                            senderUid = user.uid,
                            manifestBytes = sealed.manifestBytes,
                            manifestSignature = sealed.manifestSignature,
                            recipientUids = recipientUids.toList(),
                            expectedReceiptHashes = sealed.manifest.packets.values.map { packet ->
                                packet.receiptHash.joinToString("") { byte ->
                                    "%02x".format(Locale.US, byte.toInt() and 0xff)
                                }
                            },
                            createdAtEpochMs = now,
                        )
                        if (authRepository.currentUidOrNull() != user.uid) {
                            throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                        }
                        backend.uploadVideoEnvelope(record, sealed.ciphertext)
                        // Silent FCM push to group recipients is dispatched automatically by the
                        // Firestore onDocumentCreated Cloud Function trigger.
                    }

                    is DeliveryPlan.LegacyPerRecipient -> {
                        val deliveryKeys = plan.recipientDeviceKeys.ifEmpty { recipientKeys }
                        val encryptedRecords = ArrayList<RemoteEncryptedMessage>(deliveryKeys.size)
                        for (recipientKey in deliveryKeys) {
                            val recipientUid = recipientKey.uid
                            val supportsAad = (recipientKey.cryptoVersion ?: 1) >= CloudPkiRepository.CURRENT_CRYPTO_VERSION
                            val aad = if (supportsAad) messageContextAad(groupId = group.id, recipientUid = recipientUid) else null
                            val sealed = pkiCrypto.encrypt(
                                plaintext = payloadBytes,
                                recipientAgreementPublicKey = recipientKey.agreementPublicKey,
                                senderSigningPrivateKey = signingPair.privateKey,
                                additionalData = aad,
                            )
                            val rawId = UUID.randomUUID().toString().uppercase(Locale.US)
                            val recordId = if (mediaType == CaptureMediaType.VIDEO) {
                                MessageRoutingHelper.LEGACY_MOVIE_PREFIX + rawId
                            } else {
                                rawId
                            }
                            encryptedRecords.add(
                                RemoteEncryptedMessage(
                                    recordId = recordId,
                                    groupId = group.id,
                                    scope = targetScope,
                                    senderUid = user.uid,
                                    recipientUid = recipientUid,
                                    mediaType = mediaType,
                                    // Never publish plaintext "Photo/Video from <Name>" in Firestore; derive after decrypting.
                                    notificationTitle = "",
                                    senderSigningPublicKey = signingPair.publicKey,
                                    ephemeralPublicKey = sealed.ephemeralPublicKey,
                                    ciphertext = sealed.ciphertext,
                                    signature = sealed.signature,
                                    createdAtEpochMs = now,
                                ),
                            )
                        }
                        if (authRepository.currentUidOrNull() != user.uid) {
                            throw CloudSyncError.AccountUnavailable("Signed-in account changed during media upload.")
                        }
                        backend.uploadEncryptedMessages(encryptedRecords)
                        // Silent FCM push to group recipients is dispatched automatically by the
                        // Firestore onDocumentCreated Cloud Function trigger.
                    }
                }
            }
        } finally {
            workingFile.delete()
            MediaStoragePaths.cleanUpEncryptedOutbox(rootDir, user.uid)
            _isUploading.value = false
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
            var passOutcome = InboxSyncOutcome.FAILED
            try {
                val passResult = performSyncPass(uid)
                passOutcome = passResult.outcome
                passResult
            } catch (t: Throwable) {
                InboxSyncResult(InboxSyncOutcome.FAILED, t)
            } finally {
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
     * Suppresses the tap immediately, then deletes the inbox media file after the user swipes it away.
     * Any hard-linked or copied Saved Tap entry in the separate Saved Taps directory remains intact.
     */
    override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
        consumedTapIds.add(tapId)
        val target = _inboxTaps.value.firstOrNull { it.id == tapId }
        _inboxTaps.update { taps -> taps.filterNot { it.id == tapId } }
        return withContext(ioDispatcher) {
            runCatching {
                val uid = authRepository.currentUidOrNull()
                if (target != null) {
                    parsedInboxTapCache.keys.removeIf { it.filePath == target.filePath }
                    val mediaFile = File(target.filePath)
                    if (mediaFile.exists()) {
                        mediaFile.delete()
                    }
                }
                tapGroupNameById.remove(tapId)
                tapGroupIdById.remove(tapId)
                if (uid != null) {
                    loadLocalInbox(uid)
                } else {
                    _inboxTaps.update { taps -> taps.filterNot { it.id == tapId } }
                }
                reconcileInboxNotifications(alertNewArrival = false, uid = uid)
                Unit
            }
        }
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
    ): Result<MessageFlushReport> = withContext(ioDispatcher) {
        runCatching {
            authRepository.awaitSessionRestored()
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val backend = activeBackend()
            val headers = backend.scanFlushableHeaders(groups = groupsProvider(), currentUserUid = uid)
            ensureActiveAccount(uid)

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
                    )
                ) {
                    val bucket = header.scope to header.groupId
                    matchedByBucket.getOrPut(bucket) { mutableListOf() }.add(header.recordId)
                }
            }

            val matchedCount = matchedByBucket.values.sumOf { it.size }
            if (matchedCount == 0) {
                return@runCatching MessageFlushReport(
                    scannedCount = scannedCount,
                    matchedCount = 0,
                    deletedCount = 0,
                    failedCount = 0,
                )
            }

            var deletedCount = 0
            var failedCount = 0
            for ((bucket, ids) in matchedByBucket) {
                val (scope, groupId) = bucket
                for (chunk in ids.chunked(BATCH_CHUNK_SIZE)) {
                    ensureActiveAccount(uid)
                    val deleted = runCatching {
                        backend.deleteMessages(scope = scope, groupId = groupId, recordIds = chunk)
                    }.getOrElse { 0 }
                    deletedCount += deleted
                    failedCount += (chunk.size - deleted).coerceAtLeast(0)
                }
            }

            MessageFlushReport(
                scannedCount = scannedCount,
                matchedCount = matchedCount,
                deletedCount = deletedCount,
                failedCount = failedCount,
            )
        }
    }

    /**
     * Runs the configured [AutoFlushPolicy] at most once every 6 hours ([Constants.AUTO_FLUSH_AGE_MS]).
     * Returns `Result.success(null)` when disabled (`OFF`) or still inside the 6-hour throttle window.
     */
    suspend fun autoFlushExpiredMessagesIfEnabled(
        nowEpochMs: Long = clockMs(),
    ): Result<MessageFlushReport?> = withContext(ioDispatcher) {
        authRepository.awaitSessionRestored()
        val uid = authRepository.currentUidOrNull()
            ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())
        val prefs = safeReadPreferences()
        val policy = AutoFlushPolicy.fromRaw(prefs[autoFlushPolicyKey(uid)])
        val window = policy.flushWindow ?: return@withContext Result.success(null)

        val lastRun = prefs[autoFlushLastRunKey(uid)]
        if (lastRun != null && nowEpochMs >= lastRun &&
            nowEpochMs - lastRun < Constants.AUTO_FLUSH_AGE_MS
        ) {
            return@withContext Result.success(null)
        }

        val reportResult = flushUndownloadedMessages(window = window, nowEpochMs = nowEpochMs)
        val report = reportResult.getOrNull()
        if (report != null && report.failedCount == 0 && authRepository.currentUidOrNull() == uid) {
            dataStore.edit { mutable ->
                mutable[autoFlushLastRunKey(uid)] = nowEpochMs
            }
        }
        reportResult
    }

    suspend fun setAutoFlushPolicy(policy: AutoFlushPolicy) {
        authRepository.awaitSessionRestored()
        val uid = authRepository.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
        dataStore.edit { prefs ->
            prefs[autoFlushPolicyKey(uid)] = policy.rawValue
            prefs.remove(autoFlushLastRunKey(uid))
        }
        if (authRepository.currentUidOrNull() == uid) _autoFlushPolicy.value = policy
    }

    private fun activeAutoFlushAccountUid(): String? = when (val state = authRepository.authState.value) {
        is AuthState.SignedIn -> state.user.uid
        AuthState.SignedOut -> null
        AuthState.Loading -> autoFlushPolicyAccountUid
    }

    suspend fun clearAutoFlushPolicy(accountUid: String) {
        dataStore.edit { prefs ->
            prefs.remove(autoFlushPolicyKey(accountUid))
            prefs.remove(autoFlushLastRunKey(accountUid))
            prefs.remove(autoFlushMigrationKey(accountUid))
        }
        if (activeAutoFlushAccountUid() == accountUid) {
            _autoFlushPolicy.value = AutoFlushPolicy.OFF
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

    fun loadLocalInbox(uid: String? = authRepository.currentUidOrNull()): List<InboxTap> {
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
            val groupName = tapGroupNameById[tap.id]
                ?: groupId?.let { groupsById[it]?.name?.takeIf(String::isNotBlank) }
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
        val backend = activeBackend()
        val groups = groupsProvider()
        val processed = processedStore.recordNames(uid).toMutableSet()
        val scan = backend.scanInbox(groups = groups, recipientUid = uid)
        ensureActiveAccount(uid)
        val failures = scan.failures.toMutableList()

        val newlyProcessedIds = mutableListOf<String>()
        val decryptedNotifications = mutableListOf<String>()
        val groupNameById = groups.associate { it.id to it.name }
        val messagesToDelete = LinkedHashMap<Pair<CloudDatabaseScope, String?>, MutableList<String>>()
        val receiptsToSave = mutableListOf<RemoteVideoReceiptRecord>()
        val completedEnvelopesToCleanup = mutableListOf<Pair<CloudDatabaseScope, Pair<String, String>>>()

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

        // Unread VideoEnvelopes: download once, verify manifest + ciphertext hash, open atomically to inbox.
        for (key in videoPlan.downloads.distinct()) {
            val env = envelopeById[key.groupId to key.envelopeId] ?: continue
            val allowedSenders = authorizedMembersByGroup[env.groupId] ?: continue
            if (env.senderUid !in allowedSenders) continue
            val senderKey = authoritativeSenders[env.senderUid] ?: continue
            runCatching {
                ensureActiveAccount(uid)
                val ciphertext = backend.downloadVideoEnvelopeCiphertext(
                    groupId = env.groupId,
                    envelopeId = env.envelopeId,
                    downloadBudget = scan.downloadBudget,
                ) ?: return@runCatching
                val manifest = videoEnvelopeCodec.verifyHeader(
                    header = env.toHeader(),
                    expectedSenderSigningPublicKeys = senderKey.flatMap { it.validSigningKeys },
                )
                val sealed = SealedVideoEnvelope(
                    envelopeId = env.envelopeId,
                    groupId = env.groupId,
                    manifest = manifest,
                    manifestBytes = env.manifestBytes,
                    manifestSignature = env.manifestSignature,
                    ciphertext = ciphertext,
                )
                val destFile = MediaStoragePaths.nextInboxFile(
                    rootDir = rootDir,
                    uid = uid,
                    mediaType = CaptureMediaType.VIDEO,
                    capturedAtEpochMs = env.createdAtEpochMs,
                )
                val opened = videoEnvelopeCodec.openToFile(
                    envelope = sealed,
                    recipientUid = uid,
                    recipientAgreementPrivateKey = agreementPair.privateKey,
                    destinationFile = destFile,
                    senderSigningPublicKeys = senderKey.flatMap { it.validSigningKeys },
                    fallbackAgreementPrivateKeys = fallbackPrivateKeys,
                )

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
            }.onFailure(failures::add)
        }

        // 2. Process individual encrypted Message records (photos & legacy videos).
        for (msg in scan.messages) {
            val deleteBucket = msg.scope to msg.groupId
            if (msg.recordId in processed) {
                messagesToDelete.getOrPut(deleteBucket) { mutableListOf() }.add(msg.recordId)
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
                if (!decrypted) throw (lastErr ?: IllegalStateException("Decryption failed"))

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
            }.onFailure(failures::add)
        }

        processedStore.markProcessed(newlyProcessedIds, accountUid = uid)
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
        private val LEGACY_INBOX_METADATA = Regex("""\..+\.(?:jpg|mp4)\.meta\.json""")

        internal fun messageContextAad(groupId: String?, recipientUid: String): ByteArray =
            "Flashpaper/message/v2\u0000${groupId.orEmpty()}\u0000$recipientUid".toByteArray(Charsets.UTF_8)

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
    val url = avatarUrl?.takeIf { it.startsWith("https://") } ?: return null
    return kotlinx.coroutines.withTimeoutOrNull(1800) {
        val request = ImageRequest.Builder(app).data(url).size(256).allowHardware(false).build()
        val image = app.imageLoader.execute(request).image ?: return@withTimeoutOrNull null
        val output = java.io.ByteArrayOutputStream()
        image.toBitmap().compress(android.graphics.Bitmap.CompressFormat.JPEG, 87, output)
        AvatarImageProcessor.compressProfileAvatar(output.toByteArray())
    }
}
