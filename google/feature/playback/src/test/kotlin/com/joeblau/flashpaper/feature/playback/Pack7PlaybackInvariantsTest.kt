package com.joeblau.flashpaper.feature.playback

import com.google.android.gms.maps.model.LatLng
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTapRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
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
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class Pack7PlaybackInvariantsTest {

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
    // F044: Ephemeral inbox consumption gated on hydrated & displayed activeCard
    // -------------------------------------------------------------------------

    @Test
    fun f044_initialEntryBackPressBeforeHydrationDoesNotConsumeUnreadTap() = runTest(testDispatcher) {
        val io = ManualIoDispatcher()
        val tap1 = sampleTap("t1")
        val tap2 = sampleTap("t2")
        val repo = RecordingMessageRepository(listOf(tap2, tap1)) // newest-first

        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> PlaybackMetadata(senderName = "Alice", capturedAtEpochMs = 1_000L) },
            ioDispatcher = io,
        )

        // Inbox mode starts loading until the first snapshot hydrates so EmptyDataView does not flash.
        assertTrue(vm.uiState.value.isLoading)
        assertNull(vm.uiState.value.activeCard)

        // Allow file-exists check to run (which enqueues t1 into sessionQueue.activeTap) but hold metadata hydration!
        runCurrent()
        assertTrue(io.runOne()) // fileExistsChecker batch
        runCurrent()
        assertNull("t1 is still hydrating on IO", vm.uiState.value.activeCard)

        // User presses Back before t1 ever renders -> MUST NOT consume t1!
        vm.onBackPressed()
        io.drainAll()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.shouldExitSession)
        assertTrue("Unread tap1 must never be consumed before rendering", repo.consumedIds.isEmpty())
    }

    @Test
    fun f044_emptyInboxTransitionsFromLoadingToEmptyStateCleanly() = runTest(testDispatcher) {
        val repo = RecordingMessageRepository(emptyList())
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            ioDispatcher = testDispatcher,
        )
        assertTrue(vm.uiState.value.isLoading)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isLoading)
        assertNull(vm.uiState.value.activeCard)
    }

    @Test
    fun f044_fastSwipeOntoUncachedTapDoesNotConsumeUnrenderedTapOnBackOrRepeatSwipe() = runTest(testDispatcher) {
        val io = ManualIoDispatcher()
        val tap1 = sampleTap("t1")
        val tap2 = sampleTap("t2")
        val tap3 = sampleTap("t3")
        val repo = RecordingMessageRepository(listOf(tap3, tap2, tap1))

        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> PlaybackMetadata(senderName = "Alice", capturedAtEpochMs = 1_000L) },
            ioDispatcher = io,
        )

        // Hop 1: fileExists check; Hop 2: resolveInboxCard(t1) -> activeCard publishes BEFORE t2 hydrates!
        runCurrent()
        assertTrue(io.runOne())
        runCurrent()
        assertTrue(io.runOne())
        runCurrent()
        assertEquals("t1 must publish before preview t2 hydrates", "t1", vm.uiState.value.activeCard?.id)
        assertNull("t2 has not finished hydrating yet", vm.uiState.value.previewCard)

        // Hop 3: resolveInboxCard(t2) -> previewCard becomes cached.
        assertTrue(io.runOne())
        runCurrent()
        assertEquals("t2", vm.uiState.value.previewCard?.id)

        // Swipe t1 away -> t2 promotes from cache immediately; hold IO so t3 preview hasn't hydrated yet!
        vm.onCardSwipedAway()
        assertEquals(listOf("t1"), repo.consumedIds)
        assertEquals("t2", vm.uiState.value.activeCard?.id)

        // Rapidly swipe t2 away before t3 hydrates!
        vm.onCardSwipedAway()
        assertEquals(listOf("t1", "t2"), repo.consumedIds)
        assertNull("activeCard must be cleared while uncached t3 hydrates", vm.uiState.value.activeCard)
        assertTrue(vm.uiState.value.isLoading)

        // Extra swipe callback while loading must be ignored without consuming t3.
        vm.onCardSwipedAway()
        assertEquals(listOf("t1", "t2"), repo.consumedIds)

        // Pressing Back while t3 is still hydrating must exit without consuming t3!
        vm.onBackPressed()
        io.drainAll()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.shouldExitSession)
        assertEquals("t3 was never displayed and must remain unconsumed", listOf("t1", "t2"), repo.consumedIds)
    }

    // -------------------------------------------------------------------------
    // F127: Cancellation-safe discrete Google Maps transitions & framing key
    // -------------------------------------------------------------------------

    @Test
    fun f127_cancellingInFlightAnimationRethrowsCancellationAndNeverSnapsViaMove() = runTest(testDispatcher) {
        val animateEntered = CompletableDeferred<Unit>()
        val animateBlocker = CompletableDeferred<Unit>()
        var moveCalls = 0
        var observedCalls = 0

        val job = async {
            val completed = executeDiscretePlaybackCameraTransition(
                reduceMotion = false,
                move = { moveCalls += 1 },
                animate = {
                    animateEntered.complete(Unit)
                    animateBlocker.await()
                },
            )
            if (completed) {
                observedCalls += 1
            }
        }

        runCurrent()
        animateEntered.await()
        job.cancel()

        var threwCancellation = false
        try {
            job.await()
        } catch (_: CancellationException) {
            threwCancellation = true
        }

        assertTrue("CancellationException must be rethrown", threwCancellation)
        assertEquals("Cancelled animation must NEVER invoke move() fallback", 0, moveCalls)
        assertEquals("Cancelled animation must NEVER invoke onCameraObserved()", 0, observedCalls)

        // Non-cancellation SDK failure still falls back to move() and returns true.
        val fallbackCompleted = executeDiscretePlaybackCameraTransition(
            reduceMotion = false,
            move = { moveCalls += 1 },
            animate = { throw IOException("transient maps failure") },
        )
        assertTrue(fallbackCompleted)
        assertEquals(1, moveCalls)
    }

    @Test
    fun f127_viewerLatLngKeyIsNullInSenderOnlyFramingAndRapid2d3dKeepsTiltEnabled() {
        val viewer = LatLng(37.78, -122.42)
        assertNull(effectiveViewerLatLngForCameraKey(MapCameraFraming.SENDER_ONLY, viewer))
        assertEquals(viewer, effectiveViewerLatLngForCameraKey(MapCameraFraming.BOTH_LOCATIONS, viewer))

        // Rapid 2D -> 3D state transitions never disable 3D when interrupted 0° pose is not fed to reflectCameraLimit.
        val state3d = PlaybackMapControlState().toggle3d()
        assertTrue(state3d.is3dEnabled)
        assertTrue(state3d.isTiltEnabled)
        val state2d = state3d.toggle3d()
        val backTo3d = state2d.toggle3d()
        assertTrue(backTo3d.is3dEnabled)
        assertTrue(backTo3d.isTiltEnabled)
        assertEquals(PlaybackMapControlState.DEFAULT_TILT_DEGREES, backTo3d.effectivePitchDegrees, 0.01f)
    }

    // -------------------------------------------------------------------------
    // F221: Synchronous isHearted reset on Inbox transitions & favorite serialization
    // -------------------------------------------------------------------------

    @Test
    fun f221_swipingFromHeartedCardResetsIsHeartedImmediatelyBeforeContainsCompletes() = runTest(testDispatcher) {
        val tap1 = sampleTap("t1")
        val tap2 = sampleTap("t2")
        val repo = RecordingMessageRepository(listOf(tap2, tap1))
        val containsGate = CompletableDeferred<Unit>()
        var blockContainsForCard2 = false
        val savedRepo = RecordingSavedTapRepository(
            onContains = { file ->
                if (blockContainsForCard2 && file.name.contains("t2")) {
                    containsGate.await()
                }
                false
            },
        )

        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            savedTapRepository = savedRepo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> PlaybackMetadata(senderName = "Alice", capturedAtEpochMs = 1_000L) },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()
        assertEquals("t1", vm.uiState.value.activeCard?.id)

        // Heart Card 1 -> isHearted becomes true.
        vm.onToggleHeart()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isHearted)
        assertEquals(listOf(tap1.filePath), savedRepo.savedPaths)

        // Block contains() for Card 2, then swipe to Card 2.
        blockContainsForCard2 = true
        vm.onCardSwipedAway()
        assertEquals("t2", vm.uiState.value.activeCard?.id)
        assertFalse("isHearted MUST reset to false synchronously on card change", vm.uiState.value.isHearted)

        // Immediately tap Heart while favoriteCheckJob is still blocked -> MUST call save(), NOT remove()!
        vm.onToggleHeart()
        runCurrent()
        assertTrue(vm.uiState.value.isHearted)
        assertEquals(listOf(tap1.filePath, tap2.filePath), savedRepo.savedPaths)
        assertTrue("Must not call remove() on unhearted Card 2", savedRepo.removedPaths.isEmpty())

        // Releasing stale favoriteCheckJob (returning false) MUST NOT overwrite isHearted back to false!
        containsGate.complete(Unit)
        advanceUntilIdle()
        assertTrue("Stale favoriteCheckJob must never overwrite user's Heart save", vm.uiState.value.isHearted)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun sampleTap(id: String): InboxTap = InboxTap(
        id = id,
        filePath = "/tmp/flashpaper_pack7_$id.jpg",
        mediaType = CaptureMediaType.PHOTO,
        groupId = "g1",
        senderUid = "alice",
        receivedAtEpochMs = 1_000L,
    )

    private class ManualIoDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runOne(): Boolean {
            val next = queue.pollFirst() ?: return false
            next.run()
            return true
        }

        fun drainAll() {
            while (queue.isNotEmpty()) {
                queue.pollFirst()?.run()
            }
        }
    }

    private class RecordingMessageRepository(initial: List<InboxTap>) : MessageRepository {
        val consumedIds = mutableListOf<String>()
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(initial).asStateFlow()
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(inboxTaps.value)
        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
            consumedIds += tapId
            return Result.success(Unit)
        }

        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }

    private class RecordingSavedTapRepository(
        private val onContains: suspend (File) -> Boolean = { false },
    ) : SavedTapRepository {
        val savedPaths = mutableListOf<String>()
        val removedPaths = mutableListOf<String>()

        override suspend fun save(source: File): Result<File> {
            savedPaths += source.path
            return Result.success(source)
        }

        override suspend fun contains(source: File): Boolean = onContains(source)

        override suspend fun remove(source: File): Result<Unit> {
            removedPaths += source.path
            return Result.success(Unit)
        }

        override suspend fun removeAll(sources: List<File>): Result<Unit> {
            sources.forEach { removedPaths += it.path }
            return Result.success(Unit)
        }

        override suspend fun listItems(): Result<List<File>> = Result.success(emptyList())
    }
}
