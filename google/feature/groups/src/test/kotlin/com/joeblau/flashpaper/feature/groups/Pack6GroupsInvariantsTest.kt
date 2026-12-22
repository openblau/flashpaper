package com.joeblau.flashpaper.feature.groups

import androidx.lifecycle.ViewModelStore
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconEncoder
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.groupIconCacheKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pack 6 Groups invariants covering F031, F120, F214, F215, F217, and F260.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack6GroupsInvariantsTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // F031: Confirmed GroupEditorViewModel.deleteGroup completes even if viewModelScope is cancelled mid-flight.
    @Test
    fun groupEditorDeleteCompletesAfterViewModelStoreClear() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val group = FlashGroup(id = "g1", name = "Crew", ownerUid = "me", isOwned = true)
        val repo = InvariantGroupRepository(initialGroups = listOf(group), deleteGate = gate)
        val store = ViewModelStore()
        val vm = GroupEditorViewModel(
            existingGroup = group,
            groupRepository = repo,
            workDispatcher = testDispatcher,
        )
        // Register into ViewModelStore so store.clear() cancels vm.viewModelScope cleanly.
        val putMethod = ViewModelStore::class.java.getDeclaredMethod("put", String::class.java, androidx.lifecycle.ViewModel::class.java)
        putMethod.isAccessible = true
        putMethod.invoke(store, "editor", vm)

        assertTrue(vm.deleteGroup("CONFIRM"))
        runCurrent()
        assertEquals(1, repo.deleteStarts)
        assertEquals(0, repo.deleteCompletions)

        // Simulate CameraMenuSheet swipe-away destroying the NavBackStackEntry & cancelling viewModelScope.
        store.clear()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            "NonCancellable deleteGroup must finish repository cleanup after viewModelScope cancellation",
            1,
            repo.deleteCompletions,
        )
        assertTrue(repo.groups.value.isEmpty())
    }

    // F120: GroupIconEncoder steps down dimensions and falls back to JPEG to fit strictly within 512 KB.
    @Test
    fun groupIconEncoderDownscalesAndFallsBackWithinMaxBytes() {
        val maxBytes = Constants.GROUP_ICON_MAX_BYTES
        val triedPngDims = mutableListOf<Int>()
        val downscaledPng = GroupIconEncoder.selectWithinBudget(
            targetSizePx = 512,
            maxBytes = maxBytes,
            encodePng = { dim ->
                triedPngDims += dim
                if (dim >= 384) ByteArray(maxBytes + 10_000) else ByteArray(maxBytes - 1_024)
            },
            encodeJpeg = { _, _ -> error("Should succeed with 256px PNG before JPEG fallback") },
        )
        assertNotNull(downscaledPng)
        assertTrue(downscaledPng!!.size <= maxBytes)
        assertEquals(listOf(512, 384, 256), triedPngDims)

        // When every PNG dimension exceeds budget, falls back to JPEG qualities.
        val triedJpegSteps = mutableListOf<Pair<Int, Int>>()
        val jpegFallback = GroupIconEncoder.selectWithinBudget(
            targetSizePx = 512,
            maxBytes = maxBytes,
            encodePng = { ByteArray(maxBytes + 1) },
            encodeJpeg = { dim, quality ->
                triedJpegSteps += dim to quality
                if (dim == 512 && quality == 85) ByteArray(120_000) else ByteArray(maxBytes + 1)
            },
        )
        assertNotNull(jpegFallback)
        assertEquals(120_000, jpegFallback!!.size)
        assertEquals(listOf(512 to 92, 512 to 85), triedJpegSteps)

        // Returns null when nothing fits within the budget.
        val impossible = GroupIconEncoder.selectWithinBudget(
            targetSizePx = 512,
            maxBytes = maxBytes,
            encodePng = { ByteArray(maxBytes + 1) },
            encodeJpeg = { _, _ -> ByteArray(maxBytes + 1) },
        )
        assertNull(impossible)
    }

    // F120: GroupEditorViewModel.applyCustomPhoto rejects oversize payloads immediately at selection.
    @Test
    fun groupEditorApplyCustomPhotoRejectsOversizePayloadImmediately() = runTest(testDispatcher) {
        val repo = InvariantGroupRepository()
        val haptics = RecordingHapticsEngine()
        val vm = GroupEditorViewModel(
            existingGroup = null,
            groupRepository = repo,
            haptics = haptics,
            workDispatcher = testDispatcher,
        )

        val acceptedOversize = vm.applyCustomPhoto(
            pngBytes = ByteArray(Constants.GROUP_ICON_MAX_BYTES + 1) { 1 },
            previewBitmap = null,
            alreadyStripped = true,
        )
        assertFalse(acceptedOversize)
        assertFalse(vm.uiState.value.customPhotoChanged)
        assertFalse(vm.uiState.value.iconSpec.mark is GroupIconMark.CustomPhoto)
        assertEquals("Group image must be no larger than 512 KB.", vm.uiState.value.errorMessage)

        val acceptedValid = vm.applyCustomPhoto(
            pngBytes = ByteArray(1024) { 2 },
            previewBitmap = null,
            alreadyStripped = true,
        )
        assertTrue(acceptedValid)
        assertTrue(vm.uiState.value.customPhotoChanged)
        assertEquals(GroupIconMark.CustomPhoto, vm.uiState.value.iconSpec.mark)
        assertNull(vm.uiState.value.errorMessage)
    }

    // F214: groupIconCacheKey invalidates whenever updatedAtEpochMs advances at the same file:// URI.
    @Test
    fun groupIconCacheKeyChangesWhenUpdatedAtAdvancesAtSameUri() {
        val base = FlashGroup(
            id = "g1",
            name = "Crew",
            ownerUid = "me",
            isOwned = true,
            iconUrl = "file:///data/user/0/com.joeblau.flashpaper/files/group-icons/g1.png",
            iconSpec = GroupIconSpec(GroupIconMark.CustomPhoto, GroupIconTint.BLUE),
            updatedAtEpochMs = 1_000L,
        )
        val replaced = base.copy(updatedAtEpochMs = 2_000L)
        assertNotEquals(groupIconCacheKey(base), groupIconCacheKey(replaced))
    }

    // F215: commitReorderedGroups never resurrects deleted groups, never erases synced groups,
    // and reconciles _uiState even when MutableStateFlow conflates an equal saved order.
    @Test
    fun commitReorderedGroupsReconcilesAgainstLiveRepositoryState() = runTest(testDispatcher) {
        val g1 = FlashGroup(id = "g1", name = "One", ownerUid = "me", isOwned = true)
        val g2 = FlashGroup(id = "g2", name = "Two", ownerUid = "me", isOwned = true)
        val g3 = FlashGroup(id = "g3", name = "Three", ownerUid = "me", isOwned = true)
        val repo = InvariantGroupRepository(
            initialGroups = listOf(g1, g2, g3),
            initialOrderIds = listOf("g1", "g2", "g3"),
        )
        val vm = MyGroupsViewModel(repo)
        advanceUntilIdle()
        assertEquals(listOf("g1", "g2", "g3"), vm.uiState.value.orderedGroups.map { it.id })

        // Mid-drag: g3 is deleted remotely/locally while _groupOrderIds remains ["g1", "g2", "g3"].
        repo.setGroupsDirectly(listOf(g1.copy(name = "One Renamed"), g2))
        advanceUntilIdle()
        assertEquals(listOf("g1", "g2"), vm.uiState.value.orderedGroups.map { it.id })

        // Drag ended with stale drag-start IDs ["g1", "g2", "g3"]: g3 must NOT resurrect and rename must survive.
        vm.commitReorderedGroups(listOf("g1", "g2", "g3"))
        advanceUntilIdle()
        assertEquals(listOf("g1", "g2"), vm.uiState.value.orderedGroups.map { it.id })
        assertEquals("One Renamed", vm.uiState.value.orderedGroups.first().name)

        // Mid-drag: g4 is newly synced while user reorders g2 ahead of g1 -> g4 must NOT be erased.
        val g4 = FlashGroup(id = "g4", name = "Four", ownerUid = "me", isOwned = true)
        repo.setGroupsDirectly(listOf(g1.copy(name = "One Renamed"), g2, g4))
        advanceUntilIdle()
        vm.commitReorderedGroups(listOf("g2", "g1"))
        advanceUntilIdle()
        assertEquals(listOf("g2", "g1", "g4"), vm.uiState.value.orderedGroups.map { it.id })
    }

    // F217 + F260: State-driven GroupEditorOutcome survives config changes without UI callback capture
    // AND save() updates originalName / originalIconSpec / customPhotoChanged / existingIconUrl baselines.
    @Test
    fun groupEditorEmitsStateDrivenOutcomeAndRefreshesBaselinesOnSave() = runTest(testDispatcher) {
        val original = FlashGroup(
            id = "g1",
            name = "Weekend",
            ownerUid = "me",
            isOwned = true,
            iconUrl = "file:///icons/g1.png",
            iconSpec = GroupIconSpec(GroupIconMark.Symbol("star.fill"), GroupIconTint.BLUE),
            updatedAtEpochMs = 1_000L,
        )
        val repo = InvariantGroupRepository(initialGroups = listOf(original))
        val vm = GroupEditorViewModel(
            existingGroup = original,
            groupRepository = repo,
            workDispatcher = testDispatcher,
        )

        vm.updateName("Road Trip")
        assertTrue(vm.applyCustomPhoto(ByteArray(512) { 7 }, previewBitmap = null, alreadyStripped = true))
        assertTrue(vm.uiState.value.canSave)

        vm.save()
        advanceUntilIdle()

        // F217: Terminal outcome is stored in state (surviving activity recreation) and blocks duplicate saves.
        val outcome = vm.uiState.value.outcome as? GroupEditorOutcome.Saved
        assertNotNull(outcome)
        assertEquals("Road Trip", outcome!!.group.name)
        assertFalse(vm.uiState.value.canSave)
        assertFalse(vm.uiState.value.canDelete)

        // F260: Baselines updated to savedGroup, customPhotoChanged cleared, and renaming back to "Weekend" is allowed.
        assertEquals("Road Trip", vm.uiState.value.originalName)
        assertEquals(GroupIconMark.CustomPhoto, vm.uiState.value.originalIconSpec?.mark)
        assertFalse(vm.uiState.value.customPhotoChanged)
        assertEquals(2_000L, vm.uiState.value.existingIconUpdatedAtEpochMs)

        vm.acknowledgeOutcome()
        assertNull(vm.uiState.value.outcome)
        assertFalse("Unchanged after save must disable Save", vm.uiState.value.canSave)

        // Renaming back to the pre-edit original name "Weekend" must be enabled because originalName updated!
        vm.updateName("Weekend")
        assertTrue("Renaming back to pre-edit name must be allowed after baseline refresh", vm.uiState.value.canSave)

        // Deleting emits GroupEditorOutcome.Deleted into state.
        assertTrue(vm.deleteGroup("CONFIRM"))
        advanceUntilIdle()
        assertEquals(GroupEditorOutcome.Deleted, vm.uiState.value.outcome)
    }

    private class InvariantGroupRepository(
        initialGroups: List<FlashGroup> = emptyList(),
        initialOrderIds: List<String> = emptyList(),
        private val deleteGate: CompletableDeferred<Unit>? = null,
    ) : GroupRepository {
        private val _groups = MutableStateFlow(initialGroups)
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()

        private val _groupOrderIds = MutableStateFlow(initialOrderIds)
        override val groupOrderIds: StateFlow<List<String>> = _groupOrderIds.asStateFlow()

        override val orderedPages: Flow<List<List<FlashGroup>>> = combine(_groups, _groupOrderIds) { g, order ->
            GroupPages.paginate(g, order)
        }

        var deleteStarts = 0
        var deleteCompletions = 0

        fun setGroupsDirectly(next: List<FlashGroup>) {
            _groups.value = next
        }

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(_groups.value)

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
                updatedAtEpochMs = 2_000L,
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
                ?: return Result.failure(IllegalArgumentException("Not found"))
            val updated = existing.copy(
                name = name,
                iconSpec = iconSpec,
                updatedAtEpochMs = existing.updatedAtEpochMs + 1_000L,
            )
            _groups.value = _groups.value.map { if (it.id == groupId) updated else it }
            return Result.success(updated)
        }

        override suspend fun deleteGroup(groupId: String): Result<Unit> {
            deleteStarts += 1
            deleteGate?.await()
            _groups.value = _groups.value.filterNot { it.id == groupId }
            deleteCompletions += 1
            return Result.success(Unit)
        }

        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) {
            _groupOrderIds.value = orderIds
        }

        override suspend fun ensureShareUrl(groupId: String): Result<String> =
            Result.success("https://flashpaper.joeblau.com/invite/$groupId")

        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }
}
