package com.joeblau.flashpaper.core.pairing

import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.NearbyPairingOffer
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.ReceivedPairingOffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Pack 3 pairing invariant regressions:
 * - F090 / F091: Joiner rolls back newly persisted provisional INVITED membership on stop/cancel (including known == true).
 * - F092: Host does NOT withdraw a pre-existing INVITED membership when newlyCreated == false.
 * - F136: ProximityPairingCoordinator.close() prevents concurrent/resuming startHosting/startJoining from publishing NFC HCE or starting transport.
 * - F194: Monotonic elapsedMs isolates UWB freshness and ProximityTapDetector from wall-clock jumps.
 * - F205: PhonePairingWire.readIdentity rejects low-order Curve25519 keys.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack3PairingInvariantsTest {

    private val ownKey = ByteArray(32) { (it + 1).toByte() }
    private val peerKey = ByteArray(32) { (it + 33).toByte() }
    private val groupId = "12345678-abcd-4000-8000-000000000002"
    private val hostMembership = PhoneMembership(
        group = groupId,
        title = "Synthetic Group",
        peer = "cGVlcg",
        owned = true,
        generation = 10L,
        state = PhoneMembership.State.INVITED,
    )
    private val joinerMembership = hostMembership.copy(owned = false)

    @After
    fun tearDown() {
        FlashpaperNfcHceRegistry.clearActiveOffer()
    }

    @Test
    fun `F090 F091 joiner rolls back newly created provisional INVITED offer on abort even when already paired`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val records = FakeRecords()
        // Pre-pair (known == true) so rollback must still discard the newly created joiner membership (F091).
        val entry = Base64.getEncoder().encodeToString(ownKey) + "." + Base64.getEncoder().encodeToString(peerKey)
        records.entries.add(entry)
        val discarded = mutableListOf<PhoneMembership>()
        val ops = FakeOps()
        val states = mutableListOf<PhonePairingState>()

        val session = PhonePairingSession(
            operations = ops,
            records = records,
            scope = this,
            ownKey = ownKey,
            discover = true,
            offer = { error("joiner does not mint host offers") },
            receiveOffer = { _, _ -> joinerMembership },
            withdrawOffer = {},
            update = { states += it },
            ioDispatcher = dispatcher,
            receiveNearbyOffer = { _, _ -> ReceivedPairingOffer(joinerMembership, newlyCreated = true) },
            discardJoinerOffer = { discarded += it },
        )

        session.start()
        session.onEndpointFound("ep", PhonePairingWire.SERVICE, PhonePairingWire.IOS)
        session.onConnectionInitiated("ep", PhonePairingWire.IOS, isIncoming = false, rawToken = ByteArray(32) { 9 })
        session.confirm()
        session.onConnectionResult("ep", successful = true)

        // Deliver peer identity and host receipt+offer; session sends FPA1 receipt and awaits delivery confirmation.
        session.onPayload("ep", PhonePairingWire.identity(peerKey))
        session.onPayload("ep", PhonePairingWire.receipt(ownKey) + ByteArray(54) { 7 })
        runCurrent()

        // Abort before FPA1 receipt delivery callback arrives.
        session.stop()
        runCurrent()

        assertEquals(setOf(entry), records.entries)
        assertEquals(listOf(joinerMembership), discarded)
        assertFalse(states.last() is PhonePairingState.Paired)
    }

    @Test
    fun `F090 joiner does NOT discard pre-existing INVITED membership when newlyCreated is false`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val records = FakeRecords()
        val discarded = mutableListOf<PhoneMembership>()
        val session = PhonePairingSession(
            operations = FakeOps(),
            records = records,
            scope = this,
            ownKey = ownKey,
            discover = true,
            offer = { error("joiner") },
            receiveOffer = { _, _ -> joinerMembership },
            withdrawOffer = {},
            update = {},
            ioDispatcher = dispatcher,
            receiveNearbyOffer = { _, _ -> ReceivedPairingOffer(joinerMembership, newlyCreated = false) },
            discardJoinerOffer = { discarded += it },
        )

        session.start()
        session.onEndpointFound("ep", PhonePairingWire.SERVICE, PhonePairingWire.IOS)
        session.onConnectionInitiated("ep", PhonePairingWire.IOS, isIncoming = false, rawToken = ByteArray(32) { 9 })
        session.confirm()
        session.onConnectionResult("ep", successful = true)
        session.onPayload("ep", PhonePairingWire.identity(peerKey))
        session.onPayload("ep", PhonePairingWire.receipt(ownKey) + ByteArray(54) { 7 })
        runCurrent()

        session.stop()
        runCurrent()

        assertTrue(discarded.isEmpty())
        assertTrue(records.entries.isEmpty()) // Newly persisted pair still rolled back.
    }

    @Test
    fun `F092 host does NOT withdraw pre-existing INVITED offer when newlyCreated is false`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val records = FakeRecords()
        val withdrawn = mutableListOf<PhoneMembership>()
        val session = PhonePairingSession(
            operations = FakeOps(),
            records = records,
            scope = this,
            ownKey = ownKey,
            discover = false,
            offer = { NearbyPairingOffer(ByteArray(54) { 7 }, hostMembership, newlyCreated = false) },
            receiveOffer = { _, _ -> joinerMembership },
            withdrawOffer = { withdrawn += it },
            update = {},
            ioDispatcher = dispatcher,
        )

        session.start()
        session.onConnectionInitiated("ep", PhonePairingWire.ANDROID, isIncoming = true, rawToken = ByteArray(32) { 9 })
        session.confirm()
        session.onConnectionResult("ep", successful = true)
        session.onPayload("ep", PhonePairingWire.identity(peerKey))
        runCurrent()

        session.stop()
        runCurrent()

        assertTrue("Pre-existing host offer must not be withdrawn", withdrawn.isEmpty())
    }

    @Test
    fun `F136 close prevents in-flight startHosting from publishing NFC offer or starting transport`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val inviteGate = CompletableDeferred<Result<String>>()
        var transportStarted = 0
        val cloudRepo = object : PairingCloudRepository {
            override suspend fun generateInviteUrl(groupId: String): Result<String> = inviteGate.await()
            override suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup> =
                Result.failure(UnsupportedOperationException())
        }
        val coordinator = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = {
                object : PairingTransport {
                    override fun startAdvertising(hostName: String, groupName: String) {
                        transportStarted += 1
                    }
                    override fun startBrowsing(joinerName: String) {
                        transportStarted += 1
                    }
                    override fun send(message: PairingWireMessage, peerKey: String) = Unit
                    override fun stop() = Unit
                }
            },
            uwbEngine = object : UwbRangingEngine {
                override fun isHardwareSupported(): Boolean = false
                override suspend fun openSession(isController: Boolean): UwbRangingSessionHandle? = null
            },
            dispatcher = dispatcher,
        )

        val group = FlashGroup(id = groupId, name = "Crew", ownerUid = "u1", isOwned = true)
        coordinator.startHosting(group)
        runCurrent()

        // Close while createPairingInvite is still suspended.
        coordinator.close()
        inviteGate.complete(Result.success("https://flashpaper.joeblau.com/invite/stale_after_close"))
        advanceUntilIdle()

        assertNull("Closed coordinator must never publish NFC offer", FlashpaperNfcHceRegistry.currentOffer())
        assertEquals("Closed coordinator must never start transport", 0, transportStarted)

        // Calling startHosting / startJoining after close is a strict no-op.
        coordinator.startHosting(group)
        coordinator.startJoining()
        advanceUntilIdle()
        assertNull(FlashpaperNfcHceRegistry.currentOffer())
        assertEquals(0, transportStarted)
    }

    @Test
    fun `F194 wall-clock jump in epochMs does not affect monotonic UWB proximity confirmation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val detector = ProximityTapDetector()
        var monotonicMs = 50_000L
        // 0.16m is within TAP_THRESHOLD_METERS (0.18m) and above INSTANT_TAP_METERS (0.13m),
        // requiring REQUIRED_CONSECUTIVE_READINGS (2) consecutive monotonic readings.
        val r1 = detector.record(0.16f, monotonicMs)
        monotonicMs += 100L
        val r2 = detector.record(0.16f, monotonicMs)
        assertFalse(r1.didTriggerTap)
        assertTrue(r2.didTriggerTap)

        // Verify ProximityPairingCoordinator separates monotonic elapsedMs from wall-clock epochMs:
        // a 10-minute wall-clock jump in epochMs does NOT expire UWB distance freshness on host tap confirm.
        var elapsed = 10_000L
        var wallEpoch = 1_800_000_000_000L
        var hostListener: PairingTransportListener? = null
        val sentToJoiner = mutableListOf<PairingWireMessage>()
        val group = FlashGroup(id = groupId, name = "Crew", ownerUid = "u1", isOwned = true)
        val cloudRepo = object : PairingCloudRepository {
            override suspend fun generateInviteUrl(groupId: String): Result<String> =
                Result.success("https://flashpaper.joeblau.com/invite/monotonic_ok")
            override suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup> =
                Result.success(group)
        }
        val uwbEvents = kotlinx.coroutines.flow.MutableSharedFlow<UwbRangingEvent>(extraBufferCapacity = 8)
        val uwbHandle = object : UwbRangingSessionHandle {
            override val localCredentials: UwbLocalCredentials = UwbLocalCredentials(
                addressBytes = byteArrayOf(0x0A, 0x0B),
                channel = 9,
                preambleIndex = 10,
                sessionId = 4242,
                sessionKeyInfo = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
                isController = true,
            )
            override fun startRanging(remote: UwbRemoteCredentials) = uwbEvents
            override fun close() = Unit
        }
        val coordinator = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { listener ->
                hostListener = listener
                object : PairingTransport {
                    override fun startAdvertising(hostName: String, groupName: String) = Unit
                    override fun startBrowsing(joinerName: String) = Unit
                    override fun send(message: PairingWireMessage, peerKey: String) {
                        sentToJoiner += message
                    }
                    override fun stop() = Unit
                }
            },
            uwbEngine = object : UwbRangingEngine {
                override fun isHardwareSupported(): Boolean = true
                override suspend fun openSession(isController: Boolean): UwbRangingSessionHandle = uwbHandle
            },
            dispatcher = dispatcher,
            elapsedMs = { elapsed },
            epochMs = { wallEpoch },
        )
        try {
            coordinator.startHosting(group)
            advanceUntilIdle()
            hostListener!!.onPeerConnected("joiner-1")
            hostListener!!.onReceiveMessage(
                PairingWireMessage.Hello(
                    displayName = "Joiner",
                    mode = PairingMode.JOIN,
                    uwbSupported = true,
                ),
                "joiner-1",
            )
            hostListener!!.onReceiveMessage(
                PairingWireMessage.UwbAddress(
                    addressBytes = byteArrayOf(0x0C, 0x0D),
                    displayName = "Joiner",
                    isController = false,
                ),
                "joiner-1",
            )
            advanceUntilIdle()
            uwbEvents.tryEmit(UwbRangingEvent.Distance(0.20f))
            advanceUntilIdle()

            // Jump wall-clock forward by 10 minutes while monotonic elapsed advances only 200ms!
            wallEpoch += 600_000L
            elapsed += 200L
            hostListener!!.onReceiveMessage(PairingWireMessage.TapDetected(0.10f), "joiner-1")
            advanceUntilIdle()

            assertTrue(
                "Host must accept TapDetected despite wall-clock jump when monotonic age is 200ms",
                sentToJoiner.any { it is PairingWireMessage.GroupOffer },
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `F205 PhonePairingWire rejects low-order Curve25519 peer keys`() {
        val lowOrderOrder8 = "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val frame = "FPD1".encodeToByteArray() + lowOrderOrder8
        assertNull(PhonePairingWire.readIdentity(frame, ownKey))
    }

    private class FakeOps : PhonePairingOperations {
        private var nextId = 1L
        override fun startDiscovery(callback: EndpointDiscoveryCallback): Task<Void> = Tasks.forResult(null)
        override fun startAdvertising(callback: ConnectionLifecycleCallback): Task<Void> = Tasks.forResult(null)
        override fun requestConnection(endpointId: String, callback: ConnectionLifecycleCallback): Task<Void> = Tasks.forResult(null)
        override fun acceptConnection(endpointId: String, callback: PayloadCallback): Task<Void> = Tasks.forResult(null)
        override fun rejectConnection(endpointId: String) = Unit
        override fun disconnectFromEndpoint(endpointId: String) = Unit
        override fun stopDiscovery() = Unit
        override fun stopAdvertising() = Unit
        override fun sendPayload(endpointId: String, bytes: ByteArray): PhonePairingSend =
            PhonePairingSend(nextId++, Tasks.forResult(null))
    }

    private class FakeRecords : PhonePairingRecordStore {
        val entries = mutableSetOf<String>()
        override fun contains(entry: String): Boolean = entry in entries
        override fun put(entry: String): Boolean = entries.add(entry)
        override fun remove(entry: String) {
            entries.remove(entry)
        }
    }
}
