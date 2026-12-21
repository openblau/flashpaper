package com.joeblau.flashpaper

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.cloud.AutoFlushPolicy as CloudAutoFlushPolicy
import com.joeblau.flashpaper.core.cloud.CloudMessageRepository
import com.joeblau.flashpaper.core.cloud.DriveAccess
import com.joeblau.flashpaper.core.cloud.MediaStoragePaths
import com.joeblau.flashpaper.core.cloud.MessageFlushWindow as CloudMessageFlushWindow
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.fx.FlashpaperLaunchAudioEngine
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.music.AppPreferencesMusicPreferenceStore
import com.joeblau.flashpaper.core.music.SpotifyAuthAndApiClient
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import com.joeblau.flashpaper.feature.auth.LoggedInBootstrapStage
import com.joeblau.flashpaper.feature.auth.LoggedOutScreen
import com.joeblau.flashpaper.feature.auth.OnboardingScreen
import com.joeblau.flashpaper.feature.auth.ProfileSetupMode
import com.joeblau.flashpaper.feature.auth.ProfileSetupSheet
import com.joeblau.flashpaper.feature.auth.RootDestination
import com.joeblau.flashpaper.feature.auth.resolveRootDestination
import com.joeblau.flashpaper.feature.camera.AndroidCaptureAutoSaver
import com.joeblau.flashpaper.feature.camera.AndroidCaptureMediaProcessor
import com.joeblau.flashpaper.feature.camera.AndroidSensorAccessProvider
import com.joeblau.flashpaper.feature.camera.CameraScreen
import com.joeblau.flashpaper.feature.camera.CameraViewModel
import com.joeblau.flashpaper.feature.groups.ContactSearchScreen
import com.joeblau.flashpaper.feature.groups.GroupEditorMode
import com.joeblau.flashpaper.feature.groups.GroupEditorScreen
import com.joeblau.flashpaper.feature.groups.MyGroupsScreen
import com.joeblau.flashpaper.feature.groups.ProximityPairingScreen
import com.joeblau.flashpaper.feature.menu.AppPreferencesSensorGlobalSharingStore
import com.joeblau.flashpaper.feature.menu.AutoFlushPolicy as MenuAutoFlushPolicy
import com.joeblau.flashpaper.feature.menu.MenuController
import com.joeblau.flashpaper.feature.menu.MenuScreen
import com.joeblau.flashpaper.feature.menu.MessageFlushWindow as MenuMessageFlushWindow
import com.joeblau.flashpaper.feature.menu.MusicSettingsController
import com.joeblau.flashpaper.feature.menu.MusicSettingsScreen
import com.joeblau.flashpaper.feature.menu.ResetKeysController
import com.joeblau.flashpaper.feature.menu.ResetKeysScreen
import com.joeblau.flashpaper.feature.menu.SensorSettingsAction
import com.joeblau.flashpaper.feature.menu.SensorSettingsController
import com.joeblau.flashpaper.feature.menu.SensorSettingsScreen
import com.joeblau.flashpaper.feature.menu.SpotifyClientAccountConnector
import com.joeblau.flashpaper.feature.menu.WeatherDataSourcesScreen
import com.joeblau.flashpaper.feature.menu.findHostActivity
import com.joeblau.flashpaper.feature.menu.openAndroidAppSettings
import com.joeblau.flashpaper.feature.menu.openExternalUrl
import com.joeblau.flashpaper.feature.menu.resolveAndroidSensorAccess
import com.joeblau.flashpaper.feature.playback.PlaybackScreen
import com.joeblau.flashpaper.feature.playback.PlaybackSource
import com.joeblau.flashpaper.feature.playback.PlaybackViewModel
import com.joeblau.flashpaper.feature.saved.SavedTapStore
import com.joeblau.flashpaper.feature.saved.SavedTapsRoute
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.net.URLEncoder

/**
 * Canonical navigation routes for Flashpaper's authenticated [NavHost].
 */
object AppRoutes {
    const val CAMERA = "camera"
    const val PLAYBACK = "playback"
    const val MENU = "menu"
    const val MY_GROUPS = "my_groups"
    const val GROUP_EDITOR = "group_editor"
    const val GROUP_EDITOR_ARG = "group_editor/{groupId}"
    const val PROXIMITY_PAIRING = "proximity_pairing"
    const val PROXIMITY_PAIRING_ARG = "proximity_pairing/{groupId}"
    const val CONTACT_SEARCH = "contact_search"
    const val SAVED_TAPS = "saved_taps"
    const val SENSOR_SETTINGS = "sensor_settings"
    const val WEATHER_SOURCES = "weather_sources"
    const val MUSIC_SETTINGS = "music_settings"
    const val RESET_KEYS = "reset_keys"

    internal const val GROUP_ID_ARG = "groupId"

    fun groupEditorRoute(groupId: String?): String {
        if (groupId.isNullOrBlank()) return GROUP_EDITOR
        val encoded = URLEncoder.encode(groupId, Charsets.UTF_8.name()).replace("+", "%20")
        return "group_editor/$encoded"
    }

    fun proximityPairingRoute(groupId: String?): String {
        if (groupId.isNullOrBlank()) return PROXIMITY_PAIRING
        val encoded = URLEncoder.encode(groupId, Charsets.UTF_8.name()).replace("+", "%20")
        return "proximity_pairing/$encoded"
    }
}

/**
 * Explicit state machine for Google Drive authorization in [FlashpaperAppRoot] (F203).
 * Deferring Drive consent transitions to [DeferredLocalOnly] which still runs local PKI bootstrap
 * and exposes an in-app retry banner instead of leaving the session unbootstrapped.
 */
internal sealed interface DriveAuthorizationState {
    data object Checking : DriveAuthorizationState
    data object Granted : DriveAuthorizationState
    data class DeferredLocalOnly(val showPrompt: Boolean) : DriveAuthorizationState
}

/**
 * Top-level Compose root orchestrating Flashpaper's root state machine ([resolveRootDestination])
 * across Onboarding, Logged Out, Profile Setup, and the full authenticated
 * Camera / Playback / Menu / Groups / Saved Taps navigation graph.
 */
