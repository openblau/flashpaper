package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.senderDisplayName
import com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString

// Each independently sealed frame authenticates the complete transfer identity and offset.
// All integers are big endian. An ACK mirrors the data header with type 5 and no payload.
internal data class MediaFrame(
    val type: Int, val group: String, val generation: Long, val toOwner: Boolean,
    val id: UUID, val sent: Long, val size: Int, val offset: Int = 0,
) {
    val end get() = minOf(size, offset + CHUNK)
    val ack get() = copy(type = ACK)
    fun matches(row: PhoneMembership, inbound: Boolean) = row.group == group && row.generation == generation &&
        row.state == MEMBER && (row.owned == toOwner) == inbound

    // FPP1 uses an unmatched ACK for discovery. Older apps ignore it. Only a
    // requester that knows this protocol can receive a standalone profile frame.
    val isProfileRequest get() = type == ACK && id == PROFILE_ID && size == 1 && offset == 0

    val isProfile get() = type == PROFILE && id == PROFILE_ID && offset == 0 && size <= PROFILE_MAX
    val isRoster get() = type == ROSTER && id == PROFILE_ID && offset == 0 && size <= CHUNK && !toOwner
    val isRosterRequest get() = type == ACK && id == PROFILE_ID && size == 2 && offset == 0 && toOwner

    fun profileResponse(displayName: String?, jpeg: ByteArray?, now: Long): ByteArray {
        require(isProfileRequest)
        val name = FlashPreview.from(displayName, 1).sender.senderDisplayName().orEmpty().encodeToByteArray()
        val photo = jpeg?.takeIf { it.size <= 32_768 } ?: byteArrayOf()
        val body = byteArrayOf(name.size.toByte()) + name + photo
        return copy(type = 6, toOwner = !toOwner, sent = now, size = body.size).encode(body)
    }

    fun forwardingTargets(sender: PhoneMembership, members: List<PhoneMembership>): List<PhoneMembership> {
        if (!sender.owned || !matches(sender, true)) return emptyList()
        return members.filter {
            it.owned && it.peer != sender.peer && it.group == group && it.state == MEMBER && it.generation <= sent + DAY
        }
    }

    fun encode(payload: ByteArray = byteArrayOf()): ByteArray {
        val g = UUID.fromString(group)
        return ByteBuffer.allocate(HEADER + payload.size).put(type.toByte())
            .putLong(g.mostSignificantBits).putLong(g.leastSignificantBits).putLong(generation)
            .put(if (toOwner) 1 else 0).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
            .putLong(sent).putInt(size).putInt(offset).put(payload).array()
    }

    companion object {
        private val PROFILE_ID = UUID.fromString("46505031-0000-0000-0000-000000000000")
        const val ACK = 5
        const val PROFILE = 6
        const val ROSTER = 7
        const val PROFILE_MAX = 32_878
        const val HEADER = 58
        const val CHUNK = 131072
        const val MAX = 64 * 1024 * 1024
        const val DAY = 86_400_000L
        val extensions = listOf("", "jpg", "heic", "mp4", "mov")

        fun profileRequest(row: PhoneMembership, now: Long): MediaFrame {
            require(row.state == MEMBER)
            return MediaFrame(ACK, row.group, row.generation, !row.owned, PROFILE_ID, now, size = 1)
        }

        fun rosterRequest(row: PhoneMembership, now: Long): MediaFrame {
            require(!row.owned && row.state == MEMBER)
            return MediaFrame(ACK, row.group, row.generation, true, PROFILE_ID, now, size = 2)
        }

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis()): MediaFrame {
            require(data.size in HEADER..HEADER + CHUNK)
            val buf = ByteBuffer.wrap(data)
            val type = buf.get().toInt()
            val group = UUID(buf.long, buf.long).toString()
            val generation = buf.long
            val owner = buf.get().toInt()
            val frame = MediaFrame(type, group, generation, owner == 1, UUID(buf.long, buf.long), buf.long, buf.int, buf.int)
            require((type in 1..ACK || frame.isProfile || frame.isRoster) && owner in 0..1 &&
                frame.sent in now - DAY..now + DAY)
            require(frame.size in 1..MAX && frame.offset in 0 until frame.size && frame.offset % CHUNK == 0)
            require(buf.remaining() == if (type == ACK) 0 else frame.end - frame.offset)
            return frame
        }
    }
}

