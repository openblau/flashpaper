package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.PhoneMembership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/**
 * Route lifecycle regressions for #80: persisted key-rotation handoffs, registration stamp
 * reconciliation, identity-change retirement, 429 pacing and background-only rotation packets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PeerPushRouteLifecycleTest {
    private val token = "synthetic-fcm-token_".repeat(4)
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("peer_push_v1", 0)
    private val scopes = mutableListOf<CoroutineScope>()
    private var previousToken: String? = null

    private data class Call(val action: String, val fields: Map<String, String>)

    @Before
    fun setUp() {
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        prefs.edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
        previousToken = CloudPushBridge.latestFcmToken
        CloudPushBridge.recordToken(token)
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        CloudPushBridge::class.java.getDeclaredField("latestFcmToken").apply { isAccessible = true }
            .set(CloudPushBridge, previousToken)
    }

    private fun keys(uid: String, local: AgreementKeyPair) = InMemorySecretKeyStore().apply {
        storeAgreementKeyPair(local)
        storeKey("pairing.$uid", local.publicKey)
    }

    private fun pair(local: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        app.getSharedPreferences("paired_phones", 0).edit()
            .putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
    }

    private fun makePush(
        keys: InMemorySecretKeyStore,
        uid: () -> String? = { "owner" },
        rateLimitPauseMs: Long = PeerPush.RATE_LIMIT_PAUSE_MS,
        requestBudget: Int = PeerPush.REQUEST_BUDGET,
        requestWindowMs: Long = PeerPush.REQUEST_WINDOW_MS,
        handler: suspend (Call) -> Int,
    ): PeerPush {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = keys,
            notifications = NotificationHelper(app, scope = scope, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = { null },
            onInbox = {},
            postForResponseOverride = { _, fields -> handler(Call(fields.getValue("action"), fields)) to "" },
            uid = uid,
            rateLimitPauseMs = rateLimitPauseMs,
            requestBudget = requestBudget,
            requestWindowMs = requestWindowMs,
        )
    }

    private fun stamps() = prefs.all.keys.filter { it.startsWith("registered.") }

    private fun recording(calls: MutableList<Call>, status: (Call) -> Int = { 204 }): suspend (Call) -> Int = { call ->
        calls += call
        if (call.action == "stream") 503 else status(call)
    }

    @Test
    fun rotationHandoffIsPersistedSurvivesSignOutAndCompletesFromRefreshInOrder() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = keys("owner", local)
        pair(local, oldPeer.publicKey)
        val oldChannel = PeerChannel(local, oldPeer.publicKey)
        val nextChannel = PeerChannel(local, newPeer.publicKey)
        val id = UUID.randomUUID()
        val sender = PeerChannel(oldPeer, local.publicKey)
        val box = sender.sealBytes(PeerKeyRotate.create(oldPeer, newPeer, local.publicKey, id = id))

        // The device is offline when FPK1 arrives: the acknowledgement must be persisted, not dropped.
        val offline = Collections.synchronizedList(mutableListOf<Call>())
        val first = makePush(keys, handler = recording(offline) { 503 })
        val received = first.receive(mapOf("route" to sender.destination, "box" to box))
        assertTrue(received.handled)
        received.followUps.forEach { it() }
        assertTrue(offline.any { it.action == "register" })
        val slot = "rotate.ack." + local.publicKey.web64() + "." + oldPeer.publicKey.web64()
        assertNotNull(prefs.getString(slot, null))

        // Signing out and back in revokes routes, but must not discard the peer's only way to finish.
        first.revokeAllForIdentityChange()
        assertNotNull(prefs.getString(slot, null))

        val online = Collections.synchronizedList(mutableListOf<Call>())
        val second = makePush(keys, handler = recording(online))
        second.refresh()
        val register = online.indexOfFirst { it.action == "register" && it.fields["route"] == nextChannel.incoming }
        val ack = online.indexOfFirst { it.action == "silent" && it.fields["route"] == nextChannel.destination }
        val revoke = online.indexOfFirst { it.action == "revoke" && it.fields["route"] == oldChannel.incoming }
        assertTrue("register=$register ack=$ack revoke=$revoke", register in 0 until ack && ack < revoke)
        assertFalse(online.any { it.action == "notify" })
        val receiver = PeerChannel(newPeer, local.publicKey)
        val ackBytes = receiver.decrypt(online[ack].fields.getValue("box"))
        assertEquals(id, PeerKeyRotate.decodeAck(ackBytes, oldPeer.publicKey, System.currentTimeMillis() / 1000))
        assertFalse(prefs.contains(slot))
    }

    @Test
    fun identityChangeRevokesPeerAndLinkRoutesAndClearsStampsButKeepsPairings() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val keys = keys("owner", local)
        pair(local, peer)
        val calls = Collections.synchronizedList(mutableListOf<Call>())
        val push = makePush(keys, handler = recording(calls))
        val now = System.currentTimeMillis()
        val group = UUID.randomUUID().toString()
        val link = PhoneGroupLink(local.publicKey, GroupSignal(GroupSignal.Action.INVITE, group, now, "Crew", now / 1000))
        push.saveLink(link, "link-credential", now)
        val linkRoute = link.route
        val linkSlot = "invite." + local.publicKey.web64() + "." + linkRoute
        push.refresh()
        assertTrue(calls.any { it.action == "register" && it.fields["route"] == linkRoute })
        assertEquals(2, stamps().size)

        calls.clear()
        push.revokeAllForIdentityChange()
        val channel = PeerChannel(local, peer)
        assertTrue(calls.any {
            it.action == "revoke" && it.fields["route"] == channel.incoming && it.fields["owner"] == channel.owner
        })
        assertTrue(calls.any {
            it.action == "revoke" && it.fields["route"] == linkRoute && it.fields["owner"] == "link-credential"
        })
        assertTrue(stamps().isEmpty())
        assertTrue(prefs.contains(linkSlot))
        assertTrue(push.contacts().names.containsKey(peer.web64()))
    }

    @Test
    fun registrationStampsTrackOnlyConfirmedLiveRoutes() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val keys = keys("owner", local)
        pair(local, peer)
        val channel = PeerChannel(local, peer)
        val calls = Collections.synchronizedList(mutableListOf<Call>())
        var registerStatus = 503
        val push = makePush(keys, handler = recording(calls) { if (it.action == "register") registerStatus else 204 })

        // A failed registration leaves no stamp, so the next refresh retries it.
        push.refresh()
        assertEquals(1, calls.count { it.action == "register" })
        assertTrue(stamps().isEmpty())
        registerStatus = 204
        push.refresh()
        assertEquals(2, calls.count { it.action == "register" })
        assertEquals(1, stamps().size)
        push.refresh()
        assertEquals(2, calls.count { it.action == "register" })

        // The server lost the route (a stream ticket is refused): forget the stamp and re-register.
        val refused = makePush(keys) { call -> calls += call; if (call.action == "stream") 403 else 204 }
        assertTrue(runCatching { refused.requestStreamTicket("owner", channel) }.isFailure)
        assertTrue(stamps().isEmpty())
        refused.refresh()
        assertEquals(3, calls.count { it.action == "register" && it.fields["route"] == channel.incoming })
        assertEquals(1, stamps().size)

        // 404 means only the peer's route is gone: our live registration and its stamp stay put.
        val peerGone = makePush(keys) { call -> calls += call; if (call.action == "stream") 404 else 204 }
        assertTrue(runCatching { peerGone.requestStreamTicket("owner", channel) }.isFailure)
        assertEquals(1, stamps().size)
        peerGone.refresh()
        assertEquals(3, calls.count { it.action == "register" && it.fields["route"] == channel.incoming })
    }

    @Test
    fun groupTapFanOutIsPacedAndAPacedSendIsRetriedInsteadOfDropped() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = keys("owner", local)
        val peers = List(3) { PublicKeyCryptography.generateAgreementKeyPair().publicKey }
        peers.forEach { pair(local, it) }
        val group = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val rows = peers.map {
            PhoneMembership(group, "Crew", it.web64(), true, now, PhoneMembership.State.MEMBER)
        }
        prefs.edit().putString("groups." + local.publicKey.web64(), phoneMembershipJson.encodeToString(rows)).commit()
        val limited = PeerChannel(local, peers[1]).destination
        val sends = Collections.synchronizedList(mutableListOf<Triple<Long, Call, Int>>())
        var throttled = false
        val push = makePush(keys, rateLimitPauseMs = 300, requestBudget = 2, requestWindowMs = 600) { call ->
            val status = if (call.fields["route"] == limited && !throttled) { throttled = true; 429 } else 204
            sends += Triple(System.nanoTime() / 1_000_000, call, status)
            status
        }

        push.tapGroup(rows[0])

        val notifies = sends.filter { it.second.action == "notify" }
        // Every member gets exactly one accepted tap; the paced one is re-sent, byte for byte, not dropped.
        assertEquals(peers.map { PeerChannel(local, it).destination }.toSet(),
            notifies.filter { it.third == 204 }.map { it.second.fields["route"] }.toSet())
        assertEquals(3, notifies.count { it.third == 204 })
        val toLimited = notifies.filter { it.second.fields["route"] == limited }
        assertEquals(listOf(429, 204), toLimited.map { it.third })
        assertEquals(toLimited[0].second.fields["box"], toLimited[1].second.fields["box"])
        // Never more than the budget (2) inside one window (600ms): the burst is spaced, not fired at once.
        val times = sends.map { it.first }.sorted()
        for (i in 2 until times.size) assertTrue("requests ${i - 2} and $i too close", times[i] - times[i - 2] >= 590)
    }

    @Test
    fun identityChangeDuringRegistrationRevokesTheRouteAndLeavesNoStamp() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val keys = keys("owner", local)
        pair(local, peer)
        val channel = PeerChannel(local, peer)
        var account: String? = "owner"
        val calls = Collections.synchronizedList(mutableListOf<Call>())
        val push = makePush(keys, uid = { account }) { call ->
            calls += call
            if (call.action == "register") account = "someone-else"
            204
        }
        push.refresh()
        val routeCalls = calls.filter { it.action != "stream" }
        assertEquals(listOf("register", "revoke"), routeCalls.map { it.action })
        assertEquals(channel.incoming, routeCalls[1].fields["route"])
        assertEquals(channel.owner, routeCalls[1].fields["owner"])
        assertTrue(stamps().isEmpty())
    }

    @Test
    fun rateLimitedRegistrationPausesTheBurstAndResumesWithoutRepeatingSuccesses() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = keys("owner", local)
        val peers = List(4) { PublicKeyCryptography.generateAgreementKeyPair().publicKey }
        peers.forEach { pair(local, it) }
        val calls = Collections.synchronizedList(mutableListOf<Pair<Call, Int>>())
        var registers = 0
        val push = makePush(keys, rateLimitPauseMs = 200) { call ->
            val status = when (call.action) {
                "stream" -> 503
                "register" -> if (++registers == 2) 429 else 204
                else -> 204
            }
            calls += call to status
            status
        }
        push.refresh()
        // The 429 stops this pass: no further requests pile onto an exhausted quota.
        assertEquals(listOf(204, 429), calls.filter { it.first.action == "register" }.map { it.second })

        // The resumed pass runs on PeerPush's IO scope, and the handler records each call before
        // PeerPush persists its stamp. Wait for both, or the stamp assertion races the last write.
        withTimeout(10_000) {
            while (
                calls.count { it.first.action == "register" && it.second == 204 } < peers.size ||
                stamps().size < peers.size
            ) delay(20)
        }
        val succeeded = calls.filter { it.first.action == "register" && it.second == 204 }.map { it.first.fields["route"] }
        assertEquals(peers.map { PeerChannel(local, it).incoming }.toSet(), succeeded.toSet())
        assertEquals(peers.size, succeeded.size)
        assertEquals(peers.size, stamps().size)
    }

    @Test
    fun rotationProbeRejectedByAnOlderBackendNeverFallsBackToAVisibleNotify() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val keys = keys("owner", local).apply {
            storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
            storeKey("legacyPairing.owner", legacy.publicKey)
            storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${System.currentTimeMillis()}")
        }
        pair(legacy, peer)
        for (status in listOf(400, 404, 503)) {
            val calls = Collections.synchronizedList(mutableListOf<Call>())
            val push = makePush(keys, handler = recording(calls) { if (it.action == "silent") status else 204 })
            push.refresh()
            val probe = calls.single { it.action == "silent" }
            assertEquals(PeerChannel(legacy, peer).destination, probe.fields["route"])
            assertFalse("HTTP $status", calls.any { it.action == "notify" })
            assertFalse(prefs.contains("rotate.sent." + peer.web64()))
        }
    }
}
