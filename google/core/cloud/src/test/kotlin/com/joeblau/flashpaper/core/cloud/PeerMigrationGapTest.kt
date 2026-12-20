package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Collections
import java.util.UUID

/** Integration coverage for the verified #85 gaps (peer migration, retirement, revocation, titles). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PeerMigrationGapTest {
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
        CloudPushBridge::class.java.getDeclaredField("latestFcmToken").apply { isAccessible = true }.set(null, null)
    }

    private class Harness(
        val push: PeerPush,
        val keys: InMemorySecretKeyStore,
        val requests: MutableList<Map<String, String>>,
        val scope: CoroutineScope,
    )

    private fun harness(
        current: AgreementKeyPair,
        uid: String = "owner",
        live: Boolean = false,
        clock: () -> Long = { System.currentTimeMillis() },
        groups: (String) -> FlashGroup? = { null },
        status: (Map<String, String>) -> Int = { 204 },
        configure: InMemorySecretKeyStore.() -> Unit = {},
    ): Harness {
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(current)
            storeKey("pairing.$uid", current.publicKey)
            configure()
        }
        val requests = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val scope = if (live) CoroutineScope(SupervisorJob() + Dispatchers.IO)
            else CoroutineScope(SupervisorJob()).apply { cancel() }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            scope, ownedGroup = groups, onInbox = {}, uid = { uid }, clockMs = clock,
            postForResponseOverride = { _, fields -> requests += fields; status(fields) to "" },
        )
        return Harness(push, keys, requests, scope)
    }

    private fun pair(local: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        pairs.edit().putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
    }

    private fun isPaired(local: AgreementKeyPair, peer: ByteArray): Boolean {
        val enc = Base64.getEncoder()
        return pairs.getBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), false)
    }

    private fun storeRows(key: AgreementKeyPair, rows: List<PhoneMembership>) {
        prefs.edit().putString("groups." + key.publicKey.web64(), phoneMembershipJson.encodeToString(rows)).commit()
    }

    private fun readRows(key: AgreementKeyPair): List<PhoneMembership> =
        prefs.getString("groups." + key.publicKey.web64(), null)
            ?.let { phoneMembershipJson.decodeFromString<List<PhoneMembership>>(it) }.orEmpty()

    private fun pendingRoutes(user: String = "owner"): List<String> =
        prefs.getString("pending.media.$user", null)
            ?.let { kotlinx.serialization.json.Json.decodeFromString<List<PendingPeerMediaRecord>>(it) }
            .orEmpty().map { it.route }

    @Test fun remotePeerRotationMovesReceiptsContactsAndPendingRoute() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val h = harness(local)
        pair(local, oldPeer)
        val owner = local.publicKey.web64()
        prefs.edit().putString("name.$owner.${oldPeer.web64()}", "Kitchen")
            .putStringSet("list.$owner.Family", setOf(oldPeer.web64())).commit()
        val row = PhoneMembership(UUID.randomUUID().toString(), "Crew", oldPeer.web64(), false,
            System.currentTimeMillis(), State.MEMBER)
        storeRows(local, listOf(row))
        val oldChannel = PeerChannel(local, oldPeer)
        val newChannel = PeerChannel(local, newPeer)
        receipts.edit().putString("ids.${oldChannel.incoming}", "seen-1").commit()
        h.push.recordPendingPeerMedia("owner", PendingPeerMediaRecord("m1", oldChannel.incoming, "Crew", "body",
            timestampMs = System.currentTimeMillis()))

        h.push.migrateRemotePeer(oldPeer, newPeer, local)

        assertTrue(h.push.media.alreadyReceived(newChannel.incoming, "seen-1"))
        assertEquals(listOf(newChannel.incoming), pendingRoutes())
        val contacts = h.push.contacts()
        assertEquals("Kitchen", contacts.names[newPeer.web64()])
        assertEquals(setOf(newPeer.web64()), contacts.lists["Family"])
        assertEquals(listOf(newPeer.web64()), readRows(local).map { it.peer })
        assertTrue(isPaired(local, newPeer) && !isPaired(local, oldPeer))
    }

    @Test fun localIdentityRotationMovesReceiptsContactsAndPendingRoute() = runBlocking {
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val other = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val h = harness(current)
        pair(legacy, peer)
        pair(legacy, other)
        val oldOwner = legacy.publicKey.web64()
        val newOwner = current.publicKey.web64()
        prefs.edit().putString("name.$oldOwner.${peer.web64()}", "Den")
            .putStringSet("list.$oldOwner.Family", setOf(peer.web64(), other.web64()))
            .putStringSet("list.$oldOwner.Solo", setOf(peer.web64())).commit()
        val row = PhoneMembership(UUID.randomUUID().toString(), "Crew", peer.web64(), true,
            System.currentTimeMillis(), State.MEMBER)
        storeRows(legacy, listOf(row))
        val oldChannel = PeerChannel(legacy, peer)
        val newChannel = PeerChannel(current, peer)
        receipts.edit().putString("ids.${oldChannel.incoming}", "seen-2").commit()
        h.push.recordPendingPeerMedia("owner", PendingPeerMediaRecord("m2", oldChannel.incoming, "Crew", "body",
            timestampMs = System.currentTimeMillis()))

        h.push.migrateLocalIdentity(peer, fromLegacy = legacy, toCurrent = current)

        assertTrue(h.push.media.alreadyReceived(newChannel.incoming, "seen-2"))
        assertEquals(listOf(newChannel.incoming), pendingRoutes())
        assertEquals("Den", prefs.getString("name.$newOwner.${peer.web64()}", null))
        assertFalse(prefs.contains("name.$oldOwner.${peer.web64()}"))
        assertEquals(setOf(peer.web64()), prefs.getStringSet("list.$newOwner.Family", null))
        assertEquals(setOf(other.web64()), prefs.getStringSet("list.$oldOwner.Family", null))
        assertEquals(setOf(peer.web64()), prefs.getStringSet("list.$newOwner.Solo", null))
        assertFalse(prefs.contains("list.$oldOwner.Solo"))
        assertEquals(listOf(row), readRows(current))
        assertTrue(readRows(legacy).isEmpty())
    }

    @Test fun unpairRetiresReceiptsAndRetriesAFailedRevoke() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        var online = false
        val h = harness(local, status = { if (online) 204 else 503 })
        pair(local, peer)
        val channel = PeerChannel(local, peer)
        receipts.edit().putString("ids.${channel.incoming}", "seen").putLong("updated.${channel.incoming}", 1L).commit()

        h.push.unpair(peer.web64())

        assertFalse(receipts.contains("ids.${channel.incoming}"))
        assertFalse(receipts.contains("updated.${channel.incoming}"))
        assertTrue(h.requests.any { it["action"] == "revoke" && it["route"] == channel.incoming })
        val pending = PeerPush.PENDING_REVOKE + channel.incoming
        assertTrue("a failed revoke must be persisted", prefs.contains(pending))

        h.requests.clear()
        online = true
        h.push.retryPendingRevocations()
        assertEquals(listOf(mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)), h.requests)
        assertFalse(prefs.contains(pending))
    }

    @Test fun pendingRevokeIsDroppedWhenTheRouteIsWantedAgainAndExpiresWithTheServerTtl() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val now = 1_800_000_000_000L
        val h = harness(local, clock = { now })
        val channel = PeerChannel(local, peer)
        prefs.edit().putString(PeerPush.PENDING_REVOKE + channel.incoming, "owner ${channel.owner} $now")
            .putString(PeerPush.PENDING_REVOKE + "stale", "owner cred ${now - 32L * 86_400_000L}").commit()
        pair(local, peer) // Re-paired before the retry ran.
        h.push.pruneRouteMetadata(now)
        assertFalse(prefs.contains(PeerPush.PENDING_REVOKE + "stale"))
        h.push.retryPendingRevocations()
        assertTrue(h.requests.isEmpty())
        assertFalse(prefs.contains(PeerPush.PENDING_REVOKE + channel.incoming))
    }

    @Test fun acknowledgementRetriesStopAfterTheReplayWindow() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        var now = 1_800_000_000_000L
        val h = harness(local, clock = { now }, status = { if (it["action"] == "revoke") 204 else 503 })
        pair(local, newPeer)
        val slot = "rotate.ack." + local.publicKey.web64() + "." + oldPeer.web64()
        // A slot written before the bound existed gets its first-attempt time on the next pass.
        prefs.edit().putString(slot, newPeer.web64() + " " + UUID.randomUUID()).commit()
        h.push.completePendingHandoffs("owner", "token")
        assertEquals(3, prefs.getString(slot, null)?.split(' ')?.size)
        val attempts = h.requests.count { it["action"] == "register" }
        assertTrue(attempts >= 1)

        now += PeerPush.ACK_RETRY_WINDOW_MS - 1
        h.push.completePendingHandoffs("owner", "token")
        assertTrue(prefs.contains(slot))

        now += 2
        h.requests.clear()
        h.push.completePendingHandoffs("owner", "token")
        assertFalse(prefs.contains(slot))
        assertTrue(h.requests.none { it["action"] == "register" || it["action"] == "silent" })
        val oldChannel = PeerChannel(local, oldPeer)
        assertTrue(h.requests.any { it["action"] == "revoke" && it["route"] == oldChannel.incoming })

        // pruneRouteMetadata stamps legacy slots and is the backstop for inactive identities.
        val orphan = "rotate.ack.orphan.peer"
        prefs.edit().putString(orphan, "x " + UUID.randomUUID()).commit()
        h.push.pruneRouteMetadata(now)
        assertEquals("$now", prefs.getString(orphan, null)?.split(' ')?.get(2))
        h.push.pruneRouteMetadata(now + 2 * PeerPush.ACK_RETRY_WINDOW_MS + 1)
        assertFalse(prefs.contains(orphan))
    }

    @Test fun keyResetLeavesAnotherIdentitysStateIntact() = runBlocking {
        val mine = PublicKeyCryptography.generateAgreementKeyPair()
        val theirs = PublicKeyCryptography.generateAgreementKeyPair()
        val myPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val theirPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        CloudPushBridge.recordToken("token")
        val h = harness(mine)
        pair(mine, myPeer)
        pair(theirs, theirPeer)
        val me = mine.publicKey.web64()
        val them = theirs.publicKey.web64()
        val theirRow = PhoneMembership(UUID.randomUUID().toString(), "Theirs", theirPeer.web64(), false,
            System.currentTimeMillis(), State.MEMBER)
        storeRows(theirs, listOf(theirRow))
        val myChannel = PeerChannel(mine, myPeer)
        val theirChannel = PeerChannel(theirs, theirPeer)
        receipts.edit().putString("ids.${theirChannel.incoming}", "kept").putString("ids.${myChannel.incoming}", "gone")
            .commit()
        val fp = { text: String ->
            java.security.MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).web64()
        }
        prefs.edit()
            .putString("name.$me.${myPeer.web64()}", "Mine").putStringSet("list.$me.L", setOf(myPeer.web64()))
            .putString("name.$them.${theirPeer.web64()}", "Theirs").putStringSet("list.$them.L", setOf(theirPeer.web64()))
            .putString("received." + fp(theirChannel.incoming), "a:1").putString("received." + fp(myChannel.incoming), "b:1")
            .putLong("registered." + fp("token" + theirChannel.incoming), 1L)
            .putLong("registered." + fp("token" + myChannel.incoming), 1L)
            .putLong("rotate.sent.${theirPeer.web64()}", 1L).putLong("rotate.sent.${myPeer.web64()}", 1L)
            .commit()

        h.push.revokeAllForKeyReset()

        assertFalse(prefs.contains("name.$me.${myPeer.web64()}"))
        assertFalse(prefs.contains("list.$me.L"))
        assertFalse(prefs.contains("received." + fp(myChannel.incoming)))
        assertFalse(prefs.contains("registered." + fp("token" + myChannel.incoming)))
        assertFalse(prefs.contains("rotate.sent.${myPeer.web64()}"))
        assertFalse(receipts.contains("ids.${myChannel.incoming}"))
        assertFalse(isPaired(mine, myPeer))

        assertEquals("Theirs", prefs.getString("name.$them.${theirPeer.web64()}", null))
        assertEquals(setOf(theirPeer.web64()), prefs.getStringSet("list.$them.L", null))
        assertTrue(prefs.contains("received." + fp(theirChannel.incoming)))
        assertTrue(prefs.contains("registered." + fp("token" + theirChannel.incoming)))
        assertTrue(prefs.contains("rotate.sent.${theirPeer.web64()}"))
        assertEquals(listOf(theirRow), readRows(theirs))
        assertEquals("kept", receipts.getString("ids.${theirChannel.incoming}", null))
        assertTrue(isPaired(theirs, theirPeer))
    }

    @Test fun groupRenamesReachMembersAndPendingInvitesWhateverTheIdCase() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val linked = PublicKeyCryptography.generateAgreementKeyPair()
        val invited = PublicKeyCryptography.generateAgreementKeyPair()
        val id = UUID.randomUUID().toString()
        val group = FlashGroup(id.uppercase(), "  New\u202E name ", "owner", isOwned = true)
        val h = harness(local, live = true, groups = { group })
        try {
            pair(local, invited.publicKey)
            val now = System.currentTimeMillis()
            val member = PhoneMembership(id.lowercase(), "Old", linked.publicKey.web64(), true, now, State.MEMBER, viaLink = true)
            val pending = PhoneMembership(id.uppercase(), "Old", invited.publicKey.web64(), true, now, State.INVITED)
            storeRows(local, listOf(member, pending))

            h.push.syncGroupTitles(listOf(group))

            assertEquals(listOf("New name", "New name"), readRows(local).map { it.title })
            val deadline = System.currentTimeMillis() + 5_000
            while (h.requests.count { it["action"] == "group" } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
            val updates = h.requests.filter { it["action"] == "group" }.map { request ->
                val receiver = listOf(linked, invited).firstNotNullOf { key ->
                    runCatching { PeerChannel(key, local.publicKey) }.getOrNull()?.takeIf { it.incoming == request["route"] }
                }
                GroupSignal.decode(receiver.decrypt(request.getValue("box")), now / 1000)
            }
            assertEquals(2, updates.size)
            assertTrue(updates.all { it.action == GroupSignal.Action.UPDATE && it.title == "New name" })

            // Receivers apply the rename to pending and confirmed rows alike.
            val signal = updates.first()
            for (state in listOf(State.INVITED, State.JOINING, State.MEMBER)) {
                val row = PhoneMembership(signal.group, "Old", "p", false, signal.generation, state)
                assertEquals("New name", applyGroupSignal(listOf(row), "p", signal, now)?.entry?.title)
            }
        } finally {
            h.scope.cancel()
        }
    }

    @Test fun ownerAnswersRosterRequestsWithAnAuthorizedSnapshotAndThrottles() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val requester = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val other = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val id = UUID.randomUUID().toString()
        val group = FlashGroup(id, "Crew", "owner", isOwned = true,
            members = listOf(GroupMember("owner", "Ada", isOwner = true)))
        val h = harness(local, groups = { group })
        pair(local, requester)
        pair(local, other)
        val now = System.currentTimeMillis()
        val asking = PhoneMembership(id, "Crew", requester.web64(), true, now, State.MEMBER)
        val peerRow = PhoneMembership(id, "Crew", other.web64(), true, now, State.MEMBER)
        storeRows(local, listOf(asking, peerRow))

        val payload = h.push.rosterSnapshot("owner", asking)
        assertNotNull(payload)
        // Owner first, the other member with the Member fallback label, and never the requester.
        val roster = decodePhoneRoster(payload!!)
        assertEquals(listOf("Ada", "Member"), roster.people.map { it.displayName })
        assertEquals(listOf(true, false), roster.people.map { it.isOwner })
        assertNull(h.push.rosterSnapshot("owner", asking.copy(state = State.INVITED)))
        assertNull(h.push.rosterSnapshot("someone-else", asking))
    }

    @Test fun ownerMintedLinksSurviveAWallClockRollback() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joiner = PublicKeyCryptography.generateAgreementKeyPair()
        val real = 1_800_000_000_000L
        val rolledBack = real - 3 * 86_400_000L
        val h = harness(owner, clock = { rolledBack })
        val id = UUID.randomUUID().toString()
        val slot = "invite.generation." + owner.publicKey.web64() + "." + id
        prefs.edit().putLong(slot, real).commit()
        val generation = h.push.nextInvitationGeneration(owner, id, rolledBack)
        assertTrue(generation > real)
        val link = PhoneGroupLink(owner.publicKey, GroupSignal(GroupSignal.Action.INVITE, id, generation, "Crew", generation / 1000))
        h.push.saveLink(link, "credential", rolledBack)

        // Parsed at the rolled-back clock, the owner's own link stays valid and is not pruned/revoked.
        assertEquals(link.route, PhoneGroupLink.parse(link.url, rolledBack, ownerMinted = true).route)
        h.push.pruneRouteMetadata(rolledBack)
        assertTrue(prefs.contains("invite." + owner.publicKey.web64() + "." + link.route))
        assertTrue(h.requests.isEmpty())
        // A JOIN echoing the link is still accepted by the owner at that clock.
        assertArrayEquals(joiner.publicKey, link.claimant(link.request(joiner), owner, rolledBack))
        // Untrusted receivers keep the future-date bound, and a really expired link is still pruned.
        assertTrue(runCatching { PhoneGroupLink.parse(link.url, rolledBack) }.isFailure)
        assertTrue(runCatching { PhoneGroupLink.parse(link.url, generation + 86_400_001L, ownerMinted = true) }.isFailure)
    }

    @Test fun preUpgradeInviteTitlesAreNormalizedOnReceiveButLegacyLinksAreRejected() {
        val now = System.currentTimeMillis()
        val group = UUID.randomUUID()
        fun legacyInvite(title: String): ByteArray {
            val name = title.encodeToByteArray()
            return ByteBuffer.allocate(53 + name.size).putInt(0x46504731).put(1.toByte()).putLong(now / 1000)
                .putLong(1).putLong(2).putLong(group.mostSignificantBits).putLong(group.leastSignificantBits)
                .putLong(now).put(name).array()
        }
        // Old clients: no control/bidi filtering and no re-trim after the 110-byte cut.
        val cases = mapOf(
            "Team\u0007 \u202Eone" to "Team one",
            "a".repeat(109) + " " to "a".repeat(109),
            " Crew\u2066" to "Crew",
        )
        for ((raw, expected) in cases) {
            val signal = GroupSignal.decode(legacyInvite(raw), now / 1000)
            assertEquals(expected, signal.title)
            val update = legacyInvite(raw).also { it[4] = 10 }
            assertEquals(expected, GroupSignal.decode(update, now / 1000).title)
            val owner = PublicKeyCryptography.generateAgreementKeyPair().publicKey
            val url = PhoneGroupLink.WEB + (owner + legacyInvite(raw)).web64()
            // The link route is a digest of the exact bytes, so a re-normalized link would misroute.
            assertTrue(runCatching { PhoneGroupLink.parse(url, now) }.isFailure)
        }
    }

    @Test fun sharedTitleAndSenderNormalizationFixturesMatchIos() {
        // Byte-identical expectations live in SpotifyAndGroupTests.sharedNormalizationFixtures.
        val titles = listOf(
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Crew" to "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Crew",
            "\u202EevilTitle\u2066x\u2069" to "evilTitlex",
            "a\u0000b\u0007c\u0085d" to "abcd",
            "Zero\u200BWidth\u00ADSoft\uFEFFEnd" to "Zero\u200BWidth\u00ADSoft\uFEFFEnd",
            "a".repeat(109) + " b" to "a".repeat(109),
            "a".repeat(108) + "\uD83C\uDF0E" to "a".repeat(108),
            " \t " to "Group",
            "  Team \u0009" to "Team",
        )
        for ((input, expected) in titles) {
            assertEquals(input, expected, normalizeGroupTitle(input))
            assertArrayEquals(expected.encodeToByteArray(), normalizeGroupTitle(input).encodeToByteArray())
        }
        val senders = listOf(
            "iPhone" to "", "FLASHPAPER user" to "", "Android" to "", "-" to "", "flashpaper Member" to "",
            "Ada\u200D\u202E" to "Ada\u200D",
            "b".repeat(130) to "b".repeat(109),
            "\u00E9".repeat(60) to "\u00E9".repeat(54),
        )
        for ((input, expected) in senders) assertEquals(input, expected, FlashPreview.from(input, 1).sender)
    }

    @Test fun membershipHistoryMergeMatchesIosFixture() {
        // Same sequences as CameraEditorAndGridTests.sharedMembershipMergeFixture.
        val g = UUID.fromString("12345678-abcd-4000-8000-000000000001").toString()
        fun row(generation: Long, state: State, title: String = "t") = PhoneMembership(g, title, "p", false, generation, state)
        val cases = listOf(
            listOf(row(10, State.MEMBER), row(20, State.INVITED)) to row(20, State.INVITED),
            listOf(row(20, State.INVITED), row(10, State.MEMBER)) to row(20, State.INVITED),
            listOf(row(10, State.MEMBER), row(10, State.CLOSED)) to row(10, State.CLOSED),
            listOf(row(10, State.CLOSED), row(10, State.MEMBER)) to row(10, State.CLOSED),
            listOf(row(10, State.INVITED), row(10, State.JOINING)) to row(10, State.JOINING),
            listOf(row(10, State.JOINING), row(10, State.INVITED)) to row(10, State.JOINING),
            listOf(row(10, State.INVITED, "a"), row(10, State.INVITED, "b")) to row(10, State.INVITED, "b"),
            listOf(row(10, State.MEMBER, "a"), row(10, State.MEMBER, "b")) to row(10, State.MEMBER, "b"),
        )
        for ((input, expected) in cases) assertEquals(listOf(expected), mergeMembershipHistory(input))
    }

    @Test fun receiptHistoriesWithoutAStampStartExpiringAndExpiredInvitesAreRevoked() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val now = 1_800_000_000_000L
        val h = harness(owner, live = true, clock = { now })
        try {
            receipts.edit().putString("ids.legacy", "a").putStringSet("older", setOf("b")).commit()
            h.push.media.pruneRouteMetadata(now)
            assertEquals(now, receipts.getLong("updated.legacy", 0L))
            assertEquals(now, receipts.getLong("updated.older", 0L))
            h.push.media.pruneRouteMetadata(now + 2 * PeerDriveMedia.DAY_MS + 1)
            assertFalse(receipts.contains("ids.legacy"))
            assertFalse(receipts.contains("older"))

            val old = now - 2 * 86_400_000L
            val link = PhoneGroupLink(owner.publicKey,
                GroupSignal(GroupSignal.Action.INVITE, UUID.randomUUID().toString(), old, "Crew", old / 1000))
            val slot = "invite." + owner.publicKey.web64() + "." + link.route
            prefs.edit().putString(slot, link.url + " cred").commit()
            h.push.pruneRouteMetadata(now)
            assertFalse(prefs.contains(slot))
            val deadline = System.currentTimeMillis() + 5_000
            while (h.requests.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(listOf(mapOf("action" to "revoke", "route" to link.route, "owner" to "cred")), h.requests.toList())
        } finally {
            h.scope.cancel()
        }
    }

    @Test fun legacyRetirementUsesTheLockedRetirePath() = runBlocking {
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val h = harness(current, status = { 503 }) {
            storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
            storeKey("legacyPairing.owner", legacy.publicKey)
        }
        pair(legacy, peer)
        val channel = PeerChannel(legacy, peer)
        receipts.edit().putString("ids.${channel.incoming}", "x").commit()
        h.push.revokeLegacyRoutes()
        assertFalse(receipts.contains("ids.${channel.incoming}"))
        assertTrue(prefs.contains(PeerPush.PENDING_REVOKE + channel.incoming))
    }

    @Test fun replayEvidenceIsBoundedByTheWindowNotACountLikeIos() {
        val h = harness(PublicKeyCryptography.generateAgreementKeyPair())
        val now = 1_800_000_000_000L
        for (index in 0 until 4_100) assertTrue(h.push.recordReplayId("id-$index", "received.burst", now))
        assertFalse("an early ID must stay rejected inside the window", h.push.recordReplayId("id-0", "received.burst", now + 1))
        assertTrue(h.push.recordReplayId("id-0", "received.burst", now + 2 * 86_400_000L + 1))
    }

    @Test fun repeatDriveInfoNudgeRepliesAfterCooldownEvenWhenEmailAlreadyKnown() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        var nowMs = 1_800_000_000_000L
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.owner", local.publicKey)
        }
        val requests = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val drive = object : PeerDriveTransport {
                override fun readerEmail(uid: String): String = "android@example.com"
                override suspend fun upload(
                    uid: String,
                    recipients: Set<String>,
                    ciphertext: ByteArray,
                    transferId: String,
                    kind: String,
                ): String = "file-1"

                override suspend fun download(uid: String, fileId: String, limit: Long): ByteArray = ByteArray(0)
                override suspend fun delete(uid: String, fileId: String) = Unit
                override suspend fun pruneExpired(uid: String, maxAgeMs: Long) = Unit
            }
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedOut),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { null },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, fields -> requests += fields; 204 to "" },
                uid = { "owner" },
                clockMs = { nowMs },
            )
            pair(local, peer.publicKey)
            val peerId = peer.publicKey.web64()
            val ownerId = local.publicKey.web64()
            val channelFromPeer = PeerChannel(peer, local.publicKey)

            // First FPD0 from peer records their email and replies with ours.
            val firstBox = channelFromPeer.sealBytes(
                PeerDriveInfo(email = "iphone@example.com", sentAt = System.currentTimeMillis() / 1000).encode(),
            )
            val first = push.receive(mapOf("route" to channelFromPeer.destination, "box" to firstBox))
            assertTrue(first.handled)
            assertEquals("iphone@example.com", push.driveEmail("owner", peerId))
            assertEquals(1, first.followUps.size)
            first.followUps.forEach { it() }
            assertEquals(1, requests.count { it["action"] == "silent" })

            // Immediate repeat within cooldown does NOT ping-pong.
            assertFalse(push.shouldReplyDriveInfo(ownerId, peerId, nowMs + 10_000L, hadEmail = true))

            // Repeat FPD0 nudge after cooldown (>30s) DOES reply even though peer's email is already stored.
            nowMs += PeerPush.DRIVE_INFO_REPLY_COOLDOWN_MS + 1_000L
            assertTrue(push.shouldReplyDriveInfo(ownerId, peerId, nowMs, hadEmail = true))
            val nudgeBox = channelFromPeer.sealBytes(
                PeerDriveInfo(email = "iphone@example.com", sentAt = System.currentTimeMillis() / 1000).encode(),
            )
            val nudge = push.receive(mapOf("route" to channelFromPeer.destination, "box" to nudgeBox))
            assertTrue(nudge.handled)
            assertEquals(1, nudge.followUps.size)
            nudge.followUps.forEach { it() }
            assertEquals(2, requests.count { it["action"] == "silent" })
        } finally {
            scope.cancel()
        }
    }

    @Test fun sendMediaSkipsFirestoreRosterLookupForPhoneOnlyAndUnpublishedPrivateGroups() = runBlocking {
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(app.cacheDir, "phone-send-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(root, "prefs.preferences_pb") },
            )
            val auth = GoogleAuthRepository(dataStore = dataStore, ioDispatcher = Dispatchers.IO, scope = scope)
            val user = auth.signInWithGoogle("tok", "Doodle", "android@example.com", null).getOrThrow()
            val keys = InMemorySecretKeyStore()
            val pki = CloudPkiRepository(keys, { user.uid }, remoteBackendOverride = InMemoryRemotePkiStoreBackend())
            pki.ensureKeysBootstrapped().getOrThrow()
            val local = requireNotNull(keys.readAgreementKeyPair())
            keys.storeKey("pairing.${user.uid}", local.publicKey)

            val uploads = Collections.synchronizedList(mutableListOf<Set<String>>())
            val pushRequests = Collections.synchronizedList(mutableListOf<Map<String, String>>())
            val drive = object : PeerDriveTransport {
                override fun readerEmail(uid: String): String = "android@example.com"
                override suspend fun upload(
                    uid: String,
                    recipients: Set<String>,
                    ciphertext: ByteArray,
                    transferId: String,
                    kind: String,
                ): String {
                    uploads += recipients
                    return "drive_file_${uploads.size}"
                }

                override suspend fun download(uid: String, fileId: String, limit: Long): ByteArray = ByteArray(0)
                override suspend fun delete(uid: String, fileId: String) = Unit
                override suspend fun pruneExpired(uid: String, maxAgeMs: Long) = Unit
            }

            val peerId = peer.publicKey.web64()
            val receivedGroupUuid = UUID.randomUUID().toString()
            val ownedGroupUuid = UUID.randomUUID().toString()
            val ownedGroup = FlashGroup(
                id = ownedGroupUuid,
                name = "Private Crew",
                ownerUid = user.uid,
                isOwned = true,
                shareUrl = null,
                members = listOf(GroupMember(uid = user.uid, displayName = "Doodle", isOwner = true, isAccepted = true)),
            )
            val push = PeerPush(
                authState = auth.authState,
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { id -> if (id.equals(ownedGroupUuid, true)) ownedGroup else null },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, fields -> pushRequests += fields; 204 to "" },
                uid = { user.uid },
            )
            pair(local, peer.publicKey)
            push.rememberDriveEmail("iphone@example.com", peerId, local)
            val nowMs = System.currentTimeMillis()
            val receivedMembership = PhoneMembership(
                group = receivedGroupUuid,
                title = "Googl",
                peer = peerId,
                owned = false,
                generation = nowMs,
                state = State.MEMBER,
            )
            val ownedMembership = PhoneMembership(
                group = ownedGroupUuid,
                title = "Private Crew",
                peer = peerId,
                owned = true,
                generation = nowMs,
                state = State.MEMBER,
            )
            prefs.edit().putString(
                "groups." + local.publicKey.web64(),
                phoneMembershipJson.encodeToString(listOf(receivedMembership, ownedMembership)),
            ).commit()

            val receivedGroup = FlashGroup(
                id = receivedMembership.cameraId,
                name = "Googl",
                ownerUid = "phone.$peerId",
                isOwned = false,
            )
            assertFalse(receivedGroup.hasCloudGroupDocument())
            assertFalse(ownedGroup.hasCloudGroupDocument())
            assertTrue(ownedGroup.copy(shareUrl = "https://flashpaper.app/join/abc").hasCloudGroupDocument())
            assertTrue(
                ownedGroup.copy(
                    members = ownedGroup.members + GroupMember("other-android", "Friend", isOwner = false, isAccepted = true),
                ).hasCloudGroupDocument(),
            )
            assertTrue(
                FlashGroup(id = "shared-firestore-id", name = "Shared", ownerUid = "other-android", isOwned = false)
                    .hasCloudGroupDocument(),
            )

            // Fails if CloudMessageRepository touches Firestore for phone-only or unpublished private groups.
            val forbiddenFirestore = object : RemoteMessageStoreBackend by InMemoryMessageStoreBackend() {
                override suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> {
                    throw CloudSyncError.PermissionDenied("PERMISSION_DENIED: Missing or insufficient permissions.")
                }
            }
            val messages = CloudMessageRepository(
                dataStore = dataStore,
                rootDir = root,
                authRepository = auth,
                pkiRepository = pki,
                groupsProvider = { listOf(ownedGroup) },
                peerPush = push,
                remoteBackendOverride = forbiddenFirestore,
                scope = scope,
            )
            val photo = File(root, "photo.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())) }

            messages.sendMedia(photo, CaptureMediaType.PHOTO, receivedGroup, PlaybackMetadata()).getOrThrow()
            messages.sendMedia(photo, CaptureMediaType.PHOTO, ownedGroup, PlaybackMetadata()).getOrThrow()
            assertEquals(listOf(setOf("iphone@example.com"), setOf("iphone@example.com")), uploads.toList())
            assertEquals(2, pushRequests.count { it["action"] == "notify" })
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
