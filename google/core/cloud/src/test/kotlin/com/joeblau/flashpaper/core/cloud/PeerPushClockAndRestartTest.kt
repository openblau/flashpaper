package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PeerPushClockAndRestartTest {
    @Before
    fun clearTransferState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        app.getSharedPreferences("peer_push_v1", 0).edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
    }

    private fun push(
        context: Context,
        keys: InMemorySecretKeyStore,
        scope: CoroutineScope,
        ownedGroup: (String) -> FlashGroup? = { null },
        handler: (suspend (String, Map<String, String>) -> Pair<Int, String>)? = null,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ): PeerPush {
        val app = RuntimeEnvironment.getApplication()
        return PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = context,
            keyStore = keys,
            notifications = NotificationHelper(app, scope = scope, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = ownedGroup,
            onInbox = {},
            postForResponseOverride = handler,
            uid = { USER },
            clockMs = clockMs,
        )
    }

    private fun identity(): Pair<InMemorySecretKeyStore, AgreementKeyPair> {
        val keys = InMemorySecretKeyStore()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        keys.storeAgreementKeyPair(current)
        keys.storeKey("pairing.$USER", current.publicKey)
        return keys to current
    }

    private fun seedLinkedMember(key: AgreementKeyPair): String {
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey.web64()
        val row = PhoneMembership(
            group = UUID.randomUUID().toString(),
            title = "Crew",
            peer = peer,
            owned = false,
            generation = System.currentTimeMillis(),
            state = PhoneMembership.State.MEMBER,
            viaLink = true,
        )
        RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0).edit()
            .putString("groups." + key.publicKey.web64(), phoneMembershipJson.encodeToString(listOf(row)))
            .commit()
        return peer
    }

    @Test
    fun invitationStampedAheadExpiresOneDayAfterClockCorrection() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, current) = identity()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val day = 86_400_000L
        val now = 1_800_000_000_000L
        val ahead = now + 30 * day
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey.web64()
        // Stored while this phone's clock ran 30 days ahead, so the first-seen stamps are in the future.
        fun row(title: String, owned: Boolean, generation: Long, state: PhoneMembership.State) =
            PhoneMembership(UUID.randomUUID().toString(), title, peer, owned, generation, state, viaLink = true,
                firstSeen = minOf(generation, ahead))
        val seeded = listOf(
            row("Owned", true, ahead, PhoneMembership.State.INVITED),
            row("Received", false, ahead, PhoneMembership.State.INVITED),
            row("Member", false, ahead, PhoneMembership.State.MEMBER),
            row("Current", true, now - 1_000L, PhoneMembership.State.INVITED),
        )
        val prefs = app.getSharedPreferences("peer_push_v1", 0)
        val slot = "groups." + current.publicKey.web64()
        prefs.edit().putString(slot, phoneMembershipJson.encodeToString(seeded)).commit()
        fun stored() = phoneMembershipJson.decodeFromString<List<PhoneMembership>>(prefs.getString(slot, null)!!)
            .associateBy { it.title }
        var clock = now
        val push = push(app, keys, scope, clockMs = { clock })
        try {
            // Unpersisted, the clamp would restart from every read and the invitation would never lapse.
            assertFalse(seeded[0].expired(now + 2 * day))

            push.clampMembershipClock()
            val rows = stored()
            // Generation is still the identity and ordering stamp; only the local first-seen stamp moved (#83 C0088).
            assertEquals(ahead, rows.getValue("Owned").generation)
            assertEquals(now, rows.getValue("Owned").firstSeen)
            assertEquals(now, rows.getValue("Received").firstSeen)
            assertEquals(now - 1_000L, rows.getValue("Current").firstSeen)
            assertEquals(seeded[2], rows.getValue("Member"))
            assertEquals(seeded[3], rows.getValue("Current"))
            for (title in listOf("Owned", "Received")) {
                assertFalse(rows.getValue(title).expired(now + day))
                assertTrue(rows.getValue(title).expired(now + day + 1))
            }
            assertFalse(rows.getValue("Member").expired(now + 365 * day))

            // A later sweep with a sane clock leaves the stamp alone, so the day is not restarted.
            clock = now + day / 2
            push.clampMembershipClock()
            assertEquals(now, stored().getValue("Owned").firstSeen)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun routeRegistrationThrottleDoesNotHoldAfterClockRollback() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, current) = identity()
        val peer = seedLinkedMember(current)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val start = System.currentTimeMillis()
        var now = start
        val push = push(app, keys, scope, handler = { _, fields -> calls += fields; 204 to "" }, clockMs = { now })
        val route = push.channel(USER, peer).incoming
        fun registrations() = calls.count { it["action"] == "register" && it["route"] == route }
        try {
            CloudPushBridge.recordToken("token-clock-rollback")
            push.refresh()
            assertEquals(1, registrations())

            now = start + 3_600_000L
            push.refresh()
            assertEquals("A fresh registration is still throttled", 1, registrations())

            // The clock moves two days back: the stored stamp is now in the future.
            now = start - 2 * 86_400_000L
            push.refresh()
            assertEquals("A future stamp must not hold registration off", 2, registrations())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyRotationResendDoesNotHoldAfterClockRollback() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, _) = identity()
        val start = System.currentTimeMillis()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
        keys.storeKey("legacyPairing.$USER", legacy.publicKey)
        keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${start - 3 * 86_400_000L}")
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        app.getSharedPreferences("paired_phones", Context.MODE_PRIVATE).edit()
            .putBoolean(
                Base64.getEncoder().encodeToString(legacy.publicKey) + "." + Base64.getEncoder().encodeToString(peer),
                true,
            )
            .commit()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        var now = start
        val push = push(app, keys, scope, handler = { _, fields -> calls += fields; 204 to "" }, clockMs = { now })
        val legacyRoute = PeerChannel(legacy, peer).destination
        fun rotations() = calls.count { it["action"] == "silent" && it["route"] == legacyRoute }
        try {
            CloudPushBridge.recordToken("token-rotation-rollback")
            push.refresh()
            assertEquals(1, rotations())

            now = start + 3_600_000L
            push.refresh()
            assertEquals("A recent rotation probe is still throttled", 1, rotations())

            now = start - 86_400_000L
            push.refresh()
            assertEquals("A future stamp must not hold the rotation probe off", 2, rotations())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wallClockTreatsFutureStampsAsDue() {
        assertTrue(WallClock.isDue(0L, now = 1_000L, intervalMs = 10L))
        assertFalse(WallClock.isDue(995L, now = 1_000L, intervalMs = 10L))
        assertTrue(WallClock.isDue(990L, now = 1_000L, intervalMs = 10L))
        assertTrue(WallClock.isDue(1_100L, now = 1_000L, intervalMs = 10L))
    }

    @Test
    fun deferredLinkRequestAndPendingMediaSurviveAProcessRestart() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, owner) = identity()
        val joining = PublicKeyCryptography.generateAgreementKeyPair()
        val group = FlashGroup(UUID.randomUUID().toString(), "Weekend", USER, isOwned = true)
        var rosterLoaded = false
        val disk = mutableMapOf<String, Any?>()
        val stopped = CoroutineScope(SupervisorJob()).apply { cancel() }
        val before = push(DiskOnlyContext(app, disk), keys, stopped, ownedGroup = { group.takeIf { rosterLoaded } })

        val now = System.currentTimeMillis()
        val offer = GroupSignal(GroupSignal.Action.INVITE, group.id, now, group.name, now / 1000)
        val link = PhoneGroupLink(owner.publicKey, offer)
        before.saveLink(link, offer.id.toString(), now)
        // The join request arrives before the owner's roster is loaded, so it is deferred.
        before.receive(mapOf("route" to link.route, "box" to link.request(joining)))
        assertTrue(before.memberships().isEmpty())
        before.recordPendingPeerMedia(
            USER,
            PendingPeerMediaRecord(
                id = UUID.randomUUID().toString(),
                route = "route-pending",
                title = "Photo from Alice",
                body = "Weekend",
                timestampMs = now,
            ),
        )

        // The process dies; only what reached disk is visible to the next one.
        rosterLoaded = true
        val after = push(DiskOnlyContext(app, disk), keys, stopped, ownedGroup = { group.takeIf { rosterLoaded } })
        assertEquals(listOf("Photo from Alice"), after.activePendingNotificationItems(USER).map { it.title })
        after.retryLinkRequests()
        assertEquals(listOf(joining.publicKey.web64()), after.memberships().map { it.peer })
    }

    @Test
    fun futureTransferStampIsClampedSoTheDayRestartsAfterClockRollback() {
        val app = RuntimeEnvironment.getApplication()
        val (keys, _) = identity()
        val stopped = CoroutineScope(SupervisorJob()).apply { cancel() }
        val push = push(app, keys, stopped)
        val now = 1_800_000_000_000L
        // Queued while the clock ran two days ahead; the clock has since rolled back.
        val item = File(app.noBackupFilesDir, "peer-media/route-rollback/item").apply {
            mkdirs()
            File(this, "0").writeBytes(byteArrayOf(1))
            setLastModified(now + 2 * MediaFrame.DAY)
        }
        push.media.pruneExpiredTransfers(now)
        assertTrue("a future stamp is not yet expired", item.exists())
        assertEquals(now, item.lastModified())

        push.media.pruneExpiredTransfers(now + MediaFrame.DAY + 1_000L)
        assertFalse("the day runs from the clamped stamp, not the future one", item.exists())
    }

    @Test
    fun deferredRouteRevocationSurvivesAProcessRestart() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, local) = identity()
        val peer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val enc = Base64.getEncoder()
        app.getSharedPreferences("paired_phones", 0).edit()
            .putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
        val channel = PeerChannel(local, peer)
        val disk = mutableMapOf<String, Any?>()
        val stopped = CoroutineScope(SupervisorJob()).apply { cancel() }
        val before = push(DiskOnlyContext(app, disk), keys, stopped, handler = { _, _ -> 503 to "" })
        before.unpair(peer.web64())

        // The process dies right after the revoke was deferred.
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val after = push(DiskOnlyContext(app, disk), keys, stopped, handler = { _, fields -> calls += fields; 204 to "" })
        after.retryPendingRevocations()
        assertEquals(
            listOf(mapOf("action" to "revoke", "route" to channel.incoming, "owner" to channel.owner)),
            calls.toList(),
        )
    }

    @Test
    fun acknowledgementFirstAttemptSurvivesAProcessRestart() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val (keys, local) = identity()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
        val enc = Base64.getEncoder()
        app.getSharedPreferences("paired_phones", 0).edit()
            .putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(newPeer), true).commit()
        val slot = "rotate.ack." + local.publicKey.web64() + "." + oldPeer.web64()
        // A slot written before the retry bound existed: the first pass stamps its first attempt.
        val disk = mutableMapOf<String, Any?>(slot to newPeer.web64() + " " + UUID.randomUUID())
        val stopped = CoroutineScope(SupervisorJob()).apply { cancel() }
        val start = 1_800_000_000_000L
        val before = push(DiskOnlyContext(app, disk), keys, stopped, handler = { _, _ -> 503 to "" }, clockMs = { start })
        before.completePendingHandoffs(USER, "token")

        // After a restart past the window the retry stops instead of restarting the window.
        val calls = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val after = push(
            DiskOnlyContext(app, disk), keys, stopped,
            handler = { _, fields -> calls += fields; 204 to "" },
            clockMs = { start + PeerPush.ACK_RETRY_WINDOW_MS + 1 },
        )
        after.completePendingHandoffs(USER, "token")
        assertTrue(calls.none { it["action"] == "register" || it["action"] == "silent" })
        assertTrue(calls.any { it["action"] == "revoke" && it["route"] == PeerChannel(local, oldPeer).incoming })
    }

    /** Serves `peer_push_v1` from [disk]; writes reach [disk] only through `commit()`. */
    private class DiskOnlyContext(base: Context, private val disk: MutableMap<String, Any?>) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == "peer_push_v1") DiskOnlyPreferences(disk) else super.getSharedPreferences(name, mode)
    }

    private class DiskOnlyPreferences(private val disk: MutableMap<String, Any?>) : SharedPreferences {
        private val memory: MutableMap<String, Any?> = synchronized(disk) { HashMap(disk) }

        override fun getAll(): MutableMap<String, *> = synchronized(memory) { HashMap(memory) }
        override fun getString(key: String?, defValue: String?) = synchronized(memory) { memory[key] as? String ?: defValue }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) =
            synchronized(memory) { (memory[key] as? Set<String>)?.toMutableSet() ?: defValues }
        override fun getInt(key: String?, defValue: Int) = synchronized(memory) { memory[key] as? Int ?: defValue }
        override fun getLong(key: String?, defValue: Long) = synchronized(memory) { memory[key] as? Long ?: defValue }
        override fun getFloat(key: String?, defValue: Float) = synchronized(memory) { memory[key] as? Float ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean) = synchronized(memory) { memory[key] as? Boolean ?: defValue }
        override fun contains(key: String?) = synchronized(memory) { memory.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clear = false

            private fun put(key: String?, value: Any?) = apply { puts[requireNotNull(key)] = value }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = apply { removals += requireNotNull(key) }
            override fun clear() = apply { clear = true }

            private fun writeTo(target: MutableMap<String, Any?>) {
                if (clear) target.clear()
                removals.forEach { target.remove(it) }
                puts.forEach { (key, value) -> if (value == null) target.remove(key) else target[key] = value }
            }

            override fun commit(): Boolean {
                synchronized(memory) { writeTo(memory) }
                synchronized(disk) { writeTo(disk) }
                return true
            }

            // apply() updates this process's view now and the disk later; the test's
            // process "dies" before that later write, so nothing reaches [disk].
            override fun apply() {
                synchronized(memory) { writeTo(memory) }
            }
        }
    }

    private companion object {
        const val USER = "owner"
    }
}
