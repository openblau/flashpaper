package com.joeblau.flashpaper

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.test.espresso.Espresso.pressBack
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.PairedContacts
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.model.PhoneRoster
import com.joeblau.flashpaper.feature.groups.GroupEditorScreen
import com.joeblau.flashpaper.feature.groups.GroupShareSheet
import com.joeblau.flashpaper.feature.groups.MyGroupsScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class GroupMembershipTest {
    @get:Rule val compose = createComposeRule()

    private val groups = TestGroups()
    private val phones = TestPhones()

    private fun openEditor(group: FlashGroup?) {
        compose.setContent {
            FlashpaperTheme {
                GroupEditorScreen(groupRepository = groups, existingGroup = group, currentUserUid = "me",
                    peerNotifications = phones, onDismiss = {})
            }
        }
    }

    @Test
    fun ownerCanCreateAnInviteFromTheUnchangedEditor() {
        openEditor(groups.groups.value.first())
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Invite iPhone or Android").assertDoesNotExist()
        compose.onNodeWithText("Create Invite Link").assertDoesNotExist()
        compose.onNodeWithText("Invite Link").performScrollTo().performClick()
        compose.onNodeWithText("https://flashpaper-app.web.app/join/invite?group=Alpha&admin=Me#sample1").assertIsDisplayed()
        compose.onNodeWithText("Copy Link").assertIsDisplayed()
        compose.onNodeWithText("Share").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String>(), groups.linkRequests) }
    }

    @Test
    fun newGroupOpensMembersWithoutGeneratingAnInvite() {
        compose.setContent {
            FlashpaperTheme {
                MyGroupsScreen(groupRepository = groups, currentUserUid = "me", peerNotifications = phones,
                    createdGroupId = "alpha")
            }
        }
        compose.onNodeWithText("Invite Link").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("One-time invite").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, phones.phoneLinks)
            assertEquals(emptyList<String>(), groups.linkRequests)
        }
    }

    @Test
    fun managingMembersCreatesFreshLinksOnEachTap() {
        openGroups()
        compose.onNodeWithText("Alpha").performClick()
        for (number in 1..2) {
            compose.onNodeWithText("Invite Link").performScrollTo().performClick()
            val url = "https://flashpaper-app.web.app/join/invite?group=Alpha&admin=Me#sample" + number
            compose.onNodeWithText(url).assertIsDisplayed()
            compose.onNodeWithText("Copy Link").assertIsDisplayed()
            compose.onNodeWithText("Share").assertIsDisplayed()
            pressBack()
            compose.onNodeWithText(url).assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(emptyList<String>(), groups.linkRequests) }
    }

    @Test
    fun editorNeverReusesAnOldAndroidOnlyLink() {
        val url = "https://flashpaper.joeblau.com/invite/existing_123"
        openEditor(groups.groups.value.first().copy(shareUrl = url))
        compose.onNodeWithText(url).assertDoesNotExist()
        compose.onNodeWithText("Invite Link").performScrollTo().performClick()
        compose.onNodeWithText("https://flashpaper-app.web.app/join/invite?group=Alpha&admin=Me#sample1").assertIsDisplayed()
        compose.onNodeWithText("Create Invite Link").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), groups.linkRequests) }
    }

    @Test
    fun memberCannotCreateAnInviteInTheEditor() {
        openEditor(groups.groups.value.first().copy(isOwned = false, ownerUid = "someoneElse"))
        compose.onNodeWithText("Invite Link").assertDoesNotExist()
        compose.onNodeWithText("Invite iPhone or Android").assertDoesNotExist()
    }

    @Test
    fun unsavedGroupDoesNotOfferAnInvite() {
        openEditor(null)
        compose.onNodeWithText("Invite Link").assertDoesNotExist()
        compose.onNodeWithText("Invite iPhone or Android").assertDoesNotExist()
    }

    @Test
    fun shareSheetCannotDismissWhileAnInviteIsBeingCreated() {
        val gate = CompletableDeferred<Unit>()
        phones.linkGate = gate
        openGroups()
        compose.onNodeWithText("Alpha").performClick()
        compose.onNodeWithText("Invite Link").performScrollTo().performClick()
        compose.onNodeWithText("Creating link…").assertIsDisplayed()

        pressBack()

        // On API 33+ the sheet's own back callback must not slide it away and leave an invisible
        // dialog window blocking touches, so the sheet has to stay on screen, not just composed.
        compose.onNodeWithText("Creating link…").assertIsDisplayed()
        compose.runOnIdle { gate.complete(Unit) }
        compose.onNodeWithText("One-time invite").assertIsDisplayed()
    }

    @Test
    fun phoneGroupSheetCannotDismissWhileJoinIsInFlight() {
        val gate = CompletableDeferred<Unit>()
        phones.joinGate = gate
        phones.rows = listOf(PhoneMembership("invite-1", "Road Trip", "sam", false, 1, State.INVITED))
        openGroups()
        compose.onNodeWithText("Road Trip").performClick()
        compose.onNodeWithText("Join Group").performClick()

        pressBack()

        // F095: On API 33+, BusyModalBottomSheet must block predictive Back and re-show if dismissed
        // while busy so the sheet never slides hidden while keeping a touch-blocking window mounted.
        compose.onNodeWithText("Road Trip").assertIsDisplayed()
        compose.onNodeWithText("Decline Invitation").assertIsNotEnabled()
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Send Group Tap").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Send Group Tap").assertIsDisplayed()
    }

    @Test
    fun leavingAGroupClosesTheShareSheetBeforeTheGroupDisappears() {
        groups.leaveResult = Result.success(Unit)
        val left = mutableListOf<String>()
        val group = FlashGroup(
            "joined", "Joined", "owner", isOwned = false,
            members = listOf(GroupMember("owner", "Owner", isOwner = true), GroupMember("me", "Me", isAccepted = true)),
        )
        compose.setContent {
            FlashpaperTheme {
                GroupShareSheet(
                    group = group,
                    groupRepository = groups,
                    currentUserUid = "me",
                    onDismiss = {},
                    onLeftGroup = { left.add(it.id) },
                )
            }
        }
        compose.onNodeWithText("Leave Group").performScrollTo().performClick()
        compose.onNode(
            hasText("Leave Group") and hasClickAction() and
                hasAnyAncestor(hasAnyDescendant(hasText("Are you sure", substring = true))),
        ).performClick()

        compose.waitUntil(timeoutMillis = 10_000) { left.isNotEmpty() }
        assertEquals(listOf("joined"), left)
    }

    @Test
    fun deletingAGroupClosesTheShareSheetBeforeTheGroupDisappears() {
        groups.deleteResult = Result.success(Unit)
        val deleted = mutableListOf<String>()
        compose.setContent {
            FlashpaperTheme {
                GroupShareSheet(
                    group = groups.groups.value.first(),
                    groupRepository = groups,
                    currentUserUid = "me",
                    onDismiss = {},
                    onDeletedGroup = { deleted.add(it.id) },
                )
            }
        }
        compose.onNodeWithText("Delete Group").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextInput("CONFIRM")
        compose.onNode(
            hasText("Delete") and hasClickAction() and
                hasAnyAncestor(hasAnyDescendant(hasText("CONFIRM", substring = true))),
        ).performClick()

        compose.waitUntil(timeoutMillis = 10_000) { deleted.isNotEmpty() }
        assertEquals(listOf("alpha"), deleted)
    }

    @Test
    fun eachNewGroupPresentationStartsWithCleanEditorState() {
        var setVisible: ((Boolean) -> Unit)? = null
        compose.setContent {
            FlashpaperTheme {
                var visible by remember { mutableStateOf(true) }
                setVisible = { visible = it }
                if (visible) {
                    GroupEditorScreen(groupRepository = groups, existingGroup = null, onDismiss = {})
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Stale draft")

        compose.runOnIdle { setVisible?.invoke(false) }
        compose.runOnIdle { setVisible?.invoke(true) }

        compose.onNodeWithText("New Group").assertIsDisplayed()
        compose.onNodeWithText("Stale draft").assertDoesNotExist()
    }

    @Test
    fun backCannotDismissGroupEditorDuringSave() {
        val gate = CompletableDeferred<Unit>()
        groups.createGate = gate
        var dismissCount = 0
        compose.setContent {
            FlashpaperTheme {
                GroupEditorScreen(
                    groupRepository = groups,
                    existingGroup = null,
                    onDismiss = { dismissCount += 1 },
                )
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("New crew")
        compose.onNodeWithText("Create").performClick()

        pressBack()

        compose.onNodeWithText("New Group").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, dismissCount)
            gate.complete(Unit)
        }
        compose.waitUntil(timeoutMillis = 5_000) { dismissCount == 1 }
    }

    private fun openGroups() {
        compose.setContent {
            FlashpaperTheme {
                MyGroupsScreen(groupRepository = groups, currentUserUid = "me", peerNotifications = phones)
            }
        }
        compose.onNodeWithText("Manage Members").assertDoesNotExist()
        compose.onNodeWithContentDescription("Paired Phones").assertDoesNotExist()
        compose.onNodeWithContentDescription("Tap to Pair").assertIsDisplayed()
        compose.onNodeWithContentDescription("New Group").assertIsDisplayed()
    }

    @Test
    fun ownerCanInviteAndRemoveInOneGroupWithoutAffectingAnother() {
        openGroups()
        compose.onNodeWithText("Alpha").performClick()
        compose.onNodeWithText("Owner · 3 members").assertIsDisplayed()
        compose.onNodeWithContentDescription("Options for Owner").assertDoesNotExist()
        compose.onNodeWithText("June").assertDoesNotExist()
        compose.onNodeWithText("Invite Paired Phones").performClick()
        compose.onNodeWithText("Invite to Alpha").assertIsDisplayed()
        compose.onNodeWithText("Invite").assertIsNotEnabled()
        compose.onNodeWithText("June").assertIsDisplayed().performClick()
        compose.onNodeWithText("Invite").performClick()
        compose.onNodeWithText("Invited").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Options for Sam").performScrollTo().performClick()
        compose.onNodeWithText("Remove Member").performClick()
        compose.onNodeWithText("Remove Sam from Alpha?").assertIsDisplayed()
        compose.onNodeWithText("Remove Member").performClick()
        compose.onNodeWithText("Sam").assertDoesNotExist()
        compose.onNodeWithContentDescription("Options for Kim").performScrollTo().performClick()
        compose.onNodeWithText("Remove Member").performClick()
        compose.onNodeWithText("Remove Kim from Alpha?").assertIsDisplayed()
        compose.onNodeWithText("Remove Member").performClick()
        compose.onNodeWithText("Kim").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("me"), groups.groups.value.first().members.map { it.uid })
            assertEquals(listOf("me", "kim"), groups.groups.value.last().members.map { it.uid })
            assertEquals(listOf("other" to "sam", "other" to "june", "alpha" to "june"),
                phones.rows.map { it.group to it.peer })
        }
    }

    @Test
    fun cancelingAnInvitationKeepsThatPhonesOtherMembership() {
        phones.rows = phones.rows + PhoneMembership("alpha", "Alpha", "june", true, 4, State.INVITED)
        openGroups()
        compose.onNodeWithText("Alpha").performClick()
        compose.onNodeWithContentDescription("Options for June").performScrollTo().performClick()
        compose.onNodeWithText("Resend Invitation").assertIsDisplayed()
        compose.onNodeWithText("Cancel Invitation").performClick()
        compose.onNodeWithText("Cancel the invitation for June to join Alpha?").assertIsDisplayed()
        compose.onNodeWithText("Cancel Invitation").performClick()
        compose.onNodeWithText("Invited").assertDoesNotExist()
        compose.runOnIdle { assertEquals("other", phones.rows.single { it.peer == "june" }.group) }
    }

    @Test
    fun joinedGroupUpdatesOpenSheetWhenOwnerSharesAndRemovesMembers() {
        val joined = PhoneMembership("group", "Content", "sam", false, 1, State.MEMBER, viaLink = true)
        phones.rows = listOf(joined)
        openGroups()
        compose.onNodeWithText("Manage").performClick()
        compose.onNodeWithText("Owner · Sam").assertIsDisplayed()
        val people = listOf(GroupMember("owner", "Alex", isOwner = true), GroupMember("cloud", "Prasanth"),
            GroupMember("member", "Doodle"))
        compose.runOnIdle {
            assertEquals(listOf(joined), phones.requests)
            phones.snapshots[joined] = PhoneRoster(true, people.dropLast(1) + GroupMember("member", "Member"))
            phones.groupChanges.value++
        }
        compose.onNodeWithText("Prasanth").assertIsDisplayed()
        compose.onNodeWithText("Doodle").assertDoesNotExist()
        compose.runOnIdle {
            phones.snapshots[joined] = PhoneRoster(true, people)
            phones.groupChanges.value++
        }
        compose.onNodeWithText("Alex").assertIsDisplayed()
        compose.onNodeWithText("Doodle").assertIsDisplayed()
        compose.onNodeWithText("You · Member").assertIsDisplayed()
        compose.onNodeWithText("Owner · Sam").assertDoesNotExist()
        compose.onNodeWithText("June").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(joined), phones.requests)
            phones.snapshots[joined] = PhoneRoster(true, people.take(1))
            phones.groupChanges.value++
        }
        compose.onNodeWithText("Doodle").assertDoesNotExist()
        compose.onNodeWithText("Alex").assertIsDisplayed()
    }

    @Test
    fun joinedGroupOpensOnlyItsOwnMembership() {
        phones.rows = listOf(
            PhoneMembership("same-id", "Road trip", "sam", false, 1, State.MEMBER),
            PhoneMembership("same-id", "Book club", "june", false, 2, State.MEMBER),
        )
        openGroups()
        compose.onAllNodesWithText("Manage")[1].performClick()
        compose.onNodeWithText("Owner · June").assertIsDisplayed()
        compose.onNodeWithText("Owner · Sam").assertDoesNotExist()
        compose.onNodeWithText("Invite Paired Phones").assertDoesNotExist()
        compose.onNodeWithText("Leave Group").performClick()
        compose.onNode(hasText("Leave Group") and hasAnyAncestor(hasAnyDescendant(hasText("Leave Group?"))))
            .performClick()
        compose.runOnIdle { assertEquals("sam", phones.rows.single().peer) }
    }

    private class TestGroups : GroupRepository {
        private val members = listOf(GroupMember("me", "Owner", isOwner = true), GroupMember("kim", "Kim"))
        override val groups = MutableStateFlow(listOf(
            FlashGroup("alpha", "Alpha", "me", isOwned = true, members = members),
            FlashGroup("other", "Other", "me", isOwned = true, members = members),
        ))
        override val groupOrderIds = MutableStateFlow(emptyList<String>())
        override val orderedPages = groups.map { listOf(it) }
        override suspend fun fetchAllGroups() = Result.success(groups.value)
        var createGate: CompletableDeferred<Unit>? = null
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> {
            groups.value = groups.value.map { group ->
                if (group.id == groupId) group.copy(members = group.members.filterNot { it.uid == memberUid }) else group
            }
            return Result.success(Unit)
        }
        override suspend fun createGroup(
            name: String,
            iconSpec: GroupIconSpec,
            iconPngBytes: ByteArray?,
        ): Result<FlashGroup> {
            createGate?.await()
            val created = FlashGroup("created", name, "me", isOwned = true, iconSpec = iconSpec)
            groups.value = groups.value + created
            return Result.success(created)
        }
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) = error("update")
        var deleteResult: Result<Unit>? = null
        var leaveResult: Result<Unit>? = null
        override suspend fun deleteGroup(groupId: String) = deleteResult ?: error("delete")
        override suspend fun leaveGroup(groupId: String) = leaveResult ?: error("leave")
        override suspend fun saveGroupOrder(orderIds: List<String>) = error("order")
        val linkRequests = mutableListOf<String>()
        override suspend fun ensureShareUrl(groupId: String): Result<String> {
            linkRequests.add(groupId)
            return Result.success("https://flashpaper.joeblau.com/invite/${groupId}_123")
        }
        override suspend fun acceptInvitation(inviteUrl: String) = error("accept")
        override suspend fun enqueuePendingInvite(inviteUrl: String) = error("enqueue")
        override suspend fun processPendingInvites() = error("process")
    }

    private class TestPhones : PeerNotifications {
        override val groupChanges = MutableStateFlow(0L)
        var rows = listOf(
            PhoneMembership("alpha", "Alpha", "sam", true, 1, State.MEMBER),
            PhoneMembership("other", "Other", "sam", true, 2, State.MEMBER),
            PhoneMembership("other", "Other", "june", true, 3, State.MEMBER),
        )
        var phoneLinks = 0
        var linkGate: CompletableDeferred<Unit>? = null
        var joinGate: CompletableDeferred<Unit>? = null
        override suspend fun createPhoneLink(group: FlashGroup): String {
            linkGate?.await()
            // The preview labels must survive sharing; canonicalPhoneLink is only a validity gate.
            return "https://flashpaper-app.web.app/join/invite?group=${group.name}&admin=Me#sample" + (++phoneLinks)
        }
        override fun canonicalPhoneLink(text: String): String? {
            if (!text.startsWith("https://flashpaper-app.web.app/join/")) return null
            val token = text.substringAfter('#', "")
            return token.takeIf { it.startsWith("sample") }
                ?.let { "https://flashpaper-app.web.app/join/#$it" }
        }
        override suspend fun contacts() = PairedContacts(mapOf("sam" to "Sam", "june" to "June"))
        val snapshots = mutableMapOf<PhoneMembership, PhoneRoster>()
        val requests = mutableListOf<PhoneMembership>()
        override fun requestPhoneRoster(row: PhoneMembership) { requests.add(row) }
        override suspend fun phoneRoster(row: PhoneMembership) = snapshots[row]
        override suspend fun memberships() = rows
        override suspend fun invitePhone(group: FlashGroup, peer: String) {
            rows = rows + PhoneMembership(group.id, group.name, peer, true, 4, State.INVITED)
            groupChanges.value++
        }
        override suspend fun endMembership(membership: PhoneMembership) {
            rows = rows - membership
            groupChanges.value++
        }
        override suspend fun refresh() = Unit
        override suspend fun tapGroup(membership: PhoneMembership) = error("tap")
        override suspend fun nearbyOffer(group: FlashGroup, peer: ByteArray) = error("offer")
        override suspend fun receiveOffer(bytes: ByteArray, peer: ByteArray) = error("receive")
        override suspend fun joinGroup(membership: PhoneMembership) {
            joinGate?.await()
            rows = rows.map { if (it == membership) it.copy(state = State.MEMBER) else it }
            groupChanges.value++
        }
        override suspend fun saveList(name: String, selection: Set<String>) = error("list")
        override suspend fun renamePhone(id: String, name: String) = error("rename")
        override suspend fun unpair(id: String) = error("unpair")
        override suspend fun sendTap(peer: ByteArray) = error("send")
    }
}
