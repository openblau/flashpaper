package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneRoster
import java.io.File
import java.nio.ByteBuffer
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.auth.FirebaseAuth
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PairedContacts
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun ByteArray.web64() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun String.fingerprint() = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray()).web64()

@Serializable
internal data class PeerNotice(val v: Int, val id: String, val sentAt: Long, val kind: String) {
    companion object {
        fun tap() = PeerNotice(1, UUID.randomUUID().toString(), System.currentTimeMillis() / 1000, "tap")
    }
}

/**
 * Authenticated in-band key rotation control packets (`FPK1` / `FPK2`) matching PeerPush.swift 1:1.
 * Older app versions silently ignore `FPK1` without notifying and continue operating on the
 * legacy route until they upgrade, converging seamlessly once both sides update.
 */
internal data class PeerKeyRotate(
    val sentAt: Long,
    val id: UUID,
    val newPublicKey: ByteArray,
    val proof: ByteArray,
) {
    companion object {
        const val MAGIC: Int = 0x46504B31 // "FPK1"
        const val ACK_MAGIC: Int = 0x46504B32 // "FPK2"
        private val PROOF_DOMAIN = "flashpaper/key-rotate/v1".encodeToByteArray()

        fun isRotate(bytes: ByteArray): Boolean =
            bytes.size == 76 && ByteBuffer.wrap(bytes, 0, 4).int == MAGIC

        fun isAck(bytes: ByteArray): Boolean =
            bytes.size == 60 && ByteBuffer.wrap(bytes, 0, 4).int == ACK_MAGIC

        fun create(
            oldKey: AgreementKeyPair,
            newKey: AgreementKeyPair,
            peer: ByteArray,
            sentAt: Long = System.currentTimeMillis() / 1000,
            id: UUID = UUID.randomUUID(),
        ): ByteArray {
            require(!oldKey.publicKey.contentEquals(newKey.publicKey) && !newKey.publicKey.contentEquals(peer))
            val nextChannel = PeerChannel(newKey, peer)
            val idBytes = ByteBuffer.allocate(16)
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .array()
            val proof = PublicKeyCryptography.hmacSha256(
                nextChannel.sendingKey,
                PROOF_DOMAIN + oldKey.publicKey + newKey.publicKey + idBytes,
            ).copyOf(16)
            return ByteBuffer.allocate(76)
                .putInt(MAGIC)
                .putLong(sentAt)
                .put(idBytes)
                .put(newKey.publicKey)
                .put(proof)
                .array()
        }

        fun decodeAndVerify(
            data: ByteArray,
            localKey: AgreementKeyPair,
            oldPeerPublicKey: ByteArray,
            now: Long,
        ): PeerKeyRotate {
            require(data.size == 76)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == MAGIC)
            val sentAt = buf.long
            require(sentAt in now - 86_400..now + 300)
            val id = UUID(buf.long, buf.long)
            val idBytes = data.copyOfRange(12, 28)
            val newPub = data.copyOfRange(28, 60)
            val proof = data.copyOfRange(60, 76)
            require(
                !newPub.contentEquals(localKey.publicKey) &&
                    !newPub.contentEquals(oldPeerPublicKey) &&
                    newPub.any { it != 0.toByte() },
            )
            val nextChannel = PeerChannel(localKey, newPub)
            val expected = PublicKeyCryptography.hmacSha256(
                nextChannel.receivingKey,
                PROOF_DOMAIN + oldPeerPublicKey + newPub + idBytes,
            ).copyOf(16)
            require(MessageDigest.isEqual(proof, expected))
            return PeerKeyRotate(sentAt = sentAt, id = id, newPublicKey = newPub, proof = proof)
        }

        fun encodeAck(
            oldPublicKey: ByteArray,
            id: UUID,
            sentAt: Long = System.currentTimeMillis() / 1000,
        ): ByteArray {
            require(oldPublicKey.size == 32)
            return ByteBuffer.allocate(60)
                .putInt(ACK_MAGIC)
                .putLong(sentAt)
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .put(oldPublicKey)
                .array()
        }

        fun decodeAck(data: ByteArray, expectedOldPublicKey: ByteArray, now: Long): UUID {
            require(data.size == 60)
            val buf = ByteBuffer.wrap(data)
            require(buf.int == ACK_MAGIC)
            val sentAt = buf.long
            require(sentAt in now - 86_400..now + 300)
            val id = UUID(buf.long, buf.long)
            val oldPub = data.copyOfRange(28, 60)
            require(MessageDigest.isEqual(oldPub, expectedOldPublicKey))
            return id
        }
    }
}

/** Keep the HKDF labels, recipient salt and ChaChaPoly combined format in sync with PeerPush.swift. */
internal class PeerChannel(local: AgreementKeyPair, peer: ByteArray) {
    val incoming: String
    val destination: String
    val owner: String
    internal val receivingKey: ByteArray
    val mediaSend: ByteArray
    val mediaReceive: ByteArray
    internal val sendingKey: ByteArray

    init {
        require(!local.publicKey.contentEquals(peer))
        val shared = PublicKeyCryptography.x25519SharedSecret(local.privateKey, peer)
        fun derive(label: String, salt: ByteArray, input: ByteArray = shared) =
            PublicKeyCryptography.hkdfSha256(input, salt, "flashpaper/peer-push/v1/$label".encodeToByteArray())
        val inbound = derive("route", local.publicKey)
        incoming = inbound.web64()
        destination = derive("route", peer).web64()
        owner = derive("owner", inbound, local.privateKey).web64()
        receivingKey = derive("box", local.publicKey)
        sendingKey = derive("box", peer)
        mediaSend = derive("media", peer)
        mediaReceive = derive("media", local.publicKey)
    }

    fun seal(notice: PeerNotice) = sealBytes(Json.encodeToString(PeerNotice.serializer(), notice).encodeToByteArray())

    fun sealBytes(bytes: ByteArray) = PublicKeyCryptography.sealSymmetric(bytes, sendingKey)
        .web64().also { require(it.length <= 512) }

    fun decrypt(box: String): ByteArray {
        require(box.length in 64..512)
        val data = Base64.getUrlDecoder().decode(box)
        require(data.web64() == box)
        return PublicKeyCryptography.openSymmetric(data, receivingKey)
    }

    fun open(box: String, now: Long = System.currentTimeMillis() / 1000) = parseTap(decrypt(box), now)

    fun parseTap(bytes: ByteArray, now: Long): PeerNotice {
        val json = bytes.decodeToString()
        val notice = Json.decodeFromString(PeerNotice.serializer(), json)
        require(notice.v == 1 && notice.kind == "tap" && notice.sentAt in now - 86400..now + 300)
        require(UUID.fromString(notice.id).toString().equals(notice.id, ignoreCase = true))
        return notice
    }
}

/**
 * Outcome of processing an incoming `peer_sync_v1` FCM payload on Android.
 */
data class PeerPushReceiveResult(
    val handled: Boolean = false,
    val mediaPeerId: String? = null,
    val mediaId: String? = null,
)

@Serializable
internal data class PendingPeerMediaRecord(
    val id: String,
    val route: String,
    val title: String,
    val body: String,
    val groupId: String? = null,
    val timestampMs: Long,
)

