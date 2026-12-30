package com.joeblau.flashpaper.feature.camera

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.joeblau.flashpaper.core.camera.CameraState
import com.joeblau.flashpaper.core.camera.CameraZoomCommand
import com.joeblau.flashpaper.core.camera.VideoCaptureController
import com.joeblau.flashpaper.core.camera.VideoRecordingResult
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.MAX_EDITOR_BITMAP_DIMENSION_PX
import com.joeblau.flashpaper.core.editor.areEditorBitmapDimensionsValid
import com.joeblau.flashpaper.core.editor.captureCanvasHeightPx
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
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
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.ReachabilityMonitor
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.sensors.CaptureSensorCoordinator
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.LocationBackend
import com.joeblau.flashpaper.core.sensors.LocationFix
import com.joeblau.flashpaper.core.sensors.LocationGeocoder
import com.joeblau.flashpaper.core.sensors.LocationSensor
import com.joeblau.flashpaper.core.sensors.MotionBackend
import com.joeblau.flashpaper.core.sensors.MotionSensor
import com.joeblau.flashpaper.core.sensors.SensorAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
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
class Pack7CameraInvariantsTest {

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

    // -------------------------------------------------------------------------
    // F032: Sensor preferences single source of truth & serialized writes
    // -------------------------------------------------------------------------

    @Test
    fun f032_slowGpsRefreshCannotOverwriteGlobalLocationPauseOrLeakCoordinates() = runTest(testDispatcher) {
        val nowMs = 1_750_000_000_000L
        val dataStore = SerializedInMemoryDataStore()
        val sensorStore = GroupCapturePreferencesStore(dataStore)
        val group = sampleGroup("g1")

        // Pre-enable Location for Group A with consent & unpaused.
        sensorStore.setGlobalSharing("user-1", SensorSetting.LOCATION, enabled = true)
        sensorStore.setEnabled("user-1", group.id, SensorSetting.LOCATION, enabled = true)

        val gpsStarted = CompletableDeferred<Unit>()
        val gpsRelease = CompletableDeferred<Unit>()
        val sfFix = LocationFix(37.7749, -122.4194, horizontalAccuracyMeters = 8f, timestampEpochMs = nowMs)
        val locationSensor = LocationSensor(
            backend = object : LocationBackend {
                override fun hasLocationPermission(): Boolean = true
                override fun hasFineLocationPermission(): Boolean = true
                override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix {
                    gpsStarted.complete(Unit)
                    gpsRelease.await()
                    return sfFix
                }

                override suspend fun getLastKnownLocation(): LocationFix? = null
            },
            geocoder = object : LocationGeocoder {
                override suspend fun reverseGeocode(latitude: Double, longitude: Double): String = "San Francisco, CA"
            },
            clockMs = { nowMs },
        )
        val motionSensor = MotionSensor(StubMotionBackend())
        val coordinator = CaptureSensorCoordinator(sensorStore, motionSensor, locationSensor, clockMs = { nowMs })

        val prefsRepo = MutableAppPreferencesRepository(
            GlobalSensorPauses(hasLocationConsent = true, locationPaused = false),
        )
        val messages = RecordingMessageRepository()
        val groupsRepo = MutableGroupRepository(listOf(group))
        val vm = createViewModel(
            scope = this,
            groups = groupsRepo,
            messages = messages,
            prefsRepo = prefsRepo,
            sensorStore = sensorStore,
            sensorCoordinator = coordinator,
            motionSensor = motionSensor,
            locationSensor = locationSensor,
            epochClockMs = { nowMs },
        )
        try {
            vm.onCameraForegroundChanged(true)
            runCurrent()
            gpsStarted.await()

            // User opens Menu -> Sensors and pauses Location globally while GPS is still in flight.
            vm.onCameraForegroundChanged(false)
            sensorStore.setGlobalSharing("user-1", SensorSetting.LOCATION, enabled = false)
            prefsRepo.updateGlobalSensorPauses { it.copy(locationPaused = true) }
            runCurrent()

            // User closes Menu and returns to Camera; slow GPS completes now.
            vm.onCameraForegroundChanged(true)
            gpsRelease.complete(Unit)
            runCurrent()

            assertTrue(
                "Global location pause must remain true after superseded GPS completes",
                vm.uiState.value.sensorPreferences.globalPauses.locationPaused,
            )

            // Capture a photo and advance past cancel-send countdown -> sent metadata MUST omit GPS/placeName.
            vm.capturePhotoWithCaptureBlock(group = group, reduceMotion = true) { raw ->
                raw.writeBytes(byteArrayOf(1, 2, 3))
                Result.success(raw)
            }
            advanceTimeBy(Constants.CANCEL_SEND_DURATION_MS + 100L)
            runCurrent()

            assertEquals(1, messages.sentMetadata.size)
            val sent = messages.sentMetadata.single()
            assertNull("Paused Location must NEVER embed latitude", sent.latitude)
            assertNull("Paused Location must NEVER embed longitude", sent.longitude)
            assertNull("Paused Location must NEVER embed placeName", sent.placeName)
        } finally {
            vm.onCameraForegroundChanged(false)
            clearAllViewModels()
        }
    }

