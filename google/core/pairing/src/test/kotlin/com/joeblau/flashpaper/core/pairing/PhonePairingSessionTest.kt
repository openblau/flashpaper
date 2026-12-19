package com.joeblau.flashpaper.core.pairing

import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.joeblau.flashpaper.core.model.NearbyPairingOffer
import com.joeblau.flashpaper.core.model.PhoneMembership
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhonePairingSessionTest {
    private val ownKey = ByteArray(32) { 1 }
    private val peerKey = ByteArray(32) { 2 }
    private val groupId = "12345678-abcd-4000-8000-000000000002"
    private val hostMembership = PhoneMembership(
        groupId,
        "Synthetic Group",
        "cGVlcg",
        true,
        10L,
        PhoneMembership.State.INVITED,
    )
    private val joinerMembership = hostMembership.copy(owned = false)

    @Test
    fun identityMustBeReadyBeforeAnyRadioStarts() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), ownKey = ByteArray(32), discover = true)

        fixture.session.start()
        runCurrent()

        assertEquals(0, fixture.operations.startDiscoveryCount)
        assertEquals(0, fixture.operations.startAdvertisingCount)
        assertTrue(fixture.states.last() is PhonePairingState.Failed)
    }

    @Test
    fun invalidPeerIdentityIsRejectedBeforeEnrollment() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = false)
        fixture.connect()
        runCurrent()

        fixture.session.onPayload("endpoint", PhonePairingWire.identity(ownKey).copyOf(4) + ByteArray(32))
        runCurrent()

        assertTrue(fixture.states.last() is PhonePairingState.Failed)
        assertTrue(fixture.records.entries.isEmpty())
        assertEquals(0, fixture.offerCount)
    }

    @Test
    fun discoveryConnectionWaitTimesOutAndClosesSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = Fixture(this, dispatcher, discover = true)

        fixture.session.start()
        fixture.session.onEndpointFound("endpoint", PhonePairingWire.SERVICE, PhonePairingWire.IOS)
        assertEquals(1, fixture.operations.requestConnectionCount)
        advanceTimeBy(60_001L)
        runCurrent()

        assertTrue(fixture.states.last() is PhonePairingState.Failed)
        assertEquals(1, fixture.operations.stopDiscoveryCount)
        assertTrue(fixture.operations.disconnectedEndpoints.contains("endpoint"))
    }

    @Test
    fun cancelledHostExchangeRollsBackPairAndWithdrawsProvisionalOffer() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = false)
        fixture.connect()
        fixture.session.onPayload("endpoint", PhonePairingWire.identity(peerKey))
        runCurrent()

        assertEquals(1, fixture.records.entries.size)
        assertEquals(1, fixture.offerCount)

        fixture.session.stop()
        runCurrent()

        assertTrue(fixture.records.entries.isEmpty())
        assertEquals(listOf(hostMembership), fixture.withdrawnOffers)
        assertFalse(fixture.states.last() is PhonePairingState.Paired)
    }

    @Test
    fun cancellationPreservesAnExistingPeerRecord() = runTest {
        val records = FakePairingRecords()
        val entry = java.util.Base64.getEncoder().encodeToString(ownKey) + "." +
            java.util.Base64.getEncoder().encodeToString(peerKey)
        records.entries.add(entry)
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = false, records = records)
        fixture.connect()
        fixture.session.onPayload("endpoint", PhonePairingWire.identity(peerKey))
        runCurrent()

        fixture.session.stop()
        runCurrent()

        assertEquals(setOf(entry), fixture.records.entries)
        assertEquals(listOf(hostMembership), fixture.withdrawnOffers)
    }

    @Test
    fun hostCommitsPairAfterReceiptWithoutWithdrawingCompletedOffer() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = false)
        fixture.connect()
        fixture.session.onPayload("endpoint", PhonePairingWire.identity(peerKey))
        runCurrent()

        fixture.session.onPayload("endpoint", PhonePairingWire.receipt(ownKey))
        runCurrent()

        assertTrue(fixture.states.last() is PhonePairingState.Paired)
        assertEquals(1, fixture.records.entries.size)
        assertTrue(fixture.withdrawnOffers.isEmpty())
    }

    @Test
    fun joinerCommitsOnceAndOnlyAfterFinalReceiptDelivery() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = true)
        fixture.connect()
        fixture.session.onPayload("endpoint", PhonePairingWire.identity(peerKey))
        runCurrent()
        fixture.session.onPayload(
            "endpoint",
            PhonePairingWire.receipt(ownKey) + ByteArray(54) { 7 },
        )
        runCurrent()

        assertEquals(1, fixture.receiveOfferCount)
        assertFalse(fixture.states.last() is PhonePairingState.Paired)
        val finalReceipt = fixture.operations.sentPayloads.last()
        fixture.session.onPayloadDelivered(finalReceipt.payloadId)
        runCurrent()

        assertTrue(fixture.states.last() is PhonePairingState.Paired)
        assertEquals(1, fixture.records.entries.size)
        fixture.session.onPayload(
            "endpoint",
            PhonePairingWire.receipt(ownKey) + ByteArray(54) { 7 },
        )
        runCurrent()
        assertEquals(1, fixture.receiveOfferCount)
        assertEquals(1, fixture.states.count { it is PhonePairingState.Paired })
    }

    @Test
    fun deliveryFailureRollsBackProvisionalHostState() = runTest {
        val fixture = Fixture(this, StandardTestDispatcher(testScheduler), discover = false)
        fixture.connect()
        fixture.session.onPayload("endpoint", PhonePairingWire.identity(peerKey))
        runCurrent()

        fixture.session.onPayloadDeliveryFailed(fixture.operations.sentPayloads.last().payloadId)
        runCurrent()

        assertTrue(fixture.states.last() is PhonePairingState.Failed)
        assertTrue(fixture.records.entries.isEmpty())
        assertEquals(listOf(hostMembership), fixture.withdrawnOffers)
    }

    private inner class Fixture(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        ownKey: ByteArray = this@PhonePairingSessionTest.ownKey,
        discover: Boolean,
        val records: FakePairingRecords = FakePairingRecords(),
    ) {
        val operations = FakePairingOperations()
        val states = mutableListOf<PhonePairingState>()
        val withdrawnOffers = mutableListOf<PhoneMembership>()
        var offerCount = 0
        var receiveOfferCount = 0
        private val discoverRole = discover
        val session = PhonePairingSession(
            operations = operations,
            records = records,
            scope = scope,
            ownKey = ownKey,
            discover = discover,
            offer = {
                offerCount += 1
                NearbyPairingOffer(ByteArray(54) { 7 }, hostMembership)
            },
            receiveOffer = { _, _ ->
                receiveOfferCount += 1
                joinerMembership
            },
            withdrawOffer = { withdrawnOffers.add(it) },
            update = { states.add(it) },
            ioDispatcher = dispatcher,
        )

        fun connect() {
            session.start()
            if (discoverRole) {
                session.onEndpointFound("endpoint", PhonePairingWire.SERVICE, PhonePairingWire.IOS)
            }
            session.onConnectionInitiated(
                "endpoint",
                if (discoverRole) PhonePairingWire.IOS else PhonePairingWire.ANDROID,
                isIncoming = !discoverRole,
                rawToken = ByteArray(32) { 9 },
            )
            session.confirm()
            session.onConnectionResult("endpoint", successful = true)
        }
    }

    private data class SentPayload(val payloadId: Long, val endpointId: String, val bytes: ByteArray)

    private class FakePairingOperations : PhonePairingOperations {
        var startDiscoveryCount = 0
        var startAdvertisingCount = 0
        var requestConnectionCount = 0
        var stopDiscoveryCount = 0
        var stopAdvertisingCount = 0
        val sentPayloads = mutableListOf<SentPayload>()
        val disconnectedEndpoints = mutableListOf<String>()
        private var nextPayloadId = 1L

        override fun startDiscovery(callback: EndpointDiscoveryCallback): Task<Void> {
            startDiscoveryCount += 1
            return Tasks.forResult<Void>(null)
        }

        override fun startAdvertising(callback: ConnectionLifecycleCallback): Task<Void> {
            startAdvertisingCount += 1
            return Tasks.forResult<Void>(null)
        }

        override fun requestConnection(endpointId: String, callback: ConnectionLifecycleCallback): Task<Void> {
            requestConnectionCount += 1
            return Tasks.forResult<Void>(null)
        }

        override fun acceptConnection(endpointId: String, callback: PayloadCallback): Task<Void> = Tasks.forResult<Void>(null)

        override fun rejectConnection(endpointId: String) = Unit

        override fun disconnectFromEndpoint(endpointId: String) {
            disconnectedEndpoints.add(endpointId)
        }

        override fun stopDiscovery() {
            stopDiscoveryCount += 1
        }

        override fun stopAdvertising() {
            stopAdvertisingCount += 1
        }

        override fun sendPayload(endpointId: String, bytes: ByteArray): PhonePairingSend {
            val id = nextPayloadId++
            sentPayloads.add(SentPayload(id, endpointId, bytes))
            return PhonePairingSend(id, Tasks.forResult<Void>(null))
        }
    }

    private class FakePairingRecords : PhonePairingRecordStore {
        val entries = mutableSetOf<String>()
        override fun contains(entry: String): Boolean = entry in entries
        override fun put(entry: String): Boolean = entries.add(entry)
        override fun remove(entry: String) {
            entries.remove(entry)
        }
    }
}
