package com.joeblau.flashpaper.feature.groups

import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

@OptIn(ExperimentalCoroutinesApi::class)
class Pack1GroupEditorModeTest {
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // F117: GroupEditorMode.Edit never falls back to Create mode when existingGroup is transiently
    // missing during cold hydration or remote/local deletion.
    @Test
    fun editModeNeverMorphsIntoCreateModeDuringHydrationOrDeletion() = runTest {
        val group = FlashGroup(id = "g+1%20id", name = "Weekend", ownerUid = "alice", isOwned = true)
        val groupsFlow = MutableStateFlow<List<FlashGroup>>(emptyList())
        var createCalls = 0
        var updateCalls = 0
        val repo = object : GroupRepository {
            override val groups: StateFlow<List<FlashGroup>> = groupsFlow
            override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
            override val orderedPages = kotlinx.coroutines.flow.flowOf(emptyList<List<FlashGroup>>())
            override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
                groupsFlow.value = listOf(group)
                return Result.success(listOf(group))
            }
            override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> {
                createCalls += 1
                return Result.success(group.copy(name = name))
            }
            override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> {
                updateCalls += 1
                return Result.success(group.copy(id = groupId, name = name))
            }
            override suspend fun deleteGroup(groupId: String): Result<Unit> {
                // Mirror CloudGroupRepository: drops from groupsFlow BEFORE returning to onDeleted().
                groupsFlow.value = emptyList()
                return Result.success(Unit)
            }
            override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
            override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
            override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
            override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.failure(UnsupportedOperationException())
            override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = Result.failure(UnsupportedOperationException())
            override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
            override suspend fun processPendingInvites(): Int = 0
        }

        // Constructed with existingGroup = null (process death hydration) in explicit Edit mode.
        val vm = GroupEditorViewModel(
            existingGroup = null,
            groupRepository = repo,
            workDispatcher = testDispatcher,
            mode = GroupEditorMode.Edit(group.id),
        )
        assertFalse("Edit mode must never report isNewGroup = true", vm.uiState.value.isNewGroup)
        assertTrue(vm.uiState.value.isLoadingGroup)

        advanceUntilIdle()
        assertFalse(vm.uiState.value.isLoadingGroup)
        assertFalse(vm.uiState.value.isNewGroup)
        assertEquals("Weekend", vm.uiState.value.nameInput)

        // Saving in Edit mode ALWAYS calls updateGroup, NEVER createGroup, and emits GroupEditorOutcome.Saved.
        vm.updateName("Weekend Updated")
        vm.save()
        advanceUntilIdle()
        val savedOutcome = vm.uiState.value.outcome as? GroupEditorOutcome.Saved
        assertEquals("Weekend Updated", savedOutcome?.group?.name)
        assertEquals(0, createCalls)
        assertEquals(1, updateCalls)
        vm.acknowledgeOutcome()

        // Deleting removes group from repo before returning: must stay in Edit mode and emit GroupEditorOutcome.Deleted.
        assertTrue(vm.deleteGroup("CONFIRM"))
        advanceUntilIdle()
        assertEquals(GroupEditorOutcome.Deleted, vm.uiState.value.outcome)
        assertFalse(vm.uiState.value.isNewGroup)
    }
}
