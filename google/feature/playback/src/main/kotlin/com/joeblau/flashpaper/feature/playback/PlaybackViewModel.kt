package com.joeblau.flashpaper.feature.playback

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.senderDisplayName
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTap
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.model.WeatherRepository
import com.joeblau.flashpaper.core.music.PlaybackSong
import com.joeblau.flashpaper.core.sensors.LocationFix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Dual playback mode matching Apple's `PlaybackViewController.Source`:
 * - [INBOX]: Ephemeral card-stack deck where swiping or pressing Back consumes the viewed tap.
 * - [GALLERY]: Bidirectional Saved Taps pager where viewing never consumes or deletes taps.
 */
enum class PlaybackSource {
    INBOX,
    GALLERY,
}

/**
 * Export button progress state on the active playback card.
 */
enum class ExportStatus {
    IDLE,
    EXPORTING,
    SAVED,
}

/**
 * Modal alert presented over Playback (MediaStore export errors, Saved Tap removal confirmation).
 */
@Immutable
data class PlaybackAlert(
    val title: String,
    val message: String,
    val isRemoveConfirmation: Boolean = false,
)

/**
 * Hydrated media item rendered by [PlaybackScreen] in either Inbox or Gallery mode.
 */
@Immutable
data class PlaybackCardItem(
    val id: String,
    val filePath: String,
    val mediaType: CaptureMediaType,
    val metadata: PlaybackMetadata,
    val senderAvatarUrl: String? = null,
) {
    /** Exact Apple `"Author · Group"` header composition, omitting empty and `"-"` values. */
    val headerTitle: String
        get() = listOfNotNull(metadata.senderName, metadata.groupName)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "-" }
            .joinToString(" · ")

    /**
     * Canonical playback song metadata, strictly limited to VIDEO captures
     * (exact Apple invariant: photos omit music).
     */
    val playbackSong: PlaybackSong?
        get() = if (mediaType == CaptureMediaType.VIDEO) {
            PlaybackSong.fromMetadata(metadata)
        } else {
            null
        }

    /** True ONLY when exact WGS-84 coordinates are valid (never derived from `weatherArea`). */
    val hasSharedLocation: Boolean
        get() = PlaybackFooterFormatter.isValidCoordinate(metadata.latitude, metadata.longitude)
}

/**
 * Exact 1:1 port of Apple's `PlaybackNavigationController` viewing session queue:
 * - Inbox snapshots arrive newest-first.
 * - Each new batch is inserted at index `0` and popped from the tail so every batch plays
 *   oldest-to-newest and late arrivals play AFTER everything already queued.
 * - Preloads ONLY the active tap and its immediate `previewTap` without interrupting active
 *   playback or an in-progress card drag when new taps arrive.
 * - Locks both `enqueue` and `advance` once `beginReturnToCamera()` starts.
 */
class PlaybackSessionQueue {
    private val seenIds = LinkedHashSet<String>()
    private val pending = mutableListOf<InboxTap>()

    var activeTap: InboxTap? = null
        private set

    var previewTap: InboxTap? = null
        private set

    var isReturningToCamera: Boolean = false
        private set

    val pendingCount: Int
        get() = pending.size

    fun enqueue(
        inbox: List<InboxTap>,
        fileExists: (String) -> Boolean = { true },
    ): Boolean {
        if (isReturningToCamera) return false
        val arrivals = inbox.filter { tap ->
            !seenIds.contains(tap.id) &&
                fileExists(tap.filePath) &&
                seenIds.add(tap.id)
        }
        if (arrivals.isEmpty()) return false
        pending.addAll(0, arrivals)

        return when {
            activeTap == null -> {
                activeTap = takeNext(fileExists)
                previewTap = takeNext(fileExists)
                activeTap != null
            }
            previewTap == null -> {
                previewTap = takeNext(fileExists)
                previewTap != null
            }
            else -> false
        }
    }

    fun advance(fileExists: (String) -> Boolean = { true }): InboxTap? {
        val next = promotePreviewToActive(fileExists) ?: return null
        previewTap = takeNext(fileExists)
        return next
    }

    internal fun promotePreviewToActive(
        fileExists: (String) -> Boolean = { true },
    ): InboxTap? {
        if (isReturningToCamera) return null
        val next = previewTap?.takeIf { fileExists(it.filePath) } ?: takeNext(fileExists)
        activeTap = next
        previewTap = null
        return next
    }

    internal fun takeNextPendingCandidate(): InboxTap? {
        if (isReturningToCamera || pending.isEmpty()) return null
        return pending.removeAt(pending.lastIndex)
    }

    internal fun setPreviewTapIfEmpty(tap: InboxTap?): Boolean {
        if (isReturningToCamera || previewTap != null || tap == null) return false
        previewTap = tap
        return true
    }

    internal fun pendingFilePaths(): List<String> = pending.map { it.filePath }

    fun beginReturnToCamera(): Boolean {
        if (isReturningToCamera) return false
        isReturningToCamera = true
        return true
    }

