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
import com.google.firebase.auth.FirebaseAuth
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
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

/** Keep the HKDF labels, recipient salt and ChaChaPoly combined format in sync with PeerPush.swift. */
internal class PeerChannel(local: AgreementKeyPair, peer: ByteArray) {
    val incoming: String
    val destination: String
    val owner: String
    private val receivingKey: ByteArray
    val mediaSend: ByteArray
    val mediaReceive: ByteArray
    private val sendingKey: ByteArray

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
        .web64().also { require(it.length <= 256) }

    fun decrypt(box: String): ByteArray {
        require(box.length in 64..256)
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

class PeerPush internal constructor(
    internal val authState: StateFlow<AuthState>,
    context: Context,
    private val keyStore: SecretKeyStore,
    private val notifications: NotificationHelper,
    private val scope: CoroutineScope,
    private val ownedGroup: (String) -> FlashGroup?,
    onInbox: (String) -> Unit,
    private val httpClientProvider: (() -> OkHttpClient)? = null,
    private val uid: () -> String?,
) : PeerNotifications {
    internal val media = PhoneMedia(context, scope, this, uid, onInbox, httpClientProvider)

    internal fun channel(user: String, peer: String): PeerChannel {
        require(user == uid())
        return PeerChannel(requireNotNull(local(user)), Base64.getUrlDecoder().decode(peer))
    }

    internal suspend fun mediaPending(row: PhoneMembership, id: java.util.UUID, preview: FlashPreview) {
        val key = uid()?.let(::local) ?: return
        val action = if (row.owned) GroupSignal.Action.GROUP_MEDIA else GroupSignal.Action.SEND_MEDIA
        transmit(key, row, row.signal(action).copy(id = id, preview = preview))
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

    private fun label(key: AgreementKeyPair, phone: ByteArray): String {
        val suffix = MessageDigest.getInstance("SHA-256").digest(phone).take(4).joinToString("") { "%02X".format(it) }
        return prefs.getString("name." + key.publicKey.web64() + "." + phone.web64(), null) ?: "Phone $suffix"
    }

    override suspend fun contacts(): PairedContacts = withContext(Dispatchers.IO) {
        val key = uid()?.let(::local) ?: return@withContext PairedContacts()
        val names = peers(key).associate { it.web64() to label(key, it) }
        val prefix = "list." + key.publicKey.web64() + "."
        val lists = prefs.all.keys.filter { it.startsWith(prefix) }.associate { pref ->
            pref.removePrefix(prefix) to prefs.getStringSet(pref, emptySet()).orEmpty().intersect(names.keys)
        }.filterValues { it.isNotEmpty() }
        PairedContacts(names, lists)
    }

    override suspend fun saveList(name: String, selection: Set<String>) = withContext(Dispatchers.IO) {
        val key = uid()?.let(::local) ?: return@withContext
        val field = "list." + key.publicKey.web64() + "." + name
        if (selection.isEmpty()) prefs.edit().remove(field).apply()
        else {
            require(peers(key).map { it.web64() }.containsAll(selection))
            prefs.edit().putStringSet(field, selection.toSet()).apply()
        }
    }

    override suspend fun renamePhone(id: String, name: String) = withContext(Dispatchers.IO) {
        val key = uid()?.let(::local) ?: return@withContext
        require(peers(key).any { it.web64() == id })
        prefs.edit().putString("name." + key.publicKey.web64() + "." + id, name).apply()
    }

    override suspend fun unpair(id: String) = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext
        val key = local(user) ?: return@withContext
        val peer = peers(key).firstOrNull { it.web64() == id } ?: return@withContext
        val entry = Base64.getEncoder().encodeToString(key.publicKey) + "." + Base64.getEncoder().encodeToString(peer)
        val channel = PeerChannel(key, peer)
        val lists = contacts().lists
        synchronized(this@PeerPush) {
            check(pairs.edit().remove(entry).commit())
            membershipsCache = null
            store(key, rows(key).filterNot { it.peer == id })
        }
        prefs.edit().remove("name." + key.publicKey.web64() + "." + id).apply()
        for ((name, members) in lists) if (id in members) saveList(name, members - id)
        registration.withLock {
            CloudPushBridge.latestFcmToken?.let { prefs.edit().remove("registered." + (it + channel.incoming).fingerprint()).apply() }
            runCatching { post(user, mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)) }
                .onFailure { FirebaseRuntime.safeLogWarn("PeerPush", "Unpaired locally. Remote registration will expire.") }
        }
        Unit
    }

    private suspend fun post(user: String, fields: Map<String, String>) {
        val account = requireNotNull(FirebaseAuth.getInstance().currentUser)
        require(user == account.uid && user == uid())
        val auth = requireNotNull(account.getIdToken(false).await().token)
        val text = Json.encodeToString(fields)
        val request = Request.Builder()
            .url("https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")
            .header("Authorization", "Bearer $auth")
            .post(text.toRequestBody("application/json".toMediaType())).build()
        val statusCode = suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val code = response.use { it.code }
                    if (cont.isActive) cont.resume(code)
                }
            })
        }
        if (statusCode == 502) throw com.joeblau.flashpaper.core.model.ApplePushUnavailable()
        check(statusCode == 204) { "Push unavailable (HTTP $statusCode)" }
    }

    fun mediaForeground(active: Boolean) = media.foreground(active)

    override suspend fun refresh() = withContext(Dispatchers.IO) {
        membershipsCache = null
        groupChanges.update { it + 1 }
        media.refresh()
        registration.withLock {
            val token = CloudPushBridge.latestFcmToken ?: return@withLock
            val user = uid() ?: return@withLock
            val key = local(user) ?: return@withLock
            for (peer in deliveryPeers(key)) {
                if (user != uid() || token != CloudPushBridge.latestFcmToken) break
                try {
                    val channel = PeerChannel(key, peer)
                    val stamp = "registered." + (token + channel.incoming).fingerprint()
                    val now = System.currentTimeMillis()
                    if (prefs.getLong(stamp, 0) > now - 86400000) continue
                    post(user, mapOf("action" to "register", "token" to token, "route" to channel.incoming, "owner" to channel.owner))
                    prefs.edit().putLong(stamp, now).apply()
                    FirebaseRuntime.safeLogInfo("PeerPush", "Peer push route registered")
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    FirebaseRuntime.safeLogWarn("PeerPush", "Peer push registration deferred")
                }
            }
        }
    }

    override suspend fun sendTap(peer: ByteArray) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(local(user))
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
        val key = local(user) ?: return@withContext null
        runCatching {
            val bytes = rosterFile(key, row).readBytes()
            decodePhoneRoster(bytes.copyOfRange(8, bytes.size))
        }.getOrNull()?.takeIf { user == uid() }
    }

    internal fun storeRoster(user: String, row: PhoneMembership, sent: Long, payload: ByteArray) {
        if (row.owned || row.state != State.MEMBER || user != uid()) return
        if (runCatching { decodePhoneRoster(payload) }.isFailure) return
        val key = local(user) ?: return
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
        // even if the original invitation is older than 24 hours.
        val now = System.currentTimeMillis()
        val others = rows(key).filterNot {
            it.state == State.CLOSED && it.expired(now) ||
                it.group == entry.group && it.owned == entry.owned && it.peer == entry.peer
        }
        store(key, others + entry, consumedInvite)
    }

    // A read started between two joins must not publish an older snapshot after the second write.
    @Synchronized
    private fun loadMemberships(user: String): CachedMembershipsSnapshot? {
        if (user != uid()) return null
        membershipsCache?.takeIf { it.uid == user }?.let { return it }
        val key = local(user) ?: return null
        return CachedMembershipsSnapshot(user, rows(key), peers(key).map { it.web64() }.toSet())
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
        require(local(user)?.publicKey?.contentEquals(key.publicKey) == true)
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
        link.url
    }

    @Synchronized
    internal fun saveLink(link: PhoneGroupLink, credential: String, now: Long) {
        val prefix = linkPrefix(link.owner)
        val changes = prefs.edit()
        for ((slot, value) in prefs.all) {
            if (slot.startsWith(prefix) && runCatching { PhoneGroupLink.parse((value as String).substringBefore(' '), now) }.isFailure) {
                changes.remove(slot).remove("deferred." + slot)
            }
        }
        check(changes.putString(prefix + link.route, link.url + " " + credential).commit())
    }

    fun isPhoneLink(text: String) = text.startsWith(PhoneGroupLink.WEB) || text.startsWith(PhoneGroupLink.APP)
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
            runCatching { post(user, mapOf("action" to "revoke", "route" to route, "owner" to stored.substringAfter(' '))) }
        }
        notifications.showInboxNotification(listOf(entry.title), body = "A new member joined your group.")
        return true
    }

    override suspend fun invitePhone(group: FlashGroup, peer: String) = withContext(Dispatchers.IO) {
        val user = requireNotNull(uid())
        val key = requireNotNull(local(user))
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
        val key = requireNotNull(uid()?.let(::local))
        val waiting = synchronized(this@PeerPush) {
            require(!membership.owned && membership in rows(key))
            require(membership.state == State.JOINING ||
                (membership.state == State.INVITED && !membership.expired(System.currentTimeMillis())))
            membership.copy(state = State.JOINING).also { put(key, it) }
        }
        transmit(key, waiting, GroupSignal.Action.JOIN)
    }

    override suspend fun endMembership(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val key = requireNotNull(uid()?.let(::local))
        val closed = synchronized(this@PeerPush) {
            require(membership in rows(key))
            membership.copy(state = State.CLOSED).also { put(key, it) }
        }
        transmit(key, closed, if (closed.owned) GroupSignal.Action.REMOVE else GroupSignal.Action.LEAVE)
    }

    internal fun deleted(user: String, group: String) {
        if (user != uid()) return
        val key = local(user) ?: return
        val closed = synchronized(this) {
            val (affected, others) = rows(key).partition { it.owned && it.group == group && it.state != State.CLOSED }
            if (affected.isEmpty()) return
            val ended = affected.map { it.copy(state = State.CLOSED) }
            store(key, others + ended)
            ended
        }
        for (row in closed) scope.launch { runCatching { transmit(key, row, GroupSignal.Action.REMOVE) } }
    }

    override suspend fun tapGroup(membership: PhoneMembership) = withContext(Dispatchers.IO) {
        val key = requireNotNull(uid()?.let(::local))
        val all = rows(key)
        require(membership in all && membership.state == State.MEMBER)
        if (membership.owned) {
            val recipients = all.filter { it.group == membership.group && it.owned && it.state == State.MEMBER }
            var failed = 0
            for (row in recipients) {
                try { transmit(key, row, GroupSignal.Action.GROUP_TAP) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { failed++ }
            }
            check(failed == 0)
        } else transmit(key, membership, GroupSignal.Action.SEND_TAP)
    }

    @Synchronized
    internal fun receive(data: Map<String, String>) {
        val user = uid() ?: return
        val key = local(user) ?: return
        val route = data["route"] ?: return
        val box = data["box"] ?: return
        if (redeemLink(user, key, route, box)) return
        for (peer in deliveryPeers(key)) {
            val channel = runCatching { PeerChannel(key, peer) }.getOrNull() ?: continue
            if (route != channel.incoming) continue
            val bytes = runCatching { channel.decrypt(box) }.getOrNull() ?: return
            val now = System.currentTimeMillis()
            val signal = if (bytes.firstOrNull() == 'F'.code.toByte()) {
                runCatching { GroupSignal.decode(bytes, now / 1000) }.getOrNull() ?: return
            } else null
            val id = signal?.id?.toString() ?: runCatching { channel.parseTap(bytes, now / 1000).id }.getOrNull() ?: return
            if (uid() != user) return
            if ((signal == null || signal.action == GroupSignal.Action.INVITE) &&
                peers(key).none { it.contentEquals(peer) }) return
            val history = "received." + route.fingerprint()
            val ids = prefs.getString(history, "").orEmpty().split(",").filter(String::isNotEmpty)
            if (id in ids) return
            val effect = if (signal != null) {
                val effect = applyGroupSignal(rows(key), peer.web64(), signal, now) ?: return
                if (effect.entry !in rows(key)) put(key, effect.entry)
                for ((target, action) in effect.replies) scope.launch {
                    runCatching { transmit(key, target, action) }
                        .onFailure { FirebaseRuntime.safeLogWarn("PeerPush", "Group reply unavailable") }
                }
                effect
            } else null
            prefs.edit().putString(history, (ids + id).takeLast(256).joinToString(",")).apply()
            // The transfer can finish in the foreground before FCM delivers its hint.
            if (signal?.action?.isMedia == true && media.alreadyReceived(route, id)) return
            val peerLabel = label(key, peer)
            val body = if (effect == null) "$peerLabel sent you a tap." else effect.notificationBody(peerLabel) ?: return
            val title = effect?.entry?.title?.takeIf { it.isNotBlank() } ?: "Flashpaper"
            notifications.showInboxNotification(listOf(title), body = body)
            FirebaseRuntime.safeLogInfo("PeerPush", "Received authenticated peer push")
            return
        }
    }
}

internal val PhoneMembership.cameraId: String
    get() = if (owned) group else "phone.$peer.$group"
