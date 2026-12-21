package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Collections
import java.util.UUID

/**
 * Comprehensive Pack 3 regression tests covering:
 * F011, F017, F018, F020, F021, F072, F073, F082, F083, F084, F085, F097, F119, F148,
 * F158, F160, F170, F171, F172, F175, F177, F179, F204, F216.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class Pack3PeerPushInvariantsTest {
    private val token = "pack3-fcm-token_".repeat(4)
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("peer_push_v1", 0)
    private val pairs get() = app.getSharedPreferences("paired_phones", 0)
    private val scopes = mutableListOf<CoroutineScope>()
    private var previousToken: String? = null

    @Before
    fun setUp() {
        pairs.edit().clear().commit()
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

    private fun storeIdentity(
        store: InMemorySecretKeyStore,
        uid: String,
        current: AgreementKeyPair,
        legacy: AgreementKeyPair? = null,
        rotatedAtMs: Long = System.currentTimeMillis(),
    ) {
        store.storeAgreementKeyPair(current)
        store.storeKey("pairing.$uid", current.publicKey)
        store.storeKey("identity.$uid.${KeyStoreAliases.PRIVATE_ENCRYPTION_KEY}", current.privateKey)
        store.storeKey("identity.$uid.${KeyStoreAliases.PUBLIC_ENCRYPTION_KEY}", current.publicKey)
        if (legacy != null) {
            store.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
            store.storeKey("legacyPairing.$uid", legacy.publicKey)
            store.storeKey("identity.$uid.${KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY}", legacy.privateKey)
            store.storeString(KeyStoreAliases.PKI_KEY_METADATA, "2:$rotatedAtMs")
        }
    }

    private fun pair(local: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        pairs.edit()
            .putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true)
            .commit()
    }

    private fun makePush(
        keys: InMemorySecretKeyStore,
        uid: () -> String? = { "alice" },
        clockMs: () -> Long = { System.currentTimeMillis() },
        ownedGroup: (String) -> FlashGroup? = { null },
        handler: suspend (String, Map<String, String>) -> Pair<Int, String> = { _, _ -> 204 to "" },
    ): PeerPush {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = keys,
            notifications = NotificationHelper(app, scope = scope, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = ownedGroup,
            onInbox = {},
            postForResponseOverride = handler,
            uid = uid,
            clockMs = clockMs,
        )
    }

    // --- F011 ---
    @Test
    fun `F011 resetKeys does not revoke or wipe PeerPush state when remote publish fails and revokes only after commit`() = runBlocking {
        val store = InMemorySecretKeyStore()
        var failPublish = true
        val failingBackend = object : RemotePkiStoreBackend {
            val inner = InMemoryRemotePkiStoreBackend()
            override suspend fun fetchPrivateKey(uid: String) = inner.fetchPrivateKey(uid)
            override suspend fun savePrivateKey(record: RemotePrivateKeyRecord) {
                if (failPublish) throw IOException("Simulated Firestore outage")
                inner.savePrivateKey(record)
            }
            override suspend fun fetchPublicKey(uid: String, documentId: String) = inner.fetchPublicKey(uid, documentId)
            override suspend fun fetchPublicKeys(uids: List<String>) = inner.fetchPublicKeys(uids)
            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                if (failPublish) throw IOException("Simulated Firestore outage")
                inner.savePublicKey(record)
            }
            override suspend fun deletePublicKey(uid: String, documentId: String) = inner.deletePublicKey(uid, documentId)
            override suspend fun deleteOtherPublicKeys(uid: String, keepDocumentId: String) =
                inner.deleteOtherPublicKeys(uid, keepDocumentId)
            override suspend fun deleteKeys(uid: String) = inner.deleteKeys(uid)
        }
        var pushRef: PeerPush? = null
        val pki = CloudPkiRepository(
            secretKeyStore = store,
            currentUidProvider = { "alice" },
            remoteBackendOverride = failingBackend,
            onAfterKeysReset = { uid, oldIds -> pushRef?.revokeAllForKeyReset(uid, oldIds) },
        )
        // Bootstrap initial keys successfully.
        failPublish = false
        pki.ensureKeysBootstrapped().getOrThrow()
        val original = pki.localAgreementKeyPair()!!
        store.storeKey("pairing.alice", original.publicKey)
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        pair(original, peer.publicKey)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })
        pushRef = push

        // 1. Failing resetKeys MUST preserve pairings and MUST NOT issue revoke calls.
        failPublish = true
        val failed = pki.resetKeys()
        assertTrue(failed.isFailure)
        assertTrue(calls.none { it["action"] == "revoke" })
        assertTrue(push.contacts().names.containsKey(peer.publicKey.web64()))

        // 2. Succeeding resetKeys MUST revoke old channel and clear old pairings AFTER new keys commit.
        failPublish = false
        val succeeded = pki.resetKeys()
        assertTrue(succeeded.isSuccess)
        val expectedOldRoute = PeerChannel(original, peer.publicKey).incoming
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == expectedOldRoute })
        assertFalse(push.contacts().names.containsKey(peer.publicKey.web64()))
        assertNotNull(pki.localAgreementKeyPair())
        assertFalse(pki.localAgreementKeyPair()!!.publicKey.contentEquals(original.publicKey))
    }

    // --- F017 ---
    @Test
    fun `F017 non-FPK2 authenticated packet on current-peer migrates legacy identity and falls through to deliver payload`() = runBlocking {
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = current, legacy = legacy)
        pair(legacy, peer.publicKey)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })

        // Peer already sends an FPG1 INVITE encrypted on (peer -> current), without an FPK2 ever arriving.
        val groupId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val invite = GroupSignal(GroupSignal.Action.INVITE, groupId, now, "Recovered Group", now / 1000)
        val senderChannel = PeerChannel(peer, current.publicKey)
        val box = senderChannel.sealBytes(invite.encode())

        val result = push.receive(mapOf("route" to senderChannel.destination, "box" to box))
        assertTrue("Non-FPK2 packet on (current, peer) must be handled", result.handled)
        result.followUps.forEach { it() }

        // Peer must now live under current, old channel revoked, AND the FPG1 INVITE delivered!
        assertFalse(push.hasLegacyPeers())
        val memberships = push.memberships()
        assertEquals(1, memberships.size)
        assertEquals("Recovered Group", memberships.single().title)
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(legacy, peer.publicKey).incoming })
    }

    // --- F018 & F158 ---
    @Test
    fun `F018 F158 unpair and saveList operate across both current and legacy identities and rosterSnapshot includes legacy peers`() = runBlocking {
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val peerA = PublicKeyCryptography.generateAgreementKeyPair()
        val peerB = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = current, legacy = legacy)
        // Pair peerA under BOTH current and legacy (the exact F018 split-identity state) and peerB under legacy only.
        pair(current, peerA.publicKey)
        pair(legacy, peerA.publicKey)
        pair(legacy, peerB.publicKey)

        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })

        // saveList partitions peers by owning identity and deletes across both when cleared (F158).
        val peerAId = peerA.publicKey.web64()
        val peerBId = peerB.publicKey.web64()
        push.saveList("Close", setOf(peerAId, peerBId))
        val curListSlot = "list.${current.publicKey.web64()}.Close"
        val legListSlot = "list.${legacy.publicKey.web64()}.Close"
        assertEquals(setOf(peerAId), prefs.getStringSet(curListSlot, emptySet()))
        assertEquals(setOf(peerAId, peerBId), prefs.getStringSet(legListSlot, emptySet()))
        push.saveList("Close", emptySet())
        assertFalse(prefs.contains(curListSlot))
        assertFalse(prefs.contains(legListSlot))

        // Re-save list and unpair peerA -> both current & legacy channels revoked and both lists updated (F018).
        push.saveList("Close", setOf(peerAId, peerBId))
        push.unpair(peerAId)
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(current, peerA.publicKey).incoming })
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(legacy, peerA.publicKey).incoming })
        assertFalse(push.contacts().names.containsKey(peerAId))
        assertEquals(setOf(peerBId), prefs.getStringSet(legListSlot, emptySet()))
        assertFalse(prefs.contains(curListSlot))

        // rosterSnapshot includes owned MEMBER rows stored under legacy identity too (F018).
        val groupId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val peerC = PublicKeyCryptography.generateAgreementKeyPair()
        val peerCId = peerC.publicKey.web64()
        pair(current, peerC.publicKey)
        val currentMember = PhoneMembership(groupId, "Crew", peerCId, owned = true, generation = now, state = State.MEMBER)
        val legacyMember = PhoneMembership(groupId, "Crew", peerBId, owned = true, generation = now, state = State.MEMBER)
        prefs.edit()
            .putString("groups.${current.publicKey.web64()}", Json.encodeToString(listOf(currentMember)))
            .putString("groups.${legacy.publicKey.web64()}", Json.encodeToString(listOf(legacyMember)))
            .commit()
        val ownedFlashGroup = FlashGroup(id = groupId, name = "Crew", ownerUid = "alice", isOwned = true)
        val rosterPush = makePush(store, ownedGroup = { ownedFlashGroup })
        rosterPush.storePeerProfile("alice", legacyMember, PeerProfile("Legacy Bob", null, now))
        val snapshotBytes = rosterPush.rosterSnapshot("alice", currentMember)
        assertNotNull(snapshotBytes)
        val decodedRoster = decodePhoneRoster(snapshotBytes!!)
        assertNotNull(decodedRoster)
        assertTrue(decodedRoster.people.any { it.displayName == "Legacy Bob" })
    }

    // --- F020 ---
    @Test
    fun `F020 dropped FPK2 recovers when rotating peer repeats FPK1 on deferred oldChannel`() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = local)
        pair(local, oldPeer.publicKey)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })

        val oldSender = PeerChannel(oldPeer, local.publicKey)
        val nextReceiver = PeerChannel(newPeer, local.publicKey)

        // 1. First FPK1 arrives -> Bob migrates peer, registers nextChannel, sends FPK2, defers oldChannel revoke.
        val id1 = UUID.randomUUID()
        val fpk1First = oldSender.sealBytes(PeerKeyRotate.create(oldPeer, newPeer, local.publicKey, id = id1))
        val res1 = push.receive(mapOf("route" to oldSender.destination, "box" to fpk1First))
        assertTrue(res1.handled)
        res1.followUps.forEach { it() }
        assertTrue(calls.none { it["action"] == "revoke" && it["route"] == oldSender.destination })
        assertEquals(1, calls.count { it["action"] == "silent" && it["route"] == nextReceiver.incoming })

        // 2. Assume FPK2 was silently dropped by APNs/FCM; Alice retries FPK1 with a new signalId on oldChannel.
        calls.clear()
        val id2 = UUID.randomUUID()
        val fpk1Retry = oldSender.sealBytes(PeerKeyRotate.create(oldPeer, newPeer, local.publicKey, id = id2))
        val res2 = push.receive(mapOf("route" to oldSender.destination, "box" to fpk1Retry))
        assertTrue("Repeated FPK1 on deferred oldChannel must be handled", res2.handled)
        res2.followUps.forEach { it() }
        val reAck = calls.firstOrNull { it["action"] == "silent" && it["route"] == nextReceiver.incoming }
        assertNotNull("Bob must re-emit FPK2 for repeated FPK1", reAck)
        assertEquals(id2, PeerKeyRotate.decodeAck(nextReceiver.decrypt(reAck!!.getValue("box")), oldPeer.publicKey, System.currentTimeMillis() / 1000))
    }

    // --- F021 ---
    @Test
    fun `F021 simultaneous bidirectional FPK1 rotations converge cleanly to A2 B2 without deadlock`() = runBlocking {
        val a1 = PublicKeyCryptography.generateAgreementKeyPair()
        val a2 = PublicKeyCryptography.generateAgreementKeyPair()
        val b1 = PublicKeyCryptography.generateAgreementKeyPair()
        val b2 = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        // Alice rotated A1 -> A2 while paired with B1; Bob simultaneously rotated B1 -> B2!
        storeIdentity(store, "alice", current = a2, legacy = a1)
        pair(a1, b1.publicKey)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })

        // 1. Bob's FPK1 (B1 -> B2) arrives at Alice on (A1, B1) before Alice receives Bob's FPK2.
        val bobOldSender = PeerChannel(b1, a1.publicKey)
        val bobRotateId = UUID.randomUUID()
        val bobFpk1 = bobOldSender.sealBytes(PeerKeyRotate.create(b1, b2, a1.publicKey, id = bobRotateId))
        val r1 = push.receive(mapOf("route" to bobOldSender.destination, "box" to bobFpk1))
        assertTrue(r1.handled)
        r1.followUps.forEach { it() }
        // Alias (A1 -> B1 => B2) is recorded so Alice's refresh registers (A2, B1) too.
        assertTrue(prefs.contains("rotate.alias.${a1.publicKey.web64()}.${b1.publicKey.web64()}"))
        push.refresh()
        assertTrue(calls.any { it["action"] == "register" && it["route"] == PeerChannel(a2, b1.publicKey).incoming })
        assertTrue(calls.any { it["action"] == "register" && it["route"] == PeerChannel(a2, b2.publicKey).incoming })

        // 2. Now Bob's FPK2 (acknowledging Alice's A1 -> A2 using Bob's old key B1!) lands on (A2, B1).
        calls.clear()
        val bobAckSender = PeerChannel(b1, a2.publicKey)
        val ackBox = bobAckSender.sealBytes(PeerKeyRotate.encodeAck(a1.publicKey, UUID.randomUUID()))
        val r2 = push.receive(mapOf("route" to bobAckSender.destination, "box" to ackBox))
        assertTrue("Dual-side FPK2 on (A2, B1) must converge via alias", r2.handled)
        r2.followUps.forEach { it() }

        // Alice must now have converged cleanly to (A2, B2) with no legacy peers remaining!
        assertFalse(push.hasLegacyPeers())
        assertTrue(push.contacts().names.containsKey(b2.publicKey.web64()))
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(a1, b2.publicKey).incoming })
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(a2, b1.publicKey).incoming })
    }

    // --- F072 ---
    @Test
    fun `F072 migrateRemotePeer and migrateLocalIdentity migrate queued departures`() = runBlocking {
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = current, legacy = legacy)
        pair(legacy, oldPeer.publicKey)
        val push = makePush(store)

        val groupId = UUID.randomUUID().toString()
        val row = PhoneMembership(groupId, "Crew", oldPeer.publicKey.web64(), owned = true, generation = 5000L, state = State.CLOSED)
        val dep = PendingDepartureRecord(row = row, action = GroupSignal.Action.REMOVE.name, signalId = UUID.randomUUID().toString(), sentAt = 100L)
        prefs.edit().putString("departures.${legacy.publicKey.web64()}", Json.encodeToString(listOf(dep))).commit()

        push.migrateRemotePeer(oldPeer.publicKey, newPeer.publicKey, legacy)
        val afterRemote = push.pendingDepartures(legacy)
        assertEquals(listOf(newPeer.publicKey.web64()), afterRemote.map { it.row.peer })

        push.migrateLocalIdentity(newPeer.publicKey, fromLegacy = legacy, toCurrent = current)
        assertTrue(push.pendingDepartures(legacy).isEmpty())
        assertEquals(listOf(newPeer.publicKey.web64()), push.pendingDepartures(current).map { it.row.peer })
    }

    // --- F073 ---
    @Test
    fun `F073 legacy uppercase PhoneMembership group IDs are normalized to canonical lowercase on load`() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = local)
        pair(local, peer.publicKey)
        val upper = "12345678-ABCD-4000-8000-000000000002"
        val legacyRow = PhoneMembership(upper, "Crew", peer.publicKey.web64(), owned = true, generation = System.currentTimeMillis(), state = State.MEMBER)
        prefs.edit().putString("groups.${local.publicKey.web64()}", Json.encodeToString(listOf(legacyRow))).commit()

        val push = makePush(store)
        val loaded = push.memberships()
        assertEquals(1, loaded.size)
        assertEquals(upper.lowercase(), loaded.single().group)
    }

    // --- F082 & F177 ---
    @Test
    fun `F082 F177 normalizeGroupTitle enforces 109-byte cap and cross-platform ZWSP edge trimming`() {
        val longName = "a".repeat(120)
        val normalized = normalizeGroupTitle(longName)
        assertEquals(109, normalized.encodeToByteArray().size)

        // Leading/trailing U+200B, U+FEFF, U+00A0, U+3000 trim identically to iOS; interior U+200B is preserved.
        assertEquals("Crew", normalizeGroupTitle("\u200B\uFEFF\u00A0\u3000Crew\u200B\uFEFF "))
        assertEquals("Group", normalizeGroupTitle("\u200B\uFEFF\u00A0"))
        assertEquals("A\u200BB", normalizeGroupTitle("\u200BA\u200BB\u200B"))
        assertNull(GroupName.usable("\u200B\uFEFF   "))

        val owner = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val now = System.currentTimeMillis()
        val okOffer = GroupSignal(GroupSignal.Action.INVITE, UUID.randomUUID().toString(), now, normalized, now / 1000)
        val link = PhoneGroupLink(owner, okOffer)
        assertTrue(link.bytes.size <= 194)
        assertTrue(link.url.substringAfter('#').length <= 259)
        assertEquals(normalized, PhoneGroupLink.parse(link.url, now).offer.title)

        // Rejects a 110-byte title on minting.
        val tooLongOffer = okOffer.copy(title = "a".repeat(110))
        assertTrue(runCatching { PhoneGroupLink(owner, tooLongOffer) }.isFailure)
    }

    // --- F083 & F084 ---
    @Test
    fun `F083 F084 ambiguous joinPhoneLink keeps waiting persisted and joinGroup retries link route before channel fallback`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joiner = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "joiner", current = joiner)
        val now = System.currentTimeMillis()
        val offer = GroupSignal(GroupSignal.Action.INVITE, UUID.randomUUID().toString(), now, "Roadtrip", now / 1000)
        val link = PhoneGroupLink(owner.publicKey, offer)

        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        var linkRouteStatus = 503
        val push = makePush(store, uid = { "joiner" }) { _, fields ->
            calls += fields
            when {
                fields["action"] == "register" -> 204 to ""
                fields["route"] == link.route -> linkRouteStatus to ""
                else -> 404 to "" // Direct channel not yet registered by owner!
            }
        }

        // 1. Ambiguous 503 on link.route during joinPhoneLink: direct fallback hits 404,
        //    so joinPhoneLink throws, YET waiting membership MUST remain persisted (F083)!
        val err = runCatching { push.joinPhoneLink(link.url) }.exceptionOrNull()
        assertNotNull(err)
        val stored = push.memberships()
        assertEquals(1, stored.size)
        assertEquals(State.JOINING, stored.single().state)
        assertTrue(stored.single().viaLink)

        // 2. Retrying via joinGroup(row) posts to link.route FIRST (F084), succeeding once owner is reachable!
        calls.clear()
        linkRouteStatus = 204
        push.joinGroup(stored.single())
        assertTrue(calls.any { it["action"] == "group" && it["route"] == link.route })

        // 3. When link.route returns definitive 404 (already redeemed by owner), joinGroup falls back to channel.destination.
        calls.clear()
        linkRouteStatus = 404
        val channelDest = PeerChannel(joiner, owner.publicKey).destination
        runCatching { push.joinGroup(stored.single()) }
        assertTrue(calls.any { it["action"] == "group" && it["route"] == link.route })
        assertTrue(calls.any { it["action"] == "group" && it["route"] == channelDest })
    }

    @Test
    fun `F083 definitive 404 during first joinPhoneLink rolls back waiting row cleanly`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joiner = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "joiner", current = joiner)
        val now = System.currentTimeMillis()
        val link = PhoneGroupLink(owner.publicKey, GroupSignal(GroupSignal.Action.INVITE, UUID.randomUUID().toString(), now, "Gone", now / 1000))
        val push = makePush(store, uid = { "joiner" }) { _, fields ->
            if (fields["action"] == "group" && fields["route"] == link.route) 404 to "" else 204 to ""
        }
        assertTrue(runCatching { push.joinPhoneLink(link.url) }.isFailure)
        assertTrue(push.memberships().isEmpty())
    }

    // --- F085 ---
    @Test
    fun `F085 cold-start FPK1 push schedules durable COMPLETE_HANDOFFS even when latestFcmToken is null`() = runBlocking {
        CloudPushBridge.clearRecordedToken()
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = local)
        pair(local, oldPeer.publicKey)
        val push = makePush(store)

        val sender = PeerChannel(oldPeer, local.publicKey)
        val box = sender.sealBytes(PeerKeyRotate.create(oldPeer, newPeer, local.publicKey))
        val received = push.receive(mapOf("route" to sender.destination, "box" to box))
        assertTrue(received.handled)
        assertTrue("FPK1 must schedule follow-ups even when latestFcmToken is null", received.followUps.isNotEmpty())
        assertTrue(push.pendingOutboxCount() > 0)
    }

    // --- F097 & F179 ---
    @Test
    fun `F097 offline sign-out durably queues PENDING_REVOKE and retries across account switches`() = runBlocking {
        val aliceKey = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = aliceKey)
        pair(aliceKey, peer.publicKey)
        var currentUid: String? = "alice"
        var online = false
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, uid = { currentUid }) { _, f ->
            calls += f
            if (online) 204 to "" else 503 to ""
        }

        // Offline sign-out: returns false AND persists PENDING_REVOKE.
        val revokedOnline = push.revokeAllForIdentityChange("alice")
        assertFalse(revokedOnline)
        val oldRoute = PeerChannel(aliceKey, peer.publicKey).incoming
        assertTrue(prefs.contains(PeerPush.PENDING_REVOKE + oldRoute))

        // Switch to a completely different account ("bob") and go online: retryPendingRevocations MUST still revoke alice's route!
        currentUid = "bob"
        online = true
        calls.clear()
        push.retryPendingRevocations()
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == oldRoute })
        assertFalse(prefs.contains(PeerPush.PENDING_REVOKE + oldRoute))
    }

    @Test
    fun `F179 identity retirement blocks concurrent refresh from registering routes`() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = local)
        pair(local, peer.publicKey)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, handler = { _, f -> calls += f; 204 to "" })

        push.beginIdentityRetirement("alice")
        try {
            push.refresh()
            assertTrue("No routes may be registered while account is retiring", calls.none { it["action"] == "register" })
        } finally {
            push.endIdentityRetirement("alice")
        }
    }

    // --- F119 ---
    @Test
    fun `F119 durable follow-up outbox survives transient 503 and completes on drainPendingFollowUps`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joiner = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = owner)
        val now = System.currentTimeMillis()
        val groupId = UUID.randomUUID().toString()
        val ownedFlashGroup = FlashGroup(id = groupId, name = "Crew", ownerUid = "alice", isOwned = true)
        val link = PhoneGroupLink(owner.publicKey, GroupSignal(GroupSignal.Action.INVITE, groupId, now, "Crew", now / 1000))
        var online = false
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(store, ownedGroup = { ownedFlashGroup }) { _, f ->
            calls += f
            if (online) 204 to "" else 503 to ""
        }
        push.saveLink(link, "link-cred", now)

        // Incoming link redemption succeeds locally and burns the invite, while follow-ups fail with 503.
        val reqBox = link.request(joiner)
        val received = push.receive(mapOf("route" to link.route, "box" to reqBox))
        assertTrue(received.handled)
        received.followUps.forEach { it() }
        assertTrue("Failed follow-ups must stay in durable outbox", push.pendingOutboxCount() > 0)

        // Once connectivity returns, drainPendingFollowUps delivers CONFIRM + revokes link route and empties outbox.
        online = true
        calls.clear()
        assertTrue(push.drainPendingFollowUps())
        assertEquals(0, push.pendingOutboxCount())
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == link.route })
        assertTrue(calls.any { it["action"] == "group" && it["route"] == PeerChannel(owner, joiner.publicKey).destination })
    }

    // --- F148 ---
    @Test
    fun `F148 deletedAndNotify awaits delivery of FPG1 REMOVE before returning`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = owner)
        pair(owner, peer.publicKey)
        val groupId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val row = PhoneMembership(groupId, "Crew", peer.publicKey.web64(), owned = true, generation = now, state = State.MEMBER)
        prefs.edit().putString("groups.${owner.publicKey.web64()}", Json.encodeToString(listOf(row))).commit()

        val removePosted = CompletableDeferred<Unit>()
        val push = makePush(store) { _, fields ->
            if (fields["action"] == "group" && fields["route"] == PeerChannel(owner, peer.publicKey).destination) {
                removePosted.complete(Unit)
            }
            204 to ""
        }

        push.deletedAndNotify("alice", groupId)
        assertTrue("deletedAndNotify must await outbound FPG1 REMOVE delivery", removePosted.isCompleted)
        assertTrue(push.pendingDepartures(owner).isEmpty())
    }

    // --- F160 ---
    @Test
    fun `F160 backward wall-clock step keeps legacyLocal active during 30-day grace period`() {
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        val rotatedAt = 1_800_000_000_000L
        storeIdentity(store, "alice", current = current, legacy = legacy, rotatedAtMs = rotatedAt)
        pair(legacy, PublicKeyCryptography.generateAgreementKeyPair().publicKey)

        // Clock stepped backward by 1 hour relative to rotatedAt.
        val push = makePush(store, clockMs = { rotatedAt - 3_600_000L })
        assertTrue("Backward clock step must NOT expire legacyLocal", push.hasLegacyPeers())
        assertFalse(CloudPkiRepository.isLegacyGraceExpired(rotatedAt, rotatedAt - 3_600_000L))
        assertTrue(CloudPkiRepository.isLegacyGraceExpired(rotatedAt, rotatedAt + CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS + 1L))
    }

    // --- F170 & F171 ---
    @Test
    fun `F170 F171 unused viaLink departure cleans peer metadata and pruneRouteMetadata expires stale departures`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = owner)
        // Do NOT add to paired_phones -> viaLink-only peer!
        val groupId = UUID.randomUUID().toString()
        val now = 1_800_000_000_000L
        val peerId = peer.publicKey.web64()
        val ownerId = owner.publicKey.web64()
        val row = PhoneMembership(groupId, "Crew", peerId, owned = true, generation = now, state = State.MEMBER, viaLink = true)
        prefs.edit()
            .putString("groups.$ownerId", Json.encodeToString(listOf(row)))
            .putString("name.$ownerId.$peerId", "Nickname")
            .putString("profile.name.$ownerId.$peerId", "Remote Profile")
            .commit()

        val push = makePush(store, clockMs = { now })
        push.endMembership(row)
        // F170: metadata for unpaired viaLink peer cleaned when route retired.
        assertFalse(prefs.contains("name.$ownerId.$peerId"))
        assertFalse(prefs.contains("profile.name.$ownerId.$peerId"))

        // F171: stale departure older than 30d pruned by pruneRouteMetadata.
        val staleDep = PendingDepartureRecord(
            row = row.copy(state = State.CLOSED),
            action = GroupSignal.Action.REMOVE.name,
            signalId = UUID.randomUUID().toString(),
            sentAt = (now - 31L * 86_400_000L) / 1000L,
        )
        prefs.edit().putString("departures.$ownerId", Json.encodeToString(listOf(staleDep))).commit()
        push.pruneRouteMetadata(now)
        assertTrue(push.pendingDepartures(owner).isEmpty())
    }

    // --- F172 ---
    @Test
    fun `F172 rejected out-of-order FPG1 LEAVE does not burn signalId in replay history`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joiner = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = owner)
        pair(owner, joiner.publicKey)
        val groupId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val member = PhoneMembership(groupId, "Crew", joiner.publicKey.web64(), owned = true, generation = now, state = State.MEMBER)

        val push = makePush(store)
        val joinerChannel = PeerChannel(joiner, owner.publicKey)
        val leaveId = UUID.randomUUID()
        val leaveSignal = GroupSignal(GroupSignal.Action.LEAVE, groupId, now, sentAt = now / 1000, id = leaveId)
        val leaveBox = joinerChannel.sealBytes(leaveSignal.encode())

        // 1. Out-of-order LEAVE arrives before owner has created the membership row -> rejected by applyGroupSignal.
        val first = push.receive(mapOf("route" to joinerChannel.destination, "box" to leaveBox))
        assertFalse(first.handled)

        // 2. Owner persists the MEMBER row and the SAME leaveId is retried -> MUST be accepted!
        prefs.edit().putString("groups.${owner.publicKey.web64()}", Json.encodeToString(listOf(member))).commit()
        val retry = push.receive(mapOf("route" to joinerChannel.destination, "box" to leaveBox))
        assertTrue("Retried LEAVE with same signalId must not be poisoned by earlier rejection", retry.handled)
        assertTrue(push.memberships().isEmpty())
    }

    // --- F175 ---
    @Test
    fun `F175 Android FPD0 profile updates are accepted regardless of backward wall-clock steps`() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = local)
        pair(local, peer.publicKey)
        val push = makePush(store)
        val sender = PeerChannel(peer, local.publicKey)
        val nowSec = System.currentTimeMillis() / 1000

        // First FPD0 with future timestamp (+200s within 300s skew), then a second FPD0 with earlier timestamp (-600s).
        val firstBox = sender.sealBytes(PeerDriveInfo(email = "peer@example.com", displayName = "Old Name", sentAt = nowSec + 200, id = UUID.randomUUID()).encode())
        assertTrue(push.receive(mapOf("route" to sender.destination, "box" to firstBox)).handled)
        val secondBox = sender.sealBytes(PeerDriveInfo(email = "peer@example.com", displayName = "New Name", sentAt = nowSec - 600, id = UUID.randomUUID()).encode())
        assertTrue(push.receive(mapOf("route" to sender.destination, "box" to secondBox)).handled)
        assertEquals("New Name", prefs.getString("profile.name.${local.publicKey.web64()}.${peer.publicKey.web64()}", null))
    }

    // --- F204 ---
    @Test
    fun `F204 GroupSignal decode rejects Long MAX_VALUE generation`() {
        val nowSec = System.currentTimeMillis() / 1000
        val id = UUID.randomUUID()
        val group = UUID.randomUUID()
        val bad = ByteBuffer.allocate(53 + 4)
            .putInt(0x46504731)
            .put(GroupSignal.Action.INVITE.code.toByte())
            .putLong(nowSec)
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
            .putLong(group.mostSignificantBits).putLong(group.leastSignificantBits)
            .putLong(Long.MAX_VALUE)
            .put("Crew".encodeToByteArray())
            .array()
        assertTrue(runCatching { GroupSignal.decode(bad, nowSec) }.isFailure)
    }

    // --- F216 ---
    @Test
    fun `F216 createPhoneLink stamps registered on success and revokes route on mid-flight cancellation`() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val store = InMemorySecretKeyStore()
        storeIdentity(store, "alice", current = owner)
        val group = FlashGroup(id = UUID.randomUUID().toString(), name = "Weekend", ownerUid = "alice", isOwned = true)

        // 1. Success stamps registered.<hash>.
        val pushOk = makePush(store, ownedGroup = { group })
        val url = pushOk.createPhoneLink(group)
        val parsed = PhoneGroupLink.parse(url)
        assertTrue(prefs.all.keys.any { it.startsWith("registered.") })
        assertTrue(prefs.contains("invite.${owner.publicKey.web64()}.${parsed.route}"))

        // 2. Mid-flight cancellation after POST begins triggers NonCancellable revocation and does not persist link.
        prefs.edit().clear().commit()
        val postEntered = CompletableDeferred<Unit>()
        val releasePost = CompletableDeferred<Unit>()
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val pushCancel = makePush(store, ownedGroup = { group }) { _, fields ->
            calls += fields
            if (fields["action"] == "register") {
                postEntered.complete(Unit)
                releasePost.await()
            }
            204 to ""
        }
        val job = launch { pushCancel.createPhoneLink(group) }
        postEntered.await()
        job.cancel()
        releasePost.complete(Unit)
        job.join()

        assertTrue("Cancelled createPhoneLink must revoke registered link route", calls.any { it["action"] == "revoke" })
        assertTrue(prefs.all.keys.none { it.startsWith("invite.${owner.publicKey.web64()}.") })
    }
}
