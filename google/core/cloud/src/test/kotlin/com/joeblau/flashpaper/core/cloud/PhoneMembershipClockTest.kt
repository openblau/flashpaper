package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.Companion.PENDING_WINDOW_MS
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import java.util.Base64
import java.util.UUID

/** #83 C0088: pending membership expiry runs on a locally persisted first-seen clock, not on the generation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneMembershipClockTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("peer_push_v1", 0)
    private val pairs get() = app.getSharedPreferences("paired_phones", 0)
    private val start = 1_800_000_000_000L
    private val day = 86_400_000L

    @Before @After
    fun clearState() {
        pairs.edit().clear().commit()
        prefs.edit().clear().commit()
    }

    private fun push(local: AgreementKeyPair, clock: () -> Long): PeerPush {
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.owner", local.publicKey)
        }
        return PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, ownedGroup = { null }, onInbox = {}, uid = { "owner" },
            clockMs = clock, postForResponseOverride = { _, _ -> 204 to "" },
        )
    }

    private fun pair(local: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        pairs.edit().putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
    }

    private fun stored(local: AgreementKeyPair): List<PhoneMembership> =
        prefs.getString("groups." + local.publicKey.web64(), null)
            ?.let { phoneMembershipJson.decodeFromString<List<PhoneMembership>>(it) }.orEmpty()

    private fun invite(group: String, generation: Long, now: Long) =
        GroupSignal(GroupSignal.Action.INVITE, group, generation, "Synthetic", sentAt = now / 1000).encode()

    private fun row(generation: Long, firstSeen: Long? = null, state: State = State.INVITED) =
        PhoneMembership(UUID.randomUUID().toString(), "Synthetic", "peer", false, generation, state, firstSeen = firstSeen)

    @Test fun futureStampedGenerationExpiresOneWindowAfterFirstSeen() {
        val ahead = row(generation = start + day)
        val seen = ahead.settled(start)
        assertEquals(start, seen.firstSeen)
        assertFalse(seen.expired(start + PENDING_WINDOW_MS))
        assertTrue(seen.expired(start + PENDING_WINDOW_MS + 1))
        // A stamp written while the clock ran 30 days ahead counts from the correction.
        val clamped = row(generation = start, firstSeen = start + 30 * day).settled(start)
        assertEquals(start, clamped.firstSeen)
        assertTrue(clamped.expired(start + PENDING_WINDOW_MS + 1))
        // A backwards jump can never make the elapsed time negative or revive a latched row.
        val lapsed = seen.settled(start + PENDING_WINDOW_MS + 1)
        assertTrue(lapsed.lapsed)
        assertTrue(lapsed.expired(start - 2 * day))
        assertFalse(row(generation = start, state = State.MEMBER).settled(start + 10 * day).expired(start + 10 * day))
        // The latch survives a later state change at the same generation, as on iOS.
        assertTrue(lapsed.copy(state = State.MEMBER).settled(start + 3 * day).lapsed)
    }

    @Test fun oldPersistedRowsDecodeAndCompareWithoutBookkeeping() {
        val legacy = """[{"group":"g","title":"Synthetic","peer":"p","owned":false,"generation":$start,"state":"INVITED","viaLink":true}]"""
        val decoded = phoneMembershipJson.decodeFromString<List<PhoneMembership>>(legacy).single()
        assertNull(decoded.firstSeen)
        assertFalse(decoded.lapsed)
        assertEquals(start, decoded.seen(start + 1000))
        assertEquals(start - day, decoded.copy(generation = start).seen(start - day))
        assertEquals(decoded, decoded.settled(start + 2 * day))
        assertEquals(decoded.hashCode(), decoded.settled(start + 2 * day).hashCode())
    }

    @Test fun persistedRowsAreStampedLatchedAndReinvitesStillWin() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        pair(local, peer)
        var now = start
        val push = push(local) { now }
        val group = UUID.randomUUID().toString()
        val future = start + day

        // Clock +1 day on the sender: the generation is a day ahead of this phone.
        val first = push.receiveOffer(invite(group, future, future), peer)
        assertEquals(future, first.generation)
        assertEquals(start, stored(local).single().firstSeen)
        now = start + PENDING_WINDOW_MS
        assertEquals(listOf(first), push.memberships())
        now = start + PENDING_WINDOW_MS + 1
        assertTrue(push.memberships().isEmpty())
        assertTrue(stored(local).single().lapsed)

        // A backwards clock jump does not resurrect the expired invitation.
        now = start - day
        assertTrue(push.memberships().isEmpty())
        assertTrue(stored(local).single().expired(now))

        // The same generation is still a replay; a higher generation still wins and gets its own clock.
        now = start + PENDING_WINDOW_MS + 1
        push.receiveOffer(invite(group, future, now), peer)
        assertTrue(stored(local).single().lapsed)
        assertTrue(push.memberships().isEmpty())
        val again = push.receiveOffer(invite(group, future + 1, now), peer)
        assertEquals(future + 1, again.generation)
        val fresh = stored(local).single()
        assertEquals(now, fresh.firstSeen)
        assertFalse(fresh.lapsed)
        assertEquals(listOf(again), push.memberships())
        assertTrue(runCatching { push.receiveOffer(invite(group, future, now), peer) }.isFailure)
    }

    @Test fun legacyPersistedRowKeepsItsGenerationWindow() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        var now = start
        val push = push(local) { now }
        val generation = start - 3_600_000L
        val legacy = """[{"group":"${UUID.randomUUID()}","title":"Synthetic","peer":"${PublicKeyCryptography.generateAgreementKeyPair().publicKey.web64()}",""" +
            """"owned":false,"generation":$generation,"state":"INVITED","viaLink":true}]"""
        prefs.edit().putString("groups." + local.publicKey.web64(), legacy).commit()

        assertEquals(1, push.memberships().size)
        assertEquals(generation, stored(local).single().firstSeen)
        now = generation + PENDING_WINDOW_MS + 1
        assertTrue(push.memberships().isEmpty())
        assertTrue(stored(local).single().lapsed)
    }

    @Test fun receiveOfferReturnsExistingActiveMemberAndStillRejectsClosedTombstone() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        pair(local, peer)
        val push = push(local) { start }
        assertTrue(push.hasPairingIdentity())

        val group = UUID.randomUUID().toString()
        val existing = PhoneMembership(group, "Friends", peer.web64(), owned = false, generation = start - 5_000L, state = State.MEMBER)
        prefs.edit().putString("groups." + local.publicKey.web64(), phoneMembershipJson.encodeToString(listOf(existing))).commit()

        // Re-pairing an already-joined group with a newer generation returns the existing membership instead of failing.
        val received = push.receiveOffer(invite(group, start, start), peer)
        assertEquals(existing, received)

        // A closed tombstone at >= offer generation still blocks replayed invitations.
        val closedGroup = UUID.randomUUID().toString()
        val tombstone = PhoneMembership(closedGroup, "Closed", peer.web64(), owned = false, generation = start, state = State.CLOSED)
        prefs.edit().putString("groups." + local.publicKey.web64(), phoneMembershipJson.encodeToString(listOf(tombstone))).commit()
        assertTrue(runCatching { push.receiveOffer(invite(closedGroup, start, start), peer) }.isFailure)

        // A session without an active cloud UID reports hasPairingIdentity = false.
        val signedOut = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, InMemorySecretKeyStore(),
            NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() },
            ownedGroup = { null }, onInbox = {}, uid = { null },
        )
        assertFalse(signedOut.hasPairingIdentity())
    }

    @Test fun joinGroupRetriesTransient404UntilOwnerRouteRegisters() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        pair(local, peer)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.owner", local.publicKey)
        }
        var attempts = 0
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, ownedGroup = { null }, onInbox = {}, uid = { "owner" },
            clockMs = { start },
            postForResponseOverride = { _, _ ->
                attempts += 1
                if (attempts < 3) 404 to "" else 204 to ""
            },
            joinRetryDelaysMs = listOf(1L, 1L, 1L),
        )
        val group = UUID.randomUUID().toString()
        val offer = push.receiveOffer(invite(group, start, start), peer)
        assertEquals(State.INVITED, offer.state)

        push.joinGroup(offer)
        assertEquals(3, attempts)
        assertEquals(State.JOINING, stored(local).single().state)
    }
}
