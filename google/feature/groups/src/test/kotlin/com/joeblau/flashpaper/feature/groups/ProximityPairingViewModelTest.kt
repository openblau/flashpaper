package com.joeblau.flashpaper.feature.groups

import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.NearbyPairingOffer
import com.joeblau.flashpaper.core.model.PairedContacts
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.pairing.NfcInvitePayload
import com.joeblau.flashpaper.core.pairing.PairingMode
import com.joeblau.flashpaper.core.pairing.PairingState
import com.joeblau.flashpaper.core.pairing.PairingTransport
import com.joeblau.flashpaper.core.pairing.PairingWireMessage
import com.joeblau.flashpaper.core.pairing.PhonePairingDevice
import com.joeblau.flashpaper.core.pairing.PhonePairingDeviceFactory
import com.joeblau.flashpaper.core.pairing.PhonePairingState
import com.joeblau.flashpaper.core.pairing.ProximityPairingCoordinator
import com.joeblau.flashpaper.core.pairing.UwbRangingEngine
import com.joeblau.flashpaper.core.pairing.UwbRangingSessionHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ProximityPairingViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun invalidIdentityFailsBeforeDeviceCreationAndValidIdentityCanRetry() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32))
        try {
            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            assertTrue(fixture.deviceFactory.devices.isEmpty())
            assertTrue(fixture.viewModel.phone.value is PhonePairingState.Failed)

            fixture.pki.key = ByteArray(32) { 1 }
            fixture.viewModel.startActiveMode()
            advanceUntilIdle()
            assertEquals(1, fixture.deviceFactory.devices.size)
            assertEquals(1, fixture.deviceFactory.devices.single().startCount)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun rapidStartStopAndRestartLeavesOnlyLatestDeviceActive() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(true)
            fixture.viewModel.startActiveMode()
            fixture.viewModel.startActiveMode()
            advanceUntilIdle()
            assertEquals(1, fixture.deviceFactory.devices.size)

            val first = fixture.deviceFactory.devices.single()
            assertEquals(1, first.startCount)
            fixture.viewModel.startActiveMode()
            advanceUntilIdle()
            assertEquals(2, fixture.deviceFactory.devices.size)
            val second = fixture.deviceFactory.devices.last()
            assertEquals(1, first.stopCount)
            assertEquals(1, second.startCount)

            first.emit(PhonePairingState.Failed("Stale callback"))
            assertTrue(fixture.viewModel.phone.value is PhonePairingState.Discovering)

            fixture.viewModel.stopSession()
            advanceUntilIdle()
            assertEquals(1, second.stopCount)
            assertEquals(PairingState.IDLE, fixture.viewModel.pairingState.value.state)

            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            assertEquals(3, fixture.deviceFactory.devices.size)
            assertEquals(1, fixture.deviceFactory.devices.last().startCount)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun qrAndNfcJoinsRetireDirectDiscoveryAndDeduplicateReads() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            val first = fixture.deviceFactory.devices.single()

            assertTrue(fixture.viewModel.acceptScannedInvite("https://flashpaper.joeblau.com/invite/qr_synthetic"))
            advanceUntilIdle()
            assertEquals(1, first.stopCount)
            assertEquals(1, fixture.cloud.acceptCount)
            assertEquals(PairingState.JOINED, fixture.viewModel.pairingState.value.state)
            first.emit(PhonePairingState.Paired(null))
            assertFalse(fixture.viewModel.phone.value is PhonePairingState.Paired)

            assertTrue(fixture.viewModel.acceptScannedInvite("https://flashpaper.joeblau.com/invite/qr_synthetic"))
            advanceUntilIdle()
            assertEquals(1, fixture.cloud.acceptCount)

            fixture.viewModel.startActiveMode()
            advanceUntilIdle()
            val second = fixture.deviceFactory.devices.last()
            val nfc = NfcInvitePayload(
                inviteUrl = "https://flashpaper.joeblau.com/invite/nfc_synthetic",
                groupName = "NFC Group",
                hostName = "NFC Host",
            )
            fixture.viewModel.acceptNfcPayload(nfc)
            advanceUntilIdle()
            assertEquals(1, second.stopCount)
            assertEquals(2, fixture.cloud.acceptCount)
            assertEquals("NFC Group", fixture.viewModel.pairingState.value.groupName)

            fixture.viewModel.acceptNfcPayload(nfc)
            advanceUntilIdle()
            assertEquals(2, fixture.cloud.acceptCount)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun phoneLinkJoinRetiresCoordinatorJoinAndDeduplicatesRepeatedReads() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            val first = fixture.deviceFactory.devices.single()

            // A legacy QR join is still exchanging when the phone link is read.
            fixture.cloud.acceptGate = CompletableDeferred()
            assertTrue(fixture.viewModel.acceptScannedInvite("https://flashpaper.joeblau.com/invite/qr_synthetic"))
            advanceUntilIdle()
            assertEquals(PairingState.EXCHANGING, fixture.viewModel.pairingState.value.state)

            fixture.push.joinGate = CompletableDeferred()
            assertTrue(fixture.viewModel.acceptScannedInvite(SYNTHETIC_PHONE_LINK))
            advanceUntilIdle()
            assertEquals(1, first.stopCount)
            assertEquals(PairingState.IDLE, fixture.viewModel.pairingState.value.state)
            assertEquals(listOf(SYNTHETIC_PHONE_LINK), fixture.push.joinedLinks)
            assertTrue(fixture.viewModel.phone.value is PhonePairingState.Exchanging)

            // A second read while the first join is in flight must neither cancel nor repeat it.
            assertTrue(fixture.viewModel.acceptScannedInvite(SYNTHETIC_PHONE_LINK))
            advanceUntilIdle()
            assertEquals(1, fixture.push.joinedLinks.size)
            assertEquals(0, fixture.push.cancelledJoins)

            fixture.push.joinGate?.complete(Unit)
            advanceUntilIdle()
            assertEquals(PhonePairingState.Paired(fixture.push.linkMembership), fixture.viewModel.phone.value)

            // Re-scanning while still JOINING retries the link join (F084).
            fixture.push.linkMembership = fixture.push.linkMembership.copy(state = PhoneMembership.State.MEMBER)
            assertTrue(fixture.viewModel.acceptScannedInvite(SYNTHETIC_PHONE_LINK))
            advanceUntilIdle()
            assertEquals(2, fixture.push.joinedLinks.size)
            assertEquals(PhonePairingState.Paired(fixture.push.linkMembership), fixture.viewModel.phone.value)

            // Once confirmed as MEMBER, re-scanning the same link deduplicates.
            assertTrue(fixture.viewModel.acceptScannedInvite(SYNTHETIC_PHONE_LINK))
            advanceUntilIdle()
            assertEquals(2, fixture.push.joinedLinks.size)
            assertEquals(PhonePairingState.Paired(fixture.push.linkMembership), fixture.viewModel.phone.value)
            assertEquals(PairingState.IDLE, fixture.viewModel.pairingState.value.state)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun linkJoinStaysVisibleWithNearbyDeniedAndRetryResendsTheJoin() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(false)
            advanceUntilIdle()
            assertTrue(fixture.deviceFactory.devices.isEmpty())

            assertTrue(fixture.viewModel.acceptScannedInvite(FakePeerNotifications.LINK))
            advanceUntilIdle()
            assertEquals(listOf(FakePeerNotifications.CANONICAL), fixture.phones.linkJoins)
            val paired = fixture.viewModel.phone.value as PhonePairingState.Paired
            assertEquals(PhoneMembership.State.JOINING, paired.membership?.state)

            val shown = fixture.presentation(nearbyDenied = true)
            assertEquals("Weekend", shown.title)
            assertEquals(PairingPrimaryAction.JOIN_GROUP, shown.primaryAction)
            assertEquals("Retry", shown.primaryActionLabel)

            fixture.phones.joinFailure = IllegalStateException("offline")
            fixture.viewModel.joinGroup()
            advanceUntilIdle()
            assertEquals(listOf(fixture.phones.row), fixture.phones.joins)
            val failed = fixture.viewModel.phone.value as PhonePairingState.Paired
            assertTrue(failed.failed)
            assertTrue(fixture.presentation(nearbyDenied = true).subtitle.contains("try again"))

            fixture.phones.joinFailure = null
            fixture.viewModel.joinGroup()
            advanceUntilIdle()
            assertEquals(2, fixture.phones.joins.size)
            assertFalse((fixture.viewModel.phone.value as PhonePairingState.Paired).failed)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun joiningInvitationShowsLiveConnectingStatusUntilConfirmed() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(false)
            advanceUntilIdle()
            assertTrue(fixture.viewModel.acceptScannedInvite(FakePeerNotifications.LINK))
            advanceUntilIdle()

            // Waiting for confirmation after link join shows live connecting spinner + pulsing radar.
            val waiting = fixture.presentation(nearbyDenied = true)
            assertTrue(waiting.showSpinner)
            assertTrue(waiting.shouldPulseRadar)
            assertEquals("Connecting…", waiting.distancePill)
            assertTrue(waiting.subtitle.contains("Connecting"))

            // While joinGroup is actively sending, the button hides and connecting status stays live.
            fixture.phones.joinGroupGate = CompletableDeferred()
            fixture.viewModel.joinGroup()
            val active = fixture.presentation(nearbyDenied = true)
            assertTrue(active.showSpinner)
            assertTrue(active.shouldPulseRadar)
            assertEquals("Connecting…", active.distancePill)
            assertEquals(PairingPrimaryAction.NONE, active.primaryAction)

            fixture.phones.joinGroupGate?.complete(Unit)
            advanceUntilIdle()
            val afterSend = fixture.presentation(nearbyDenied = true)
            assertTrue(afterSend.showSpinner)
            assertEquals("Connecting…", afterSend.distancePill)
            assertEquals(PairingPrimaryAction.JOIN_GROUP, afterSend.primaryAction)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun f094SuspendedMembershipUpdateDoesNotClobberCompletedJoinOrRegressMember() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(false)
            advanceUntilIdle()
            assertTrue(fixture.viewModel.acceptScannedInvite(FakePeerNotifications.LINK))
            advanceUntilIdle()

            // Simulate the exact F094 race: joinGroup emits groupChanges while connecting=true,
            // collectPhoneMembershipUpdates suspends inside push.memberships(), joinGroup fails
            // (setting connecting=false, failed=true), and then memberships() resumes with JOINING.
            val collectorGate = CompletableDeferred<Unit>()
            fixture.phones.membershipsGate = collectorGate
            fixture.phones.joinFailure = IllegalStateException("offline")
            fixture.phones.emitGroupChangeOnJoin = true

            fixture.viewModel.joinGroup()
            // Advance so joinGroup fails AND collectPhoneMembershipUpdates is parked at membershipsGate.
            advanceUntilIdle()

            // Release the stale collector read — it MUST NOT overwrite connecting=false or failed=true!
            collectorGate.complete(Unit)
            advanceUntilIdle()
            val afterCollector = fixture.viewModel.phone.value as PhonePairingState.Paired
            assertFalse("Stale collector must not revert connecting to true", afterCollector.connecting)
            assertTrue("Stale collector must preserve failed=true", afterCollector.failed)

            // Confirm membership as MEMBER, then verify a delayed stale JOINING update never regresses MEMBER.
            fixture.phones.membershipsGate = null
            fixture.phones.overrideMemberships = listOf(fixture.phones.row.copy(state = PhoneMembership.State.MEMBER))
            fixture.phones.groupChangesFlow.value += 1
            advanceUntilIdle()
            assertEquals(
                PhoneMembership.State.MEMBER,
                (fixture.viewModel.phone.value as PhonePairingState.Paired).membership?.state,
            )

            fixture.phones.overrideMemberships = listOf(fixture.phones.row.copy(state = PhoneMembership.State.JOINING))
            fixture.phones.groupChangesFlow.value += 1
            advanceUntilIdle()
            assertEquals(
                PhoneMembership.State.MEMBER,
                (fixture.viewModel.phone.value as PhonePairingState.Paired).membership?.state,
            )
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun exchangingLinkJoinIsShownInsteadOfNearbyOffPrompt() {
        val shown = ProximityPairingPresenter.screen(
            phone = PhonePairingState.Exchanging,
            snapshot = com.joeblau.flashpaper.core.pairing.PairingUiSnapshot(
                mode = com.joeblau.flashpaper.core.pairing.PairingMode.JOIN,
                state = PairingState.IDLE,
            ),
            selectedMode = com.joeblau.flashpaper.core.pairing.PairingMode.JOIN,
            hasSelectedGroup = false,
            hasAvailableGroups = false,
            nearbyDenied = true,
        )
        assertTrue(shown.showSpinner)
        assertFalse(shown.primaryAction == PairingPrimaryAction.OPEN_SETTINGS)

        val idle = ProximityPairingPresenter.screen(
            phone = PhonePairingState.Discovering,
            snapshot = com.joeblau.flashpaper.core.pairing.PairingUiSnapshot(
                mode = com.joeblau.flashpaper.core.pairing.PairingMode.JOIN,
                state = PairingState.IDLE,
            ),
            selectedMode = com.joeblau.flashpaper.core.pairing.PairingMode.JOIN,
            hasSelectedGroup = false,
            hasAvailableGroups = false,
            nearbyDenied = true,
        )
        assertEquals(PairingPrimaryAction.OPEN_SETTINGS, idle.primaryAction)
    }

    @Test
    fun unusableLinkInvitationFailsWithFreshInvitationGuidance() = runTest(dispatcher) {
        val fixture = Fixture(ByteArray(32) { 1 })
        try {
            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            fixture.phones.linkFailure = IllegalArgumentException("expired")

            assertTrue(fixture.viewModel.acceptScannedInvite(FakePeerNotifications.LINK))
            advanceUntilIdle()
            val failed = fixture.viewModel.phone.value as PhonePairingState.Failed
            assertTrue(failed.reason.contains("new invitation"))
            val shown = fixture.presentation(nearbyDenied = true)
            assertEquals(PairingPrimaryAction.RETRY, shown.primaryAction)
            assertTrue(shown.subtitle.contains("new invitation"))
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun phonePairingPreparationFailuresBecomeActionableErrors() = runTest(dispatcher) {
        val group = FlashGroup("g1", "Weekend", "me", isOwned = true)
        suspend fun failure(phones: FakePeerNotifications, key: ByteArray?): String {
            val error = runCatching {
                preparePhonePairing(phones, FakePkiRepository(key), group)
            }.exceptionOrNull()
            assertTrue("Expected a preparation failure, got $error", error is PhonePairingPreparationException)
            return error!!.message!!
        }
        val valid = ByteArray(32) { 1 }

        assertTrue(failure(FakePeerNotifications().apply { refreshFailure = IllegalStateException() }, valid)
            .contains("try again"))
        assertTrue(failure(FakePeerNotifications(), null).contains("Unlock your account"))
        assertTrue(failure(FakePeerNotifications(), ByteArray(32)).contains("Unlock your account"))
        assertTrue(failure(FakePeerNotifications().apply { pairingIdentityReady = false }, valid)
            .contains("Sign in with your Google account"))
        assertTrue(failure(FakePeerNotifications().apply { createFailure = IllegalStateException() }, valid)
            .contains("try again"))
        assertTrue(failure(FakePeerNotifications().apply { created = "https://evil.example/#token" }, valid)
            .contains("could not be validated"))

        val fixture = Fixture(valid)
        try {
            fixture.phones.refreshFailure = IllegalStateException("offline")
            fixture.viewModel.updateNearbyAccess(true)
            advanceUntilIdle()
            val failed = fixture.viewModel.phone.value as PhonePairingState.Failed
            assertTrue(failed.reason.contains("try again"))
            assertTrue(fixture.deviceFactory.devices.isEmpty())
            assertEquals(PairingPrimaryAction.RETRY, ProximityPairingPresenter.phone(failed).primaryAction)

            fixture.phones.refreshFailure = null
            fixture.viewModel.startActiveMode()
            advanceUntilIdle()
            assertEquals(1, fixture.deviceFactory.devices.size)
        } finally {
            fixture.close()
            advanceUntilIdle()
        }
    }

    // F182: Route-supplied initialGroupId keeps SHARE mode across cold/config hydration until groups load.
    @Test
    fun initialGroupIdMaintainsShareModeAndSelectsMatchingGroupOnceHydrated() = runTest(dispatcher) {
        val group1 = FlashGroup("g1", "Alpha", "me", isOwned = true)
        val group2 = FlashGroup("g2", "Beta", "me", isOwned = true)
        val groupRepo = FakeGroupRepository()
        val coordinator = ProximityPairingCoordinator(
            pairingCloudRepository = FakePairingCloud(),
            transportFactory = { NoopTransport() },
            uwbEngine = UnsupportedUwbEngine(),
            dispatcher = dispatcher,
        )
        val vm = ProximityPairingViewModel(
            coordinator = coordinator,
            ownsCoordinator = false,
            groupRepository = groupRepo,
            appContext = RuntimeEnvironment.getApplication(),
            pkiRepository = FakePkiRepository(ByteArray(32) { 7 }),
            peerNotifications = FakePeerNotifications(),
            phoneSessionFactory = FakeDeviceFactory(),
            initialGroup = null,
            initialGroupId = "g2",
        )
        try {
            assertEquals(PairingMode.SHARE, vm.screenState.value.selectedMode)
            assertEquals(null, vm.screenState.value.selectedGroup)

            groupRepo.emitGroups(listOf(group1, group2))
            advanceUntilIdle()

            assertEquals(PairingMode.SHARE, vm.screenState.value.selectedMode)
            assertEquals("g2", vm.screenState.value.selectedGroup?.id)
        } finally {
            vm.stopSession()
            coordinator.close()
            advanceUntilIdle()
        }
    }

    private inner class Fixture(key: ByteArray) {
        val pki = FakePkiRepository(key)
        val cloud = FakePairingCloud()
        val deviceFactory = FakeDeviceFactory()
        val phones = FakePeerNotifications()
        val push get() = phones
        private val groupRepository = FakeGroupRepository()
        val coordinator = ProximityPairingCoordinator(
            pairingCloudRepository = cloud,
            transportFactory = { NoopTransport() },
            uwbEngine = UnsupportedUwbEngine(),
            dispatcher = dispatcher,
        )
        val viewModel = ProximityPairingViewModel(
            coordinator = coordinator,
            ownsCoordinator = false,
            groupRepository = groupRepository,
            appContext = RuntimeEnvironment.getApplication(),
            pkiRepository = pki,
            peerNotifications = phones,
            phoneSessionFactory = deviceFactory,
        )

        fun presentation(nearbyDenied: Boolean) = ProximityPairingPresenter.screen(
            phone = viewModel.phone.value,
            snapshot = viewModel.pairingState.value,
            selectedMode = viewModel.screenState.value.selectedMode,
            hasSelectedGroup = viewModel.screenState.value.selectedGroup != null,
            hasAvailableGroups = viewModel.screenState.value.availableGroups.isNotEmpty(),
            nearbyDenied = nearbyDenied,
        )

        fun close() {
            viewModel.stopSession()
            coordinator.close()
        }
    }

    private class FakePkiRepository(var key: ByteArray?) : PkiRepository {
        override suspend fun pairingPublicKey(): ByteArray? = key?.copyOf()
        override suspend fun ensureKeysBootstrapped(): Result<Unit> = Result.success(Unit)
        override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun keyByteCount(): Int = key?.size ?: 0
    }

    private class FakePairingCloud : PairingCloudRepository {
        var acceptCount = 0
        var acceptGate: CompletableDeferred<Unit>? = null
        private val group = FlashGroup("grp-external", "", "host", isOwned = false)
        override suspend fun generateInviteUrl(groupId: String): Result<String> =
            Result.success("https://flashpaper.joeblau.com/invite/$groupId")

        override suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup> {
            acceptCount += 1
            acceptGate?.await()
            return Result.success(group)
        }
    }

    private class FakeDevice(val update: (PhonePairingState) -> Unit) : PhonePairingDevice {
        var startCount = 0
        var stopCount = 0
        override fun start() {
            startCount += 1
        }

        override fun confirm() = Unit

        override fun stop() {
            stopCount += 1
        }

        fun emit(state: PhonePairingState) = update(state)
    }

    private class FakeDeviceFactory : PhonePairingDeviceFactory {
        val devices = mutableListOf<FakeDevice>()
        override fun create(
            scope: CoroutineScope,
            ownKey: ByteArray,
            discover: Boolean,
            offer: suspend (ByteArray) -> NearbyPairingOffer,
            receiveOffer: suspend (ByteArray, ByteArray) -> PhoneMembership,
            withdrawOffer: suspend (PhoneMembership) -> Unit,
            update: (PhonePairingState) -> Unit,
        ): PhonePairingDevice = FakeDevice(update).also(devices::add)
    }

    private class NoopTransport : PairingTransport {
        override fun startAdvertising(hostName: String, groupName: String) = Unit
        override fun startBrowsing(joinerName: String) = Unit
        override fun send(message: PairingWireMessage, peerKey: String) = Unit
        override fun stop() = Unit
    }

    private class UnsupportedUwbEngine : UwbRangingEngine {
        override fun isHardwareSupported(): Boolean = false
        override suspend fun openSession(isController: Boolean): UwbRangingSessionHandle? = null
    }

    private class FakePeerNotifications : PeerNotifications {
        companion object {
            const val LINK = "https://flashpaper-app.web.app/join/invite?group=Weekend&admin=Sam#synthetic-token"
            const val CANONICAL = "https://flashpaper-app.web.app/join/#synthetic-token"
        }

        val row = PhoneMembership(
            "group", "Weekend", "owner", false, 7, PhoneMembership.State.JOINING, viaLink = true,
        )
        var refreshFailure: Exception? = null
        var pairingIdentityReady: Boolean = true
        var createFailure: Exception? = null
        var created: String = LINK
        var linkFailure: Exception? = null
        var joinFailure: Exception? = null
        val linkJoins = mutableListOf<String>()
        val joins = mutableListOf<PhoneMembership>()

        val groupChangesFlow = MutableStateFlow(0L)
        override val groupChanges: StateFlow<Long> = groupChangesFlow
        var membershipsGate: CompletableDeferred<Unit>? = null
        var emitGroupChangeOnJoin = false
        var overrideMemberships: List<PhoneMembership>? = null
        override suspend fun hasPairingIdentity(): Boolean = pairingIdentityReady
        val joinedLinks get() = linkJoins
        var cancelledJoins = 0
        var joinGate: CompletableDeferred<Unit>? = null
        var joinGroupGate: CompletableDeferred<Unit>? = null
        var linkMembership = PhoneMembership(
            "12345678-abcd-4000-8000-000000000003",
            "Link Group",
            "cGVlcg",
            false,
            10L,
            PhoneMembership.State.JOINING,
            viaLink = true,
        )
        private val joinedMemberships = mutableListOf<PhoneMembership>()

        override suspend fun memberships(): List<PhoneMembership> {
            membershipsGate?.let { gate ->
                membershipsGate = null
                gate.await()
            }
            return overrideMemberships ?: joinedMemberships.distinct()
        }
        override suspend fun createPhoneLink(group: FlashGroup): String {
            createFailure?.let { throw it }
            return created
        }

        override fun canonicalPhoneLink(text: String): String? = when (text) {
            SYNTHETIC_PHONE_LINK -> text
            LINK, CANONICAL -> CANONICAL
            else -> null
        }

        override suspend fun joinPhoneLink(text: String): PhoneMembership {
            linkFailure?.let { throw it }
            linkJoins += text
            try {
                joinGate?.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                cancelledJoins += 1
                throw cancelled
            }
            val joined = if (text == SYNTHETIC_PHONE_LINK) linkMembership else row
            joinedMemberships += joined
            return joined
        }
        override suspend fun invitePhone(group: FlashGroup, peer: String) = Unit
        override suspend fun nearbyOffer(group: FlashGroup, peer: ByteArray): NearbyPairingOffer =
            error("Unexpected offer")

        override suspend fun receiveOffer(bytes: ByteArray, peer: ByteArray): PhoneMembership =
            error("Unexpected offer")

        override suspend fun joinGroup(membership: PhoneMembership) {
            joins += membership
            if (emitGroupChangeOnJoin) {
                emitGroupChangeOnJoin = false
                groupChangesFlow.value += 1
            }
            joinGroupGate?.await()
            joinFailure?.let { throw it }
        }
        override suspend fun endMembership(membership: PhoneMembership) = Unit
        override suspend fun tapGroup(membership: PhoneMembership) = Unit
        override suspend fun contacts(): PairedContacts = PairedContacts()
        override suspend fun saveList(name: String, selection: Set<String>) = Unit
        override suspend fun renamePhone(id: String, name: String) = Unit
        override suspend fun unpair(id: String) = Unit
        override suspend fun refresh() {
            refreshFailure?.let { throw it }
        }
        override suspend fun sendTap(peer: ByteArray) = Unit
    }

    private companion object {
        const val SYNTHETIC_PHONE_LINK = "https://flashpaper.joeblau.com/p/synthetic-link"
    }

    private class FakeGroupRepository : GroupRepository {
        private val _groups = MutableStateFlow<List<FlashGroup>>(emptyList())
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()
        fun emitGroups(next: List<FlashGroup>) {
            _groups.value = next
        }
        override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())
        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(emptyList())
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            error("Unexpected create")

        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            error("Unexpected update")

        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String): Result<String> = error("Unexpected share")
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = error("Unexpected invite")
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }
}