@Composable
fun FlashpaperAppRoot(
    container: FlashpaperAppContainer,
    modifier: Modifier = Modifier,
    openInboxRequestCount: Int = 0,
    onConsumeOpenInboxRequest: () -> Unit = {},
    phoneLink: String? = null,
    onDismissPhoneLink: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val authState by container.cloud.authRepository.authState.collectAsStateWithLifecycle()
    val onboardingCompleted by container.cloud.preferencesRepository.onboardingCompleted
        .collectAsStateWithLifecycle()
    val preferencesHydrated by container.cloud.preferencesRepository.isHydrated
        .collectAsStateWithLifecycle()

    var hasSeenOnboarding by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(onboardingCompleted) {
        if (onboardingCompleted) {
            hasSeenOnboarding = true
        }
    }

    val signedInState = authState as? AuthState.SignedIn
    val signedInUid = signedInState?.user?.uid
    val auth = container.cloud.authRepository
    val openedLegacyInvite by container.cloud.groupRepository.invitationInbox.hasOpenedInvite
        .collectAsStateWithLifecycle()
    val validPhoneInvite = remember(phoneLink) {
        phoneLink != null && container.cloud.peerPush.previewPhoneLink(phoneLink) != null
    }
    val openedInvite = validPhoneInvite || openedLegacyInvite
    if (openedInvite && signedInState != null && auth.isDemoSession()) {
        DemoInviteWarning(onLogOut = auth::signOut, modifier = modifier)
        return
    }

    var driveAuthState by remember(signedInUid) {
        mutableStateOf<DriveAuthorizationState>(
            if (signedInUid != null) DriveAuthorizationState.Checking
            else DriveAuthorizationState.DeferredLocalOnly(showPrompt = false),
        )
    }
    val driveReady = driveAuthState is DriveAuthorizationState.Granted
    var driveAttempt by remember(signedInUid) { mutableStateOf(0) }
    var hiddenPhoneLink by remember(phoneLink) { mutableStateOf<String?>(null) }
    val bootstrap by container.bootstrapCoordinator.state.collectAsStateWithLifecycle()
    val isOnline by container.cloud.reachabilityMonitor.isOnline.collectAsStateWithLifecycle()
    val pendingLegacyConfirmationUrls by container.cloud.groupRepository.invitationInbox
        .pendingConfirmationUrls.collectAsStateWithLifecycle()
    var lastObservedRootUid by remember { mutableStateOf<String?>(null) }
    var pendingDriveUid by rememberSaveable(signedInUid) { mutableStateOf<String?>(null) }
    val driveConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val uid = pendingDriveUid
        pendingDriveUid = null
        DriveAccess.consentResult(
            initiatingUid = uid,
            currentUid = auth.currentUidOrNull(),
            approved = result.resultCode == android.app.Activity.RESULT_OK,
        ) { initiating -> auth.driveAccess.finishConsent(initiating, result.data) }?.let { ready ->
            driveAuthState = if (ready) {
                DriveAuthorizationState.Granted
            } else {
                DriveAuthorizationState.DeferredLocalOnly(showPrompt = true)
            }
        }
    }

    LaunchedEffect(signedInUid) {
        if (signedInUid == null || (lastObservedRootUid != null && lastObservedRootUid != signedInUid)) {
            container.bootstrapCoordinator.reset()
        }
        lastObservedRootUid = signedInUid
    }
    LaunchedEffect(signedInUid, driveReady) {
        container.setDriveConsentReady(signedInUid, driveReady)
    }

    LaunchedEffect(signedInUid, driveAttempt) {
        if (signedInUid == null) {
            container.bootstrapCoordinator.reset()
        } else if (auth.isDemoSession()) {
            driveAuthState = DriveAuthorizationState.Granted
        } else if (pendingDriveUid != signedInUid) {
            driveAuthState = DriveAuthorizationState.Checking
            try {
                val consent = auth.driveAccess.consent(signedInUid)
                if (consent == null) {
                    driveAuthState = DriveAuthorizationState.Granted
                } else {
                    pendingDriveUid = signedInUid
                    driveConsent.launch(IntentSenderRequest.Builder(consent.intentSender).build())
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                pendingDriveUid = null
                driveAuthState = DriveAuthorizationState.DeferredLocalOnly(showPrompt = true)
            }
        }
    }
    LaunchedEffect(signedInUid, driveAuthState, isOnline) {
        when (val state = driveAuthState) {
            is DriveAuthorizationState.Granted -> if (signedInUid != null) {
                val currentBootstrap = container.bootstrapCoordinator.state.value
                val needsBootstrap = currentBootstrap.bootstrappedUid != signedInUid ||
                    currentBootstrap.stage != LoggedInBootstrapStage.READY
                if (needsBootstrap) {
                    runCatching { container.bootstrapCoordinator.bootstrapForUser(signedInUid, forceRefresh = true) }
                }
                if (!auth.isDemoSession()) {
                    runCatching { container.cloud.userRepository.restorePrivateAvatar(signedInUid) }
                    runCatching { container.cloud.messageRepository.collectDeliveredFiles(signedInUid) }
                }
            }
            is DriveAuthorizationState.DeferredLocalOnly -> if (signedInUid != null && !state.showPrompt) {
                // Still bootstrap PKI keys locally when Drive consent is deferred so PhoneLinkDialog works (F203).
                val currentBootstrap = container.bootstrapCoordinator.state.value
                if (currentBootstrap.keysReadyUid != signedInUid) {
                    runCatching { container.bootstrapCoordinator.bootstrapLocalOnlyForUser(signedInUid) }
                }
            }
            DriveAuthorizationState.Checking -> Unit
        }
    }
    if ((driveAuthState as? DriveAuthorizationState.DeferredLocalOnly)?.showPrompt == true) {
        AlertDialog(
            onDismissRequest = { driveAuthState = DriveAuthorizationState.DeferredLocalOnly(showPrompt = false) },
            title = { Text("Google Drive sync is off") },
            text = { Text("Allow Flashpaper to save private data and encrypted media in your Google Drive. You can still use files already on this phone.") },
            confirmButton = {
                TextButton(onClick = { driveAuthState = DriveAuthorizationState.Checking; driveAttempt++ }) { Text("Try Again") }
            },
            dismissButton = {
                TextButton(onClick = { driveAuthState = DriveAuthorizationState.DeferredLocalOnly(showPrompt = false) }) {
                    Text("Later")
                }
            },
        )
    }

    val hostActivity = remember(context) { context.findHostActivity() }
    val googleWebClientId = remember(context) { resolveGoogleWebClientId(context) }
    val requestGoogleSignIn: (suspend () -> Result<FlashUser>)? =
        remember(hostActivity, googleWebClientId, container.cloud.authRepository, openedInvite) {
            if (hostActivity != null && !googleWebClientId.isNullOrBlank()) {
                {
                    container.cloud.authRepository.signInWithCredentialManager(
                        activityContext = hostActivity,
                        serverClientId = googleWebClientId,
                    )
                }
            } else if (openedInvite) {
                // A null callback would sign in to the offline demo automatically.
                { Result.failure(IllegalStateException("Google Sign-In is unavailable on this device.")) }
            } else {
                null
            }
        }

    val destination = if (!preferencesHydrated) {
        RootDestination.LOADING
    } else {
        resolveRootDestination(
            authState = authState,
            onboardingCompleted = onboardingCompleted,
            hasSeenOnboarding = hasSeenOnboarding,
        )
    }

    when (destination) {
        RootDestination.LOADING -> {
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .background(FlashpaperColors.BackgroundDark),
            )
        }

        RootDestination.ONBOARDING -> {
            OnboardingScreen(
                authRepository = container.cloud.authRepository,
                userRepository = container.cloud.userRepository,
                preferencesRepository = container.cloud.preferencesRepository,
                haptics = container.haptics,
                onOnboardingComplete = { hasSeenOnboarding = true },
                modifier = modifier,
                suggestedProfileName = container.cloud.authRepository::suggestedProfileName,
                onProfileSetupSkipped = { user ->
                    persistOnboardingProfileSkip(container.cloud.authRepository, user)
                },
                onProfileSetupCompleted = { user ->
                    persistOnboardingProfileSkip(container.cloud.authRepository, user)
                },
                profileSaveScope = container.profileSaveScope,
                onSensorPermissionLaunched = { setting, permissions ->
                    SensorPermissionRequestTracker.forContext(context)
                        .recordLaunch(setting, permissions)
                },
                groupCapturePreferencesStore = container.sensorPreferencesStore,
                requestGoogleSignIn = requestGoogleSignIn,
                enableDemoSignInFallback = !openedInvite,
            )
        }

        RootDestination.LOGGED_OUT -> {
            LoggedOutScreen(
                authRepository = container.cloud.authRepository,
                haptics = container.haptics,
                modifier = modifier,
                requestGoogleSignIn = requestGoogleSignIn,
                onSignedIn = {},
                enableDemoSignInFallback = !openedInvite,
            )
        }

        RootDestination.PROFILE_SETUP -> {
            val user = signedInState?.user
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .background(FlashpaperColors.BackgroundDark),
            ) {
                if (user != null) {
                    ProfileSetupSheet(
                        user = user,
                        userRepository = container.cloud.userRepository,
                        haptics = container.haptics,
                        mode = ProfileSetupMode.SETUP,
                        suggestedName = container.cloud.authRepository.suggestedProfileName(),
                        onFinalizeSetup = { completedUser ->
                            container.cloud.authRepository.updateCachedUser(
                                user = completedUser,
                                markProfileSetupComplete = true,
                            )
                        },
                        onComplete = {},
                        onDismiss = {
                            scope.launch {
                                container.cloud.authRepository.updateCachedUser(
                                    user = user,
                                    markProfileSetupComplete = true,
                                )
                            }
                        },
                        saveScope = container.profileSaveScope,
                    )
                }
            }
        }

        RootDestination.MAIN_CAMERA -> {
            val user = signedInState?.user
            if (user != null) {
                if (phoneLink != null &&
                    hiddenPhoneLink != phoneLink &&
                    bootstrap.keysReadyUid == user.uid
                ) {
                    PhoneLinkDialog(
                        text = phoneLink,
                        previewPhoneLink = container.cloud.peerPush::previewPhoneLink,
                        joinPhoneLink = container.cloud.peerPush::joinPhoneLink,
                        dismiss = { onDismissPhoneLink(phoneLink) },
                        onCloseWithoutClearing = { hiddenPhoneLink = phoneLink },
                    )
                } else if (pendingLegacyConfirmationUrls.isNotEmpty() &&
                    driveReady &&
                    bootstrap.keysReadyUid == user.uid &&
                    !auth.isDemoSession()
                ) {
                    val inviteUrl = pendingLegacyConfirmationUrls.first()
                    LegacyInviteConfirmationDialog(
                        inviteUrl = inviteUrl,
                        previewGroupName = container.cloud.groupRepository::previewInviteGroupName,
                        onConfirm = {
                            container.cloud.groupRepository.invitationInbox.confirmPendingInvite(inviteUrl)
                            container.cloud.groupRepository.processPendingInvites()
                        },
                        onDismiss = {
                            container.cloud.groupRepository.invitationInbox.dismissPendingInvite(inviteUrl)
                        },
                    )
                }
                Box(modifier = modifier.fillMaxSize()) {
                    FlashpaperMainNavHost(
                        container = container,
                        signedInUser = user,
                        loadingGroups = (driveAuthState is DriveAuthorizationState.Checking) ||
                            pendingDriveUid == user.uid ||
                            (driveReady && (
                                bootstrap.bootstrappedUid != user.uid ||
                                    bootstrap.stage == LoggedInBootstrapStage.BOOTSTRAPPING_KEYS ||
                                    bootstrap.stage == LoggedInBootstrapStage.SYNCING_GROUPS
                                )),
                        openInboxRequestCount = openInboxRequestCount,
                        onConsumeOpenInboxRequest = onConsumeOpenInboxRequest,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!auth.isDemoSession() &&
                        driveAuthState == DriveAuthorizationState.DeferredLocalOnly(showPrompt = false)
                    ) {
                        Surface(
                            color = FlashpaperColors.SurfaceDark.copy(alpha = 0.94f),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 10.dp)
                                .fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Google Drive sync is off",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                )
                                TextButton(
                                    onClick = {
                                        driveAuthState = DriveAuthorizationState.Checking
                                        driveAttempt++
                                    },
                                ) {
                                    Text(text = "Enable", color = FlashpaperColors.SelectionBlue)
                                }
                            }
                        }
                    }
                }
            } else {
                Box(
                    modifier = modifier
                        .fillMaxSize()
                        .background(FlashpaperColors.BackgroundDark),
                )
            }
        }
    }
}

