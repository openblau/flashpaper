package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.tasks.await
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

    fun forwardingTargets(sender: PhoneMembership, members: List<PhoneMembership>): List<PhoneMembership> {
        if (!sender.owned || !matches(sender, true)) return emptyList()
        return members.filter {
            it.owned && it.peer != sender.peer && it.group == group && it.state == MEMBER && it.generation <= sent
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
        const val ACK = 5
        const val HEADER = 58
        const val CHUNK = 131072
        const val MAX = 64 * 1024 * 1024
        const val DAY = 86_400_000L
        val extensions = listOf("", "jpg", "heic", "mp4", "mov")

        fun decode(data: ByteArray, now: Long = System.currentTimeMillis()): MediaFrame {
            require(data.size in HEADER..HEADER + CHUNK)
            val buf = ByteBuffer.wrap(data)
            val type = buf.get().toInt()
            val group = UUID(buf.long, buf.long).toString()
            val generation = buf.long
            val owner = buf.get().toInt()
            val frame = MediaFrame(type, group, generation, owner == 1, UUID(buf.long, buf.long), buf.long, buf.int, buf.int)
            require(type in 1..ACK && owner in 0..1 && frame.sent in now - DAY..now + 300000)
            require(frame.size in 1..MAX && frame.offset in 0 until frame.size && frame.offset % CHUNK == 0)
            require(buf.remaining() == if (type == ACK) 0 else frame.end - frame.offset)
            return frame
        }
    }
}

internal class PhoneMedia(
    context: Context,
    private val scope: CoroutineScope,
    private val push: PeerPush,
    private val uid: () -> String?,
    private val onInbox: (String) -> Unit,
    private val httpClientProvider: (() -> OkHttpClient)? = null,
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
    private val outboundSignals = ConcurrentHashMap<String, Channel<Unit>>()
    private var active = false

    @Synchronized fun foreground(value: Boolean) {
        active = value
        if (!value) {
            sessions.values.forEach { it.cancel() }
            sessions.clear()
        } else refresh()
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            val user = uid()
            val members = if (user != null) push.memberships().filter { it.state == MEMBER } else emptyList()
            val routes = members.associateBy { push.channel(requireNotNull(user), it.peer).incoming }
            synchronized(this@PhoneMedia) {
                if (!active || user != uid()) return@launch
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
            root.listFiles().orEmpty().forEach { dir ->
                dir.listFiles().orEmpty().filter { it.lastModified() < System.currentTimeMillis() - MediaFrame.DAY }
                    .forEach { it.deleteRecursively() }
            }
        }
    }

    fun alreadyReceived(route: String, id: String): Boolean =
        id in history.getStringSet(route, emptySet()).orEmpty()

    suspend fun enqueue(bytes: ByteArray, type: Int, targets: List<PhoneMembership>, id: UUID = UUID.randomUUID(),
                        sent: Long = System.currentTimeMillis(), sender: String? = null) = withContext(Dispatchers.IO) {
        require(bytes.size in 1..MediaFrame.MAX && type in 1..4)
        val user = requireNotNull(uid())
        val current = push.memberships()
        require(targets.all { it.state == MEMBER && it in current })
        val staged = mutableListOf<Pair<File, File>>()
        val touchedRoutes = HashSet<String>(targets.size)
        try {
            for (row in targets) {
                val channel = push.channel(user, row.peer)
                touchedRoutes.add(channel.incoming)
                val directory = File(root, channel.incoming)
                val final = File(directory, id.toString())
                if (final.exists()) continue
                val tmp = File(directory, "." + UUID.randomUUID())
                check(tmp.mkdirs())
                staged.add(tmp to final)
                for (offset in bytes.indices step MediaFrame.CHUNK) {
                    val header = MediaFrame(type, row.group, row.generation, !row.owned, id, sent, bytes.size, offset)
                    val plain = header.encode(bytes.copyOfRange(offset, header.end))
                    File(tmp, offset.toString()).writeBytes(PublicKeyCryptography.sealSymmetric(plain, channel.mediaSend))
                }
            }
            check(user == uid())
            for ((tmp, final) in staged) check(tmp.renameTo(final))
        } finally { staged.forEach { it.first.deleteRecursively() } }
        for (route in touchedRoutes) {
            outboundSignals[route]?.trySend(Unit)
        }
        refresh()
        val preview = FlashPreview.from(sender, type)
        for (row in targets) scope.launch(Dispatchers.IO) { runCatching { push.mediaPending(row, id, preview) } }
        Unit
    }

    private suspend fun connect(user: String, peer: String, channel: PeerChannel) {
        val account = requireNotNull(FirebaseAuth.getInstance().currentUser)
        require(account.uid == user)
        val token = requireNotNull(account.getIdToken(false).await().token)
        val request = Request.Builder().url("wss://flashpaper-live.smelt-cash.workers.dev/v1")
            .header("Authorization", "Bearer $token").header("X-Route", channel.incoming)
            .header("X-Owner", channel.owner).header("X-Peer", channel.destination).build()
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
        val receipts = history.getStringSet(channel.incoming, emptySet()).orEmpty().toMutableSet()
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
                    if (closed) break
                } else {
                    val received = events.receiveCatching()
                    if (received.isClosed) break
                    event = received.getOrNull()
                }

                when (val data = event) {
                    "ready", "wait" -> {
                        ready = data == "ready"
                        checkOutbound = ready
                        pending = null
                        cursor = null
                        receiving = null
                        partial.delete()
                    }
                    is ByteString -> {
                        val plain = PublicKeyCryptography.openSymmetric(data.toByteArray(), channel.mediaReceive)
                        val frame = MediaFrame.decode(plain)
                        if (frame.type == MediaFrame.ACK) {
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
                            val owner = members.single { it.peer == peer && frame.matches(it, true) }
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
                                        // Preserve the original sender when the group owner forwards a flash.
                                        val author = runCatching {
                                            if (frame.type <= 2) FlashpaperMetadataCodec.readPhotoMetadata(partial).senderName
                                            else FlashpaperMetadataCodec.readVideoMetadata(partial).senderName
                                        }.getOrNull()
                                        enqueue(partial.readBytes(), frame.type, others, frame.id, frame.sent, sender = author)
                                    }
                                    check(user == uid() && owner in push.memberships())
                                    val inbox = MediaStoragePaths.inboxDirectory(files, user).apply { mkdirs() }
                                    val name = MediaStoragePaths.sortableTimestampUuid() + "." + MediaFrame.extensions[frame.type]
                                    check(partial.renameTo(File(inbox, name)))
                                    receipts.add(frame.id.toString())
                                    history.edit().putStringSet(channel.incoming, receipts.takeLastSet()).commit()
                                    onInbox(user)
                                    receiving = null
                                }
                            }
                            check(socket.send(PublicKeyCryptography.sealSymmetric(frame.ack.encode(), channel.mediaSend).toByteString()))
                        }
                    }
                }
            }
        } finally {
            outboundSignals.remove(channel.incoming, outboundSignal)
            outboundSignal.close()
            partial.delete()
            events.close()
            socket.cancel()
        }
    }

    private fun Set<String>.takeLastSet() = toList().takeLast(2048).toSet()
}

