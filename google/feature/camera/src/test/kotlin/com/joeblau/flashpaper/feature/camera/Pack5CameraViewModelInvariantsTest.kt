package com.joeblau.flashpaper.feature.camera

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.joeblau.flashpaper.core.camera.CameraState
import com.joeblau.flashpaper.core.camera.CameraZoomCommand
import com.joeblau.flashpaper.core.camera.VideoCaptureController
import com.joeblau.flashpaper.core.camera.VideoRecordingResult
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.ReachabilityMonitor
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class Pack5CameraViewModelInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val activeStores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        activeStores.forEach { it.clear() }
        activeStores.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun f246DeletedOutboxDirectorySelfHealsOnSubsequentPhotoCapture() = runTest(testDispatcher) {
        val outboxDir = File(tempFolder.root, "outbox_uid_1")
        val group = sampleGroup("g1")
        val viewModel = createViewModel(scope = this, outboxDir = outboxDir)
        runCurrent()
        assertTrue(outboxDir.isDirectory)

        // Simulate failed account deletion wiping outbox directory while ViewModel stays alive.
        assertTrue(outboxDir.deleteRecursively())
        assertFalse(outboxDir.exists())

        var capturedParentExisted = false
        val sendId = viewModel.capturePhotoWithCaptureBlock(group = group) { rawFile ->
            capturedParentExisted = rawFile.parentFile?.isDirectory == true
            rawFile.writeBytes(byteArrayOf(1, 2, 3, 4))
            Result.success(rawFile)
        }
        assertNotNull(sendId)
        runCurrent()

        assertTrue("Deleted outbox dir must be recreated before capture", capturedParentExisted)
        assertTrue(outboxDir.isDirectory)
        assertNull(viewModel.uiState.value.statusToast)
        clearAllViewModels()
    }

    @Test
    fun f249RejectsNewRecordingDuringFinalizationAndReportsStartFailureAtMostOnce() = runTest(testDispatcher) {
        val haptics = RecordingHapticsEngine()
        val viewModel = createViewModel(scope = this, haptics = haptics)
        try {
            viewModel.onCameraForegroundChanged(true)
            runCurrent()

            val group = sampleGroup("g1")
            val fakeController = FakeVideoController()

            // Start recording A and stop it; CameraX keeps state.isRecording == true until async Finalize.
            assertTrue(viewModel.startVideoRecording(group, fakeController, 1080, 1920, 390f, reduceMotion = true))
            runCurrent()
            assertTrue(viewModel.uiState.value.isRecordingVideo)

            viewModel.stopVideoRecording(fakeController, groupId = group.id)
            runCurrent()
            assertFalse(viewModel.uiState.value.isRecordingVideo)
            assertTrue("Controller still finalizing prior recording", fakeController.state.value.isRecording)

            // Attempting a second recording while CameraX is still finalizing must be rejected cleanly.
            val startedDuringFinalize = viewModel.startVideoRecording(group, fakeController, 1080, 1920, 390f, reduceMotion = true)
            assertFalse(startedDuringFinalize)
            assertEquals(1, fakeController.startCalls)
            assertEquals(0, haptics.playedCues.count { it == HapticCue.ERROR })

            // Now complete finalization and test a start failure where controller BOTH calls onFinalized(failure) AND returns false.
            fakeController.finishFinalizationWithFailure()
            runCurrent()
            haptics.clear()

            fakeController.failNextStartSynchronously = true
            viewModel.startVideoRecording(group, fakeController, 1080, 1920, 390f, reduceMotion = true)
            runCurrent()
            assertFalse(viewModel.uiState.value.isRecordingVideo)
            assertEquals(
                "Start failure invoking onFinalized + returning false must fire ERROR haptic once, not twice",
                1,
                haptics.playedCues.count { it == HapticCue.ERROR },
            )
            assertEquals("Couldn’t record video.", viewModel.uiState.value.statusToast?.message)
        } finally {
            viewModel.onCameraForegroundChanged(false)
            clearAllViewModels()
        }
    }

    @Test
    fun f250EditorToolsAndSensorsSheetAreBlockedDuringVideoRecording() = runTest(testDispatcher) {
        val viewModel = createViewModel(scope = this)
        try {
            viewModel.onCameraForegroundChanged(true)
            runCurrent()

            // Idle -> SensorsSheet -> Idle works cleanly.
            viewModel.openSensorsSheet()
            assertTrue(viewModel.uiState.value.showSensorsSheet)
            assertEquals(CameraInteractionMode.SensorsSheet, viewModel.uiState.value.interactionMode)
            viewModel.dismissSensorsSheet()
            assertFalse(viewModel.uiState.value.showSensorsSheet)

            val fakeController = FakeVideoController()
            val group = sampleGroup("g1")
            assertTrue(viewModel.startVideoRecording(group, fakeController, 1080, 1920, 390f, reduceMotion = true))
            runCurrent()
            assertEquals(CameraInteractionMode.Recording(group.id), viewModel.uiState.value.interactionMode)

            // Attempting to open editor tools or sensors sheet mid-recording must be rejected.
            viewModel.openEditorTool(CameraEditorTool.DRAW)
            viewModel.openEditorTool(CameraEditorTool.TEXT)
            viewModel.openEditorTool(CameraEditorTool.MUSIC)
            viewModel.openSensorsSheet()

            assertEquals(CameraEditorTool.NONE, viewModel.uiState.value.editState.activeTool)
            assertFalse(viewModel.uiState.value.editState.isEditing)
            assertFalse(viewModel.uiState.value.showSensorsSheet)
            assertEquals(CameraInteractionMode.Recording(group.id), viewModel.uiState.value.interactionMode)
        } finally {
            viewModel.onCameraForegroundChanged(false)
            clearAllViewModels()
        }
    }

    @Test
    fun f251CancellingPendingSendCancelsInFlightPreparationAndSuppressesErrorToast() = runTest(testDispatcher) {
        val haptics = RecordingHapticsEngine()
        val enteredPrepare = CompletableDeferred<Unit>()
        var prepareCancelled = false

        val cancellableProcessor = object : CaptureMediaProcessor {
            override suspend fun decodePhotoThumbnail(file: File, reduceMotion: Boolean): Bitmap? = null
            override suspend fun decodeVideoThumbnail(file: File, durationMs: Long, reduceMotion: Boolean): Bitmap? = null
            override suspend fun renderWatermarkBitmap(
                editState: CameraEditState,
                previewWidthPx: Int,
                previewHeightPx: Int,
                referenceWidthDp: Float,
            ): Bitmap? = null

            override suspend fun preparePhotoForSend(
                rawPhotoFile: File,
                outputFile: File,
                editState: CameraEditState,
                hasWatermark: Boolean,
                previewWidthPx: Int,
                previewHeightPx: Int,
                previewWidthDp: Float,
                metadata: PlaybackMetadata,
            ): Result<File> {
                enteredPrepare.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    prepareCancelled = true
                    throw cancelled
                }
            }

            override suspend fun prepareVideoForSend(
                rawVideoFile: File,
                outputFile: File,
                editState: CameraEditState,
                hasWatermark: Boolean,
                previewWidthPx: Int,
                previewHeightPx: Int,
                previewWidthDp: Float,
                metadata: PlaybackMetadata,
                musicTrack: MusicTrack?,
                soundtrack: VideoSoundtrack?,
            ): Result<File> = Result.success(outputFile)
        }

        val limiter = CaptureMediaProcessingLimiter(maxConcurrent = 1)
        val viewModel = createViewModel(
            scope = this,
            haptics = haptics,
            mediaProcessor = cancellableProcessor,
            mediaProcessingLimiter = limiter,
        )
        runCurrent()

        val group = sampleGroup("g1")
        viewModel.capturePhotoWithCaptureBlock(group = group, reduceMotion = true) { rawFile ->
            rawFile.writeBytes(byteArrayOf(1, 2, 3))
            Result.success(rawFile)
        }
        runCurrent()
        enteredPrepare.await()

        // User taps Cancel Send -> must cancel in-flight preparation coroutine immediately,
        // freeing the mediaProcessingLimiter permit and firing NO error toast or ERROR haptic.
        assertTrue(viewModel.cancelLatestSend())
        runCurrent()

        assertTrue("In-flight media preparation job must be cancelled immediately", prepareCancelled)
        assertNull(viewModel.uiState.value.statusToast)
        assertEquals(0, haptics.playedCues.count { it == HapticCue.ERROR })

        // Limiter permit must be immediately available for subsequent work.
        var acquiredPermit = false
        limiter.withPermit { acquiredPermit = true }
        assertTrue(acquiredPermit)

        advanceTimeBy(5_000L)
        advanceUntilIdle()
        clearAllViewModels()
    }

    private fun clearAllViewModels() {
        activeStores.forEach { it.clear() }
        activeStores.clear()
    }

    private fun sampleGroup(id: String): FlashGroup = FlashGroup(
        id = id,
        name = "Group $id",
        ownerUid = "user-1",
        isOwned = true,
        members = emptyList(),
    )

    private fun createViewModel(
        scope: TestScope,
        outboxDir: File = File(tempFolder.root, "outbox_${System.nanoTime()}"),
        haptics: RecordingHapticsEngine = RecordingHapticsEngine(),
        mediaProcessor: CaptureMediaProcessor = PassThroughCaptureMediaProcessor,
        mediaProcessingLimiter: CaptureMediaProcessingLimiter = CaptureMediaProcessingLimiter(),
    ): CameraViewModel {
        val store = ViewModelStore()
        activeStores += store
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = CameraViewModel(
                groupRepository = StubGroupRepository(),
                messageRepository = StubMessageRepository(),
                userRepository = StubUserRepository(),
                appPreferencesRepository = StubAppPreferencesRepository(),
                reachabilityMonitor = StubReachabilityMonitor(),
                haptics = haptics,
                mediaProcessor = mediaProcessor,
                mediaProcessingLimiter = mediaProcessingLimiter,
                tempDirectory = outboxDir,
                monotonicClockMs = { scope.testScheduler.currentTime },
                epochClockMs = { 1_750_000_000_000L + scope.testScheduler.currentTime },
                ioDispatcher = testDispatcher,
                initialAccountUid = "user-1",
            ) as T
        }
        return ViewModelProvider(store, factory)[CameraViewModel::class.java]
    }

    private class FakeVideoController : VideoCaptureController {
        private val _state = MutableStateFlow(CameraState(isBound = true))
        override val state: StateFlow<CameraState> = _state.asStateFlow()

        var startCalls = 0
        var failNextStartSynchronously = false
        private var pendingCallback: ((Result<VideoRecordingResult>) -> Unit)? = null

        override fun handleZoomCommand(command: CameraZoomCommand) = Unit
        override fun primeRecording(touchDownRealtimeMs: Long) = Unit
        override fun discardPrimedRecording() = Unit

        override fun startRecording(
            outputFile: File,
            withAudio: Boolean,
            resetZoomOnStopAnimated: Boolean,
            onWarningTick: ((Long) -> Unit)?,
            onFinalized: (Result<VideoRecordingResult>) -> Unit,
        ): Boolean {
            startCalls += 1
            if (failNextStartSynchronously) {
                failNextStartSynchronously = false
                onFinalized(Result.failure(IllegalStateException("encoder failed")))
                return false
            }
            pendingCallback = onFinalized
            _state.value = _state.value.copy(isRecording = true, recordingStartedAtMs = 100L)
            return true
        }

        override fun stopRecording() {
            // Simulate CameraX keeping state.isRecording == true until async VideoRecordEvent.Finalize arrives.
        }

        fun finishFinalizationWithFailure() {
            _state.value = _state.value.copy(isRecording = false, recordingStartedAtMs = null)
            pendingCallback?.invoke(Result.failure(IOException("finalization failed")))
            pendingCallback = null
        }
    }

    private class StubGroupRepository : GroupRepository {
        private val _groups = MutableStateFlow<List<FlashGroup>>(emptyList())
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()
        private val _orderIds = MutableStateFlow<List<String>>(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = _orderIds.asStateFlow()
        override val orderedPages: Flow<List<List<FlashGroup>>> = combine(_groups, _orderIds) { g, o ->
            GroupPages.paginate(g, o)
        }
        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(_groups.value)
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) { _orderIds.value = orderIds }
        override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.success("https://flashpaper.joeblau.com/invite/$groupId")
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = Result.failure(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }

    private class StubMessageRepository : MessageRepository {
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        override val isDownloadingMedia: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(emptyList())
        override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata): Result<Unit> =
            Result.success(Unit)
        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }

    private class StubUserRepository : UserRepository {
        override val currentUser: StateFlow<FlashUser?> = MutableStateFlow(FlashUser(uid = "user-1", displayName = "Alex"))
        override val friends: StateFlow<List<FlashUser>> = MutableStateFlow(emptyList())
        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.success(currentUser.value!!)
        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
    }

    private class StubAppPreferencesRepository : AppPreferencesRepository {
        override val autoSaveEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val visualizerEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val onboardingCompleted: StateFlow<Boolean> = MutableStateFlow(true)
        override val musicProvider: StateFlow<MusicProviderType> = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val globalSensorPauses: StateFlow<GlobalSensorPauses> = MutableStateFlow(GlobalSensorPauses())
        override suspend fun setAutoSave(enabled: Boolean) = Unit
        override suspend fun setVisualizerEnabled(enabled: Boolean) = Unit
        override suspend fun setOnboardingCompleted(completed: Boolean) = Unit
        override suspend fun setMusicProvider(provider: MusicProviderType) = Unit
        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) = Unit
    }

    private class StubReachabilityMonitor : ReachabilityMonitor {
        override val isOnline: StateFlow<Boolean> = MutableStateFlow(true)
    }
}
