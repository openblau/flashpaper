package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.model.PhoneRoster
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Session-level coverage for #85 round-2 gaps: a live PhoneMedia session runs against a local relay
 * that plays the remote phone, so roster requests and route retirement go through the real loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PeerMediaSessionGapTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("peer_push_v1", 0)
    private val pairs get() = app.getSharedPreferences("paired_phones", 0)
    private val receipts get() = app.getSharedPreferences("peer_media_receipts", 0)
    private val mediaRoot get() = File(app.noBackupFilesDir, "peer-media")

    @Before @After
    fun clearState() {
        pairs.edit().clear().commit()
        prefs.edit().clear().commit()
        receipts.edit().clear().commit()
        mediaRoot.deleteRecursively()
        File(app.cacheDir, "phone-rosters").deleteRecursively()
        CloudPushBridge::class.java.getDeclaredField("latestFcmToken").apply { isAccessible = true }.set(null, null)
    }

    /** Plays the remote phone behind the relay: every frame is sealed with the peer's half of the channel. */
    private class Relay(private val remote: PeerChannel) : AutoCloseable {
        class Connection {
            @Volatile lateinit var socket: WebSocket
            val frames = LinkedBlockingQueue<MediaFrame>()
            val closed = CountDownLatch(1)
        }

        val connections = LinkedBlockingQueue<Connection>()
        @Volatile var accepting = true
        private val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!accepting) return MockResponse().setResponseCode(503)
                    val connection = Connection()
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            connection.socket = webSocket
                            connections.add(connection)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            val plain = PublicKeyCryptography.openSymmetric(bytes.toByteArray(), remote.mediaReceive)
                            connection.frames.add(MediaFrame.decode(plain))
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                            connection.closed.countDown()
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = connection.closed.countDown()
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                            connection.closed.countDown()
                    })
                }
            }
            start()
        }

        /** Sends the app's hard-coded relay URL to the local server instead. */
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url("/v1")).build())
        }.build()

        fun next(): Connection = requireNotNull(connections.poll(10, TimeUnit.SECONDS)) { "no relay session" }

        fun Connection.text(value: String) = check(socket.send(value))

        fun Connection.frame(frame: MediaFrame, payload: ByteArray = byteArrayOf()) =
            check(socket.send(PublicKeyCryptography.sealSymmetric(frame.encode(payload), remote.mediaSend).toByteString()))

        fun Connection.receive(): MediaFrame = requireNotNull(frames.poll(10, TimeUnit.SECONDS)) { "no frame from the app" }

        override fun close() = server.shutdown()
    }

    private class Harness(val push: PeerPush, val scope: CoroutineScope, val requests: MutableList<Map<String, String>>)

    private fun harness(local: AgreementKeyPair, relay: Relay? = null, groups: (String) -> FlashGroup? = { null }): Harness {
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.owner", local.publicKey)
        }
        val requests = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            scope, ownedGroup = groups, onInbox = {}, httpClientProvider = relay?.let { r -> { r.client } },
            postForResponseOverride = { _, fields ->
                requests += fields
                if (fields["action"] == "stream") 200 to """{"ticket":"${"t".repeat(43)}"}""" else 204 to ""
            },
            uid = { "owner" },
        )
        return Harness(push, scope, requests)
    }

    private fun pair(local: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        pairs.edit().putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
    }

    private fun storeRows(push: PeerPush, key: AgreementKeyPair, rows: List<PhoneMembership>) {
        prefs.edit().putString("groups." + key.publicKey.web64(), phoneMembershipJson.encodeToString(rows)).commit()
        // Rows written behind PeerPush's back: drop its snapshot and announce the change like store() does.
        PeerPush::class.java.getDeclaredField("membershipsCache").apply { isAccessible = true }.set(push, null)
        push.groupChanges.update { it + 1 }
    }

    private fun stageQueued(channel: PeerChannel, row: PhoneMembership): UUID {
        val id = UUID.randomUUID()
        val frame = MediaFrame(1, row.group, row.generation, !row.owned, id, System.currentTimeMillis(), 3)
        val item = File(mediaRoot, channel.incoming).resolve(id.toString()).apply { mkdirs() }
        File(item, "0").writeBytes(PublicKeyCryptography.sealSymmetric(frame.encode(byteArrayOf(1, 2, 3)), channel.mediaSend))
        return id
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    // C0124: the owner answers a member's roster request through the session loop, once per 5 s.
    @Test fun ownerSessionAnswersARosterRequestAndThrottlesTheNext() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val member = PublicKeyCryptography.generateAgreementKeyPair()
        val id = UUID.randomUUID().toString()
        val group = FlashGroup(id, "Crew", "owner", isOwned = true,
            members = listOf(GroupMember("owner", "Ada", isOwner = true)))
        Relay(PeerChannel(member, owner.publicKey)).use { relay ->
            val h = harness(owner, relay, groups = { group })
            try {
                pair(owner, member.publicKey)
                val row = PhoneMembership(id, "Crew", member.publicKey.web64(), true, System.currentTimeMillis(), State.MEMBER)
                storeRows(h.push, owner, listOf(row))
                val memberRow = row.copy(peer = owner.publicKey.web64(), owned = false)
                h.push.media.foreground(true)
                with(relay) {
                    val session = next()
                    session.text("ready")
                    assertTrue(session.receive().isProfileRequest)

                    val now = System.currentTimeMillis()
                    session.frame(MediaFrame.rosterRequest(memberRow, now))
                    val answer = session.receive()
                    assertEquals(MediaFrame.ROSTER, answer.type)
                    assertTrue(answer.isRoster && answer.group == id && answer.generation == row.generation)

                    // A second request inside the window gets nothing. "ready" makes the app send a profile
                    // request, which proves the loop already handled the earlier frame.
                    session.frame(MediaFrame.rosterRequest(memberRow, now + 1))
                    session.text("ready")
                    val after = session.receive()
                    assertTrue("throttled request was answered: $after", after.isProfileRequest)
                    assertNull(session.frames.poll(200, TimeUnit.MILLISECONDS))
                }
            } finally {
                h.push.media.stop()
                h.scope.cancel()
            }
        }
    }

    // C0124: a member keeps only roster responses it solicited in this session for the current generation.
    @Test fun memberSessionRequestsARosterAndDropsUnsolicitedOrStaleResponses() = runBlocking {
        val member = PublicKeyCryptography.generateAgreementKeyPair()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val id = UUID.randomUUID().toString()
        val snapshot = requireNotNull(encodePhoneRoster(PhoneRoster(false, listOf(GroupMember("o", "Ada", isOwner = true)))))
        Relay(PeerChannel(owner, member.publicKey)).use { relay ->
            val h = harness(member, relay)
            try {
                pair(member, owner.publicKey)
                val first = System.currentTimeMillis() - 60_000
                val row = PhoneMembership(id, "Crew", owner.publicKey.web64(), false, first, State.MEMBER)
                storeRows(h.push, member, listOf(row))
                fun roster(generation: Long) = MediaFrame(MediaFrame.ROSTER, id, generation, false,
                    MediaFrame.rosterRequest(row, 0).id, System.currentTimeMillis(), snapshot.size)
                h.push.media.foreground(true)
                with(relay) {
                    val session = next()
                    session.text("ready")
                    assertEquals(row.generation, session.receive().generation)

                    // requestPhoneRoster reaches the owner as a roster request on the live session.
                    h.push.requestPhoneRoster(row)
                    val request = session.receive()
                    assertTrue(request.isRosterRequest && request.group == id && request.generation == first)

                    // Unsolicited: the relay paused the session, so no profile request is outstanding.
                    session.text("wait")
                    session.frame(roster(first), snapshot)
                    session.text("ready")
                    session.receive()
                    assertNull("roster stored while not ready", h.push.phoneRoster(row))

                    // The membership moved to a new generation after this session asked about the old one.
                    val renewed = row.copy(generation = first + 1)
                    storeRows(h.push, member, listOf(renewed))
                    session.frame(roster(renewed.generation), snapshot)
                    session.frame(roster(first), snapshot)
                    session.text("ready")
                    assertEquals(renewed.generation, session.receive().generation)
                    assertNull("roster stored for an unrequested generation", h.push.phoneRoster(renewed))

                    // Once it asked about the current generation, the response is kept.
                    session.frame(roster(renewed.generation), snapshot)
                    waitUntil("solicited roster was not stored") { runBlocking { h.push.phoneRoster(renewed) } != null }
                    assertEquals(listOf("Ada"), h.push.phoneRoster(renewed)?.people?.map { it.displayName })
                }
            } finally {
                h.push.media.stop()
                h.scope.cancel()
            }
        }
    }

    // C0129: retiring a route cancels its live session and deletes the queue only after the session lets go.
    @Test fun retiringARouteCancelsItsLiveSessionBeforeDeletingTheQueue() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val channel = PeerChannel(local, peer.publicKey)
        Relay(PeerChannel(peer, local.publicKey)).use { relay ->
            val h = harness(local, relay)
            try {
                pair(local, peer.publicKey)
                val row = PhoneMembership(UUID.randomUUID().toString(), "Crew", peer.publicKey.web64(), false,
                    System.currentTimeMillis(), State.MEMBER)
                storeRows(h.push, local, listOf(row))
                val queued = stageQueued(channel, row)
                receipts.edit().putString("ids.${channel.incoming}", "seen").commit()
                h.push.media.foreground(true)
                val session = relay.next()
                with(relay) {
                    session.text("ready")
                    assertTrue(session.receive().isProfileRequest)
                    // The app streams the queued chunk and now waits for its ACK while holding the route.
                    assertEquals(queued, session.receive().id)
                }
                relay.accepting = false

                h.push.media.retireChannel(channel)

                assertFalse(receipts.contains("ids.${channel.incoming}"))
                // Without the cancel the session keeps the route until its 30 s ACK deadline.
                assertTrue("live session was not cancelled", session.closed.await(10, TimeUnit.SECONDS))
                waitUntil("queue never deleted") { !File(mediaRoot, channel.incoming).exists() }
            } finally {
                h.push.media.stop()
                h.scope.cancel()
            }
        }
    }

    // C0129: unpair while a session holds the route defers the queue deletion until the lock is released.
    @Test fun unpairWaitsForTheRouteLockBeforeDeletingTheQueue() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val channel = PeerChannel(local, peer)
        val h = harness(local)
        try {
            pair(local, peer)
            val row = PhoneMembership(UUID.randomUUID().toString(), "Crew", peer.web64(), false,
                System.currentTimeMillis(), State.MEMBER)
            storeRows(h.push, local, listOf(row))
            stageQueued(channel, row)
            receipts.edit().putString("ids.${channel.incoming}", "seen").commit()
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val session = h.scope.launch {
                h.push.media.withRouteSession(channel.incoming) {
                    holding.complete(Unit)
                    release.await()
                    // Still the session's queue: nothing removed it under the lock.
                    assertNotNull(File(mediaRoot, channel.incoming).listFiles()?.singleOrNull())
                }
            }
            holding.await()

            h.push.unpair(peer.web64())

            assertFalse(receipts.contains("ids.${channel.incoming}"))
            assertTrue(h.requests.any { it["action"] == "revoke" && it["route"] == channel.incoming })
            assertTrue("queue deleted under a held route lock", File(mediaRoot, channel.incoming).exists())
            release.complete(Unit)
            session.join()
            assertFalse("the session saw its queue disappear", session.isCancelled)
            waitUntil("deferred deletion never ran") { !File(mediaRoot, channel.incoming).exists() }
        } finally {
            h.scope.cancel()
        }
    }
}
