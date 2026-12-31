package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneRoster
import com.joeblau.flashpaper.core.model.senderDisplayName
import java.io.File
import java.nio.ByteBuffer
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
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
import com.joeblau.flashpaper.core.model.NearbyPairingOffer
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PairedContacts
import com.joeblau.flashpaper.core.model.PhonePairingIdentity
import com.joeblau.flashpaper.core.model.ReceivedPairingOffer
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
internal val phoneMembershipJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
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
            require(PeerPacketClock.isValidSeconds(sentAt, now))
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
            require(PeerPacketClock.isValidSeconds(sentAt, now))
            val id = UUID(buf.long, buf.long)
            val oldPub = data.copyOfRange(28, 60)
            require(MessageDigest.isEqual(oldPub, expectedOldPublicKey))
            return id
        }
    }
}

internal suspend fun runPeerHandoff(
    registerRoute: suspend () -> Unit,
    sendAcknowledgement: suspend () -> Unit,
    revokeOldRoute: suspend () -> Unit,
) {
    registerRoute()
    sendAcknowledgement()
    revokeOldRoute()
}

/** The peerPush endpoint refused a request with HTTP 429; callers pause instead of continuing a burst. */
internal class PeerPushRateLimited : IllegalStateException("Push rate limited (HTTP 429)")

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
        require(notice.v == 1 && notice.kind == "tap" && PeerPacketClock.isValidSeconds(notice.sentAt, now))
        require(UUID.fromString(notice.id).toString().equals(notice.id, ignoreCase = true))
        return notice
    }
}

/**
 * Outcome of processing an incoming `peer_sync_v1` FCM payload on Android.
 */
internal typealias PeerPushFollowUp = suspend () -> Unit