    private fun takeNext(fileExists: (String) -> Boolean): InboxTap? {
        while (pending.isNotEmpty()) {
            val candidate = pending.removeAt(pending.lastIndex)
            if (fileExists(candidate.filePath)) {
                return candidate
            }
        }
        return null
    }
}

/**
 * Immutable UI state consumed by [PlaybackScreen].
 */
@Immutable
data class PlaybackUiState(
    val source: PlaybackSource = PlaybackSource.INBOX,
    val activeCard: PlaybackCardItem? = null,
    val previewCard: PlaybackCardItem? = null,
    val galleryCards: List<PlaybackCardItem> = emptyList(),
    val galleryIndex: Int = 0,
    val activeWeather: FlashWeather? = null,
    val viewerLatitude: Double? = null,
    val viewerLongitude: Double? = null,
    val isHearted: Boolean = false,
    val exportStatus: ExportStatus = ExportStatus.IDLE,
    val isVideoPaused: Boolean = false,
    val mapControls: PlaybackMapControlState = PlaybackMapControlState(),
    val isMapVisible: Boolean = true,
    val isLoading: Boolean = false,
    val isReturningToCamera: Boolean = false,
    val shouldExitSession: Boolean = false,
    val pendingAlert: PlaybackAlert? = null,
)

/**
 * Dual-mode (Inbox + Saved Taps Gallery) Playback ViewModel coordinating:
 * - Lazy two-card ephemeral viewing session ([PlaybackSessionQueue]) with immediate
 *   `MessageRepository.consumeLocalTap(tapId)` on swipe/dismiss and active-only consume on Back.
 * - Silent `0.52s` `FlashpaperCardDissolve` burn return to Camera.
 * - Embedded EXIF / MP4 metadata hydration (strictly stripping music on photos).
 * - On-demand `WeatherRepository.lookupHourlyWeather(area, capturedAtEpochMs)` with automatic
 *   cancellation on card switches so stale readings never bleed across taps.
 * - Saved Taps hearting (`SavedTapRepository`) with `HapticCue.HEART_SAVED` and Gallery removal confirmation.
 * - Scoped-storage `MediaStore` export (`PlaybackMediaExporter`) with green checkmark & `HapticCue.SUCCESS`.
 * - 15-level map zoom, live 3D tilt (`0°..67.5°`), layer, and People/Pin framing state.
 */
