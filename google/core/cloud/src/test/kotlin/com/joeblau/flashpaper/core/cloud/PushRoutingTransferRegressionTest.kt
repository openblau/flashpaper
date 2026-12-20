package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PushRoutingTransferRegressionTest {
    private data class Fixture(
        val uid: String,
        val scope: CoroutineScope,
        val keys: InMemorySecretKeyStore,
        val current: AgreementKeyPair,
        val push: PeerPush,
    )

    @Before
    fun clearTransferState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        app.getSharedPreferences("peer_push_v1", 0).edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
    }

    private fun makePush(
        uid: String,
        keys: InMemorySecretKeyStore,
        scope: CoroutineScope,
        ownedGroup: (String) -> FlashGroup? = { null },
        handler: (suspend (String, Map<String, String>) -> Pair<Int, String>)? = null,
    ): PeerPush {
        val app = RuntimeEnvironment.getApplication()
        return PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = keys,
            notifications = NotificationHelper(app, scope = scope, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = ownedGroup,
            onInbox = {},
            postForResponseOverride = handler,
            uid = { uid },
        )
    }

    private fun fixture(uid: String = "owner"): Fixture {
        val keys = InMemorySecretKeyStore()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        keys.storeAgreementKeyPair(current)
        keys.storeKey("pairing.$uid", current.publicKey)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return Fixture(uid, scope, keys, current, makePush(uid, keys, scope))
    }

    private fun seedMembership(fixture: Fixture, key: AgreementKeyPair = fixture.current): PhoneMembership {
        val row = PhoneMembership(
            group = UUID.randomUUID().toString(),
            title = "Crew",
            peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey.web64(),
            owned = false,
            generation = System.currentTimeMillis(),
            state = PhoneMembership.State.MEMBER,
            viaLink = true,
        )
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("peer_push_v1", 0)
        val slot = "groups." + key.publicKey.web64()
        val existing = prefs.getString(slot, null)?.let {
            phoneMembershipJson.decodeFromString<List<PhoneMembership>>(it)
        }.orEmpty()
        prefs.edit().putString(slot, phoneMembershipJson.encodeToString(existing + row)).commit()
        return row
    }

    @Test
    fun legacyRowsRequireOwnedUnexpiredIdentityAndRosterUsesArrivalOrder() = runBlocking {
        val fixture = fixture()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        fixture.keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
        fixture.keys.storeKey("legacyPairing.${fixture.uid}", legacy.publicKey)
        fixture.keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${System.currentTimeMillis()}")
        val row = seedMembership(fixture, legacy)

        assertEquals(listOf(row), fixture.push.memberships())
        val pki = CloudPkiRepository(fixture.keys, { fixture.uid })
        assertEquals(2, pki.localDecryptionKeyPairs().size)

        val payload = { name: String ->
            byteArrayOf(1, 0, 1, name.length.toByte()) + name.encodeToByteArray() + byteArrayOf(0, 0)
        }
        fixture.push.storeRoster(fixture.uid, row, sent = 2_000L, payload = payload("New arrival"))
        fixture.push.storeRoster(fixture.uid, row, sent = 1_000L, payload = payload("Latest arrival"))
        assertEquals("Latest arrival", fixture.push.phoneRoster(row)?.people?.single()?.displayName)

        fixture.keys.storeString(
            KeyStoreAliases.PKI_KEY_METADATA,
            "v2:${System.currentTimeMillis() - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS}",
        )
        val expired = makePush(fixture.uid, fixture.keys, fixture.scope)
        assertTrue(expired.memberships().isEmpty())
        assertEquals(1, pki.localDecryptionKeyPairs().size)

        fixture.keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${System.currentTimeMillis()}")
        fixture.keys.deleteKey("legacyPairing.${fixture.uid}")
        val unowned = makePush(fixture.uid, fixture.keys, fixture.scope)
        assertTrue(unowned.memberships().isEmpty())
        assertEquals(1, pki.localDecryptionKeyPairs().size)
        fixture.scope.cancel()
    }

    @Test
    fun deferredLegacyInviteIsRetriedAfterGroupRestoration() = runBlocking {
        val fixture = fixture()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        fixture.keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
        fixture.keys.storeKey("legacyPairing.${fixture.uid}", legacy.publicKey)
        fixture.keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${System.currentTimeMillis()}")
        val now = System.currentTimeMillis()
        val group = FlashGroup(UUID.randomUUID().toString(), "Crew", fixture.uid, isOwned = true)
        var restored = false
        val push = makePush(
            fixture.uid,
            fixture.keys,
            fixture.scope,
            ownedGroup = { id -> group.takeIf { restored && it.id == id } },
        ) { _, _ -> 204 to "" }
        val offer = GroupSignal(GroupSignal.Action.INVITE, group.id, now, group.name, now / 1000)
        val link = PhoneGroupLink(legacy.publicKey, offer)
        val claimant = PublicKeyCryptography.generateAgreementKeyPair()
        push.saveLink(link, "credential", now)
        val box = link.request(claimant)

        assertTrue(push.receive(mapOf("route" to link.route, "box" to box)).handled)
        assertTrue(push.memberships().isEmpty())
        restored = true
        push.retryLinkRequests()
        assertEquals(listOf(claimant.publicKey.web64()), push.memberships().map { it.peer })
        fixture.scope.cancel()
    }

    @Test
    fun currentIdentityProvidesSingleCanonicalPeerRoute() = runBlocking {
        val fixture = fixture()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        fixture.keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
        fixture.keys.storeKey("legacyPairing.${fixture.uid}", legacy.publicKey)
        fixture.keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${System.currentTimeMillis()}")
        val now = System.currentTimeMillis()
        val currentRow = PhoneMembership(UUID.randomUUID().toString(), "Current", peer.publicKey.web64(), false, now, PhoneMembership.State.MEMBER, viaLink = true)
        val legacyRow = PhoneMembership(UUID.randomUUID().toString(), "Legacy", peer.publicKey.web64(), false, now, PhoneMembership.State.MEMBER, viaLink = true)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0).edit()
            .putString("groups." + fixture.current.publicKey.web64(), phoneMembershipJson.encodeToString(listOf(currentRow)))
            .putString("groups." + legacy.publicKey.web64(), phoneMembershipJson.encodeToString(listOf(legacyRow)))
        prefs.commit()

        val channel = fixture.push.channel(fixture.uid, currentRow.peer)
        assertEquals(PeerChannel(fixture.current, peer.publicKey).incoming, channel.incoming)
        assertEquals(2, fixture.push.memberships().size)
        fixture.scope.cancel()
    }

    @Test
    fun duplicateEnqueuesAreSerializedAndFileForwardingUsesBoundedChunks() = runBlocking {
        val fixture = fixture()
        val row = seedMembership(fixture)
        val channel = fixture.push.channel(fixture.uid, row.peer)
        val id = UUID.randomUUID()
        val payload = ByteArray(MediaFrame.CHUNK + 37) { (it % 251).toByte() }

        listOf(
            async { fixture.push.media.enqueue(payload, 1, listOf(row), id = id) },
            async { fixture.push.media.enqueue(payload, 1, listOf(row), id = id) },
        ).awaitAll()

        val routeDir = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "peer-media/${channel.incoming}")
        val transferDir = File(routeDir, id.toString())
        assertEquals(setOf("0", MediaFrame.CHUNK.toString()), transferDir.listFiles().orEmpty().map { it.name }.toSet())
        assertTrue(routeDir.listFiles().orEmpty().none { it.name.startsWith(".") })

        val forwarded = File.createTempFile("forward", ".jpg").apply {
            writeBytes(payload)
            deleteOnExit()
        }
        val forwardedId = UUID.randomUUID()
        fixture.push.media.enqueue(forwarded, payload.size, 1, listOf(row), forwardedId, System.currentTimeMillis())
        val chunks = File(routeDir, forwardedId.toString()).listFiles().orEmpty().sortedBy { it.name.toInt() }
        assertEquals(2, chunks.size)
        val decoded = chunks.map { file ->
            val plain = PublicKeyCryptography.openSymmetric(file.readBytes(), channel.mediaSend)
            val frame = MediaFrame.decode(plain)
            assertEquals(forwardedId, frame.id)
            plain.copyOfRange(MediaFrame.HEADER, plain.size)
        }
        assertArrayEquals(payload, decoded.reduce { left, right -> left + right })
        fixture.scope.cancel()
    }

    @Test
    fun concurrentPeerListWritesRemainDurable() = runBlocking {
        val fixture = fixture()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val peerId = peer.web64()
        val encoder = java.util.Base64.getEncoder()
        val entry = encoder.encodeToString(fixture.current.publicKey) + "." + encoder.encodeToString(peer)
        RuntimeEnvironment.getApplication().getSharedPreferences("paired_phones", 0)
            .edit().putBoolean(entry, true).commit()

        (0 until 24).map { index ->
            async { fixture.push.saveList("list-$index", setOf(peerId)) }
        }.awaitAll()

        val restored = makePush(fixture.uid, fixture.keys, fixture.scope).contacts()
        assertEquals(24, restored.lists.size)
        assertTrue(restored.lists.values.all { it == setOf(peerId) })
        fixture.scope.cancel()
    }

    @Test
    fun relaySessionsAreSerializedPerRoute() = runBlocking {
        val fixture = fixture()
        var inside = 0
        var maximum = 0
        (0 until 6).map {
            async {
                fixture.push.media.withRouteSession("same-route") {
                    inside += 1
                    maximum = maxOf(maximum, inside)
                    delay(10)
                    inside -= 1
                }
            }
        }.awaitAll()
        assertEquals(1, maximum)
        fixture.scope.cancel()
    }

    @Test
    fun groupReplyNetworkWorkIsAwaitableByPushCaller() = runBlocking {
        val fixture = fixture()
        val sender = PublicKeyCryptography.generateAgreementKeyPair()
        val recipient = PublicKeyCryptography.generateAgreementKeyPair()
        val generation = System.currentTimeMillis()
        val group = UUID.randomUUID().toString()
        val rows = listOf(
            PhoneMembership(group, "Crew", sender.publicKey.web64(), true, generation, PhoneMembership.State.MEMBER, viaLink = true),
            PhoneMembership(group, "Crew", recipient.publicKey.web64(), true, generation, PhoneMembership.State.MEMBER, viaLink = true),
        )
        RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0).edit()
            .putString("groups." + fixture.current.publicKey.web64(), phoneMembershipJson.encodeToString(rows))
            .commit()
        val remote = PeerChannel(sender, fixture.current.publicKey)
        val signal = GroupSignal(GroupSignal.Action.SEND_TAP, group, generation, sentAt = generation / 1000)
        val calls = mutableListOf<Map<String, String>>()
        val push = makePush(fixture.uid, fixture.keys, fixture.scope) { _, fields ->
            calls.add(fields)
            204 to ""
        }

        val outcome = push.receive(mapOf("route" to remote.destination, "box" to remote.sealBytes(signal.encode())))
        assertTrue(outcome.handled)
        assertEquals(1, outcome.followUps.size)
        assertTrue(calls.isEmpty())
        outcome.followUps.forEach { it() }
        assertEquals(1, calls.size)
        assertEquals("notify", calls.single()["action"])
        fixture.scope.cancel()
    }

    @Test
    fun tokenRefreshReregistersActiveInvites() = runBlocking {
        val fixture = fixture()
        val calls = mutableListOf<Map<String, String>>()
        val push = makePush(fixture.uid, fixture.keys, fixture.scope) { _, fields ->
            calls.add(fields)
            204 to ""
        }
        val now = System.currentTimeMillis()
        val offer = GroupSignal(GroupSignal.Action.INVITE, UUID.randomUUID().toString(), now, "Crew", now / 1000)
        val link = PhoneGroupLink(fixture.current.publicKey, offer)
        push.saveLink(link, "synthetic-credential", now)

        CloudPushBridge.recordToken("token-a")
        push.refresh()
        CloudPushBridge.recordToken("token-b")
        push.refresh()

        val registrations = calls.filter { it["action"] == "register" && it["route"] == link.route }
        assertEquals(listOf("token-a", "token-b"), registrations.map { it["token"] })
        fixture.scope.cancel()
    }

    @Test
    fun membershipChangeDuringRegistrationRevokesObsoleteRoute() = runBlocking {
        val fixture = fixture()
        val row = seedMembership(fixture)
        val channel = fixture.push.channel(fixture.uid, row.peer)
        val calls = mutableListOf<Map<String, String>>()
        val push = makePush(fixture.uid, fixture.keys, fixture.scope) { _, fields ->
            calls.add(fields)
            if (fields["action"] == "register") {
                RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0)
                    .edit().remove("groups." + fixture.current.publicKey.web64()).commit()
            }
            204 to ""
        }
        CloudPushBridge.recordToken("token-membership-change")
        push.refresh()

        assertEquals(listOf("register", "revoke"), calls.map { it["action"] })
        assertEquals(channel.incoming, calls.single { it["action"] == "revoke" }["route"])
        fixture.scope.cancel()
    }

    /**
     * Pins the interleaving that made [membershipChangeDuringRegistrationRevokesObsoleteRoute] flaky
     * under full-suite load: the roster load started by media.refresh() reads the membership before
     * registration revokes it and publishes that snapshot after refresh() has invalidated the cache.
     * The stale snapshot must not drive a relay session for the revoked route.
     */
    @Test
    fun rosterLoadInFlightDuringRevocationNeverStartsAStream() = runBlocking {
        val fixture = fixture()
        seedMembership(fixture)
        val staleRead = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        val calls = java.util.Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val push = makePush(fixture.uid, fixture.keys, fixture.scope) { _, fields ->
            calls.add(fields)
            when (fields["action"]) {
                "register" -> {
                    // Let the background roster load read the still-present membership first.
                    staleRead.await(5, TimeUnit.SECONDS)
                    RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0)
                        .edit().remove("groups." + fixture.current.publicKey.web64()).commit()
                }
                "revoke" -> revoked.countDown()
            }
            204 to ""
        }
        push.afterMembershipsRead = { rows ->
            if (rows.isNotEmpty() && staleRead.count > 0) {
                staleRead.countDown()
                // Publish the pre-revocation snapshot only after refresh() has invalidated the cache.
                revoked.await(5, TimeUnit.SECONDS)
                Thread.sleep(300)
            }
        }
        CloudPushBridge.recordToken("token-stale-roster")
        push.refresh()

        assertEquals(0L, staleRead.count)
        assertEquals(listOf("register", "revoke"), calls.map { it["action"] })
        fixture.scope.cancel()
    }

    @Test
    fun forwardingWakeupsFinishBeforeEnqueueCompletes() = runBlocking {
        val fixture = fixture()
        val row = seedMembership(fixture)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val push = makePush(fixture.uid, fixture.keys, fixture.scope) { _, fields ->
            if (fields["action"] == "notify") {
                started.complete(Unit)
                release.await()
            }
            204 to ""
        }
        val enqueue = async { push.media.enqueue(byteArrayOf(1, 2, 3), 1, listOf(row)) }
        started.await()
        assertFalse(enqueue.isCompleted)
        release.complete(Unit)
        enqueue.await()
        fixture.scope.cancel()
    }

    @Test
    fun backgroundWaitersMatchRouteAndRecheckReceipts() {
        val fixture = fixture()
        val mediaId = UUID.randomUUID().toString()
        val first = fixture.push.media.installBackgroundWaiter("route-a", mediaId)!!
        val second = fixture.push.media.installBackgroundWaiter("route-b", mediaId)!!

        fixture.push.media.completeBackgroundWaiters("route-a", mediaId)
        assertTrue(first.isCompleted)
        assertFalse(second.isCompleted)

        val history = RuntimeEnvironment.getApplication().getSharedPreferences("peer_media_receipts", 0)
        history.edit().putString("ids.route-a", mediaId).commit()
        assertNull(fixture.push.media.installBackgroundWaiter("route-a", mediaId))

        val now = System.currentTimeMillis()
        listOf("route-a", "route-b").forEach { route ->
            fixture.push.recordPendingPeerMedia(
                fixture.uid,
                PendingPeerMediaRecord(mediaId, route, route, "Photo", timestampMs = now),
            )
        }
        assertTrue(fixture.push.markPendingPeerMediaResolved(fixture.uid, mediaId, route = "route-a"))
        val pending = fixture.push.activePendingNotificationItems()
        assertEquals(1, pending.size)
        assertEquals("route-b", pending.single().title)
        fixture.scope.cancel()
    }

    @Test
    fun cleanupPreservesDirectoriesWithActiveTransfers() = runBlocking {
        val fixture = fixture()
        val app = RuntimeEnvironment.getApplication()
        val oldTransfer = File(app.noBackupFilesDir, "peer-media/active-route/old-transfer").apply {
            mkdirs()
            File(this, "0").writeBytes(byteArrayOf(1))
            setLastModified(1L)
        }
        fixture.push.media.withRouteSession("active-route") {
            fixture.push.media.pruneExpiredTransfers()
            assertTrue(oldTransfer.exists())
        }
        fixture.push.media.pruneExpiredTransfers()
        assertFalse(oldTransfer.exists())
        fixture.scope.cancel()
    }

    @Test
    fun retiringLastRouteRemovesItsTransferDirectory() = runBlocking {
        val fixture = fixture()
        val row = seedMembership(fixture)
        val channel = fixture.push.channel(fixture.uid, row.peer)
        val id = UUID.randomUUID()
        fixture.push.media.enqueue(byteArrayOf(1, 2, 3), 1, listOf(row), id = id)
        val routeDir = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "peer-media/${channel.incoming}")
        assertTrue(routeDir.isDirectory)

        fixture.push.media.retireRoute(channel.incoming)
        val deadline = System.currentTimeMillis() + 5_000L
        while (routeDir.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertFalse(routeDir.exists())
        fixture.scope.cancel()
    }
}
