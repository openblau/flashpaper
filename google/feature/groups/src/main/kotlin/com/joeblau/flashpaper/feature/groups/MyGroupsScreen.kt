package com.joeblau.flashpaper.feature.groups

import com.joeblau.flashpaper.core.design.visualizePopupTouches
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.PhoneMembership
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GroupLoadingPlaceholder
import com.joeblau.flashpaper.core.haptics.confirm
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Presentation mode for [MyGroupsScreen]:
 * - [CAMERA_PAGES]: 1:1 Apple 8-slot-per-page ordering synced to the Camera tile grid.
 * - [OWNED_AND_MEMBER]: Explicit grouped view separating Owned vs Member groups.
 */
enum class MyGroupsViewMode {
    CAMERA_PAGES,
    OWNED_AND_MEMBER,
}

/**
 * Pure-JVM ordering, 8-slot pagination, and Owned/Member partitioning helper mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Camera/Models/GroupPages.swift`.
 */
object GroupOrderController {

    fun orderedGroups(
        groups: List<FlashGroup>,
        savedOrderIds: List<String>,
    ): List<FlashGroup> = GroupPages.orderGroups(groups, savedOrderIds)

    fun paginate(
        groups: List<FlashGroup>,
        savedOrderIds: List<String>,
    ): List<List<FlashGroup>> = GroupPages.paginate(groups, savedOrderIds)

    fun partitionOwnedAndMember(
        groups: List<FlashGroup>,
        savedOrderIds: List<String>,
    ): Pair<List<FlashGroup>, List<FlashGroup>> {
        val ordered = orderedGroups(groups, savedOrderIds)
        return ordered.partition { it.isOwned }
    }

    /**
     * Moves the group at [fromFlatIndex] to [toFlatIndex] across the ordered visible groups,
     * preserving any temporarily missing saved IDs (Apple partial-fetch invariant).
     */
    fun reorderIds(
        groups: List<FlashGroup>,
        savedOrderIds: List<String>,
        fromFlatIndex: Int,
        toFlatIndex: Int,
    ): List<String> {
        val visibleIds = orderedGroups(groups, savedOrderIds).map { it.id }
        if (visibleIds.size <= 1) return mergePreservingMissing(visibleIds, savedOrderIds)
        if (fromFlatIndex !in visibleIds.indices || toFlatIndex !in visibleIds.indices || fromFlatIndex == toFlatIndex) {
            return mergePreservingMissing(visibleIds, savedOrderIds)
        }
        val movedVisible = GroupPages.move(visibleIds, fromFlatIndex, toFlatIndex)
        return mergePreservingMissing(movedVisible, savedOrderIds)
    }

    /**
     * Moves a group identified by `(fromPage, fromSlot)` to `(toPage, toSlot)` in the 8-slot
     * camera grid (`GroupPages.CAPACITY == 8`).
     */
    fun moveAcrossPages(
        groups: List<FlashGroup>,
        savedOrderIds: List<String>,
        fromPage: Int,
        fromSlot: Int,
        toPage: Int,
        toSlot: Int,
    ): List<String> {
        val visibleCount = orderedGroups(groups, savedOrderIds).size
        if (visibleCount <= 1) return mergePreservingMissing(orderedGroups(groups, savedOrderIds).map { it.id }, savedOrderIds)
        val clampedFromSlot = fromSlot.coerceIn(0, GroupPages.CAPACITY - 1)
        val clampedToSlot = toSlot.coerceIn(0, GroupPages.CAPACITY - 1)
        val fromFlat = (fromPage * GroupPages.CAPACITY + clampedFromSlot).coerceIn(0, visibleCount - 1)
        val toFlat = (toPage * GroupPages.CAPACITY + clampedToSlot).coerceIn(0, visibleCount - 1)
        return reorderIds(groups, savedOrderIds, fromFlat, toFlat)
    }

    private fun mergePreservingMissing(visibleIds: List<String>, savedOrderIds: List<String>): List<String> {
        val visibleSet = visibleIds.toHashSet()
        val trailingPreserved = savedOrderIds.filter { it !in visibleSet }
        return if (trailingPreserved.isEmpty()) visibleIds else visibleIds + trailingPreserved
    }
}

internal fun retainedGroupSheetId(selectedGroupId: String?, groups: List<FlashGroup>): String? =
    selectedGroupId?.takeIf { selected -> groups.any { it.id == selected } }

