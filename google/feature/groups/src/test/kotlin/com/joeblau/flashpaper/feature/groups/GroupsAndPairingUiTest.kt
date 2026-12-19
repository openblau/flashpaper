package com.joeblau.flashpaper.feature.groups

import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.pairing.PairedMemberEvent
import com.joeblau.flashpaper.core.pairing.PairingJoinResult
import com.joeblau.flashpaper.core.pairing.PairingMode
import com.joeblau.flashpaper.core.pairing.PairingPeerSummary
import com.joeblau.flashpaper.core.pairing.PairingState
import com.joeblau.flashpaper.core.pairing.PairingUiSnapshot
import com.joeblau.flashpaper.core.pairing.PhonePairingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupsAndPairingUiTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // 1. "CONFIRM" Delete Validation (Strict Case-Sensitive Exact Match)
    // -------------------------------------------------------------------------

    @Test
    fun deleteConfirmationRequiresExactAllCapsConfirm() {
        assertTrue(DeleteGroupValidator.isConfirmationValid("CONFIRM"))

        val invalidInputs = listOf(
            "",
            "   ",
            "confirm",
            "Confirm",
            "CONFIrm",
            " CONFIRM",
            "CONFIRM ",
            " CONFIRM ",
            "CONFIRM!",
            "CONFIR",
            "CONFIRMM",
            "RESET KEYS",
        )
        for (candidate in invalidInputs) {
            assertFalse(
                "Expected '$candidate' to be rejected by DeleteGroupValidator",
                DeleteGroupValidator.isConfirmationValid(candidate),
            )
        }
    }

    @Test
    fun initialEmptyCacheIsNotAnEmptyResultAndCachedGroupsStayVisible() = runTest(testDispatcher) {
        val pending = CompletableDeferred<Unit>()
        val empty = MyGroupsViewModel(FakeGroupRepository(fetchGate = pending))
        val group = sampleGroup(id = "g1", name = "Crew", isOwned = true)
        val cached = MyGroupsViewModel(FakeGroupRepository(initialGroups = listOf(group), fetchGate = pending))
        advanceUntilIdle()

        assertTrue(empty.uiState.value.isLoading)
        assertFalse(cached.uiState.value.isLoading)
        assertEquals(listOf(group), cached.uiState.value.orderedGroups)
        pending.complete(Unit)
        advanceUntilIdle()
        assertFalse(empty.uiState.value.isLoading)
        assertTrue(empty.uiState.value.orderedGroups.isEmpty())
    }

    @Test
    fun myGroupsViewModelDeleteEnforcesExactConfirmAndPlaysHaptics() = runTest(testDispatcher) {
        val g1 = sampleGroup(id = "g1", name = "Weekend Crew", isOwned = true)
        val repo = FakeGroupRepository(initialGroups = listOf(g1))
        val haptics = RecordingHapticsEngine()
        val vm = MyGroupsViewModel(groupRepository = repo, haptics = haptics)
        advanceUntilIdle()

        // Lowercase and padded strings must not trigger repository deletion or haptics.
        assertFalse(vm.deleteGroup("g1", "confirm"))
        assertFalse(vm.deleteGroup("g1", "CONFIRM "))
        advanceUntilIdle()
        assertTrue(repo.deletedGroupIds.isEmpty())
        assertTrue(haptics.playedCues.isEmpty())

        // Exact "CONFIRM" triggers deletion + TAP + SUCCESS haptics.
        assertTrue(vm.deleteGroup("g1", "CONFIRM"))
        advanceUntilIdle()
        assertEquals(listOf("g1"), repo.deletedGroupIds)
        assertEquals(listOf(HapticCue.TAP, HapticCue.SUCCESS), haptics.playedCues)
        assertTrue(vm.uiState.value.orderedGroups.isEmpty())
    }

    @Test
    fun myGroupsViewModelDeleteFailurePlaysErrorHaptic() = runTest(testDispatcher) {
        val g1 = sampleGroup(id = "g1", name = "Family", isOwned = true)
        val repo = FakeGroupRepository(initialGroups = listOf(g1), failDelete = true)
        val haptics = RecordingHapticsEngine()
        val vm = MyGroupsViewModel(groupRepository = repo, haptics = haptics)
        advanceUntilIdle()

        assertTrue(vm.deleteGroup("g1", "CONFIRM"))
        advanceUntilIdle()

        assertEquals(listOf(HapticCue.TAP, HapticCue.ERROR), haptics.playedCues)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    // -------------------------------------------------------------------------
    // 2. 8-Slot Page Pagination & Reorder Sync
    // -------------------------------------------------------------------------

    @Test
    fun eightSlotPaginationAndCrossPageReorderPreservesPartialFetches() {
        val groups = (1..10).map { idx ->
            sampleGroup(id = "g$idx", name = "Group $idx", isOwned = idx % 2 == 1)
        }

        // 10 groups paginate into [8, 2]
        val pages = GroupOrderController.paginate(groups, emptyList())
        assertEquals(2, pages.size)
        assertEquals(GroupPages.CAPACITY, pages[0].size)
        assertEquals(2, pages[1].size)
        assertEquals("g1", pages[0].first().id)
        assertEquals("g8", pages[0].last().id)
        assertEquals("g9", pages[1].first().id)
        assertEquals("g10", pages[1].last().id)

        // Move group from Page 2 slot 0 ("g9", flatIndex 8) to Page 1 slot 0 (flatIndex 0)
        val savedWithMissing = listOf("g1", "g2", "g3", "g4", "g5", "g6", "g7", "g8", "g9", "g10", "offline_group")
        val movedAcrossPages = GroupOrderController.moveAcrossPages(
            groups = groups,
            savedOrderIds = savedWithMissing,
            fromPage = 1,
            fromSlot = 0,
            toPage = 0,
            toSlot = 0,
        )
        assertEquals("g9", movedAcrossPages.first())
        assertEquals("g1", movedAcrossPages[1])
        assertEquals("g8", movedAcrossPages[8])
        assertEquals("offline_group", movedAcrossPages.last())

        // Verify Owned vs Member partitioning respects saved order
        val (owned, member) = GroupOrderController.partitionOwnedAndMember(groups, movedAcrossPages)
        assertEquals(listOf("g9", "g1", "g3", "g5", "g7"), owned.map { it.id })
        assertEquals(listOf("g2", "g4", "g6", "g8", "g10"), member.map { it.id })
    }

    @Test
    fun myGroupsViewModelReorderSyncsImmediatelyToGroupRepository() = runTest(testDispatcher) {
        val groups = (1..9).map { idx -> sampleGroup(id = "g$idx", name = "Group $idx", isOwned = true) }
        val repo = FakeGroupRepository(initialGroups = groups)
        val haptics = RecordingHapticsEngine()
        val vm = MyGroupsViewModel(groupRepository = repo, haptics = haptics)
        advanceUntilIdle()

        assertEquals(2, vm.uiState.value.pages.size)
        assertEquals(8, vm.uiState.value.pages[0].size)
        assertEquals(1, vm.uiState.value.pages[1].size)

        // Move Page 2 slot 0 (flatIndex 8, "g9") up into Page 1 slot 7 (flatIndex 7)
        vm.moveGroupUp(flatIndex = 8)
        advanceUntilIdle()

        assertEquals(1, repo.savedOrdersHistory.size)
        val savedOrder = repo.savedOrdersHistory.last()
        assertEquals("g9", savedOrder[7])
        assertEquals("g8", savedOrder[8])
        assertEquals("g9", vm.uiState.value.pages[0][7].id)
        assertEquals("g8", vm.uiState.value.pages[1][0].id)
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)

        // Move index 0 down to index 1
        vm.moveGroupDown(flatIndex = 0)
        advanceUntilIdle()
        assertEquals("g2", vm.uiState.value.orderedGroups[0].id)
        assertEquals("g1", vm.uiState.value.orderedGroups[1].id)
        assertEquals(2, haptics.countOf(HapticCue.SELECTION))
    }

    // -------------------------------------------------------------------------
    // 3. GroupMemberGrid Layout Bucket Sizing & Deterministic Roster
    // -------------------------------------------------------------------------

    @Test
    fun groupMemberGridBucketSizingMatchesExactAppleThresholds() {
        // 0..1 -> 1x1
        for (count in listOf(0, 1)) {
            val spec = GroupMemberGridSpec.forMemberCount(count)
            assertEquals("count=$count columns", 1, spec.columns)
            assertEquals("count=$count rows", 1, spec.rows)
            assertEquals("count=$count slots", 1, spec.totalSlots)
        }

        // 2..4 -> 2x2
        for (count in 2..4) {
            val tileSpec = GroupMemberGridSpec.forMemberCount(count)
            assertEquals("count=$count columns", 2, tileSpec.columns)
            assertEquals("count=$count rows", 2, tileSpec.rows)
            assertEquals("count=$count slots", 4, tileSpec.totalSlots)
            assertEquals(if (count == 2) 1 else 2, tileSpec.occupiedRows)
        }

        // 5..9 -> 3x3
        for (count in 5..9) {
            val spec = GroupMemberGridSpec.forMemberCount(count)
            assertEquals("count=$count columns", 3, spec.columns)
            assertEquals("count=$count rows", 3, spec.rows)
            assertEquals("count=$count slots", 9, spec.totalSlots)
        }

        // 10+ -> 4x4 (capped at capacity 16)
        for (count in listOf(10, 12, 16, 25)) {
            val spec = GroupMemberGridSpec.forMemberCount(count)
            assertEquals("count=$count columns", 4, spec.columns)
            assertEquals("count=$count rows", 4, spec.rows)
            assertEquals("count=$count slots", 16, spec.totalSlots)
            assertEquals(16, spec.capacity)
        }
    }

    @Test
    fun groupMemberGridRosterExcludesSelfAndPendingAndCapsAtSixteen() {
        val rawMembers = buildList {
            add(GroupMember(uid = "me", displayName = "Current User", isOwner = true, isAccepted = true))
            add(GroupMember(uid = "pending", displayName = "Pending Friend", isOwner = false, isAccepted = false))
            add(GroupMember(uid = "owner_other", displayName = "Zara Owner", isOwner = true, isAccepted = true))
            for (i in 1..20) {
                add(
                    GroupMember(
                        uid = "u_${i.toString().padStart(2, '0')}",
                        displayName = "Member $i",
                        isOwner = false,
                        isAccepted = true,
                    ),
                )
            }
            // Duplicate UID should be deduplicated
            add(GroupMember(uid = "u_01", displayName = "Member 1 Dup", isOwner = false, isAccepted = true))
        }

        val roster = GroupMemberGridLayout.roster(members = rawMembers, excludingUid = "me")
        assertEquals(16, roster.size)
        assertTrue(roster.none { it.uid == "me" })
        assertTrue(roster.none { it.uid == "pending" })
        assertEquals("owner_other", roster.first().uid)
        assertEquals(16, roster.map { it.uid }.toSet().size)
    }

    // -------------------------------------------------------------------------
    // 4. Contact Search Filtering & Group-Derived Friend Discovery
    // -------------------------------------------------------------------------

    @Test
    fun contactSearchDerivesFriendsFromGroupsAndFiltersCaseInsensitively() {
        val groups = listOf(
            sampleGroup(
                id = "g1",
                name = "Run Club",
                isOwned = true,
                members = listOf(
                    GroupMember(uid = "self", displayName = "Me", isOwner = true, isAccepted = true),
                    GroupMember(uid = "u_charlie", displayName = "Charlie Brown", isAccepted = true),
                    GroupMember(uid = "u_alice", displayName = "Alice Chen", isAccepted = true),
                    GroupMember(uid = "u_pending", displayName = "Pending Pete", isAccepted = false),
                ),
            ),
            sampleGroup(
                id = "g2",
                name = "Coffee",
                isOwned = false,
                members = listOf(
                    GroupMember(uid = "u_alice", displayName = "Alice Chen", avatarUrl = "https://cdn.example/a.png", isAccepted = true),
                    GroupMember(uid = "u_bob", displayName = "bob dylan", isAccepted = true),
                    GroupMember(uid = "u_blank", displayName = "   ", isAccepted = true),
                ),
            ),
        )
        val repoFriends = listOf(
            FlashUser(uid = "u_david", displayName = "David Park"),
            FlashUser(uid = "self", displayName = "Me"),
        )

        val derived = ContactSearchFilter.deriveFriends(
            groups = groups,
            repositoryFriends = repoFriends,
            currentUserUid = "self",
        )
        assertEquals(
            listOf("Alice Chen", "bob dylan", "Charlie Brown", "David Park", "Flashpaper Member"),
            derived.map { it.displayName },
        )
        assertEquals("https://cdn.example/a.png", derived.first { it.uid == "u_alice" }.avatarUrl)

        // Blank / whitespace query returns full list
        assertEquals(5, ContactSearchFilter.filterFriends(derived, "").size)
        assertEquals(5, ContactSearchFilter.filterFriends(derived, "  \n ").size)

        // Case-insensitive substring matching
        assertEquals(listOf("Alice Chen"), ContactSearchFilter.filterFriends(derived, "  ALI ").map { it.displayName })
        assertEquals(listOf("bob dylan"), ContactSearchFilter.filterFriends(derived, "DYLAN").map { it.displayName })
        assertTrue(ContactSearchFilter.filterFriends(derived, "zzz_no_match").isEmpty())

        // Device contacts filter matches name and phone/email detail
        val deviceContacts = listOf(
            DeviceContact(id = "c1", displayName = "Elena Vance", detail = "+1 (555) 123-4567"),
            DeviceContact(id = "c2", displayName = "Marcus Cole", detail = "marcus@example.com"),
        )
        assertEquals(listOf("c1"), ContactSearchFilter.filterDeviceContacts(deviceContacts, "555").map { it.id })
        assertEquals(listOf("c2"), ContactSearchFilter.filterDeviceContacts(deviceContacts, "MARCUS").map { it.id })
        assertTrue(ContactSearchFilter.filterDeviceContacts(deviceContacts, "unknown").isEmpty())
    }

    @Test
    fun contactSearchViewModelUpdatesFilteredResultsAndEmptyVisibility() = runTest(testDispatcher) {
        val group = sampleGroup(
            id = "g1",
            name = "Friends",
            isOwned = true,
            members = listOf(
                GroupMember(uid = "me", displayName = "Me", isOwner = true, isAccepted = true),
                GroupMember(uid = "u1", displayName = "Maya Lin", isAccepted = true),
                GroupMember(uid = "u2", displayName = "Sam Rivera", isAccepted = true),
            ),
        )
        val groupRepo = FakeGroupRepository(initialGroups = listOf(group))
        val userRepo = FakeUserRepository(
            currentUser = FlashUser(uid = "me", displayName = "Me"),
            friends = emptyList(),
        )
        val vm = ContactSearchViewModel(
            userRepository = userRepo, groupRepository = groupRepo,
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
        )
        advanceUntilIdle()

        var invite: String? = null
        vm.prepareGroupInvite(group) { _, url -> invite = url }
        advanceUntilIdle()
        assertEquals("https://flashpaper-app.web.app/join/#g1", invite)

        assertEquals(2, vm.uiState.value.filteredFriends.size)
        assertFalse(vm.uiState.value.isEmptyVisible)

        vm.updateQuery("maya")
        assertEquals(listOf("Maya Lin"), vm.uiState.value.filteredFriends.map { it.displayName })
        assertFalse(vm.uiState.value.isEmptyVisible)

        vm.updateQuery("nobody")
        assertTrue(vm.uiState.value.filteredFriends.isEmpty())
        assertTrue(vm.uiState.value.isEmptyVisible)

        // Adding a matching device contact hides empty view
        vm.updateDeviceContacts(
            contacts = listOf(DeviceContact(id = "d1", displayName = "Nobody Special", detail = "555-0100")),
            hasPermission = true,
        )
        assertEquals(1, vm.uiState.value.filteredDeviceContacts.size)
        assertFalse(vm.uiState.value.isEmptyVisible)
    }

    // -------------------------------------------------------------------------
    // 5. GroupEditor State, Emoji Validation & PNG Metadata Roundtrip
    // -------------------------------------------------------------------------

    @Test
    fun groupEditorValidatesEmojiTracksDirtyStateAndRendersMetadataPng() = runTest(testDispatcher) {
        val repo = FakeGroupRepository()
        val haptics = RecordingHapticsEngine()
        val vm = GroupEditorViewModel(
            existingGroup = null,
            groupRepository = repo,
            haptics = haptics,
            workDispatcher = testDispatcher,
        )

        // Blank name disables Create button
        assertFalse(vm.uiState.value.canSave)
        vm.updateName("  Road Trip  ")
        assertTrue(vm.uiState.value.canSave)
        assertEquals("Road Trip", vm.uiState.value.trimmedName)

        // Invalid emoji rejected with WARNING haptic
        assertFalse(vm.selectEmoji("abc"))
        assertFalse(vm.selectEmoji("🔥🔥"))
        assertEquals(2, haptics.countOf(HapticCue.WARNING))
        assertNotNull(vm.uiState.value.emojiError)

        // Valid emoji accepted with SELECTION haptic
        assertTrue(vm.selectEmoji("🔥"))
        assertNull(vm.uiState.value.emojiError)
        assertEquals(GroupIconMark.Emoji("🔥"), vm.uiState.value.iconSpec.mark)
        assertTrue(vm.uiState.value.showsBackgroundTints)
        assertFalse(vm.uiState.value.showsMembersHint)

        // Switching tint updates spec and embeds into rendered PNG
        vm.selectTint(GroupIconTint.ORANGE)
        val pngBytes = vm.buildPngBytesForSave()
        assertNotNull(pngBytes)
        assertTrue(GroupIconCodec.validatePngChunks(pngBytes!!))
        val decodedSpec = GroupIconCodec.readGroupIconSpec(pngBytes)
        assertEquals(GroupIconSpec(GroupIconMark.Emoji("🔥"), GroupIconTint.ORANGE), decodedSpec)

        // Selecting Members hides tints and shows members hint
        vm.selectMembers()
        assertTrue(vm.uiState.value.showsMembersHint)
        assertFalse(vm.uiState.value.showsBackgroundTints)
        val membersPng = vm.buildPngBytesForSave()
        assertNotNull(membersPng)
        assertEquals(GroupIconSpec(GroupIconMark.Members, GroupIconTint.BLUE), GroupIconCodec.readGroupIconSpec(membersPng!!))

        // Saving invokes repository.createGroup and plays TAP + SUCCESS
        var created: FlashGroup? = null
        vm.save { created = it }
        advanceUntilIdle()
        assertNotNull(created)
        assertEquals("Road Trip", created!!.name)
        assertEquals(HapticCue.SUCCESS, haptics.lastCue)
    }

    // -------------------------------------------------------------------------
    // 6. ProximityPairingPresenter States & GroupShareLinkFormatter
    // -------------------------------------------------------------------------

    @Test
    fun notificationListRetriesOnlyFailedPhones() = runTest {
        val contacts = (1..4).map { value ->
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value.toByte() })
        }
        val sent = mutableListOf<Int>()
        val failed = sendSelectedTaps(contacts.toSet()) { peer ->
            if (peer.first().toInt() == 2) throw java.io.IOException("Unavailable")
            sent.add(peer.first().toInt())
        }
        assertEquals(setOf(contacts[1]), failed)
        assertTrue(sendSelectedTaps(failed) { sent.add(it.first().toInt()) }.isEmpty())
        assertEquals(listOf(1, 3, 4, 2), sent)
    }

    @Test
    fun phonesAutomaticallyTakeOppositeRoles() {
        val advertising = ProximityPairingPresenter.phone(PhonePairingState.Searching)
        val discovering = ProximityPairingPresenter.phone(PhonePairingState.Discovering)
        assertEquals(PairingPrimaryAction.NONE, advertising.primaryAction)
        assertEquals(PairingPrimaryAction.NONE, discovering.primaryAction)
        assertTrue(advertising.subtitle.contains("Join Group"))
        assertTrue(discovering.subtitle.contains("Share Group"))
    }

    @Test
    fun phoneVerificationShowsTheWholeCodeAndRequiresConfirmation() {
        val prompt = ProximityPairingPresenter.phone(PhonePairingState.Verify("0Z-_7"))
        assertEquals("0Z-_7", prompt.title)
        assertEquals(PairingPrimaryAction.CONFIRM_PHONE, prompt.primaryAction)
    }

    @Test
    fun pairingRequiresOnlyTheRuntimePermissionsForThisDevice() {
        val location = listOf("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        val bluetooth = listOf("SCAN", "ADVERTISE", "CONNECT").map { "android.permission.BLUETOOTH_$it" }
        assertEquals(location, requiredPairingPermissions(30))
        assertEquals(bluetooth + location, requiredPairingPermissions(31))
        assertEquals(bluetooth + location, requiredPairingPermissions(32))
        assertEquals(bluetooth + "android.permission.NEARBY_WIFI_DEVICES", requiredPairingPermissions(33))
        assertEquals(bluetooth + "android.permission.NEARBY_WIFI_DEVICES", requiredPairingPermissions(36))
    }

    @Test
    fun nearbyDenialStillAllowsQrAndReturningFromSettings() {
        val denied = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(mode = PairingMode.JOIN, state = PairingState.IDLE),
            selectedMode = PairingMode.JOIN,
            hasAvailableGroups = false,
            nearbyDenied = true,
        )
        assertEquals(PairingPrimaryAction.OPEN_SETTINGS, denied.primaryAction)
        assertTrue(denied.showJoinQrAction)
        assertFalse(denied.shouldPulseRadar)
    }

    @Test
    fun proximityPairingPresenterCoversHostJoinNonUwbAndPairedHistory() {
        val emptyHost = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(mode = PairingMode.SHARE, state = PairingState.IDLE),
            selectedMode = PairingMode.SHARE,
            hasAvailableGroups = false,
            isNfcEnabled = true,
        )
        assertEquals("Create a Group to Share", emptyHost.title)
        assertEquals(PairingPrimaryAction.CREATE_GROUP, emptyHost.primaryAction)

        val nonUwbSearching = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(
                mode = PairingMode.SHARE,
                state = PairingState.SEARCHING,
                groupName = "Ski Trip",
                uwbAvailable = false,
                shareUrl = "https://flashpaper.app/invite/abc123",
            ),
            selectedMode = PairingMode.SHARE,
            hasAvailableGroups = true,
            isNfcEnabled = true,
        )
        assertEquals("Sharing \"Ski Trip\"", nonUwbSearching.title)
        assertTrue(nonUwbSearching.shouldPulseRadar)
        assertTrue(nonUwbSearching.showShareQrAction)
        assertNotNull(nonUwbSearching.nfcHintText)

        val connectedNonUwbHost = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(
                mode = PairingMode.SHARE,
                state = PairingState.NEARBY,
                groupName = "Ski Trip",
                peerName = "Alex",
                peer = PairingPeerSummary(peerKey = "p1", displayName = "Alex", uwbAvailable = false),
                uwbAvailable = false,
                isPeerConnected = true,
                shareUrl = "https://flashpaper.app/invite/abc123",
            ),
            selectedMode = PairingMode.SHARE,
            hasAvailableGroups = true,
            isNfcEnabled = true,
        )
        assertEquals("Connected to Alex", connectedNonUwbHost.title)
        assertEquals("Connected nearby", connectedNonUwbHost.distancePill)
        assertEquals(PairingPrimaryAction.SEND_INVITE_NOW, connectedNonUwbHost.primaryAction)
        assertEquals("Send Invite Now", connectedNonUwbHost.primaryActionLabel)

        val joined = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(
                mode = PairingMode.JOIN,
                state = PairingState.JOINED,
                groupName = "Ski Trip",
                peerName = "Jordan",
                alreadyMember = false,
                pairedMembers = listOf(
                    PairedMemberEvent("Alex", PairingJoinResult.Joined),
                    PairedMemberEvent("Sam", PairingJoinResult.AlreadyMember),
                    PairedMemberEvent("Pat", PairingJoinResult.Failed("Offline")),
                ),
            ),
            selectedMode = PairingMode.JOIN,
            hasAvailableGroups = true,
            isNfcEnabled = false,
        )
        assertEquals("Joined \"Ski Trip\"!", joined.title)
        assertEquals(PairingAccent.GREEN, joined.accent)
        assertEquals(PairingPrimaryAction.DONE, joined.primaryAction)
        assertEquals(
            listOf(
                "\u2713 Alex joined",
                "\u2713 Sam is already in this group",
                "\u2715 Pat: Offline",
            ),
            joined.pairedSummaryLines,
        )

        val failed = ProximityPairingPresenter.present(
            snapshot = PairingUiSnapshot(
                mode = PairingMode.JOIN,
                state = PairingState.FAILED,
                errorMessage = "Bluetooth turned off",
            ),
            selectedMode = PairingMode.JOIN,
            hasAvailableGroups = true,
            isNfcEnabled = false,
        )
        assertEquals("Pairing Interrupted", failed.title)
        assertEquals("Bluetooth turned off", failed.subtitle)
        assertEquals(PairingAccent.ORANGE, failed.accent)
        assertEquals(PairingPrimaryAction.RETRY, failed.primaryAction)
        assertTrue(failed.showJoinQrAction)
    }

    @Test
    fun groupRosterOnlyIncludesTheSelectedGroupsOutgoingMemberships() {
        val id = "0AD2E822-5860-4219-9DF3-F89A018C3B5F"
        val owner = GroupMember("me", "Owner", isOwner = true)
        val group = FlashGroup(id, "Weekend", "me", isOwned = true, members = listOf(owner))
        val sam = PhoneMembership(id.lowercase(), "Weekend", "sam", true, 12, PhoneMembership.State.MEMBER)
        val rows = listOf(
            sam, sam.copy(peer = "kim", state = PhoneMembership.State.INVITED),
            sam.copy(peer = "lee", owned = false),
            sam.copy(peer = "jo", group = "other"),
            sam.copy(peer = "ana", state = PhoneMembership.State.CLOSED),
        )
        val names = rows.associate { it.peer to it.peer.uppercase() }
        val roster = groupRoster(group, rows, names)
        assertEquals(2, roster.acceptedCount)
        assertEquals(sam, roster.tapTarget)
        assertEquals(setOf("me", "sam", "kim"), roster.participants.map { it.member.uid }.toSet())
        assertEquals(setOf("lee", "jo", "ana"), roster.invitees.keys)
        val joined = groupRoster(group.copy(isOwned = false), rows, names)
        assertEquals(listOf(owner), joined.participants.map { it.member })
        assertNull(joined.tapTarget)
        assertTrue(joined.invitees.isEmpty())
    }

    @Test
    fun groupShareLinkFormatterValidatesUrlsAndSortsParticipants() {
        assertTrue(GroupShareLinkFormatter.isValidShareUrl("https://flashpaper.app/invite/token_123"))
        assertFalse(GroupShareLinkFormatter.isValidShareUrl("http://evil.example/invite/token_123"))
        assertFalse(GroupShareLinkFormatter.isValidShareUrl(null))

        assertEquals(
            "Join \"Ski Trip\" on Flashpaper",
            GroupShareLinkFormatter.formatShareSubject("Ski Trip"),
        )
        assertEquals(
            "Join my Flashpaper group \"Ski Trip\": https://flashpaper.app/invite/tok",
            GroupShareLinkFormatter.formatShareText("Ski Trip", "https://flashpaper.app/invite/tok"),
        )

        val sorted = GroupShareLinkFormatter.sortParticipants(
            listOf(
                GroupMember(uid = "3", displayName = "Zoe", isOwner = false, isAccepted = false),
                GroupMember(uid = "2", displayName = "Bob", isOwner = false, isAccepted = true),
                GroupMember(uid = "4", displayName = "Alice", isOwner = false, isAccepted = true),
                GroupMember(uid = "1", displayName = "Owner", isOwner = true, isAccepted = true),
            ),
        )
        assertEquals(listOf("1", "4", "2", "3"), sorted.map { it.uid })
    }

    @Test
    fun groupSheetSelectionIsRetainedOnlyWhileGroupExists() {
        val first = sampleGroup(id = "g1", name = "First", isOwned = true)
        val second = sampleGroup(id = "g2", name = "Second", isOwned = false)

        assertEquals("g1", retainedGroupSheetId("g1", listOf(first, second)))
        assertNull(retainedGroupSheetId("g1", listOf(second)))
        assertNull(retainedGroupSheetId(null, listOf(first, second)))
    }

    @Test
    fun confirmedMembershipTerminationCompletesAfterSheetScopeCancellation() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        var completedOperations = 0
        val operation = launch {
            completeMembershipOperation {
                gate.await()
                completedOperations += 1
            }
        }
        runCurrent()

        operation.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, completedOperations)
    }

    @Test
    fun leaveAndDeleteIgnoreRepeatSubmissionsWhileInFlight() = runTest(testDispatcher) {
        val group = sampleGroup(id = "g1", name = "Crew", isOwned = true)
        val deleteGate = CompletableDeferred<Unit>()
        val deleteRepo = FakeGroupRepository(initialGroups = listOf(group), terminationGate = deleteGate)
        val deleteVm = MyGroupsViewModel(deleteRepo)
        advanceUntilIdle()

        assertTrue(deleteVm.deleteGroup("g1", "CONFIRM"))
        assertFalse(deleteVm.deleteGroup("g1", "CONFIRM"))
        runCurrent()
        assertEquals(1, deleteRepo.deleteAttempts)
        assertEquals(setOf("g1"), deleteVm.uiState.value.terminatingGroupIds)
        deleteGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(deleteVm.uiState.value.terminatingGroupIds.isEmpty())

        val memberGroup = sampleGroup(id = "g2", name = "Member", isOwned = false)
        val leaveGate = CompletableDeferred<Unit>()
        val leaveRepo = FakeGroupRepository(initialGroups = listOf(memberGroup), terminationGate = leaveGate)
        val leaveVm = MyGroupsViewModel(leaveRepo)
        advanceUntilIdle()

        leaveVm.leaveGroup("g2")
        leaveVm.leaveGroup("g2")
        runCurrent()
        assertEquals(1, leaveRepo.leaveAttempts)
        leaveGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("g2"), leaveRepo.leftGroupIds)
    }

    @Test
    fun rapidMoveOperationsSerializeAgainstLatestPersistedOrder() = runTest(testDispatcher) {
        val groups = (1..3).map { sampleGroup(id = "g$it", name = "Group $it", isOwned = true) }
        val saveGate = CompletableDeferred<Unit>()
        val repo = FakeGroupRepository(initialGroups = groups, saveOrderGate = saveGate)
        val vm = MyGroupsViewModel(repo)
        advanceUntilIdle()

        vm.moveGroupDown(0)
        runCurrent()
        vm.moveGroupDown(0)
        runCurrent()
        assertEquals(1, repo.saveOrderAttempts)

        saveGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, repo.saveOrderAttempts)
        assertEquals(listOf("g2", "g1", "g3"), repo.savedOrdersHistory[0])
        assertEquals(listOf("g1", "g2", "g3"), repo.savedOrdersHistory[1])
    }

    // -------------------------------------------------------------------------
    // Test Doubles
    // -------------------------------------------------------------------------

    private fun sampleGroup(
        id: String,
        name: String,
        isOwned: Boolean,
        members: List<GroupMember> = emptyList(),
    ): FlashGroup = FlashGroup(
        id = id,
        name = name,
        ownerUid = if (isOwned) "me" else "other",
        isOwned = isOwned,
        members = members,
    )

    private class FakeGroupRepository(
        initialGroups: List<FlashGroup> = emptyList(),
        initialOrderIds: List<String> = emptyList(),
        private val failDelete: Boolean = false,
        private val fetchGate: CompletableDeferred<Unit>? = null,
        private val terminationGate: CompletableDeferred<Unit>? = null,
        private val saveOrderGate: CompletableDeferred<Unit>? = null,
    ) : GroupRepository {
        private val _groups = MutableStateFlow(initialGroups)
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()

        private val _groupOrderIds = MutableStateFlow(initialOrderIds)
        override val groupOrderIds: StateFlow<List<String>> = _groupOrderIds.asStateFlow()

        override val orderedPages: Flow<List<List<FlashGroup>>> = combine(_groups, _groupOrderIds) { g, order ->
            GroupPages.paginate(g, order)
        }

        val savedOrdersHistory = mutableListOf<List<String>>()
        val deletedGroupIds = mutableListOf<String>()
        val leftGroupIds = mutableListOf<String>()
        var deleteAttempts = 0
        var leaveAttempts = 0
        var saveOrderAttempts = 0

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
            fetchGate?.await()
            return Result.success(_groups.value)
        }

        override suspend fun createGroup(
            name: String,
            iconSpec: GroupIconSpec,
            iconPngBytes: ByteArray?,
        ): Result<FlashGroup> {
            val created = FlashGroup(
                id = "created_${_groups.value.size + 1}",
                name = name,
                ownerUid = "me",
                isOwned = true,
                iconSpec = iconSpec,
            )
            _groups.value = _groups.value + created
            return Result.success(created)
        }

        override suspend fun updateGroup(
            groupId: String,
            name: String,
            iconSpec: GroupIconSpec,
            iconPngBytes: ByteArray?,
        ): Result<FlashGroup> {
            val existing = _groups.value.firstOrNull { it.id == groupId }
                ?: return Result.failure(IllegalArgumentException("Group not found"))
            val updated = existing.copy(name = name, iconSpec = iconSpec)
            _groups.value = _groups.value.map { if (it.id == groupId) updated else it }
            return Result.success(updated)
        }

        override suspend fun deleteGroup(groupId: String): Result<Unit> {
            deleteAttempts += 1
            terminationGate?.await()
            if (failDelete) return Result.failure(IllegalStateException("Delete failed"))
            deletedGroupIds.add(groupId)
            _groups.value = _groups.value.filterNot { it.id == groupId }
            return Result.success(Unit)
        }

        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
        override suspend fun leaveGroup(groupId: String): Result<Unit> {
            leaveAttempts += 1
            terminationGate?.await()
            leftGroupIds.add(groupId)
            _groups.value = _groups.value.filterNot { it.id == groupId }
            return Result.success(Unit)
        }

        override suspend fun saveGroupOrder(orderIds: List<String>) {
            saveOrderAttempts += 1
            saveOrderGate?.await()
            savedOrdersHistory.add(orderIds)
            _groupOrderIds.value = orderIds
        }

        override suspend fun ensureShareUrl(groupId: String): Result<String> =
            Result.success("https://flashpaper.app/invite/$groupId")

        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit

        override suspend fun processPendingInvites(): Int = 0
    }

    private class FakeUserRepository(
        currentUser: FlashUser? = null,
        friends: List<FlashUser> = emptyList(),
    ) : UserRepository {
        private val _currentUser = MutableStateFlow(currentUser)
        override val currentUser: StateFlow<FlashUser?> = _currentUser.asStateFlow()

        private val _friends = MutableStateFlow(friends)
        override val friends: StateFlow<List<FlashUser>> = _friends.asStateFlow()

        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.failure(UnsupportedOperationException())

        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(_friends.value)
    }
}
