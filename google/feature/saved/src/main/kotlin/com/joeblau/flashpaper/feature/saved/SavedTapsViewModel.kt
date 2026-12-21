package com.joeblau.flashpaper.feature.saved

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SavedTapRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private val cachedIntegerFormat: ThreadLocal<Pair<Locale, NumberFormat>> = ThreadLocal()

private fun formatSavedCount(value: Int): String {
    val locale = Locale.getDefault()
    val cached = cachedIntegerFormat.get()
    val formatter = if (cached != null && cached.first == locale) {
        cached.second
    } else {
        NumberFormat.getIntegerInstance(locale).also {
            cachedIntegerFormat.set(locale to it)
        }
    }
    return formatter.format(value)
}

enum class SavedTapsTab {
    VIDEOS,
    PHOTOS,
}

data class DeleteConfirmationRequest(
    val files: List<File>,
) {
    val count: Int get() = files.size

    val title: String
        get() = if (count == 1) {
            "Delete Saved Tap?"
        } else {
            "Delete ${formatSavedCount(count)} Saved Taps?"
        }

    val message: String
        get() = "Only saved copies in Flashpaper on this device will be deleted. Anything in Photos stays there."
}

data class SavedTapsPagerSession(
    val items: List<File>,
    val initialIndex: Int,
)

/**
 * Complete UI state for the Saved Taps gallery & Edit Mode, mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Saved/SavedTapsViewController.swift`
 * (including commit `604c38a8`) 1:1.
 */
data class SavedTapsUiState(
    val isLoading: Boolean = false,
    val videos: List<File> = emptyList(),
    val photos: List<File> = emptyList(),
    val selectedTab: SavedTapsTab = SavedTapsTab.VIDEOS,
    val isEditing: Boolean = false,
    val isDeleting: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    val selectedCount: Int = 0,
    val loadErrorMessage: String? = null,
    val pendingDelete: DeleteConfirmationRequest? = null,
    val deleteErrorMessage: String? = null,
    val activePager: SavedTapsPagerSession? = null,
) {
    val visibleItems: List<File>
        get() = if (selectedTab == SavedTapsTab.PHOTOS) photos else videos

    val isEmpty: Boolean
        get() = visibleItems.isEmpty() && loadErrorMessage == null

    /**
     * Segmented `Videos | Photos` toggle is shown ONLY outside edit mode when both
     * videos and photos are non-empty — keeping selection strictly scoped to one tab.
     */
    val showSegmentedToggle: Boolean
        get() = !isEditing && videos.isNotEmpty() && photos.isNotEmpty()

    val showEditButton: Boolean
        get() = visibleItems.isNotEmpty()

    val isEditButtonEnabled: Boolean
        get() = showEditButton && !isDeleting

    val isSegmentedToggleEnabled: Boolean
        get() = showSegmentedToggle && !isDeleting

    val isGridInteractionEnabled: Boolean
        get() = !isDeleting

    val showBottomToolbar: Boolean
        get() = isEditing

    val selectedFiles: List<File>
        get() = if (!isEditing || selectedPaths.isEmpty()) {
            emptyList()
        } else {
            visibleItems.filter { it.absolutePath in selectedPaths }
        }

    val allVisibleSelected: Boolean
        get() = visibleItems.isNotEmpty() && selectedCount == visibleItems.size

    val headerTitle: String
        get() = when {
            !isEditing -> "Saved Taps"
            selectedCount == 0 -> if (selectedTab == SavedTapsTab.PHOTOS) "Select Photos" else "Select Videos"
            else -> "${formatSavedCount(selectedCount)} Selected"
        }

    val selectAllButtonLabel: String
        get() = if (allVisibleSelected) "Deselect All" else "Select All"

    val editButtonLabel: String
        get() = if (isEditing) "Done" else "Edit"

    val isDeleteButtonEnabled: Boolean
        get() = isEditing && selectedCount > 0 && !isDeleting

    val isContextMenuEnabled: Boolean
        get() = !isEditing && !isDeleting

    fun isSelected(file: File): Boolean =
        isEditing && file.absolutePath in selectedPaths
}

/**
 * State machine for Saved Taps gallery, Videos/Photos segmentation, Edit Mode multi-selection,
 * long-press deletion, and confirmed batch deletion (Issues #58 & #77).
 */