    @Test
    fun f032_rapidConcurrentGroupTogglesCommitBothAndNeverRevertInMemoryState() = runTest(testDispatcher) {
        val dataStore = SerializedInMemoryDataStore()
        val sensorStore = GroupCapturePreferencesStore(dataStore)
        val group = sampleGroup("g1")
        sensorStore.setGlobalSharing("user-1", SensorSetting.LOCATION, enabled = true)
        sensorStore.setGlobalSharing("user-1", SensorSetting.MOTION, enabled = true)
        sensorStore.setEnabled("user-1", group.id, SensorSetting.LOCATION, enabled = true)

        val prefsRepo = MutableAppPreferencesRepository(
            GlobalSensorPauses(
                hasLocationConsent = true,
                hasMotionConsent = true,
                locationPaused = false,
                motionPaused = false,
            ),
        )
        val groupsRepo = MutableGroupRepository(listOf(group))
        val vm = createViewModel(
            scope = this,
            groups = groupsRepo,
            prefsRepo = prefsRepo,
            sensorStore = sensorStore,
        )
        runCurrent()
        assertTrue(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        // Gate the first DataStore edit so both toggles overlap in flight.
        val firstEditGate = CompletableDeferred<Unit>()
        dataStore.nextEditHold = firstEditGate

        // Toggle 1: LOCATION OFF; Toggle 2: MOTION ON immediately before Toggle 1 commits.
        vm.onSensorControlTapped(SensorSetting.LOCATION, group)
        vm.onSensorControlTapped(SensorSetting.MOTION, group)
        runCurrent()

        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
        assertTrue(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))

        firstEditGate.complete(Unit)
        advanceUntilIdle()

        // Both persisted DataStore and in-memory uiState MUST agree on {LOCATION=false, MOTION=true}.
        val persisted = sensorStore.read("user-1")
        assertFalse(persisted.isEnabled(group.id, SensorSetting.LOCATION))
        assertTrue(persisted.isEnabled(group.id, SensorSetting.MOTION))
        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
        assertTrue(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.MOTION))
        clearAllViewModels()
    }

    // -------------------------------------------------------------------------
    // F033: Single-use PendingSensorEnable cleared on denial, dismiss & pause
    // -------------------------------------------------------------------------

    @Test
    fun f033_deniedLocationPromptDoesNotSilentlyActivateWhenPermissionGrantedLaterForWeather() = runTest(testDispatcher) {
        var locationAccess = SensorAccess.NOT_DETERMINED
        val accessProvider = object : SensorAccessProvider {
            override fun accessFor(setting: SensorSetting): SensorAccess = when (setting) {
                SensorSetting.LOCK -> SensorAccess.AUTHORIZED
                SensorSetting.LOCATION, SensorSetting.WEATHER -> locationAccess
                SensorSetting.MOTION -> SensorAccess.AUTHORIZED
            }

            override fun isMotionHardwareAvailable(): Boolean = true
        }
        val group = sampleGroup("g1")
        val prefsRepo = MutableAppPreferencesRepository(GlobalSensorPauses())
        val vm = createViewModel(
            scope = this,
            groups = MutableGroupRepository(listOf(group)),
            prefsRepo = prefsRepo,
            sensorAccessProvider = accessProvider,
        )
        runCurrent()

        // 1. User opens GroupSensorsSheet, taps Map Location, confirms consent -> OS prompt requested.
        vm.openSensorsSheet()
        vm.onSensorControlTapped(SensorSetting.LOCATION, group)
        vm.confirmSensorConsent()
        runCurrent()
        assertEquals(
            CameraTransientEffect.RequestSensorPermission(SensorSetting.LOCATION),
            withTimeoutOrNull(1_000L) { vm.effects.first() },
        )

        // 2. User denies OS prompt ("Don't allow") -> pending enable MUST be cleared immediately.
        locationAccess = SensorAccess.DENIED
        vm.onPermissionResultChanged()
        runCurrent()
        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))

        // 3. Later, user enables Weather in Menu -> Sensors, granting OS location permission.
        locationAccess = SensorAccess.AUTHORIZED
        vm.onPermissionResultChanged()
        runCurrent()

        assertFalse(
            "Group Map Location must NEVER silently activate after an earlier denied prompt",
            vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION),
        )
        clearAllViewModels()
    }

    @Test
    fun f033_dismissingSensorsSheetOrGlobalPauseClearsPendingSensorEnable() = runTest(testDispatcher) {
        var access = SensorAccess.DENIED
        val accessProvider = object : SensorAccessProvider {
            override fun accessFor(setting: SensorSetting): SensorAccess =
                if (setting == SensorSetting.LOCK) SensorAccess.AUTHORIZED else access

            override fun isMotionHardwareAvailable(): Boolean = true
        }
        val group = sampleGroup("g1")
        val prefsRepo = MutableAppPreferencesRepository(GlobalSensorPauses(hasLocationConsent = true))
        val vm = createViewModel(
            scope = this,
            groups = MutableGroupRepository(listOf(group)),
            prefsRepo = prefsRepo,
            sensorAccessProvider = accessProvider,
        )
        runCurrent()

        // Dismissing sensors sheet clears pending enable.
        vm.openSensorsSheet()
        vm.onSensorControlTapped(SensorSetting.LOCATION, group)
        runCurrent()
        assertEquals(
            CameraTransientEffect.OpenAppSettings,
            withTimeoutOrNull(1_000L) { vm.effects.first() },
        )
        vm.dismissSensorsSheet()
        access = SensorAccess.AUTHORIZED
        vm.onPermissionResultChanged()
        runCurrent()
        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))

        // Globally pausing Location while pending also clears pending enable.
        access = SensorAccess.DENIED
        vm.onSensorControlTapped(SensorSetting.LOCATION, group)
        runCurrent()
        prefsRepo.updateGlobalSensorPauses { it.copy(locationPaused = true) }
        runCurrent()
        access = SensorAccess.AUTHORIZED
        vm.onPermissionResultChanged()
        runCurrent()
        assertFalse(vm.uiState.value.sensorPreferences.isEnabled(group.id, SensorSetting.LOCATION))
        clearAllViewModels()
    }

    // -------------------------------------------------------------------------
    // F135: Offscreen watermark dimensions always satisfy EditorBitmap bounds
    // -------------------------------------------------------------------------

    @Test
    fun f135_computeOffscreenWatermarkSizeAlwaysSatisfiesEditorBitmapBounds() {
        val viewports = listOf(
            1080 to 1920,
            540 to 960,
            1080 to 460,  // Split-screen wide phone
            2208 to 596,  // Unfolded foldable landscape
            2560 to 200,  // Wide tablet landscape
            400 to 1600,  // Narrow split-screen
            8000 to 6000, // Oversized surface
            0 to 0,       // Invalid fallback
        )
        for ((w, h) in viewports) {
            val (safeW, safeH) = CameraViewModel.computeOffscreenWatermarkSize(w, h)
            assertTrue(
                "Viewport ${w}x${h} produced invalid watermark size ${safeW}x${safeH}",
                areEditorBitmapDimensionsValid(safeW, safeH),
            )
            assertTrue(
                "Viewport ${w}x${h} can't cover the saved frame at ${safeW}x${safeH}",
                captureCanvasHeightPx(safeW, safeH) <= MAX_EDITOR_BITMAP_DIMENSION_PX + 1,
            )
        }
    }

    // -------------------------------------------------------------------------
    // F156: Soft denial / expired one-time grant re-prompts natively
    // -------------------------------------------------------------------------

    @Test
    fun f156_showRationaleAllowsNativeRepromptInsteadOfForcingSettings() {
        assertEquals(
            SensorAccess.NOT_DETERMINED,
            accessWithoutGrantedPermission(hasRequestedBefore = false, showRationale = false),
        )
        assertEquals(
            SensorAccess.NOT_DETERMINED,
            accessWithoutGrantedPermission(hasRequestedBefore = true, showRationale = true),
        )
        assertEquals(
            SensorAccess.DENIED,
            accessWithoutGrantedPermission(hasRequestedBefore = true, showRationale = false),
        )
    }

    // -------------------------------------------------------------------------
    // F247: Stopping deferred video before hardware capture preserves edits/soundtrack
    // -------------------------------------------------------------------------

    @Test
    fun f247_stopVideoRecordingBeforeCaptureStartsPreservesEditsSoundtrackAndEmitsNoFlashOrCountdown() =
        runTest(testDispatcher) {
            val haptics = RecordingHapticsEngine()
            val group = sampleGroup("g1")
            val vm = createViewModel(scope = this, haptics = haptics)
            val controller = DeferredFakeVideoController()
            // Do NOT runCurrent() yet so outboxDirectoryReady is still false.
            vm.updateCaptionText("Preserve my caption")
            vm.addDrawingStroke(
                InkStroke(
                    points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.8f, 0.8f)),
                    colorArgb = 0xFFFFFFFFL,
                    widthDp = 6f,
                ),
            )
            vm.toggleMusicSync(true)
            vm.onCameraForegroundChanged(true)
            haptics.clear()

            assertTrue(vm.startVideoRecording(group, controller, 1080, 1920, 390f, reduceMotion = true))
            assertTrue(vm.uiState.value.isRecordingVideo)

            // Release hold before ensureOutboxDirectory() finishes.
            vm.stopVideoRecording(controller, groupId = group.id)
            assertFalse(vm.uiState.value.isRecordingVideo)
            assertNull(vm.uiState.value.recordingGroupId)
            assertEquals("Preserve my caption", vm.uiState.value.editState.text.text)
            assertFalse("Drawing strokes must be preserved", vm.uiState.value.editState.drawing.isEmpty)
            assertTrue("Music sync state must be preserved", vm.uiState.value.editState.musicSyncEnabled)
            assertNull(vm.uiState.value.cancelSendWindow)
            assertFalse(HapticCue.RECORDING_STOPPED in haptics.playedCues)
            assertNull(withTimeoutOrNull(100L) { vm.effects.first() })

            runCurrent()
            assertEquals(0, controller.startCalls)
            vm.onCameraForegroundChanged(false)
            clearAllViewModels()
        }

    // -------------------------------------------------------------------------
    // F248: Stale recording finalization failure never clears newer recording UI
    // -------------------------------------------------------------------------

    @Test
    fun f248_staleFinalizationFailureCannotClearNewerActiveRecordingUiState() = runTest(testDispatcher) {
        val groupA = sampleGroup("gA")
        val groupB = sampleGroup("gB")
        val vm = createViewModel(scope = this)
        val controllerA = DeferredFakeVideoController()
        val controllerB = DeferredFakeVideoController()
        try {
            vm.onCameraForegroundChanged(true)
            runCurrent()

            // Start & stop S1 on controllerA; keep S1's finalization callback pending.
            assertTrue(vm.startVideoRecording(groupA, controllerA, 1080, 1920, 390f, reduceMotion = true))
            vm.stopVideoRecording(controllerA, groupId = groupA.id)
            assertFalse(vm.uiState.value.isRecordingVideo)

            // Start S2 on controllerB (simulating camera rebind after Playback round-trip).
            assertTrue(vm.startVideoRecording(groupB, controllerB, 1080, 1920, 390f, reduceMotion = true))
            assertTrue(vm.uiState.value.isRecordingVideo)
            assertEquals(groupB.id, vm.uiState.value.recordingGroupId)
            assertEquals(CameraInteractionMode.Recording(groupB.id), vm.uiState.value.interactionMode)

            // Delayed finalization failure from S1 arrives while S2 is actively recording!
            controllerA.completeFailure()
            runCurrent()

            assertTrue("Newer recording S2 must remain isRecordingVideo == true", vm.uiState.value.isRecordingVideo)
            assertEquals("Newer recordingGroupId must stay groupB", groupB.id, vm.uiState.value.recordingGroupId)
            assertEquals(CameraInteractionMode.Recording(groupB.id), vm.uiState.value.interactionMode)
        } finally {
            vm.onCameraForegroundChanged(false)
            clearAllViewModels()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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
        groups: GroupRepository = MutableGroupRepository(emptyList()),
        messages: MessageRepository = RecordingMessageRepository(),
        prefsRepo: AppPreferencesRepository = MutableAppPreferencesRepository(),
        haptics: RecordingHapticsEngine = RecordingHapticsEngine(),
        sensorStore: GroupCapturePreferencesStore? = null,
        sensorCoordinator: CaptureSensorCoordinator? = null,
        motionSensor: MotionSensor? = null,
        locationSensor: LocationSensor? = null,
        sensorAccessProvider: SensorAccessProvider = AlwaysAuthorizedSensorAccessProvider,
        epochClockMs: () -> Long = { 1_750_000_000_000L + scope.testScheduler.currentTime },
    ): CameraViewModel {
        val store = ViewModelStore()
        activeStores += store
        val outboxDir = File(tempFolder.root, "outbox_${System.nanoTime()}")
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = CameraViewModel(
                groupRepository = groups,
                messageRepository = messages,
                userRepository = StubUserRepository(),
                appPreferencesRepository = prefsRepo,
                reachabilityMonitor = StubReachabilityMonitor(),
                haptics = haptics,
                sensorPreferencesStore = sensorStore,
                sensorCoordinator = sensorCoordinator,
                motionSensor = motionSensor,
                locationSensor = locationSensor,
                sensorAccessProvider = sensorAccessProvider,
                mediaProcessor = PassThroughCaptureMediaProcessor,
                tempDirectory = outboxDir,
                monotonicClockMs = { scope.testScheduler.currentTime },
                epochClockMs = epochClockMs,
                ioDispatcher = testDispatcher,
                initialAccountUid = "user-1",
                onAcquireSoundtrackLease = {},
                onReleaseSoundtrackLease = {},
            ) as T
        }
        return ViewModelProvider(store, factory)[CameraViewModel::class.java]
    }

    private class SerializedInMemoryDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        var nextEditHold: CompletableDeferred<Unit>? = null

        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val hold = nextEditHold?.also { nextEditHold = null }
            hold?.await()
            return mutex.withLock {
                val next = transform(state.value)
                state.value = next
                next
            }
        }
    }

    private class StubMotionBackend : MotionBackend {
        override fun isAvailable(): Boolean = true
        override fun hasPermission(): Boolean = true
        override fun startMonitoring(
            onTransition: (activityType: Int, transitionType: Int) -> Unit,
            onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
            onRegistrationResult: (Boolean) -> Unit,
        ) {
            onRegistrationResult(true)
        }

        override fun resolveCurrentActivity() = Unit
        override fun stopCurrentActivityResolution() = Unit
        override fun stopMonitoring() = Unit
    }

    private class DeferredFakeVideoController : VideoCaptureController {
        private val _state = MutableStateFlow(CameraState(isBound = true))
        override val state: StateFlow<CameraState> = _state.asStateFlow()
        var startCalls = 0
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
            pendingCallback = onFinalized
            _state.value = _state.value.copy(isRecording = true, recordingStartedAtMs = 100L)
            return true
        }

        override fun stopRecording() = Unit

        fun completeFailure() {
            _state.value = _state.value.copy(isRecording = false, recordingStartedAtMs = null)
            pendingCallback?.invoke(Result.failure(IOException("delayed failure")))
            pendingCallback = null
        }
    }

    private class MutableGroupRepository(initial: List<FlashGroup>) : GroupRepository {
        private val _groups = MutableStateFlow(initial)
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()
        private val _orderIds = MutableStateFlow<List<String>>(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = _orderIds.asStateFlow()
        override val orderedPages: Flow<List<List<FlashGroup>>> = combine(_groups, _orderIds) { g, o ->
            GroupPages.paginate(g, o)
        }
        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(_groups.value)
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun deleteGroup(groupId: String) = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String) = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String) = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) { _orderIds.value = orderIds }
        override suspend fun ensureShareUrl(groupId: String) = Result.success("https://flashpaper.joeblau.com/invite/$groupId")
        override suspend fun acceptInvitation(inviteUrl: String) = Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }

    private class RecordingMessageRepository : MessageRepository {
        val sentMetadata = mutableListOf<PlaybackMetadata>()
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        override val isDownloadingMedia: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(emptyList())
        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> {
            sentMetadata += metadata
            return Result.success(Unit)
        }

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }

    private class StubUserRepository : UserRepository {
        override val currentUser: StateFlow<FlashUser?> = MutableStateFlow(FlashUser(uid = "user-1", displayName = "Alex"))
        override val friends: StateFlow<List<FlashUser>> = MutableStateFlow(emptyList())
        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?) =
            Result.success(currentUser.value!!)
        override suspend fun refreshFriends() = Result.success(emptyList<FlashUser>())
    }

    private class MutableAppPreferencesRepository(
        initialPauses: GlobalSensorPauses = GlobalSensorPauses(),
    ) : AppPreferencesRepository {
        override val autoSaveEnabled = MutableStateFlow(false)
        override val visualizerEnabled = MutableStateFlow(false)
        override val onboardingCompleted = MutableStateFlow(true)
        override val musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
        private val _pauses = MutableStateFlow(initialPauses)
        override val globalSensorPauses: StateFlow<GlobalSensorPauses> = _pauses.asStateFlow()
        override suspend fun setAutoSave(enabled: Boolean) { autoSaveEnabled.value = enabled }
        override suspend fun setVisualizerEnabled(enabled: Boolean) { visualizerEnabled.value = enabled }
        override suspend fun setOnboardingCompleted(completed: Boolean) { onboardingCompleted.value = completed }
        override suspend fun setMusicProvider(provider: MusicProviderType) { musicProvider.value = provider }
        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) {
            _pauses.value = transform(_pauses.value)
        }
    }

    private class StubReachabilityMonitor : ReachabilityMonitor {
        override val isOnline: StateFlow<Boolean> = MutableStateFlow(true)
    }
}