class PlaybackViewModel(
    private val source: PlaybackSource = PlaybackSource.INBOX,
    private val messageRepository: MessageRepository? = null,
    private val savedTapRepository: SavedTapRepository? = null,
    private val weatherRepository: WeatherRepository? = null,
    private val mediaExporter: PlaybackMediaExporter? = null,
    private val haptics: HapticsEngine? = null,
    private val userRepository: UserRepository? = null,
    private val viewerLocationFlow: StateFlow<LocationFix?>? = null,
    initialGalleryTaps: List<SavedTap> = emptyList(),
    initialGalleryIndex: Int = 0,
    private val fileExistsChecker: (String) -> Boolean = { path -> File(path).exists() },
    private val metadataReader: (File, CaptureMediaType) -> PlaybackMetadata? = DEFAULT_METADATA_READER,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val groups: StateFlow<List<FlashGroup>>? = null,
) : ViewModel() {

    private val sessionQueue = PlaybackSessionQueue()
    private val consumedTapIds = HashSet<String>()
    private val cacheLock = Any()
    private val hydratedCardCache = object : LinkedHashMap<String, PlaybackCardItem>(
        MAX_HYDRATED_CARD_CACHE_SIZE + 1,
        0.75f,
        /* accessOrder = */ true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaybackCardItem>?): Boolean =
            size > MAX_HYDRATED_CARD_CACHE_SIZE
    }

    private var weatherLookupJob: Job? = null
    private var favoriteCheckJob: Job? = null
    private var exportJob: Job? = null
    private var previewHydrationJob: Job? = null

    private val _uiState = MutableStateFlow(
        PlaybackUiState(
            source = source,
            isMapVisible = source == PlaybackSource.INBOX,
            isLoading = source == PlaybackSource.GALLERY && initialGalleryTaps.isNotEmpty(),
        ),
    )
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    init {
        if (viewerLocationFlow != null) {
            viewModelScope.launch {
                viewerLocationFlow.collect { fix ->
                    val valid = fix != null && fix.isValidCoordinates
                    _uiState.update {
                        it.copy(
                            viewerLatitude = if (valid) fix?.latitude else null,
                            viewerLongitude = if (valid) fix?.longitude else null,
                        )
                    }
                }
            }
        }

        when (source) {
            PlaybackSource.INBOX -> observeInbox()
            PlaybackSource.GALLERY -> initializeGallery(initialGalleryTaps, initialGalleryIndex)
        }
    }

    private fun PlaybackCardItem.fromRoster(roster: List<FlashGroup>): PlaybackCardItem {
        if (metadata.senderName.senderDisplayName() != null || metadata.senderUid.isNullOrBlank()) return this
        val member = roster.firstOrNull { it.id == metadata.groupId }?.members
            ?.firstOrNull { it.uid == metadata.senderUid && (it.isAccepted || it.isOwner) } ?: return this
        val name = member.displayName.senderDisplayName() ?: return this
        return copy(metadata = metadata.copy(senderName = name), senderAvatarUrl = senderAvatarUrl ?: member.avatarUrl)
    }

    private fun observeInbox() {
        val repo = messageRepository ?: return
        if (groups != null) viewModelScope.launch {
            groups.collect { roster ->
                _uiState.update { state ->
                    state.copy(activeCard = state.activeCard?.fromRoster(roster), previewCard = state.previewCard?.fromRoster(roster))
                }
            }
        }
        viewModelScope.launch {
            repo.inboxTaps.collect { snapshot ->
                val pathsToCheck = buildSet(snapshot.size + sessionQueue.pendingCount) {
                    for (tap in snapshot) add(tap.filePath)
                    for (path in sessionQueue.pendingFilePaths()) add(path)
                }
                val existingPaths = withContext(ioDispatcher) {
                    val result = HashSet<String>(pathsToCheck.size)
                    for (path in pathsToCheck) {
                        if (fileExistsChecker(path)) result.add(path)
                    }
                    result
                }

                val prevActiveId = sessionQueue.activeTap?.id
                val prevPreviewId = sessionQueue.previewTap?.id
                sessionQueue.enqueue(snapshot, fileExists = { path -> path in existingPaths })

                val nextActive = sessionQueue.activeTap
                val nextPreview = sessionQueue.previewTap
                val activeChanged = nextActive?.id != prevActiveId
                val previewChanged = nextPreview?.id != prevPreviewId

                if (activeChanged || previewChanged) {
                    val activeCard = nextActive?.let { resolveInboxCard(it) }
                    val previewCard = nextPreview?.let { resolveInboxCard(it) }
                    _uiState.update { state ->
                        state.copy(
                            activeCard = activeCard,
                            previewCard = previewCard,
                            exportStatus = if (activeChanged) ExportStatus.IDLE else state.exportStatus,
                            isVideoPaused = if (activeChanged) false else state.isVideoPaused,
                            activeWeather = if (activeChanged) null else state.activeWeather,
                            mapControls = if (activeChanged) state.mapControls.resetForNextCard() else state.mapControls,
                        )
                    }
                    if (activeChanged) {
                        onActiveCardChanged(activeCard)
                    }
                }
            }
        }
    }

    private fun initializeGallery(taps: List<SavedTap>, initialIndex: Int) {
        if (taps.isEmpty()) {
            _uiState.update { it.copy(galleryCards = emptyList(), activeCard = null, isLoading = false) }
            return
        }
        val safeIndex = initialIndex.coerceIn(0, taps.lastIndex)
        val priorityStart = (safeIndex - 1).coerceAtLeast(0)
        val priorityEnd = (safeIndex + 1).coerceAtMost(taps.lastIndex)

        viewModelScope.launch {
            val priorityHydrated = withContext(ioDispatcher) {
                val map = HashMap<Int, PlaybackCardItem>(priorityEnd - priorityStart + 1)
                for (i in priorityStart..priorityEnd) {
                    map[i] = resolveSavedTapCard(taps[i])
                }
                map
            }
            val initialCards = taps.mapIndexed { index, savedTap ->
                priorityHydrated[index] ?: placeholderSavedTapCard(savedTap)
            }
            val active = initialCards[safeIndex]
            _uiState.update { state ->
                state.copy(
                    galleryCards = initialCards,
                    galleryIndex = safeIndex,
                    activeCard = active,
                    isHearted = true,
                    exportStatus = ExportStatus.IDLE,
                    isVideoPaused = false,
                    isLoading = false,
                )
            }
            onActiveCardChanged(active)

            // Hydrate remaining gallery cards off the main thread without blocking initial render.
            val remainingIndices = taps.indices.filter { it !in priorityStart..priorityEnd }
            if (remainingIndices.isNotEmpty()) {
                val hydratedRemaining = withContext(ioDispatcher) {
                    val map = HashMap<String, PlaybackCardItem>(remainingIndices.size)
                    for (i in remainingIndices) {
                        val tap = taps[i]
                        map[tap.id] = resolveSavedTapCard(tap)
                    }
                    map
                }
                _uiState.update { state ->
                    if (state.galleryCards.isEmpty()) return@update state
                    val mergedCards = state.galleryCards.map { card -> hydratedRemaining[card.id] ?: card }
                    val updatedActive = state.activeCard?.let { cur -> hydratedRemaining[cur.id] ?: cur }
                    state.copy(
                        galleryCards = mergedCards,
                        activeCard = updatedActive,
                    )
                }
            }
        }
    }

    /**
     * Called once the flicked front card completely clears the screen in Inbox mode.
     * Immediately consumes the viewed tap via [MessageRepository.consumeLocalTap], synchronously
     * promotes the cached preview card to active, and hydrates the next preview card off-thread.
     */
    fun onCardSwipedAway() {
        if (source != PlaybackSource.INBOX || sessionQueue.isReturningToCamera) return
        val dismissed = sessionQueue.activeTap ?: return
        consumeTapOnce(dismissed.id)
        previewHydrationJob?.cancel()
        previewHydrationJob = null

        val nextTap = sessionQueue.promotePreviewToActive(fileExistsChecker)
        if (nextTap == null) {
            weatherLookupJob?.cancel()
            weatherLookupJob = null
            _uiState.update {
                it.copy(
                    activeCard = null,
                    previewCard = null,
                    activeWeather = null,
                    shouldExitSession = true,
                )
            }
            return
        }

        val cachedActive = getCachedCard(nextTap.id)
            ?: _uiState.value.previewCard?.takeIf { it.id == nextTap.id }

        if (cachedActive != null) {
            // Immediately promote cached preview card with zero coroutine/IO frame stall.
            _uiState.update { state ->
                state.copy(
                    activeCard = cachedActive,
                    previewCard = null,
                    activeWeather = null,
                    exportStatus = ExportStatus.IDLE,
                    isVideoPaused = false,
                    mapControls = state.mapControls.resetForNextCard(),
                )
            }
            onActiveCardChanged(cachedActive)
        }

        previewHydrationJob = viewModelScope.launch {
            if (cachedActive == null) {
                val hydratedActive = resolveInboxCard(nextTap)
                if (sessionQueue.isReturningToCamera) return@launch
                _uiState.update { state ->
                    state.copy(
                        activeCard = hydratedActive,
                        previewCard = null,
                        activeWeather = null,
                        exportStatus = ExportStatus.IDLE,
                        isVideoPaused = false,
                        mapControls = state.mapControls.resetForNextCard(),
                    )
                }
                onActiveCardChanged(hydratedActive)
            }

            // Pick and hydrate the next preview tap off the main thread.
            val nextPreviewTap = selectNextExistingPreviewTap()
            if (sessionQueue.isReturningToCamera) return@launch
            val previewCard = nextPreviewTap?.let { resolveInboxCard(it) }
            if (sessionQueue.isReturningToCamera) return@launch
            _uiState.update { state ->
                if (state.activeCard?.id == nextTap.id && !state.isReturningToCamera) {
                    state.copy(previewCard = previewCard)
                } else {
                    state
                }
            }
        }
    }

    private suspend fun selectNextExistingPreviewTap(): InboxTap? {
        sessionQueue.previewTap?.let { return it }
        while (!sessionQueue.isReturningToCamera) {
            val candidate = sessionQueue.takeNextPendingCandidate() ?: return null
            val exists = withContext(ioDispatcher) { fileExistsChecker(candidate.filePath) }
            if (exists) {
                if (sessionQueue.setPreviewTapIfEmpty(candidate)) {
                    return candidate
                }
                return sessionQueue.previewTap
            }
        }
        return null
    }

    /**
     * Handles top-left Back button or system Back press:
     * - Gallery: fires [HapticCue.CANCEL] and closes without consuming any saved tap.
     * - Inbox: idempotently fires [HapticCue.TAP], pauses active video, triggers silent `0.52s`
     *   `FlashpaperCardDissolve`, and consumes ONLY the active tap while leaving queued taps unread.
     */
    fun onBackPressed() {
        if (source == PlaybackSource.GALLERY) {
            haptics?.play(HapticCue.CANCEL)
            weatherLookupJob?.cancel()
            _uiState.update { it.copy(shouldExitSession = true) }
            return
        }

        if (!sessionQueue.beginReturnToCamera()) return
        haptics?.play(HapticCue.TAP)
        weatherLookupJob?.cancel()
        previewHydrationJob?.cancel()
        previewHydrationJob = null

        val activeId = sessionQueue.activeTap?.id
        if (activeId != null) {
            consumeTapOnce(activeId)
        }

        _uiState.update {
            it.copy(
                isVideoPaused = true,
                isReturningToCamera = true,
                // If no card is rendered (empty inbox), exit immediately without waiting for shader.
                shouldExitSession = it.activeCard == null,
            )
        }
    }

    /** Invoked when `FlashpaperCardDissolveContainer` completes its silent `0.52s` burn exit. */
    fun onDissolveCompleted() {
        _uiState.update { it.copy(shouldExitSession = true) }
    }

    /** Updates the visible page in Gallery mode without deleting or consuming any tap. */
    fun onGalleryPageChanged(index: Int) {
        if (source != PlaybackSource.GALLERY) return
        val cards = _uiState.value.galleryCards
        if (index !in cards.indices || index == _uiState.value.galleryIndex) return
        val nextCard = cards[index]
        _uiState.update { state ->
            state.copy(
                galleryIndex = index,
                activeCard = nextCard,
                activeWeather = null,
                exportStatus = ExportStatus.IDLE,
                isVideoPaused = false,
                mapControls = state.mapControls.resetForNextCard(),
            )
        }
        onActiveCardChanged(nextCard)
    }

    /** Toggles instant play/pause for video playback. */
    fun onToggleVideoPaused() {
        val state = _uiState.value
        if (state.isReturningToCamera) return
        if (state.activeCard?.mediaType != CaptureMediaType.VIDEO) return
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(isVideoPaused = !it.isVideoPaused) }
    }

    /** Toggles Heart / Saved Taps status (with confirmation prompt in Gallery mode). */
    fun onToggleHeart() {
        val state = _uiState.value
        if (state.isReturningToCamera) return
        if (state.activeCard == null) return

        if (source == PlaybackSource.GALLERY) {
            haptics?.play(HapticCue.WARNING)
            _uiState.update {
                it.copy(
                    pendingAlert = PlaybackAlert(
                        title = "Remove from Saved Taps?",
                        message = "This removes the copy in Flashpaper. Anything saved to Photos stays there.",
                        isRemoveConfirmation = true,
                    ),
                )
            }
        } else {
            setFavorite(!state.isHearted)
        }
    }

    fun onConfirmRemoveFromGallery() {
        _uiState.update { it.copy(pendingAlert = null) }
        setFavorite(false)
    }

    fun onDismissAlert() {
        val wasConfirm = _uiState.value.pendingAlert?.isRemoveConfirmation == true
        haptics?.play(if (wasConfirm) HapticCue.CANCEL else HapticCue.TAP)
        _uiState.update { it.copy(pendingAlert = null) }
    }

    private fun setFavorite(favorite: Boolean) {
        val card = _uiState.value.activeCard ?: return
        val repo = savedTapRepository ?: return
        val sourceFile = File(card.filePath)

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                if (favorite) repo.save(sourceFile) else repo.remove(sourceFile)
            }
            if (result.isSuccess) {
                haptics?.play(if (favorite) HapticCue.HEART_SAVED else HapticCue.SELECTION)
                if (source == PlaybackSource.GALLERY && !favorite) {
                    val remaining = _uiState.value.galleryCards.filterNot { it.id == card.id }
                    if (remaining.isEmpty()) {
                        _uiState.update {
                            it.copy(
                                isHearted = false,
                                galleryCards = emptyList(),
                                activeCard = null,
                                shouldExitSession = true,
                            )
                        }
                    } else {
                        val nextIdx = _uiState.value.galleryIndex.coerceAtMost(remaining.lastIndex)
                        val nextActive = remaining[nextIdx]
                        _uiState.update {
                            it.copy(
                                isHearted = true,
                                galleryCards = remaining,
                                galleryIndex = nextIdx,
                                activeCard = nextActive,
                                activeWeather = null,
                                exportStatus = ExportStatus.IDLE,
                                isVideoPaused = false,
                            )
                        }
                        onActiveCardChanged(nextActive)
                    }
                } else {
                    _uiState.update { it.copy(isHearted = favorite) }
                }
            } else {
                haptics?.play(HapticCue.ERROR)
                val msg = result.exceptionOrNull()?.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Please try again."
                _uiState.update {
                    it.copy(
                        pendingAlert = PlaybackAlert(
                            title = if (favorite) "Couldn’t Save Tap" else "Couldn’t Remove Tap",
                            message = msg,
                            isRemoveConfirmation = false,
                        ),
                    )
                }
            }
        }
    }

    /** Exports the active photo or video to Android `MediaStore` (`Pictures/Flashpaper` / `Movies/Flashpaper`). */
    fun onExportTap() {
        val state = _uiState.value
        if (state.isReturningToCamera || state.exportStatus != ExportStatus.IDLE) return
        val card = state.activeCard ?: return
        val exporter = mediaExporter ?: return

        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(exportStatus = ExportStatus.EXPORTING) }

        val targetCardId = card.id
        exportJob?.cancel()
        exportJob = viewModelScope.launch {
            val outcome = exporter.export(File(card.filePath), card.mediaType)
            when (outcome) {
                is ExportResult.Success -> {
                    haptics?.play(HapticCue.SUCCESS)
                    _uiState.update { cur ->
                        if (cur.activeCard?.id == targetCardId) {
                            cur.copy(exportStatus = ExportStatus.SAVED)
                        } else {
                            cur
                        }
                    }
                }
                is ExportResult.PermissionDenied -> {
                    haptics?.play(HapticCue.ERROR)
                    _uiState.update { cur ->
                        if (cur.activeCard?.id == targetCardId && !cur.isReturningToCamera) {
                            cur.copy(
                                exportStatus = ExportStatus.IDLE,
                                pendingAlert = PlaybackAlert(
                                    title = "Couldn’t Save to Photos",
                                    message = outcome.message,
                                ),
                            )
                        } else {
                            cur.copy(exportStatus = ExportStatus.IDLE)
                        }
                    }
                }
                is ExportResult.Failure -> {
                    haptics?.play(HapticCue.ERROR)
                    _uiState.update { cur ->
                        if (cur.activeCard?.id == targetCardId && !cur.isReturningToCamera) {
                            cur.copy(
                                exportStatus = ExportStatus.IDLE,
                                pendingAlert = PlaybackAlert(
                                    title = "Couldn’t Save to Photos",
                                    message = outcome.message,
                                ),
                            )
                        } else {
                            cur.copy(exportStatus = ExportStatus.IDLE)
                        }
                    }
                }
            }
        }
    }

    /** Toggles map overlay visibility (controls in Inbox mode, map peek sheet in Gallery mode). */
    fun onToggleMapVisibility() {
        if (_uiState.value.isReturningToCamera) return
        _uiState.update { it.copy(isMapVisible = !it.isMapVisible) }
    }

    fun onToggleMapSatellite() {
        _uiState.update { it.copy(mapControls = it.mapControls.toggleSatellite()) }
    }

    fun onToggleMap3d() {
        _uiState.update { it.copy(mapControls = it.mapControls.toggle3d()) }
    }

    fun onUpdateMapTilt(degrees: Float) {
        _uiState.update { it.copy(mapControls = it.mapControls.updateTiltDegrees(degrees)) }
    }

    fun onToggleMapFraming() {
        _uiState.update { it.copy(mapControls = it.mapControls.toggleFraming()) }
    }

    fun onMapZoomIn() {
        _uiState.update { state ->
            val next = state.mapControls.stepZoom(inward = true) ?: return@update state
            state.copy(mapControls = next)
        }
    }

    fun onMapZoomOut() {
        _uiState.update { state ->
            val next = state.mapControls.stepZoom(inward = false) ?: return@update state
            state.copy(mapControls = next)
        }
    }

    fun onMapCameraObserved(zoom: Float, pitch: Float) {
        _uiState.update { state ->
            state.copy(mapControls = state.mapControls.reflectCameraLimit(zoom, pitch))
        }
    }

    private fun onActiveCardChanged(card: PlaybackCardItem?) {
        weatherLookupJob?.cancel()
        weatherLookupJob = null
        favoriteCheckJob?.cancel()
        favoriteCheckJob = null

        if (card == null) {
            _uiState.update { it.copy(activeWeather = null, isHearted = false) }
            return
        }

        // Check Saved Taps status
        val savedRepo = savedTapRepository
        if (savedRepo != null) {
            favoriteCheckJob = viewModelScope.launch {
                val contains = withContext(ioDispatcher) {
                    runCatching { savedRepo.contains(File(card.filePath)) }.getOrDefault(false)
                }
                _uiState.update { cur ->
                    if (cur.activeCard?.id == card.id) cur.copy(isHearted = contains) else cur
                }
            }
        }

        // Fetch capture-hour weather on demand if the tap includes a coarse WeatherArea cell
        val area = card.metadata.weatherArea
        val weatherRepo = weatherRepository
        if (area != null && weatherRepo != null) {
            val capturedAt = card.metadata.capturedAtEpochMs
            weatherLookupJob = viewModelScope.launch {
                try {
                    val reading = weatherRepo.lookupHourlyWeather(area, capturedAt).getOrNull()
                    _uiState.update { cur ->
                        if (cur.activeCard?.id == card.id) cur.copy(activeWeather = reading) else cur
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Weather failure silently degrades to activity/place/distance/time.
                }
            }
        }
    }

    private fun consumeTapOnce(tapId: String) {
        if (source != PlaybackSource.INBOX) return
        if (!consumedTapIds.add(tapId)) return
        evictCachedCard(tapId)
        val repo = messageRepository ?: return
        viewModelScope.launch {
            runCatching { repo.consumeLocalTap(tapId) }
        }
    }

    private fun getCachedCard(id: String): PlaybackCardItem? =
        synchronized(cacheLock) { hydratedCardCache[id] }

    private fun putCachedCard(id: String, card: PlaybackCardItem) {
        synchronized(cacheLock) { hydratedCardCache[id] = card }
    }

    private fun evictCachedCard(id: String) {
        synchronized(cacheLock) { hydratedCardCache.remove(id) }
    }

    private suspend fun resolveInboxCard(tap: InboxTap): PlaybackCardItem {
        getCachedCard(tap.id)?.let { return it.fromRoster(groups?.value.orEmpty()) }
        val card = withContext(ioDispatcher) {
            hydrateInboxTap(
                tap = tap,
                friends = userRepository?.friends?.value.orEmpty(),
                currentUser = userRepository?.currentUser?.value,
                metadataReader = metadataReader,
            )
        }
        putCachedCard(tap.id, card)
        return card.fromRoster(groups?.value.orEmpty())
    }

    private fun resolveSavedTapCard(savedTap: SavedTap): PlaybackCardItem {
        getCachedCard(savedTap.id)?.let { return it }
        val card = hydrateSavedTap(
            savedTap = savedTap,
            friends = userRepository?.friends?.value.orEmpty(),
            currentUser = userRepository?.currentUser?.value,
            metadataReader = metadataReader,
        )
        putCachedCard(savedTap.id, card)
        return card
    }

    private fun placeholderSavedTapCard(savedTap: SavedTap): PlaybackCardItem {
        val base = PlaybackMetadata(
            senderName = savedTap.senderName.senderDisplayName(),
            capturedAtEpochMs = savedTap.savedAtEpochMs.takeIf { it > 0L }
                ?: System.currentTimeMillis(),
        )
        val avatarUrl = resolveAvatarUrl(
            senderUid = null,
            senderName = savedTap.senderName.senderDisplayName(),
            friends = userRepository?.friends?.value.orEmpty(),
            currentUser = userRepository?.currentUser?.value,
        )
        return PlaybackCardItem(
            id = savedTap.id,
            filePath = savedTap.filePath,
            mediaType = savedTap.mediaType,
            metadata = base,
            senderAvatarUrl = avatarUrl,
        )
    }

    companion object {
        private const val MAX_HYDRATED_CARD_CACHE_SIZE: Int = 32
        val DEFAULT_METADATA_READER: (File, CaptureMediaType) -> PlaybackMetadata? = { file, type ->
            if (!file.exists() || !file.isFile || file.length() <= 0L) {
                null
            } else {
                runCatching {
                    when (type) {
                        CaptureMediaType.PHOTO -> FlashpaperMetadataCodec.readPhotoMetadata(file)
                        CaptureMediaType.VIDEO -> FlashpaperMetadataCodec.readVideoMetadata(file)
                    }
                }.getOrNull()
            }
        }

        /**
         * Merges embedded EXIF/MP4 metadata with [InboxTap.metadata], preferring non-null
         * embedded values when the tap's envelope fields are blank and strictly omitting music
         * metadata on photos.
         */
        fun hydrateInboxTap(
            tap: InboxTap,
            friends: List<FlashUser> = emptyList(),
            currentUser: FlashUser? = null,
            metadataReader: (File, CaptureMediaType) -> PlaybackMetadata? = DEFAULT_METADATA_READER,
        ): PlaybackCardItem {
            val embedded = metadataReader(File(tap.filePath), tap.mediaType)
            val merged = mergeMetadata(
                primary = tap.metadata,
                fallback = embedded,
                mediaType = tap.mediaType,
                fallbackSenderUid = tap.senderUid,
                fallbackGroupId = tap.groupId,
                fallbackCapturedAtEpochMs = tap.receivedAtEpochMs,
            ).withSenderName(friends, currentUser)
            val avatarUrl = resolveAvatarUrl(
                senderUid = merged.senderUid ?: tap.senderUid,
                senderName = merged.senderName,
                friends = friends,
                currentUser = currentUser,
            )
            return PlaybackCardItem(
                id = tap.id,
                filePath = tap.filePath,
                mediaType = tap.mediaType,
                metadata = merged,
                senderAvatarUrl = avatarUrl,
            )
        }

        fun hydrateSavedTap(
            savedTap: SavedTap,
            friends: List<FlashUser> = emptyList(),
            currentUser: FlashUser? = null,
            metadataReader: (File, CaptureMediaType) -> PlaybackMetadata? = DEFAULT_METADATA_READER,
        ): PlaybackCardItem {
            val embedded = metadataReader(File(savedTap.filePath), savedTap.mediaType)
            val base = PlaybackMetadata(
                senderName = savedTap.senderName.senderDisplayName(),
                capturedAtEpochMs = savedTap.savedAtEpochMs.takeIf { it > 0L }
                    ?: System.currentTimeMillis(),
            )
            val merged = mergeMetadata(
                primary = embedded ?: base,
                fallback = base,
                mediaType = savedTap.mediaType,
                fallbackSenderUid = null,
                fallbackGroupId = null,
                fallbackCapturedAtEpochMs = base.capturedAtEpochMs,
            ).withSenderName(friends, currentUser)
            val avatarUrl = resolveAvatarUrl(
                senderUid = merged.senderUid,
                senderName = merged.senderName,
                friends = friends,
                currentUser = currentUser,
            )
            return PlaybackCardItem(
                id = savedTap.id,
                filePath = savedTap.filePath,
                mediaType = savedTap.mediaType,
                metadata = merged,
                senderAvatarUrl = avatarUrl,
            )
        }

        private fun PlaybackMetadata.withSenderName(friends: List<FlashUser>, currentUser: FlashUser?): PlaybackMetadata {
            if (senderName != null || senderUid.isNullOrBlank()) return this
            val sender = friends.firstOrNull { it.uid == senderUid } ?: currentUser?.takeIf { it.uid == senderUid }
            return copy(senderName = sender?.displayName.senderDisplayName())
        }

        private fun mergeMetadata(
            primary: PlaybackMetadata,
            fallback: PlaybackMetadata?,
            mediaType: CaptureMediaType,
            fallbackSenderUid: String?,
            fallbackGroupId: String?,
            fallbackCapturedAtEpochMs: Long,
        ): PlaybackMetadata {
            val lat = primary.latitude ?: fallback?.latitude
            val lon = primary.longitude ?: fallback?.longitude
            val validCoords = PlaybackFooterFormatter.isValidCoordinate(lat, lon)
            val rawMerged = PlaybackMetadata(
                avatarData = fallback?.avatarData ?: primary.avatarData,
                senderName = primary.senderName.senderDisplayName() ?: fallback?.senderName.senderDisplayName(),
                senderUid = primary.senderUid?.takeIf { it.isNotBlank() }
                    ?: fallback?.senderUid?.takeIf { it.isNotBlank() }
                    ?: fallbackSenderUid,
                groupId = primary.groupId?.takeIf { it.isNotBlank() }
                    ?: fallback?.groupId?.takeIf { it.isNotBlank() }
                    ?: fallbackGroupId,
                groupName = primary.groupName?.takeIf { it.isNotBlank() }
                    ?: fallback?.groupName?.takeIf { it.isNotBlank() },
                capturedAtEpochMs = when {
                    primary.capturedAtEpochMs > 0L -> primary.capturedAtEpochMs
                    fallback != null && fallback.capturedAtEpochMs > 0L -> fallback.capturedAtEpochMs
                    else -> fallbackCapturedAtEpochMs
                },
                latitude = if (validCoords) lat else null,
                longitude = if (validCoords) lon else null,
                placeName = if (validCoords) {
                    primary.placeName?.takeIf { it.isNotBlank() }
                        ?: fallback?.placeName?.takeIf { it.isNotBlank() }
                } else {
                    null
                },
                activity = primary.activity ?: fallback?.activity,
                weatherArea = primary.weatherArea ?: fallback?.weatherArea,
                musicTitle = primary.musicTitle?.takeIf { it.isNotBlank() }
                    ?: fallback?.musicTitle?.takeIf { it.isNotBlank() },
                musicArtist = primary.musicArtist?.takeIf { it.isNotBlank() }
                    ?: fallback?.musicArtist?.takeIf { it.isNotBlank() },
                musicUrl = primary.musicUrl?.takeIf { it.isNotBlank() }
                    ?: fallback?.musicUrl?.takeIf { it.isNotBlank() },
                musicArtworkUrl = primary.musicArtworkUrl?.takeIf { it.isNotBlank() }
                    ?: fallback?.musicArtworkUrl?.takeIf { it.isNotBlank() },
                musicProvider = primary.musicProvider ?: fallback?.musicProvider,
            )
            return if (mediaType == CaptureMediaType.PHOTO) {
                FlashpaperMetadataCodec.stripPhotoMusicMetadata(rawMerged)
            } else {
                rawMerged
            }
        }

        private fun resolveAvatarUrl(
            senderUid: String?,
            senderName: String?,
            friends: List<FlashUser>,
            currentUser: FlashUser?,
        ): String? {
            val allUsers = if (currentUser != null) friends + currentUser else friends
            val byUid = senderUid?.let { uid -> allUsers.firstOrNull { it.uid == uid } }
            val matched = byUid ?: senderName?.let { name ->
                allUsers.firstOrNull { it.displayName.equals(name, ignoreCase = true) }
            }
            return matched?.localAvatarPath?.takeIf { it.isNotBlank() }
                ?: matched?.avatarUrl?.takeIf { it.isNotBlank() }
        }

        /**
         * Standard [ViewModelProvider.Factory] for clean Wave-4 `:app` navigation wiring.
         */
        fun factory(
            source: PlaybackSource = PlaybackSource.INBOX,
            messageRepository: MessageRepository? = null,
            savedTapRepository: SavedTapRepository? = null,
            weatherRepository: WeatherRepository? = null,
            mediaExporter: PlaybackMediaExporter? = null,
            haptics: HapticsEngine? = null,
            userRepository: UserRepository? = null,
            viewerLocationFlow: StateFlow<LocationFix?>? = null,
            initialGalleryTaps: List<SavedTap> = emptyList(),
            initialGalleryIndex: Int = 0,
            groups: StateFlow<List<FlashGroup>>? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(PlaybackViewModel::class.java)) {
                    "Unsupported ViewModel class: ${modelClass.name}"
                }
                return PlaybackViewModel(
                    source = source,
                    messageRepository = messageRepository,
                    savedTapRepository = savedTapRepository,
                    weatherRepository = weatherRepository,
                    mediaExporter = mediaExporter,
                    haptics = haptics,
                    userRepository = userRepository,
                    viewerLocationFlow = viewerLocationFlow,
                    initialGalleryTaps = initialGalleryTaps,
                    initialGalleryIndex = initialGalleryIndex,
                    groups = groups,
                ) as T
            }
        }
    }
}