@Composable
private fun FlashpaperMainNavHost(
    container: FlashpaperAppContainer,
    signedInUser: FlashUser,
    loadingGroups: Boolean,
    openInboxRequestCount: Int,
    onConsumeOpenInboxRequest: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = container.appContext
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()

    val cameraController = remember(appContext, container.haptics) {
        FlashCameraController(
            context = appContext,
            haptics = container.haptics,
            onBeforeStartRecording = { FlashpaperLaunchAudioEngine.current?.finish() },
        )
    }
    DisposableEffect(cameraController) {
        onDispose {
            cameraController.release()
        }
    }

    val savedTapStore = remember(signedInUser.uid) {
        container.savedTapStoreForCurrentUser()
    }

    var menuVisible by rememberSaveable(signedInUser.uid) { mutableStateOf(false) }

    val sensorPermissionRequests = remember(appContext) {
        SensorPermissionRequestTracker.forContext(appContext)
    }
    var requestedSensorPermissionGroups by rememberSaveable(signedInUser.uid) {
        mutableStateOf(
            SensorSetting.entries
                .filter(sensorPermissionRequests::hasRequested)
                .mapNotNull(SensorPermissionRequestTracker::permissionGroupKey)
                .distinct(),
        )
    }
    val hasRequestedSensorPermission: (SensorSetting) -> Boolean = { setting ->
        val groupKey = SensorPermissionRequestTracker.permissionGroupKey(setting)
        groupKey != null && (groupKey in requestedSensorPermissionGroups || sensorPermissionRequests.hasRequested(setting))
    }
    var pendingPermissionCallback by remember { mutableStateOf<(() -> Unit)?>(null) }

    val sensorPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        val callback = pendingPermissionCallback
        pendingPermissionCallback = null
        callback?.invoke()
    }

    val requestSensorPermission: (SensorSetting, () -> Unit) -> Unit = { setting, onResult ->
        val permissions = permissionsForSensor(setting)
        if (permissions.isEmpty()) {
            onResult()
        } else {
            pendingPermissionCallback = onResult
            try {
                sensorPermissionRequests.launchAndRecord(setting, permissions, sensorPermissionLauncher::launch)
                val newGroups = SensorPermissionRequestTracker.permissionGroupKeysFor(setting, permissions)
                requestedSensorPermissionGroups = (requestedSensorPermissionGroups + newGroups).distinct()
            } catch (error: Exception) {
                pendingPermissionCallback = null
                throw error
            }
        }
    }

    // Handle deep links from incoming tap notifications to open the Playback deck.
    LaunchedEffect(openInboxRequestCount, signedInUser.uid) {
        if (openInboxRequestCount <= 0) return@LaunchedEffect
        val targetUid = signedInUser.uid
        onConsumeOpenInboxRequest()
        scope.launch {
            runCatching { container.cloud.messageRepository.ensureLocalInboxLoaded(targetUid) }
            if (container.cloud.reachabilityMonitor.isOnline.value) {
                runCatching { container.cloud.messageRepository.syncInbox(silent = true, triggeredByPush = false) }
            }
            if (container.cloud.authRepository.currentUidOrNull() != targetUid) return@launch
            if (container.cloud.messageRepository.inboxTaps.value.isNotEmpty()) {
                val menuLocked = container.isDeletingAccount.value ||
                    container.cloud.pkiRepository.isResettingKeys.value ||
                    container.cloud.authRepository.isSigningOut.value
                if (!menuLocked) {
                    menuVisible = false
                }
                cameraController.detachMicrophoneForPlayback()
                navController.navigate(AppRoutes.PLAYBACK) {
                    launchSingleTop = true
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark),
    ) {
        NavHost(
            navController = navController,
            startDestination = AppRoutes.CAMERA,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable(AppRoutes.CAMERA) {
                val cameraViewModel: CameraViewModel = viewModel(
                    key = "camera_${signedInUser.uid}",
                    factory = remember(container, savedTapStore) {
                        CameraViewModel.Factory(
                            groupRepository = container.cloud.groupRepository,
                            messageRepository = container.cloud.messageRepository,
                            userRepository = container.cloud.userRepository,
                            appPreferencesRepository = container.cloud.preferencesRepository,
                            savedTapRepository = savedTapStore,
                            reachabilityMonitor = container.cloud.reachabilityMonitor,
                            haptics = container.haptics,
                            sensorPreferencesStore = container.sensorPreferencesStore,
                            sensorCoordinator = container.sensorCoordinator,
                            motionSensor = container.motionSensor,
                            locationSensor = container.locationSensor,
                            musicCoordinator = container.musicCoordinator,
                            sensorAccessProvider = AndroidSensorAccessProvider(
                                context = appContext,
                                motionSensor = container.motionSensor,
                                locationSensor = container.locationSensor,
                                hasRequestedBefore = hasRequestedSensorPermission,
                                activityProvider = { container.currentForegroundActivity() },
                            ),
                            mediaProcessor = AndroidCaptureMediaProcessor(context = appContext),
                            autoSaver = AndroidCaptureAutoSaver(
                                context = appContext,
                                savedTapRepository = savedTapStore,
                            ),
                            tempDirectory = MediaStoragePaths.outboxDirectory(appContext.filesDir, signedInUser.uid),
                            initialAccountUid = signedInUser.uid,
                            onReleaseSoundtrackLease = { uri -> VideoSoundtrack.releaseExportUse(appContext, uri) },
                        )
                    },
                )

                CameraScreen(
                    viewModel = cameraViewModel,
                    loadingGroups = loadingGroups,
                    cameraController = cameraController,
                    menuVisible = menuVisible,
                    onOpenMenu = { menuVisible = true },
                    onOpenPlayback = {
                        cameraController.detachMicrophoneForPlayback()
                        navController.navigate(AppRoutes.PLAYBACK) {
                            launchSingleTop = true
                        }
                    },
                    haptics = container.haptics,
                    currentUserUid = signedInUser.uid,
                    onRequestSensorPermission = { setting ->
                        requestSensorPermission(setting) {
                            cameraViewModel.onPermissionResultChanged()
                        }
                    },
                    onOpenAppSettings = { openAndroidAppSettings(context) },
                    onConnectSpotify = {
                        scope.launch {
                            // A rejected begin means another attempt is already in flight: leave it alone.
                            val authorization = runCatching {
                                container.spotifyClient.beginAuthorization()
                            }.getOrNull() ?: return@launch
                            // Cancels only this attempt when the Custom Tab cannot be launched.
                            container.spotifyClient.launchAuthorizationInCustomTab(
                                context = context,
                                authorization = authorization,
                            )
                        }
                    },
                    onOpenMusicApp = { provider ->
                        when (provider) {
                            MusicProviderType.SPOTIFY -> SpotifyAuthAndApiClient.openTrackInSpotify(context)
                            MusicProviderType.YOUTUBE_MUSIC,
                            MusicProviderType.AUTOMATIC,
                            -> container.youtubeMusicController.openTrack()
                        }
                    },
                    onRequestNotificationAccess = {
                        YouTubeMusicController.openNotificationListenerSettings(context)
                    },
                )
            }

            composable(AppRoutes.PLAYBACK) {
                DisposableEffect(cameraController) {
                    cameraController.detachMicrophoneForPlayback()
                    onDispose {
                        cameraController.restoreMicrophone()
                    }
                }

                val playbackViewModel: PlaybackViewModel = viewModel(
                    factory = remember(container, savedTapStore) {
                        PlaybackViewModel.factory(
                            source = PlaybackSource.INBOX,
                            messageRepository = container.cloud.messageRepository,
                            savedTapRepository = savedTapStore,
                            weatherRepository = container.weatherClient,
                            mediaExporter = container.mediaStoreExporter,
                            haptics = container.haptics,
                            userRepository = container.cloud.userRepository,
                            viewerLocationFlow = container.locationSensor.lastKnownLocation,
                            groups = container.cloud.groupRepository.groups,
                            persistenceScope = container.playbackPersistenceScope,
                        )
                    },
                )

                val isOnline by container.cloud.reachabilityMonitor.isOnline.collectAsStateWithLifecycle()

                PlaybackScreen(
                    viewModel = playbackViewModel,
                    onReturnToCamera = {
                        cameraController.restoreMicrophone()
                        navController.popBackStack(AppRoutes.CAMERA, inclusive = false)
                    },
                    haptics = container.haptics,
                    isOnline = isOnline,
                )
            }
        }

        if (menuVisible) {
            FlashpaperMenu(
                container = container,
                signedInUser = signedInUser,
                savedTapStore = savedTapStore,
                hasRequestedPermission = hasRequestedSensorPermission,
                requestSensorPermission = requestSensorPermission,
                onDismiss = { menuVisible = false },
            )
        }

        // Permanent incoming group-invitation error alert (1:1 Apple GroupInvitationInbox parity)
        InvitationErrorOverlay(
            invitationInbox = container.cloud.groupRepository.invitationInbox,
        )
    }
}

@Composable
private fun FlashpaperMenu(
    container: FlashpaperAppContainer,
    signedInUser: FlashUser,
    savedTapStore: SavedTapStore,
    hasRequestedPermission: (SensorSetting) -> Boolean,
    requestSensorPermission: (SensorSetting, () -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = container.appContext
    val navController = rememberNavController()
    var showEditProfileSheet by remember { mutableStateOf(false) }
    var createdGroupId by rememberSaveable(signedInUser.uid) { mutableStateOf<String?>(null) }
    var isGroupEditorBusy by remember(signedInUser.uid) { mutableStateOf(false) }
    var isSavedTapsDeleting by remember(signedInUser.uid) { mutableStateOf(false) }

    val isResettingKeys by container.cloud.pkiRepository.isResettingKeys.collectAsStateWithLifecycle()
    val isDeletingAccount by container.isDeletingAccount.collectAsStateWithLifecycle()
    val isSigningOut by container.cloud.authRepository.isSigningOut.collectAsStateWithLifecycle()
    val menuDismissible = !isResettingKeys && !isDeletingAccount && !isSigningOut && !isGroupEditorBusy && !isSavedTapsDeleting

    CameraMenuSheet(
        dismissible = menuDismissible,
        onDismiss = {
            // Release any child destinations (including active pairing) when dragged away.
            navController.popBackStack(AppRoutes.MENU, inclusive = true)
            onDismiss()
        },
    ) { closeSheet ->
        NavHost(
            navController = navController,
            startDestination = AppRoutes.MENU,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable(AppRoutes.MENU) {
                val menuScope = rememberCoroutineScope()
                val resolvedMusicProviderFlow = remember(container.musicCoordinator, menuScope) {
                    container.musicCoordinator.state
                        .map { it.activeProvider }
                        .stateIn(
                            scope = menuScope,
                            started = SharingStarted.Eagerly,
                            initialValue = container.musicCoordinator.state.value.activeProvider,
                        )
                }
                val autoFlushPolicyFlow = remember(container.cloud.messageRepository, menuScope) {
                    container.cloud.messageRepository.autoFlushPolicy
                        .map { it.toMenuAutoFlushPolicy() }
                        .stateIn(
                            scope = menuScope,
                            started = SharingStarted.Eagerly,
                            initialValue = container.cloud.messageRepository.autoFlushPolicy.value.toMenuAutoFlushPolicy(),
                        )
                }
                val googleWebClientId = remember(context) { resolveGoogleWebClientId(context) }
                val menuController = remember(container, resolvedMusicProviderFlow, autoFlushPolicyFlow, menuScope, googleWebClientId) {
                    MenuController(
                        createInviteLink = container.cloud.peerPush::createPhoneLink,
                        appPreferences = container.cloud.preferencesRepository,
                        userRepository = container.cloud.userRepository,
                        groupRepository = container.cloud.groupRepository,
                        messageRepository = container.cloud.messageRepository,
                        authRepository = container.cloud.authRepository,
                        haptics = container.haptics,
                        resolvedMusicProviderFlow = resolvedMusicProviderFlow,
                        initialAutoFlushPolicy = autoFlushPolicyFlow.value,
                        autoFlushPolicyFlow = autoFlushPolicyFlow,
                        // MenuController awaits this write, then runs the automatic flush itself.
                        onAutoFlushPolicyChanged = { policy ->
                            container.cloud.messageRepository.setAutoFlushPolicy(
                                policy.toCloudAutoFlushPolicy(),
                            )
                        },
                        onManualFlush = { window ->
                            container.cloud.messageRepository.flushForMenu(window)
                        },
                        onDeleteAccount = {
                            container.deleteAccount(googleWebClientId = googleWebClientId)
                        },
                        externalDeletingAccountFlow = container.isDeletingAccount,
                        scope = menuScope,
                    )
                }

                MenuScreen(
                    controller = menuController,
                    onClose = closeSheet,
                    onEditProfile = { showEditProfileSheet = true },
                    onNavigateMyGroups = {
                        navController.navigate(AppRoutes.MY_GROUPS) { launchSingleTop = true }
                    },
                    onNavigateSavedTaps = {
                        navController.navigate(AppRoutes.SAVED_TAPS) { launchSingleTop = true }
                    },
                    onNavigateTapToPair = {
                        navController.navigate(AppRoutes.proximityPairingRoute(null)) { launchSingleTop = true }
                    },
                    onNavigateSearchContacts = {
                        navController.navigate(AppRoutes.CONTACT_SEARCH) { launchSingleTop = true }
                    },
                    onNavigateSensors = {
                        navController.navigate(AppRoutes.SENSOR_SETTINGS) { launchSingleTop = true }
                    },
                    onNavigateMusic = {
                        navController.navigate(AppRoutes.MUSIC_SETTINGS) { launchSingleTop = true }
                    },
                    onNavigateWeatherDataSources = {
                        navController.navigate(AppRoutes.WEATHER_SOURCES) { launchSingleTop = true }
                    },
                    onNavigateResetKeys = {
                        navController.navigate(AppRoutes.RESET_KEYS) { launchSingleTop = true }
                    },
                    onSignedOut = {
                        container.bootstrapCoordinator.reset()
                    },
                    haptics = container.haptics,
                )
            }

            composable(AppRoutes.MY_GROUPS) {
                MyGroupsScreen(
                    createdGroupId = createdGroupId,
                    onCreatedGroupOpened = { createdGroupId = null },
                    peerNotifications = container.cloud.peerPush,
                    groupRepository = container.cloud.groupRepository,
                    haptics = container.haptics,
                    currentUserUid = signedInUser.uid,
                    onNavigateBack = { navController.popBackStack() },
                    onCreateGroup = {
                        navController.navigate(AppRoutes.GROUP_EDITOR) { launchSingleTop = true }
                    },
                    onEditGroup = { group ->
                        navController.navigate(AppRoutes.groupEditorRoute(group.id)) {
                            launchSingleTop = true
                        }
                    },
                    onOpenPairing = { group ->
                        navController.navigate(AppRoutes.proximityPairingRoute(group?.id)) {
                            launchSingleTop = true
                        }
                    },
                )
            }

            composable(AppRoutes.GROUP_EDITOR) {
                GroupEditorScreen(
                    groupRepository = container.cloud.groupRepository,
                    existingGroup = null,
                    mode = GroupEditorMode.Create,
                    haptics = container.haptics,
                    currentUserUid = signedInUser.uid,
                    onDismiss = { navController.popBackStack() },
                    onSaved = { group ->
                        createdGroupId = group.id
                        navController.popBackStack()
                    },
                    onDeleted = { navController.popBackStack() },
                    onBusyChanged = { isGroupEditorBusy = it },
                )
            }

            composable(
                route = AppRoutes.GROUP_EDITOR_ARG,
                arguments = listOf(
                    navArgument(AppRoutes.GROUP_ID_ARG) {
                        type = NavType.StringType
                    },
                ),
            ) { backStackEntry ->
                // NavType.StringType already URI-decodes route arguments once; never double-decode.
                val groupId = backStackEntry.arguments?.getString(AppRoutes.GROUP_ID_ARG)
                if (groupId.isNullOrBlank()) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                    return@composable
                }
                val groups by container.cloud.groupRepository.groups.collectAsStateWithLifecycle()
                val existingGroup = groups.firstOrNull { it.id == groupId }

                GroupEditorScreen(
                    groupRepository = container.cloud.groupRepository,
                    existingGroup = existingGroup,
                    mode = GroupEditorMode.Edit(groupId),
                    peerNotifications = container.cloud.peerPush,
                    haptics = container.haptics,
                    currentUserUid = signedInUser.uid,
                    onDismiss = { navController.popBackStack() },
                    onSaved = { navController.popBackStack() },
                    onDeleted = { navController.popBackStack() },
                    onBusyChanged = { isGroupEditorBusy = it },
                )
            }

            composable(AppRoutes.PROXIMITY_PAIRING) {
                ProximityPairingScreen(
                    pairingCloudRepository = container.cloud.groupRepository,
                    groupRepository = container.cloud.groupRepository,
                    haptics = container.haptics,
                    pkiRepository = container.cloud.pkiRepository,
                    peerNotifications = container.cloud.peerPush,
                    userRepository = container.cloud.userRepository,
                    messageRepository = container.cloud.messageRepository,
                    currentUserUid = signedInUser.uid,
                    initialGroup = null,
                    initialGroupId = null,
                    onDismiss = { navController.popBackStack() },
                )
            }

            composable(
                route = AppRoutes.PROXIMITY_PAIRING_ARG,
                arguments = listOf(
                    navArgument(AppRoutes.GROUP_ID_ARG) {
                        type = NavType.StringType
                    },
                ),
            ) { backStackEntry ->
                val groupId = backStackEntry.arguments?.getString(AppRoutes.GROUP_ID_ARG)
                if (groupId.isNullOrBlank()) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                    return@composable
                }
                val initialGroup = remember(groupId) {
                    container.cloud.groupRepository.groups.value.firstOrNull { it.id == groupId }
                }
                ProximityPairingScreen(
                    pairingCloudRepository = container.cloud.groupRepository,
                    groupRepository = container.cloud.groupRepository,
                    haptics = container.haptics,
                    pkiRepository = container.cloud.pkiRepository,
                    peerNotifications = container.cloud.peerPush,
                    userRepository = container.cloud.userRepository,
                    messageRepository = container.cloud.messageRepository,
                    currentUserUid = signedInUser.uid,
                    initialGroup = initialGroup,
                    initialGroupId = groupId,
                    onDismiss = { navController.popBackStack() },
                )
            }

            composable(AppRoutes.CONTACT_SEARCH) {
                ContactSearchScreen(
                    createInviteLink = container.cloud.peerPush::createPhoneLink,
                    userRepository = container.cloud.userRepository,
                    groupRepository = container.cloud.groupRepository,
                    haptics = container.haptics,
                    canonicalPhoneLink = container.cloud.peerPush::canonicalPhoneLink,
                    onNavigateBack = { navController.popBackStack() },
                )
            }

            composable(AppRoutes.SAVED_TAPS) {
                val locationFix by container.locationSensor.lastKnownLocation
                    .collectAsStateWithLifecycle()
                val viewerLocation = locationFix
                    ?.takeIf { it.isValidCoordinates }
                    ?.let { it.latitude to it.longitude }

                SavedTapsRoute(
                    store = savedTapStore,
                    haptics = container.haptics,
                    onNavigateBack = { navController.popBackStack() },
                    weatherRepository = container.weatherClient,
                    viewerLocation = viewerLocation,
                    onOpenMusicUrl = { url -> openExternalUrl(context, url) },
                    exportScope = container.savedTapExportScope,
                    onBusyChanged = { isSavedTapsDeleting = it },
                )
            }

            composable(AppRoutes.SENSOR_SETTINGS) {
                val sensorScope = rememberCoroutineScope()
                val sharingStore = remember(container.cloud.preferencesRepository) {
                    AppPreferencesSensorGlobalSharingStore(container.cloud.preferencesRepository)
                }
                val controllerHolder = remember { arrayOfNulls<SensorSettingsController>(1) }
                val sensorController = remember(
                    sharingStore,
                    container.haptics,
                    container.weatherClient,
                    context,
                ) {
                    SensorSettingsController(
                        sharingStore = sharingStore,
                        accessProvider = { setting ->
                            resolveAndroidSensorAccess(
                                context = context,
                                setting = setting,
                                hasRequestedBefore = hasRequestedPermission(setting),
                                activity = container.currentForegroundActivity() ?: context.findHostActivity(),
                            )
                        },
                        haptics = container.haptics,
                        onAction = { action ->
                            when (action) {
                                is SensorSettingsAction.RequestPermission -> {
                                    requestSensorPermission(action.setting) {
                                        sensorScope.launch {
                                            controllerHolder[0]?.refreshPermissions()
                                        }
                                    }
                                }
                                SensorSettingsAction.OpenAppSettings -> openAndroidAppSettings(context)
                            }
                        },
                        weatherAttribution = container.weatherClient.attribution,
                        scope = sensorScope,
                    ).also { controllerHolder[0] = it }
                }

                SensorSettingsScreen(
                    controller = sensorController,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenWeatherDataSources = {
                        navController.navigate(AppRoutes.WEATHER_SOURCES) { launchSingleTop = true }
                    },
                    onOpenAppSettings = { openAndroidAppSettings(context) },
                    haptics = container.haptics,
                )
            }

            composable(AppRoutes.WEATHER_SOURCES) {
                WeatherDataSourcesScreen(
                    onNavigateBack = { navController.popBackStack() },
                    attribution = container.weatherClient.attribution,
                    onOpenAttributionUrl = { url -> openExternalUrl(context, url) },
                    haptics = container.haptics,
                )
            }

            composable(AppRoutes.MUSIC_SETTINGS) {
                LaunchedEffect(container.musicCoordinator) {
                    container.musicCoordinator.refresh()
                }
                val musicScope = rememberCoroutineScope()
                val musicPreferenceStore = remember(container.cloud.preferencesRepository) {
                    AppPreferencesMusicPreferenceStore(container.cloud.preferencesRepository)
                }
                val spotifyConnector = remember(container.spotifyClient, context) {
                    SpotifyClientAccountConnector(
                        spotifyClient = container.spotifyClient,
                        context = context,
                    )
                }
                val musicController = remember(
                    musicPreferenceStore,
                    spotifyConnector,
                    container.haptics,
                    container.youtubeMusicController,
                    container.musicCoordinator,
                    musicScope,
                ) {
                    MusicSettingsController(
                        preferenceStore = musicPreferenceStore,
                        spotifyConnector = spotifyConnector,
                        haptics = container.haptics,
                        notificationAccessProvider = { container.youtubeMusicController.hasNotificationAccess },
                        youtubeMusicPlayingProvider = { container.youtubeMusicController.nowPlaying.value.isPlaying },
                        youtubeMusicInstalledProvider = { container.youtubeMusicController.isInstalled },
                        spotifyInstalledProvider = { SpotifyAuthAndApiClient.isSpotifyInstalled(appContext) },
                        otherAudioPlayingProvider = { container.youtubeMusicController.isOtherAudioPlaying },
                        onAttachmentCleared = { container.musicCoordinator.clearAttachment() },
                        scope = musicScope,
                    )
                }

                MusicSettingsScreen(
                    controller = musicController,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenNotificationAccessSettings = {
                        YouTubeMusicController.openNotificationListenerSettings(context)
                    },
                    haptics = container.haptics,
                )
            }

            composable(AppRoutes.RESET_KEYS) {
                val resetKeysController = remember(container.cloud.pkiRepository, container.haptics) {
                    ResetKeysController(
                        pkiRepository = container.cloud.pkiRepository,
                        haptics = container.haptics,
                    )
                }

                ResetKeysScreen(
                    controller = resetKeysController,
                    onNavigateBack = { navController.popBackStack() },
                    onResetSuccess = { navController.popBackStack() },
                )
            }
        }

        // Modal Profile Edit Sheet launched from Menu
        if (showEditProfileSheet) {
            EditProfileOverlay(
                container = container,
                signedInUser = signedInUser,
                onDismiss = { showEditProfileSheet = false },
            )
        }
    }
}

