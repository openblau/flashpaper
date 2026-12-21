package com.joeblau.flashpaper.feature.playback

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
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
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import com.joeblau.flashpaper.core.music.PlaybackSong
import com.joeblau.flashpaper.core.sensors.LocationFix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    val targetCardId: String? = null,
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
    val senderAvatarCacheKey: String? = null,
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

    internal fun peekNextPendingCandidate(): InboxTap? {
        if (isReturningToCamera) return null
        return pending.lastOrNull()
    }

    internal fun removePendingCandidate(tap: InboxTap) {
        pending.removeAll { it.id == tap.id }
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
    private val persistenceScope: CoroutineScope? = null,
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
    private val favoriteMutationMutex = Mutex()
    private val favoriteRevision = AtomicLong(0L)
    private var previewHydrationJob: Job? = null
    private var galleryHydrationJob: Job? = null
    private val exportingCardIds = ConcurrentHashMap.newKeySet<String>()
    private val exportedCardIds = ConcurrentHashMap.newKeySet<String>()
    private val activeRetentionGates = ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableDeferred<Unit>>>()
    private val galleryTapsById = mutableMapOf<String, SavedTap>()

    private val _uiState = MutableStateFlow(
        PlaybackUiState(
            source = source,
            isMapVisible = source == PlaybackSource.INBOX,
            isLoading = (source == PlaybackSource.INBOX && messageRepository != null) ||
                (source == PlaybackSource.GALLERY && initialGalleryTaps.isNotEmpty()),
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
        val sanitizedAvatar = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(member.avatarUrl)
        return copy(metadata = metadata.copy(senderName = name), senderAvatarUrl = senderAvatarUrl ?: sanitizedAvatar)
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

                if (activeChanged) {
                    val activeCard = nextActive?.let { resolveInboxCard(it) }
                    if (sessionQueue.isReturningToCamera || sessionQueue.activeTap?.id != nextActive?.id) {
                        return@collect
                    }
                    _uiState.update { state ->
                        state.copy(
                            activeCard = activeCard,
                            previewCard = if (previewChanged) null else state.previewCard,
                            isHearted = false,
                            exportStatus = exportStatusFor(nextActive?.id),
                            isVideoPaused = false,
                            isLoading = false,
                            activeWeather = null,
                            mapControls = state.mapControls.resetForNextCard(),
                        )
                    }
                    onActiveCardChanged(activeCard)
                } else if (_uiState.value.isLoading) {
                    _uiState.update { it.copy(isLoading = false) }
                }

                if (previewChanged || (activeChanged && nextPreview != null)) {
                    val previewCard = nextPreview?.let { resolveInboxCard(it) }
                    if (sessionQueue.isReturningToCamera ||
                        sessionQueue.activeTap?.id != nextActive?.id ||
                        sessionQueue.previewTap?.id != nextPreview?.id
                    ) {
                        return@collect
                    }
                    _uiState.update { state ->
                        if (state.activeCard?.id == nextActive?.id && !state.isReturningToCamera) {
                            state.copy(previewCard = previewCard)
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    private fun initializeGallery(taps: List<SavedTap>, initialIndex: Int) {
        galleryTapsById.clear()
        galleryTapsById.putAll(taps.associateBy { it.id })
        if (taps.isEmpty()) {
            _uiState.update { it.copy(galleryCards = emptyList(), activeCard = null, isLoading = false) }
            return
        }
        val safeIndex = initialIndex.coerceIn(0, taps.lastIndex)
        val priorityStart = (safeIndex - 1).coerceAtLeast(0)
        val priorityEnd = (safeIndex + 1).coerceAtMost(taps.lastIndex)

        galleryHydrationJob = viewModelScope.launch {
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
                    exportStatus = exportStatusFor(active.id),
                    isVideoPaused = false,
                    isLoading = false,
                )
            }
            onActiveCardChanged(active)
        }
    }

    /**
     * Called once the flicked front card completely clears the screen in Inbox mode.
     * Immediately consumes the viewed tap via [MessageRepository.consumeLocalTap], synchronously
     * promotes the cached preview card to active, and hydrates the next preview card off-thread.
     */
    fun onCardSwipedAway() {
        if (source != PlaybackSource.INBOX || sessionQueue.isReturningToCamera) return
        val displayedId = _uiState.value.activeCard?.id ?: return
        val dismissed = sessionQueue.activeTap?.takeIf { it.id == displayedId } ?: return
        consumeTapOnce(dismissed.id)
        previewHydrationJob?.cancel()
        previewHydrationJob = null
        val renderedPreview = _uiState.value.previewCard

        previewHydrationJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var nextTap = sessionQueue.promotePreviewToActive(fileExistsChecker)
            if (nextTap == null) {
                favoriteCheckJob?.cancel()
                favoriteCheckJob = null
                favoriteRevision.incrementAndGet()
                _uiState.update {
                    it.copy(
                        activeCard = null,
                        previewCard = null,
                        activeWeather = null,
                        isHearted = false,
                        isLoading = true,
                    )
                }
                selectNextExistingPreviewTap()
                nextTap = sessionQueue.promotePreviewToActive(fileExistsChecker)
            }
            val currentTap = nextTap
            if (currentTap == null) {
                weatherLookupJob?.cancel()
                weatherLookupJob = null
                favoriteCheckJob?.cancel()
                favoriteCheckJob = null
                favoriteRevision.incrementAndGet()
                _uiState.update {
                    it.copy(
                        activeCard = null,
                        previewCard = null,
                        activeWeather = null,
                        isHearted = false,
                        isLoading = false,
                        shouldExitSession = true,
                    )
                }
                return@launch
            }

            val cachedActive = getCachedCard(currentTap.id)
                ?: renderedPreview?.takeIf { it.id == currentTap.id }
            val activeCard = if (cachedActive != null) {
                cachedActive
            } else {
                favoriteCheckJob?.cancel()
                favoriteCheckJob = null
                favoriteRevision.incrementAndGet()
                _uiState.update {
                    it.copy(
                        activeCard = null,
                        previewCard = null,
                        activeWeather = null,
                        isHearted = false,
                        isLoading = true,
                    )
                }
                resolveInboxCard(currentTap)
            }
            if (sessionQueue.isReturningToCamera || sessionQueue.activeTap?.id != currentTap.id) {
                return@launch
            }
            _uiState.update { state ->
                state.copy(
                    activeCard = activeCard,
                    previewCard = null,
                    activeWeather = null,
                    isHearted = false,
                    exportStatus = exportStatusFor(currentTap.id),
                    isVideoPaused = false,
                    isLoading = false,
                    mapControls = state.mapControls.resetForNextCard(),
                )
            }
            onActiveCardChanged(activeCard)

            val nextPreviewTap = selectNextExistingPreviewTap()
            if (sessionQueue.isReturningToCamera || sessionQueue.activeTap?.id != currentTap.id) {
                return@launch
            }
            val previewCard = nextPreviewTap?.let { resolveInboxCard(it) }
            _uiState.update { state ->
                if (state.activeCard?.id == currentTap.id &&
                    !state.isReturningToCamera &&
                    sessionQueue.previewTap?.id == nextPreviewTap?.id
                ) {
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
            val candidate = sessionQueue.peekNextPendingCandidate() ?: return null
            val exists = withContext(ioDispatcher) { fileExistsChecker(candidate.filePath) }
            sessionQueue.previewTap?.let { return it }
            sessionQueue.removePendingCandidate(candidate)
            if (exists && sessionQueue.setPreviewTapIfEmpty(candidate)) {
                return candidate
            }
        }
        return null
    }

    private fun hydrateGalleryWindow(centerIndex: Int) {
        galleryHydrationJob?.cancel()
        val cards = _uiState.value.galleryCards
        if (centerIndex !in cards.indices) return
        val indices = (centerIndex - 1).coerceAtLeast(0)..(centerIndex + 1).coerceAtMost(cards.lastIndex)
        val windowTaps = indices.mapNotNull { index -> galleryTapsById[cards[index].id] }
        galleryHydrationJob = viewModelScope.launch {
            val hydrated = withContext(ioDispatcher) {
                val result = mutableMapOf<String, PlaybackCardItem>()
                for (tap in windowTaps) {
                    result[tap.id] = resolveSavedTapCard(tap)
                }
                result
            }
            var refreshedActive: PlaybackCardItem? = null
            _uiState.update { state ->
                if (state.galleryIndex != centerIndex || state.activeCard == null) return@update state
                val merged = state.galleryCards.map { card -> hydrated[card.id] ?: card }
                val updatedActive = state.activeCard.let { active -> hydrated[active.id] ?: active }
                if (updatedActive != state.activeCard) refreshedActive = updatedActive
                state.copy(galleryCards = merged, activeCard = updatedActive)
            }
            refreshedActive?.let(::onActiveCardChanged)
        }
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
            galleryHydrationJob?.cancel()
            _uiState.update { it.copy(shouldExitSession = true) }
            return
        }

        if (!sessionQueue.beginReturnToCamera()) return
        haptics?.play(HapticCue.TAP)
        weatherLookupJob?.cancel()
        previewHydrationJob?.cancel()
        previewHydrationJob = null

        val displayedId = _uiState.value.activeCard?.id
        if (displayedId != null && sessionQueue.activeTap?.id == displayedId) {
            consumeTapOnce(displayedId)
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
                exportStatus = exportStatusFor(nextCard.id),
                isVideoPaused = false,
                mapControls = state.mapControls.resetForNextCard(),
            )
        }
        onActiveCardChanged(nextCard)
        hydrateGalleryWindow(index)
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
        val card = state.activeCard ?: return

        if (source == PlaybackSource.GALLERY) {
            haptics?.play(HapticCue.WARNING)
            _uiState.update {
                it.copy(
                    pendingAlert = PlaybackAlert(
                        title = "Remove from Saved Taps?",
                        message = "This removes the copy in Flashpaper. Anything saved to Photos stays there.",
                        isRemoveConfirmation = true,
                        targetCardId = card.id,
                    ),
                )
            }
        } else {
            setFavorite(!state.isHearted, card)
        }
    }

    fun onConfirmRemoveFromGallery() {
        val targetId = _uiState.value.pendingAlert
            ?.takeIf { it.isRemoveConfirmation }
            ?.targetCardId
        val target = _uiState.value.galleryCards.firstOrNull { it.id == targetId }
        _uiState.update { it.copy(pendingAlert = null) }
        if (target != null) setFavorite(false, target)
    }

    fun onDismissAlert() {
        val wasConfirm = _uiState.value.pendingAlert?.isRemoveConfirmation == true
        haptics?.play(if (wasConfirm) HapticCue.CANCEL else HapticCue.TAP)
        _uiState.update { it.copy(pendingAlert = null) }
    }

    private fun setFavorite(favorite: Boolean, card: PlaybackCardItem) {
        val repo = savedTapRepository ?: return
        favoriteCheckJob?.cancel()
        favoriteCheckJob = null
        val mutationRevision = favoriteRevision.incrementAndGet()
        val sourceFile = File(card.filePath)
        val retainInboxFile = favorite && source == PlaybackSource.INBOX
        val releaseRetention = if (retainInboxFile) acquireInboxTapRetention(card.id) else null
        val targetScope = if (retainInboxFile) (persistenceScope ?: viewModelScope) else viewModelScope

        targetScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                favoriteMutationMutex.withLock {
                    val context = if (retainInboxFile) NonCancellable + ioDispatcher else ioDispatcher
                    withContext(context) {
                        if (favorite) repo.save(sourceFile) else repo.remove(sourceFile)
                    }
                }
            } finally {
                releaseRetention?.invoke()
            }
            if (result.isSuccess) {
                haptics?.play(if (favorite) HapticCue.HEART_SAVED else HapticCue.SELECTION)
                if (source == PlaybackSource.GALLERY && !favorite) {
                    galleryHydrationJob?.cancel()
                    galleryTapsById.remove(card.id)
                    val state = _uiState.value
                    val removedIndex = state.galleryCards.indexOfFirst { it.id == card.id }
                    val remaining = state.galleryCards.filterNot { it.id == card.id }
                    if (remaining.isEmpty()) {
                        _uiState.update {
                            it.copy(
                                isHearted = false,
                                galleryCards = emptyList(),
                                activeCard = null,
                                activeWeather = null,
                                shouldExitSession = true,
                            )
                        }
                    } else {
                        val nextActive = if (state.activeCard?.id != card.id) {
                            remaining.firstOrNull { it.id == state.activeCard?.id }
                                ?: remaining[removedIndex.coerceIn(0, remaining.lastIndex)]
                        } else {
                            remaining[removedIndex.coerceIn(0, remaining.lastIndex)]
                        }
                        val nextIdx = remaining.indexOf(nextActive)
                        val activeChanged = state.activeCard?.id != nextActive.id
                        _uiState.update {
                            it.copy(
                                isHearted = if (activeChanged) true else it.isHearted,
                                galleryCards = remaining,
                                galleryIndex = nextIdx,
                                activeCard = nextActive,
                                activeWeather = if (activeChanged) null else it.activeWeather,
                                exportStatus = if (activeChanged) exportStatusFor(nextActive.id) else it.exportStatus,
                                isVideoPaused = if (activeChanged) false else it.isVideoPaused,
                                mapControls = if (activeChanged) it.mapControls.resetForNextCard() else it.mapControls,
                            )
                        }
                        if (activeChanged) onActiveCardChanged(nextActive)
                        hydrateGalleryWindow(nextIdx)
                    }
                } else {
                    _uiState.update { cur ->
                        if (cur.activeCard?.id == card.id && favoriteRevision.get() == mutationRevision) {
                            cur.copy(isHearted = favorite)
                        } else {
                            cur
                        }
                    }
                }
            } else {
                haptics?.play(HapticCue.ERROR)
                val msg = result.exceptionOrNull()?.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Please try again."
                _uiState.update { cur ->
                    if (cur.activeCard?.id != card.id) return@update cur
                    cur.copy(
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
        if (state.isReturningToCamera) return
        val card = state.activeCard ?: return
        if (card.id in exportingCardIds || card.id in exportedCardIds) return
        val exporter = mediaExporter ?: return

        haptics?.play(HapticCue.TAP)
        exportingCardIds.add(card.id)
        _uiState.update { it.copy(exportStatus = ExportStatus.EXPORTING) }

        val targetCardId = card.id
        val retainInboxFile = source == PlaybackSource.INBOX
        val releaseRetention = if (retainInboxFile) acquireInboxTapRetention(targetCardId) else null
        val targetScope = if (retainInboxFile) (persistenceScope ?: viewModelScope) else viewModelScope
        targetScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = try {
                val context = if (retainInboxFile) NonCancellable + ioDispatcher else ioDispatcher
                withContext(context) {
                    exporter.export(File(card.filePath), card.mediaType)
                }
            } catch (cancelled: CancellationException) {
                exportingCardIds.remove(targetCardId)
                throw cancelled
            } finally {
                releaseRetention?.invoke()
            }
            exportingCardIds.remove(targetCardId)
            when (outcome) {
                is ExportResult.Success -> {
                    exportedCardIds.add(targetCardId)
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
                            cur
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
                            cur
                        }
                    }
                }
            }
        }
    }

    private fun exportStatusFor(cardId: String?): ExportStatus = when {
        cardId == null -> ExportStatus.IDLE
        cardId in exportingCardIds -> ExportStatus.EXPORTING
        cardId in exportedCardIds -> ExportStatus.SAVED
        else -> ExportStatus.IDLE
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
        val checkRevision = favoriteRevision.incrementAndGet()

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
                    if (cur.activeCard?.id == card.id && favoriteRevision.get() == checkRevision) {
                        cur.copy(isHearted = contains)
                    } else {
                        cur
                    }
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

    private fun acquireInboxTapRetention(tapId: String): () -> Unit {
        val repoRelease = messageRepository?.retainLocalTapFile(tapId) ?: {}
        val gate = CompletableDeferred<Unit>()
        val list = activeRetentionGates.computeIfAbsent(tapId) { CopyOnWriteArrayList() }
        list.add(gate)
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                try {
                    repoRelease()
                } finally {
                    gate.complete(Unit)
                    list.remove(gate)
                    activeRetentionGates.compute(tapId) { _, existing ->
                        if (existing == null || existing.isEmpty()) null else existing
                    }
                }
            }
        }
    }

    private suspend fun awaitLocalRetentionGates(tapId: String) {
        while (true) {
            val snapshot = activeRetentionGates[tapId]?.toList().orEmpty()
            if (snapshot.isEmpty()) return
            snapshot.forEach { it.await() }
        }
    }

    private fun consumeTapOnce(tapId: String) {
        if (source != PlaybackSource.INBOX) return
        if (!consumedTapIds.add(tapId)) return
        evictCachedCard(tapId)
        val repo = messageRepository ?: return
        val targetScope = persistenceScope ?: viewModelScope
        targetScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(NonCancellable) {
                    if (!repo.supportsFileRetention) {
                        awaitLocalRetentionGates(tapId)
                    }
                    repo.consumeLocalTap(tapId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Best-effort consumption; next inbox reconciliation cleans up any residual file.
            }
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
                localAvatarExists = fileExistsChecker,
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
            localAvatarExists = fileExistsChecker,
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
        val (avatarUrl, avatarCacheKey) = resolveAvatar(
            senderUid = null,
            senderName = savedTap.senderName.senderDisplayName(),
            friends = userRepository?.friends?.value.orEmpty(),
            currentUser = userRepository?.currentUser?.value,
            localAvatarExists = fileExistsChecker,
        )
        return PlaybackCardItem(
            id = savedTap.id,
            filePath = savedTap.filePath,
            mediaType = savedTap.mediaType,
            metadata = base,
            senderAvatarUrl = avatarUrl,
            senderAvatarCacheKey = avatarCacheKey,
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
            localAvatarExists: (String) -> Boolean = { path -> File(path).isFile },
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
            val (avatarUrl, avatarCacheKey) = resolveAvatar(
                senderUid = merged.senderUid ?: tap.senderUid,
                senderName = merged.senderName,
                friends = friends,
                currentUser = currentUser,
                localAvatarExists = localAvatarExists,
            )
            return PlaybackCardItem(
                id = tap.id,
                filePath = tap.filePath,
                mediaType = tap.mediaType,
                metadata = merged,
                senderAvatarUrl = avatarUrl,
                senderAvatarCacheKey = avatarCacheKey,
            )
        }

        fun hydrateSavedTap(
            savedTap: SavedTap,
            friends: List<FlashUser> = emptyList(),
            currentUser: FlashUser? = null,
            localAvatarExists: (String) -> Boolean = { path -> File(path).isFile },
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
            val (avatarUrl, avatarCacheKey) = resolveAvatar(
                senderUid = merged.senderUid,
                senderName = merged.senderName,
                friends = friends,
                currentUser = currentUser,
                localAvatarExists = localAvatarExists,
            )
            return PlaybackCardItem(
                id = savedTap.id,
                filePath = savedTap.filePath,
                mediaType = savedTap.mediaType,
                metadata = merged,
                senderAvatarUrl = avatarUrl,
                senderAvatarCacheKey = avatarCacheKey,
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

        private fun resolveAvatar(
            senderUid: String?,
            senderName: String?,
            friends: List<FlashUser>,
            currentUser: FlashUser?,
            localAvatarExists: (String) -> Boolean = { path -> File(path).isFile },
        ): Pair<String?, String?> {
            val allUsers = (if (currentUser != null) friends + currentUser else friends).distinctBy { it.uid }
            val byUid = senderUid?.let { uid -> allUsers.firstOrNull { it.uid == uid } }
            val normalizedName = senderName.senderDisplayName()
            val matched = byUid ?: normalizedName?.let { name ->
                allUsers.filter { user ->
                    user.displayName.senderDisplayName().equals(name, ignoreCase = true)
                }.singleOrNull()
            }
            val localPath = matched?.localAvatarPath?.takeIf { path ->
                path.isNotBlank() && runCatching { localAvatarExists(path) }.getOrDefault(false)
            }
            val url = localPath ?: AvatarUrlSecurity.sanitizeRemoteAvatarUrl(matched?.avatarUrl)
            val cacheKey = if (url != null && matched != null) profileAvatarCacheKey(matched) else null
            return url to cacheKey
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
            persistenceScope: CoroutineScope? = null,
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
                    persistenceScope = persistenceScope,
                ) as T
            }
        }
    }
}