/**
 * Owner-side admission for member roster requests, matching PhoneMedia.swift: each group's request
 * time must advance, and one session answers at most one snapshot (up to 128 KiB) per 5 s (#85 C0124).
 */
internal class RosterRequestGate(private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lastRequestSent = mutableMapOf<String, Long>()
    private var lastAnswered: Long? = null

    fun admit(frame: MediaFrame): Boolean {
        if (!frame.isRosterRequest || frame.sent <= (lastRequestSent[frame.group] ?: 0L)) return false
        val now = elapsedMs()
        lastAnswered?.let { if (now - it < INTERVAL_MS) return false }
        lastRequestSent[frame.group] = frame.sent
        lastAnswered = now
        return true
    }

    companion object {
        const val INTERVAL_MS = 5_000L
    }
}

internal typealias PeerMediaConnector = suspend (user: String, peer: String, channel: PeerChannel, idleShutdownMs: Long?) -> Unit

internal class PhoneMedia(
    private val context: Context,
    private val scope: CoroutineScope,
    private val push: PeerPush,
    private val uid: () -> String?,
    private val onInbox: (String) -> Unit,
    private val httpClientProvider: (() -> OkHttpClient)? = null,
    private val backgroundConnector: PeerMediaConnector? = null,
) {
    private val root = File(context.noBackupFilesDir, "peer-media")
    private val files = context.filesDir
    private val history = context.getSharedPreferences("peer_media_receipts", Context.MODE_PRIVATE)
    private val http: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        (httpClientProvider?.invoke() ?: OkHttpClient()).newBuilder()
            .followRedirects(false)
            .pingInterval(40, TimeUnit.SECONDS)
            .build()
    }
    private val sessions = mutableMapOf<String, Job>()
    private val connectionLocks = ConcurrentHashMap<String, Mutex>()
    private val outboundSignals = ConcurrentHashMap<String, Channel<Unit>>()
    private val eventsByPeer = ConcurrentHashMap<String, Channel<Any>>()
    private val enqueueMutex = Mutex()
    private val backgroundWaiterLock = Any()
    private val backgroundWaiters = mutableMapOf<TransferKey, MutableSet<CompletableDeferred<Unit>>>()

    /** Test seam: runs after chunks are staged and before memberships are rechecked for commit. */
    @Volatile
    internal var beforeEnqueueCommit: (suspend () -> Unit)? = null

    private data class TransferKey(val route: String, val mediaId: String)

    @Volatile
    private var active = false

    // Offline members get a new snapshot on the next profile handshake.
    fun requestRoster(row: PhoneMembership) {
        if (!row.owned && row.state == MEMBER) eventsByPeer[row.peer]?.trySend(row)
    }

    @Synchronized fun reset() {
        sessions.values.forEach { it.cancel() }
        sessions.clear()
        root.deleteRecursively()
        history.edit().clear().commit()
    }

    @Synchronized fun foreground(value: Boolean) {
        active = value
        if (!value) {
            sessions.values.forEach { it.cancel() }
            sessions.clear()
        } else refresh()
    }

    @Synchronized fun stop() {
        sessions.values.forEach { it.cancel() }
        sessions.clear()
    }

    @Synchronized
    fun onAccountTransition() {
        sessions.values.forEach { it.cancel() }
        sessions.clear()
        outboundSignals.values.forEach { it.close() }
        outboundSignals.clear()
        eventsByPeer.values.forEach { it.close() }
        eventsByPeer.clear()
        val waiters = synchronized(backgroundWaiterLock) {
            backgroundWaiters.values.flatMap { it.toList() }.also { backgroundWaiters.clear() }
        }
        waiters.forEach { it.cancel() }
    }

    @Synchronized
    fun deleteAccountTransferData(routes: Set<String>) {
        onAccountTransition()
        val editor = history.edit()
        for (route in routes) {
            val directory = File(root, route)
            if (directory.exists() && !directory.deleteRecursively()) {
                throw java.io.IOException("Unable to delete account peer media.")
            }
            editor.remove("ids.$route").remove(route).remove("updated.$route")
        }
        check(editor.commit()) { "Unable to delete account peer transfer receipts." }
    }

    fun refresh() {
        pruneRouteMetadata(System.currentTimeMillis())
        scope.launch(Dispatchers.IO) {
            val user = uid()
            val revision = push.groupChanges.value
            val members = if (user != null) push.memberships().filter { it.state == MEMBER } else emptyList()
            val routes = members.distinctBy { it.peer }.mapNotNull { row ->
                runCatching { push.channel(requireNotNull(user), row.peer).incoming to row }.getOrNull()
            }.toMap()
            synchronized(this@PhoneMedia) {
                if (!active || user != uid() || revision != push.groupChanges.value) return@launch
                for (route in sessions.keys - routes.keys) sessions.remove(route)?.cancel()
                for ((route, row) in routes) {
                    if (sessions[route]?.isActive == true) continue
                    sessions[route] = scope.launch(Dispatchers.IO) {
                        while (isActive && uid() == user) {
                            try { connect(requireNotNull(user), row.peer, push.channel(user, row.peer)) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { FirebaseRuntime.safeLogWarn("PeerMedia", "Transfer deferred") }
                            delay(15000)
                        }
                    }
                }
            }
            pruneExpiredTransfers()
        }
    }

    internal fun retireRoute(route: String) {
        synchronized(this) {
            sessions.remove(route)?.cancel()
        }
        // Like retireChannel: an obsolete route keeps no receipts once its last membership closes.
        synchronized(history) {
            history.edit().remove("ids.$route").remove(route).remove("updated.$route").commit()
        }
        withRouteLock(route) { File(root, route).deleteRecursively() }
    }

    /**
     * Runs [block] while holding the route's connection lock so a live session never streams
     * from a queue that is being rewritten or deleted (#85 C0121/C0129). Runs inline when the
     * route is idle, otherwise after the cancelled session releases the lock.
     */
    private fun withRouteLock(route: String, block: () -> Unit) {
        val lock = connectionLocks.computeIfAbsent(route) { Mutex() }
        if (lock.tryLock()) {
            try { block() } finally { lock.unlock() }
        } else {
            scope.launch(Dispatchers.IO) { lock.withLock { block() } }
        }
    }

    internal fun pruneExpiredTransfers(now: Long = System.currentTimeMillis()) {
        val activeRoutes = synchronized(this) {
            sessions.filterValues { it.isActive }.keys.toSet()
        } + connectionLocks.filterValues { it.isLocked }.keys
        root.listFiles().orEmpty().forEach { dir ->
            if (dir.name in activeRoutes) return@forEach
            dir.listFiles().orEmpty().forEach { item ->
                val stamp = item.lastModified()
                if (stamp > now) {
                    // Written while the clock ran ahead (matches Apple's MediaFiles.prune). Restart
                    // the day from now instead of keeping the item until real time reaches the stamp.
                    item.setLastModified(now)
                } else if (stamp < now - MediaFrame.DAY) {
                    item.deleteRecursively()
                }
            }
        }
    }

    private fun readOrderedReceipts(route: String): LinkedHashSet<String> {
        val ordered = LinkedHashSet<String>()
        val csv = history.getString("ids.$route", null)
        if (!csv.isNullOrEmpty()) {
            csv.split(",").filterTo(ordered) { it.isNotEmpty() }
        }
        // Migrate any legacy unordered StringSet receipts on read.
        runCatching { history.getStringSet(route, null) }.getOrNull()?.let { legacy ->
            ordered.addAll(legacy)
        }
        return ordered
    }

    fun alreadyReceived(route: String, id: String): Boolean = id in readOrderedReceipts(route)

    /** Unpair and legacy retirement share retireRoute's session cancellation and lock (#85 C0129). */
    internal fun retireChannel(channel: PeerChannel) {
        synchronized(history) {
            history.edit().remove("ids.${channel.incoming}").remove(channel.incoming)
                .remove("updated.${channel.incoming}").commit()
        }
        retireRoute(channel.incoming)
        refresh()
    }

    internal fun migrateChannel(old: PeerChannel, new: PeerChannel) {
        if (old.incoming == new.incoming) return
        synchronized(this) { sessions.remove(old.incoming)?.cancel() }
        withRouteLock(old.incoming) { migrateChannelLocked(old, new) }
        refresh()
    }

    private fun migrateChannelLocked(old: PeerChannel, new: PeerChannel) {
        runCatching { migrateQueuedMedia(File(root, old.incoming), File(root, new.incoming), old, new) }
        synchronized(history) {
            val migrated = LinkedHashSet<String>()
            migrated.addAll(readOrderedReceipts(old.incoming))
            migrated.addAll(readOrderedReceipts(new.incoming))
            val change = history.edit()
                .putString("ids.${new.incoming}", migrated.toList().takeLast(2048).joinToString(","))
                .remove("ids.${old.incoming}").remove(old.incoming)
            val updated = history.getLong("updated.${old.incoming}", 0L)
            if (updated > history.getLong("updated.${new.incoming}", 0L)) {
                change.putLong("updated.${new.incoming}", updated)
            }
            change.remove("updated.${old.incoming}").commit()
        }
    }

    internal fun pruneRouteMetadata(now: Long) {
        synchronized(history) {
            val changes = history.edit()
            val all = history.all
            for ((key, value) in all) {
                if (key.startsWith("updated.") && value is Long && value < now - 2 * MediaFrame.DAY) {
                    val route = key.removePrefix("updated.")
                    changes.remove(key).remove("ids.$route").remove(route)
                } else if (key.startsWith("ids.") || value is Set<*>) {
                    // Histories written before route stamps existed start their retention now (#85 C0141).
                    val route = if (key.startsWith("ids.")) key.removePrefix("ids.") else key
                    if ("updated.$route" !in all) changes.putLong("updated.$route", now)
                }
            }
            changes.apply()
        }
    }

    /**
     * Runs a bounded background transfer burst when woken by an incoming `peer_sync_v1` media push
     * so the photo/video downloads immediately while the sender's phone is still online.
     * Returns `true` when the expected media (or an idle drain) completed.
     */
    internal fun installBackgroundWaiter(route: String, mediaId: String): CompletableDeferred<Unit>? =
        synchronized(backgroundWaiterLock) {
            if (alreadyReceived(route, mediaId)) return@synchronized null
            val key = TransferKey(route, mediaId)
            val waiter = CompletableDeferred<Unit>()
            backgroundWaiters.getOrPut(key) { mutableSetOf() }.add(waiter)
            waiter
        }

    private fun removeBackgroundWaiter(key: TransferKey, waiter: CompletableDeferred<Unit>) {
        synchronized(backgroundWaiterLock) {
            val waiters = backgroundWaiters[key] ?: return@synchronized
            waiters.remove(waiter)
            if (waiters.isEmpty()) backgroundWaiters.remove(key)
        }
    }

    internal fun completeBackgroundWaiters(route: String, mediaId: String) {
        val waiters = synchronized(backgroundWaiterLock) {
            backgroundWaiters.remove(TransferKey(route, mediaId))?.toList().orEmpty()
        }
        waiters.forEach { it.complete(Unit) }
    }

    suspend fun syncInBackground(
        peerId: String?,
        expectedMediaId: String? = null,
        timeoutMs: Long = 15_000L,
    ): Boolean = withContext(Dispatchers.IO) {
        val user = uid() ?: return@withContext false
        val members = push.memberships().filter { it.state == MEMBER }
        val targetPeers = if (!peerId.isNullOrBlank()) {
            members.filter { it.peer == peerId }.map { it.peer }.distinct()
        } else {
            members.map { it.peer }.distinct()
        }
        if (targetPeers.isEmpty()) return@withContext false

        val channels = targetPeers.mapNotNull { peer ->
            runCatching { peer to push.channel(user, peer) }.getOrNull()
        }
        if (channels.isEmpty()) return@withContext false

        val registrations = if (expectedMediaId == null) {
            emptyList()
        } else {
            channels.map { (_, channel) ->
                val key = TransferKey(channel.incoming, expectedMediaId)
                key to installBackgroundWaiter(channel.incoming, expectedMediaId)
            }
        }
        val waiters = registrations.mapNotNull { (key, waiter) -> waiter?.let { key to it } }
        try {
            if (expectedMediaId != null && registrations.any { it.second == null }) {
                return@withContext true
            }
            if (active) {
                refresh()
                if (expectedMediaId != null) {
                    return@withContext withTimeoutOrNull(timeoutMs) {
                        select<Unit> {
                            waiters.forEach { (_, waiter) -> waiter.onAwait { } }
                        }
                        true
                    } ?: false
                }
                // Without a media ID, fall through and wait for actual transfer activity.
            }

            val failedConnections = AtomicInteger(0)
            val foreground = active
            withTimeoutOrNull(timeoutMs) {
                coroutineScope {
                    val jobs = channels.map { (peer, channel) ->
                        launch {
                            runCatching {
                                if (backgroundConnector != null) {
                                    // Injected connectors share the per-route relay session limit (C0335).
                                    withRouteSession(channel.incoming) {
                                        backgroundConnector(user, peer, channel, BACKGROUND_IDLE_SHUTDOWN_MS)
                                    }
                                } else if (foreground) {
                                    // A live foreground session holds the route and is already
                                    // transferring; waiting for its lock would only time out.
                                    connectIfRouteIdle(user, peer, channel, BACKGROUND_IDLE_SHUTDOWN_MS)
                                } else {
                                    connect(
                                        user = user,
                                        peer = peer,
                                        channel = channel,
                                        idleShutdownMs = BACKGROUND_IDLE_SHUTDOWN_MS,
                                    )
                                }
                            }.onFailure { failedConnections.incrementAndGet() }
                        }
                    }
                    if (waiters.isNotEmpty()) {
                        select<Unit> {
                            waiters.forEach { (_, waiter) -> waiter.onAwait { } }
                        }
                        delay(200L)
                        jobs.forEach { it.cancel() }
                    } else {
                        jobs.joinAll()
                    }
                }
                waiters.isNotEmpty() || failedConnections.get() == 0
            } ?: false
        } finally {
            waiters.forEach { (key, waiter) -> removeBackgroundWaiter(key, waiter) }
        }
    }

    suspend fun enqueue(
        bytes: ByteArray,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID = UUID.randomUUID(),
        sent: Long = System.currentTimeMillis(),
        sender: String? = null,
    ) = enqueuePayload(bytes.size, type, targets, id, sent, sender) { offset, length ->
        bytes.copyOfRange(offset, offset + length)
    }

    internal suspend fun enqueue(
        file: File,
        size: Int,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID,
        sent: Long,
        sender: String? = null,
        source: PhoneMembership? = null,
    ) {
        require(file.isFile && file.length() == size.toLong())
        java.io.RandomAccessFile(file, "r").use { input ->
            enqueuePayload(size, type, targets, id, sent, sender, source) { offset, length ->
                val bytes = ByteArray(length)
                input.seek(offset.toLong())
                input.readFully(bytes)
                bytes
            }
        }
    }

    private suspend fun enqueuePayload(
        size: Int,
        type: Int,
        targets: List<PhoneMembership>,
        id: UUID,
        sent: Long,
        sender: String?,
        source: PhoneMembership? = null,
        readChunk: (offset: Int, length: Int) -> ByteArray,
    ) = withContext(Dispatchers.IO) {
        require(size in 1..MediaFrame.MAX && type in 1..4)
        val user = requireNotNull(uid())
        // A forwarded transfer also needs its sender's membership to stay current (C0341).
        fun current(rows: List<PhoneMembership>) =
            targets.all { it.state == MEMBER && it in rows } && (source == null || source in rows)
        val (queuedTargets, touchedRoutes) = enqueueMutex.withLock {
            require(current(push.memberships()))
            val staged = mutableListOf<Pair<File, File>>()
            val queued = mutableListOf<PhoneMembership>()
            val touched = HashSet<String>(targets.size)
            try {
                for (row in targets) {
                    val channel = push.channel(user, row.peer)
                    touched.add(channel.incoming)
                    val directory = File(root, channel.incoming)
                    val final = File(directory, id.toString())
                    if (final.exists()) continue
                    val tmp = File(directory, "." + UUID.randomUUID())
                    check(tmp.mkdirs())
                    staged.add(tmp to final)
                    for (offset in 0 until size step MediaFrame.CHUNK) {
                        val header = MediaFrame(type, row.group, row.generation, !row.owned, id, sent, size, offset)
                        val plain = header.encode(readChunk(offset, header.end - offset))
                        File(tmp, offset.toString()).writeBytes(PublicKeyCryptography.sealSymmetric(plain, channel.mediaSend))
                    }
                    queued.add(row)
                }
                beforeEnqueueCommit?.invoke()
                check(user == uid() && current(push.memberships()))
                for ((tmp, final) in staged) check(tmp.renameTo(final))
            } finally {
                staged.forEach { it.first.deleteRecursively() }
            }
            queued to touched
        }
        for (route in touchedRoutes) {
            outboundSignals[route]?.trySend(Unit)
        }
        refresh()
        val preview = FlashPreview.from(sender, type)
        coroutineScope {
            queuedTargets.map { row ->
                launch(Dispatchers.IO) { runCatching { push.mediaPending(row, id, preview) } }
            }.joinAll()
        }
        Unit
    }

    // A live connection can predate both join confirmation and a profile edit.
    // Watch the exact invited generation and recheck it after loading the image.
    private suspend fun sendProfileUpdates(
        user: String, peer: String, channel: PeerChannel, socket: WebSocket, request: MediaFrame,
    ) {
        suspend fun authorized() = user == uid() && push.memberships().any {
            it.peer == peer && request.matches(it, inbound = true)
        }
        push.authState.combine(push.groupChanges) { state, _ ->
            (state as? AuthState.SignedIn)?.takeIf {
                !it.needsProfileSetup && it.user.uid == user && authorized()
            }?.user
        }.distinctUntilChanged().collectLatest { profile ->
            if (profile == null) return@collectLatest
            val photo = runCatching { profile.profileJPEG(context) }.getOrNull()
            currentCoroutineContext().ensureActive()
            val bytes = request.profileResponse(profile.displayName, photo, System.currentTimeMillis())
            if (authorized()) {
                socket.send(PublicKeyCryptography.sealSymmetric(bytes, channel.mediaSend).toByteString())
            }
        }
    }

    internal suspend fun withRouteSession(route: String, block: suspend () -> Unit) =
        connectionLocks.computeIfAbsent(route) { Mutex() }.withLock { block() }

    private suspend fun connect(
        user: String,
        peer: String,
        channel: PeerChannel,
        idleShutdownMs: Long? = null,
    ) = withRouteSession(channel.incoming) {
        if (user != uid()) return@withRouteSession
        connectSession(user, peer, channel, idleShutdownMs)
    }

    /** Runs a bounded session only when no other session holds the route; otherwise returns at once. */
    private suspend fun connectIfRouteIdle(user: String, peer: String, channel: PeerChannel, idleShutdownMs: Long) {
        val lock = connectionLocks.computeIfAbsent(channel.incoming) { Mutex() }
        if (!lock.tryLock()) return
        try {
            if (user == uid()) connectSession(user, peer, channel, idleShutdownMs)
        } finally {
            lock.unlock()
        }
    }

    private suspend fun connectSession(
        user: String,
        peer: String,
        channel: PeerChannel,
        idleShutdownMs: Long?,
    ) = coroutineScope {
        val ticket = push.requestStreamTicket(user, channel)
        val request = Request.Builder().url("wss://flashpaper-live.smelt-cash.workers.dev/v1")
            .header("X-Stream-Ticket", ticket).build()
        val events = Channel<Any>(8)
        val socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!events.trySend(text).isSuccess) webSocket.cancel()
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size !in 86..262272 || !events.trySend(bytes).isSuccess) webSocket.cancel()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { events.close() }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { events.close() }
        })
        val outboundSignal = Channel<Unit>(Channel.CONFLATED)
        outboundSignals[channel.incoming] = outboundSignal
        val directory = File(root, channel.incoming)
        val partial = File(directory, ".incoming-" + UUID.randomUUID())
        var receiving: MediaFrame? = null
        var pending: MediaFrame? = null
        var cursor: MediaFrame? = null
        var ready = false
        var checkOutbound = false
        var deadline = 0L
        // Key store reads can block on hardware. Re-read when membership changes and
        // always revalidate the current identity before committing a completed file.
        var revision = push.groupChanges.value
        var roster = push.memberships()
        suspend fun members(): List<PhoneMembership> {
            val current = push.groupChanges.value
            if (current != revision) {
                roster = push.memberships()
                revision = current
            }
            return roster
        }
        val profiles = mutableMapOf<Pair<String, Boolean>, Job>()
        val requestedProfiles = mutableMapOf<Pair<String, Boolean>, Long>()
        val rosterGate = RosterRequestGate()
        fun stopProfiles() {
            profiles.values.forEach { it.cancel() }
            profiles.clear()
        }
        val receipts = readOrderedReceipts(channel.incoming)
        eventsByPeer[peer] = events
        try {
            while (currentCoroutineContext().isActive && uid() == user) {
                if (ready && pending == null && (cursor != null || checkOutbound)) {
                    val next = cursor
                    val dir = if (next != null) {
                        File(directory, next.id.toString())
                    } else {
                        directory.listFiles()
                            ?.filter { it.isDirectory && !it.name.startsWith(".") }
                            ?.minByOrNull { it.lastModified() }
                    }
                    if (dir == null) {
                        checkOutbound = false
                    } else {
                        val box = File(dir, (next?.offset ?: 0).toString()).readBytes()
                        val frame = runCatching {
                            MediaFrame.decode(PublicKeyCryptography.openSymmetric(box, channel.mediaSend))
                        }.getOrNull()
                        if (frame == null || (next != null && frame != next) || frame.id.toString() != dir.name ||
                            members().none { it.peer == peer && frame.matches(it, false) }
                        ) {
                            dir.deleteRecursively()
                            cursor = null
                            checkOutbound = true
                            continue
                        }
                        check(socket.send(box.toByteString()))
                        pending = frame
                        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    }
                }

                var event: Any? = null
                var closed = false
                if (pending != null) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0L)
                    val received = withTimeoutOrNull(remainingMs) { events.receiveCatching() }
                    if (received == null) {
                        check(System.nanoTime() < deadline)
                        continue
                    }
                    if (received.isClosed) break
                    event = received.getOrNull()
                } else if (ready) {
                    val selectResult = if (idleShutdownMs != null && receiving == null) {
                        withTimeoutOrNull(idleShutdownMs) {
                            select<Unit> {
                                events.onReceiveCatching { result ->
                                    if (result.isClosed) {
                                        closed = true
                                    } else {
                                        event = result.getOrNull()
                                    }
                                }
                                outboundSignal.onReceive {
                                    checkOutbound = true
                                }
                            }
                            true
                        }
                    } else {
                        select<Unit> {
                            events.onReceiveCatching { result ->
                                if (result.isClosed) {
                                    closed = true
                                } else {
                                    event = result.getOrNull()
                                }
                            }
                            outboundSignal.onReceive {
                                checkOutbound = true
                            }
                        }
                        true
                    }
                    if (selectResult == null || closed) break
                } else {
                    val received = events.receiveCatching()
                    if (received.isClosed) break
                    event = received.getOrNull()
                }

                when (val data = event) {
                    is PhoneMembership -> {
                        if (!ready || data.peer != peer || data.owned || data !in members() || user != uid()) continue
                        val frame = MediaFrame.rosterRequest(data, System.currentTimeMillis())
                        check(socket.send(PublicKeyCryptography.sealSymmetric(frame.encode(), channel.mediaSend).toByteString()))
                    }
                    "ready", "wait" -> {
                        stopProfiles()
                        ready = data == "ready"
                        checkOutbound = ready
                        pending = null
                        cursor = null
                        receiving = null
                        partial.delete()
                        requestedProfiles.clear()
                        if (ready) {
                            for (row in members().filter { it.peer == peer }) {
                                val request = MediaFrame.profileRequest(row, System.currentTimeMillis())
                                val bytes = PublicKeyCryptography.sealSymmetric(request.encode(), channel.mediaSend)
                                check(socket.send(bytes.toByteString()))
                                requestedProfiles[row.group to request.toOwner] = row.generation
                            }
                        }
                    }
                    is ByteString -> {
                        val plain = PublicKeyCryptography.openSymmetric(data.toByteArray(), channel.mediaReceive)
                        if (plain.firstOrNull()?.toInt() == MediaFrame.ROSTER) {
                            val frame = runCatching { MediaFrame.decode(plain) }.getOrNull() ?: continue
                            if (!ready || requestedProfiles[frame.group to !frame.toOwner] != frame.generation) continue
                            val owner = members().singleOrNull { it.peer == peer && frame.matches(it, true) } ?: continue
                            push.storeRoster(user, owner, frame.sent, plain.copyOfRange(MediaFrame.HEADER, plain.size))
                            continue
                        }
                        val frame = MediaFrame.decode(plain)
                        if (frame.isProfile) {
                            val key = frame.group to !frame.toOwner
                            // Authenticated arrival order wins; sender clocks can roll back (C0343).
                            if (!ready || requestedProfiles[key] != frame.generation) continue
                            val row = members().singleOrNull { it.peer == peer && frame.matches(it, true) } ?: continue
                            val profile = decodePeerProfile(plain.copyOfRange(MediaFrame.HEADER, plain.size), frame.sent) ?: continue
                            push.storePeerProfile(user, row, profile)
                        } else if (frame.isRosterRequest) {
                            if (!ready) continue
                            val owner = members().singleOrNull { it.peer == peer && frame.matches(it, true) } ?: continue
                            if (!rosterGate.admit(frame)) continue
                            val payload = push.rosterSnapshot(user, owner) ?: continue
                            val response = MediaFrame(MediaFrame.ROSTER, frame.group, frame.generation, false,
                                frame.id, System.currentTimeMillis(), payload.size)
                            check(socket.send(PublicKeyCryptography.sealSymmetric(response.encode(payload), channel.mediaSend).toByteString()))
                        } else if (frame.isProfileRequest) {
                            if (!ready || members().none {
                                it.peer == peer && it.group == frame.group && it.generation == frame.generation &&
                                    it.owned == frame.toOwner && it.state == MEMBER
                            }) continue
                            val key = frame.group to frame.toOwner
                            profiles.remove(key)?.cancel()
                            profiles[key] = launch {
                                try { sendProfileUpdates(user, peer, channel, socket, frame) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { FirebaseRuntime.safeLogWarn("PeerMedia", "Profile deferred") }
                            }
                        } else if (frame.type == MediaFrame.ACK) {
                            val sent = pending ?: continue
                            if (frame != sent.ack) continue
                            if (sent.end == sent.size) {
                                File(directory, sent.id.toString()).deleteRecursively()
                                checkOutbound = true
                            }
                            cursor = if (sent.end == sent.size) null else sent.copy(offset = sent.end)
                            pending = null
                        } else {
                            val members = members()
                            val owner = members.singleOrNull { it.peer == peer && frame.matches(it, true) } ?: continue
                            if (frame.id.toString() !in receipts) {
                                directory.mkdirs()
                                if (frame.offset == 0) {
                                    partial.delete()
                                    receiving = frame
                                }
                                require(receiving == frame && partial.length() == frame.offset.toLong())
                                partial.appendBytes(plain.copyOfRange(MediaFrame.HEADER, plain.size))
                                receiving = frame.copy(offset = frame.end)
                                if (frame.end == frame.size) {
                                    val others = frame.forwardingTargets(owner, members)
                                    if (others.isNotEmpty()) {
                                        check(user == uid() && owner in push.memberships())
                                        // Never trust unverified EXIF author strings when forwarding notifications;
                                        // use only the owner's local peer label if assigned.
                                        val verifiedSender = push.labelForPeer(user, peer)
                                        enqueue(
                                            file = partial,
                                            size = frame.size,
                                            type = frame.type,
                                            targets = others,
                                            id = frame.id,
                                            sent = frame.sent,
                                            sender = verifiedSender,
                                            source = owner,
                                        )
                                    }
                                    check(user == uid() && owner in push.memberships())
                                    val inbox = MediaStoragePaths.inboxDirectory(files, user).apply { mkdirs() }
                                    val name = MediaStoragePaths.sortableTimestampUuid() + "." + MediaFrame.extensions[frame.type]
                                    check(partial.renameTo(File(inbox, name)))
                                    receipts.add(frame.id.toString())
                                    val trimmed = receipts.toList().takeLast(2048)
                                    receipts.clear()
                                    receipts.addAll(trimmed)
                                    history.edit()
                                        .putString("ids.${channel.incoming}", trimmed.joinToString(","))
                                        .putLong("updated.${channel.incoming}", System.currentTimeMillis())
                                        .remove(channel.incoming)
                                        .commit()
                                    val wasPending = push.markPendingPeerMediaResolved(
                                        user = user,
                                        mediaId = frame.id.toString(),
                                        route = channel.incoming,
                                    )
                                    onInbox(user)
                                    push.notifyNotificationsChanged(user, alertNewArrival = !wasPending)
                                    receiving = null
                                }
                            }
                            check(socket.send(PublicKeyCryptography.sealSymmetric(frame.ack.encode(), channel.mediaSend).toByteString()))
                            if (frame.end == frame.size) {
                                completeBackgroundWaiters(channel.incoming, frame.id.toString())
                            }
                        }
                    }
                }
            }
        } finally {
            stopProfiles()
            eventsByPeer.remove(peer, events)
            outboundSignals.remove(channel.incoming, outboundSignal)
            outboundSignal.close()
            partial.delete()
            events.close()
            socket.cancel()
        }
    }

    companion object {
        private const val BACKGROUND_IDLE_SHUTDOWN_MS = 4_000L
    }
}