class SavedTapsViewModel(
    private val store: SavedTapRepository,
    private val haptics: HapticsEngine,
    private val customScope: CoroutineScope? = null,
    private val deletionScope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope
        get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(SavedTapsUiState())
    val uiState: StateFlow<SavedTapsUiState> = _uiState.asStateFlow()
    private val reloadGeneration = AtomicLong(0L)

    fun reload(): Job = scope.launch {
        reloadTaps()
    }

    suspend fun reloadTaps() {
        val generation = reloadGeneration.incrementAndGet()
        val result = store.listItems()
        result.fold(
            onSuccess = { all ->
                val videos = all.filter { SavedTapMedia.isVideo(it) }
                val photos = all.filterNot { SavedTapMedia.isVideo(it) }
                _uiState.update { current ->
                    if (generation != reloadGeneration.get()) return@update current
                    val nextTab = if (videos.isEmpty() || photos.isEmpty()) {
                        if (videos.isEmpty() && photos.isNotEmpty()) {
                            SavedTapsTab.PHOTOS
                        } else {
                            SavedTapsTab.VIDEOS
                        }
                    } else {
                        current.selectedTab
                    }
                    val nextVisible = if (nextTab == SavedTapsTab.PHOTOS) photos else videos
                    val nextVisiblePaths = nextVisible.mapTo(HashSet()) { it.absolutePath }
                    val stillEditing = current.isEditing && nextVisible.isNotEmpty()
                    val retainedSelection = if (stillEditing) {
                        current.selectedPaths.filterTo(LinkedHashSet()) { it in nextVisiblePaths }
                    } else {
                        emptySet()
                    }

                    current.copy(
                        isLoading = false,
                        videos = videos,
                        photos = photos,
                        selectedTab = nextTab,
                        isEditing = stillEditing,
                        selectedPaths = retainedSelection,
                        selectedCount = retainedSelection.size,
                        loadErrorMessage = null,
                    )
                }
            },
            onFailure = { error ->
                if (error is CancellationException) throw error
                _uiState.update { current ->
                    if (generation != reloadGeneration.get()) return@update current
                    current.copy(
                        isLoading = false,
                        videos = emptyList(),
                        photos = emptyList(),
                        selectedTab = SavedTapsTab.VIDEOS,
                        isEditing = false,
                        selectedPaths = emptySet(),
                        selectedCount = 0,
                        loadErrorMessage = error.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: error.message?.takeIf { it.isNotBlank() }
                            ?: "Unable to load saved taps.",
                    )
                }
            },
        )
    }

    fun selectTab(tab: SavedTapsTab) {
        val current = _uiState.value
        if (current.isEditing || current.isDeleting || current.selectedTab == tab) return
        _uiState.update { state ->
            state.copy(
                selectedTab = tab,
                selectedPaths = emptySet(),
                selectedCount = 0,
            )
        }
        haptics.play(HapticCue.SELECTION)
    }

    fun enterEditMode() {
        val current = _uiState.value
        if (current.isDeleting || current.isEditing || current.visibleItems.isEmpty()) return
        _uiState.update { state ->
            state.copy(
                isEditing = true,
                selectedPaths = emptySet(),
                selectedCount = 0,
                activePager = null,
            )
        }
    }

    fun exitEditMode() {
        val current = _uiState.value
        if (!current.isEditing && current.selectedPaths.isEmpty()) return
        _uiState.update { state ->
            state.copy(
                isEditing = false,
                selectedPaths = emptySet(),
                selectedCount = 0,
            )
        }
    }

    fun toggleEditMode() {
        if (_uiState.value.isEditing) {
            exitEditMode()
        } else {
            enterEditMode()
        }
    }

    fun onCardClick(file: File) {
        val current = _uiState.value
        if (current.isDeleting) return
        val visible = current.visibleItems
        val index = visible.indexOfFirst { it.absolutePath == file.absolutePath }
        if (index < 0) return

        if (current.isEditing) {
            toggleSelection(file)
            return
        }

        haptics.play(HapticCue.TAP)
        _uiState.update { state ->
            state.copy(
                activePager = SavedTapsPagerSession(
                    items = visible.toList(),
                    initialIndex = index,
                ),
            )
        }
    }

    fun toggleSelection(file: File) {
        val current = _uiState.value
        if (!current.isEditing || current.isDeleting) return
        // Never allow selecting items outside the open tab.
        val isVisible = current.visibleItems.any { it.absolutePath == file.absolutePath }
        if (!isVisible) return

        val path = file.absolutePath
        _uiState.update { state ->
            val next = LinkedHashSet(state.selectedPaths)
            if (!next.add(path)) {
                next.remove(path)
            }
            state.copy(selectedPaths = next, selectedCount = next.size)
        }
        haptics.play(HapticCue.SELECTION)
    }

    fun toggleSelectAll() {
        val current = _uiState.value
        if (!current.isEditing || current.isDeleting) return
        val visible = current.visibleItems
        if (visible.isEmpty()) return

        _uiState.update { state ->
            val next = if (state.allVisibleSelected) {
                emptySet()
            } else {
                visible.mapTo(LinkedHashSet()) { it.absolutePath }
            }
            state.copy(selectedPaths = next, selectedCount = next.size)
        }
        haptics.play(HapticCue.SELECTION)
    }

    fun canShowContextMenu(file: File): Boolean {
        val current = _uiState.value
        return current.isContextMenuEnabled &&
            current.visibleItems.any { it.absolutePath == file.absolutePath }
    }

    fun requestContextDelete(file: File) {
        if (!canShowContextMenu(file)) return
        requestDelete(listOf(file))
    }

    fun requestDeleteSelected() {
        val current = _uiState.value
        if (!current.isEditing || current.isDeleting) return
        requestDelete(current.selectedFiles)
    }

    fun requestDelete(files: List<File>) {
        val current = _uiState.value
        if (files.isEmpty() || current.isDeleting || current.pendingDelete != null) return
        haptics.play(HapticCue.WARNING)
        _uiState.update { state ->
            state.copy(pendingDelete = DeleteConfirmationRequest(files = files.toList()))
        }
    }

    fun cancelPendingDelete() {
        if (_uiState.value.pendingDelete == null) return
        haptics.play(HapticCue.CANCEL)
        _uiState.update { state -> state.copy(pendingDelete = null) }
    }

    fun confirmDelete(): Job {
        val pending = _uiState.value.pendingDelete ?: return scope.launch {}
        _uiState.update { state -> state.copy(pendingDelete = null) }
        return scope.launch {
            deleteTaps(pending.files)
        }
    }

    /**
     * Deletes [files] from [store] following Apple's exact `deleteTaps(_:)` contract:
     * exits edit mode immediately, locks all controls during disk I/O, plays `.success` or
     * `.error` (plus error dialog), reloads and re-partitions tabs in `finally`, and unlocks.
     */
    suspend fun deleteTaps(files: List<File>) {
        if (files.isEmpty() || _uiState.value.isDeleting) return
        reloadGeneration.incrementAndGet()
        _uiState.update { state ->
            state.copy(
                isEditing = false,
                selectedPaths = emptySet(),
                selectedCount = 0,
                pendingDelete = null,
                isDeleting = true,
                deleteErrorMessage = null,
            )
        }
        try {
            val result = if (deletionScope != null) {
                deletionScope.async(start = CoroutineStart.UNDISPATCHED) {
                    store.removeAll(files)
                }.await()
            } else {
                store.removeAll(files)
            }
            if (result.isSuccess) {
                haptics.play(HapticCue.SUCCESS)
            } else {
                haptics.play(HapticCue.ERROR)
                val error = result.exceptionOrNull()
                _uiState.update { state ->
                    state.copy(
                        deleteErrorMessage = error?.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: error?.message?.takeIf { it.isNotBlank() }
                            ?: "One or more saved taps couldn’t be deleted.",
                    )
                }
            }
        } finally {
            try {
                reloadTaps()
            } finally {
                _uiState.update { state -> state.copy(isDeleting = false) }
            }
        }
    }

    fun dismissDeleteError() {
        if (_uiState.value.deleteErrorMessage == null) return
        _uiState.update { state -> state.copy(deleteErrorMessage = null) }
    }

    fun dismissPager(shouldReload: Boolean = true) {
        _uiState.update { state -> state.copy(activePager = null) }
        if (shouldReload) {
            reload()
        }
    }

    fun onScreenDisappear() {
        if (_uiState.value.isEditing) {
            exitEditMode()
        }
    }

    companion object {
        const val DELETE_ERROR_TITLE: String = "Couldn’t Delete All Selected Taps"
        const val LOAD_ERROR_TITLE: String = "Couldn’t Load Saved Taps"
        const val EMPTY_TITLE: String = "No Saved Taps"
        const val EMPTY_BODY: String = "Tap the heart while viewing a tap to keep it on this device."

        fun factory(
            store: SavedTapRepository,
            haptics: HapticsEngine,
            deletionScope: CoroutineScope? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(SavedTapsViewModel::class.java)) {
                    return SavedTapsViewModel(
                        store = store,
                        haptics = haptics,
                        deletionScope = deletionScope,
                    ) as T
                }
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
    }
}