@Composable
private fun EditProfileOverlay(
    container: FlashpaperAppContainer,
    signedInUser: FlashUser,
    onDismiss: () -> Unit,
) {
    val currentUser by container.cloud.userRepository.currentUser.collectAsStateWithLifecycle()
    ProfileSetupSheet(
        user = currentUser ?: signedInUser,
        userRepository = container.cloud.userRepository,
        haptics = container.haptics,
        mode = ProfileSetupMode.EDIT,
        suggestedName = container.cloud.authRepository.suggestedProfileName(),
        onComplete = { onDismiss() },
        onDismiss = onDismiss,
        saveScope = container.profileSaveScope,
    )
}

@Composable
private fun InvitationErrorOverlay(
    invitationInbox: com.joeblau.flashpaper.core.cloud.GroupInvitationInbox,
) {
    val inviteErrorState by invitationInbox.errorMessage.collectAsStateWithLifecycle()
    val inviteErrorText = inviteErrorState
    if (!inviteErrorText.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { invitationInbox.clearErrorMessage() },
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.85f),
            title = { Text("Join Group") },
            text = { Text(inviteErrorText) },
            confirmButton = {
                TextButton(
                    onClick = { invitationInbox.clearErrorMessage() },
                ) {
                    Text("OK", color = FlashpaperColors.SelectionBlue)
                }
            },
        )
    }
}

