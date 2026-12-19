package com.joeblau.flashpaper.feature.menu

import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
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
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import com.joeblau.flashpaper.core.music.InMemoryMusicPreferenceStore
import com.joeblau.flashpaper.core.music.SpotifyError
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferences
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSettingsMetadata
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MenuAndSettingsTest {

    // =========================================================================
    // 1. Reset Keys Exact Case-Sensitive Validation & Haptics (#60)
    // =========================================================================

    @Test
    fun resetKeysValidator_requiresExactCaseSensitiveKeyword() {
        assertTrue(ResetKeysValidator.isExactMatch("RESET KEYS"))
        assertEquals(Constants.CONFIRM_RESET_KEYS_KEYWORD, ResetKeysValidator.CONFIRMATION_KEYWORD)

        assertFalse(ResetKeysValidator.isExactMatch(""))
        assertFalse(ResetKeysValidator.isExactMatch("reset keys"))
        assertFalse(ResetKeysValidator.isExactMatch("Reset Keys"))
        assertFalse(ResetKeysValidator.isExactMatch("RESET KEY"))
        assertFalse(ResetKeysValidator.isExactMatch("RESET"))
        assertFalse(ResetKeysValidator.isExactMatch("RESET KEYS "))
        assertFalse(ResetKeysValidator.isExactMatch(" RESET KEYS"))
        assertFalse(ResetKeysValidator.isExactMatch("RESET  KEYS"))
    }

    @Test
    fun resetKeysController_rejectsNonMatchingInputWithoutResettingOrPlayingHaptics() = runTest {
        val haptics = RecordingHapticsEngine()
        val pki = FakePkiRepository()
        val controller = ResetKeysController(pkiRepository = pki, haptics = haptics)

        controller.onConfirmationInputChanged("reset keys")
        assertFalse(controller.uiState.value.isConfirmed)
        assertFalse(controller.uiState.value.canSubmit)

        val result = controller.confirmReset()
        assertTrue(result.isFailure)
        assertEquals(0, pki.resetCallCount)
        assertTrue(haptics.playedCues.isEmpty())
    }

    @Test
    fun resetKeysController_exactKeyword_playsWarningThenSuccessAndResetsPki() = runTest {
        val haptics = RecordingHapticsEngine()
        val pki = FakePkiRepository(initialByteCount = 32, byteCountAfterReset = 64)
        var beforeResetInvoked = false
        val controller = ResetKeysController(
            pkiRepository = pki,
            haptics = haptics,
            onBeforeReset = { beforeResetInvoked = true },
        )

        controller.loadKeyInfo()
        assertEquals(32, controller.uiState.value.keyByteCount)

        controller.onConfirmationInputChanged("RESET KEYS")
        assertTrue(controller.uiState.value.isConfirmed)
        assertTrue(controller.uiState.value.canSubmit)

        val result = controller.confirmReset()
        assertTrue(result.isSuccess)
        assertTrue(beforeResetInvoked)
        assertEquals(1, pki.resetCallCount)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.SUCCESS), haptics.playedCues)
        assertTrue(controller.uiState.value.resetCompleted)
        assertEquals("", controller.uiState.value.confirmationInput)
        assertEquals(64, controller.uiState.value.keyByteCount)
        assertNull(controller.uiState.value.errorMessage)
    }

    @Test
    fun resetKeysController_failure_playsWarningThenErrorAndExposesMessage() = runTest {
        val haptics = RecordingHapticsEngine()
        val pki = FakePkiRepository(resetResult = Result.failure(IllegalStateException("Keystore unavailable")))
        val controller = ResetKeysController(pkiRepository = pki, haptics = haptics)

        controller.onConfirmationInputChanged("RESET KEYS")
        val result = controller.confirmReset()

        assertTrue(result.isFailure)
        assertEquals(1, pki.resetCallCount)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.ERROR), haptics.playedCues)
        assertFalse(controller.uiState.value.resetCompleted)
        assertEquals("Keystore unavailable", controller.uiState.value.errorMessage)
    }

    @Test
    fun resetKeysController_cancel_playsCancelHapticAndClearsInput() {
        val haptics = RecordingHapticsEngine()
        val controller = ResetKeysController(pkiRepository = FakePkiRepository(), haptics = haptics)

        controller.onConfirmationInputChanged("RESET")
        controller.cancel()

        assertEquals(listOf(HapticCue.CANCEL), haptics.playedCues)
        assertEquals("", controller.uiState.value.confirmationInput)
    }

    // =========================================================================
    // 2. Global Sensor Pause Preserves Per-Group Bitmasks (#42)
    // =========================================================================

    @Test
    fun sensorSettings_rowOrderAndAccentColorsMatchAppleParity() {
        val store = InMemorySensorGlobalSharingStore()
        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { SensorAccess.AUTHORIZED },
        )

        val rows = controller.uiState.value.rows
        assertEquals(
            listOf(SensorSetting.MOTION, SensorSetting.WEATHER, SensorSetting.LOCATION),
            rows.map { it.setting },
        )
        assertEquals(SensorSettingsMetadata.SETTINGS_ROW_ORDER, rows.map { it.setting })
        assertEquals(listOf("Motion Activity", "Local Weather", "Map Location"), rows.map { it.title })

        assertEquals(FlashpaperColors.SensorMotionYellow, sensorAccentColor(SensorSetting.MOTION))
        assertEquals(FlashpaperColors.SensorWeatherGreen, sensorAccentColor(SensorSetting.WEATHER))
        assertEquals(FlashpaperColors.SensorLocationMint, sensorAccentColor(SensorSetting.LOCATION))
    }

    @Test
    fun globalSensorPause_disablesEffectiveSharingWithoutClearingPerGroupBitmasks() = runTest {
        val haptics = RecordingHapticsEngine()
        val initialPauses = GlobalSensorPauses(
            motionPaused = false,
            weatherPaused = false,
            locationPaused = false,
            hasMotionConsent = true,
            hasWeatherConsent = true,
            hasLocationConsent = true,
        )
        val sharingStore = InMemorySensorGlobalSharingStore(initialPauses)
        val controller = SensorSettingsController(
            sharingStore = sharingStore,
            accessProvider = { SensorAccess.AUTHORIZED },
            haptics = haptics,
        )

        // Configure per-group bitmasks across two groups.
        val groupPrefs = GroupCapturePreferences(accountUid = "user-1", globalPauses = initialPauses)
            .set("group-a", SensorSetting.MOTION, true)
            .set("group-a", SensorSetting.WEATHER, true)
            .set("group-a", SensorSetting.LOCATION, true)
            .set("group-a", SensorSetting.LOCK, true)
            .set("group-b", SensorSetting.MOTION, true)
            .set("group-b", SensorSetting.WEATHER, true)

        val originalBitmaskA = groupPrefs.bitmaskFor("group-a")
        val originalBitmaskB = groupPrefs.bitmaskFor("group-b")

        // Globally pause Motion, Weather, and Location in Menu -> Sensors.
        controller.onToggleRequested(SensorSetting.MOTION, desiredChecked = false)
        controller.onToggleRequested(SensorSetting.WEATHER, desiredChecked = false)
        controller.onToggleRequested(SensorSetting.LOCATION, desiredChecked = false)

        val paused = sharingStore.globalPauses.value
        assertTrue(paused.motionPaused)
        assertTrue(paused.weatherPaused)
        assertTrue(paused.locationPaused)

        // Per-group bitmasks remain completely intact!
        assertEquals(originalBitmaskA, groupPrefs.bitmaskFor("group-a"))
        assertEquals(originalBitmaskB, groupPrefs.bitmaskFor("group-b"))
        assertTrue(groupPrefs.isEnabled("group-a", SensorSetting.MOTION))
        assertTrue(groupPrefs.isEnabled("group-a", SensorSetting.WEATHER))
        assertTrue(groupPrefs.isEnabled("group-a", SensorSetting.LOCATION))
        assertTrue(groupPrefs.isEnabled("group-a", SensorSetting.LOCK))

        // Effective snapshot respects global pauses while keeping Lock unaffected.
        val pausedSnapshotA = groupPrefs.snapshotFor("group-a", paused)
        assertFalse(pausedSnapshotA.includeMotion)
        assertFalse(pausedSnapshotA.includeWeather)
        assertFalse(pausedSnapshotA.includeLocation)
        assertTrue(pausedSnapshotA.keepEdits)

        // Re-enable each sensor via explicit consent confirmation.
        for (setting in listOf(SensorSetting.MOTION, SensorSetting.WEATHER, SensorSetting.LOCATION)) {
            controller.onToggleRequested(setting, desiredChecked = true)
            assertNotNull("Consent dialog must appear when re-enabling $setting", controller.uiState.value.consentDialog)
            controller.onConsentDecision(approved = true)
        }

        val resumed = sharingStore.globalPauses.value
        assertFalse(resumed.motionPaused)
        assertFalse(resumed.weatherPaused)
        assertFalse(resumed.locationPaused)
        assertTrue(resumed.hasWeatherConsent)

        // All original per-group selections immediately become effectively active again!
        val resumedSnapshotA = groupPrefs.snapshotFor("group-a", resumed)
        assertTrue(resumedSnapshotA.includeMotion)
        assertTrue(resumedSnapshotA.includeWeather)
        assertTrue(resumedSnapshotA.includeLocation)
        assertTrue(resumedSnapshotA.keepEdits)

        val resumedSnapshotB = groupPrefs.snapshotFor("group-b", resumed)
        assertTrue(resumedSnapshotB.includeMotion)
        assertTrue(resumedSnapshotB.includeWeather)
        assertFalse(resumedSnapshotB.includeLocation)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun persistedGlobalPauseChangesRefreshSensorSettingsRows() = runTest {
        val store = InMemorySensorGlobalSharingStore(
            GlobalSensorPauses(hasMotionConsent = true),
        )
        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { SensorAccess.AUTHORIZED },
            scope = backgroundScope,
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.rows.first { it.setting == SensorSetting.MOTION }.isSwitchChecked)

        store.setGlobalSharing(SensorSetting.MOTION, enabled = false)
        controller.uiState.first { it.globalPauses.motionPaused }

        assertTrue(controller.uiState.value.globalPauses.motionPaused)
        assertFalse(controller.uiState.value.rows.first { it.setting == SensorSetting.MOTION }.isSwitchChecked)
        assertTrue(controller.uiState.value.globalPauses.hasMotionConsent)
    }

    // =========================================================================
    // 3. Explicit Weather Consent Flow & OS Permission Lifecycle (#42)
    // =========================================================================

    @Test
    fun weatherConsentFlow_alwaysShowsExplicitPromptEvenWhenNotDetermined() = runTest {
        val haptics = RecordingHapticsEngine()
        val store = InMemorySensorGlobalSharingStore(GlobalSensorPauses())
        var locationAccess = SensorAccess.NOT_DETERMINED
        val actions = mutableListOf<SensorSettingsAction>()

        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { setting ->
                when (setting) {
                    SensorSetting.MOTION -> SensorAccess.NOT_DETERMINED
                    SensorSetting.WEATHER, SensorSetting.LOCATION -> locationAccess
                    SensorSetting.LOCK -> SensorAccess.AUTHORIZED
                }
            },
            haptics = haptics,
            onAction = { actions.add(it) },
        )

        // Turning Weather ON when NOT_DETERMINED must show explicit consent dialog FIRST.
        controller.onToggleRequested(SensorSetting.WEATHER, desiredChecked = true)
        val dialog = controller.uiState.value.consentDialog
        assertNotNull(dialog)
        assertEquals(SensorSetting.WEATHER, dialog?.setting)
        assertEquals(SensorSharingPrompt.WEATHER.title, dialog?.title)
        assertEquals("Share Weather", dialog?.confirmLabel)
        assertTrue(actions.isEmpty())
        assertFalse(controller.uiState.value.rows.first { it.setting == SensorSetting.WEATHER }.isSwitchChecked)

        // Cancel leaves weather unconsented and emits CANCEL haptic.
        controller.onConsentDecision(approved = false)
        assertNull(controller.uiState.value.consentDialog)
        assertFalse(store.globalPauses.value.hasWeatherConsent)
        assertEquals(listOf(HapticCue.CANCEL), haptics.playedCues)

        // Re-open and approve -> triggers OS location permission request, keeping switch OFF until granted.
        controller.onToggleRequested(SensorSetting.WEATHER, desiredChecked = true)
        controller.onConsentDecision(approved = true)
        assertNull(controller.uiState.value.consentDialog)
        assertEquals(listOf(SensorSettingsAction.RequestPermission(SensorSetting.WEATHER)), actions)
        assertEquals(SensorSetting.WEATHER, controller.uiState.value.pendingAccess)
        assertFalse(store.globalPauses.value.hasWeatherConsent)

        // OS grants permission and screen resumes -> refreshPermissions auto-enables Weather!
        locationAccess = SensorAccess.AUTHORIZED
        controller.refreshPermissions()

        assertNull(controller.uiState.value.pendingAccess)
        assertTrue(store.globalPauses.value.hasWeatherConsent)
        assertFalse(store.globalPauses.value.weatherPaused)
        assertTrue(controller.uiState.value.rows.first { it.setting == SensorSetting.WEATHER }.isSwitchChecked)
        assertEquals(HapticCue.SUCCESS, haptics.lastCue)
    }

    @Test
    fun motionAndLocation_notDetermined_requestOsPermissionDirectlyWithoutDuplicatePreDialog() = runTest {
        val store = InMemorySensorGlobalSharingStore()
        val actions = mutableListOf<SensorSettingsAction>()
        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { SensorAccess.NOT_DETERMINED },
            onAction = { actions.add(it) },
        )

        controller.onToggleRequested(SensorSetting.LOCATION, desiredChecked = true)
        assertNull(controller.uiState.value.consentDialog)
        assertEquals(SensorSetting.LOCATION, controller.uiState.value.pendingAccess)
        assertEquals(listOf(SensorSettingsAction.RequestPermission(SensorSetting.LOCATION)), actions)

        // Tapping Motion supersedes Location's pendingAccess request (exact Apple rule).
        controller.onToggleRequested(SensorSetting.MOTION, desiredChecked = true)
        assertNull(controller.uiState.value.consentDialog)
        assertEquals(SensorSetting.MOTION, controller.uiState.value.pendingAccess)
        assertEquals(
            listOf(
                SensorSettingsAction.RequestPermission(SensorSetting.LOCATION),
                SensorSettingsAction.RequestPermission(SensorSetting.MOTION),
            ),
            actions,
        )
    }

    @Test
    fun deniedSensor_appendsAndroidSettingsHintAndOpensAppSettingsOnConfirm() = runTest {
        val store = InMemorySensorGlobalSharingStore()
        val actions = mutableListOf<SensorSettingsAction>()
        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { SensorAccess.DENIED },
            onAction = { actions.add(it) },
        )

        controller.onToggleRequested(SensorSetting.MOTION, desiredChecked = true)
        val dialog = controller.uiState.value.consentDialog
        assertNotNull(dialog)
        assertTrue(dialog!!.message.contains(SensorSharingPrompt.MOTION.deniedSettingsHint))

        controller.onConsentDecision(approved = true)
        assertEquals(listOf(SensorSettingsAction.OpenAppSettings), actions)
        assertEquals(SensorSetting.MOTION, controller.uiState.value.pendingAccess)
    }

    @Test
    fun unavailableSensor_disablesSwitchAndShowsUnavailableSubtitle() = runTest {
        val store = InMemorySensorGlobalSharingStore()
        val controller = SensorSettingsController(
            sharingStore = store,
            accessProvider = { setting ->
                if (setting == SensorSetting.MOTION) SensorAccess.UNAVAILABLE else SensorAccess.AUTHORIZED
            },
        )

        val motionRow = controller.uiState.value.rows.first { it.setting == SensorSetting.MOTION }
        assertFalse(motionRow.isSwitchEnabled)
        assertFalse(motionRow.isSwitchChecked)
        assertEquals("Unavailable on this device", motionRow.subtitle)
    }

    // =========================================================================
    // 4. Music Provider Switching & Spotify Connection Lifecycle (#47)
    // =========================================================================

    @Test
    fun musicSettings_providerSwitchingClearsAttachmentAndUpdatesResolution() = runTest {
        val haptics = RecordingHapticsEngine()
        val prefStore = InMemoryMusicPreferenceStore(MusicProviderType.AUTOMATIC)
        val spotify = FakeSpotifyAccountConnector(initialConnected = true)
        var attachmentClearedCount = 0
        var ytmPlaying = false
        var notificationAccess = false

        val controller = MusicSettingsController(
            preferenceStore = prefStore,
            spotifyConnector = spotify,
            haptics = haptics,
            notificationAccessProvider = { notificationAccess },
            youtubeMusicPlayingProvider = { ytmPlaying },
            youtubeMusicInstalledProvider = { true },
            spotifyInstalledProvider = { true },
            onAttachmentCleared = { attachmentClearedCount += 1 },
        )

        // Automatic with Spotify connected and YTM paused -> resolves to Spotify.
        assertEquals(MusicProviderType.AUTOMATIC, controller.uiState.value.preference)
        assertEquals(MusicProviderType.SPOTIFY, controller.uiState.value.resolvedProvider)
        assertEquals("Using Spotify", controller.uiState.value.automaticSubtitle)
        assertEquals("Automatic · Spotify", controller.uiState.value.menuRowSubtitle)

        // Switching to YouTube Music clears attachment and persists preference.
        controller.selectProvider(MusicProviderType.YOUTUBE_MUSIC)
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, prefStore.preference.value)
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, controller.uiState.value.resolvedProvider)
        assertEquals("YouTube Music", controller.uiState.value.menuRowSubtitle)
        assertNull(controller.uiState.value.automaticSubtitle)
        assertEquals(1, attachmentClearedCount)
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)

        // Re-selecting YouTube Music does NOT clear attachment again.
        controller.selectProvider(MusicProviderType.YOUTUBE_MUSIC)
        assertEquals(1, attachmentClearedCount)

        // Switching back to Automatic while YTM is playing resolves to YouTube Music.
        ytmPlaying = true
        notificationAccess = true
        controller.selectProvider(MusicProviderType.AUTOMATIC)
        assertEquals(2, attachmentClearedCount)
        assertEquals(MusicProviderType.YOUTUBE_MUSIC, controller.uiState.value.resolvedProvider)
        assertEquals("Using YouTube Music", controller.uiState.value.automaticSubtitle)
        assertTrue(controller.uiState.value.hasNotificationAccess)
    }

    @Test
    fun musicSettings_spotifyConnectDisconnectAndCancelledHapticsMatchApple() = runTest {
        val haptics = RecordingHapticsEngine()
        val prefStore = InMemoryMusicPreferenceStore(MusicProviderType.AUTOMATIC)
        val spotify = FakeSpotifyAccountConnector(initialConnected = false)
        var attachmentClearedCount = 0

        val controller = MusicSettingsController(
            preferenceStore = prefStore,
            spotifyConnector = spotify,
            haptics = haptics,
            onAttachmentCleared = { attachmentClearedCount += 1 },
        )

        // 1. User cancels Spotify login -> silent (SELECTION only, no ERROR, no status message).
        spotify.nextConnectResult = Result.failure(SpotifyError.Cancelled)
        controller.connectSpotify()
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)
        assertNull(controller.uiState.value.statusMessage)
        assertFalse(controller.uiState.value.spotifyConnected)

        // 2. Network/API error -> SELECTION then ERROR with SpotifyError message.
        haptics.clear()
        spotify.nextConnectResult = Result.failure(SpotifyError.Unavailable)
        controller.connectSpotify()
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.ERROR), haptics.playedCues)
        assertEquals(SpotifyError.Unavailable.message, controller.uiState.value.statusMessage)

        // 3. Successful connect -> SELECTION then SUCCESS, status cleared.
        haptics.clear()
        spotify.nextConnectResult = Result.success(SpotifyConnectOutcome.CONNECTED)
        controller.connectSpotify()
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.SUCCESS), haptics.playedCues)
        assertTrue(controller.uiState.value.spotifyConnected)
        assertNull(controller.uiState.value.statusMessage)

        // 4. Provider switching is ignored while connecting is in flight.
        spotify.setConnectingForTest(true)
        controller.refreshEnvironment()
        haptics.clear()
        controller.selectProvider(MusicProviderType.SPOTIFY)
        assertEquals(MusicProviderType.AUTOMATIC, prefStore.preference.value)
        assertTrue(haptics.playedCues.isEmpty())
        spotify.setConnectingForTest(false)
        controller.refreshEnvironment()

        // 5. Disconnect failure -> SELECTION then ERROR with exact Apple error copy.
        haptics.clear()
        spotify.nextDisconnectResult = Result.failure(IllegalStateException("keychain error"))
        controller.disconnectSpotify()
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.ERROR), haptics.playedCues)
        assertEquals(
            "Couldn’t remove the Spotify connection. Try again.",
            controller.uiState.value.statusMessage,
        )

        // 6. Successful disconnect -> SELECTION then SUCCESS, attachment cleared.
        haptics.clear()
        spotify.nextDisconnectResult = Result.success(Unit)
        controller.disconnectSpotify()
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.SUCCESS), haptics.playedCues)
        assertFalse(controller.uiState.value.spotifyConnected)
        assertEquals(1, attachmentClearedCount)
    }

    // =========================================================================
    // 5. Main Menu Toggles, Invites, Cloud Flush & Sign Out (#55)
    // =========================================================================

    @Test
    fun menuController_togglesAutoSaveAndVisualizerWithSelectionHaptics() = runTest {
        val haptics = RecordingHapticsEngine()
        val prefs = FakeAppPreferencesRepository()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = prefs,
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = FakeAuthRepository(),
            haptics = haptics,
        )

        controller.toggleAutoSave()
        assertTrue(prefs.autoSaveEnabled.value)
        assertTrue(controller.uiState.value.autoSaveEnabled)

        controller.toggleVisualizer()
        assertTrue(prefs.visualizerEnabled.value)
        assertTrue(controller.uiState.value.visualizerEnabled)

        assertEquals(listOf(HapticCue.SELECTION, HapticCue.SELECTION), haptics.playedCues)
    }

    @Test
    fun menuController_inviteHandlesZeroOneAndMultipleOwnedGroups() = runTest {
        val haptics = RecordingHapticsEngine()
        val groups = FakeGroupRepository()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = groups,
            messageRepository = FakeMessageRepository(),
            authRepository = FakeAuthRepository(),
            haptics = haptics,
        )

        // 0 owned groups -> shares app invite immediately.
        var sharedText: String? = null
        controller.requestInvite { sharedText = it }
        assertNotNull(sharedText)
        assertTrue(sharedText!!.contains("https://${Constants.INVITE_HOST}"))
        assertFalse(controller.uiState.value.showInviteGroupPicker)

        // 1 owned group -> creates share link directly and formats invite.
        val group1 = FlashGroup(id = "g1", name = "Weekend Crew", ownerUid = "u1", isOwned = true)
        val memberOnly = FlashGroup(id = "g2", name = "Work", ownerUid = "u2", isOwned = false)
        groups.setGroups(listOf(group1, memberOnly))
        controller.refreshDynamicState()

        sharedText = null
        controller.requestInvite { sharedText = it }
        assertEquals("Join “Weekend Crew” on Flashpaper\nhttps://flashpaper-app.web.app/join/#g1", sharedText)

        // >1 owned groups -> opens picker sheet; choosing a group shares that group's invite.
        val group3 = FlashGroup(id = "g3", name = "Family", ownerUid = "u1", isOwned = true)
        groups.setGroups(listOf(group1, group3))
        controller.refreshDynamicState()

        sharedText = null
        controller.requestInvite { sharedText = it }
        assertTrue(controller.uiState.value.showInviteGroupPicker)
        assertNull(sharedText)

        controller.selectInviteGroup(group3) { sharedText = it }
        assertFalse(controller.uiState.value.showInviteGroupPicker)
        assertEquals("Join “Family” on Flashpaper\nhttps://flashpaper-app.web.app/join/#g3", sharedText)
    }

    @Test
    fun menuController_ownedGroupsFollowRepositoryEmissions() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val groups = FakeGroupRepository()
            val controller = MenuController(
                createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
                appPreferences = FakeAppPreferencesRepository(),
                userRepository = FakeUserRepository(),
                groupRepository = groups,
                messageRepository = FakeMessageRepository(),
                authRepository = FakeAuthRepository(),
                scope = controllerScope,
            )
            val member = FlashGroup(id = "member", name = "Member", ownerUid = "other", isOwned = false)
            val owned = FlashGroup(id = "owned", name = "Owned", ownerUid = "u1", isOwned = true)

            groups.setGroups(listOf(member))
            assertTrue(controller.uiState.value.ownedGroups.isEmpty())

            groups.setGroups(listOf(member, owned))
            assertEquals(listOf(member, owned), controller.uiState.value.groups)
            assertEquals(listOf(owned), controller.uiState.value.ownedGroups)

            groups.setGroups(listOf(member))
            assertTrue(controller.uiState.value.ownedGroups.isEmpty())
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun profileAvatarCacheKey_changesWhenPhotoIsReplacedAtTheSamePath() {
        val original = FlashUser(
            uid = "u1",
            displayName = "Alex",
            localAvatarPath = "/avatars/u1.jpg",
            updatedAtEpochMs = 100L,
        )
        val replaced = original.copy(updatedAtEpochMs = 101L)

        assertNotEquals(profileAvatarCacheKey(original), profileAvatarCacheKey(replaced))
        assertEquals(profileAvatarCacheKey(replaced), profileAvatarCacheKey(replaced.copy()))
    }

    @Test
    fun menuController_flushPendingCloudMessagesAndAutoFlushPolicy() = runTest {
        val haptics = RecordingHapticsEngine()
        val messages = FakeMessageRepository(flushResult = Result.success(4))
        val selectedPolicies = mutableListOf<AutoFlushPolicy>()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = messages,
            authRepository = FakeAuthRepository(),
            haptics = haptics,
            onAutoFlushPolicyChanged = { selectedPolicies.add(it) },
        )

        // Destructive ALL flush -> WARNING then SUCCESS + count toast.
        controller.flushPendingMessages(MessageFlushWindow.ALL)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.SUCCESS), haptics.playedCues)
        assertEquals("Deleted 4 undownloaded messages from cloud storage.", controller.uiState.value.toastMessage)
        assertEquals(listOf(true), messages.flushManualFlags)

        // Zero messages deleted -> clear count toast.
        haptics.clear()
        messages.flushResult = Result.success(0)
        controller.flushPendingMessages(MessageFlushWindow.ONE_WEEK)
        assertEquals(listOf(HapticCue.TAP, HapticCue.SUCCESS), haptics.playedCues)
        assertEquals("No pending cloud messages older than 1 week were found.", controller.uiState.value.toastMessage)

        // Flush failure -> ERROR + alert dialog.
        haptics.clear()
        messages.flushResult = Result.failure(IllegalStateException("Offline"))
        controller.flushPendingMessages(MessageFlushWindow.ONE_MONTH)
        assertEquals(listOf(HapticCue.TAP, HapticCue.ERROR), haptics.playedCues)
        assertEquals("Flush Failed", controller.uiState.value.alertTitle)
        assertEquals("Offline", controller.uiState.value.alertMessage)

        // Auto-Flush policy selection triggers background flush (manual = false) for non-OFF.
        haptics.clear()
        messages.flushResult = Result.success(1)
        controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_MONTH)
        assertEquals(AutoFlushPolicy.ONE_MONTH, controller.uiState.value.autoFlushPolicy)
        assertEquals(listOf(AutoFlushPolicy.ONE_MONTH), selectedPolicies)
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)
        assertEquals(false, messages.flushManualFlags.last())
    }

    @Test
    fun menuController_manualFlushPassesEverySelectedWindowToRepository() = runTest {
        val messages = FakeMessageRepository()
        val requestedWindows = mutableListOf<MessageFlushWindow>()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = messages,
            authRepository = FakeAuthRepository(),
            onManualFlush = { window ->
                requestedWindows.add(window)
                Result.success(1)
            },
        )

        for (window in MessageFlushWindow.entries) {
            assertTrue(controller.flushPendingMessages(window).isSuccess)
        }

        assertEquals(MessageFlushWindow.entries, requestedWindows)
        assertTrue(messages.flushManualFlags.isEmpty())
    }

    @Test
    fun menuController_observesPersistedAutoFlushPolicyAfterInitialization() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.ONE_YEAR)
        val controllerScope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = FakeAuthRepository(),
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            scope = controllerScope,
        )

        try {
            advanceUntilIdle()
            assertEquals(AutoFlushPolicy.ONE_YEAR, controller.uiState.value.autoFlushPolicy)

            persistedPolicy.value = AutoFlushPolicy.ONE_WEEK
            advanceUntilIdle()
            assertEquals(AutoFlushPolicy.ONE_WEEK, controller.uiState.value.autoFlushPolicy)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun menuController_autoFlushRunsOnlyAfterSelectedPolicyIsPersisted() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.ONE_WEEK)
        val persistGate = CompletableDeferred<Unit>()
        val messages = FakeMessageRepository(flushResult = Result.success(0))
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = messages,
            authRepository = FakeAuthRepository(),
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            onAutoFlushPolicyChanged = { policy ->
                persistGate.await()
                persistedPolicy.value = policy
            },
        )

        val selection = launch { controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_YEAR) }
        runCurrent()
        // The flush reads the persisted window; running it now would use the replaced 1-week window.
        assertEquals(AutoFlushPolicy.ONE_YEAR, controller.uiState.value.autoFlushPolicy)
        assertTrue(messages.flushManualFlags.isEmpty())

        persistGate.complete(Unit)
        selection.join()
        assertEquals(AutoFlushPolicy.ONE_YEAR, persistedPolicy.value)
        assertEquals(listOf(false), messages.flushManualFlags)
    }

    @Test
    fun menuController_autoFlushPolicyRollsBackWhenPersistFails() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.ONE_WEEK)
        val messages = FakeMessageRepository(flushResult = Result.success(0))
        val haptics = RecordingHapticsEngine()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = messages,
            authRepository = FakeAuthRepository(),
            haptics = haptics,
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            onAutoFlushPolicyChanged = { throw IllegalStateException("Signed out") },
        )

        controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_YEAR)

        assertEquals(AutoFlushPolicy.ONE_WEEK, controller.uiState.value.autoFlushPolicy)
        assertTrue(messages.flushManualFlags.isEmpty())
        assertEquals("Signed out", controller.uiState.value.alertMessage)
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.ERROR), haptics.playedCues)
    }

    @Test
    fun deleteAccountFlow_confirmedOperationCompletesAfterCallerCancellation() = runTest {
        val deletionGate = CompletableDeferred<Unit>()
        var completedDeletions = 0
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = FakeAuthRepository(),
            onDeleteAccount = {
                deletionGate.await()
                completedDeletions += 1
                Result.success(Unit)
            },
        )

        controller.requestDeleteAccount()
        controller.updateDeleteAccountInput("DELETE")
        val operation = launch { controller.confirmDeleteAccount() }
        runCurrent()
        assertTrue(controller.uiState.value.isDeletingAccount)

        operation.cancel()
        deletionGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, completedDeletions)
    }

    @Test
    fun resetKeysController_confirmedResetCompletesAfterCallerCancellation() = runTest {
        val resetGate = CompletableDeferred<Unit>()
        val pki = FakePkiRepository(resetGate = resetGate)
        val controller = ResetKeysController(pkiRepository = pki)
        controller.onConfirmationInputChanged("RESET KEYS")

        val operation = launch { controller.confirmReset() }
        runCurrent()
        assertEquals(1, pki.resetCallCount)

        operation.cancel()
        resetGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, pki.completedResetCount)
    }

    @Test
    fun menuController_signOutConfirmationCallsAuthRepository() = runTest {
        val haptics = RecordingHapticsEngine()
        val auth = FakeAuthRepository()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = auth,
            haptics = haptics,
        )

        controller.requestSignOut()
        assertTrue(controller.uiState.value.showSignOutConfirm)
        assertEquals(listOf(HapticCue.WARNING), haptics.playedCues)

        controller.confirmSignOut()
        assertFalse(controller.uiState.value.showSignOutConfirm)
        assertEquals(1, auth.signOutCount)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.TAP), haptics.playedCues)
    }

    // =========================================================================
    // Test Doubles
    // =========================================================================

    private class FakePkiRepository(
        private val initialByteCount: Int = 32,
        private val byteCountAfterReset: Int = 32,
        var resetResult: Result<Unit> = Result.success(Unit),
        private val resetGate: CompletableDeferred<Unit>? = null,
    ) : PkiRepository {
        var resetCallCount = 0
        var completedResetCount = 0
        private var currentBytes = initialByteCount

        override suspend fun ensureKeysBootstrapped(): Result<Unit> = Result.success(Unit)

        override suspend fun resetKeys(): Result<Unit> {
            resetCallCount += 1
            resetGate?.await()
            if (resetResult.isSuccess) {
                currentBytes = byteCountAfterReset
            }
            completedResetCount += 1
            return resetResult
        }

        override suspend fun keyByteCount(): Int = currentBytes
    }

    private class FakeSpotifyAccountConnector(
        initialConnected: Boolean = false,
        override val isConfigured: Boolean = true,
    ) : SpotifyAccountConnector {
        private val _isConnected = MutableStateFlow(initialConnected)
        override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _isConnecting = MutableStateFlow(false)
        override val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

        var nextConnectResult: Result<SpotifyConnectOutcome> = Result.success(SpotifyConnectOutcome.CONNECTED)
        var nextDisconnectResult: Result<Unit> = Result.success(Unit)

        fun setConnectingForTest(value: Boolean) {
            _isConnecting.value = value
        }

        override suspend fun connect(): Result<SpotifyConnectOutcome> {
            val result = nextConnectResult
            if (result.getOrNull() == SpotifyConnectOutcome.CONNECTED) {
                _isConnected.value = true
            }
            return result
        }

        override suspend fun disconnect(): Result<Unit> {
            val result = nextDisconnectResult
            if (result.isSuccess) {
                _isConnected.value = false
            }
            return result
        }
    }

    @Test
    fun deleteAccountFlow_requiresDeleteKeywordAndHandlesSuccessAndFailure() = runTest {
        val haptics = RecordingHapticsEngine()
        val auth = FakeAuthRepository()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = auth,
            haptics = haptics,
        )

        controller.requestDeleteAccount()
        assertTrue(controller.uiState.value.showDeleteAccountConfirm)
        assertFalse(controller.uiState.value.canConfirmDeleteAccount)

        controller.updateDeleteAccountInput("del")
        assertFalse(controller.uiState.value.canConfirmDeleteAccount)
        assertTrue(controller.confirmDeleteAccount().isFailure)
        assertEquals("Type DELETE to confirm.", controller.uiState.value.deleteAccountError)
        assertEquals(0, auth.deleteAccountCount)

        // Failure keeps dialog open with clear message.
        auth.nextDeleteAccountResult = Result.failure(IllegalStateException("Network offline"))
        controller.updateDeleteAccountInput("delete")
        assertTrue(controller.uiState.value.canConfirmDeleteAccount)
        assertTrue(controller.confirmDeleteAccount().isFailure)
        assertTrue(controller.uiState.value.showDeleteAccountConfirm)
        assertFalse(controller.uiState.value.isDeletingAccount)
        assertEquals("Network offline", controller.uiState.value.deleteAccountError)
        assertEquals(1, auth.deleteAccountCount)

        // Success closes dialog, resets input, and invokes deletion.
        auth.nextDeleteAccountResult = Result.success(Unit)
        assertTrue(controller.confirmDeleteAccount().isSuccess)
        assertFalse(controller.uiState.value.showDeleteAccountConfirm)
        assertEquals("", controller.uiState.value.deleteAccountInput)
        assertNull(controller.uiState.value.deleteAccountError)
        assertEquals(2, auth.deleteAccountCount)
    }

    @Test
    fun deleteAccountFlow_cancellationResetsProgressAndAllowsRetry() = runTest {
        val deletionStarted = CompletableDeferred<Unit>()
        val deletionGate = CompletableDeferred<Unit>()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#" + it.id },
            appPreferences = FakeAppPreferencesRepository(),
            userRepository = FakeUserRepository(),
            groupRepository = FakeGroupRepository(),
            messageRepository = FakeMessageRepository(),
            authRepository = FakeAuthRepository(),
            onDeleteAccount = {
                deletionStarted.complete(Unit)
                deletionGate.await()
                Result.success(Unit)
            },
        )
        controller.requestDeleteAccount()
        controller.updateDeleteAccountInput("DELETE")

        val job = launch { controller.confirmDeleteAccount() }
        deletionStarted.await()
        assertTrue(controller.uiState.value.isDeletingAccount)
        assertFalse(controller.uiState.value.canConfirmDeleteAccount)

        job.cancelAndJoin()

        assertFalse(controller.uiState.value.isDeletingAccount)
        assertTrue(controller.uiState.value.canConfirmDeleteAccount)
        assertTrue(controller.uiState.value.showDeleteAccountConfirm)
    }

    private class FakeAppPreferencesRepository : AppPreferencesRepository {
        private val _autoSave = MutableStateFlow(false)
        override val autoSaveEnabled: StateFlow<Boolean> = _autoSave.asStateFlow()

        private val _visualizer = MutableStateFlow(false)
        override val visualizerEnabled: StateFlow<Boolean> = _visualizer.asStateFlow()

        private val _onboarding = MutableStateFlow(true)
        override val onboardingCompleted: StateFlow<Boolean> = _onboarding.asStateFlow()

        private val _musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val musicProvider: StateFlow<MusicProviderType> = _musicProvider.asStateFlow()

        private val _globalSensorPauses = MutableStateFlow(GlobalSensorPauses())
        override val globalSensorPauses: StateFlow<GlobalSensorPauses> = _globalSensorPauses.asStateFlow()

        override suspend fun setAutoSave(enabled: Boolean) {
            _autoSave.value = enabled
        }

        override suspend fun setVisualizerEnabled(enabled: Boolean) {
            _visualizer.value = enabled
        }

        override suspend fun setOnboardingCompleted(completed: Boolean) {
            _onboarding.value = completed
        }

        override suspend fun setMusicProvider(provider: MusicProviderType) {
            _musicProvider.value = provider
        }

        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) {
            _globalSensorPauses.value = transform(_globalSensorPauses.value)
        }
    }

    private class FakeUserRepository(
        initialUser: FlashUser? = FlashUser(uid = "u1", displayName = "Alex Mercer", email = "alex@example.com"),
    ) : UserRepository {
        private val _currentUser = MutableStateFlow(initialUser)
        override val currentUser: StateFlow<FlashUser?> = _currentUser.asStateFlow()

        private val _friends = MutableStateFlow<List<FlashUser>>(emptyList())
        override val friends: StateFlow<List<FlashUser>> = _friends.asStateFlow()

        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> {
            val updated = (_currentUser.value ?: FlashUser(uid = "u1", displayName = displayName))
                .copy(displayName = displayName)
            _currentUser.value = updated
            return Result.success(updated)
        }

        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(_friends.value)
    }

    private class FakeGroupRepository : GroupRepository {
        private val _groups = MutableStateFlow<List<FlashGroup>>(emptyList())
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()

        private val _orderIds = MutableStateFlow<List<String>>(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = _orderIds.asStateFlow()

        override val orderedPages: Flow<List<List<FlashGroup>>> =
            _groups.map { GroupPages.paginate(it, _orderIds.value) }


        fun setGroups(list: List<FlashGroup>) {
            _groups.value = list
        }

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(_groups.value)

        override suspend fun createGroup(
            name: String,
            iconSpec: GroupIconSpec,
            iconPngBytes: ByteArray?,
        ): Result<FlashGroup> = Result.failure(UnsupportedOperationException())

        override suspend fun updateGroup(
            groupId: String,
            name: String,
            iconSpec: GroupIconSpec,
            iconPngBytes: ByteArray?,
        ): Result<FlashGroup> = Result.failure(UnsupportedOperationException())

        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) {
            _orderIds.value = orderIds
        }

        override suspend fun ensureShareUrl(groupId: String): Result<String> =
            error("Menu invitations must not create reusable Android links")

        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun enqueuePendingInvite(inviteUrl: String) {}
        override suspend fun processPendingInvites(): Int = 0
    }

    private class FakeMessageRepository(
        var flushResult: Result<Int> = Result.success(0),
    ) : MessageRepository {
        private val _inboxTaps = MutableStateFlow<List<InboxTap>>(emptyList())
        override val inboxTaps: StateFlow<List<InboxTap>> = _inboxTaps.asStateFlow()

        private val _isUploading = MutableStateFlow(false)
        override val isUploading: StateFlow<Boolean> = _isUploading.asStateFlow()

        private val _isSyncing = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

        val flushManualFlags = mutableListOf<Boolean>()

        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(_inboxTaps.value)

        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)

        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> {
            flushManualFlags.add(manual)
            return flushResult
        }
    }

    private class FakeAuthRepository : AuthRepository {
        private val _authState = MutableStateFlow<AuthState>(AuthState.SignedOut)
        override val authState: StateFlow<AuthState> = _authState.asStateFlow()
        var signOutCount = 0
        var deleteAccountCount = 0
        var nextDeleteAccountResult: Result<Unit> = Result.success(Unit)

        override suspend fun signInWithGoogle(
            idToken: String,
            displayName: String?,
            email: String?,
            photoUrl: String?,
        ): Result<FlashUser> = Result.failure(UnsupportedOperationException())

        override suspend fun signInDemoOffline(displayName: String): Result<FlashUser> =
            Result.failure(UnsupportedOperationException())

        override suspend fun refreshSession(): AuthState = _authState.value

        override suspend fun signOut() {
            signOutCount += 1
            _authState.value = AuthState.SignedOut
        }

        override suspend fun deleteAccount(): Result<Unit> {
            deleteAccountCount += 1
            if (nextDeleteAccountResult.isSuccess) {
                _authState.value = AuthState.SignedOut
            }
            return nextDeleteAccountResult
        }
    }
}