data class PeerPushReceiveResult(
    val handled: Boolean = false,
    val mediaPeerId: String? = null,
    val mediaId: String? = null,
    internal val followUps: List<PeerPushFollowUp> = emptyList(),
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

@Serializable
internal data class PendingDepartureRecord(
    val row: PhoneMembership,
    val action: String,
    val signalId: String,
    val sentAt: Long,
) {
    fun toSignal(nowSec: Long = sentAt): GroupSignal = GroupSignal(
        action = GroupSignal.Action.valueOf(action),
        group = row.group,
        generation = row.generation,
        sentAt = maxOf(sentAt, nowSec),
        id = UUID.fromString(signalId),
    )
}

@Serializable
internal data class PendingPeerFollowUp(
    val id: String = UUID.randomUUID().toString(),
    val user: String,
    val kind: Kind,
    val createdAtMs: Long,
    val ownerKeyPub: String? = null,
    val row: PhoneMembership? = null,
    val groupAction: String? = null,
    val route: String? = null,
    val routeOwner: String? = null,
    val peerId: String? = null,
    val ackKindCode: Int? = null,
    val ackGroup: String? = null,
    val ackGeneration: Long? = null,
    val ackToOwner: Boolean? = null,
    val ackMediaId: String? = null,
    val ackSentMs: Long? = null,
    /** The room of a `ROOM_` follow-up. */
    val room: String? = null,
    /** The box of a held envelope, or an offer. */
    val packet: String? = null,
) {
    @Serializable
    enum class Kind {
        REFRESH,
        GROUP_SIGNAL,
        REVOKE_ROUTE,
        MEDIA_ACK,
        HANDLE_ACK,
        SYNC_SNAPSHOTS,
        COMPLETE_HANDOFFS,
        TILE_RENAMES,

        /** An envelope from a key that was not in the room yet. */
        ROOM_ENVELOPE,

        /** Something changed in the room. */
        ROOM_VISIT,

        /** This phone joined and has not told the others yet. */
        ROOM_GREETING,

        /** The owner offers a room to a member that joined without one. */
        ROOM_OFFER,

        /** A member's tap for those it could not reach itself. */
        ROOM_TAP,
    }
}

@Serializable
private data class StoredPeerProfile(val name: String?, val jpeg: String?, val sent: Long)

/**
 * Persisted wall-clock throttles and non-negative elapsed durations (mirrors Apple's `WallClock`).
 * A stamp later than [now] means the clock moved back, so throttles treat it as expired and
 * elapsed-time checks clamp to `0L` (F160).
 */
internal object WallClock {
    fun elapsed(since: Long, now: Long): Long = maxOf(0L, now - since)

    fun isDue(stamp: Long, now: Long, intervalMs: Long): Boolean =
        stamp <= 0L || stamp > now || now - stamp >= intervalMs
}

internal fun <T> deduplicatePeerDeliveryTargets(targets: List<Pair<T, PhoneMembership>>): List<Pair<T, PhoneMembership>> =
    targets.distinctBy { (_, row) -> row.peer }

/**
 * Shared membership-history rule (#85 C0131), identical to PhoneGroups.swift mergeMembershipHistory:
 * the newer invitation generation wins. Generations strictly increase per identity and group (C0130),
 * so a re-invitation after a CLOSED tombstone expired supersedes a stale MEMBER row. At equal
 * generations CLOSED > MEMBER > JOINING > INVITED, and the incoming row wins a full tie.
 */
internal fun mergeMigratedMembership(existing: PhoneMembership, incoming: PhoneMembership): PhoneMembership {
    require(
        membershipGroupId(existing.group) == membershipGroupId(incoming.group) &&
            existing.peer == incoming.peer &&
            existing.owned == incoming.owned,
    )
    val canonicalExisting = membershipGroupId(existing.group).let {
        if (it == existing.group) existing else existing.copy(group = it)
    }
    val canonicalIncoming = membershipGroupId(incoming.group).let {
        if (it == incoming.group) incoming else incoming.copy(group = it)
    }
    if (canonicalExisting.generation != canonicalIncoming.generation) {
        return if (canonicalIncoming.generation > canonicalExisting.generation) canonicalIncoming else canonicalExisting
    }
    return if (membershipRank(canonicalIncoming.state) >= membershipRank(canonicalExisting.state)) {
        canonicalIncoming
    } else {
        canonicalExisting
    }
}

private fun membershipRank(state: State): Int = when (state) {
    State.INVITED -> 0
    State.JOINING -> 1
    State.MEMBER -> 2
    State.CLOSED -> 3
}

internal class PeerPushRejectedException(val statusCode: Int) :
    IllegalStateException("Push unavailable (HTTP $statusCode)")

class PeerPush internal constructor(
    internal val authState: StateFlow<AuthState>,
    private val context: Context,
    private val keyStore: SecretKeyStore,
    private val notifications: NotificationHelper,
    private val scope: CoroutineScope,
    private val ownedGroup: (String) -> FlashGroup?,
    onInbox: (String) -> Unit,
    private val httpClientProvider: (() -> OkHttpClient)? = null,
    private val onNotificationsChanged: ((uid: String, alertNewArrival: Boolean) -> Unit)? = null,
    private val driveTransport: PeerDriveTransport? = null,
    private val postForResponseOverride: (suspend (String, Map<String, String>) -> Pair<Int, String>)? = null,
    private val uid: () -> String?,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = {
        if (android.os.Build.VERSION.SDK_INT > 0) android.os.SystemClock.elapsedRealtime()
        else System.nanoTime() / 1_000_000L
    },
    private val bridgePeerMediaToCloud: (suspend (uid: String, groupId: String, mediaFile: File, type: Int, senderName: String?) -> Unit)? = null,
    private val rateLimitPauseMs: Long = RATE_LIMIT_PAUSE_MS,
    private val requestBudget: Int = REQUEST_BUDGET,
    private val requestWindowMs: Long = REQUEST_WINDOW_MS,
    private val joinRetryDelaysMs: List<Long> = JOIN_RETRY_DELAYS_MS,
    /** Test seam for the peerRoom endpoint. Overriding only peerPush leaves this phone without rooms. */
    roomTransport: (suspend (user: String, body: JsonObject) -> Pair<Int, String>)? = null,
) : PeerNotifications {
    internal val media = PhoneMedia(
        context = context,
        scope = scope,
        push = this,
        uid = uid,
        onInbox = onInbox,
        drive = driveTransport,
        clockMs = clockMs,
        monotonicClockMs = monotonicClockMs,
        bridgePeerMediaToCloud = bridgePeerMediaToCloud,
    )
    internal val rooms = GroupRooms(
        context = context,
        push = this,
        scope = scope,
        uid = uid,
        clockMs = clockMs,
        monotonicClockMs = monotonicClockMs,
        transport = roomTransport ?: if (postForResponseOverride == null) ::postRoom else null,
    )
    private val ephemeralPeerTaps = java.util.concurrent.ConcurrentHashMap<String, InboxNotificationItem>()
    private val pendingMediaLock = Any()

    internal fun notifyNotificationsChanged(user: String, alertNewArrival: Boolean) {
        onNotificationsChanged?.invoke(user, alertNewArrival)
    }

    internal fun activePendingNotificationItems(user: String? = uid()): List<InboxNotificationItem> {
        if (user.isNullOrBlank()) return emptyList()
        val now = clockMs()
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
            val cutoff = clockMs() - REPLAY_WINDOW_MS
            val existing = readPendingPeerMediaLocked(user)
                .filter { it.timestampMs >= cutoff && (!it.id.equals(record.id, ignoreCase = true) || it.route != record.route) }
            writePendingPeerMediaLocked(user, (existing + record).takeLast(MAX_PENDING_PEER_MEDIA))
        }
    }

    private fun migratePendingMediaRoute(user: String, old: String, new: String) {
        synchronized(pendingMediaLock) {
            val existing = readPendingPeerMediaLocked(user)
            val migrated = existing.map { if (it.route == old) it.copy(route = new) else it }
            if (migrated != existing) writePendingPeerMediaLocked(user, migrated)
        }
    }

    internal fun markPendingPeerMediaResolved(user: String, mediaId: String, route: String? = null): Boolean {
        synchronized(pendingMediaLock) {
            val existing = readPendingPeerMediaLocked(user)
            val remaining = existing.filterNot {
                it.id.equals(mediaId, ignoreCase = true) && (route == null || it.route == route)
            }
            if (remaining.size == existing.size) return false
            writePendingPeerMediaLocked(user, remaining)
            return true
        }
    }

    private fun clearPendingPeerMediaForRoute(user: String, route: String): Boolean {
        synchronized(pendingMediaLock) {
            val existing = readPendingPeerMediaLocked(user)
            val remaining = existing.filterNot { it.route == route }
            if (remaining.size == existing.size) return false
            writePendingPeerMediaLocked(user, remaining)
            return true
        }
    }

    /** Opening the app acknowledges ephemeral taps without cancelling unresolved media downloads. */
    internal fun acknowledgePeerAlerts(user: String) {
        val prefix = "$user:"
        ephemeralPeerTaps.keys.removeIf { it.startsWith(prefix) }
    }

    private fun readPendingPeerMediaLocked(user: String): List<PendingPeerMediaRecord> {
        val raw = prefs.getString("pending.media.$user", null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<PendingPeerMediaRecord>>(raw) }.getOrDefault(emptyList())
    }

    // Written synchronously: a background push may be the process's last act before it is killed,
    // and the unresolved-media record must survive to drive the next retry and notification.
    private fun writePendingPeerMediaLocked(user: String, records: List<PendingPeerMediaRecord>) {
        if (records.isEmpty()) {
            prefs.edit().remove("pending.media.$user").commit()
        } else {
            prefs.edit().putString("pending.media.$user", Json.encodeToString(records)).commit()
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


    /** Returns ONLY the peer's published profile display name, never the owner's private local nickname (F076). */
    internal fun publishedProfileName(user: String, row: PhoneMembership): String? {
        if (user != uid()) return null
        val key = localKeyForPeer(user, row.peer) ?: return null
        return peerProfile(key, row)?.name
            ?: prefs.getString("profile.name.${key.publicKey.web64()}.${row.peer}", null)
    }

    internal suspend fun sendSilentControl(user: String, peerId: String, payload: ByteArray, group: String? = null) {
        require(user == uid())
        deliver(user, requireNotNull(localKeyForPeer(user, peerId)), peerId, group, "silent", payload)
    }

    internal suspend fun sendMediaPointer(user: String, peerId: String, pointer: PeerDriveMedia) {
        require(user == uid())
        deliver(user, requireNotNull(localKeyForPeer(user, peerId)), peerId, pointer.group, "notify", pointer.encode())
    }

    /** Uses the inbox on the peer's card in the group's room, or the pairwise route when it has none. */
    private suspend fun deliver(
        user: String,
        key: AgreementKeyPair,
        peerId: String,
        group: String?,
        action: String,
        payload: ByteArray,
        mayReadRoom: Boolean = true,
    ) {
        val channel = PeerChannel(key, Base64.getUrlDecoder().decode(peerId))
        val box = channel.sealBytes(payload)
        if (rooms.send(user, key, peerId, group, action, box, mayReadRoom)) return
        // Members who are not the owner have never registered a route for each other.
        if (allRows(user).none { it.peer == peerId } && peers(key).none { it.web64() == peerId }) throw PeerPushRejectedException(404)
        postBox(user, action, channel.destination, box)
    }

    internal suspend fun postBox(user: String, action: String, route: String, box: String) {
        if (action == "silent") postSilent(user, route, box)
        else post(user, mapOf("action" to action, "route" to route, "box" to box))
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
    private val departureMutex = Mutex()
    private val outboxMutex = Mutex()
    private val retiringUsers: MutableSet<String> = ConcurrentHashMap.newKeySet()

    internal fun beginIdentityRetirement(user: String?) {
        if (!user.isNullOrBlank()) retiringUsers.add(user)
    }

    internal fun endIdentityRetirement(user: String?) {
        if (!user.isNullOrBlank()) retiringUsers.remove(user)
    }

    private fun isIdentityRetiring(user: String): Boolean = user in retiringUsers

    private suspend fun resolveFcmToken(): String? =
        CloudPushBridge.latestFcmToken ?: CloudPushBridge.fetchCurrentTokenIfConfigured(context)

    @Volatile
    private var membershipsCache: CachedMembershipsSnapshot? = null

    /** Test seam: runs inside [loadMemberships] after the stored rows are read and before the snapshot is cached. */
    @Volatile
    internal var afterMembershipsRead: ((List<PhoneMembership>) -> Unit)? = null

    private val pairsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        membershipsCache = null
    }

    init {
        pairs.registerOnSharedPreferenceChangeListener(pairsChangeListener)
        scope.launch {
            var initialized = false
            var previousUid: String? = null
            authState.collect { state ->
                val accountUid = (state as? AuthState.SignedIn)?.user?.uid
                if (initialized && accountUid != previousUid) {
                    ephemeralPeerTaps.clear()
                    media.onAccountTransition()
                    media.refresh()
                }
                previousUid = accountUid
                initialized = true
            }
        }
    }

    // Never bootstrap from the network on a messaging callback. The account must already own this key.
    internal fun local(user: String): AgreementKeyPair? {
        val pair = keyStore.readAgreementKeyPair() ?: return null
        return pair.takeIf { keyStore.readKey("pairing.$user")?.contentEquals(pair.publicKey) == true }
    }

    /** Archived pre-rotation X25519 key kept locally during the rolling migration grace window. */
    private fun legacyLocal(user: String, allowExpired: Boolean = false): AgreementKeyPair? {
        val legacyPriv = runCatching {
            keyStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY)
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES } ?: return null
        val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(legacyPriv)
        val expectedLegacyPub = keyStore.readKey("legacyPairing.$user") ?: return null
        if (!expectedLegacyPub.contentEquals(legacyPub)) return null
        if (!allowExpired) {
            val metadata = runCatching { keyStore.readString(KeyStoreAliases.PKI_KEY_METADATA) }.getOrNull()
            val rotatedAt = metadata?.split(':')?.getOrNull(1)?.toLongOrNull() ?: return null
            if (CloudPkiRepository.isLegacyGraceExpired(rotatedAt, clockMs())) return null
        }
        val current = local(user)
        if (current != null && current.publicKey.contentEquals(legacyPub)) return null
        return AgreementKeyPair(legacyPriv, legacyPub)
    }

    /** Resolves all known local agreement keys owned by [user], including scoped keyStore entries during sign-out/switch (F097). */
    private fun allIdentitiesForUser(user: String, allowExpiredLegacy: Boolean = false): List<AgreementKeyPair> {
        val list = mutableListOf<AgreementKeyPair>()
        local(user)?.let { list += it }
        val scopedPriv = runCatching {
            keyStore.readKey("identity.$user.${KeyStoreAliases.PRIVATE_ENCRYPTION_KEY}")
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
        if (scopedPriv != null) {
            runCatching {
                val scopedPub = PublicKeyCryptography.deriveAgreementPublicKey(scopedPriv)
                val expected = keyStore.readKey("pairing.$user")
                if ((expected == null || expected.contentEquals(scopedPub)) &&
                    list.none { it.publicKey.contentEquals(scopedPub) }
                ) {
                    list += AgreementKeyPair(scopedPriv, scopedPub)
                }
            }
        }
        legacyLocal(user, allowExpired = allowExpiredLegacy)?.let { legacy ->
            if (list.none { it.publicKey.contentEquals(legacy.publicKey) }) list += legacy
        }
        val scopedLegacyPriv = runCatching {
            keyStore.readKey("identity.$user.${KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY}")
        }.getOrNull()?.takeIf { it.size == PublicKeyCryptography.KEY_SIZE_BYTES }
        if (scopedLegacyPriv != null) {
            runCatching {
                val legacyPub = PublicKeyCryptography.deriveAgreementPublicKey(scopedLegacyPriv)
                val expected = keyStore.readKey("legacyPairing.$user")
                if (expected != null && expected.contentEquals(legacyPub) &&
                    list.none { it.publicKey.contentEquals(legacyPub) }
                ) {
                    list += AgreementKeyPair(scopedLegacyPriv, legacyPub)
                }
            }
        }
        return list
    }

    internal fun activeIdentities(user: String): List<AgreementKeyPair> {
        val current = local(user) ?: return emptyList()
        val legacy = legacyLocal(user)
        return if (legacy != null) listOf(current, legacy) else listOf(current)
    }

    private fun localKeyForPeer(user: String, peerId: String): AgreementKeyPair? {
        val current = local(user) ?: return null
        if (deliveryPeers(current).any { it.web64() == peerId }) return current
        val legacy = legacyLocal(user)
        if (legacy != null && deliveryPeers(legacy).any { it.web64() == peerId }) return legacy
        val published = rooms.publishedKey(user, peerId)
        return activeIdentities(user).firstOrNull { it.publicKey.web64() == published } ?: current
    }

    /** Resolves the identity that holds a paired_phones entry for [peerId] (F018). */
    private fun pairedKeyForPeer(user: String, peerId: String): AgreementKeyPair? =
        activeIdentities(user).firstOrNull { key -> peers(key).any { it.web64() == peerId } }

    private fun cleanupPeerMetadataLocked(ownerId: String, peerId: String, editor: SharedPreferences.Editor) {
        editor
            .remove("name.$ownerId.$peerId")
            .remove("drive.email.$ownerId.$peerId")
            .remove("drive.announced.$ownerId.$peerId")
            .remove("drive.announced.digest.$ownerId.$peerId")
            .remove("profile.name.$ownerId.$peerId")
            .remove("rotate.sent.$peerId")
            .remove("rotate.ack.$ownerId.$peerId")
            .remove("rotate.old.$ownerId.$peerId")
            .remove("rotate.alias.$ownerId.$peerId")
    }

    private fun pendingLinkJoinSlot(key: AgreementKeyPair, row: PhoneMembership): String =
        PENDING_LINK_JOIN + key.publicKey.web64() + "." + membershipGroupId(row.group) + "." + row.peer + "." + row.generation

    private fun savePendingLinkJoin(key: AgreementKeyPair, row: PhoneMembership, link: PhoneGroupLink, box: String) {
        check(prefs.edit().putString(pendingLinkJoinSlot(key, row), "${link.route} $box ${clockMs()} ${link.bytes.web64()}").commit())
    }

    private fun readPendingLinkJoin(key: AgreementKeyPair, row: PhoneMembership): Pair<String, String>? {
        val raw = prefs.getString(pendingLinkJoinSlot(key, row), null) ?: return null
        val parts = raw.split(' ')
        if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank() || parts[0] == USED_LINK_ROUTE) return null
        return parts[0] to parts[1]
    }

    /** The link of a pending join, for asking the group's room. */
    private fun readPendingLinkSecret(key: AgreementKeyPair, row: PhoneMembership): ByteArray? =
        prefs.getString(pendingLinkJoinSlot(key, row), null)?.split(' ')?.getOrNull(3)
            ?.let { runCatching { RoomFormat.decode(it) }.getOrNull() }

    /** Stops asking the owner's push route. The room is asked for as long as the join is pending. */
    private fun clearPendingLinkJoin(key: AgreementKeyPair, row: PhoneMembership) {
        val slot = pendingLinkJoinSlot(key, row)
        val parts = prefs.getString(slot, null)?.split(' ') ?: return
        if (parts.size == 4) {
            prefs.edit().putString(slot, "$USED_LINK_ROUTE $USED_LINK_ROUTE ${parts[2]} ${parts[3]}").apply()
        } else {
            prefs.edit().remove(slot).apply()
        }
    }

    private data class LegacyMigrationCandidate(
        val channelPeer: ByteArray,
        val targetPeer: ByteArray,
        val isAlias: Boolean,
    )

    private fun legacyAliasPrefix(legacy: AgreementKeyPair): String =
        ROTATE_ALIAS_PREFIX + legacy.publicKey.web64() + "."

    private fun activeLegacyAliases(legacy: AgreementKeyPair): List<Pair<ByteArray, ByteArray>> {
        val prefix = legacyAliasPrefix(legacy)
        val result = mutableListOf<Pair<ByteArray, ByteArray>>()
        for ((slot, value) in prefs.all) {
            if (!slot.startsWith(prefix) || value !is String) continue
            val oldPeer = runCatching { Base64.getUrlDecoder().decode(slot.removePrefix(prefix)) }.getOrNull()
                ?.takeIf { PhonePairingIdentity.isValidPublicKey(it) } ?: continue
            val newPeerId = value.substringBefore(' ')
            val newPeer = runCatching { Base64.getUrlDecoder().decode(newPeerId) }.getOrNull()
                ?.takeIf { PhonePairingIdentity.isValidPublicKey(it) } ?: continue
            result += oldPeer to newPeer
        }
        return result
    }

    private fun legacyMigrationCandidates(legacy: AgreementKeyPair): List<LegacyMigrationCandidate> {
        val candidates = mutableListOf<LegacyMigrationCandidate>()
        for (peer in deliveryPeers(legacy)) {
            candidates += LegacyMigrationCandidate(channelPeer = peer, targetPeer = peer, isAlias = false)
        }
        val liveIds = candidates.mapTo(HashSet()) { it.channelPeer.web64() }
        for ((oldPeer, newPeer) in activeLegacyAliases(legacy)) {
            if (oldPeer.web64() !in liveIds) {
                candidates += LegacyMigrationCandidate(channelPeer = oldPeer, targetPeer = newPeer, isAlias = true)
            }
        }
        return candidates
    }

    private fun deferredOldRoutePrefix(key: AgreementKeyPair): String =
        ROTATE_OLD_PREFIX + key.publicKey.web64() + "."

    private fun saveDeferredOldRouteLocked(
        key: AgreementKeyPair,
        oldPeer: ByteArray,
        newPeer: ByteArray,
        firstAttemptMs: Long,
        editor: SharedPreferences.Editor,
    ) {
        editor.putString(
            deferredOldRoutePrefix(key) + oldPeer.web64(),
            "${newPeer.web64()} $firstAttemptMs",
        )
    }

    private fun readDeferredOldRoutesForTarget(key: AgreementKeyPair, targetPeerId: String): List<Pair<String, ByteArray>> {
        val prefix = deferredOldRoutePrefix(key)
        val matches = mutableListOf<Pair<String, ByteArray>>()
        for ((slot, value) in prefs.all) {
            if (!slot.startsWith(prefix) || value !is String) continue
            if (value.substringBefore(' ') != targetPeerId) continue
            val oldPeer = runCatching { Base64.getUrlDecoder().decode(slot.removePrefix(prefix)) }.getOrNull()
                ?.takeIf { PhonePairingIdentity.isValidPublicKey(it) } ?: continue
            matches += slot to oldPeer
        }
        return matches
    }

    internal fun hasLegacyPeers(): Boolean {
        val user = uid() ?: return false
        val legacy = legacyLocal(user) ?: return false
        return deliveryPeers(legacy).isNotEmpty()
    }

    internal suspend fun revokeLegacyRoutes() = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val legacy = legacyLocal(user, allowExpired = true) ?: return@withContext
        val routesToRevoke = mutableListOf<Pair<String, String>>()
        for (peer in deliveryPeers(legacy)) {
            runCatching { PeerChannel(legacy, peer) }.getOrNull()?.let { ch ->
                routesToRevoke.add(ch.incoming to ch.owner)
                media.retireChannel(ch)
            }
        }
        val invitePrefix = linkPrefix(legacy.publicKey)
        val legacyOwner = legacy.publicKey.web64()
        val ownerPrefix = Base64.getEncoder().encodeToString(legacy.publicKey) + "."
        synchronized(this@PeerPush) {
            val changes = prefs.edit()
            val current = local(user)
            for ((oldPeer, _) in activeLegacyAliases(legacy)) {
                runCatching { PeerChannel(legacy, oldPeer) }.getOrNull()?.let { ch ->
                    routesToRevoke.add(ch.incoming to ch.owner)
                }
                if (current != null) {
                    runCatching { PeerChannel(current, oldPeer) }.getOrNull()?.let { ch ->
                        routesToRevoke.add(ch.incoming to ch.owner)
                    }
                }
            }
            for ((slot, value) in prefs.all) {
                if (slot.startsWith(invitePrefix) && value is String) {
                    val cred = value.substringAfter(' ', "")
                    if (cred.isNotEmpty()) routesToRevoke.add(slot.removePrefix(invitePrefix) to cred)
                    changes.remove(slot).remove("deferred." + slot)
                }
                if (slot.startsWith(ROTATE_OLD_PREFIX + "$legacyOwner.") && value is String) {
                    val oldPeer = runCatching {
                        Base64.getUrlDecoder().decode(slot.removePrefix(ROTATE_OLD_PREFIX + "$legacyOwner."))
                    }.getOrNull()
                    if (oldPeer != null) {
                        runCatching { PeerChannel(legacy, oldPeer) }.getOrNull()?.let { ch ->
                            routesToRevoke.add(ch.incoming to ch.owner)
                        }
                    }
                    changes.remove(slot)
                }
                if (slot.startsWith("name.$legacyOwner.") ||
                    slot.startsWith("list.$legacyOwner.") ||
                    slot.startsWith("drive.email.$legacyOwner.") ||
                    slot.startsWith("drive.announced.$legacyOwner.") ||
                    slot.startsWith("drive.announced.digest.$legacyOwner.") ||
                    slot.startsWith("profile.name.$legacyOwner.") ||
                    slot.startsWith("rotate.ack.$legacyOwner.") ||
                    slot.startsWith(ROTATE_ALIAS_PREFIX + "$legacyOwner.") ||
                    slot.startsWith(PENDING_LINK_JOIN + "$legacyOwner.")
                ) {
                    changes.remove(slot)
                }
            }
            for (row in rows(legacy)) {
                changes.remove(profileSlot(legacy, row))
                changes.remove(pendingLinkJoinSlot(legacy, row))
                deleteRosterFiles(legacy, row)
            }
            changes.remove("groups." + legacy.publicKey.web64())
                .remove("departures." + legacy.publicKey.web64())
                .commit()
            val pairChanges = pairs.edit()
            for (entry in pairs.all.keys) {
                if (entry.startsWith(ownerPrefix)) pairChanges.remove(entry)
            }
            pairChanges.apply()
            membershipsCache = null
        }
        for ((route, ownerCred) in routesToRevoke) revokeRoute(user, route, ownerCred)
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
        // If we are simultaneously rotating away from `localKey` (legacy), record a durable
        // oldPeer -> newPeer alias so the peer's in-flight FPK2 / FPK1 on (current, oldPeer)
        // converges directly to (current, newPeer) without deadlock (F021).
        val activeUser = uid()
        val isLocalLegacy = activeUser != null &&
            legacyLocal(activeUser)?.publicKey?.contentEquals(localKey.publicKey) == true
        if (isLocalLegacy) {
            val aliasPrefix = legacyAliasPrefix(localKey)
            val now = clockMs()
            for ((slot, value) in prefs.all) {
                if (slot.startsWith(aliasPrefix) && value is String && value.substringBefore(' ') == oldId) {
                    changes.putString(slot, "$newId $now")
                }
            }
            changes.putString(aliasPrefix + oldId, "$newId $now")
            // Allow immediate outbound FPK1 probe toward newPeer on (legacy, newPeer).
            changes.remove("rotate.sent.$oldId")
            changes.remove("rotate.sent.$newId")
        }
        val existingRows = rows(localKey)
        activeUser?.let { user -> journalCameraTileRenames(user, phoneTileRenames(existingRows, oldId, newId)) }
        val updated = existingRows.map { row ->
            if (row.peer == oldId) {
                val migrated = row.copy(peer = newId)
                moveRosterFiles(localKey, row, localKey, migrated)
                val oldProfileSlot = profileSlot(localKey, row)
                val newProfileSlot = profileSlot(localKey, migrated)
                prefs.getString(oldProfileSlot, null)?.let { storedProfile ->
                    if (!prefs.contains(newProfileSlot)) changes.putString(newProfileSlot, storedProfile)
                    changes.remove(oldProfileSlot)
                }
                val oldLinkSlot = pendingLinkJoinSlot(localKey, row)
                val newLinkSlot = pendingLinkJoinSlot(localKey, migrated)
                prefs.getString(oldLinkSlot, null)?.let { storedLink ->
                    if (!prefs.contains(newLinkSlot)) changes.putString(newLinkSlot, storedLink)
                    changes.remove(oldLinkSlot)
                }
                migrated
            } else row
        }
        changes.commit()
        // Migrate queued departures so retryDepartures targets newPeer instead of dropping them (F072).
        val existingDepartures = pendingDepartures(localKey)
        if (existingDepartures.any { it.row.peer == oldId }) {
            val migratedDepartures = existingDepartures.map { dep ->
                if (dep.row.peer == oldId) dep.copy(row = dep.row.copy(peer = newId)) else dep
            }.distinctBy { it.signalId }
            saveDepartures(localKey, migratedDepartures)
        }
        // Migrate PhoneMedia queues, receipts, pending snapshots, tracked uploads, and outbound pointers
        // BEFORE store() commits and triggers media.refresh() (F015).
        if (activeUser != null) {
            runCatching {
                val oldChannel = PeerChannel(localKey, oldPeer)
                val newChannel = PeerChannel(localKey, newPeer)
                media.migrateChannel(
                    user = activeUser,
                    oldPeer = oldId,
                    newPeer = newId,
                    old = oldChannel,
                    new = newChannel,
                    triggerRefresh = false,
                )
                migratePendingMediaRoute(user = activeUser, old = oldChannel.incoming, new = newChannel.incoming)
            }
        }
        store(localKey, mergeMembershipHistory(updated))
    }

    private val cameraTileRenameListeners = java.util.concurrent.CopyOnWriteArrayList<CameraTileRenameListener>()
    private val cameraTileRenameLock = Mutex()

    /** Registers a layer whose saved state is keyed by camera tile id (#85 C0123). */
    fun addCameraTileRenameListener(listener: CameraTileRenameListener) {
        cameraTileRenameListeners += listener
    }

    private fun cameraTileRenameSlot(user: String) = "tiles.renamed.$user"

    private fun pendingCameraTileRenames(user: String): Map<String, String> =
        prefs.getString(cameraTileRenameSlot(user), null)
            ?.let { runCatching { Json.decodeFromString<Map<String, String>>(it) }.getOrNull() }
            .orEmpty()

    /** Durably records tile renames before the rows move, so a crash cannot orphan saved state. */
    private fun journalCameraTileRenames(user: String, renames: Map<String, String>) {
        if (renames.isEmpty()) return
        synchronized(cameraTileRenameListeners) {
            val merged = mergeTileRenames(pendingCameraTileRenames(user), renames)
            prefs.edit().putString(cameraTileRenameSlot(user), Json.encodeToString(merged)).commit()
        }
    }

    /**
     * Hands journaled tile renames to every listener, then clears the entries they applied.
     * Runs after a remote key rotation and on every [refresh], so a failed or interrupted pass is retried.
     */
    internal suspend fun applyPendingCameraTileRenames(user: String? = uid()) {
        if (user == null || cameraTileRenameListeners.isEmpty()) return
        cameraTileRenameLock.withLock {
            val renames = pendingCameraTileRenames(user)
            if (renames.isEmpty()) return
            for (listener in cameraTileRenameListeners) listener.renameCameraTiles(user, renames)
            synchronized(cameraTileRenameListeners) {
                val remaining = pendingCameraTileRenames(user).filter { (old, new) -> renames[old] != new }
                val changes = prefs.edit()
                if (remaining.isEmpty()) changes.remove(cameraTileRenameSlot(user))
                else changes.putString(cameraTileRenameSlot(user), Json.encodeToString(remaining))
                changes.commit()
            }
        }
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
        val oldAliasPrefix = legacyAliasPrefix(fromLegacy)
        for ((slot, value) in prefs.all) {
            if (slot.startsWith(oldAliasPrefix) && value is String && value.substringBefore(' ') == peerId) {
                changes.remove(slot)
            }
        }
        val legacyRows = rows(fromLegacy)
        val (moving, staying) = legacyRows.partition { it.peer == peerId }
        val targetRows = rows(toCurrent) + moving.map { row ->
            moveRosterFiles(fromLegacy, row, toCurrent, row)
            val oldProfileSlot = profileSlot(fromLegacy, row)
            val newProfileSlot = profileSlot(toCurrent, row)
            prefs.getString(oldProfileSlot, null)?.let { storedProfile ->
                if (!prefs.contains(newProfileSlot)) changes.putString(newProfileSlot, storedProfile)
                changes.remove(oldProfileSlot)
            }
            val oldLinkSlot = pendingLinkJoinSlot(fromLegacy, row)
            val newLinkSlot = pendingLinkJoinSlot(toCurrent, row)
            prefs.getString(oldLinkSlot, null)?.let { storedLink ->
                if (!prefs.contains(newLinkSlot)) changes.putString(newLinkSlot, storedLink)
                changes.remove(oldLinkSlot)
            }
            row
        }
        changes.remove("rotate.sent.$peerId").commit()
        // Move queued departures for peer from legacy to current, deduplicating by signalId (F072).
        val legacyDepartures = pendingDepartures(fromLegacy)
        val (movingDepartures, stayingDepartures) = legacyDepartures.partition { it.row.peer == peerId }
        if (movingDepartures.isNotEmpty()) {
            val mergedDepartures = (pendingDepartures(toCurrent) + movingDepartures)
                .distinctBy { it.signalId }
                .takeLast(256)
            saveDepartures(toCurrent, mergedDepartures)
            saveDepartures(fromLegacy, stayingDepartures)
        }
        // Migrate PhoneMedia queues and receipts BEFORE store() commits and triggers media.refresh() (F015).
        uid()?.let { activeUser ->
            runCatching {
                val oldChannel = PeerChannel(fromLegacy, peer)
                val newChannel = PeerChannel(toCurrent, peer)
                media.migrateChannel(
                    user = activeUser,
                    oldPeer = peerId,
                    newPeer = peerId,
                    old = oldChannel,
                    new = newChannel,
                    triggerRefresh = false,
                )
                migratePendingMediaRoute(user = activeUser, old = oldChannel.incoming, new = newChannel.incoming)
            }
        }
        store(toCurrent, mergeMembershipHistory(targetRows))
        store(fromLegacy, staying)
    }

    private fun peers(key: AgreementKeyPair): List<ByteArray> {
        val prefix = Base64.getEncoder().encodeToString(key.publicKey) + "."
        return pairs.all.mapNotNull { (name, paired) ->
            if (paired != true || !name.startsWith(prefix)) return@mapNotNull null
            runCatching { Base64.getDecoder().decode(name.removePrefix(prefix)) }.getOrNull()?.takeIf {
                PhonePairingIdentity.isValidPublicKey(it) &&
                    PublicKeyCryptography.isValidAgreementPublicKey(it) &&
                    !it.contentEquals(key.publicKey)
            }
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
        uid()?.let { rooms.memberName(it, id) }?.let { return it }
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
        synchronized(this@PeerPush) {
            if (user != uid()) return@withContext
            val identities = activeIdentities(user)
            if (identities.isEmpty()) return@withContext
            val peersByIdentity = identities.map { key ->
                key to peers(key).map { it.web64() }.toSet()
            }
            if (selection.isNotEmpty()) {
                val allKnown = peersByIdentity.flatMap { it.second }.toSet()
                require(allKnown.containsAll(selection))
            }
            val editor = prefs.edit()
            for ((key, keyIds) in peersByIdentity) {
                val field = "list." + key.publicKey.web64() + "." + name
                val scoped = selection.intersect(keyIds)
                if (scoped.isEmpty()) editor.remove(field) else editor.putStringSet(field, scoped.toSet())
            }
            check(editor.commit())
        }
    }

    override suspend fun renamePhone(id: String, name: String) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        synchronized(this@PeerPush) {
            if (user != uid()) return@withContext
            val matchingKeys = activeIdentities(user).filter { key -> peers(key).any { it.web64() == id } }
            require(matchingKeys.isNotEmpty())
            val editor = prefs.edit()
            for (key in matchingKeys) {
                editor.putString("name." + key.publicKey.web64() + "." + id, name)
            }
            check(editor.commit())
        }
    }

    override suspend fun unpair(id: String) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val decodedPeer = runCatching { Base64.getUrlDecoder().decode(id) }.getOrNull()
        registration.withLock {
            departureMutex.withLock {
                val identities = activeIdentities(user)
                if (identities.isEmpty()) return@withLock
                val channelsToRetire = mutableListOf<PeerChannel>()
                val extraRoutesToRevoke = mutableListOf<Pair<String, String>>()
                val endedRows = mutableListOf<PhoneMembership>()
                val removedAny = synchronized(this@PeerPush) {
                    if (user != uid()) return@synchronized false
                    val enc = Base64.getEncoder()
                    val pairChanges = pairs.edit()
                    val prefChanges = prefs.edit()
                    var foundAny = false

                    for (key in identities) {
                        val ownerB64 = enc.encodeToString(key.publicKey)
                        val ownerPrefix = "$ownerB64."
                        val ownerId = key.publicKey.web64()
                        // Match both valid paired entries and any pre-existing malformed/low-order peer entries (F018, F205).
                        val matchingPairEntries = pairs.all.mapNotNull { (entryKey, paired) ->
                            if (paired != true || !entryKey.startsWith(ownerPrefix)) return@mapNotNull null
                            val rawPeer = runCatching { Base64.getDecoder().decode(entryKey.removePrefix(ownerPrefix)) }.getOrNull()
                                ?: return@mapNotNull null
                            if (rawPeer.web64() == id) entryKey to rawPeer else null
                        }
                        val keyRows = rows(key)
                        val hasRows = keyRows.any { it.peer == id }
                        val keyDepartures = pendingDepartures(key)
                        val hasDepartures = keyDepartures.any { it.row.peer == id }
                        val deferredOld = readDeferredOldRoutesForTarget(key, id)
                        val listPrefix = "list.$ownerId."
                        val matchingLists = prefs.all.keys.filter { field ->
                            field.startsWith(listPrefix) && (prefs.getStringSet(field, null)?.contains(id) == true)
                        }
                        if (matchingPairEntries.isEmpty() && !hasRows && !hasDepartures && deferredOld.isEmpty() && matchingLists.isEmpty()) {
                            continue
                        }
                        foundAny = true
                        for ((entryKey, rawPeer) in matchingPairEntries) {
                            pairChanges.remove(entryKey)
                            runCatching { PeerChannel(key, rawPeer) }.getOrNull()?.let { channelsToRetire += it }
                        }
                        if (matchingPairEntries.isEmpty() && decodedPeer != null) {
                            runCatching { PeerChannel(key, decodedPeer) }.getOrNull()?.let { channelsToRetire += it }
                        }
                        for ((slot, oldPeer) in deferredOld) {
                            prefChanges.remove(slot)
                            runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let {
                                extraRoutesToRevoke += it.incoming to it.owner
                            }
                        }
                        // Also remove any rotation alias pointing to `id`.
                        val aliasPrefix = legacyAliasPrefix(key)
                        for ((slot, value) in prefs.all) {
                            if (slot.startsWith(aliasPrefix) && value is String && value.substringBefore(' ') == id) {
                                prefChanges.remove(slot)
                                val aliasPeer = runCatching {
                                    Base64.getUrlDecoder().decode(slot.removePrefix(aliasPrefix))
                                }.getOrNull()
                                if (aliasPeer != null) {
                                    runCatching { PeerChannel(key, aliasPeer) }.getOrNull()?.let {
                                        extraRoutesToRevoke += it.incoming to it.owner
                                    }
                                    local(user)?.let { cur ->
                                        runCatching { PeerChannel(cur, aliasPeer) }.getOrNull()?.let {
                                            extraRoutesToRevoke += it.incoming to it.owner
                                        }
                                    }
                                }
                            }
                        }
                        for (field in matchingLists) {
                            val members = prefs.getStringSet(field, null) ?: continue
                            val remaining = members - id
                            if (remaining.isEmpty()) prefChanges.remove(field) else prefChanges.putStringSet(field, remaining.toSet())
                        }
                        for (row in keyRows.filter { it.peer == id }) {
                            prefChanges.remove(profileSlot(key, row))
                            prefChanges.remove(pendingLinkJoinSlot(key, row))
                            deleteRosterFiles(key, row)
                        }
                        cleanupPeerMetadataLocked(ownerId, id, prefChanges)
                        if (hasDepartures) {
                            saveDepartures(key, keyDepartures.filterNot { it.row.peer == id })
                        }
                        if (hasRows) {
                            endedRows += keyRows.filter { it.peer == id }
                            store(key, keyRows.filterNot { it.peer == id })
                        }
                    }
                    for (row in endedRows) rooms.ended(user, row)
                    if (foundAny) {
                        check(pairChanges.commit())
                        check(prefChanges.commit())
                        membershipsCache = null
                    }
                    foundAny
                }
                if (!removedAny) return@withLock
                media.retirePeer(user, id)
                val token = CloudPushBridge.latestFcmToken
                val retiredRoutes = LinkedHashSet<Pair<String, String>>()
                for (channel in channelsToRetire.distinctBy { it.incoming }) {
                    media.retireChannel(channel)
                    if (clearPendingPeerMediaForRoute(user, channel.incoming)) {
                        notifyNotificationsChanged(user, alertNewArrival = false)
                    }
                    if (token != null) {
                        prefs.edit().remove("registered." + (token + channel.incoming).fingerprint()).apply()
                    }
                    retiredRoutes += channel.incoming to channel.owner
                }
                for (pair in extraRoutesToRevoke) {
                    if (token != null) {
                        prefs.edit().remove("registered." + (token + pair.first).fingerprint()).apply()
                    }
                    retiredRoutes += pair
                }
                for ((route, ownerCred) in retiredRoutes) {
                    revokeRoute(user, route, ownerCred)
                }
                if (endedRows.isNotEmpty()) rooms.catchUp(user)
            }
        }
        Unit
    }

    /**
     * Revokes a server registration after its local state is already gone. A failure is persisted
     * with its owner credential and retried by [refresh] until the server TTL lapses (#85 C0133, F097).
     * Returns `true` if the server confirmed revocation online (HTTP 204 or 404).
     */
    private suspend fun revokeRoute(user: String, route: String, owner: String, allowAnyUid: Boolean = false): Boolean {
        return try {
            postRevoke(user, route, owner, allowAnyUid = allowAnyUid)
            prefs.edit().remove(PENDING_REVOKE + route).apply()
            true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            deferRevoke(user, route, owner)
            throw cancel
        } catch (_: Exception) {
            deferRevoke(user, route, owner)
            FirebaseRuntime.safeLogWarn("PeerPush", "Route revocation deferred")
            false
        }
    }

    private fun deferRevoke(user: String, route: String, owner: String) {
        val first = prefs.getString(PENDING_REVOKE + route, null)?.split(' ')
            ?.takeIf { it.size == 3 && it[0] == user && it[1] == owner }?.get(2)?.toLongOrNull()
        // commit(): a background push can be killed right after deferring, and the retry must survive.
        check(prefs.edit().putString(PENDING_REVOKE + route, "$user $owner ${first ?: clockMs()}").commit())
    }

    internal suspend fun retryPendingRevocations() {
        val activeUser = uid()
        val live = if (activeUser != null) {
            activeIdentities(activeUser).flatMap { key ->
                deliveryPeers(key).mapNotNull { runCatching { PeerChannel(key, it).incoming }.getOrNull() }
            }.toSet() + rooms.liveRoutes(activeUser)
        } else {
            emptySet()
        }
        for ((slot, value) in prefs.all) {
            if (!slot.startsWith(PENDING_REVOKE) || value !is String) continue
            val route = slot.removePrefix(PENDING_REVOKE)
            val parts = value.split(' ')
            if (parts.size != 3 || route in live) {
                // A route that is wanted again (re-paired) must never be revoked by a stale retry.
                prefs.edit().remove(slot).apply()
                continue
            }
            val ownerUser = parts[0]
            val ownerCred = parts[1]
            // Retry AppCheck-authenticated revocations across accounts so a prior account's offline
            // sign-out revocation still completes after switching accounts (F097).
            try {
                postRevoke(activeUser ?: ownerUser, route, ownerCred, allowAnyUid = true)
                prefs.edit().remove(slot).apply()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                FirebaseRuntime.safeLogWarn("PeerPush", "Route revocation still deferred")
            }
        }
    }

    private suspend fun buildRequest(
        user: String,
        function: String,
        text: String,
        preferAppCheck: Boolean,
        allowAnyUid: Boolean = false,
    ): Pair<Request, Boolean> {
        if (!allowAnyUid) {
            require(user == uid())
        }
        val builder = Request.Builder()
            .url("https://us-central1-flashpaper-app.cloudfunctions.net/$function")
            .post(text.toRequestBody("application/json".toMediaType()))
        val appCheckToken = if (preferAppCheck) {
            runCatching {
                CloudPushBridge.withTokenRetrievalTimeout {
                    FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
                }
            }.getOrNull()?.takeIf { it.isNotBlank() && it.count { c -> c == '.' } == 2 }
        } else null
        if (appCheckToken != null) {
            builder.header("X-Firebase-AppCheck", appCheckToken)
            return builder.build() to true
        }
        val account = requireNotNull(FirebaseAuth.getInstance().currentUser)
        if (!allowAnyUid) {
            require(user == account.uid)
        }
        val auth = requireNotNull(
            CloudPushBridge.withTokenRetrievalTimeout { account.getIdToken(false).await().token },
        )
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

    private val pacing = Mutex()
    private val recentRequests = ArrayDeque<Long>()

    /**
     * Spaces every peerPush request (registration, revocation, stream tickets, taps, group and media
     * fan-out) so this device stays under the server's per-caller budget instead of bursting into 429s.
     * Requests beyond [requestBudget] in a rolling [requestWindowMs] wait, in order, for the oldest to age out.
     */
    private suspend fun paceRequest() = pacing.withLock {
        while (true) {
            val now = System.nanoTime() / 1_000_000
            while (recentRequests.isNotEmpty() && now - recentRequests.first() >= requestWindowMs) recentRequests.removeFirst()
            if (recentRequests.size < requestBudget) {
                recentRequests.addLast(now)
                return@withLock
            }
            kotlinx.coroutines.delay(recentRequests.first() + requestWindowMs - now)
        }
    }

    private suspend fun postForResponse(
        user: String,
        fields: Map<String, String>,
        allowAnyUid: Boolean = false,
    ): Pair<Int, String> {
        paceRequest()
        postForResponseOverride?.let { return it(user, fields) }
        return postAuthenticated(user, "peerPush", Json.encodeToString(fields), allowAnyUid)
    }

    /** The card and room credentials authorize a request, so a room can still be left after switching accounts. */
    private suspend fun postRoom(user: String, body: JsonObject): Pair<Int, String> =
        postAuthenticated(user, "peerRoom", body.toString(), allowAnyUid = true)

    private suspend fun postAuthenticated(user: String, function: String, text: String, allowAnyUid: Boolean): Pair<Int, String> {
        val (request, usedAppCheck) = buildRequest(user, function, text, preferAppCheck = true, allowAnyUid = allowAnyUid)
        val result = executeRequest(request)
        if (usedAppCheck && result.first == 401) {
            // Fall back directly to Firebase Auth against our own Firebase functions
            // if Play Integrity attestation is unavailable on this device.
            val (fallbackRequest, _) = buildRequest(user, function, text, preferAppCheck = false, allowAnyUid = allowAnyUid)
            return executeRequest(fallbackRequest)
        }
        return result
    }

    private suspend fun postRevoke(user: String, route: String, owner: String, allowAnyUid: Boolean = false) {
        val statusCode = postForResponse(
            user = user,
            fields = mapOf("action" to "revoke", "route" to route, "owner" to owner),
            allowAnyUid = allowAnyUid,
        ).first
        if (statusCode == 204 || statusCode == 404) return
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        if (statusCode == 429) throw PeerPushRateLimited()
        throw PeerPushRejectedException(statusCode)
    }

    private suspend fun post(user: String, fields: Map<String, String>) {
        var statusCode = postForResponse(user, fields).first
        if (statusCode == 429 && fields["action"] in PACED_SENDS) {
            // A tap, group change or media hint the server paced is sent again once its minute window
            // has rolled over instead of being dropped. The box carries a replay ID, so a late
            // duplicate is ignored by the receiver.
            kotlinx.coroutines.delay(rateLimitPauseMs)
            statusCode = postForResponse(user, fields).first
        }
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        if (statusCode == 429) throw PeerPushRateLimited()
        if (statusCode != 204) throw PeerPushRejectedException(statusCode)
    }

    /** Sends a background-only control packet (`FPK1`/`FPK2` key rotation). */
    private suspend fun postSilent(user: String, route: String, box: String) {
        val (statusCode, _) = postForResponse(
            user,
            mapOf("action" to "silent", "route" to route, "box" to box),
        )
        if (statusCode == 204) return
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        if (statusCode == 429) throw PeerPushRateLimited()
        throw PeerPushRejectedException(statusCode)
    }

    fun mediaForeground(active: Boolean) = media.foreground(active)

    private fun identityIsCurrent(
        user: String,
        token: String,
        expectedCurrent: AgreementKeyPair,
        verifyBridgeToken: Boolean = true,
    ): Boolean =
        !isIdentityRetiring(user) &&
            user == uid() &&
            (!verifyBridgeToken || token == CloudPushBridge.latestFcmToken) &&
            local(user)?.publicKey?.contentEquals(expectedCurrent.publicKey) == true

    /**
     * Registers [route] while [registration] lock is held, checking identity + [isValid] both
     * BEFORE and AFTER the HTTP POST and revoking immediately if invalidated in flight (F179).
     */
    private suspend fun registerRouteLocked(
        user: String,
        token: String,
        expectedCurrent: AgreementKeyPair,
        route: String,
        owner: String,
        verifyBridgeToken: Boolean = true,
        isValid: () -> Boolean,
    ): Boolean {
        if (!identityIsCurrent(user, token, expectedCurrent, verifyBridgeToken) || !isValid()) return false
        val stamp = "registered." + (token + route).fingerprint()
        val now = clockMs()
        if (!WallClock.isDue(prefs.getLong(stamp, 0), now, ROUTE_REGISTRATION_INTERVAL_MS)) return true
        post(user, mapOf("action" to "register", "token" to token, "route" to route, "owner" to owner))
        prefs.edit().remove(PENDING_REVOKE + route).apply()
        if (!identityIsCurrent(user, token, expectedCurrent, verifyBridgeToken) || !isValid()) {
            prefs.edit().remove(stamp).apply()
            revokeRoute(user, route, owner, allowAnyUid = true)
            return false
        }
        prefs.edit().putLong(stamp, now).apply()
        FirebaseRuntime.safeLogInfo("PeerPush", "Peer push route registered")
        return true
    }

    private fun savePendingHandoff(key: AgreementKeyPair, oldPeer: ByteArray, newPeer: ByteArray, id: UUID) {
        val slot = "rotate.ack." + key.publicKey.web64() + "." + oldPeer.web64()
        // The first-attempt time bounds retries to the replay window (#85 C0137).
        check(prefs.edit().putString(slot, newPeer.web64() + " " + id.toString() + " " + clockMs()).commit())
    }

    /** The key that [oldPeer] moved to, as long as it may still use the old one. */
    internal fun successor(user: String, oldPeer: ByteArray): ByteArray? = activeIdentities(user).firstNotNullOfOrNull { key ->
        val slots = listOf("rotate.ack." + key.publicKey.web64() + ".", deferredOldRoutePrefix(key))
        slots.firstNotNullOfOrNull { prefs.getString(it + oldPeer.web64(), null) }
            ?.let { runCatching { Base64.getUrlDecoder().decode(it.substringBefore(' ')) }.getOrNull() }
            ?.takeIf { newPeer -> deliveryPeers(key).any { it.contentEquals(newPeer) } }
    }

    internal suspend fun completePendingHandoffs(user: String, token: String) = registration.withLock {
        completePendingHandoffsLocked(user, token)
    }

    private suspend fun completePendingHandoffsLocked(user: String, token: String) {
        val current = local(user) ?: return
        val verifyBridgeToken = CloudPushBridge.latestFcmToken == token
        if (!identityIsCurrent(user, token, current, verifyBridgeToken)) return
        for (key in activeIdentities(user)) {
            val prefix = "rotate.ack." + key.publicKey.web64() + "."
            for ((slot, value) in prefs.all) {
                if (!slot.startsWith(prefix) || value !is String) continue
                if (!identityIsCurrent(user, token, current, verifyBridgeToken)) return
                try {
                    val oldPeer = Base64.getUrlDecoder().decode(slot.removePrefix(prefix))
                    val parts = value.split(" ")
                    require(parts.size == 2 || parts.size == 3)
                    val newPeer = Base64.getUrlDecoder().decode(parts[0])
                    val id = UUID.fromString(parts[1])
                    val oldChannel = PeerChannel(key, oldPeer)
                    val firstAttempt = parts.getOrNull(2)?.toLongOrNull() ?: clockMs().also {
                        check(prefs.edit().putString(slot, "$value $it").commit())
                    }
                    if (WallClock.elapsed(firstAttempt, clockMs()) > ACK_RETRY_WINDOW_MS) {
                        // An unreachable new route must not be registered and posted to forever.
                        prefs.edit().remove(slot).remove(deferredOldRoutePrefix(key) + oldPeer.web64()).apply()
                        revokeRoute(user, oldChannel.incoming, oldChannel.owner, allowAnyUid = true)
                        continue
                    }
                    val stillWanted: () -> Boolean = {
                        identityIsCurrent(user, token, current, verifyBridgeToken) &&
                            deliveryPeers(key).any { it.contentEquals(newPeer) }
                    }
                    if (!stillWanted()) {
                        prefs.edit().remove(slot).remove(deferredOldRoutePrefix(key) + oldPeer.web64()).apply()
                        revokeRoute(user, oldChannel.incoming, oldChannel.owner, allowAnyUid = true)
                        continue
                    }
                    val nextChannel = PeerChannel(key, newPeer)
                    val registered = registerRouteLocked(
                        user = user,
                        token = token,
                        expectedCurrent = current,
                        route = nextChannel.incoming,
                        owner = nextChannel.owner,
                        isValid = stillWanted,
                        verifyBridgeToken = verifyBridgeToken,
                    )
                    // Post-POST re-verification before sending FPK2 (F179).
                    if (!registered || !stillWanted()) {
                        if (deliveryPeers(key).none { it.contentEquals(newPeer) }) {
                            prefs.edit().remove(slot).remove(deferredOldRoutePrefix(key) + oldPeer.web64()).apply()
                            revokeRoute(user, oldChannel.incoming, oldChannel.owner, allowAnyUid = true)
                        }
                        continue
                    }
                    val box = nextChannel.sealBytes(PeerKeyRotate.encodeAck(oldPeer, id))
                    postSilent(user, nextChannel.destination, box)
                    // Defer revoking oldChannel until authenticated inbound traffic arrives on nextChannel
                    // (or ACK_RETRY_WINDOW_MS expires) so a dropped silent FPK2 push can still recover when
                    // the rotating peer retries FPK1 on oldChannel (F020, F021).
                    synchronized(this@PeerPush) {
                        val editor = prefs.edit().remove(slot)
                        saveDeferredOldRouteLocked(key, oldPeer, newPeer, firstAttempt, editor)
                        check(editor.commit())
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (limited: PeerPushRateLimited) {
                    throw limited
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Peer key rotation acknowledgement deferred")
                }
            }
            // Expire deferred old routes whose peer is gone or whose recovery window elapsed (F020).
            val oldPrefix = deferredOldRoutePrefix(key)
            for ((slot, value) in prefs.all) {
                if (!slot.startsWith(oldPrefix) || value !is String) continue
                val oldPeer = runCatching { Base64.getUrlDecoder().decode(slot.removePrefix(oldPrefix)) }.getOrNull()
                if (oldPeer == null) {
                    prefs.edit().remove(slot).apply()
                    continue
                }
                val parts = value.split(' ')
                val targetPeerId = parts.getOrNull(0).orEmpty()
                val firstAttempt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                val expired = firstAttempt <= 0L || WallClock.elapsed(firstAttempt, clockMs()) > ACK_RETRY_WINDOW_MS
                val peerGone = deliveryPeers(key).none { it.web64() == targetPeerId }
                if (expired || peerGone) {
                    val oldChannel = runCatching { PeerChannel(key, oldPeer) }.getOrNull()
                    prefs.edit().remove(slot).apply()
                    if (oldChannel != null) {
                        prefs.edit().remove("registered." + (token + oldChannel.incoming).fingerprint()).apply()
                        revokeRoute(user, oldChannel.incoming, oldChannel.owner, allowAnyUid = true)
                    }
                }
            }
        }
    }

    override suspend fun refresh() = withContext(Dispatchers.IO) {
        pruneRouteMetadata(clockMs())
        clampMembershipClock()
        invalidateMemberships()
        groupChanges.update { it + 1 }
        media.refresh()
        runCatching { applyPendingCameraTileRenames() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        runCatching { drainPendingFollowUps(allowRefresh = false) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        var rateLimited = false
        registration.withLock {
            runCatching { retryPendingRevocations() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            runCatching { retryDepartures() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val user = uid() ?: return@withLock
            if (isIdentityRetiring(user)) return@withLock
            val token = resolveFcmToken() ?: return@withLock
            val current = local(user) ?: return@withLock
            val legacy = legacyLocal(user)

            suspend fun registerChannel(key: AgreementKeyPair, peer: ByteArray, channel: PeerChannel): Boolean =
                registerRouteLocked(user, token, current, channel.incoming, channel.owner) {
                    deliveryPeers(key).any { it.contentEquals(peer) }
                }

            // 1. Register routes for all peers under the active key.
            for (peer in deliveryPeers(current)) {
                if (!identityIsCurrent(user, token, current)) break
                try {
                    registerChannel(current, peer, PeerChannel(current, peer))
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: PeerPushRateLimited) {
                    rateLimited = true
                    return@withLock
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Peer push registration deferred")
                }
            }

            if (legacy != null) {
                for (peer in deliveryPeers(legacy)) {
                    if (!identityIsCurrent(user, token, current)) break
                    try {
                        val oldChannel = PeerChannel(legacy, peer)
                        val nextChannel = PeerChannel(current, peer)
                        registerChannel(legacy, peer, oldChannel)
                        // Pre-register incoming v2 route so the peer's FPK2 ack lands immediately.
                        registerChannel(legacy, peer, nextChannel)
                        val sentKey = "rotate.sent." + peer.web64()
                        val now = clockMs()
                        if (identityIsCurrent(user, token, current) && deliveryPeers(legacy).any { it.contentEquals(peer) } &&
                            WallClock.isDue(prefs.getLong(sentKey, 0L), now, KEY_ROTATION_RESEND_INTERVAL_MS)
                        ) {
                            val packet = PeerKeyRotate.create(legacy, current, peer)
                            val box = oldChannel.sealBytes(packet)
                            postSilent(user, oldChannel.destination, box)
                            prefs.edit().putLong(sentKey, now).apply()
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: PeerPushRateLimited) {
                        rateLimited = true
                        return@withLock
                    } catch (_: Exception) {
                        FirebaseRuntime.safeLogWarn("PeerPush", "Peer key rotation probe deferred")
                    }
                }
                // Pre-register (current, oldPeer) for simultaneous dual-side rotation aliases so the
                // counterpart's FPK2 / FPK1 retry lands on our device without 404 (F021).
                for ((oldPeer, newPeer) in activeLegacyAliases(legacy)) {
                    if (!identityIsCurrent(user, token, current)) break
                    try {
                        val aliasChannel = PeerChannel(current, oldPeer)
                        registerRouteLocked(user, token, current, aliasChannel.incoming, aliasChannel.owner) {
                            deliveryPeers(legacy).any { it.contentEquals(newPeer) }
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: PeerPushRateLimited) {
                        rateLimited = true
                        return@withLock
                    } catch (_: Exception) {
                        FirebaseRuntime.safeLogWarn("PeerPush", "Peer alias registration deferred")
                    }
                }
            }
            if (identityIsCurrent(user, token, current)) {
                try {
                    completePendingHandoffsLocked(user, token)
                } catch (_: PeerPushRateLimited) {
                    rateLimited = true
                    return@withLock
                }
            }

            rateLimited = !registerLinksLocked(user, token, current) { !rooms.hasUnreadRoom(user, it) }
        }
        if (rateLimited) {
            // Unregistered routes keep no stamp, so the paused pass resumes exactly where it stopped.
            FirebaseRuntime.safeLogWarn("PeerPush", "Peer push registration paused by rate limit")
            scheduleRateLimitedRefresh()
        }
        // Registration may have revoked routes whose membership changed; never start a media
        // session from a roster snapshot taken before that revalidation. A load that media.refresh()
        // started earlier may still be publishing a snapshot read before the revalidation, so the
        // cache is dropped under the same lock loadMemberships holds.
        invalidateMemberships()

        coroutineScope {
            launch { refreshRooms() }
            media.syncInBackground(peerId = null)
        }
        Unit
    }

    /** Registers the push routes of outstanding links. False when the server paced this device. */
    private suspend fun registerLinksLocked(
        user: String,
        token: String,
        current: AgreementKeyPair,
        isWanted: (group: String) -> Boolean,
    ): Boolean {
        for (key in activeIdentities(user)) {
            val prefix = linkPrefix(key.publicKey)
            val links = prefs.all.mapNotNull { (slot, value) ->
                if (!slot.startsWith(prefix) || value !is String) return@mapNotNull null
                val link = runCatching {
                    PhoneGroupLink.parse(value.substringBefore(' '), System.currentTimeMillis(), ownerMinted = true)
                }.getOrNull() ?: return@mapNotNull null
                val credential = value.substringAfter(' ', "")
                if (credential.isEmpty()) null else Triple(slot, link, credential)
            }
            for ((slot, link, credential) in links) {
                if (!isWanted(link.offer.group)) continue
                try {
                    registerRouteLocked(user, token, current, link.route, credential) {
                        val stored = prefs.getString(slot, null) ?: return@registerRouteLocked false
                        runCatching {
                            PhoneGroupLink.parse(stored.substringBefore(' '), System.currentTimeMillis(), ownerMinted = true)
                        }.getOrNull()?.route == link.route
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: PeerPushRateLimited) {
                    return false
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Invite push registration deferred")
                }
            }
        }
        return true
    }

    private suspend fun refreshRooms() {
        val user = uid() ?: return
        if (isIdentityRetiring(user)) return
        val waiting = links(user).mapTo(HashSet()) { it.link.offer.group }.filterTo(HashSet()) { rooms.hasUnreadRoom(user, it) }
        try {
            joinPendingThroughRoom(user)
            rooms.refresh(user)
            // A link that somebody used while this phone was off was forgotten just now.
            waiting.removeAll { rooms.hasUnreadRoom(user, it) }
            if (waiting.isEmpty()) return
            registration.withLock {
                val token = resolveFcmToken() ?: return
                val current = local(user) ?: return
                registerLinksLocked(user, token, current) { it in waiting }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerPush", "Group room refresh deferred")
        }
    }

    private val rateLimitedRefresh = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Resumes a registration pass the server paced with HTTP 429, at most once per pause window. */
    private fun scheduleRateLimitedRefresh() {
        if (!rateLimitedRefresh.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                kotlinx.coroutines.delay(rateLimitPauseMs)
            } finally {
                rateLimitedRefresh.set(false)
            }
            refresh()
        }
    }

    override suspend fun sendTap(peer: ByteArray) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(pairedKeyForPeer(user, peer.web64()))
        require(peers(key).any { it.contentEquals(peer) })
        val channel = PeerChannel(key, peer)
        post(user, mapOf("action" to "notify", "route" to channel.destination, "box" to channel.seal(PeerNotice.tap())))
    }

    override val groupChanges = MutableStateFlow(0L)

    override suspend fun hasPairingIdentity(): Boolean = withContext(Dispatchers.IO) {
        uid()?.let(::local) != null
    }

    private fun rows(key: AgreementKeyPair): List<PhoneMembership> {
        val slot = "groups." + key.publicKey.web64()
        val text = prefs.getString(slot, null) ?: return emptyList()
        val stored = phoneMembershipJson.decodeFromString<List<PhoneMembership>>(text)
        // Normalize legacy uppercase UUIDs to canonical lowercase (F073) and persist first-seen
        // clock clamping/expiry latching (#83 C0088) under an optimistic text-equality CAS guard.
        val now = clockMs()
        val settled = mergeMembershipHistory(stored.map { it.settled(now) })
        val changed = settled.size != stored.size || settled.indices.any { idx ->
            settled[idx].group != stored[idx].group ||
                !settled[idx].sameClock(stored[idx]) ||
                settled[idx] != stored[idx]
        }
        if (changed) {
            synchronized(this) {
                if (prefs.getString(slot, null) == text) {
                    val editor = prefs.edit()
                    val ownerPub = key.publicKey.web64()
                    for (rawRow in stored) {
                        val canonicalGroup = membershipGroupId(rawRow.group)
                        if (canonicalGroup != rawRow.group) {
                            val canonicalRow = rawRow.copy(group = canonicalGroup)
                            moveRosterFiles(key, rawRow, key, canonicalRow)
                            val oldProfile = profileSlot(key, rawRow)
                            val newProfile = profileSlot(key, canonicalRow)
                            prefs.getString(oldProfile, null)?.let { profileValue ->
                                if (!prefs.contains(newProfile)) editor.putString(newProfile, profileValue)
                                editor.remove(oldProfile)
                            }
                            val oldGenSlot = "invite.generation.$ownerPub.${rawRow.group}"
                            val newGenSlot = "invite.generation.$ownerPub.$canonicalGroup"
                            if (prefs.contains(oldGenSlot)) {
                                val mergedGen = maxOf(prefs.getLong(oldGenSlot, 0L), prefs.getLong(newGenSlot, 0L))
                                editor.putLong(newGenSlot, mergedGen).remove(oldGenSlot)
                            }
                            val oldLinkSlot = PENDING_LINK_JOIN + "$ownerPub.${rawRow.group}.${rawRow.peer}.${rawRow.generation}"
                            val newLinkSlot = pendingLinkJoinSlot(key, canonicalRow)
                            prefs.getString(oldLinkSlot, null)?.let { linkVal ->
                                if (!prefs.contains(newLinkSlot)) editor.putString(newLinkSlot, linkVal)
                                editor.remove(oldLinkSlot)
                            }
                        }
                    }
                    editor.putString(slot, phoneMembershipJson.encodeToString(settled)).commit()
                    membershipsCache = null
                }
            }
        }
        return settled
    }

    private fun rosterFile(key: AgreementKeyPair, row: PhoneMembership): File {
        val id = key.publicKey.web64() + "." + row.cameraId + "." + row.generation
        return File(rosterDirectory, id.fingerprint())
    }

    /** The owner's group picture, kept beside the roster for as long as the membership. */
    private fun pictureFile(key: AgreementKeyPair, row: PhoneMembership): File =
        rosterFile(key, row).let { File(it.parentFile, it.name + ".jpg") }

    private fun deleteRosterFiles(key: AgreementKeyPair, row: PhoneMembership) {
        runCatching { rosterFile(key, row).delete() }
        runCatching { pictureFile(key, row).delete() }
    }

    private fun moveRosterFiles(
        fromKey: AgreementKeyPair,
        from: PhoneMembership,
        toKey: AgreementKeyPair,
        to: PhoneMembership,
    ) {
        val moves = listOf(
            rosterFile(fromKey, from) to rosterFile(toKey, to),
            pictureFile(fromKey, from) to pictureFile(toKey, to),
        )
        for ((old, new) in moves) {
            if (!old.isFile || old == new) continue
            runCatching {
                MediaStoragePaths.writeAtomically(new, old.readBytes())
                old.delete()
            }
        }
    }

    private val requestedPictures: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The picture the owner chose for a joined group. When there is none, for example after joining on an
     * older version or after Android cleared the cache, asks the owner for it once per launch.
     */
    internal suspend fun phonePicture(row: PhoneMembership): File? = withContext(Dispatchers.IO) {
        if (row.owned || row.state != State.MEMBER) return@withContext null
        val user = uid() ?: return@withContext null
        val key = localKeyForPeer(user, row.peer) ?: return@withContext null
        val file = pictureFile(key, row)
        if (file.isFile) return@withContext file
        if (requestedPictures.add(file.name)) requestPhoneRoster(row)
        null
    }

    internal fun storePicture(user: String, row: PhoneMembership, payload: ByteArray): Boolean {
        if (row.owned || row.state != State.MEMBER || user != uid()) return false
        val picture = PhoneGroupPicture.sanitize(payload) ?: return false
        val key = localKeyForPeer(user, row.peer) ?: return false
        return synchronized(this) {
            if (user != uid() || row !in rows(key)) return@synchronized false
            val file = pictureFile(key, row)
            if (runCatching { file.readBytes() }.getOrNull()?.contentEquals(picture) == true) return@synchronized true
            if (runCatching { MediaStoragePaths.writeAtomically(file, picture) }.isFailure) return@synchronized false
            groupChanges.update { it + 1 }
            true
        }
    }

    /** Null for the member grid, which every phone draws from its own roster. */
    internal suspend fun pictureSnapshot(user: String, row: PhoneMembership): ByteArray? = withContext(Dispatchers.IO) {
        if (user != uid() || !row.owned || row.state != State.MEMBER) return@withContext null
        val group = ownedGroup(membershipGroupId(row.group))?.takeIf { it.isOwned && it.ownerUid == user }
            ?: return@withContext null
        if (group.iconSpec.mark is GroupIconMark.Members) return@withContext null
        val icon = group.iconUrl?.let { runCatching { File(java.net.URI(it)) }.getOrNull() }?.takeIf(File::isFile)
            ?: return@withContext null
        runCatching { PhoneGroupPicture.encode(icon.readBytes()) }.getOrNull()
    }

    /** Owned groups loaded or were edited, so joined phones may need a new roster or picture. */
    internal fun ownedGroupsChanged() = media.refreshAfterCurrent()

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

    internal fun storeRoster(user: String, row: PhoneMembership, sent: Long, payload: ByteArray): Boolean {
        if (row.owned || row.state != State.MEMBER || user != uid()) return false
        if (runCatching { decodePhoneRoster(payload) }.isFailure) return false
        val key = localKeyForPeer(user, row.peer) ?: return false
        return synchronized(this) {
            if (user != uid() || row !in rows(key)) return@synchronized false
            val file = rosterFile(key, row)
            val old = runCatching { file.readBytes() }.getOrNull()
            val data = ByteBuffer.allocate(8 + payload.size).putLong(sent).put(payload).array()
            if (runCatching { MediaStoragePaths.writeAtomically(file, data) }.isFailure) return@synchronized false
            if (old == null || old.size < 8 || !old.copyOfRange(8, old.size).contentEquals(payload)) {
                groupChanges.update { it + 1 }
            }
            true
        }
    }

    private fun profileSlot(key: AgreementKeyPair, row: PhoneMembership): String =
        "profile." + (key.publicKey.web64() + "." + row.cameraId + "." + row.owned + "." + row.generation).fingerprint()

    internal fun storePeerProfile(user: String, row: PhoneMembership, profile: PeerProfile) {
        if (user != uid() || row.state != State.MEMBER) return
        val key = localKeyForPeer(user, row.peer) ?: return
        synchronized(this) {
            if (row !in rows(key)) return
            val slot = profileSlot(key, row)
            val old = prefs.getString(slot, null)?.let {
                runCatching { Json.decodeFromString<StoredPeerProfile>(it) }.getOrNull()
            }
            // Requested profiles arrive in authenticated order; the sender's clock may roll back (C0343).
            val stored = StoredPeerProfile(
                name = profile.name ?: old?.name,
                jpeg = profile.jpeg?.let { Base64.getEncoder().encodeToString(it) } ?: old?.jpeg,
                sent = profile.sent,
            )
            if (stored != old) {
                prefs.edit().putString(slot, Json.encodeToString(stored)).apply()
                groupChanges.update { it + 1 }
            }
        }
    }

    private fun peerProfile(key: AgreementKeyPair, row: PhoneMembership): StoredPeerProfile? =
        prefs.getString(profileSlot(key, row), null)?.let {
            runCatching { Json.decodeFromString<StoredPeerProfile>(it) }.getOrNull()
        }

    internal suspend fun rosterSnapshot(user: String, row: PhoneMembership): ByteArray? {
        if (user != uid() || !row.owned || row.state != State.MEMBER) return null
        val rowGroup = membershipGroupId(row.group)
        val identities = activeIdentities(user)
        if (identities.none { key -> rows(key).any { it == row.copy(group = rowGroup) } }) {
            return null
        }
        val group = ownedGroup(rowGroup)?.takeIf { it.isOwned && it.ownerUid == user } ?: return null
        val native = group.members.filter { it.isAccepted }.toMutableList()
        val ownerProfile = (authState.value as? AuthState.SignedIn)?.user?.takeIf { it.uid == user }
        val ownerJpegDataUrl = ownerProfile?.profileJPEG(context)?.let {
            "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(it)
        }
        val existingOwnerIndex = native.indexOfFirst { it.isOwner }
        if (existingOwnerIndex < 0) {
            native += GroupMember(
                "owner",
                ownerProfile?.displayName.senderDisplayName() ?: "Group owner",
                ownerJpegDataUrl,
                isOwner = true,
            )
        } else if (ownerJpegDataUrl != null &&
            native[existingOwnerIndex].avatarUrl?.startsWith("data:image/jpeg;base64,") != true
        ) {
            native[existingOwnerIndex] = native[existingOwnerIndex].copy(avatarUrl = ownerJpegDataUrl)
        }
        val people = native.sortedByDescending { it.isOwner }.toMutableList()
        // Merge owned MEMBER rows across every active identity (current + legacy) so legacy peers are never omitted (F018).
        val mergedMembers = mergeMembershipHistory(identities.flatMap { rows(it) }).filter {
            it.owned && membershipGroupId(it.group) == rowGroup && it.peer != row.peer && it.state == State.MEMBER
        }
        for (member in mergedMembers) {
            val profile = identities.firstNotNullOfOrNull { idKey -> peerProfile(idKey, member) }
            people += GroupMember(
                uid = "phone." + member.peer,
                displayName = profile?.name ?: "Member",
                avatarUrl = profile?.jpeg?.let { "data:image/jpeg;base64,$it" },
            )
        }
        return encodePhoneRoster(PhoneRoster(group.iconSpec.mark is GroupIconMark.Members, people))
    }

    private fun readOutboxLocked(): List<PendingPeerFollowUp> {
        val raw = prefs.getString(FOLLOW_UP_OUTBOX_KEY, null) ?: return emptyList()
        return runCatching { phoneMembershipJson.decodeFromString<List<PendingPeerFollowUp>>(raw) }
            .getOrDefault(emptyList())
    }

    private fun appendOutboxToEditorLocked(
        editor: SharedPreferences.Editor,
        additions: List<PendingPeerFollowUp>,
    ) {
        if (additions.isEmpty()) return
        val existing = readOutboxLocked()
        val existingIds = existing.mapTo(HashSet()) { it.id }
        val combined = (existing + additions.filter { it.id !in existingIds }).takeLast(MAX_FOLLOW_UP_OUTBOX)
        editor.putString(FOLLOW_UP_OUTBOX_KEY, phoneMembershipJson.encodeToString(combined))
    }

    private fun enqueueOutboxItems(additions: List<PendingPeerFollowUp>) {
        if (additions.isEmpty()) return
        synchronized(this) {
            val editor = prefs.edit()
            appendOutboxToEditorLocked(editor, additions)
            check(editor.commit())
        }
    }

    /** One write, so the replaced item cannot run again after its replacements were sent. */
    private fun replaceOutboxItem(id: String, replacements: List<PendingPeerFollowUp>) {
        synchronized(this) {
            val remaining = readOutboxLocked().filterNot { it.id == id } + replacements
            val text = phoneMembershipJson.encodeToString(remaining.takeLast(MAX_FOLLOW_UP_OUTBOX))
            check(prefs.edit().putString(FOLLOW_UP_OUTBOX_KEY, text).commit())
        }
    }

    private fun removeOutboxItem(id: String) {
        synchronized(this) {
            val existing = readOutboxLocked()
            val remaining = existing.filterNot { it.id == id }
            if (remaining.size == existing.size) return
            val editor = prefs.edit()
            if (remaining.isEmpty()) editor.remove(FOLLOW_UP_OUTBOX_KEY)
            else editor.putString(FOLLOW_UP_OUTBOX_KEY, phoneMembershipJson.encodeToString(remaining))
            check(editor.commit())
        }
    }

    internal fun pendingOutboxCount(): Int = synchronized(this) { readOutboxLocked().size }

    private fun store(
        key: AgreementKeyPair,
        entries: List<PhoneMembership>,
        consumedInvite: String? = null,
        outboxFollowUps: List<PendingPeerFollowUp> = emptyList(),
    ) {
        val previous = rows(key)
        val canonicalEntries = mergeMembershipHistory(entries.map {
            val g = membershipGroupId(it.group)
            if (g == it.group) it else it.copy(group = g)
        })
        val removed = previous.filter { !it.owned && it.state == State.MEMBER && it !in canonicalEntries }
        val changes = prefs.edit().putString("groups." + key.publicKey.web64(), phoneMembershipJson.encodeToString(canonicalEntries))
        // Clean pending link joins for any row that transitioned out of JOINING or was removed (F084).
        val activeJoining = canonicalEntries.filter { it.viaLink && it.state == State.JOINING }
            .mapTo(HashSet()) { pendingLinkJoinSlot(key, it) }
        for (oldRow in previous) {
            if (oldRow.viaLink) {
                val linkSlot = pendingLinkJoinSlot(key, oldRow)
                if (linkSlot !in activeJoining && prefs.contains(linkSlot)) {
                    changes.remove(linkSlot)
                }
            }
        }
        // Commit the member, burn the matching invitation, and persist durable follow-ups in one atomic write (F119).
        if (consumedInvite != null) changes.remove(consumedInvite).remove("deferred." + consumedInvite)
        appendOutboxToEditorLocked(changes, outboxFollowUps)
        check(changes.commit())
        removed.forEach { deleteRosterFiles(key, it) }
        membershipsCache = null
        groupChanges.update { it + 1 }
        media.refresh()
    }

    /**
     * Reads every stored row so [rows] persists its first-seen clamp and expiry latch (#83 C0088).
     * Runs on refresh, after a launch or a clock change, so the bookkeeping lands even if nothing else reads.
     */
    internal fun clampMembershipClock() {
        val user = uid() ?: return
        for (key in activeIdentities(user)) rows(key)
    }

    private fun put(
        key: AgreementKeyPair,
        entry: PhoneMembership,
        consumedInvite: String? = null,
        outboxFollowUps: List<PendingPeerFollowUp> = emptyList(),
    ) {
        // Keep the just-closed row until its outbound removal has been submitted,
        // even if the original invitation is older than 24 hours. Cap closed tombstones per peer.
        val now = clockMs()
        val canonicalEntry = membershipGroupId(entry.group).let {
            if (it == entry.group) entry else entry.copy(group = it)
        }
        val stored = rows(key)
        // The same generation keeps the clock this phone already holds for it; a new generation
        // (or a first store) starts its own (#83 C0088).
        val stamped = stored.firstOrNull {
            it.group == canonicalEntry.group && it.owned == canonicalEntry.owned &&
                it.peer == canonicalEntry.peer && it.generation == canonicalEntry.generation
        }?.let { canonicalEntry.copy(firstSeen = it.firstSeen, lapsed = it.lapsed) } ?: canonicalEntry.settled(now)
        val others = stored.filterNot {
            it.state == State.CLOSED && it.expired(now) ||
                it.group == canonicalEntry.group && it.owned == canonicalEntry.owned && it.peer == canonicalEntry.peer
        }
        val combined = others + stamped
        val active = combined.filter { it.state != State.CLOSED }
        val closed = combined.filter { it.state == State.CLOSED }
            .groupBy { it.peer }
            .values
            .flatMap { list -> list.sortedByDescending { it.generation }.take(MAX_CLOSED_PER_PEER) }
        store(key, active + closed, consumedInvite, outboxFollowUps)
    }

    /**
     * Drops the cached roster under the lock [loadMemberships] holds, so a load already in flight
     * finishes publishing first and its snapshot (possibly read before the caller's change) is
     * discarded instead of outliving the invalidation.
     */
    @Synchronized
    private fun invalidateMemberships() {
        membershipsCache = null
    }

    // A read started between two joins must not publish an older snapshot after the second write.
    @Synchronized
    private fun loadMemberships(user: String): CachedMembershipsSnapshot? {
        if (user != uid()) return null
        membershipsCache?.takeIf { it.uid == user }?.let { return it }
        val identities = activeIdentities(user)
        if (identities.isEmpty()) return null
        val pairedIds = LinkedHashSet<String>()
        val allRows = mutableListOf<PhoneMembership>()
        for (key in identities) {
            peers(key).mapTo(pairedIds) { it.web64() }
            allRows += rows(key)
        }
        afterMembershipsRead?.invoke(allRows)
        return CachedMembershipsSnapshot(user, mergeMembershipHistory(allRows), pairedIds)
            .also { membershipsCache = it }
    }

    override suspend fun memberships(): List<PhoneMembership> {
        val user = uid() ?: return emptyList()
        var snapshot = membershipsCache?.takeIf { it.uid == user }
            ?: withContext(Dispatchers.IO) { loadMemberships(user) }
            ?: return emptyList()
        val now = clockMs()
        // A cached row that has since expired (or whose clock must be clamped) is reloaded through
        // rows(), which persists the latch before a backwards clock jump could revive it (#83 C0088).
        if (snapshot.rawEntries.any { !it.settled(now).sameClock(it) }) {
            val stale = snapshot
            synchronized(this) { if (membershipsCache === stale) membershipsCache = null }
            snapshot = withContext(Dispatchers.IO) { loadMemberships(user) } ?: return emptyList()
        }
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
        // Departures are retried under the registration lock, which reading a room may need.
        deliver(user, key, phone.web64(), row.group, signal.action.delivery, signal.encode(), mayReadRoom = false)
    }

    @Synchronized
    internal fun nextInvitationGeneration(key: AgreementKeyPair, group: String, now: Long): Long {
        val canonicalGroup = membershipGroupId(group)
        val slot = "invite.generation." + key.publicKey.web64() + "." + canonicalGroup
        // Only owned rows for this group advance our invitation generation; clamp before + 1 to avoid Long overflow (F204).
        val previous = maxOf(
            prefs.getLong(slot, 0L),
            rows(key).filter { it.owned && membershipGroupId(it.group) == canonicalGroup }
                .maxOfOrNull { it.generation } ?: 0L,
        ).coerceIn(0L, PhoneMembership.MAX_GENERATION - 1L)
        val clampedNow = now.coerceIn(1L, PhoneMembership.MAX_GENERATION)
        val next = maxOf(clampedNow, previous + 1L)
        check(prefs.edit().putLong(slot, next).commit())
        return next
    }

    private fun linkPrefix(owner: ByteArray) = "invite." + owner.web64() + "."

    override suspend fun createPhoneLink(group: FlashGroup): String = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        require(!isIdentityRetiring(user)) { "Account is signing out." }
        val key = requireNotNull(local(user))
        val link = registration.withLock {
            val token = requireNotNull(resolveFcmToken())
            require(identityIsCurrent(user, token, key))
            val current = requireNotNull(ownedGroup(group.id))
            require(current.isOwned && current.ownerUid == user)
            val groupId = membershipGroupId(current.id)
            val generation = nextInvitationGeneration(key, groupId, clockMs())
            val name = normalizeGroupTitle(current.name)
            val offer = GroupSignal(GroupSignal.Action.INVITE, groupId, generation, name, generation / 1000)
            val link = PhoneGroupLink(key.publicKey, offer)
            val credential = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.web64()
            // Cancellation-safe registration: if the caller cancels during or right after the POST,
            // immediately revoke (or durably defer revoking) the 30-day pushRoutes doc (F216).
            try {
                post(user, mapOf("action" to "register", "token" to token, "route" to link.route, "owner" to credential))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                withContext(NonCancellable) {
                    revokeRoute(user, link.route, credential, allowAnyUid = true)
                }
                throw cancelled
            }
            if (!coroutineContext.isActive ||
                !identityIsCurrent(user, token, key) ||
                ownedGroup(group.id)?.ownerUid != user
            ) {
                withContext(NonCancellable) {
                    revokeRoute(user, link.route, credential, allowAnyUid = true)
                }
                coroutineContext.ensureActive()
                throw IllegalStateException("Group or identity changed during link creation.")
            }
            withContext(NonCancellable) {
                val registeredAt = clockMs()
                saveLink(link, credential, registeredAt)
                prefs.edit().putLong("registered." + (token + link.route).fingerprint(), registeredAt).apply()
            }
            link
        }
        rooms.prepare(user, link)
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
                if (runCatching { PhoneGroupLink.parse(value.substringBefore(' '), now, ownerMinted = true) }.isFailure) {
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
        val generationSlot = "invite.generation." + link.owner.web64() + "." + link.offer.group
        changes.putLong(generationSlot, maxOf(prefs.getLong(generationSlot, 0L), link.offer.generation))
        check(changes.putString(prefix + link.route, link.url + " " + credential).commit())
    }

    private fun revokeLinksForGroup(user: String, owner: ByteArray, group: String) {
        val prefix = linkPrefix(owner)
        val now = clockMs()
        val toRevoke = mutableListOf<Pair<String, String>>()
        synchronized(this) {
            val changes = prefs.edit()
            var changed = false
            for ((slot, value) in prefs.all) {
                if (!slot.startsWith(prefix) || value !is String) continue
                val parsed = runCatching { PhoneGroupLink.parse(value.substringBefore(' '), now, ownerMinted = true) }.getOrNull()
                if (parsed != null && membershipGroupId(parsed.offer.group) != membershipGroupId(group)) continue
                val route = slot.removePrefix(prefix)
                val cred = value.substringAfter(' ', "")
                if (cred.isNotEmpty()) {
                    toRevoke.add(route to cred)
                    val existingFirst = prefs.getString(PENDING_REVOKE + route, null)?.split(' ')
                        ?.takeIf { it.size == 3 && it[0] == user && it[1] == cred }?.get(2)?.toLongOrNull()
                    changes.putString(PENDING_REVOKE + route, "$user $cred ${existingFirst ?: now}")
                }
                changes.remove(slot).remove("deferred." + slot)
                changed = true
            }
            if (changed) check(changes.commit())
        }
        for ((route, cred) in toRevoke) {
            scope.launch(Dispatchers.IO) {
                revokeRoute(user, route, cred, allowAnyUid = true)
            }
        }
    }

    private fun revokeRouteIfUnused(
        user: String,
        key: AgreementKeyPair,
        peerId: String,
        followUps: MutableList<PeerPushFollowUp>? = null,
        outboxCollector: MutableList<PendingPeerFollowUp>? = null,
    ) {
        if (peers(key).any { it.web64() == peerId }) return
        if (rows(key).any { it.peer == peerId && it.state != State.CLOSED }) return
        val peerBytes = runCatching { Base64.getUrlDecoder().decode(peerId) }.getOrNull()?.takeIf { it.size == 32 } ?: return
        val channel = runCatching { PeerChannel(key, peerBytes) }.getOrNull() ?: return
        synchronized(this) {
            val editor = prefs.edit()
            CloudPushBridge.latestFcmToken?.let {
                editor.remove("registered." + (it + channel.incoming).fingerprint())
            }
            // Clean orphaned peer metadata for retired unpaired viaLink peers (F170).
            cleanupPeerMetadataLocked(key.publicKey.web64(), peerId, editor)
            editor.apply()
        }
        media.retireRoute(channel.incoming)
        media.retirePeer(user, peerId)
        if (clearPendingPeerMediaForRoute(user, channel.incoming)) {
            notifyNotificationsChanged(user, alertNewArrival = false)
        }
        val item = PendingPeerFollowUp(
            user = user,
            kind = PendingPeerFollowUp.Kind.REVOKE_ROUTE,
            createdAtMs = clockMs(),
            route = channel.incoming,
            routeOwner = channel.owner,
        )
        if (outboxCollector != null) {
            outboxCollector += item
        } else {
            enqueueOutboxItems(listOf(item))
        }
        val followUp: PeerPushFollowUp = {
            executeOutboxItemAndRemoveIfDone(item)
        }
        if (followUps != null) followUps.add(followUp) else scope.launch(Dispatchers.IO) { followUp() }
    }

    /**
     * Revokes remote routes on sign-out or account switch while preserving this account's local
     * pairings and memberships. Persists every revocation to [PENDING_REVOKE] BEFORE posting so
     * offline sign-outs retry durably via AppCheck across launches and account switches (F097, F179).
     * Returns `true` iff every route was confirmed revoked online without remaining deferred.
     */
    suspend fun revokeAllForIdentityChange(targetUser: String? = null): Boolean = withContext(Dispatchers.IO) {
        val user = targetUser?.takeIf { it.isNotBlank() } ?: uid() ?: return@withContext true
        val wasAlreadyRetiring = user in retiringUsers
        beginIdentityRetirement(user)
        try {
            registration.withLock {
                val identities = allIdentitiesForUser(user, allowExpiredLegacy = true)
                if (identities.isEmpty()) return@withLock true
                media.stop()
                val routesToRevoke = LinkedHashSet<Pair<String, String>>()
                synchronized(this@PeerPush) {
                    val changes = prefs.edit()
                    for (key in identities) {
                        for (peer in deliveryPeers(key)) {
                            runCatching { PeerChannel(key, peer) }.getOrNull()?.let { ch ->
                                routesToRevoke.add(ch.incoming to ch.owner)
                            }
                        }
                        for ((oldPeer, _) in activeLegacyAliases(key)) {
                            runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let { ch ->
                                routesToRevoke.add(ch.incoming to ch.owner)
                            }
                            identities.firstOrNull()?.let { cur ->
                                runCatching { PeerChannel(cur, oldPeer) }.getOrNull()?.let { ch ->
                                    routesToRevoke.add(ch.incoming to ch.owner)
                                }
                            }
                        }
                        val oldPrefix = deferredOldRoutePrefix(key)
                        for ((slot, _) in prefs.all) {
                            if (slot.startsWith(oldPrefix)) {
                                val oldPeer = runCatching {
                                    Base64.getUrlDecoder().decode(slot.removePrefix(oldPrefix))
                                }.getOrNull()
                                if (oldPeer != null) {
                                    runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let { ch ->
                                        routesToRevoke.add(ch.incoming to ch.owner)
                                    }
                                }
                            }
                        }
                        val invitePrefix = linkPrefix(key.publicKey)
                        for ((slot, value) in prefs.all) {
                            if (slot.startsWith(invitePrefix) && value is String) {
                                val cred = value.substringAfter(' ', "")
                                if (cred.isNotEmpty()) routesToRevoke.add(slot.removePrefix(invitePrefix) to cred)
                            }
                        }
                    }
                    for (inbox in rooms.inboxes(user)) routesToRevoke.add(inbox.route to inbox.credential)
                    // Durably enqueue all revocations BEFORE posting so offline/failed sign-out retries via AppCheck (F097).
                    val now = clockMs()
                    for ((route, ownerCred) in routesToRevoke) {
                        val existingFirst = prefs.getString(PENDING_REVOKE + route, null)?.split(' ')
                            ?.takeIf { it.size == 3 && it[0] == user && it[1] == ownerCred }?.get(2)?.toLongOrNull()
                        changes.putString(PENDING_REVOKE + route, "$user $ownerCred ${existingFirst ?: now}")
                    }
                    // Pending `rotate.ack.` handoffs survive: the peer already migrated locally and its old
                    // route is revoked here, so only a later FPK2 from this device can finish its rotation.
                    for (slot in prefs.all.keys) {
                        if (slot.startsWith("registered.")) changes.remove(slot)
                    }
                    check(changes.commit())
                    membershipsCache = null
                }
                var allRevokedOnline = true
                for ((route, ownerCred) in routesToRevoke) {
                    if (!revokeRoute(user, route, ownerCred, allowAnyUid = true)) {
                        allRevokedOnline = false
                    }
                }
                allRevokedOnline
            }
        } finally {
            if (!wasAlreadyRetiring) endIdentityRetirement(user)
        }
    }

    internal suspend fun deleteLocalTransferDataForAccount(user: String) = withContext(Dispatchers.IO) {
        val routes = mutableSetOf<String>()
        for (key in activeIdentities(user)) {
            val peerBytes = buildList {
                addAll(deliveryPeers(key))
                rows(key).forEach { row ->
                    runCatching { Base64.getUrlDecoder().decode(row.peer) }.getOrNull()?.let(::add)
                }
            }
            for (peer in peerBytes) {
                runCatching { PeerChannel(key, peer) }.getOrNull()?.let { routes += it.incoming }
            }
        }
        val trackedFileIds = media.deleteAccountTransferData(user, routes)
        driveTransport?.let { transport ->
            for (fileId in trackedFileIds) {
                runCatching { transport.delete(user, fileId) }
            }
        }
        ephemeralPeerTaps.keys.removeIf { it.startsWith("$user:") }
        synchronized(pendingMediaLock) {
            if (prefs.contains("pending.media.$user")) {
                check(prefs.edit().remove("pending.media.$user").commit()) {
                    "Unable to delete account peer alerts."
                }
            }
        }
        notifyNotificationsChanged(user, alertNewArrival = false)
    }

    /**
     * Revokes all registered peer push and link routes for retired identities after key reset or
     * during account deletion. Cleanup is scoped to the retired identities: other accounts'
     * identities on this device keep their labels, lists, profiles, queued media and replay history
     * (#85 C0122, F011, F148, F179).
     */
    suspend fun revokeAllForKeyReset(
        targetUser: String? = null,
        retiredIdentities: List<AgreementKeyPair>? = null,
    ) = withContext(Dispatchers.IO) {
        val user = targetUser?.takeIf { it.isNotBlank() } ?: uid() ?: return@withContext
        registration.withLock {
            departureMutex.withLock {
                val identities = if (retiredIdentities != null) {
                    val currentActivePub = local(user)?.publicKey
                    retiredIdentities.filter { idKey ->
                        currentActivePub == null || !idKey.publicKey.contentEquals(currentActivePub)
                    }
                } else {
                    val current = local(user) ?: return@withLock
                    val legacy = legacyLocal(user, allowExpired = true)
                    if (legacy != null) listOf(current, legacy) else listOf(current)
                }
                if (identities.isEmpty()) return@withLock
                val routesToRevoke = LinkedHashSet<Pair<String, String>>()
                val retiredRoutes = mutableSetOf<String>()
                val token = CloudPushBridge.latestFcmToken
                val retiredOwnerIds = identities.mapTo(HashSet()) { it.publicKey.web64() }
                rooms.reset(user, retiredOwnerIds)
                synchronized(this@PeerPush) {
                    val changes = prefs.edit()
                    val pairChanges = pairs.edit()
                    val ownedPrefixes = mutableListOf<String>()
                    val ownedSlots = mutableSetOf<String>()
                    for (key in identities) {
                        val owner = key.publicKey.web64()
                        for (peer in deliveryPeers(key)) {
                            runCatching { PeerChannel(key, peer) }.getOrNull()?.let { ch ->
                                routesToRevoke.add(ch.incoming to ch.owner)
                            }
                        }
                        for ((oldPeer, _) in activeLegacyAliases(key)) {
                            runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let { ch ->
                                routesToRevoke.add(ch.incoming to ch.owner)
                                retiredRoutes += ch.incoming
                                ownedSlots += "received." + ch.incoming.fingerprint()
                                if (token != null) ownedSlots += "registered." + (token + ch.incoming).fingerprint()
                            }
                        }
                        val oldPrefix = deferredOldRoutePrefix(key)
                        for ((slot, _) in prefs.all) {
                            if (slot.startsWith(oldPrefix)) {
                                val oldPeer = runCatching {
                                    Base64.getUrlDecoder().decode(slot.removePrefix(oldPrefix))
                                }.getOrNull()
                                if (oldPeer != null) {
                                    runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let { ch ->
                                        routesToRevoke.add(ch.incoming to ch.owner)
                                        retiredRoutes += ch.incoming
                                        ownedSlots += "received." + ch.incoming.fingerprint()
                                        if (token != null) ownedSlots += "registered." + (token + ch.incoming).fingerprint()
                                    }
                                }
                            }
                        }
                        val keyRows = rows(key)
                        val peerIds = (peers(key) + deliveryPeers(key)).map { it.web64() }.toSet() + keyRows.map { it.peer }
                        for (peerId in peerIds) {
                            val peer = runCatching { Base64.getUrlDecoder().decode(peerId) }.getOrNull() ?: continue
                            val route = runCatching { PeerChannel(key, peer).incoming }.getOrNull() ?: continue
                            retiredRoutes += route
                            ownedSlots += "received." + route.fingerprint()
                            if (token != null) ownedSlots += "registered." + (token + route).fingerprint()
                            ownedSlots += "rotate.sent.$peerId"
                        }
                        for (row in keyRows) {
                            ownedSlots += profileSlot(key, row)
                            ownedSlots += pendingLinkJoinSlot(key, row)
                            deleteRosterFiles(key, row)
                        }
                        ownedPrefixes += listOf(
                            "name.$owner.",
                            "list.$owner.",
                            "rotate.ack.$owner.",
                            ROTATE_OLD_PREFIX + "$owner.",
                            ROTATE_ALIAS_PREFIX + "$owner.",
                            PENDING_LINK_JOIN + "$owner.",
                            "drive.email.$owner.",
                            "drive.announced.$owner.",
                            "drive.announced.digest.$owner.",
                            "profile.name.$owner.",
                        )
                        val invitePrefix = linkPrefix(key.publicKey)
                        val ownerPrefix = Base64.getEncoder().encodeToString(key.publicKey) + "."
                        for ((slot, value) in prefs.all) {
                            if (slot.startsWith(invitePrefix) && value is String) {
                                val cred = value.substringAfter(' ', "")
                                if (cred.isNotEmpty()) routesToRevoke.add(slot.removePrefix(invitePrefix) to cred)
                                changes.remove(slot).remove("deferred." + slot)
                            }
                        }
                        changes.remove("groups.$owner")
                        changes.remove("departures.$owner")
                        for (entry in pairs.all.keys) {
                            if (entry.startsWith(ownerPrefix)) pairChanges.remove(entry)
                        }
                    }
                    // Prune durable outbox items scoped to the retired identities.
                    val existingOutbox = readOutboxLocked()
                    val survivingOutbox = existingOutbox.filterNot { item ->
                        item.user == user && (item.ownerKeyPub == null || item.ownerKeyPub in retiredOwnerIds)
                    }
                    if (survivingOutbox.size != existingOutbox.size) {
                        if (survivingOutbox.isEmpty()) changes.remove(FOLLOW_UP_OUTBOX_KEY)
                        else changes.putString(FOLLOW_UP_OUTBOX_KEY, phoneMembershipJson.encodeToString(survivingOutbox))
                    }
                    for (slot in prefs.all.keys) {
                        if (slot in ownedSlots || ownedPrefixes.any { slot.startsWith(it) }) changes.remove(slot)
                    }
                    check(changes.commit())
                    check(pairChanges.commit())
                    membershipsCache = null
                }
                for ((route, ownerCred) in routesToRevoke) revokeRoute(user, route, ownerCred, allowAnyUid = true)
                val fullAccountReset = retiredIdentities == null || local(user) == null
                if (fullAccountReset) {
                    val trackedFileIds = runCatching {
                        media.deleteAccountTransferData(user, retiredRoutes)
                    }.getOrDefault(emptyList())
                    driveTransport?.let { transport ->
                        for (fileId in trackedFileIds) {
                            runCatching { transport.delete(user, fileId) }
                        }
                    }
                    ephemeralPeerTaps.keys.removeIf { it.startsWith("$user:") }
                    synchronized(pendingMediaLock) {
                        if (prefs.contains("pending.media.$user")) {
                            check(prefs.edit().remove("pending.media.$user").commit()) {
                                "Unable to delete account peer alerts."
                            }
                        }
                    }
                    notifyNotificationsChanged(user, alertNewArrival = false)
                } else {
                    for (route in retiredRoutes) {
                        runCatching { media.retireRoute(route) }
                    }
                }
                groupChanges.update { it + 1 }
                media.refresh()
            }
        }
        withTimeoutOrNull(GREETING_TIMEOUT_MS) { rooms.finishClosing() }
        Unit
    }

    override fun canonicalPhoneLink(text: String) = PhoneGroupLink.canonicalUrl(text)
    fun previewPhoneLink(text: String): String? = runCatching { PhoneGroupLink.parse(text).offer.title }.getOrNull()

    override suspend fun joinPhoneLink(text: String): PhoneMembership = withContext(Dispatchers.IO) {
        val link = PhoneGroupLink.parse(text)
        val user = requireNotNull(uid())
        require(!isIdentityRetiring(user)) { "Account is signing out." }
        val key = requireNotNull(local(user))
        val channel = PeerChannel(key, link.owner)
        val waiting = link.membership(link.owner, owned = false)
        val box = link.request(key)
        val previous = registration.withLock {
            val token = requireNotNull(resolveFcmToken())
            require(identityIsCurrent(user, token, key))
            val existingBefore = synchronized(this@PeerPush) {
                rows(key).singleOrNull { !it.owned && it.group == waiting.group && it.peer == waiting.peer }
            }
            if (existingBefore?.state == State.MEMBER) return@withContext existingBefore
            val registered = registerRouteLocked(
                user = user,
                token = token,
                expectedCurrent = key,
                route = channel.incoming,
                owner = channel.owner,
                isValid = { true },
            )
            require(registered) { "Identity changed during phone link registration." }
            synchronized(this@PeerPush) {
                require(identityIsCurrent(user, token, key))
                val old = rows(key).singleOrNull { !it.owned && it.group == waiting.group && it.peer == waiting.peer }
                if (old?.state == State.MEMBER) return@withContext old
                require(old == null || old == waiting || old.generation < waiting.generation)
                put(key, waiting)
                savePendingLinkJoin(key, waiting, link, box)
                old
            }
        }
        var joining = joinThroughRoom(user, key, waiting)
        if (joining == GroupRooms.Joining.JOINED) return@withContext waiting.copy(state = State.MEMBER)
        try {
            post(user, mapOf("action" to "group", "route" to link.route, "box" to box))
            waiting
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: PeerPushRejectedException) {
            if (error.statusCode == 404) {
                // The room may have admitted this phone and deleted the route while its answer got lost.
                if (joining == GroupRooms.Joining.UNKNOWN) joining = joinThroughRoom(user, key, waiting)
                if (joining == GroupRooms.Joining.JOINED) return@withContext waiting.copy(state = State.MEMBER)
                // Definitive pre-delivery 404: link.route was already claimed or revoked (F083).
                clearPendingLinkJoin(key, waiting)
                if (joining == GroupRooms.Joining.UNKNOWN || joining == GroupRooms.Joining.LATER) return@withContext waiting
                if (previous != waiting) {
                    synchronized(this@PeerPush) {
                        if (waiting in rows(key)) {
                            if (previous != null) put(key, previous) else store(key, rows(key) - waiting)
                        }
                    }
                    revokeRouteIfUnused(user, key, waiting.peer)
                    throw error
                }
                joinGroupInternal(waiting, tryPendingLink = false)
                return@withContext waiting
            }
            // Ambiguous non-404 status (e.g., 5xx): keep waiting + pending link join persisted and
            // fall back to direct-route join without rolling back waiting (F083).
            joinGroupInternal(waiting, tryPendingLink = false)
            waiting
        } catch (_: Exception) {
            // Ambiguous network/timeout/429 error: keep waiting + pending link join persisted so
            // incoming CONFIRM and retries succeed without stranding the join (F083).
            joinGroupInternal(waiting, tryPendingLink = false)
            waiting
        }
    }

    /** Asks the group's room to let this phone in. The membership is confirmed as soon as it does. */
    private suspend fun joinThroughRoom(user: String, key: AgreementKeyPair, waiting: PhoneMembership): GroupRooms.Joining {
        val secret = readPendingLinkSecret(key, waiting) ?: return GroupRooms.Joining.REFUSED
        val owner = Base64.getUrlDecoder().decode(waiting.peer)
        val joining = withTimeoutOrNull(ROOM_JOIN_TIMEOUT_MS) {
            rooms.join(user, key, secret, waiting.group, waiting.title, owner, waiting.generation)
        } ?: GroupRooms.Joining.UNKNOWN
        if (joining != GroupRooms.Joining.JOINED) return joining
        val greeting = PendingPeerFollowUp(
            user = user,
            kind = PendingPeerFollowUp.Kind.ROOM_GREETING,
            createdAtMs = clockMs(),
            room = StoredRoom.slot(user, waiting.group, waiting.peer),
        )
        synchronized(this) {
            // The person may have left while the relay was answering. The next refresh takes the card back.
            if (rows(key).none { it == waiting || it == waiting.copy(state = State.MEMBER) }) return joining
            put(key, waiting.copy(state = State.MEMBER), outboxFollowUps = listOf(greeting))
        }
        if (withTimeoutOrNull(GREETING_TIMEOUT_MS) { executeOutboxItemAndRemoveIfDone(greeting) } != true) {
            InboxSyncWorker.enqueuePeerFollowUps(context)
        }
        return joining
    }

    private suspend fun joinPendingThroughRoom(user: String) {
        val now = clockMs()
        for (key in activeIdentities(user)) {
            for (row in rows(key)) {
                if (!row.owned && row.viaLink && row.state == State.JOINING && !row.expired(now)) joinThroughRoom(user, key, row)
            }
        }
    }

    internal fun retryLinkRequests() {
        val user = uid() ?: return
        var redeemedAny = false
        for (key in activeIdentities(user)) {
            val prefix = "deferred." + linkPrefix(key.publicKey)
            for ((slot, value) in prefs.all) {
                if (slot.startsWith(prefix) && value is String) {
                    if (redeemLink(user, key, slot.removePrefix(prefix), value)) redeemedAny = true
                }
            }
        }
        if (redeemedAny && pendingOutboxCount() > 0) {
            scope.launch(Dispatchers.IO) {
                val drained = runCatching { drainPendingFollowUps() }.getOrDefault(false)
                if (!drained) InboxSyncWorker.enqueuePeerFollowUps(context)
            }
        }
    }

    @Synchronized
    private fun redeemLink(
        user: String,
        key: AgreementKeyPair,
        route: String,
        box: String,
        followUps: MutableList<PeerPushFollowUp>? = null,
    ): Boolean {
        val slot = linkPrefix(key.publicKey) + route
        val stored = prefs.getString(slot, null) ?: return false
        val now = clockMs()
        val link = runCatching { PhoneGroupLink.parse(stored.substringBefore(' '), now, ownerMinted = true) }.getOrNull()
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
            if (!prefs.contains("deferred." + slot)) {
                check(prefs.edit().putString("deferred." + slot, box).commit())
            }
            return true
        }
        val effect = applyGroupSignal(listOf(entry), entry.peer, entry.signal(GroupSignal.Action.JOIN), now) ?: return true
        val ownerKeyPub = key.publicKey.web64()
        val credential = stored.substringAfter(' ', "")
        val outboxItems = buildList {
            add(
                PendingPeerFollowUp(
                    user = user,
                    kind = PendingPeerFollowUp.Kind.REFRESH,
                    createdAtMs = now,
                    ownerKeyPub = ownerKeyPub,
                ),
            )
            add(
                PendingPeerFollowUp(
                    user = user,
                    kind = PendingPeerFollowUp.Kind.GROUP_SIGNAL,
                    createdAtMs = now,
                    ownerKeyPub = ownerKeyPub,
                    row = effect.entry,
                    groupAction = GroupSignal.Action.CONFIRM.name,
                ),
            )
            if (credential.isNotEmpty()) {
                add(
                    PendingPeerFollowUp(
                        user = user,
                        kind = PendingPeerFollowUp.Kind.REVOKE_ROUTE,
                        createdAtMs = now,
                        ownerKeyPub = ownerKeyPub,
                        route = route,
                        routeOwner = credential,
                    ),
                )
            }
        }
        val visit = rooms.linkUsed(user, link)?.let { roomVisit(user, it) }
        val followUpItems = outboxItems + listOfNotNull(visit)
        // Persist MEMBER row, burn invite slot, and enqueue durable follow-ups in ONE atomic commit (F119).
        put(key, effect.entry, consumedInvite = slot, outboxFollowUps = followUpItems)
        val followUp: PeerPushFollowUp = {
            for (item in followUpItems) {
                executeOutboxItemAndRemoveIfDone(item)
            }
        }
        if (followUps != null) followUps.add(followUp)
        notifications.showGroupEventNotification(
            title = entry.title,
            body = "A new member joined your group.",
            groupId = entry.group,
        )
        return true
    }

    /**
     * Drains all persisted peer push follow-ups from SharedPreferences (F119).
     * Deletes each entry only after its network post succeeds or proves terminally invalid.
     * Returns `true` when the outbox for the active account (plus AppCheck revocations) is empty.
     */
    internal suspend fun drainPendingFollowUps(allowRefresh: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        // A refresh drains the queue too, so it runs before this pass takes the lock.
        val refresh = if (allowRefresh) {
            synchronized(this@PeerPush) { readOutboxLocked() }
                .firstOrNull { it.kind == PendingPeerFollowUp.Kind.REFRESH && it.user == uid() }
        } else null
        val isRefreshed = refresh == null || executeOutboxItemAndRemoveIfDone(refresh)
        isRefreshed and outboxMutex.withLock {
            val activeUser = uid()
            val items = synchronized(this@PeerPush) { readOutboxLocked() }
            if (items.isEmpty()) return@withLock true
            var allDone = true
            for (item in items) {
                if (item.kind == PendingPeerFollowUp.Kind.REFRESH && !allowRefresh) {
                    // Refresh is already executing right now; mark the refresh follow-up satisfied.
                    removeOutboxItem(item.id)
                    continue
                }
                if (item.kind != PendingPeerFollowUp.Kind.REVOKE_ROUTE && item.user != activeUser) {
                    continue
                }
                if (item.kind == PendingPeerFollowUp.Kind.REFRESH || !executeOutboxItemAndRemoveIfDone(item)) {
                    allDone = false
                }
            }
            allDone
        }
    }

    private suspend fun executeOutboxItemAndRemoveIfDone(item: PendingPeerFollowUp): Boolean {
        val now = clockMs()
        val maxAgeMs = when (item.kind) {
            PendingPeerFollowUp.Kind.REVOKE_ROUTE -> 30L * 86_400_000L
            PendingPeerFollowUp.Kind.ROOM_ENVELOPE -> ROOM_ENVELOPE_WINDOW_MS
            else -> REPLAY_WINDOW_MS
        }
        if (WallClock.elapsed(item.createdAtMs, now) > maxAgeMs) {
            removeOutboxItem(item.id)
            return true
        }
        return try {
            when (item.kind) {
                PendingPeerFollowUp.Kind.REFRESH -> {
                    if (item.user != uid()) return false
                    refresh()
                    removeOutboxItem(item.id)
                    true
                }
                PendingPeerFollowUp.Kind.GROUP_SIGNAL -> {
                    if (item.user != uid()) return false
                    val row = item.row ?: run { removeOutboxItem(item.id); return true }
                    val action = runCatching { GroupSignal.Action.valueOf(requireNotNull(item.groupAction)) }.getOrNull()
                        ?: run { removeOutboxItem(item.id); return true }
                    val key = activeIdentities(item.user).firstOrNull {
                        item.ownerKeyPub == null || it.publicKey.web64() == item.ownerKeyPub
                    } ?: localKeyForPeer(item.user, row.peer)
                    if (key == null) {
                        removeOutboxItem(item.id)
                        return true
                    }
                    transmit(key, row, action)
                    removeOutboxItem(item.id)
                    true
                }
                PendingPeerFollowUp.Kind.REVOKE_ROUTE -> {
                    val route = item.route ?: run { removeOutboxItem(item.id); return true }
                    val owner = item.routeOwner ?: run { removeOutboxItem(item.id); return true }
                    val ok = revokeRoute(uid() ?: item.user, route, owner, allowAnyUid = true)
                    if (ok) removeOutboxItem(item.id)
                    ok
                }
                PendingPeerFollowUp.Kind.MEDIA_ACK -> {
                    if (item.user != uid()) return false
                    val peerId = item.peerId ?: run { removeOutboxItem(item.id); return true }
                    val kind = item.ackKindCode?.let { runCatching { PeerDriveAck.Kind.fromCode(it) }.getOrNull() }
                        ?: run { removeOutboxItem(item.id); return true }
                    val group = item.ackGroup ?: run { removeOutboxItem(item.id); return true }
                    val generation = item.ackGeneration ?: run { removeOutboxItem(item.id); return true }
                    val toOwner = item.ackToOwner ?: run { removeOutboxItem(item.id); return true }
                    val mediaUuid = item.ackMediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                        ?: run { removeOutboxItem(item.id); return true }
                    val ack = PeerDriveAck(
                        kind = kind,
                        group = group,
                        generation = generation,
                        toOwner = toOwner,
                        id = mediaUuid,
                        sent = clockMs(),
                    )
                    sendSilentControl(item.user, peerId, ack.encode())
                    removeOutboxItem(item.id)
                    true
                }
                PendingPeerFollowUp.Kind.HANDLE_ACK -> {
                    if (item.user != uid()) return false
                    val peerId = item.peerId ?: run { removeOutboxItem(item.id); return true }
                    val kind = item.ackKindCode?.let { runCatching { PeerDriveAck.Kind.fromCode(it) }.getOrNull() }
                        ?: run { removeOutboxItem(item.id); return true }
                    val group = item.ackGroup ?: run { removeOutboxItem(item.id); return true }
                    val generation = item.ackGeneration ?: run { removeOutboxItem(item.id); return true }
                    val toOwner = item.ackToOwner ?: run { removeOutboxItem(item.id); return true }
                    val mediaUuid = item.ackMediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                        ?: run { removeOutboxItem(item.id); return true }
                    val ack = PeerDriveAck(
                        kind = kind,
                        group = group,
                        generation = generation,
                        toOwner = toOwner,
                        id = mediaUuid,
                        sent = item.ackSentMs ?: clockMs(),
                    )
                    media.handleAck(item.user, peerId, ack)
                    removeOutboxItem(item.id)
                    true
                }
                PendingPeerFollowUp.Kind.SYNC_SNAPSHOTS -> {
                    if (item.user != uid()) return false
                    media.syncPendingSnapshots(item.user, item.peerId)
                    val stillPending = media.loadPendingSnapshots(item.user).any {
                        item.peerId.isNullOrBlank() || it.peer == item.peerId
                    }
                    if (!stillPending) removeOutboxItem(item.id)
                    !stillPending
                }
                PendingPeerFollowUp.Kind.COMPLETE_HANDOFFS -> {
                    if (item.user != uid()) return false
                    val token = resolveFcmToken() ?: return false
                    completePendingHandoffs(item.user, token)
                    val stillPending = activeIdentities(item.user).any { k ->
                        val prefix = "rotate.ack." + k.publicKey.web64() + "."
                        prefs.all.keys.any { it.startsWith(prefix) }
                    }
                    if (!stillPending) removeOutboxItem(item.id)
                    !stillPending
                }
                PendingPeerFollowUp.Kind.TILE_RENAMES -> {
                    if (item.user != uid()) return false
                    applyPendingCameraTileRenames(item.user)
                    removeOutboxItem(item.id)
                    true
                }
                PendingPeerFollowUp.Kind.ROOM_ENVELOPE,
                PendingPeerFollowUp.Kind.ROOM_VISIT,
                PendingPeerFollowUp.Kind.ROOM_GREETING,
                PendingPeerFollowUp.Kind.ROOM_OFFER,
                PendingPeerFollowUp.Kind.ROOM_TAP,
                -> {
                    if (item.user != uid()) return false
                    executeRoomItem(item, now).also { if (it) removeOutboxItem(item.id) }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: NoSuchElementException) {
            removeOutboxItem(item.id)
            true
        } catch (_: IllegalArgumentException) {
            removeOutboxItem(item.id)
            true
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("PeerPush", "Peer push follow-up deferred in outbox")
            false
        }
    }

    /** False to keep the item. */
    private suspend fun executeRoomItem(item: PendingPeerFollowUp, now: Long): Boolean {
        val user = item.user
        return when (item.kind) {
            PendingPeerFollowUp.Kind.ROOM_ENVELOPE ->
                rooms.retry(user, item.room.orEmpty(), item.route.orEmpty(), item.packet.orEmpty())
            PendingPeerFollowUp.Kind.ROOM_VISIT -> rooms.revisit(item.room.orEmpty())
            PendingPeerFollowUp.Kind.ROOM_GREETING -> rooms.greet(item.room.orEmpty())
            PendingPeerFollowUp.Kind.ROOM_OFFER -> rooms.accept(user, RoomOffer.decode(RoomFormat.decode(item.packet.orEmpty()), now))
            PendingPeerFollowUp.Kind.ROOM_TAP -> {
                val sender = item.row ?: return true
                rooms.freshen(user, sender.group, owned = true)
                val taps = synchronized(this) {
                    activeIdentities(user).flatMap { key -> rows(key).map { key to it } }.filter { (_, row) ->
                        row.owned && row.group == sender.group && row.peer != sender.peer && row.state == State.MEMBER &&
                            !rooms.areConnected(user, sender.group, sender.peer, row.peer)
                    }.let(::deduplicatePeerDeliveryTargets).map { (key, row) ->
                        PendingPeerFollowUp(
                            user = user,
                            kind = PendingPeerFollowUp.Kind.GROUP_SIGNAL,
                            createdAtMs = now,
                            ownerKeyPub = key.publicKey.web64(),
                            row = row,
                            groupAction = GroupSignal.Action.GROUP_TAP.name,
                        )
                    }.also { replaceOutboxItem(item.id, it) }
                }
                for (tap in taps) executeOutboxItemAndRemoveIfDone(tap)
                true
            }
            else -> true
        }
    }

    private fun roomVisit(user: String, slot: String) = PendingPeerFollowUp(
        id = "room-visit:$slot",
        user = user,
        kind = PendingPeerFollowUp.Kind.ROOM_VISIT,
        createdAtMs = clockMs(),
        room = slot,
    )

    override suspend fun invitePhone(group: FlashGroup, peer: String) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(pairedKeyForPeer(user, peer))
        val (offer, _) = makeOffer(group, peer, key, user)
        transmit(key, offer, GroupSignal.Action.INVITE)
    }

    override suspend fun nearbyOffer(group: FlashGroup, peer: ByteArray): NearbyPairingOffer = withContext(Dispatchers.IO) {
        require(PhonePairingIdentity.isValidPublicKey(peer) && PublicKeyCryptography.isValidAgreementPublicKey(peer))
        val user = requireNotNull(uid())
        val key = requireNotNull(local(user))
        val (invite, newlyCreated) = makeOffer(group, peer.web64(), key, user)
        try {
            NearbyPairingOffer(invite.signal(GroupSignal.Action.INVITE).encode(), invite, newlyCreated = newlyCreated)
        } catch (t: Throwable) {
            if (newlyCreated) withdrawOffer(key, invite)
            throw t
        }
    }

    override suspend fun withdrawNearbyOffer(offer: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        for (key in activeIdentities(user)) {
            withdrawOffer(key, offer)
        }
    }

    private fun withdrawOffer(key: AgreementKeyPair, offer: PhoneMembership) {
        if (!offer.owned || offer.state != State.INVITED) return
        val canonicalOffer = membershipGroupId(offer.group).let {
            if (it == offer.group) offer else offer.copy(group = it)
        }
        synchronized(this@PeerPush) {
            val current = rows(key)
            val matching = current.singleOrNull {
                it.owned && it.group == canonicalOffer.group && it.peer == canonicalOffer.peer &&
                    it.generation == canonicalOffer.generation
            }
            if (matching == canonicalOffer) store(key, current - matching)
        }
    }

    override suspend fun discardProvisionalOffer(offer: PhoneMembership) = withContext(Dispatchers.IO) {
        if (offer.owned || offer.state != State.INVITED || offer.viaLink) return@withContext
        val user = uid() ?: return@withContext
        val canonicalOffer = membershipGroupId(offer.group).let {
            if (it == offer.group) offer else offer.copy(group = it)
        }
        synchronized(this@PeerPush) {
            for (key in activeIdentities(user)) {
                val current = rows(key)
                val matching = current.singleOrNull {
                    !it.owned && !it.viaLink && it.state == State.INVITED &&
                        it.group == canonicalOffer.group && it.peer == canonicalOffer.peer &&
                        it.generation == canonicalOffer.generation
                }
                if (matching != null) {
                    store(key, current - matching)
                }
            }
        }
    }

    override suspend fun receiveOffer(bytes: ByteArray, peer: ByteArray): PhoneMembership =
        receiveNearbyOffer(bytes, peer).membership

    override suspend fun receiveNearbyOffer(bytes: ByteArray, peer: ByteArray): ReceivedPairingOffer = withContext(Dispatchers.IO) {
        require(PhonePairingIdentity.isValidPublicKey(peer) && PublicKeyCryptography.isValidAgreementPublicKey(peer))
        val key = requireNotNull(uid()?.let(::local))
        val now = clockMs()
        val signal = GroupSignal.decode(bytes, now / 1000)
        require(signal.action == GroupSignal.Action.INVITE)
        synchronized(this@PeerPush) {
            require(peers(key).any { it.contentEquals(peer) })
            val peerId = peer.web64()
            val before = rows(key)
            val effect = applyGroupSignal(before, peerId, signal, now)
            val newlyCreated = effect != null &&
                !effect.entry.owned &&
                effect.entry.state == State.INVITED &&
                before.none {
                    !it.owned && it.peer == peerId && it.group == signal.group &&
                        it.generation == signal.generation && it.state == State.INVITED
                }
            effect?.let { put(key, it.entry) }
            val current = rows(key)
            val resolved = current.singleOrNull {
                !it.owned && it.peer == peerId && it.group == signal.group &&
                    it.generation == signal.generation && it.state != State.CLOSED
            } ?: current.single {
                !it.owned && it.peer == peerId && it.group == signal.group &&
                    it.state == State.MEMBER
            }
            ReceivedPairingOffer(membership = resolved, newlyCreated = newlyCreated)
        }
    }

    private fun makeOffer(
        group: FlashGroup,
        peer: String,
        key: AgreementKeyPair,
        user: String,
    ): Pair<PhoneMembership, Boolean> {
        val current = requireNotNull(ownedGroup(group.id))
        require(current.isOwned && current.ownerUid == user)
        // Rows use the same lowercase id that incoming JOIN/LEAVE signals decode to.
        val id = membershipGroupId(current.id)
        val title = normalizeGroupTitle(current.name)
        return synchronized(this@PeerPush) {
            require(peers(key).any { it.web64() == peer })
            val prior = rows(key).singleOrNull { it.group == id && it.peer == peer && it.owned }
            if (prior?.state == State.MEMBER) return@synchronized prior to false
            val now = clockMs()
            // Re-sent invitations always carry the current normalized title (#85 G1_088) and are NOT newlyCreated (F092).
            if (prior?.state == State.INVITED && !prior.expired(now)) {
                val updated = prior.copy(title = title)
                if (updated != prior) put(key, updated)
                updated to false
            } else {
                val fresh = PhoneMembership(id, title, peer, true, nextInvitationGeneration(key, id, now), State.INVITED)
                put(key, fresh)
                fresh to true
            }
        }
    }

    override suspend fun joinGroup(membership: PhoneMembership) = joinGroupInternal(membership, tryPendingLink = true)

    private suspend fun joinGroupInternal(membership: PhoneMembership, tryPendingLink: Boolean) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val canonicalMembership = membershipGroupId(membership.group).let {
            if (it == membership.group) membership else membership.copy(group = it)
        }
        val waiting = synchronized(this@PeerPush) {
            // Judge expiry by the stored copy, which carries this phone's first-seen clock (#83 C0088).
            val stored = rows(key).firstOrNull { it == canonicalMembership }
            require(!canonicalMembership.owned && stored != null)
            require(canonicalMembership.state == State.JOINING ||
                (canonicalMembership.state == State.INVITED && !stored.expired(clockMs())))
            stored.copy(state = State.JOINING).also { put(key, it) }
        }
        // For viaLink JOINING rows, retry link.route first before falling back to channel.destination on 404 (F084).
        if (tryPendingLink && waiting.viaLink) {
            if (joinThroughRoom(user, key, waiting) == GroupRooms.Joining.JOINED) return@withContext
            val pendingLink = readPendingLinkJoin(key, waiting)
            if (pendingLink != null) {
                val (linkRoute, linkBox) = pendingLink
                try {
                    post(user, mapOf("action" to "group", "route" to linkRoute, "box" to linkBox))
                    return@withContext
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: PeerPushRejectedException) {
                    if (error.statusCode == 404) {
                        clearPendingLinkJoin(key, waiting)
                        // Owner already claimed link.route; fall through to direct channel.destination.
                    } else {
                        // Ambiguous error: try direct channel.destination before propagating.
                    }
                } catch (_: Exception) {
                    // Ambiguous error: try direct channel.destination before propagating.
                }
            }
        }
        val delays = joinRetryDelaysMs
        for (attempt in 0..delays.size) {
            val current = synchronized(this@PeerPush) {
                rows(key).firstOrNull {
                    !it.owned && it.group == waiting.group && it.peer == waiting.peer && it.generation == waiting.generation
                }
            }
            if (current == null || current.state == State.MEMBER || current.state == State.CLOSED) return@withContext
            try {
                transmit(key, waiting, GroupSignal.Action.JOIN)
                return@withContext
            } catch (error: PeerPushRejectedException) {
                if (error.statusCode != 404 || attempt == delays.size) throw error
                kotlinx.coroutines.delay(delays[attempt])
            }
        }
    }

    private fun departureKey(key: AgreementKeyPair) = "departures." + key.publicKey.web64()

    @Synchronized
    internal fun pendingDepartures(key: AgreementKeyPair): List<PendingDepartureRecord> {
        val raw = prefs.getString(departureKey(key), null) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<PendingDepartureRecord>>(raw) }.getOrDefault(emptyList())
    }

    @Synchronized
    private fun saveDepartures(key: AgreementKeyPair, departures: List<PendingDepartureRecord>) {
        val slot = departureKey(key)
        val editor = prefs.edit()
        if (departures.isEmpty()) editor.remove(slot) else editor.putString(slot, Json.encodeToString(departures))
        check(editor.commit())
    }

    @Synchronized
    private fun queueDeparture(key: AgreementKeyPair, row: PhoneMembership): PendingDepartureRecord {
        val action = if (row.owned) GroupSignal.Action.REMOVE else GroupSignal.Action.LEAVE
        val departure = PendingDepartureRecord(
            row = row,
            action = action.name,
            signalId = UUID.randomUUID().toString(),
            sentAt = clockMs() / 1000,
        )
        val groupId = membershipGroupId(row.group)
        val existing = pendingDepartures(key).filterNot {
            membershipGroupId(it.row.group) == groupId && it.row.peer == row.peer && it.row.owned == row.owned
        }
        saveDepartures(key, (existing + departure).takeLast(256))
        return departure
    }

    private fun completeDeparture(user: String, key: AgreementKeyPair, departure: PendingDepartureRecord) {
        synchronized(this) {
            val remaining = pendingDepartures(key).filterNot { it.signalId == departure.signalId }
            saveDepartures(key, remaining)
        }
        revokeRouteIfUnused(user, key, departure.row.peer)
    }

    internal suspend fun retryDepartures(targetUser: String? = null) = withContext(Dispatchers.IO) {
        departureMutex.withLock {
            val user = targetUser ?: uid() ?: return@withLock
            if (user != uid()) return@withLock
            val nowMs = clockMs()
            for (key in activeIdentities(user)) {
                for (departure in pendingDepartures(key)) {
                    if (user != uid()) return@withLock
                    if (WallClock.elapsed(departure.sentAt * 1000L, nowMs) >= 30L * 86_400_000L) {
                        completeDeparture(user, key, departure)
                        continue
                    }
                    try {
                        transmit(key, departure.row, departure.toSignal(clockMs() / 1000))
                        completeDeparture(user, key, departure)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: PeerPushRateLimited) {
                        return@withLock
                    } catch (_: NoSuchElementException) {
                        completeDeparture(user, key, departure)
                    } catch (_: IllegalArgumentException) {
                        completeDeparture(user, key, departure)
                    } catch (_: Exception) {
                        FirebaseRuntime.safeLogWarn("PeerPush", "Deferred group removal push for retry")
                    }
                }
            }
        }
    }

    override suspend fun endMembership(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val departure = synchronized(this@PeerPush) {
            require(membership in rows(key))
            val closed = membership.copy(state = State.CLOSED)
            put(key, closed)
            rooms.ended(user, closed)
            queueDeparture(key, closed)
        }
        try {
            transmit(key, departure.row, departure.toSignal())
            completeDeparture(user, key, departure)
        } finally {
            rooms.catchUp(user)
        }
    }

    private fun queueDeletedGroupDepartures(user: String, deletedGroupId: String): Boolean {
        if (user != uid()) return false
        val group = membershipGroupId(deletedGroupId)
        var queuedAny = false
        for (key in activeIdentities(user)) {
            revokeLinksForGroup(user, key.publicKey, group)
            val closed = synchronized(this) {
                val (affected, others) = rows(key).partition {
                    it.owned && membershipGroupId(it.group) == group && it.state != State.CLOSED
                }
                if (affected.isEmpty()) emptyList()
                else {
                    val ended = affected.map { it.copy(state = State.CLOSED) }
                    for (row in ended) queueDeparture(key, row)
                    store(key, others + ended)
                    ended
                }
            }
            if (closed.isNotEmpty()) queuedAny = true
        }
        rooms.groupDeleted(user, group)
        return queuedAny
    }

    internal fun deleted(user: String, deletedGroupId: String) {
        if (queueDeletedGroupDepartures(user, deletedGroupId)) {
            scope.launch(Dispatchers.IO) { retryDepartures(user) }
        }
    }

    /** Closes owned memberships, queues FPG1 REMOVE departures, and awaits delivery before teardown (F148). */
    internal suspend fun deletedAndNotify(user: String, deletedGroupId: String) = withContext(Dispatchers.IO) {
        if (queueDeletedGroupDepartures(user, deletedGroupId)) {
            retryDepartures(user)
        }
    }

    /**
     * Reconciles owned cross-platform phone memberships and invite links against an authoritative
     * Drive inventory of the user's owned groups (F046). Any owned group that vanished on another
     * device (or after an interrupted deletion) closes its memberships, revokes its links, and
     * queues durable FPG1 REMOVE departures.
     */
    internal fun reconcileOwnedGroups(user: String, presentOwnedGroupIds: Set<String>) {
        if (user != uid()) return
        val present = presentOwnedGroupIds.mapTo(HashSet()) { membershipGroupId(it) }
        val now = clockMs()
        val missingGroupIds = LinkedHashSet(rooms.ownedGroups(user).filter { it !in present })
        val unparseableRoutes = mutableListOf<Pair<String, String>>()
        synchronized(this) {
            if (user != uid()) return
            val changes = prefs.edit()
            var prefsChanged = false
            for (key in activeIdentities(user)) {
                for (row in rows(key)) {
                    if (row.owned && row.state != State.CLOSED) {
                        val canonical = membershipGroupId(row.group)
                        if (canonical !in present) {
                            missingGroupIds += canonical
                        }
                    }
                }
                val prefix = linkPrefix(key.publicKey)
                for ((slot, value) in prefs.all) {
                    if (!slot.startsWith(prefix) || value !is String) continue
                    val parsed = runCatching {
                        PhoneGroupLink.parse(value.substringBefore(' '), now, ownerMinted = true)
                    }.getOrNull()
                    if (parsed != null) {
                        val canonical = membershipGroupId(parsed.offer.group)
                        if (canonical !in present) {
                            missingGroupIds += canonical
                        }
                    } else {
                        val route = slot.removePrefix(prefix)
                        val cred = value.substringAfter(' ', "")
                        if (cred.isNotEmpty()) {
                            unparseableRoutes += route to cred
                            val existingFirst = prefs.getString(PENDING_REVOKE + route, null)?.split(' ')
                                ?.takeIf { it.size == 3 && it[0] == user && it[1] == cred }?.get(2)?.toLongOrNull()
                            changes.putString(PENDING_REVOKE + route, "$user $cred ${existingFirst ?: now}")
                        }
                        changes.remove(slot).remove("deferred." + slot)
                        prefsChanged = true
                    }
                }
            }
            if (prefsChanged) check(changes.commit())
        }
        for (groupId in missingGroupIds) {
            deleted(user, groupId)
        }
        for ((route, cred) in unparseableRoutes) {
            scope.launch(Dispatchers.IO) {
                revokeRoute(user, route, cred, allowAnyUid = true)
            }
        }
    }

    internal fun syncGroupTitles(groups: List<FlashGroup>) {
        val user = uid() ?: return
        // Rows carry lowercase UUIDs, but legacy rows may be uppercase: compare canonical ids (#85 C0125, #96 C0372).
        val owned = groups.filter { it.isOwned && it.ownerUid == user }.associateBy { membershipGroupId(it.id) }
        for (key in activeIdentities(user)) {
            val changed = mutableListOf<PhoneMembership>()
            synchronized(this) {
                val updated = rows(key).map { row ->
                    val group = if (row.owned && row.state in setOf(State.MEMBER, State.INVITED)) {
                        owned[membershipGroupId(row.group)]
                    } else null
                    if (group == null) row
                    else row.copy(title = normalizeGroupTitle(group.name)).also { if (it != row) changed += it }
                }
                if (changed.isNotEmpty()) store(key, updated)
            }
            for (row in changed) scope.launch(Dispatchers.IO) {
                runCatching { transmit(key, row, GroupSignal.Action.UPDATE) }
            }
        }
    }

    override suspend fun tapGroup(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(localKeyForPeer(user, membership.peer))
        val all = rows(key)
        require(membership in all && membership.state == State.MEMBER)
        rooms.freshen(user, membership.group, membership.owned)
        if (membership.owned) {
            var failed = 0
            val recipients = deduplicatePeerDeliveryTargets(
                activeIdentities(user).flatMap { idKey ->
                    rows(idKey)
                        .filter { it.group == membership.group && it.owned && it.state == State.MEMBER }
                        .map { idKey to it }
                },
            )
            for ((idKey, row) in recipients) {
                try { transmit(idKey, row, GroupSignal.Action.GROUP_TAP) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { failed++ }
            }
            check(failed == 0)
        } else {
            val others = rooms.coMembers(user, listOf(membership), includesCloud = false)
            var failure: Exception? = null
            var reached = 0
            for (row in listOf(membership) + others) {
                try {
                    if (row.coMember) sendSignal(user, row, GroupSignal.Action.GROUP_TAP)
                    else transmit(key, row, GroupSignal.Action.SEND_TAP)
                    reached++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (failure == null) failure = e
                }
            }
            if (reached == 0) throw requireNotNull(failure)
        }
    }

    // region Rooms

    internal class StoredLink(val slot: String, val key: AgreementKeyPair, val link: PhoneGroupLink, val credential: String)

    internal fun links(user: String, group: String? = null): List<StoredLink> = activeIdentities(user).flatMap { key ->
        val prefix = linkPrefix(key.publicKey)
        prefs.all.mapNotNull { (slot, value) ->
            if (!slot.startsWith(prefix) || value !is String) return@mapNotNull null
            runCatching { PhoneGroupLink.parse(value.substringBefore(' '), clockMs(), ownerMinted = true) }.getOrNull()
                ?.takeIf { group == null || it.offer.group == group }
                ?.let { StoredLink(slot, key, it, value.substringAfter(' ', "")) }
        }
    }

    internal fun allRows(user: String): List<PhoneMembership> = activeIdentities(user).flatMap(::rows)

    internal fun membership(user: String, group: String, generation: Long): Pair<AgreementKeyPair, PhoneMembership>? =
        activeIdentities(user).firstNotNullOfOrNull { key ->
            rows(key).firstOrNull { !it.owned && it.group == group && it.generation == generation && it.state == State.MEMBER }
                ?.let { key to it }
        }

    /** Stored memberships and the edges to other members of the groups this phone joined. */
    internal suspend fun deliveryMemberships(): List<PhoneMembership> {
        val user = uid() ?: return emptyList()
        val stored = memberships()
        return stored + rooms.coMembers(user, stored)
    }

    internal fun senderName(user: String): String =
        (authState.value as? AuthState.SignedIn)?.user?.takeIf { it.uid == user }?.displayName.senderDisplayName()
            ?.let { clampUtf8(FlashPreview.from(it, 1).sender, RoomCard.MAX_NAME_BYTES) }.orEmpty()

    /** Owned groups that have, or may get, more than one phone. */
    internal fun groupsWithPhones(user: String): Map<String, String> {
        val rows = allRows(user).filter { it.owned && it.state == State.MEMBER }.map { it.group }
        return (rows + links(user).map { it.link.offer.group }).distinct().mapNotNull { id ->
            ownedGroup(id)?.takeIf { it.isOwned && it.ownerUid == user }?.let { id to normalizeGroupTitle(it.name) }
        }.toMap()
    }

    internal suspend fun registerInbox(user: String, inbox: RoomInbox, isWanted: () -> Boolean): Boolean = registration.withLock {
        val token = resolveFcmToken() ?: return false
        val current = local(user) ?: return false
        registerRouteLocked(user, token, current, inbox.route, inbox.credential, isValid = isWanted)
    }

    internal suspend fun revokeInbox(user: String, inbox: RoomInbox) {
        CloudPushBridge.latestFcmToken?.let { prefs.edit().remove("registered." + (it + inbox.route).fingerprint()).apply() }
        revokeRoute(user, inbox.route, inbox.credential, allowAnyUid = true)
    }

    internal suspend fun sendSignal(user: String, row: PhoneMembership, action: GroupSignal.Action) {
        require(user == uid())
        deliver(user, requireNotNull(localKeyForPeer(user, row.peer)), row.peer, row.group, action.delivery, row.signal(action).encode())
    }

    /** The key of this phone that has its membership in [room], or [peer]'s membership when this phone owns the group. */
    internal fun membershipKey(room: StoredRoom, peer: String): AgreementKeyPair? = activeIdentities(room.user).firstOrNull { key ->
        rows(key).any { it.group == room.group && it.owned == room.owned && it.state == State.MEMBER && (!it.owned || it.peer == peer) }
    }

    /** The channel whose owner side the member with this card knows, for giving it a new room key. */
    internal fun grantChannel(state: StoredRoom, card: KnownCard): PeerChannel {
        val key = activeIdentities(state.user).firstOrNull { key ->
            rows(key).any { it.owned && it.group == state.group && it.generation == card.generation }
        } ?: requireNotNull(local(state.user))
        return PeerChannel(key, Base64.getUrlDecoder().decode(card.peer))
    }

    /**
     * Makes the phone with this card a member. The card proves that it used an invitation of this group.
     * False when that membership has already ended.
     */
    @Synchronized
    internal fun admit(room: StoredRoom, peer: String, generation: Long): Boolean {
        val user = room.user
        val identities = activeIdentities(user)
        if (identities.any { it.publicKey.web64() == peer }) return true
        val link = links(user, room.group).firstOrNull { it.link.offer.generation == generation }
        val known = identities.flatMap(::rows).filter { it.owned && it.group == room.group }
        if (known.any { it.state == State.CLOSED && (it.generation == generation || it.peer == peer && it.generation > generation) }) {
            return false
        }
        if (known.any { it.state == State.MEMBER && (it.generation == generation || it.peer == peer && it.generation > generation) }) {
            if (link != null) check(prefs.edit().remove(link.slot).remove("deferred." + link.slot).commit())
            return true
        }
        val key = link?.key ?: identities.firstOrNull { key -> rows(key).any { it.owned && it.group == room.group && it.peer == peer } }
            ?: local(user) ?: return true
        val title = ownedGroup(room.group)?.let { normalizeGroupTitle(it.name) } ?: room.title
        val followUps = buildList {
            // The new member also needs a pairwise route, for a key rotation and for when the room is unavailable.
            add(PendingPeerFollowUp(user = user, kind = PendingPeerFollowUp.Kind.REFRESH, createdAtMs = clockMs(), ownerKeyPub = key.publicKey.web64()))
            if (link != null && link.credential.isNotEmpty()) add(
                PendingPeerFollowUp(
                    user = user,
                    kind = PendingPeerFollowUp.Kind.REVOKE_ROUTE,
                    createdAtMs = clockMs(),
                    ownerKeyPub = key.publicKey.web64(),
                    route = link.link.route,
                    routeOwner = link.credential,
                ),
            )
        }
        put(
            key,
            PhoneMembership(room.group, title, peer, owned = true, generation, State.MEMBER, viaLink = true),
            consumedInvite = link?.slot,
            outboxFollowUps = followUps,
        )
        for (item in followUps) scope.launch(Dispatchers.IO) { executeOutboxItemAndRemoveIfDone(item) }
        notifications.showGroupEventNotification(title = title, body = "A new member joined your group.", groupId = room.group)
        return true
    }

    /** The phone with this card took it back, which it only does when it leaves. */
    @Synchronized
    internal fun leftRoom(user: String, group: String, peer: String, generation: Long) {
        for (key in activeIdentities(user)) {
            for (row in rows(key)) {
                if (!row.owned || row.group != group || row.state != State.MEMBER) continue
                if (row.generation != generation && (row.peer != peer || row.generation > generation)) continue
                put(key, row.copy(state = State.CLOSED))
                revokeRouteIfUnused(user, key, row.peer)
            }
        }
    }

    /** The owner removed this phone, and its own packet about it may never arrive. */
    @Synchronized
    internal fun removedFromRoom(user: String, group: String, generation: Long) {
        val (key, row) = membership(user, group, generation) ?: return
        put(key, row.copy(state = State.CLOSED))
        revokeRouteIfUnused(user, key, row.peer)
    }

    /** Keeps an envelope whose sender is not in the room yet, and looks for the sender once this push is handled. */
    internal fun holdEnvelope(user: String, slot: String, route: String, box: String): PeerPushReceiveResult {
        val item = PendingPeerFollowUp(
            id = "room-envelope:" + box.fingerprint(),
            user = user,
            kind = PendingPeerFollowUp.Kind.ROOM_ENVELOPE,
            createdAtMs = clockMs(),
            route = route,
            room = slot,
            packet = box,
        )
        synchronized(this) {
            val held = readOutboxLocked().filter { it.kind == PendingPeerFollowUp.Kind.ROOM_ENVELOPE && it.id != item.id }
            for (oldest in held.dropLast(MAX_HELD_ENVELOPES - 1)) removeOutboxItem(oldest.id)
        }
        val followUps = mutableListOf<PeerPushFollowUp>()
        scheduleDurableFollowUps(listOf(item), followUps)
        return PeerPushReceiveResult(handled = true, followUps = followUps)
    }

    /** Handles a held envelope after the room was read, including the work a push would have waited for. */
    internal suspend fun receiveHeld(user: String, route: String, box: String) {
        val result = synchronized(this) {
            if (uid() != user) return
            rooms.receive(user, route, box, isLastTry = true)
        } ?: return
        for (followUp in result.followUps) followUp()
        if (result.mediaPeerId != null) media.syncInBackground(result.mediaPeerId, result.mediaId)
    }

    // endregion

    internal fun pruneRouteMetadata(now: Long) {
        val user = uid()
        val expiredRoutes = mutableListOf<Pair<String, String>>()
        // Synchronize with receive() and recordReplayId() so pruning cannot wipe a concurrently recorded replay ID (F173).
        synchronized(this) {
            val changes = prefs.edit()
            val cutoff = now - REPLAY_WINDOW_MS
            for ((slot, value) in prefs.all) {
                when {
                    slot.startsWith("received.") && value is String -> {
                        val activeEntries = LinkedHashMap<String, Long>()
                        for (token in value.split(",")) {
                            if (token.isEmpty()) continue
                            val sep = token.lastIndexOf(':')
                            if (sep > 0) {
                                val entryId = token.substring(0, sep)
                                val parsedSeenAt = token.substring(sep + 1).toLongOrNull() ?: now
                                // Clamp future-dated timestamps to `now` so clock rollbacks never pin replay slots (F173).
                                val effectiveSeenAt = minOf(parsedSeenAt, now)
                                if (effectiveSeenAt >= cutoff) activeEntries[entryId] = effectiveSeenAt
                            } else {
                                activeEntries[token] = now
                            }
                        }
                        if (activeEntries.isEmpty()) {
                            changes.remove(slot)
                        } else {
                            val rewritten = activeEntries.entries.joinToString(",") { "${it.key}:${it.value}" }
                            if (rewritten != value) changes.putString(slot, rewritten)
                        }
                    }
                    slot.startsWith("registered.") && value is Long && value < now - 31 * 86_400_000L -> changes.remove(slot)
                    slot.startsWith("rotate.sent.") && value is Long &&
                        value < now - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS -> changes.remove(slot)
                    slot.startsWith("rotate.ack.") && value is String -> {
                        val parts = value.split(' ')
                        val first = parts.getOrNull(2)?.toLongOrNull()
                        when {
                            parts.size !in 2..3 -> changes.remove(slot)
                            first == null -> changes.putString(slot, parts.take(2).joinToString(" ") + " " + now)
                            // completePendingHandoffs revokes at the window; this is the backstop for
                            // slots whose identity is no longer active.
                            first < now - 2 * ACK_RETRY_WINDOW_MS -> changes.remove(slot)
                        }
                    }
                    slot.startsWith(ROTATE_OLD_PREFIX) && value is String -> {
                        val first = value.split(' ').getOrNull(1)?.toLongOrNull()
                        if (first == null || first < now - 2 * ACK_RETRY_WINDOW_MS) changes.remove(slot)
                    }
                    slot.startsWith(ROTATE_ALIAS_PREFIX) && value is String -> {
                        val first = value.split(' ').getOrNull(1)?.toLongOrNull()
                        if (first == null || first < now - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS) changes.remove(slot)
                    }
                    slot.startsWith(PENDING_LINK_JOIN) && value is String -> {
                        val created = value.split(' ').getOrNull(2)?.toLongOrNull()
                        if (created == null || created < now - PhoneMembership.PENDING_WINDOW_MS) changes.remove(slot)
                    }
                    slot.startsWith("departures.") && value is String -> {
                        // Prune expired (>30d) departure entries across active and inactive identities (F171).
                        val parsed = runCatching { Json.decodeFromString<List<PendingDepartureRecord>>(value) }.getOrNull()
                        if (parsed == null) {
                            changes.remove(slot)
                        } else {
                            val remaining = parsed.filter {
                                WallClock.elapsed(it.sentAt * 1000L, now) < 30L * 86_400_000L
                            }
                            if (remaining.isEmpty()) changes.remove(slot)
                            else if (remaining.size != parsed.size) changes.putString(slot, Json.encodeToString(remaining))
                        }
                    }
                    slot == FOLLOW_UP_OUTBOX_KEY && value is String -> {
                        val parsed = runCatching { phoneMembershipJson.decodeFromString<List<PendingPeerFollowUp>>(value) }.getOrNull()
                        if (parsed == null) {
                            changes.remove(slot)
                        } else {
                            val remaining = parsed.filter { item ->
                                val maxAge = if (item.kind == PendingPeerFollowUp.Kind.REVOKE_ROUTE) {
                                    30L * 86_400_000L
                                } else {
                                    REPLAY_WINDOW_MS
                                }
                                WallClock.elapsed(item.createdAtMs, now) <= maxAge
                            }
                            if (remaining.isEmpty()) changes.remove(slot)
                            else if (remaining.size != parsed.size) {
                                changes.putString(slot, phoneMembershipJson.encodeToString(remaining))
                            }
                        }
                    }
                    slot.startsWith(PENDING_REVOKE) && value is String -> {
                        val first = value.split(' ').getOrNull(2)?.toLongOrNull()
                        if (first == null || first < now - 31 * 86_400_000L) changes.remove(slot)
                    }
                    slot.startsWith("invite.") && value is String -> {
                        val valid = runCatching { PhoneGroupLink.parse(value.substringBefore(' '), now, ownerMinted = true) }.isSuccess
                        if (!valid) {
                            val credential = value.substringAfter(' ', "")
                            if (credential.isNotEmpty()) expiredRoutes += slot.substringAfterLast('.') to credential
                            changes.remove(slot).remove("deferred.$slot")
                        }
                    }
                }
            }
            check(changes.commit())
        }
        if (user != null) for ((route, credential) in expiredRoutes) {
            scope.launch(Dispatchers.IO) {
                revokeRoute(user, route, credential, allowAnyUid = true)
            }
        }
    }

    /**
     * Replay evidence is bounded by the replay window only, like iOS recordReplayID: a count cap would let
     * an evicted ID replay inside the window after a burst (#85 C0141). Only authenticated IDs are recorded.
     * Mutually excluded with [receive] and [pruneRouteMetadata], persisted durably with `.commit()`,
     * and clamps future-dated timestamps to `now` (F173).
     */
    @Synchronized
    internal fun recordReplayId(id: String, historyKey: String, now: Long): Boolean {
        val cutoff = now - REPLAY_WINDOW_MS
        val seenEntries = LinkedHashMap<String, Long>()
        for (token in prefs.getString(historyKey, "").orEmpty().split(",")) {
            if (token.isEmpty()) continue
            val sep = token.lastIndexOf(':')
            if (sep > 0) {
                val entryId = token.substring(0, sep)
                val parsedSeenAt = token.substring(sep + 1).toLongOrNull() ?: now
                val effectiveSeenAt = minOf(parsedSeenAt, now)
                if (effectiveSeenAt >= cutoff) seenEntries[entryId] = effectiveSeenAt
            } else {
                seenEntries[token] = now
            }
        }
        if (id in seenEntries) return false
        seenEntries[id] = now
        val serialized = seenEntries.entries.joinToString(",") { "${it.key}:${it.value}" }
        check(prefs.edit().putString(historyKey, serialized).commit())
        return true
    }

    private fun scheduleDurableFollowUps(
        items: List<PendingPeerFollowUp>,
        followUps: MutableList<PeerPushFollowUp>,
    ) {
        if (items.isEmpty()) return
        enqueueOutboxItems(items)
        for (item in items) {
            followUps.add { executeOutboxItemAndRemoveIfDone(item) }
        }
    }

    private fun isAllowedFromCoMember(bytes: ByteArray, now: Long): Boolean =
        PeerDriveMedia.isPacket(bytes) || PeerDriveAck.isPacket(bytes) || RoomHello.isPacket(bytes) ||
            runCatching { GroupSignal.decode(bytes, now / 1000) }.getOrNull()?.action == GroupSignal.Action.GROUP_TAP

    private fun completeLocalIdentityMigrationLocked(
        user: String,
        candidate: LegacyMigrationCandidate,
        legacy: AgreementKeyPair,
        current: AgreementKeyPair,
        now: Long,
        followUps: MutableList<PeerPushFollowUp>,
    ) {
        migrateLocalIdentity(candidate.targetPeer, fromLegacy = legacy, toCurrent = current)
        val routesToRevoke = LinkedHashSet<Pair<String, String>>()
        runCatching { PeerChannel(legacy, candidate.targetPeer) }.getOrNull()?.let { oldChannel ->
            routesToRevoke += oldChannel.incoming to oldChannel.owner
        }
        if (candidate.isAlias) {
            runCatching { PeerChannel(legacy, candidate.channelPeer) }.getOrNull()?.let { ch ->
                routesToRevoke += ch.incoming to ch.owner
            }
            runCatching { PeerChannel(current, candidate.channelPeer) }.getOrNull()?.let { ch ->
                routesToRevoke += ch.incoming to ch.owner
            }
            prefs.edit()
                .remove(legacyAliasPrefix(legacy) + candidate.channelPeer.web64())
                .remove(deferredOldRoutePrefix(legacy) + candidate.channelPeer.web64())
                .apply()
        }
        val token = CloudPushBridge.latestFcmToken
        val outboxItems = mutableListOf<PendingPeerFollowUp>()
        for ((oldRoute, oldOwner) in routesToRevoke) {
            if (token != null) {
                prefs.edit().remove("registered." + (token + oldRoute).fingerprint()).apply()
            }
            outboxItems += PendingPeerFollowUp(
                user = user,
                kind = PendingPeerFollowUp.Kind.REVOKE_ROUTE,
                createdAtMs = now,
                ownerKeyPub = current.publicKey.web64(),
                route = oldRoute,
                routeOwner = oldOwner,
            )
        }
        if (candidate.isAlias) {
            // Ensure (current, targetPeer).incoming is registered right away after dual-side convergence (F021).
            outboxItems += PendingPeerFollowUp(
                user = user,
                kind = PendingPeerFollowUp.Kind.REFRESH,
                createdAtMs = now,
                ownerKeyPub = current.publicKey.web64(),
            )
        }
        scheduleDurableFollowUps(outboxItems, followUps)
    }

    private fun revokeDeferredOldRoutesForTargetLocked(
        user: String,
        key: AgreementKeyPair,
        peerId: String,
        now: Long,
        followUps: MutableList<PeerPushFollowUp>,
    ) {
        val deferred = readDeferredOldRoutesForTarget(key, peerId)
        if (deferred.isEmpty()) return
        val editor = prefs.edit()
        val token = CloudPushBridge.latestFcmToken
        val outboxItems = mutableListOf<PendingPeerFollowUp>()
        for ((slot, oldPeer) in deferred) {
            editor.remove(slot)
            runCatching { PeerChannel(key, oldPeer) }.getOrNull()?.let { oldChannel ->
                if (token != null) {
                    editor.remove("registered." + (token + oldChannel.incoming).fingerprint())
                }
                outboxItems += PendingPeerFollowUp(
                    user = user,
                    kind = PendingPeerFollowUp.Kind.REVOKE_ROUTE,
                    createdAtMs = now,
                    ownerKeyPub = key.publicKey.web64(),
                    route = oldChannel.incoming,
                    routeOwner = oldChannel.owner,
                )
            }
        }
        check(editor.commit())
        scheduleDurableFollowUps(outboxItems, followUps)
    }

    @Synchronized
    internal fun receive(data: Map<String, String>): PeerPushReceiveResult {
        val user = uid() ?: return PeerPushReceiveResult()
        val route = data["route"] ?: return PeerPushReceiveResult()
        val box = data["box"] ?: return PeerPushReceiveResult()
        return rooms.receive(user, route, box, isLastTry = false) ?: receivePairwise(route, box)
    }

    /** [sender] is set when the box came in an envelope. */
    @Synchronized
    internal fun receivePairwise(route: String, box: String, sender: RoomSender? = null): PeerPushReceiveResult {
        val followUps = mutableListOf<PeerPushFollowUp>()
        fun result(handled: Boolean = false, mediaPeerId: String? = null, mediaId: String? = null) =
            PeerPushReceiveResult(handled, mediaPeerId, mediaId, followUps)
        val user = uid() ?: return result()
        val current = local(user) ?: return result()
        val legacy = legacyLocal(user)
        val identities = activeIdentities(user)
        for (key in identities) {
            if (redeemLink(user, key, route, box, followUps)) return result(handled = true)
        }
        val now = clockMs()
        val history = "received." + route.fingerprint()

        // Check incoming traffic on PeerChannel(current, peer) for any peer still under legacy
        // (plus simultaneous dual-side rotation aliases under legacy):
        // - FPK2 finishes migrating legacy -> current (F020, F021).
        // - Dual-side FPK1 on (current, oldPeer) migrates legacy -> current and schedules FPK2 on (current, newPeer) (F021).
        // - ANY other authenticated packet on (current, peer) proves peer already uses current (or re-paired/link-joined
        //   under current), so migrate legacy -> current, revoke oldChannel, and FALL THROUGH to process normally (F017, F020).
        // Not for envelopes: their sender read the new key on this phone's card, and its membership may still name the old one.
        if (legacy != null && sender == null) {
            for (candidate in legacyMigrationCandidates(legacy)) {
                val channel = runCatching { PeerChannel(current, candidate.channelPeer) }.getOrNull() ?: continue
                if (route != channel.incoming) continue
                val bytes = runCatching { channel.decrypt(box) }.getOrNull() ?: continue
                if (uid() != user) return result()
                if (PeerKeyRotate.isAck(bytes)) {
                    val ackId = runCatching { PeerKeyRotate.decodeAck(bytes, legacy.publicKey, now / 1000) }.getOrNull()
                        ?: continue
                    if (!recordReplayId(ackId.toString(), history, now)) return result()
                    completeLocalIdentityMigrationLocked(user, candidate, legacy, current, now, followUps)
                    FirebaseRuntime.safeLogInfo("PeerPush", "Completed graceful peer key rotation")
                    return result(handled = true)
                }
                if (candidate.isAlias) {
                    if (PeerKeyRotate.isRotate(bytes)) {
                        val rotate = runCatching {
                            PeerKeyRotate.decodeAndVerify(bytes, current, candidate.channelPeer, now / 1000)
                        }.getOrNull() ?: continue
                        if (!recordReplayId(rotate.id.toString(), history, now)) return result()
                        completeLocalIdentityMigrationLocked(user, candidate, legacy, current, now, followUps)
                        if (!rotate.newPublicKey.contentEquals(candidate.targetPeer)) {
                            migrateRemotePeer(oldPeer = candidate.targetPeer, newPeer = rotate.newPublicKey, localKey = current)
                            scheduleDurableFollowUps(
                                listOf(
                                    PendingPeerFollowUp(
                                        user = user,
                                        kind = PendingPeerFollowUp.Kind.TILE_RENAMES,
                                        createdAtMs = now,
                                        ownerKeyPub = current.publicKey.web64(),
                                    ),
                                ),
                                followUps,
                            )
                        }
                        if (runCatching { PeerChannel(current, rotate.newPublicKey) }.isSuccess) {
                            savePendingHandoff(current, candidate.channelPeer, rotate.newPublicKey, rotate.id)
                            scheduleDurableFollowUps(
                                listOf(
                                    PendingPeerFollowUp(
                                        user = user,
                                        kind = PendingPeerFollowUp.Kind.COMPLETE_HANDOFFS,
                                        createdAtMs = now,
                                        ownerKeyPub = current.publicKey.web64(),
                                    ),
                                ),
                                followUps,
                            )
                        }
                        FirebaseRuntime.safeLogInfo("PeerPush", "Completed simultaneous dual-side key rotation")
                        return result(handled = true)
                    }
                    // Any other authenticated packet on (current, oldPeer) proves peer has `current`.
                    completeLocalIdentityMigrationLocked(user, candidate, legacy, current, now, followUps)
                    continue
                }
                // Authenticated non-FPK2 packet on (current, peer): migrate legacy state into current
                // and fall through to the active-identities loop to process the payload normally (F017, F020).
                completeLocalIdentityMigrationLocked(user, candidate, legacy, current, now, followUps)
                break
            }
        }

        for (identity in identities) {
            for (sealer in if (sender == null) deliveryPeers(identity) else listOf(sender.sealer)) {
                val channel = runCatching { PeerChannel(identity, sealer) }.getOrNull() ?: continue
                if (route != channel.incoming) continue
                val bytes = runCatching { channel.decrypt(box) }.getOrNull() ?: return result()
                val key = sender?.local ?: identity
                val peer = sender?.peer ?: sealer
                val peerId = peer.web64()
                // Only the owner's key may change a membership. Other members can send flashes, receipts and group taps.
                val coMember = sender != null && deliveryPeers(key).none { it.contentEquals(peer) }
                if (coMember && !isAllowedFromCoMember(bytes, now)) return result()
                val edges = (rows(key) + rooms.coMembers(user, allRows(user))).filter { it.peer == peerId }

                if (RoomHello.isPacket(bytes)) {
                    val hello = runCatching { RoomHello.decode(bytes, now) }.getOrNull() ?: return result()
                    val room = rooms.roomWith(user, hello.group, peerId) ?: return result()
                    if (!recordReplayId("hello:${hello.id}", history, now)) return result()
                    scheduleDurableFollowUps(listOf(roomVisit(user, room.slot)), followUps)
                    return result(handled = true)
                }

                if (RoomOffer.isPacket(bytes)) {
                    val offer = runCatching { RoomOffer.decode(bytes, now) }.getOrNull() ?: return result()
                    if (edges.none { !it.owned && !it.coMember && it.group == offer.group && it.generation == offer.generation }) return result()
                    if (!recordReplayId("offer:${offer.id}", history, now)) return result()
                    val item = PendingPeerFollowUp(
                        user = user,
                        kind = PendingPeerFollowUp.Kind.ROOM_OFFER,
                        createdAtMs = now,
                        packet = bytes.web64(),
                    )
                    scheduleDurableFollowUps(listOf(item), followUps)
                    return result(handled = true)
                }

                // Authenticated inbound traffic on nextChannel confirms the rotating peer saw our FPK2;
                // revoke any deferred oldChannel now (F020).
                if (sender == null) revokeDeferredOldRoutesForTargetLocked(user, key, peerId, now, followUps)

                // Handle incoming FPK1 peer key rotation proposal seamlessly.
                if (PeerKeyRotate.isRotate(bytes)) {
                    val rotate = runCatching { PeerKeyRotate.decodeAndVerify(bytes, key, peer, now / 1000) }.getOrNull()
                        ?: return result()
                    if (uid() != user) return result()
                    if (!recordReplayId(rotate.id.toString(), history, now)) return result()
                    migrateRemotePeer(oldPeer = peer, newPeer = rotate.newPublicKey, localKey = key)
                    val outboxItems = mutableListOf(
                        PendingPeerFollowUp(
                            user = user,
                            kind = PendingPeerFollowUp.Kind.TILE_RENAMES,
                            createdAtMs = now,
                            ownerKeyPub = key.publicKey.web64(),
                        ),
                    )
                    if (runCatching { PeerChannel(key, rotate.newPublicKey) }.isSuccess) {
                        savePendingHandoff(key, peer, rotate.newPublicKey, rotate.id)
                        // Always schedule handoff completion (token acquired on demand inside follow-up; F085, F119).
                        outboxItems += PendingPeerFollowUp(
                            user = user,
                            kind = PendingPeerFollowUp.Kind.COMPLETE_HANDOFFS,
                            createdAtMs = now,
                            ownerKeyPub = key.publicKey.web64(),
                        )
                    }
                    scheduleDurableFollowUps(outboxItems, followUps)
                    FirebaseRuntime.safeLogInfo("PeerPush", "Migrated paired peer to rotated key")
                    return result(handled = true)
                }

                // Handle Drive peer protocol packets (`FPD0`, `FPD1`, `FPD2`, `FPD3`).
                if (PeerDriveInfo.isPacket(bytes)) {
                    val info = runCatching { PeerDriveInfo.decode(bytes, now / 1000) }.getOrNull()
                        ?: return result()
                    if (uid() != user) return result()
                    if (!recordReplayId("driveinfo:${info.id}", history, now)) return result()
                    if (info.displayName.isNotEmpty()) {
                        val profileKey = "profile.name.${key.publicKey.web64()}.$peerId"
                        if (prefs.getString(profileKey, null) != info.displayName) {
                            prefs.edit().putString(profileKey, info.displayName).apply()
                            groupChanges.update { it + 1 }
                        }
                    }

                    media.refresh()
                    FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer Drive info")
                    return result(handled = true)
                }

                if (PeerDriveMedia.isPacket(bytes)) {
                    val pointer = runCatching { PeerDriveMedia.decode(bytes, now) }.getOrNull()
                        ?: return result()
                    if (uid() != user) return result()
                    val matchingRow = edges.firstOrNull { pointer.matches(it, inbound = true) } ?: return result()
                    val mediaId = canonicalTransferId(pointer.id)
                    // Check alreadyReceived BEFORE recordReplayId so retried FPD1 pointers whose FPD2 ACK was lost
                    // still emit a paced duplicate FPD2 ACK instead of being silently dropped by replay protection (F080).
                    if (media.alreadyReceived(route, mediaId)) {
                        if (media.shouldSendDuplicateAck(route, "media", mediaId)) {
                            scheduleDurableFollowUps(
                                listOf(
                                    PendingPeerFollowUp(
                                        user = user,
                                        kind = PendingPeerFollowUp.Kind.MEDIA_ACK,
                                        createdAtMs = now,
                                        ownerKeyPub = key.publicKey.web64(),
                                        peerId = peerId,
                                        ackKindCode = PeerDriveAck.Kind.MEDIA.code,
                                        ackGroup = pointer.group,
                                        ackGeneration = pointer.generation,
                                        ackToOwner = !pointer.toOwner && !matchingRow.coMember,
                                        ackMediaId = mediaId,
                                        ackSentMs = now,
                                    ),
                                ),
                                followUps,
                            )
                        }
                        return result(handled = true)
                    }
                    if (!recordReplayId(mediaId, history, now)) return result()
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
                    return result(
                        handled = true,
                        mediaPeerId = peerId,
                        mediaId = mediaId,
                    )
                }

                if (PeerDriveAck.isPacket(bytes)) {
                    val ack = runCatching { PeerDriveAck.decode(bytes, now) }.getOrNull()
                        ?: return result()
                    if (uid() != user) return result()
                    if (edges.none { ack.matches(it, inbound = true) }) {
                        return result()
                    }
                    val ackId = canonicalTransferId(ack.id)
                    if (!recordReplayId("ack:${ack.kind.code}:$ackId", history, now)) return result()
                    // Schedule durable awaited follow-up instead of fire-and-forget launch (F075).
                    scheduleDurableFollowUps(
                        listOf(
                            PendingPeerFollowUp(
                                user = user,
                                kind = PendingPeerFollowUp.Kind.HANDLE_ACK,
                                createdAtMs = now,
                                ownerKeyPub = key.publicKey.web64(),
                                peerId = peerId,
                                ackKindCode = ack.kind.code,
                                ackGroup = ack.group,
                                ackGeneration = ack.generation,
                                ackToOwner = ack.toOwner,
                                ackMediaId = ackId,
                                ackSentMs = ack.sent,
                            ),
                        ),
                        followUps,
                    )
                    return result(handled = true)
                }

                if (PeerDriveSnapshot.isPacket(bytes)) {
                    val snapshot = runCatching { PeerDriveSnapshot.decode(bytes, now) }.getOrNull()
                        ?: return result()
                    if (uid() != user) return result()
                    if (rows(key).none { it.peer == peerId && snapshot.matches(it, inbound = true) }) {
                        return result()
                    }
                    val snapId = canonicalTransferId(snapshot.id)
                    val receiptId = "snap:$snapId"
                    if (media.alreadyReceived(route, receiptId)) {
                        if (media.shouldSendDuplicateAck(route, "snap", snapId)) {
                            val ackKind = if (snapshot.kind == PeerDriveSnapshot.PROFILE_KIND) {
                                PeerDriveAck.Kind.PROFILE
                            } else {
                                PeerDriveAck.Kind.ROSTER
                            }
                            scheduleDurableFollowUps(
                                listOf(
                                    PendingPeerFollowUp(
                                        user = user,
                                        kind = PendingPeerFollowUp.Kind.MEDIA_ACK,
                                        createdAtMs = now,
                                        ownerKeyPub = key.publicKey.web64(),
                                        peerId = peerId,
                                        ackKindCode = ackKind.code,
                                        ackGroup = snapshot.group,
                                        ackGeneration = snapshot.generation,
                                        ackToOwner = !snapshot.toOwner,
                                        ackMediaId = snapId,
                                        ackSentMs = now,
                                    ),
                                ),
                                followUps,
                            )
                        }
                        return result(handled = true)
                    }
                    if (!recordReplayId(receiptId, history, now)) return result()
                    media.enqueueIncomingSnapshot(user, peerId, route, snapshot)
                    // Schedule durable awaited follow-up so background FCM delivery completes snapshot fetch + ACK (F075).
                    scheduleDurableFollowUps(
                        listOf(
                            PendingPeerFollowUp(
                                user = user,
                                kind = PendingPeerFollowUp.Kind.SYNC_SNAPSHOTS,
                                createdAtMs = now,
                                ownerKeyPub = key.publicKey.web64(),
                                peerId = peerId,
                            ),
                        ),
                        followUps,
                    )
                    return result(handled = true)
                }

                val isGroupSignal = bytes.size >= 4 && ByteBuffer.wrap(bytes, 0, 4).int == 0x46504731 // "FPG1"
                val signal = if (isGroupSignal) {
                    runCatching { GroupSignal.decode(bytes, now / 1000) }.getOrNull() ?: return result()
                } else null
                val id = signal?.id?.toString()
                    ?: runCatching { channel.parseTap(bytes, now / 1000).id }.getOrNull()
                    ?: return result()
                if (uid() != user) return result()
                val isPaired = peers(key).any { it.contentEquals(peer) }
                if ((signal == null || signal.action == GroupSignal.Action.INVITE) && !isPaired) return result()

                val effect = if (signal != null) {
                    // Evaluate pure applyGroupSignal BEFORE burning signalId in replay history so
                    // out-of-order departures do not permanently poison PendingDepartureRecord retries (F172).
                    val previousRows = rows(key) + edges.filter { it.coMember }
                    val effect = applyGroupSignal(
                        rows = previousRows,
                        peer = peerId,
                        signal = signal,
                        now = now,
                        allowPreemptiveRemove = isPaired,
                    ) ?: return result()
                    if (!recordReplayId(id, history, now)) return result()
                    val room = effect.entry.takeIf { it.owned }?.let { rooms.room(user, it.group, owned = true) }
                    val outboxItems = if (room != null && signal.action == GroupSignal.Action.SEND_TAP) {
                        // Which members the sender did not reach itself is only known after reading the room.
                        listOf(
                            PendingPeerFollowUp(
                                user = user,
                                kind = PendingPeerFollowUp.Kind.ROOM_TAP,
                                createdAtMs = now,
                                row = effect.entry,
                            ),
                        )
                    } else {
                        // A phone whose card is in the room already has its membership confirmed.
                        val replies = effect.replies.filterNot { (target, action) ->
                            room != null && action == GroupSignal.Action.CONFIRM && rooms.reaches(user, target.peer, target.group)
                        }
                        replies.map { (target, action) ->
                            PendingPeerFollowUp(
                                user = user,
                                kind = PendingPeerFollowUp.Kind.GROUP_SIGNAL,
                                createdAtMs = now,
                                ownerKeyPub = key.publicKey.web64(),
                                row = target,
                                groupAction = action.name,
                            )
                        }
                    }
                    if (effect.entry !in previousRows) {
                        put(key, effect.entry, outboxFollowUps = outboxItems)
                    } else if (outboxItems.isNotEmpty()) {
                        enqueueOutboxItems(outboxItems)
                    }
                    for (item in outboxItems) {
                        followUps.add { executeOutboxItemAndRemoveIfDone(item) }
                    }
                    if (effect.entry.state == State.CLOSED) {
                        rooms.ended(user, effect.entry)
                        revokeRouteIfUnused(user, key, effect.entry.peer, followUps)
                        followUps.add { rooms.tidy(user) }
                    }
                    effect
                } else {
                    if (!recordReplayId(id, history, now)) return result()
                    null
                }

                val peerLabel = label(key, peer)
                val body = if (effect == null) {
                    "$peerLabel sent you a tap."
                } else {
                    effect.notificationBody(peerLabel) ?: return result(handled = true)
                }
                val title = effect?.entry?.title?.takeIf { it.isNotBlank() } ?: "Flashpaper"

                if (signal != null && signal.action.isMedia) {
                    // Legacy media hint from older app version; Drive-backed clients use FPD1 pointers.
                    media.refresh()
                    return result(handled = true)
                }

                // Group membership events go to CHANNEL_INVITES so they never distort the tap badge.
                if (signal != null && signal.action != GroupSignal.Action.SEND_TAP && signal.action != GroupSignal.Action.GROUP_TAP) {
                    notifications.showGroupEventNotification(
                        title = title,
                        body = body,
                        groupId = effect?.entry?.group,
                    )
                    FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer group event")
                    return result(handled = true)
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
                return result(handled = true)
            }

            // If FPK1 repeats on a deferred/pending oldChannel (because APNs/FCM dropped our prior silent FPK2),
            // re-emit FPK2 on nextChannel so the rotating peer recovers cleanly (F020, F021).
            val pendingPrefixes = listOf(
                deferredOldRoutePrefix(identity),
                "rotate.ack." + identity.publicKey.web64() + ".",
            )
            for (oldPrefix in pendingPrefixes) {
                for ((slot, value) in prefs.all) {
                    if (!slot.startsWith(oldPrefix) || value !is String) continue
                    val oldPeer = runCatching { Base64.getUrlDecoder().decode(slot.removePrefix(oldPrefix)) }.getOrNull()
                        ?.takeIf { PhonePairingIdentity.isValidPublicKey(it) } ?: continue
                    val oldChannel = runCatching { PeerChannel(identity, oldPeer) }.getOrNull() ?: continue
                    if (route != oldChannel.incoming) continue
                    val bytes = runCatching { oldChannel.decrypt(box) }.getOrNull() ?: continue
                    if (!PeerKeyRotate.isRotate(bytes)) continue
                    val rotate = runCatching { PeerKeyRotate.decodeAndVerify(bytes, identity, oldPeer, now / 1000) }.getOrNull()
                        ?: continue
                    if (uid() != user) return result()
                    if (!recordReplayId(rotate.id.toString(), history, now)) return result()
                    val mappedPeerId = value.substringBefore(' ')
                    val mappedPeer = runCatching { Base64.getUrlDecoder().decode(mappedPeerId) }.getOrNull()
                    if (mappedPeer != null && !rotate.newPublicKey.contentEquals(mappedPeer)) {
                        migrateRemotePeer(oldPeer = mappedPeer, newPeer = rotate.newPublicKey, localKey = identity)
                    }
                    if (runCatching { PeerChannel(identity, rotate.newPublicKey) }.isSuccess) {
                        savePendingHandoff(identity, oldPeer, rotate.newPublicKey, rotate.id)
                        scheduleDurableFollowUps(
                            listOf(
                                PendingPeerFollowUp(
                                    user = user,
                                    kind = PendingPeerFollowUp.Kind.COMPLETE_HANDOFFS,
                                    createdAtMs = now,
                                    ownerKeyPub = identity.publicKey.web64(),
                                ),
                            ),
                            followUps,
                        )
                    }
                    FirebaseRuntime.safeLogInfo("PeerPush", "Re-emitted FPK2 for repeated FPK1 on deferred old route")
                    return result(handled = true)
                }
            }
        }
        return result()
    }

    companion object {
        private const val ROUTE_REGISTRATION_INTERVAL_MS = 86_400_000L
        private const val KEY_ROTATION_RESEND_INTERVAL_MS = 21_600_000L
        private const val REPLAY_WINDOW_MS = 2 * 86_400_000L
        private const val MAX_CLOSED_PER_PEER = 32
        private const val MAX_PENDING_PEER_MEDIA = 128
        private const val MAX_FOLLOW_UP_OUTBOX = 256
        internal const val RATE_LIMIT_PAUSE_MS = 60_000L
        /** Below peerPush's 90 requests per caller per minute, leaving room for clock and retry slack. */
        internal const val REQUEST_BUDGET = 80
        internal const val REQUEST_WINDOW_MS = 60_000L
        private val PACED_SENDS = setOf("notify", "group")
        internal const val ACK_RETRY_WINDOW_MS = REPLAY_WINDOW_MS
        internal const val PENDING_REVOKE = "revoke.pending."
        internal const val ROTATE_ALIAS_PREFIX = "rotate.alias."
        internal const val ROTATE_OLD_PREFIX = "rotate.old."
        internal const val PENDING_LINK_JOIN = "link.join."
        private const val USED_LINK_ROUTE = "-"
        private const val MAX_HELD_ENVELOPES = 64
        private const val ROOM_ENVELOPE_WINDOW_MS = 86_400_000L
        private const val ROOM_JOIN_TIMEOUT_MS = 12_000L
        private const val GREETING_TIMEOUT_MS = 8_000L
        internal const val FOLLOW_UP_OUTBOX_KEY = "followups.outbox"
        internal val JOIN_RETRY_DELAYS_MS = listOf(1_500L, 2_500L, 4_000L)
    }
}

internal val PhoneMembership.cameraId: String
    get() = if (owned) group else "phone.$peer.$group"