@Volatile
private var cachedGoogleWebClientId: String? = null

@Volatile
private var googleWebClientIdResolved: Boolean = false

private fun resolveGoogleWebClientId(context: Context): String? {
    BuildConfig.GOOGLE_WEB_CLIENT_ID.trim().takeIf { it.isNotEmpty() }?.let { return it }
    if (googleWebClientIdResolved) return cachedGoogleWebClientId
    val resolved = runCatching {
        val resId = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        if (resId == 0) null else context.getString(resId).trim().takeIf { it.isNotEmpty() }
    }.getOrNull()
    cachedGoogleWebClientId = resolved
    googleWebClientIdResolved = true
    return resolved
}

internal fun permissionsForSensor(setting: SensorSetting): Array<String> = when (setting) {
    SensorSetting.MOTION -> arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)
    SensorSetting.LOCATION,
    SensorSetting.WEATHER,
    -> arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )
    SensorSetting.LOCK -> emptyArray()
}

/** Menu flush: a partial deletion is a failure, never a success toast with only the deleted count. */
internal suspend fun CloudMessageRepository.flushForMenu(window: MenuMessageFlushWindow): Result<Int> =
    flushUndownloadedMessagesCompletely(window.toCloudMessageFlushWindow())

private fun MenuMessageFlushWindow.toCloudMessageFlushWindow(): CloudMessageFlushWindow = when (this) {
    MenuMessageFlushWindow.ONE_WEEK -> CloudMessageFlushWindow.ONE_WEEK
    MenuMessageFlushWindow.ONE_MONTH -> CloudMessageFlushWindow.ONE_MONTH
    MenuMessageFlushWindow.ONE_YEAR -> CloudMessageFlushWindow.ONE_YEAR
    MenuMessageFlushWindow.ALL -> CloudMessageFlushWindow.ALL
}