data class MyGroupsUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val orderedGroups: List<FlashGroup> = emptyList(),
    val pages: List<List<FlashGroup>> = emptyList(),
    val ownedGroups: List<FlashGroup> = emptyList(),
    val memberGroups: List<FlashGroup> = emptyList(),
    val viewMode: MyGroupsViewMode = MyGroupsViewMode.CAMERA_PAGES,
    val terminatingGroupIds: Set<String> = emptySet(),
    val errorMessage: String? = null,
)

class MyGroupsViewModel(
    private val groupRepository: GroupRepository,
    private val haptics: HapticsEngine? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MyGroupsUiState())
    val uiState: StateFlow<MyGroupsUiState> = _uiState.asStateFlow()
    private val groupOrderMutex = Mutex()
    private val groupsBeingTerminated = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            combine(
                groupRepository.groups,
                groupRepository.groupOrderIds,
            ) { groups, orderIds ->
                groups to orderIds
            }.collect { (groups, orderIds) ->
                applyGroupsToUiState(groups, orderIds)
            }
        }
        refreshGroups(initial = true)
    }

    private fun applyGroupsToUiState(groups: List<FlashGroup>, orderIds: List<String>) {
        val ordered = GroupOrderController.orderedGroups(groups, orderIds)
        val pages = ordered.chunked(GroupPages.CAPACITY)
        val (owned, member) = ordered.partition { it.isOwned }
        _uiState.update { current ->
            current.copy(
                // The first emission can be an empty cache while the account is syncing.
                isLoading = current.isLoading && ordered.isEmpty(),
                orderedGroups = ordered,
                pages = pages,
                ownedGroups = owned,
                memberGroups = member,
            )
        }
    }

    private fun mergeReorderedIds(
        reorderedVisibleIds: List<String>,
        liveGroups: List<FlashGroup>,
        savedOrderIds: List<String>,
    ): List<String> {
        val liveIds = liveGroups.mapTo(HashSet()) { it.id }
        val draggedLiveIds = reorderedVisibleIds.distinct().filter { it in liveIds }
        val draggedLiveSet = draggedLiveIds.toHashSet()
        val newlyAppearedLiveIds = GroupOrderController.orderedGroups(liveGroups, savedOrderIds)
            .map { it.id }
            .filter { it !in draggedLiveSet }
        val visibleOrder = draggedLiveIds + newlyAppearedLiveIds
        val visibleSet = visibleOrder.toHashSet()
        val trailingPreserved = savedOrderIds.filter { it !in visibleSet }
        return if (trailingPreserved.isEmpty()) visibleOrder else visibleOrder + trailingPreserved
    }

    fun refreshGroups(initial: Boolean = false) {
        viewModelScope.launch {
            if (!initial) {
                _uiState.update { it.copy(isRefreshing = true, errorMessage = null) }
            }
            val result = groupRepository.fetchAllGroups()
            _uiState.update { current ->
                current.copy(
                    isLoading = current.isLoading && !result.getOrNull().isNullOrEmpty(),
                    isRefreshing = false,
                    errorMessage = result.exceptionOrNull()?.localizedMessage,
                )
            }
        }
    }

    fun setViewMode(mode: MyGroupsViewMode) {
        if (_uiState.value.viewMode == mode) return
        haptics?.play(HapticCue.SELECTION)
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun moveGroup(fromFlatIndex: Int, toFlatIndex: Int) {
        // Capture what the user acted on from the rows they saw at tap time. Indices are only
        // meaningful against that snapshot; an earlier save may still be in flight.
        val visibleOrdered = _uiState.value.orderedGroups
        if (fromFlatIndex !in visibleOrdered.indices || toFlatIndex !in visibleOrdered.indices || fromFlatIndex == toFlatIndex) {
            return
        }
        val movedGroupId = visibleOrdered[fromFlatIndex].id
        val offset = toFlatIndex - fromFlatIndex
        haptics?.play(HapticCue.SELECTION)
        viewModelScope.launch {
            groupOrderMutex.withLock {
                val latestGroups = groupRepository.groups.value
                val latestSavedOrder = groupRepository.groupOrderIds.value
                val latestOrdered = GroupOrderController.orderedGroups(latestGroups, latestSavedOrder)
                val latestFrom = latestOrdered.indexOfFirst { it.id == movedGroupId }
                if (latestFrom < 0) return@withLock
                val latestTo = (latestFrom + offset).coerceIn(latestOrdered.indices)
                if (latestTo == latestFrom) return@withLock
                val newOrderIds = GroupOrderController.reorderIds(
                    groups = latestGroups,
                    savedOrderIds = latestSavedOrder,
                    fromFlatIndex = latestFrom,
                    toFlatIndex = latestTo,
                )
                groupRepository.saveGroupOrder(newOrderIds)
            }
        }
    }

    fun moveGroupUp(flatIndex: Int) {
        if (flatIndex > 0) {
            moveGroup(flatIndex, flatIndex - 1)
        }
    }

    fun moveGroupDown(flatIndex: Int) {
        val lastIndex = _uiState.value.orderedGroups.lastIndex
        if (flatIndex in 0 until lastIndex) {
            moveGroup(flatIndex, flatIndex + 1)
        }
    }

    /**
     * Persists a completed drag-reorder sequence ONCE at `onDragEnd`, preserving any
     * temporarily missing saved IDs (partial-fetch invariant), deriving UI state strictly from
     * live `groupRepository.groups` (never a drag-start `FlashGroup` snapshot), and reconciling
     * under [groupOrderMutex] even when `MutableStateFlow` conflates an equal saved order (F215).
     */
    fun commitReorderedGroups(reorderedVisibleIds: List<String>) {
        val liveGroups = groupRepository.groups.value
        val savedOrder = groupRepository.groupOrderIds.value
        val mergedIds = mergeReorderedIds(
            reorderedVisibleIds = reorderedVisibleIds,
            liveGroups = liveGroups,
            savedOrderIds = savedOrder,
        )
        val currentVisibleIds = _uiState.value.orderedGroups.map { it.id }
        val nextVisibleIds = GroupOrderController.orderedGroups(liveGroups, mergedIds).map { it.id }
        if (nextVisibleIds == currentVisibleIds && mergedIds == savedOrder) {
            applyGroupsToUiState(liveGroups, savedOrder)
            return
        }
        applyGroupsToUiState(liveGroups, mergedIds)
        viewModelScope.launch {
            groupOrderMutex.withLock {
                val latestGroups = groupRepository.groups.value
                val latestSavedOrder = groupRepository.groupOrderIds.value
                val latestMergedIds = mergeReorderedIds(
                    reorderedVisibleIds = reorderedVisibleIds,
                    liveGroups = latestGroups,
                    savedOrderIds = latestSavedOrder,
                )
                groupRepository.saveGroupOrder(latestMergedIds)
                applyGroupsToUiState(
                    groups = groupRepository.groups.value,
                    orderIds = groupRepository.groupOrderIds.value,
                )
            }
        }
    }

    fun deleteGroup(groupId: String, confirmationInput: String): Boolean {
        if (!DeleteGroupValidator.isConfirmationValid(confirmationInput) || !beginTermination(groupId)) {
            return false
        }
        haptics?.play(HapticCue.TAP)
        viewModelScope.launch {
            try {
                val result = withContext(NonCancellable) { groupRepository.deleteGroup(groupId) }
                haptics?.confirm(result.isSuccess)
                if (result.isFailure) {
                    _uiState.update {
                        it.copy(errorMessage = result.exceptionOrNull()?.localizedMessage ?: "Couldn't delete group.")
                    }
                }
            } finally {
                endTermination(groupId)
            }
        }
        return true
    }

    fun leaveGroup(groupId: String) {
        if (!beginTermination(groupId)) return
        haptics?.play(HapticCue.TAP)
        viewModelScope.launch {
            try {
                val result = withContext(NonCancellable) { groupRepository.leaveGroup(groupId) }
                haptics?.confirm(result.isSuccess)
                if (result.isFailure) {
                    _uiState.update {
                        it.copy(errorMessage = result.exceptionOrNull()?.localizedMessage ?: "Couldn't leave group.")
                    }
                }
            } finally {
                endTermination(groupId)
            }
        }
    }

    private fun beginTermination(groupId: String): Boolean {
        if (!groupsBeingTerminated.add(groupId)) return false
        _uiState.update { it.copy(terminatingGroupIds = it.terminatingGroupIds + groupId) }
        return true
    }

    private fun endTermination(groupId: String) {
        groupsBeingTerminated.remove(groupId)
        _uiState.update { it.copy(terminatingGroupIds = it.terminatingGroupIds - groupId) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    class Factory(
        private val groupRepository: GroupRepository,
        private val haptics: HapticsEngine? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MyGroupsViewModel(groupRepository = groupRepository, haptics = haptics) as T
    }
}

/**
 * My Groups management screen mirroring Apple's `MyGroupsViewController`, `MyGroupCollectionViewCell`,
 * and `MyGroupsDiffableDataSource`:
 * - 8-slot per-page Camera grid ordering (`Page 1`, `Page 2`, ...) with drag + up/down reordering
 *   immediately persisted to [GroupRepository.saveGroupOrder].
 * - Toggleable **Owned** vs **Member** grouped overview.
 * - Top bar `"New Group"` (`+`) and `"Tap to Pair"` actions.
 * - Tap pencil on Owned group to edit; tap info on Member group (or tap any row) to open [GroupShareSheet];
 *   long-press for context menu (Tap to Pair, Share, Edit / Delete with `"CONFIRM"`, or Leave Group).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyGroupsScreen(
    groupRepository: GroupRepository,
    haptics: HapticsEngine? = null,
    currentUserUid: String? = null,
    onNavigateBack: (() -> Unit)? = null,
    onCreateGroup: () -> Unit = {},
    onEditGroup: (FlashGroup) -> Unit = {},
    onOpenPairing: (FlashGroup?) -> Unit = {},
    peerNotifications: PeerNotifications? = null,
    createdGroupId: String? = null,
    onCreatedGroupOpened: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val viewModel: MyGroupsViewModel = viewModel(
        factory = remember(groupRepository, haptics) {
            MyGroupsViewModel.Factory(groupRepository = groupRepository, haptics = haptics)
        },
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    var sheetGroupId by remember(currentUserUid) { mutableStateOf<String?>(null) }
    LaunchedEffect(sheetGroupId, state.orderedGroups) {
        if (retainedGroupSheetId(sheetGroupId, state.orderedGroups) == null) {
            sheetGroupId = null
        }
    }
    LaunchedEffect(createdGroupId, state.orderedGroups) {
        if (createdGroupId != null && state.orderedGroups.any { it.id == createdGroupId && it.isOwned }) {
            sheetGroupId = createdGroupId
            onCreatedGroupOpened()
        }
    }
    var incoming by remember(peerNotifications) { mutableStateOf(emptyList<PhoneMembership>()) }
    if (peerNotifications != null) {
        val revision by peerNotifications.groupChanges.collectAsStateWithLifecycle()
        LaunchedEffect(peerNotifications, revision) {
            incoming = peerNotifications.memberships().filterNot { it.owned }
                .sortedBy { it.state == PhoneMembership.State.MEMBER }
        }
    }
    var groupPendingDelete by remember { mutableStateOf<FlashGroup?>(null) }

    LaunchedEffect(state.errorMessage) {
        val message = state.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearError()
    }

    val openShareSheet: (FlashGroup) -> Unit = { group ->
        haptics?.play(HapticCue.TAP)
        sheetGroupId = group.id
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = FlashpaperColors.BackgroundDark,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Column {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            text = "My Groups",
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                        )
                    },
                    navigationIcon = {
                        if (onNavigateBack != null) {
                            IconButton(
                                onClick = {
                                    haptics?.play(HapticCue.CANCEL)
                                    onNavigateBack()
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back",
                                    tint = Color.White,
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                onOpenPairing(null)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Sensors,
                                contentDescription = "Tap to Pair",
                                tint = FlashpaperColors.SelectionBlue,
                            )
                        }
                        IconButton(
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                onCreateGroup()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = "New Group",
                                tint = FlashpaperColors.SelectionBlue,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = FlashpaperColors.BackgroundDark,
                    ),
                )
                if (peerNotifications != null && incoming.isNotEmpty()) {
                    PhoneGroupRows(peerNotifications, incoming)
                }
            }
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = { viewModel.refreshGroups() },
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when {
                state.orderedGroups.isEmpty() && incoming.isNotEmpty() -> Unit
                state.isLoading && state.orderedGroups.isEmpty() -> {
                    MyGroupsLoadingRows()
                }

                state.orderedGroups.isEmpty() -> {
                    MyGroupsEmptyState(
                        onTapToPair = {
                            haptics?.play(HapticCue.TAP)
                            onOpenPairing(null)
                        },
                    )
                }

                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        SingleChoiceSegmentedButtonRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            SegmentedButton(
                                selected = state.viewMode == MyGroupsViewMode.CAMERA_PAGES,
                                onClick = { viewModel.setViewMode(MyGroupsViewMode.CAMERA_PAGES) },
                                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                colors = SegmentedButtonDefaults.colors(
                                    activeContainerColor = FlashpaperColors.SelectionBlue,
                                    activeContentColor = Color.White,
                                    inactiveContainerColor = FlashpaperColors.SurfaceDark,
                                    inactiveContentColor = Color.White.copy(alpha = 0.78f),
                                ),
                            ) {
                                Text("Camera Pages")
                            }
                            SegmentedButton(
                                selected = state.viewMode == MyGroupsViewMode.OWNED_AND_MEMBER,
                                onClick = { viewModel.setViewMode(MyGroupsViewMode.OWNED_AND_MEMBER) },
                                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                colors = SegmentedButtonDefaults.colors(
                                    activeContainerColor = FlashpaperColors.SelectionBlue,
                                    activeContentColor = Color.White,
                                    inactiveContainerColor = FlashpaperColors.SurfaceDark,
                                    inactiveContentColor = Color.White.copy(alpha = 0.78f),
                                ),
                            ) {
                                Text("Owned & Member")
                            }
                        }

                        val density = LocalDensity.current
                        val rowStepPx = remember(density) { with(density) { 68.dp.toPx() } }
                        var draggedGroupId by remember { mutableStateOf<String?>(null) }
                        var transientOrderIds by remember { mutableStateOf<List<String>?>(null) }
                        val dragOffsetY = remember { mutableFloatStateOf(0f) }

                        val displayOrderedGroups = remember(state.orderedGroups, transientOrderIds) {
                            val orderIds = transientOrderIds ?: return@remember state.orderedGroups
                            GroupOrderController.orderedGroups(state.orderedGroups, orderIds)
                        }
                        val displayPages = remember(displayOrderedGroups) {
                            displayOrderedGroups.chunked(GroupPages.CAPACITY)
                        }

                        LaunchedEffect(state.viewMode) {
                            if (state.viewMode != MyGroupsViewMode.CAMERA_PAGES) {
                                draggedGroupId = null
                                transientOrderIds = null
                                dragOffsetY.floatValue = 0f
                            }
                        }
                        LaunchedEffect(state.orderedGroups) {
                            val activeDragId = draggedGroupId ?: return@LaunchedEffect
                            val liveIds = state.orderedGroups.map { it.id }
                            if (activeDragId !in liveIds) {
                                draggedGroupId = null
                                transientOrderIds = null
                                dragOffsetY.floatValue = 0f
                            } else {
                                val currentIds = transientOrderIds
                                if (currentIds != null && currentIds.toSet() != liveIds.toSet()) {
                                    transientOrderIds = GroupOrderController.orderedGroups(
                                        state.orderedGroups,
                                        currentIds,
                                    ).map { it.id }
                                }
                            }
                        }

                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            if (state.viewMode == MyGroupsViewMode.CAMERA_PAGES) {
                                val totalCount = displayOrderedGroups.size
                                val canReorder = totalCount > 1

                                displayPages.forEachIndexed { pageIndex, pageGroups ->
                                    item(
                                        key = "page_header_$pageIndex",
                                        contentType = "header",
                                    ) {
                                        GroupSectionHeader(
                                            title = "Page ${pageIndex + 1}",
                                            topSpacing = if (pageIndex > 0) 16.dp else 0.dp,
                                        )
                                    }

                                    val baseFlatIndex = pageIndex * GroupPages.CAPACITY
                                    itemsIndexed(
                                        items = pageGroups,
                                        key = { _, group -> group.id },
                                        contentType = { _, _ -> "group_row" },
                                    ) { slotIndex, group ->
                                        val flatIndex = baseFlatIndex + slotIndex
                                        val isDragging = draggedGroupId == group.id
                                        MyGroupRow(
                                            group = group,
                                            flatIndex = flatIndex,
                                            totalGroupCount = totalCount,
                                            isFirstInSection = slotIndex == 0,
                                            isLastInSection = slotIndex == pageGroups.lastIndex,
                                            canReorder = canReorder,
                                            isDragging = isDragging,
                                            dragOffsetY = dragOffsetY,
                                            currentUserUid = currentUserUid,
                                            onRowClick = { openShareSheet(group) },
                                            onDetailsClick = {
                                                if (group.isOwned) {
                                                    haptics?.play(HapticCue.TAP)
                                                    onEditGroup(group)
                                                } else {
                                                    openShareSheet(group)
                                                }
                                            },
                                            onPairGroup = {
                                                haptics?.play(HapticCue.TAP)
                                                onOpenPairing(group)
                                            },
                                            onEditGroup = {
                                                haptics?.play(HapticCue.TAP)
                                                onEditGroup(group)
                                            },
                                            onRequestDelete = {
                                                haptics?.play(HapticCue.TAP)
                                                groupPendingDelete = group
                                            },
                                            onLeaveGroup = {
                                                viewModel.leaveGroup(group.id)
                                            },
                                            onMoveUp = { viewModel.moveGroupUp(flatIndex) },
                                            onMoveDown = { viewModel.moveGroupDown(flatIndex) },
                                            onDragStart = {
                                                draggedGroupId = group.id
                                                transientOrderIds = state.orderedGroups.map { it.id }
                                                dragOffsetY.floatValue = 0f
                                            },
                                            onDragDelta = { dragAmount ->
                                                val currentIds = transientOrderIds ?: return@MyGroupRow
                                                val liveOrderedIds = GroupOrderController.orderedGroups(
                                                    state.orderedGroups,
                                                    currentIds,
                                                ).map { it.id }
                                                val currentIdx = liveOrderedIds.indexOf(group.id)
                                                if (currentIdx < 0) return@MyGroupRow
                                                var nextOffset = dragOffsetY.floatValue + dragAmount
                                                var workingIds = liveOrderedIds
                                                var idx = currentIdx
                                                while (nextOffset >= rowStepPx && idx < workingIds.lastIndex) {
                                                    workingIds = workingIds.toMutableList().apply {
                                                        add(idx + 1, removeAt(idx))
                                                    }
                                                    idx += 1
                                                    nextOffset -= rowStepPx
                                                    haptics?.play(HapticCue.SELECTION)
                                                }
                                                while (nextOffset <= -rowStepPx && idx > 0) {
                                                    workingIds = workingIds.toMutableList().apply {
                                                        add(idx - 1, removeAt(idx))
                                                    }
                                                    idx -= 1
                                                    nextOffset += rowStepPx
                                                    haptics?.play(HapticCue.SELECTION)
                                                }
                                                dragOffsetY.floatValue = nextOffset
                                                if (workingIds != currentIds) {
                                                    transientOrderIds = workingIds
                                                }
                                            },
                                            onDragEnd = {
                                                val finalOrderIds = transientOrderIds
                                                draggedGroupId = null
                                                dragOffsetY.floatValue = 0f
                                                transientOrderIds = null
                                                if (finalOrderIds != null) {
                                                    viewModel.commitReorderedGroups(finalOrderIds)
                                                }
                                            },
                                            onDragCancel = {
                                                draggedGroupId = null
                                                dragOffsetY.floatValue = 0f
                                                transientOrderIds = null
                                            },
                                            modifier = if (isDragging) Modifier else Modifier.animateItem(),
                                        )
                                    }
                                }
                            } else {
                                if (state.ownedGroups.isNotEmpty()) {
                                    item(
                                        key = "owned_header",
                                        contentType = "header",
                                    ) {
                                        GroupSectionHeader(title = "Owned", topSpacing = 0.dp)
                                    }
                                    itemsIndexed(
                                        items = state.ownedGroups,
                                        key = { _, group -> "owned_${group.id}" },
                                        contentType = { _, _ -> "group_row" },
                                    ) { slotIndex, group ->
                                        MyGroupRow(
                                            group = group,
                                            flatIndex = slotIndex,
                                            totalGroupCount = state.ownedGroups.size,
                                            isFirstInSection = slotIndex == 0,
                                            isLastInSection = slotIndex == state.ownedGroups.lastIndex,
                                            canReorder = false,
                                            isDragging = false,
                                            dragOffsetY = dragOffsetY,
                                            currentUserUid = currentUserUid,
                                            onRowClick = { openShareSheet(group) },
                                            onDetailsClick = {
                                                haptics?.play(HapticCue.TAP)
                                                onEditGroup(group)
                                            },
                                            onPairGroup = {
                                                haptics?.play(HapticCue.TAP)
                                                onOpenPairing(group)
                                            },
                                            onEditGroup = {
                                                haptics?.play(HapticCue.TAP)
                                                onEditGroup(group)
                                            },
                                            onRequestDelete = {
                                                haptics?.play(HapticCue.TAP)
                                                groupPendingDelete = group
                                            },
                                            onLeaveGroup = {},
                                            onMoveUp = {},
                                            onMoveDown = {},
                                            onDragStart = {},
                                            onDragDelta = {},
                                            onDragEnd = {},
                                            onDragCancel = {},
                                            modifier = Modifier.animateItem(),
                                        )
                                    }
                                }
                                if (state.memberGroups.isNotEmpty()) {
                                    item(
                                        key = "member_header",
                                        contentType = "header",
                                    ) {
                                        GroupSectionHeader(
                                            title = "Member",
                                            topSpacing = if (state.ownedGroups.isNotEmpty()) 16.dp else 0.dp,
                                        )
                                    }
                                    itemsIndexed(
                                        items = state.memberGroups,
                                        key = { _, group -> "member_${group.id}" },
                                        contentType = { _, _ -> "group_row" },
                                    ) { slotIndex, group ->
                                        MyGroupRow(
                                            group = group,
                                            flatIndex = slotIndex,
                                            totalGroupCount = state.memberGroups.size,
                                            isFirstInSection = slotIndex == 0,
                                            isLastInSection = slotIndex == state.memberGroups.lastIndex,
                                            canReorder = false,
                                            isDragging = false,
                                            dragOffsetY = dragOffsetY,
                                            currentUserUid = currentUserUid,
                                            onRowClick = { openShareSheet(group) },
                                            onDetailsClick = { openShareSheet(group) },
                                            onPairGroup = {
                                                haptics?.play(HapticCue.TAP)
                                                onOpenPairing(group)
                                            },
                                            onEditGroup = {},
                                            onRequestDelete = {},
                                            onLeaveGroup = {
                                                viewModel.leaveGroup(group.id)
                                            },
                                            onMoveUp = {},
                                            onMoveDown = {},
                                            onDragStart = {},
                                            onDragDelta = {},
                                            onDragEnd = {},
                                            onDragCancel = {},
                                            modifier = Modifier.animateItem(),
                                        )
                                    }
                                }
                            }
                            item(key = "bottom_spacer", contentType = "spacer") {
                                Spacer(Modifier.height(24.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    state.orderedGroups.firstOrNull { it.id == sheetGroupId }?.let { latestGroup ->
        GroupShareSheet(
            group = latestGroup,
            peerNotifications = peerNotifications,
            groupRepository = groupRepository,
            haptics = haptics,
            currentUserUid = currentUserUid,
            onDismiss = { sheetGroupId = null },
            onTapToPair = { target ->
                sheetGroupId = null
                onOpenPairing(target)
            },
            onEditGroup = if (latestGroup.isOwned) {
                { target ->
                    sheetGroupId = null
                    onEditGroup(target)
                }
            } else {
                null
            },
            onDeletedGroup = { sheetGroupId = null },
            onLeftGroup = { sheetGroupId = null },
        )
    }

    groupPendingDelete?.let { target ->
        DeleteGroupDialog(
            groupName = target.name.ifBlank { "Group Name" },
            haptics = haptics,
            onDismiss = { groupPendingDelete = null },
            onConfirmDelete = { confirmation ->
                val accepted = viewModel.deleteGroup(target.id, confirmation)
                if (accepted) {
                    groupPendingDelete = null
                }
            },
        )
    }
}

@Composable
private fun MyGroupsLoadingRows() {
    val ink = Color.White.copy(alpha = 0.12f)
    GroupLoadingPlaceholder(Modifier.fillMaxWidth().padding(16.dp)) { rowModifier ->
        Column(Modifier.fillMaxWidth().background(FlashpaperColors.SurfaceDark, RoundedCornerShape(16.dp))) {
            repeat(GroupPages.CAPACITY) { index ->
                Row(
                    modifier = rowModifier(index).fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.size(48.dp).background(ink, RoundedCornerShape(12.dp)))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.fillMaxWidth(if (index % 2 == 0) 0.5f else 0.64f).height(12.dp)
                            .background(ink, RoundedCornerShape(6.dp)))
                        Box(Modifier.width(64.dp).height(8.dp).background(ink, RoundedCornerShape(4.dp)))
                    }
                }
            }
        }
    }
}

@Composable
private fun MyGroupsEmptyState(
    onTapToPair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Tap + to create a group, or tap two phones together to join one.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = onTapToPair,
            shape = RoundedCornerShape(23.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = FlashpaperColors.SelectionBlue,
                contentColor = Color.White,
            ),
            contentPadding = PaddingValues(horizontal = 20.dp),
            modifier = Modifier.height(46.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Sensors,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Tap to Pair Nearby",
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

private val SectionSingleShape = RoundedCornerShape(16.dp)
private val SectionTopShape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
private val SectionBottomShape = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)

@Composable
private fun GroupSectionHeader(
    title: String,
    topSpacing: androidx.compose.ui.unit.Dp,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = topSpacing + 4.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MyGroupRow(
    group: FlashGroup,
    flatIndex: Int,
    totalGroupCount: Int,
    isFirstInSection: Boolean,
    isLastInSection: Boolean,
    canReorder: Boolean,
    isDragging: Boolean,
    dragOffsetY: FloatState,
    currentUserUid: String?,
    onRowClick: () -> Unit,
    onDetailsClick: () -> Unit,
    onPairGroup: () -> Unit,
    onEditGroup: () -> Unit,
    onRequestDelete: () -> Unit,
    onLeaveGroup: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayTitle = group.name.ifBlank { "Group Name" }
    val roleLabel = if (group.isOwned) "Owner" else "Member"
    var contextMenuExpanded by remember { mutableStateOf(false) }

    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnDragDelta by rememberUpdatedState(onDragDelta)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    val latestOnDragCancel by rememberUpdatedState(onDragCancel)

    val rowShape = when {
        isDragging -> SectionSingleShape
        isFirstInSection && isLastInSection -> SectionSingleShape
        isFirstInSection -> SectionTopShape
        isLastInSection -> SectionBottomShape
        else -> RectangleShape
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (isDragging) 1f else 0f)
            .graphicsLayer {
                translationY = if (isDragging) dragOffsetY.floatValue else 0f
                scaleX = if (isDragging) 1.02f else 1f
                scaleY = if (isDragging) 1.02f else 1f
                shadowElevation = if (isDragging) 12f else 0f
            }
            .clip(rowShape)
            .background(if (isDragging) FlashpaperColors.SurfaceElevatedDark else FlashpaperColors.SurfaceDark),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onRowClick,
                    onLongClick = { contextMenuExpanded = true },
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GroupAvatarTile(
                    group = group,
                    currentUserUid = currentUserUid,
                    isThumbnail = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.size(48.dp),
                )

                Spacer(Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = roleLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                IconButton(
                    onClick = onDetailsClick,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = if (group.isOwned) Icons.Filled.Edit else Icons.Filled.Info,
                        contentDescription = if (group.isOwned) "Edit $displayTitle" else "$displayTitle group details",
                        tint = FlashpaperColors.SelectionBlue,
                    )
                }

                if (canReorder) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        IconButton(
                            onClick = onMoveUp,
                            enabled = flatIndex > 0,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.KeyboardArrowUp,
                                contentDescription = "Move $displayTitle up",
                                tint = if (flatIndex > 0) {
                                    Color.White.copy(alpha = 0.72f)
                                } else {
                                    Color.White.copy(alpha = 0.22f)
                                },
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        IconButton(
                            onClick = onMoveDown,
                            enabled = flatIndex < totalGroupCount - 1,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.KeyboardArrowDown,
                                contentDescription = "Move $displayTitle down",
                                tint = if (flatIndex < totalGroupCount - 1) {
                                    Color.White.copy(alpha = 0.72f)
                                } else {
                                    Color.White.copy(alpha = 0.22f)
                                },
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .semantics { contentDescription = "Reorder $displayTitle" }
                            .pointerInput(group.id) {
                                detectVerticalDragGestures(
                                    onDragStart = { latestOnDragStart() },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        latestOnDragDelta(dragAmount)
                                    },
                                    onDragEnd = { latestOnDragEnd() },
                                    onDragCancel = { latestOnDragCancel() },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DragHandle,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.45f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            DropdownMenu(
                expanded = contextMenuExpanded,
                onDismissRequest = { contextMenuExpanded = false },
                modifier = Modifier.visualizePopupTouches(),
                containerColor = FlashpaperColors.SurfaceElevatedDark,
            ) {
                if (group.isOwned) DropdownMenuItem(
                    text = { Text("Tap to Pair", color = Color.White) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Sensors,
                            contentDescription = null,
                            tint = Color.White,
                        )
                    },
                    onClick = {
                        contextMenuExpanded = false
                        onPairGroup()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Share", color = Color.White) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = null,
                            tint = Color.White,
                        )
                    },
                    onClick = {
                        contextMenuExpanded = false
                        onRowClick()
                    },
                )
                if (group.isOwned) {
                    DropdownMenuItem(
                        text = { Text("Edit Group", color = Color.White) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Edit,
                                contentDescription = null,
                                tint = Color.White,
                            )
                        },
                        onClick = {
                            contextMenuExpanded = false
                            onEditGroup()
                        },
                    )
                    HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
                    DropdownMenuItem(
                        text = { Text("Delete", color = FlashpaperColors.RecordCrimson) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = null,
                                tint = FlashpaperColors.RecordCrimson,
                            )
                        },
                        onClick = {
                            contextMenuExpanded = false
                            onRequestDelete()
                        },
                    )
                } else {
                    HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
                    DropdownMenuItem(
                        text = { Text("Leave Group", color = FlashpaperColors.RecordCrimson) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                                contentDescription = null,
                                tint = FlashpaperColors.RecordCrimson,
                            )
                        },
                        onClick = {
                            contextMenuExpanded = false
                            onLeaveGroup()
                        },
                    )
                }
            }
        }

        if (!isLastInSection && !isDragging) {
            HorizontalDivider(
                color = Color.White.copy(alpha = 0.08f),
                modifier = Modifier.padding(start = 74.dp),
            )
        }
    }
}