class PeerPush internal constructor(
    internal val authState: StateFlow<AuthState>,
    context: Context,
    private val keyStore: SecretKeyStore,
    private val notifications: NotificationHelper,
    private val scope: CoroutineScope,
    private val ownedGroup: (String) -> FlashGroup?,
    onInbox: (String) -> Unit,
    private val httpClientProvider: (() -> OkHttpClient)? = null,
    private val onNotificationsChanged: ((uid: String, alertNewArrival: Boolean) -> Unit)? = null,
    private val driveTransport: PeerDriveTransport? = null,
    private val uid: () -> String?,
) : PeerNotifications {
    internal val media = PhoneMedia(context, scope, this, uid, onInbox, driveTransport)
    private val ephemeralPeerTaps = java.util.concurrent.ConcurrentHashMap<String, InboxNotificationItem>()
    private val pendingMediaLock = Any()

    internal fun notifyNotificationsChanged(user: String, alertNewArrival: Boolean) {
        onNotificationsChanged?.invoke(user, alertNewArrival)
    }

    internal fun activePendingNotificationItems(user: String? = uid()): List<InboxNotificationItem> {
        if (user.isNullOrBlank()) return emptyList()
        val now = System.currentTimeMillis()
        val cutoff = now - REPLAY_WINDOW_MS
        val mediaItems = synchronized(pendingMediaLock) {
            val current = readPendingPeerMediaLocked(user)
            val filtered = current.filter { record ->
                record.timestampMs >= cutoff && !media.alreadyReceived(record.route, record.id)
            }
            if (filtered.size != current.size) {
                writePendingPeerMediaLocked(user, filtered)
            }
            filtered.map { record ->
                InboxNotificationItem(
                    id = "peer-media:${record.id}",
                    title = record.title,
                    body = record.body,
                    groupId = record.groupId,
                    timestampMs = record.timestampMs,
                )
            }
        }
        val prefix = "$user:"
        val tapItems = ephemeralPeerTaps.entries
            .filter { (key, item) ->
                if (item.timestampMs < cutoff) {
                    ephemeralPeerTaps.remove(key)
                    false
                } else {
                    key.startsWith(prefix)
                }
            }
            .map { it.value }
        return mediaItems + tapItems
    }

    internal fun recordPendingPeerMedia(user: String, record: PendingPeerMediaRecord) {
        synchronized(pendingMediaLock) {
            val cutoff = System.currentTimeMillis() - REPLAY_WINDOW_MS
            val existing = readPendingPeerMediaLocked(user)
                .filter { it.timestampMs >= cutoff && it.id != record.id }
            writePendingPeerMediaLocked(user, (existing + record).takeLast(MAX_PENDING_PEER_MEDIA))
        }
    }

    internal fun markPendingPeerMediaResolved(user: String, mediaId: String): Boolean {
        synchronized(pendingMediaLock) {
            val existing = readPendingPeerMediaLocked(user)
            val remaining = existing.filterNot { it.id.equals(mediaId, ignoreCase = true) }
            if (remaining.size == existing.size) return false
            writePendingPeerMediaLocked(user, remaining)
            return true
        }
    }

    /** Acknowledge notification hints only. PhoneMedia owns transfers and delivery receipts. */
    internal fun acknowledgePeerAlerts(user: String) {
        val prefix = "$user:"
        ephemeralPeerTaps.keys.removeIf { it.startsWith(prefix) }
        synchronized(pendingMediaLock) {
            if (prefs.contains("pending.media.$user")) writePendingPeerMediaLocked(user, emptyList())
        }
    }

    private fun readPendingPeerMediaLocked(user: String): List<PendingPeerMediaRecord> {
        val raw = prefs.getString("pending.media.$user", null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<PendingPeerMediaRecord>>(raw) }.getOrDefault(emptyList())
    }

    private fun writePendingPeerMediaLocked(user: String, records: List<PendingPeerMediaRecord>) {
        if (records.isEmpty()) {
            prefs.edit().remove("pending.media.$user").apply()
        } else {
            prefs.edit().putString("pending.media.$user", Json.encodeToString(records)).apply()
        }
    }

    suspend fun syncMediaInBackground(
        peerId: String?,
        expectedMediaId: String? = null,
        timeoutMs: Long = 15_000L,
    ): Boolean = media.syncInBackground(peerId, expectedMediaId, timeoutMs)

    internal fun channel(user: String, peer: String): PeerChannel {
        require(user == uid())
        val key = requireNotNull(localKeyForPeer(user, peer))
        return PeerChannel(key, Base64.getUrlDecoder().decode(peer))
    }

    internal fun ownedGroupSnapshot(groupId: String): FlashGroup? = ownedGroup(groupId)

    internal fun driveEmail(user: String, peerId: String): String? {
        if (user != uid()) return null
        val key = localKeyForPeer(user, peerId) ?: return null
        return normalizeDriveEmail(prefs.getString("drive.email.${key.publicKey.web64()}.$peerId", null))
    }

    internal fun rememberDriveEmail(email: String, peerId: String, key: AgreementKeyPair) {
        val normalized = normalizeDriveEmail(email) ?: return
        prefs.edit().putString("drive.email.${key.publicKey.web64()}.$peerId", normalized).apply()
    }

    internal fun storePeerProfileSnapshot(user: String, row: PhoneMembership, payload: ByteArray) {
        if (user != uid() || payload.isEmpty()) return
        val length = payload[0].toInt() and 0xFF
        if (length !in 1..109 || payload.size < 1 + length) return
        val rawName = runCatching {
            payload.copyOfRange(1, 1 + length).decodeToString(throwOnInvalidSequence = true)
        }.getOrNull() ?: return
        val clean = FlashPreview.from(rawName, 1).sender.trim()
        if (clean.isEmpty()) return
        val key = localKeyForPeer(user, row.peer) ?: return
        val profileKey = "profile.name.${key.publicKey.web64()}.${row.peer}"
        if (prefs.getString(profileKey, null) != clean) {
            prefs.edit().putString(profileKey, clean).apply()
            groupChanges.update { it + 1 }
        }
    }

    internal suspend fun sendSilentControl(user: String, peerId: String, payload: ByteArray) {
        require(user == uid())
        val ch = channel(user, peerId)
        postSilent(user, ch.destination, ch.sealBytes(payload))
    }

    internal suspend fun sendMediaPointer(user: String, peerId: String, pointer: PeerDriveMedia) {
        require(user == uid())
        val ch = channel(user, peerId)
        post(user, mapOf("action" to "notify", "route" to ch.destination, "box" to ch.sealBytes(pointer.encode())))
    }

    internal suspend fun announceDriveInfoToPeers(force: Boolean = false) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val email = driveTransport?.readerEmail(user) ?: return@withContext
        val displayName = (authState.value as? AuthState.SignedIn)
            ?.takeIf { !it.needsProfileSetup && it.user.uid == user }
            ?.user?.displayName.orEmpty()
        val cleanName = clampUtf8(FlashPreview.from(displayName, 1).sender, 64)
        val payload = runCatching { PeerDriveInfo(email = email, displayName = cleanName).encode() }.getOrNull()
            ?: return@withContext
        val now = System.currentTimeMillis()
        val digest = "$email|$cleanName"
        for (key in activeIdentities(user)) {
            val ownerId = key.publicKey.web64()
            for (peer in deliveryPeers(key)) {
                if (user != uid()) return@withContext
                val peerId = peer.web64()
                val sentKey = "drive.announced.$ownerId.$peerId"
                val digestKey = "drive.announced.digest.$ownerId.$peerId"
                if (!force &&
                    prefs.getString(digestKey, null) == digest &&
                    prefs.getLong(sentKey, 0L) > now - 43_200_000L
                ) continue
                try {
                    val ch = PeerChannel(key, peer)
                    postSilent(user, ch.destination, ch.sealBytes(payload))
                    prefs.edit()
                        .putLong(sentKey, now)
                        .putString(digestKey, digest)
                        .apply()
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Drive info announce deferred")
                }
            }
        }
    }

    private data class CachedMembershipsSnapshot(
        val uid: String,
        val rawEntries: List<PhoneMembership>,
        val pairedPeerIds: Set<String>,
    )

    private val rosterDirectory = File(context.cacheDir, "phone-rosters")
    private val pairs = context.getSharedPreferences("paired_phones", Context.MODE_PRIVATE)
    private val prefs = context.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE)
    private val http: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        (httpClientProvider?.invoke() ?: OkHttpClient()).newBuilder()
            .followRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val registration = Mutex()

    @Volatile
    private var membershipsCache: CachedMembershipsSnapshot? = null

    private val pairsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        membershipsCache = null
    }

    init {
        pairs.registerOnSharedPreferenceChangeListener(pairsChangeListener)
    }

    // Never bootstrap from the network on a messaging callback. The account must already own this key.
    private fun local(user: String): AgreementKeyPair? {
        val pair = keyStore.readAgreementKeyPair() ?: return null
        return pair.takeIf { keyStore.readKey("pairing.$user")?.contentEquals(pair.publicKey) == true }
    }

    /** Archived pre-rotation X25519 key kept locally during the rolling migration grace window. */
    private fun legacyLocal(user: String): AgreementKeyPair? {
        val legacyPriv = runCatching {
            keyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES } ?: return null
        val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(legacyPriv)
        val expectedLegacyPub = keyStore.readKey("legacyPairing.$user")
        if (expectedLegacyPub != null && !expectedLegacyPub.contentEquals(legacyPub)) return null
        val current = local(user)
        if (current != null && current.publicKey.contentEquals(legacyPub)) return null
        return AgreementKeyPair(legacyPriv, legacyPub)
    }

    private fun activeIdentities(user: String): List<AgreementKeyPair> {
        val current = local(user) ?: return emptyList()
        val legacy = legacyLocal(user)
        return if (legacy != null) listOf(current, legacy) else listOf(current)
    }

    private fun localKeyForPeer(user: String, peerId: String): AgreementKeyPair? {
        val current = local(user) ?: return null
        if (deliveryPeers(current).any { it.web64() == peerId }) return current
        val legacy = legacyLocal(user)
        if (legacy != null && deliveryPeers(legacy).any { it.web64() == peerId }) return legacy
        return current
    }

    internal fun hasLegacyPeers(): Boolean {
        val user = uid() ?: return false
        val legacy = legacyLocal(user) ?: return false
        return deliveryPeers(legacy).isNotEmpty()
    }

    internal suspend fun revokeLegacyRoutes() = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val legacy = legacyLocal(user) ?: return@withContext
        val routesToRevoke = mutableListOf<Pair<String, String>>()
        for (peer in deliveryPeers(legacy)) {
            runCatching { PeerChannel(legacy, peer) }.getOrNull()?.let { ch ->
                routesToRevoke.add(ch.incoming to ch.owner)
            }
        }
        val invitePrefix = linkPrefix(legacy.publicKey)
        val ownerPrefix = Base64.getEncoder().encodeToString(legacy.publicKey) + "."
        synchronized(this@PeerPush) {
            val changes = prefs.edit()
            for ((slot, value) in prefs.all) {
                if (slot.startsWith(invitePrefix) && value is String) {
                    val cred = value.substringAfter(' ', "")
                    if (cred.isNotEmpty()) routesToRevoke.add(slot.removePrefix(invitePrefix) to cred)
                    changes.remove(slot).remove("deferred." + slot)
                }
                val legacyId = legacy.publicKey.web64()
                if (slot.startsWith("drive.email.$legacyId.") ||
                    slot.startsWith("drive.announced.$legacyId.") ||
                    slot.startsWith("drive.announced.digest.$legacyId.") ||
                    slot.startsWith("profile.name.$legacyId.")
                ) {
                    changes.remove(slot)
                }
            }
            changes.remove("groups." + legacy.publicKey.web64()).apply()
            val pairChanges = pairs.edit()
            for (entry in pairs.all.keys) {
                if (entry.startsWith(ownerPrefix)) pairChanges.remove(entry)
            }
            pairChanges.apply()
            membershipsCache = null
        }
        for ((route, ownerCred) in routesToRevoke) {
            runCatching { post(user, mapOf("action" to "revoke", "route" to route, "owner" to ownerCred)) }
        }
        groupChanges.update { it + 1 }
        media.refresh()
    }

    @Synchronized
    internal fun migrateRemotePeer(oldPeer: ByteArray, newPeer: ByteArray, localKey: AgreementKeyPair) {
        val enc = Base64.getEncoder()
        val localB64 = enc.encodeToString(localKey.publicKey)
        val oldEntry = localB64 + "." + enc.encodeToString(oldPeer)
        val newEntry = localB64 + "." + enc.encodeToString(newPeer)
        if (pairs.getBoolean(oldEntry, false)) {
            pairs.edit().putBoolean(newEntry, true).remove(oldEntry).commit()
        }
        val oldId = oldPeer.web64()
        val newId = newPeer.web64()
        val ownerId = localKey.publicKey.web64()
        val changes = prefs.edit()
        val oldNameKey = "name.$ownerId.$oldId"
        val newNameKey = "name.$ownerId.$newId"
        prefs.getString(oldNameKey, null)?.let { existingLabel ->
            if (!prefs.contains(newNameKey)) changes.putString(newNameKey, existingLabel)
            changes.remove(oldNameKey)
        }
        val oldDriveKey = "drive.email.$ownerId.$oldId"
        val newDriveKey = "drive.email.$ownerId.$newId"
        prefs.getString(oldDriveKey, null)?.let { existingEmail ->
            if (!prefs.contains(newDriveKey)) changes.putString(newDriveKey, existingEmail)
            changes.remove(oldDriveKey)
        }
        val oldProfileKey = "profile.name.$ownerId.$oldId"
        val newProfileKey = "profile.name.$ownerId.$newId"
        prefs.getString(oldProfileKey, null)?.let { existingProfile ->
            if (!prefs.contains(newProfileKey)) changes.putString(newProfileKey, existingProfile)
            changes.remove(oldProfileKey)
        }
        val listPrefix = "list.$ownerId."
        for (slot in prefs.all.keys.filter { it.startsWith(listPrefix) }) {
            val members = prefs.getStringSet(slot, emptySet()).orEmpty()
            if (oldId in members) {
                changes.putStringSet(slot, (members - oldId) + newId)
            }
        }
        changes.apply()
        val existingRows = rows(localKey)
        val updated = LinkedHashMap<Triple<String, String, Boolean>, PhoneMembership>()
        for (row in existingRows) {
            val next = if (row.peer == oldId) {
                val migrated = row.copy(peer = newId)
                val oldRoster = rosterFile(localKey, row)
                if (oldRoster.isFile) {
                    runCatching {
                        MediaStoragePaths.writeAtomically(rosterFile(localKey, migrated), oldRoster.readBytes())
                        oldRoster.delete()
                    }
                }
                migrated
            } else row
            updated.putIfAbsent(Triple(next.group, next.peer, next.owned), next)
        }
        store(localKey, updated.values.toList())
    }

    @Synchronized
    internal fun migrateLocalIdentity(peer: ByteArray, fromLegacy: AgreementKeyPair, toCurrent: AgreementKeyPair) {
        val enc = Base64.getEncoder()
        val peerB64 = enc.encodeToString(peer)
        val oldEntry = enc.encodeToString(fromLegacy.publicKey) + "." + peerB64
        val newEntry = enc.encodeToString(toCurrent.publicKey) + "." + peerB64
        if (pairs.getBoolean(oldEntry, false)) {
            pairs.edit().putBoolean(newEntry, true).remove(oldEntry).commit()
        }
        val peerId = peer.web64()
        val oldOwnerId = fromLegacy.publicKey.web64()
        val newOwnerId = toCurrent.publicKey.web64()
        val changes = prefs.edit()
        val oldNameKey = "name.$oldOwnerId.$peerId"
        val newNameKey = "name.$newOwnerId.$peerId"
        prefs.getString(oldNameKey, null)?.let { existingLabel ->
            if (!prefs.contains(newNameKey)) changes.putString(newNameKey, existingLabel)
            changes.remove(oldNameKey)
        }
        val oldDriveKey = "drive.email.$oldOwnerId.$peerId"
        val newDriveKey = "drive.email.$newOwnerId.$peerId"
        prefs.getString(oldDriveKey, null)?.let { existingEmail ->
            if (!prefs.contains(newDriveKey)) changes.putString(newDriveKey, existingEmail)
            changes.remove(oldDriveKey)
        }
        val oldProfileKey = "profile.name.$oldOwnerId.$peerId"
        val newProfileKey = "profile.name.$newOwnerId.$peerId"
        prefs.getString(oldProfileKey, null)?.let { existingProfile ->
            if (!prefs.contains(newProfileKey)) changes.putString(newProfileKey, existingProfile)
            changes.remove(oldProfileKey)
        }
        val oldListPrefix = "list.$oldOwnerId."
        for (slot in prefs.all.keys.filter { it.startsWith(oldListPrefix) }) {
            val members = prefs.getStringSet(slot, emptySet()).orEmpty()
            if (peerId in members) {
                val listName = slot.removePrefix(oldListPrefix)
                val targetSlot = "list.$newOwnerId.$listName"
                val merged = prefs.getStringSet(targetSlot, emptySet()).orEmpty() + peerId
                changes.putStringSet(targetSlot, merged)
                val remaining = members - peerId
                if (remaining.isEmpty()) changes.remove(slot) else changes.putStringSet(slot, remaining)
            }
        }
        changes.remove("rotate.sent.$peerId").apply()

        val legacyRows = rows(fromLegacy)
        val (moving, staying) = legacyRows.partition { it.peer == peerId }
        val targetMap = LinkedHashMap<Triple<String, String, Boolean>, PhoneMembership>()
        for (row in rows(toCurrent)) {
            targetMap[Triple(row.group, row.peer, row.owned)] = row
        }
        for (row in moving) {
            val oldRoster = rosterFile(fromLegacy, row)
            if (oldRoster.isFile) {
                runCatching {
                    MediaStoragePaths.writeAtomically(rosterFile(toCurrent, row), oldRoster.readBytes())
                    oldRoster.delete()
                }
            }
            targetMap.putIfAbsent(Triple(row.group, row.peer, row.owned), row)
        }
        store(toCurrent, targetMap.values.toList())
        store(fromLegacy, staying)
    }

    private fun peers(key: AgreementKeyPair): List<ByteArray> {
        val prefix = Base64.getEncoder().encodeToString(key.publicKey) + "."
        return pairs.all.mapNotNull { (name, paired) ->
            if (paired != true || !name.startsWith(prefix)) return@mapNotNull null
            runCatching { Base64.getDecoder().decode(name.removePrefix(prefix)) }.getOrNull()?.takeIf { it.size == 32 }
        }
    }

    // A link authorizes only its group, never a new trusted nearby contact.
    private fun deliveryPeers(key: AgreementKeyPair): List<ByteArray> {
        val linked = rows(key).filter { it.viaLink && it.state != State.CLOSED }
            .map { Base64.getUrlDecoder().decode(it.peer) }
        return (peers(key) + linked).distinctBy { it.web64() }
    }

    internal fun labelForPeer(user: String, peerId: String): String? {
        if (user != uid()) return null
        val key = localKeyForPeer(user, peerId) ?: return null
        val peer = runCatching { Base64.getUrlDecoder().decode(peerId) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val ownerId = key.publicKey.web64()
        val id = peer.web64()
        return prefs.getString("name.$ownerId.$id", null) ?: prefs.getString("profile.name.$ownerId.$id", null)
    }

    private fun label(key: AgreementKeyPair, phone: ByteArray): String {
        val ownerId = key.publicKey.web64()
        val id = phone.web64()
        prefs.getString("name.$ownerId.$id", null)?.let { return it }
        prefs.getString("profile.name.$ownerId.$id", null)?.let { return it }
        val suffix = MessageDigest.getInstance("SHA-256").digest(phone).take(4).joinToString("") { "%02X".format(it) }
        return "Phone $suffix"
    }

    override suspend fun contacts(): PairedContacts = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext PairedContacts()
        val identities = activeIdentities(user)
        if (identities.isEmpty()) return@withContext PairedContacts()
        val names = LinkedHashMap<String, String>()
        val lists = LinkedHashMap<String, MutableSet<String>>()
        for (key in identities) {
            val keyPeers = peers(key)
            val keyIds = keyPeers.map { it.web64() }.toSet()
            for (phone in keyPeers) {
                names.putIfAbsent(phone.web64(), label(key, phone))
            }
            val prefix = "list." + key.publicKey.web64() + "."
            for (pref in prefs.all.keys) {
                if (!pref.startsWith(prefix)) continue
                val members = prefs.getStringSet(pref, emptySet()).orEmpty().intersect(keyIds)
                if (members.isNotEmpty()) {
                    lists.getOrPut(pref.removePrefix(prefix)) { LinkedHashSet() }.addAll(members)
                }
            }
        }
        PairedContacts(names, lists.mapValues { it.value.toSet() })
    }

    override suspend fun saveList(name: String, selection: Set<String>) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val key = local(user) ?: return@withContext
        val field = "list." + key.publicKey.web64() + "." + name
        if (selection.isEmpty()) prefs.edit().remove(field).apply()
        else {
            val allKnown = activeIdentities(user).flatMap { peers(it).map { p -> p.web64() } }.toSet()
            require(allKnown.containsAll(selection))
            prefs.edit().putStringSet(field, selection.toSet()).apply()
        }
    }

    override suspend fun renamePhone(id: String, name: String) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val key = localKeyForPeer(user, id) ?: return@withContext
        require(peers(key).any { it.web64() == id })
        prefs.edit().putString("name." + key.publicKey.web64() + "." + id, name).apply()
    }

    override suspend fun unpair(id: String) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val key = localKeyForPeer(user, id) ?: return@withContext
        val peer = peers(key).firstOrNull { it.web64() == id } ?: return@withContext
        val entry = Base64.getEncoder().encodeToString(key.publicKey) + "." + Base64.getEncoder().encodeToString(peer)
        val channel = PeerChannel(key, peer)
        val lists = contacts().lists
        synchronized(this@PeerPush) {
            check(pairs.edit().remove(entry).commit())
            membershipsCache = null
            store(key, rows(key).filterNot { it.peer == id })
        }
        val ownerId = key.publicKey.web64()
        prefs.edit()
            .remove("name.$ownerId.$id")
            .remove("drive.email.$ownerId.$id")
            .remove("drive.announced.$ownerId.$id")
            .remove("drive.announced.digest.$ownerId.$id")
            .remove("profile.name.$ownerId.$id")
            .apply()
        for ((name, members) in lists) if (id in members) saveList(name, members - id)
        registration.withLock {
            CloudPushBridge.latestFcmToken?.let { prefs.edit().remove("registered." + (it + channel.incoming).fingerprint()).apply() }
            runCatching { post(user, mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)) }
                .onFailure { FirebaseRuntime.safeLogWarn("PeerPush", "Unpaired locally. Remote registration will expire.") }
        }
        Unit
    }

    private suspend fun buildPeerPushRequest(
        user: String,
        fields: Map<String, String>,
        preferAppCheck: Boolean,
    ): Pair<Request, Boolean> {
        require(user == uid())
        val text = Json.encodeToString(fields)
        val builder = Request.Builder()
            .url("https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")
            .post(text.toRequestBody("application/json".toMediaType()))
        val appCheckToken = if (preferAppCheck) {
            runCatching {
                FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
            }.getOrNull()?.takeIf { it.isNotBlank() && it.count { c -> c == '.' } == 2 }
        } else null
        if (appCheckToken != null) {
            builder.header("X-Firebase-AppCheck", appCheckToken)
            return builder.build() to true
        }
        val account = requireNotNull(FirebaseAuth.getInstance().currentUser)
        require(user == account.uid)
        val auth = requireNotNull(account.getIdToken(false).await().token)
        builder.header("Authorization", "Bearer $auth")
        return builder.build() to false
    }

    private suspend fun executeRequest(request: Request): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use { it.code to (it.body?.string().orEmpty()) }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    private suspend fun postForResponse(user: String, fields: Map<String, String>): Pair<Int, String> {
        val (request, usedAppCheck) = buildPeerPushRequest(user, fields, preferAppCheck = true)
        val result = executeRequest(request)
        if (usedAppCheck && result.first == 401) {
            // Fall back directly to Firebase Auth against our own Firebase peerPush function
            // if Play Integrity attestation is unavailable on this device.
            val (fallbackRequest, _) = buildPeerPushRequest(user, fields, preferAppCheck = false)
            return executeRequest(fallbackRequest)
        }
        return result
    }

    private suspend fun post(user: String, fields: Map<String, String>) {
        val (statusCode, _) = postForResponse(user, fields)
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        check(statusCode == 204) { "Push unavailable (HTTP $statusCode)" }
    }

    /**
     * Sends a silent background control packet (`FPK1`/`FPK2` key rotation). Falls back to
     * `action = "notify"` if the backend has not yet rolled out `action = "silent"` (HTTP 400).
     */
    private suspend fun postSilent(user: String, route: String, box: String) {
        val (statusCode, _) = postForResponse(
            user,
            mapOf("action" to "silent", "route" to route, "box" to box),
        )
        if (statusCode == 204) return
        if (statusCode == 400) {
            post(user, mapOf("action" to "notify", "route" to route, "box" to box))
            return
        }
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        check(false) { "Silent push unavailable (HTTP $statusCode)" }
    }

    fun mediaForeground(active: Boolean) = media.foreground(active)

    override suspend fun refresh() = withContext(Dispatchers.IO) {
        membershipsCache = null
        groupChanges.update { it + 1 }
        media.refresh()
        registration.withLock {
            val token = CloudPushBridge.latestFcmToken ?: return@withLock
            val user = uid() ?: return@withLock
            val current = local(user) ?: return@withLock
            val legacy = legacyLocal(user)

            suspend fun registerChannel(channel: PeerChannel) {
                val stamp = "registered." + (token + channel.incoming).fingerprint()
                val now = System.currentTimeMillis()
                if (prefs.getLong(stamp, 0) > now - 86400000) return
                post(user, mapOf("action" to "register", "token" to token, "route" to channel.incoming, "owner" to channel.owner))
                prefs.edit().putLong(stamp, now).apply()
                FirebaseRuntime.safeLogInfo("PeerPush", "Peer push route registered")
            }

            // 1. Register routes for all peers under the active key.
            for (peer in deliveryPeers(current)) {
                if (user != uid() || token != CloudPushBridge.latestFcmToken) break
                try {
                    registerChannel(PeerChannel(current, peer))
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Peer push registration deferred")
                }
            }

            // 2. Keep legacy-key peers reachable while sending in-band FPK1 rotation notices.
            if (legacy != null) {
                for (peer in deliveryPeers(legacy)) {
                    if (user != uid() || token != CloudPushBridge.latestFcmToken) break
                    try {
                        val oldChannel = PeerChannel(legacy, peer)
                        val nextChannel = PeerChannel(current, peer)
                        registerChannel(oldChannel)
                        // Pre-register incoming v2 route so the peer's FPK2 ack lands immediately.
                        registerChannel(nextChannel)
                        val sentKey = "rotate.sent." + peer.web64()
                        val now = System.currentTimeMillis()
                        if (prefs.getLong(sentKey, 0L) < now - 21_600_000L) {
                            val packet = PeerKeyRotate.create(legacy, current, peer)
                            val box = oldChannel.sealBytes(packet)
                            postSilent(user, oldChannel.destination, box)
                            prefs.edit().putLong(sentKey, now).apply()
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        FirebaseRuntime.safeLogWarn("PeerPush", "Peer key rotation probe deferred")
                    }
                }
            }
        }
        announceDriveInfoToPeers(force = false)
    }

    override suspend fun sendTap(peer: ByteArray) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, peer.web64()))
        require(peers(key).any { it.contentEquals(peer) })
        val channel = PeerChannel(key, peer)
        post(user, mapOf("action" to "notify", "route" to channel.destination, "box" to channel.seal(PeerNotice.tap())))
    }

    override val groupChanges = MutableStateFlow(0L)

    private fun rows(key: AgreementKeyPair): List<PhoneMembership> {
        val text = prefs.getString("groups." + key.publicKey.web64(), null) ?: return emptyList()
        return Json.decodeFromString<List<PhoneMembership>>(text)
    }

    private fun rosterFile(key: AgreementKeyPair, row: PhoneMembership): File {
        val id = key.publicKey.web64() + "." + row.cameraId + "." + row.generation
        return File(rosterDirectory, id.fingerprint())
    }

    override fun requestPhoneRoster(row: PhoneMembership) = media.requestRoster(row)

    override suspend fun phoneRoster(row: PhoneMembership): PhoneRoster? = withContext(Dispatchers.IO) {
        if (row.owned || row.state != State.MEMBER || row !in memberships()) return@withContext null
        val user = uid() ?: return@withContext null
        val key = localKeyForPeer(user, row.peer) ?: return@withContext null
        runCatching {
            val bytes = rosterFile(key, row).readBytes()
            decodePhoneRoster(bytes.copyOfRange(8, bytes.size))
        }.getOrNull()?.takeIf { user == uid() }
    }

    internal fun storeRoster(user: String, row: PhoneMembership, sent: Long, payload: ByteArray) {
        if (row.owned || row.state != State.MEMBER || user != uid()) return
        if (runCatching { decodePhoneRoster(payload) }.isFailure) return
        val key = localKeyForPeer(user, row.peer) ?: return
        synchronized(this) {
            if (user != uid() || row !in rows(key)) return
            val file = rosterFile(key, row)
            val old = runCatching { file.readBytes() }.getOrNull()
            if (old != null && old.size >= 8 && ByteBuffer.wrap(old).long > sent) return
            val data = ByteBuffer.allocate(8 + payload.size).putLong(sent).put(payload).array()
            if (runCatching { MediaStoragePaths.writeAtomically(file, data) }.isFailure) return
            if (old == null || old.size < 8 || !old.copyOfRange(8, old.size).contentEquals(payload)) {
                groupChanges.update { it + 1 }
            }
        }
    }

    private fun store(key: AgreementKeyPair, entries: List<PhoneMembership>, consumedInvite: String? = null) {
        val removed = rows(key).filter { !it.owned && it.state == State.MEMBER && it !in entries }
        val changes = prefs.edit().putString("groups." + key.publicKey.web64(), Json.encodeToString(entries))
        // Commit the member and burn only the matching invitation in the same write.
        if (consumedInvite != null) changes.remove(consumedInvite).remove("deferred." + consumedInvite)
        check(changes.commit())
        removed.forEach { rosterFile(key, it).delete() }
        membershipsCache = null
        groupChanges.update { it + 1 }
        media.refresh()
    }

    private fun put(key: AgreementKeyPair, entry: PhoneMembership, consumedInvite: String? = null) {
        // Keep the just-closed row until its outbound removal has been submitted,
        // even if the original invitation is older than 24 hours. Cap closed tombstones per peer.
        val now = System.currentTimeMillis()
        val others = rows(key).filterNot {
            it.state == State.CLOSED && it.expired(now) ||
                it.group == entry.group && it.owned == entry.owned && it.peer == entry.peer
        }
        val combined = others + entry
        val active = combined.filter { it.state != State.CLOSED }
        val closed = combined.filter { it.state == State.CLOSED }
            .groupBy { it.peer }
            .values
            .flatMap { list -> list.sortedByDescending { it.generation }.take(MAX_CLOSED_PER_PEER) }
        store(key, active + closed, consumedInvite)
    }

    // A read started between two joins must not publish an older snapshot after the second write.
    @Synchronized
    private fun loadMemberships(user: String): CachedMembershipsSnapshot? {
        if (user != uid()) return null
        membershipsCache?.takeIf { it.uid == user }?.let { return it }
        val identities = activeIdentities(user)
        if (identities.isEmpty()) return null
        val mergedRows = LinkedHashMap<Triple<String, String, Boolean>, PhoneMembership>()
        val pairedIds = LinkedHashSet<String>()
        for (key in identities) {
            peers(key).mapTo(pairedIds) { it.web64() }
            for (row in rows(key)) {
                mergedRows.putIfAbsent(Triple(row.group, row.peer, row.owned), row)
            }
        }
        return CachedMembershipsSnapshot(user, mergedRows.values.toList(), pairedIds)
            .also { membershipsCache = it }
    }

    override suspend fun memberships(): List<PhoneMembership> {
        val user = uid() ?: return emptyList()
        val snapshot = membershipsCache?.takeIf { it.uid == user }
            ?: withContext(Dispatchers.IO) { loadMemberships(user) }
            ?: return emptyList()
        val now = System.currentTimeMillis()
        return snapshot.rawEntries.filter {
            (it.viaLink || it.peer in snapshot.pairedPeerIds) && it.state != State.CLOSED && (!it.expired(now) || it.state == State.JOINING)
        }
    }

    private suspend fun transmit(key: AgreementKeyPair, row: PhoneMembership, action: GroupSignal.Action) =
        transmit(key, row, row.signal(action))

    private suspend fun transmit(key: AgreementKeyPair, row: PhoneMembership, signal: GroupSignal) {
        val user = requireNotNull(uid())
        require(activeIdentities(user).any { it.publicKey.contentEquals(key.publicKey) })
        val phone = if (row.viaLink) Base64.getUrlDecoder().decode(row.peer)
            else peers(key).single { it.web64() == row.peer }
        // A later mutation may prune an old closed row. A delayed removal can
        // only apply to that generation, never to a newer invitation.
        require(row.state == State.CLOSED || row in rows(key))
        val channel = PeerChannel(key, phone)
        post(user, mapOf("action" to signal.action.delivery, "route" to channel.destination,
            "box" to channel.sealBytes(signal.encode())))
    }

    private fun linkPrefix(owner: ByteArray) = "invite." + owner.web64() + "."

    override suspend fun createPhoneLink(group: FlashGroup): String = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(local(user))
        val token = requireNotNull(CloudPushBridge.latestFcmToken)
        val current = requireNotNull(ownedGroup(group.id))
        require(current.isOwned && current.ownerUid == user)
        val now = System.currentTimeMillis()
        val name = FlashPreview.from(current.name, 1).sender.ifBlank { "Group" }
        val offer = GroupSignal(GroupSignal.Action.INVITE, current.id, now, name, now / 1000)
        val link = PhoneGroupLink(key.publicKey, offer)
        val credential = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.web64()
        post(user, mapOf("action" to "register", "token" to token, "route" to link.route, "owner" to credential))
        require(user == uid() && local(user)?.publicKey?.contentEquals(key.publicKey) == true)
        require(ownedGroup(group.id)?.ownerUid == user)
        saveLink(link, credential, System.currentTimeMillis())
        val profile = (authState.value as? AuthState.SignedIn)?.user
        link.sharingUrl(profile?.takeIf { it.uid == user }?.displayName)
    }

    @Synchronized
    internal fun saveLink(link: PhoneGroupLink, credential: String, now: Long) {
        val prefix = linkPrefix(link.owner)
        val changes = prefs.edit()
        val user = uid()
        for ((slot, value) in prefs.all) {
            if (slot.startsWith(prefix) && value is String) {
                if (runCatching { PhoneGroupLink.parse(value.substringBefore(' '), now) }.isFailure) {
                    val expiredRoute = slot.removePrefix(prefix)
                    val expiredCred = value.substringAfter(' ', "")
                    if (user != null && expiredCred.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            runCatching { post(user, mapOf("action" to "revoke", "route" to expiredRoute, "owner" to expiredCred)) }
                        }
                    }
                    changes.remove(slot).remove("deferred." + slot)
                }
            }
        }
        check(changes.putString(prefix + link.route, link.url + " " + credential).commit())
    }

    private fun revokeLinksForGroup(user: String, owner: ByteArray, group: String) {
        val prefix = linkPrefix(owner)
        val now = System.currentTimeMillis()
        val toRevoke = mutableListOf<Pair<String, String>>()
        synchronized(this) {
            val changes = prefs.edit()
            var changed = false
            for ((slot, value) in prefs.all) {
                if (!slot.startsWith(prefix) || value !is String) continue
                val parsed = runCatching { PhoneGroupLink.parse(value.substringBefore(' '), now) }.getOrNull()
                if (parsed != null && parsed.offer.group != group) continue
                val route = slot.removePrefix(prefix)
                val cred = value.substringAfter(' ', "")
                if (cred.isNotEmpty()) toRevoke.add(route to cred)
                changes.remove(slot).remove("deferred." + slot)
                changed = true
            }
            if (changed) changes.apply()
        }
        for ((route, cred) in toRevoke) {
            scope.launch(Dispatchers.IO) {
                runCatching { post(user, mapOf("action" to "revoke", "route" to route, "owner" to cred)) }
            }
        }
    }

    private fun revokeRouteIfUnused(user: String, key: AgreementKeyPair, peerId: String) {
        if (peers(key).any { it.web64() == peerId }) return
        if (rows(key).any { it.peer == peerId && it.state != State.CLOSED }) return
        val peerBytes = runCatching { Base64.getUrlDecoder().decode(peerId) }.getOrNull()?.takeIf { it.size == 32 } ?: return
        val channel = runCatching { PeerChannel(key, peerBytes) }.getOrNull() ?: return
        CloudPushBridge.latestFcmToken?.let {
            prefs.edit().remove("registered." + (it + channel.incoming).fingerprint()).apply()
        }
        scope.launch(Dispatchers.IO) {
            runCatching { post(user, mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)) }
        }
    }

    /** Revokes all registered peer push and link routes before resetting or deleting device keys. */
    suspend fun revokeAllForKeyReset() = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val identities = activeIdentities(user)
        if (identities.isEmpty()) return@withContext
        val routesToRevoke = mutableListOf<Pair<String, String>>()
        synchronized(this@PeerPush) {
            val changes = prefs.edit()
            val pairChanges = pairs.edit()
            for (key in identities) {
                for (peer in deliveryPeers(key)) {
                    runCatching { PeerChannel(key, peer) }.getOrNull()?.let { ch ->
                        routesToRevoke.add(ch.incoming to ch.owner)
                    }
                }
                val invitePrefix = linkPrefix(key.publicKey)
                val ownerPrefix = Base64.getEncoder().encodeToString(key.publicKey) + "."
                for ((slot, value) in prefs.all) {
                    if (slot.startsWith(invitePrefix) && value is String) {
                        val cred = value.substringAfter(' ', "")
                        if (cred.isNotEmpty()) routesToRevoke.add(slot.removePrefix(invitePrefix) to cred)
                        changes.remove(slot).remove("deferred." + slot)
                    }
                }
                changes.remove("groups." + key.publicKey.web64())
                for (entry in pairs.all.keys) {
                    if (entry.startsWith(ownerPrefix)) pairChanges.remove(entry)
                }
            }
            for (slot in prefs.all.keys) {
                if (slot.startsWith("registered.") || slot.startsWith("received.") ||
                    slot.startsWith("rotate.sent.") || slot.startsWith("drive.email.") ||
                    slot.startsWith("drive.announced.") || slot.startsWith("profile.name.")
                ) {
                    changes.remove(slot)
                }
            }
            changes.apply()
            pairChanges.apply()
            membershipsCache = null
        }
        runCatching { rosterDirectory.deleteRecursively() }
        for ((route, ownerCred) in routesToRevoke) {
            runCatching { post(user, mapOf("action" to "revoke", "route" to route, "owner" to ownerCred)) }
        }
        groupChanges.update { it + 1 }
        media.refresh()
    }

    fun canonicalPhoneLink(text: String) = PhoneGroupLink.canonicalUrl(text)
    fun previewPhoneLink(text: String): String? = runCatching { PhoneGroupLink.parse(text).offer.title }.getOrNull()

    suspend fun joinPhoneLink(text: String) = withContext(Dispatchers.IO) {
        val link = PhoneGroupLink.parse(text)
        val user = requireNotNull(uid())
        val key = requireNotNull(local(user))
        val token = requireNotNull(CloudPushBridge.latestFcmToken)
        val channel = PeerChannel(key, link.owner)
        val waiting = link.membership(link.owner, owned = false)
        val box = link.request(key)
        post(user, mapOf("action" to "register", "token" to token, "route" to channel.incoming, "owner" to channel.owner))
        val previous = synchronized(this@PeerPush) {
            require(user == uid() && local(user)?.publicKey?.contentEquals(key.publicKey) == true)
            val old = rows(key).singleOrNull { !it.owned && it.group == waiting.group && it.peer == waiting.peer }
            if (old?.state == State.MEMBER) return@withContext
            require(old == null || old == waiting || old.generation < waiting.generation)
            put(key, waiting)
            old
        }
        try {
            post(user, mapOf("action" to "group", "route" to link.route, "box" to box))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (previous == waiting) return@withContext joinGroup(waiting)
            synchronized(this@PeerPush) {
                if (waiting in rows(key)) {
                    if (previous != null) put(key, previous) else store(key, rows(key) - waiting)
                }
            }
            throw error
        }
    }

    internal fun retryLinkRequests() {
        val user = uid() ?: return
        val key = local(user) ?: return
        val prefix = "deferred." + linkPrefix(key.publicKey)
        for ((slot, value) in prefs.all) {
            if (slot.startsWith(prefix) && value is String) redeemLink(user, key, slot.removePrefix(prefix), value)
        }
    }

    @Synchronized
    private fun redeemLink(user: String, key: AgreementKeyPair, route: String, box: String): Boolean {
        val slot = linkPrefix(key.publicKey) + route
        val stored = prefs.getString(slot, null) ?: return false
        val now = System.currentTimeMillis()
        val link = runCatching { PhoneGroupLink.parse(stored.substringBefore(' '), now) }.getOrNull()
        if (link == null || link.route != route) {
            prefs.edit().remove(slot).remove("deferred." + slot).apply()
            return true
        }
        val peer = runCatching { link.claimant(box, key, now) }.getOrNull() ?: return true
        val entry = link.membership(peer, owned = true)
        if (uid() != user) return true
        val previous = rows(key).firstOrNull { it.owned && it.group == entry.group && it.peer == entry.peer }
        if (previous != null && (previous.state == State.MEMBER || previous.generation >= entry.generation)) return true
        if (ownedGroup(entry.group)?.ownerUid != user) {
            // A background push may arrive before the owner's roster has loaded.
            if (!prefs.contains("deferred." + slot)) prefs.edit().putString("deferred." + slot, box).apply()
            return true
        }
        val effect = applyGroupSignal(listOf(entry), entry.peer, entry.signal(GroupSignal.Action.JOIN), now) ?: return true
        put(key, effect.entry, consumedInvite = slot)
        scope.launch {
            runCatching { refresh() }
            runCatching { transmit(key, effect.entry, GroupSignal.Action.CONFIRM) }
            runCatching { announceDriveInfoToPeers(force = true) }
            runCatching { post(user, mapOf("action" to "revoke", "route" to route, "owner" to stored.substringAfter(' '))) }
        }
        notifications.showGroupEventNotification(
            title = entry.title,
            body = "A new member joined your group.",
            groupId = entry.group,
        )
        return true
    }

    override suspend fun invitePhone(group: FlashGroup, peer: String) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, peer))
        transmit(key, makeOffer(group, peer, key, user), GroupSignal.Action.INVITE)
    }

    override suspend fun nearbyOffer(group: FlashGroup, peer: ByteArray): ByteArray = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        makeOffer(group, peer.web64(), requireNotNull(local(user)), user).signal(GroupSignal.Action.INVITE).encode()
    }

    override suspend fun receiveOffer(bytes: ByteArray, peer: ByteArray): PhoneMembership = withContext(Dispatchers.IO) {
        val key = requireNotNull(uid()?.let(::local))
        val now = System.currentTimeMillis()
        val signal = GroupSignal.decode(bytes, now / 1000)
        require(signal.action == GroupSignal.Action.INVITE)
        synchronized(this@PeerPush) {
            require(peers(key).any { it.contentEquals(peer) })
            applyGroupSignal(rows(key), peer.web64(), signal, now)?.let { put(key, it.entry) }
            rows(key).single {
                !it.owned && it.peer == peer.web64() && it.group == signal.group &&
                    it.generation == signal.generation && it.state != State.CLOSED
            }
        }
    }

    private fun makeOffer(group: FlashGroup, peer: String, key: AgreementKeyPair, user: String): PhoneMembership {
        val current = requireNotNull(ownedGroup(group.id))
        require(current.isOwned && current.ownerUid == user)
        val id = UUID.fromString(current.id).toString()
        val title = current.name.trim().encodeToByteArray().take(110).toByteArray()
            .decodeToString().trimEnd('\uFFFD').ifEmpty { "Group" }
        val invite = synchronized(this@PeerPush) {
            require(peers(key).any { it.web64() == peer })
            val prior = rows(key).singleOrNull { it.group == id && it.peer == peer && it.owned }
            if (prior?.state == State.MEMBER) return prior
            val now = System.currentTimeMillis()
            if (prior?.state == State.INVITED && !prior.expired(now)) prior
            else PhoneMembership(id, title, peer, true, maxOf(now, (prior?.generation ?: 0) + 1), State.INVITED)
                .also { put(key, it) }
        }
        return invite
    }

    override suspend fun joinGroup(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val waiting = synchronized(this@PeerPush) {
            require(!membership.owned && membership in rows(key))
            require(membership.state == State.JOINING ||
                (membership.state == State.INVITED && !membership.expired(System.currentTimeMillis())))
            membership.copy(state = State.JOINING).also { put(key, it) }
        }
        transmit(key, waiting, GroupSignal.Action.JOIN)
    }

    override suspend fun endMembership(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val closed = synchronized(this@PeerPush) {
            require(membership in rows(key))
            membership.copy(state = State.CLOSED).also { put(key, it) }
        }
        transmit(key, closed, if (closed.owned) GroupSignal.Action.REMOVE else GroupSignal.Action.LEAVE)
        revokeRouteIfUnused(user, key, closed.peer)
    }

    internal fun deleted(user: String, group: String) {
        if (user != uid()) return
        for (key in activeIdentities(user)) {
            revokeLinksForGroup(user, key.publicKey, group)
            val closed = synchronized(this) {
                val (affected, others) = rows(key).partition { it.owned && it.group == group && it.state != State.CLOSED }
                if (affected.isEmpty()) emptyList()
                else {
                    val ended = affected.map { it.copy(state = State.CLOSED) }
                    store(key, others + ended)
                    ended
                }
            }
            for (row in closed) {
                scope.launch {
                    runCatching { transmit(key, row, GroupSignal.Action.REMOVE) }
                    revokeRouteIfUnused(user, key, row.peer)
                }
            }
        }
    }

    override suspend fun tapGroup(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val all = rows(key)
        require(membership in all && membership.state == State.MEMBER)
        if (membership.owned) {
            var failed = 0
            for (idKey in activeIdentities(user)) {
                val recipients = rows(idKey).filter { it.group == membership.group && it.owned && it.state == State.MEMBER }
                for (row in recipients) {
                    try { transmit(idKey, row, GroupSignal.Action.GROUP_TAP) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { failed++ }
                }
            }
            check(failed == 0)
        } else transmit(key, membership, GroupSignal.Action.SEND_TAP)
    }

    private fun recordReplayId(id: String, historyKey: String, now: Long): Boolean {
        val cutoff = now - REPLAY_WINDOW_MS
        val seenEntries = LinkedHashMap<String, Long>()
        for (token in prefs.getString(historyKey, "").orEmpty().split(",")) {
            if (token.isEmpty()) continue
            val sep = token.lastIndexOf(':')
            if (sep > 0) {
                val entryId = token.substring(0, sep)
                val seenAt = token.substring(sep + 1).toLongOrNull() ?: now
                if (seenAt >= cutoff) seenEntries[entryId] = seenAt
            } else {
                seenEntries[token] = now
            }
        }
        if (id in seenEntries) return false
        seenEntries[id] = now
        val serialized = seenEntries.entries.toList().takeLast(MAX_REPLAY_ENTRIES)
            .joinToString(",") { "${it.key}:${it.value}" }
        prefs.edit().putString(historyKey, serialized).apply()
        return true
    }

    @Synchronized
    internal fun receive(data: Map<String, String>): PeerPushReceiveResult {
        val user = uid() ?: return PeerPushReceiveResult()
        val current = local(user) ?: return PeerPushReceiveResult()
        val legacy = legacyLocal(user)
        val identities = activeIdentities(user)
        val route = data["route"] ?: return PeerPushReceiveResult()
        val box = data["box"] ?: return PeerPushReceiveResult()
        for (key in identities) {
            if (redeemLink(user, key, route, box)) return PeerPushReceiveResult(handled = true)
        }
        val now = System.currentTimeMillis()
        val history = "received." + route.fingerprint()

        // Check incoming FPK2 acks on (currentKey, legacyPeers) so rotating peers finish migrating.
        if (legacy != null) {
            for (peer in deliveryPeers(legacy)) {
                val channel = runCatching { PeerChannel(current, peer) }.getOrNull() ?: continue
                if (route != channel.incoming) continue
                val bytes = runCatching { channel.decrypt(box) }.getOrNull() ?: return PeerPushReceiveResult()
                if (!PeerKeyRotate.isAck(bytes)) return PeerPushReceiveResult()
                val ackId = runCatching { PeerKeyRotate.decodeAck(bytes, legacy.publicKey, now / 1000) }.getOrNull()
                    ?: return PeerPushReceiveResult()
                if (uid() != user) return PeerPushReceiveResult()
                if (!recordReplayId(ackId.toString(), history, now)) return PeerPushReceiveResult()
                migrateLocalIdentity(peer, fromLegacy = legacy, toCurrent = current)
                runCatching { PeerChannel(legacy, peer) }.getOrNull()?.let { oldChannel ->
                    CloudPushBridge.latestFcmToken?.let {
                        prefs.edit().remove("registered." + (it + oldChannel.incoming).fingerprint()).apply()
                    }
                    scope.launch(Dispatchers.IO) {
                        runCatching { post(user, mapOf("action" to "revoke", "route" to oldChannel.incoming, "owner" to oldChannel.owner)) }
                    }
                }
                FirebaseRuntime.safeLogInfo("PeerPush", "Completed graceful peer key rotation")
                return PeerPushReceiveResult(handled = true)
            }
        }

        for (key in identities) {
            for (peer in deliveryPeers(key)) {
                val channel = runCatching { PeerChannel(key, peer) }.getOrNull() ?: continue
                if (route != channel.incoming) continue
                val bytes = runCatching { channel.decrypt(box) }.getOrNull() ?: return PeerPushReceiveResult()

                // Handle incoming FPK1 peer key rotation proposal seamlessly.
                if (PeerKeyRotate.isRotate(bytes)) {
                    val rotate = runCatching { PeerKeyRotate.decodeAndVerify(bytes, key, peer, now / 1000) }.getOrNull()
                        ?: return PeerPushReceiveResult()
                    if (uid() != user) return PeerPushReceiveResult()
                    if (!recordReplayId(rotate.id.toString(), history, now)) return PeerPushReceiveResult()
                    migrateRemotePeer(oldPeer = peer, newPeer = rotate.newPublicKey, localKey = key)
                    val nextChannel = runCatching { PeerChannel(key, rotate.newPublicKey) }.getOrNull()
                    val ackBox = nextChannel?.let {
                        runCatching { it.sealBytes(PeerKeyRotate.encodeAck(peer, rotate.id)) }.getOrNull()
                    }
                    val fcmToken = CloudPushBridge.latestFcmToken
                    if (nextChannel != null && ackBox != null) {
                        scope.launch(Dispatchers.IO) {
                            if (fcmToken != null) {
                                runCatching {
                                    post(user, mapOf("action" to "register", "token" to fcmToken, "route" to nextChannel.incoming, "owner" to nextChannel.owner))
                                }
                            }
                            runCatching { postSilent(user, nextChannel.destination, ackBox) }
                            runCatching { post(user, mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)) }
                        }
                    }
                    FirebaseRuntime.safeLogInfo("PeerPush", "Migrated paired peer to rotated key")
                    return PeerPushReceiveResult(handled = true)
                }

                // Handle Drive peer protocol packets (`FPD0`, `FPD1`, `FPD2`, `FPD3`).
                val peerId = peer.web64()
                if (PeerDriveInfo.isPacket(bytes)) {
                    val info = runCatching { PeerDriveInfo.decode(bytes, now / 1000) }.getOrNull()
                        ?: return PeerPushReceiveResult()
                    if (uid() != user) return PeerPushReceiveResult()
                    if (!recordReplayId("driveinfo:${info.id}", history, now)) return PeerPushReceiveResult()
                    val hadEmail = driveEmail(user, peerId) != null
                    rememberDriveEmail(info.email, peerId, key)
                    if (info.displayName.isNotEmpty()) {
                        val profileKey = "profile.name.${key.publicKey.web64()}.$peerId"
                        if (prefs.getString(profileKey, null) != info.displayName) {
                            prefs.edit().putString(profileKey, info.displayName).apply()
                            groupChanges.update { it + 1 }
                        }
                    }
                    if (!hadEmail) {
                        scope.launch(Dispatchers.IO) { runCatching { announceDriveInfoToPeers(force = true) } }
                    }
                    media.refresh()
                    FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer Drive info")
                    return PeerPushReceiveResult(handled = true)
                }

                if (PeerDriveMedia.isPacket(bytes)) {
                    val pointer = runCatching { PeerDriveMedia.decode(bytes, now) }.getOrNull()
                        ?: return PeerPushReceiveResult()
                    if (uid() != user) return PeerPushReceiveResult()
                    val matchingRow = rows(key).firstOrNull { it.peer == peerId && pointer.matches(it, inbound = true) }
                        ?: return PeerPushReceiveResult()
                    if (!recordReplayId(pointer.id.toString(), history, now)) return PeerPushReceiveResult()
                    val mediaId = pointer.id.toString()
                    if (media.alreadyReceived(route, mediaId)) {
                        scope.launch(Dispatchers.IO) { media.sendMediaAck(user, peerId, pointer) }
                        return PeerPushReceiveResult(handled = true)
                    }
                    media.enqueuePendingMedia(user, peerId, route, pointer)
                    val peerLabel = label(key, peer)
                    val senderDisplay = pointer.senderName.ifBlank { peerLabel }
                    val title = matchingRow.title.takeIf { it.isNotBlank() } ?: "Flashpaper"
                    val body = "$senderDisplay sent a ${if (pointer.isVideo) "video" else "photo"}."
                    recordPendingPeerMedia(
                        user = user,
                        record = PendingPeerMediaRecord(
                            id = mediaId,
                            route = route,
                            title = title,
                            body = body,
                            groupId = matchingRow.group,
                            timestampMs = now,
                        ),
                    )
                    if (onNotificationsChanged != null) {
                        onNotificationsChanged.invoke(user, true)
                    } else {
                        notifications.showInboxNotification(
                            titles = listOf(title),
                            tapId = "peer-media:$mediaId",
                            groupId = matchingRow.group,
                            body = body,
                        )
                    }
                    media.refresh()
                    FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated Drive media pointer")
                    return PeerPushReceiveResult(
                        handled = true,
                        mediaPeerId = peerId,
                        mediaId = mediaId,
                    )
                }

                if (PeerDriveAck.isPacket(bytes)) {
                    val ack = runCatching { PeerDriveAck.decode(bytes, now) }.getOrNull()
                        ?: return PeerPushReceiveResult()
                    if (uid() != user) return PeerPushReceiveResult()
                    if (!recordReplayId("ack:${ack.kind.code}:${ack.id}", history, now)) return PeerPushReceiveResult()
                    media.handleAck(user, peerId, ack)
                    return PeerPushReceiveResult(handled = true)
                }

                if (PeerDriveSnapshot.isPacket(bytes)) {
                    val snapshot = runCatching { PeerDriveSnapshot.decode(bytes, now) }.getOrNull()
                        ?: return PeerPushReceiveResult()
                    if (uid() != user) return PeerPushReceiveResult()
                    if (rows(key).none { it.peer == peerId && snapshot.matches(it, inbound = true) }) {
                        return PeerPushReceiveResult()
                    }
                    if (!recordReplayId("snap:${snapshot.id}", history, now)) return PeerPushReceiveResult()
                    media.handleIncomingSnapshot(user, peerId, snapshot)
                    return PeerPushReceiveResult(handled = true)
                }

                val isGroupSignal = bytes.size >= 4 && ByteBuffer.wrap(bytes, 0, 4).int == 0x46504731 // "FPG1"
                val signal = if (isGroupSignal) {
                    runCatching { GroupSignal.decode(bytes, now / 1000) }.getOrNull() ?: return PeerPushReceiveResult()
                } else null
                val id = signal?.id?.toString()
                    ?: runCatching { channel.parseTap(bytes, now / 1000).id }.getOrNull()
                    ?: return PeerPushReceiveResult()
                if (uid() != user) return PeerPushReceiveResult()
                if ((signal == null || signal.action == GroupSignal.Action.INVITE) &&
                    peers(key).none { it.contentEquals(peer) }) return PeerPushReceiveResult()
                if (!recordReplayId(id, history, now)) return PeerPushReceiveResult()
                val isPaired = peers(key).any { it.contentEquals(peer) }
                val effect = if (signal != null) {
                    val previousRows = rows(key)
                    val effect = applyGroupSignal(
                        rows = previousRows,
                        peer = peerId,
                        signal = signal,
                        now = now,
                        allowPreemptiveRemove = isPaired,
                    ) ?: return PeerPushReceiveResult()
                    val becameMember = effect.entry.state == State.MEMBER &&
                        previousRows.none { it.group == effect.entry.group && it.peer == effect.entry.peer && it.owned == effect.entry.owned && it.state == State.MEMBER }
                    if (effect.entry !in previousRows) put(key, effect.entry)
                    if (effect.entry.state == State.CLOSED) {
                        revokeRouteIfUnused(user, key, effect.entry.peer)
                    }
                    for ((target, action) in effect.replies) scope.launch {
                        runCatching { transmit(key, target, action) }
                            .onFailure { FirebaseRuntime.safeLogWarn("PeerPush", "Group reply unavailable") }
                    }
                    if (becameMember) {
                        scope.launch(Dispatchers.IO) { runCatching { announceDriveInfoToPeers(force = true) } }
                    }
                    effect
                } else null

                val peerLabel = label(key, peer)
                val body = if (effect == null) {
                    "$peerLabel sent you a tap."
                } else {
                    effect.notificationBody(peerLabel) ?: return PeerPushReceiveResult(handled = true)
                }
                val title = effect?.entry?.title?.takeIf { it.isNotBlank() } ?: "Flashpaper"

                if (signal != null && signal.action.isMedia) {
                    // Legacy media hint from older app version; Drive-backed clients use FPD1 pointers.
                    media.refresh()
                    return PeerPushReceiveResult(handled = true)
                }

                // Group membership events go to CHANNEL_INVITES so they never distort the tap badge.
                if (signal != null && signal.action != GroupSignal.Action.SEND_TAP && signal.action != GroupSignal.Action.GROUP_TAP) {
                    notifications.showGroupEventNotification(
                        title = title,
                        body = body,
                        groupId = effect?.entry?.group,
                    )
                    FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer group event")
                    return PeerPushReceiveResult(handled = true)
                }

                // Direct taps and group taps stack in GROUP_KEY_TAPS cleanly.
                val tapItem = InboxNotificationItem(
                    id = "peer-tap:$id",
                    title = title,
                    body = body,
                    groupId = effect?.entry?.group,
                    timestampMs = now,
                )
                ephemeralPeerTaps["$user:$id"] = tapItem
                if (onNotificationsChanged != null) {
                    onNotificationsChanged.invoke(user, true)
                } else {
                    notifications.showInboxNotification(
                        titles = listOf(title),
                        tapId = tapItem.id,
                        groupId = tapItem.groupId,
                        body = body,
                    )
                }
                FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer push")
                return PeerPushReceiveResult(handled = true)
            }
        }
        return PeerPushReceiveResult()
    }

    companion object {
        private const val REPLAY_WINDOW_MS = 86_400_000L
        private const val MAX_REPLAY_ENTRIES = 4096
        private const val MAX_CLOSED_PER_PEER = 32
        private const val MAX_PENDING_PEER_MEDIA = 128
    }
}

internal val PhoneMembership.cameraId: String
    get() = if (owned) group else "phone.$peer.$group"