private fun CloudAutoFlushPolicy.toMenuAutoFlushPolicy(): MenuAutoFlushPolicy = when (this) {
    CloudAutoFlushPolicy.OFF -> MenuAutoFlushPolicy.OFF
    CloudAutoFlushPolicy.ONE_WEEK -> MenuAutoFlushPolicy.ONE_WEEK
    CloudAutoFlushPolicy.ONE_MONTH -> MenuAutoFlushPolicy.ONE_MONTH
    CloudAutoFlushPolicy.ONE_YEAR -> MenuAutoFlushPolicy.ONE_YEAR
}

private fun MenuAutoFlushPolicy.toCloudAutoFlushPolicy(): CloudAutoFlushPolicy = when (this) {
    MenuAutoFlushPolicy.OFF -> CloudAutoFlushPolicy.OFF
    MenuAutoFlushPolicy.ONE_WEEK -> CloudAutoFlushPolicy.ONE_WEEK
    MenuAutoFlushPolicy.ONE_MONTH -> CloudAutoFlushPolicy.ONE_MONTH
    MenuAutoFlushPolicy.ONE_YEAR -> CloudAutoFlushPolicy.ONE_YEAR
}

@Composable
internal fun LegacyInviteConfirmationDialog(
    inviteUrl: String,
    previewGroupName: suspend (String) -> String?,
    onConfirm: suspend () -> Unit,
    onDismiss: suspend () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var groupName by remember(inviteUrl) { mutableStateOf<String?>(null) }
    var loadingPreview by remember(inviteUrl) { mutableStateOf(true) }
    var busy by remember(inviteUrl) { mutableStateOf(false) }

    LaunchedEffect(inviteUrl) {
        loadingPreview = true
        groupName = runCatching { previewGroupName(inviteUrl) }.getOrNull()
        loadingPreview = false
    }

    val title = groupName?.takeIf { it.isNotBlank() }?.let { "Join “$it”?" } ?: "Join Group?"
    AlertDialog(
        onDismissRequest = {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        onDismiss()
                    } finally {
                        busy = false
                    }
                }
            }
        },
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = Color.White.copy(alpha = 0.85f),
        title = { Text(title) },
        text = {
            Text(
                if (loadingPreview) {
                    "Checking group invitation…"
                } else {
                    "Only join if you trust the person who sent you this link. Members can see your name and profile photo."
                },
            )
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            onDismiss()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text("Cancel", color = Color.White)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            onConfirm()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(
                    text = if (busy) "Joining…" else "Join Group",
                    color = FlashpaperColors.SelectionBlue,
                )
            }
        },
    )
}

@Composable
internal fun PhoneLinkDialog(
    text: String,
    previewPhoneLink: (String) -> String?,
    joinPhoneLink: suspend (String) -> Unit,
    dismiss: () -> Unit,
    onCloseWithoutClearing: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val title = remember(text, previewPhoneLink) { previewPhoneLink(text) }
    var busy by remember(text) { mutableStateOf(false) }
    var result by remember(text) { mutableStateOf<String?>(null) }
    val canJoin = title != null && result == null
    val hasTransientError = title != null && result != null
    fun attemptJoin() {
        busy = true
        result = null
        scope.launch {
            try {
                joinPhoneLink(text)
                dismiss()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                result = "Couldn’t join. Check your connection or ask for a fresh link."
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = {
            if (!busy) {
                if (hasTransientError) onCloseWithoutClearing() else dismiss()
            }
        },
        title = { Text(if (canJoin) "Join “$title”?" else "Group Invitation") },
        text = {
            Text(
                result ?: if (title == null) {
                    "This link is invalid or expired. Ask for a new invitation."
                } else {
                    "Only join if you trust the sender. Keep both phones online to finish connecting."
                },
            )
        },
        dismissButton = {
            if (canJoin) {
                TextButton(onClick = dismiss, enabled = !busy) { Text("Cancel") }
            } else if (hasTransientError) {
                TextButton(onClick = onCloseWithoutClearing, enabled = !busy) { Text("OK") }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                when {
                    canJoin || hasTransientError -> attemptJoin()
                    else -> dismiss()
                }
            }) {
                Text(
                    when {
                        busy -> "Joining…"
                        canJoin -> "Join Group"
                        hasTransientError -> "Try Again"
                        else -> "OK"
                    },
                )
            }
        },
    )
}
