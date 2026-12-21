package com.joeblau.flashpaper

import android.Manifest
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText as hasTextSemantics
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.cloud.GoogleAuthRepository
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.feature.auth.OnboardingEnvironment
import com.joeblau.flashpaper.feature.auth.OnboardingPermissionState
import com.joeblau.flashpaper.feature.auth.OnboardingScreen
import com.joeblau.flashpaper.feature.auth.OnboardingStep
import com.joeblau.flashpaper.feature.auth.ProfileSetupContent
import com.joeblau.flashpaper.feature.auth.RootDestination
import com.joeblau.flashpaper.feature.auth.resolveRootDestination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingSkipAndSensorRequestTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun authRepository(): GoogleAuthRepository = GoogleAuthRepository(
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "auth_${UUID.randomUUID()}.preferences_pb") },
        ),
        scope = scope,
    )

    // C0491: skipping profile setup during onboarding must keep the root off PROFILE_SETUP.
    @Test
    fun skippingProfileSetupRoutesToMainCameraAfterOnboarding() {
        val auth = authRepository()
        val preferences = SkipTestPreferencesRepository()
        var completed = false
        var signedInUid: String? = null

        setOnboarding(
            auth = auth,
            preferences = preferences,
            onComplete = { completed = true },
            requestGoogleSignIn = {
                auth.signInDemoOffline("").onSuccess { signedInUid = it.uid }
            },
        )

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Your profile") }
        val signedIn = auth.authState.value as AuthState.SignedIn
        assertTrue(signedIn.needsProfileSetup)
        assertEquals(
            RootDestination.PROFILE_SETUP,
            resolveRootDestination(signedIn, onboardingCompleted = true),
        )

        tapNotNow()
        compose.waitUntil(timeoutMillis = 5_000) { completed }

        assertTrue(preferences.onboardingCompleted.value)
        assertEquals(
            RootDestination.MAIN_CAMERA,
            resolveRootDestination(auth.authState.value, preferences.onboardingCompleted.value),
        )
        assertFalse((auth.authState.value as AuthState.SignedIn).needsProfileSetup)
        assertTrue(runBlocking { auth.hasCompletedProfileSetup(signedInUid!!) })
    }

    // C0491: an unsaved skip must not let onboarding finish and bring PROFILE_SETUP back later.
    @Test
    fun unsavedProfileSkipKeepsSheetAndShowsError() {
        val auth = authRepository()
        val preferences = SkipTestPreferencesRepository()
        var completed = false
        val staleUser = FlashUser(uid = "stale-session", displayName = "Flashpaper User")

        setOnboarding(
            auth = auth,
            preferences = preferences,
            onComplete = { completed = true },
            // The repository never becomes SignedIn for this uid, so updateCachedUser returns false.
            requestGoogleSignIn = { Result.success(staleUser) },
        )

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Your profile") }
        tapNotNow()
        compose.waitUntil(timeoutMillis = 5_000) {
            hasText("Couldn’t save your profile choice. Please try again.")
        }
        compose.runOnIdle {
            assertFalse(completed)
            assertFalse(preferences.onboardingCompleted.value)
        }
        assertTrue(hasText("Your profile"))
        assertFalse(runBlocking { auth.hasCompletedProfileSetup(staleUser.uid) })
    }

    @Test
    fun persistOnboardingProfileSkipThrowsWhenSessionDoesNotMatch() = runBlocking {
        val auth = authRepository()
        val user = auth.signInDemoOffline("").getOrThrow()
        try {
            persistOnboardingProfileSkip(auth, user.copy(uid = "someone-else"))
            fail("Expected ProfileSetupSkipNotSavedException")
        } catch (_: ProfileSetupSkipNotSavedException) {
        }
        assertTrue((auth.authState.value as AuthState.SignedIn).needsProfileSetup)
        assertFalse(auth.hasCompletedProfileSetup("someone-else"))
    }

    // C0491: a saved skip suppresses the profile sheet when the same account signs in again.
    @Test
    fun savedProfileSkipSuppressesSheetOnLaterSignIn() {
        val auth = authRepository()
        runBlocking {
            val user = auth.signInDemoOffline("").getOrThrow()
            persistOnboardingProfileSkip(auth, user)
            auth.signOut()
        }
        val preferences = SkipTestPreferencesRepository()
        var completed = false
        var signInCalls = 0

        setOnboarding(
            auth = auth,
            preferences = preferences,
            onComplete = { completed = true },
            requestGoogleSignIn = {
                signInCalls += 1
                auth.signInDemoOffline("")
            },
        )

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { completed }
        assertEquals(1, signInCalls)
        assertFalse(hasText("Your profile"))
        assertEquals(
            RootDestination.MAIN_CAMERA,
            resolveRootDestination(auth.authState.value, preferences.onboardingCompleted.value),
        )
    }

    // C0498: onboarding's own LOCATION / MOTION / WEATHER launches must be recorded after launch.
    @Test
    fun onboardingSensorPermissionLaunchesAreRecordedInTracker() {
        val tracker = SensorPermissionRequestTracker(
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("test-${UUID.randomUUID()}", Context.MODE_PRIVATE),
        )
        val launchedInputs = mutableListOf<List<String>>()
        val launchCountAtRecord = mutableMapOf<SensorSetting, Int>()
        val registry = DenyingActivityResultRegistry(launchedInputs)
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val auth = authRepository()

        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                OnboardingScreen(
                    authRepository = auth,
                    userRepository = SkipTestUserRepository(),
                    preferencesRepository = SkipTestPreferencesRepository(),
                    haptics = RecordingHapticsEngine(),
                    onOnboardingComplete = {},
                    onSensorPermissionLaunched = { setting, permissions ->
                        launchCountAtRecord[setting] = launchedInputs.size
                        tracker.recordLaunch(setting, permissions)
                    },
                    initialStep = OnboardingStep.LOCATION,
                    environmentOverride = undecidedSensorEnvironment(),
                    reduceMotionOverride = true,
                )
            }
        }

        assertFalse(tracker.hasRequested(SensorSetting.LOCATION))
        compose.onNodeWithText("Allow Location").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Allow Activity Recognition") }
        assertTrue(tracker.hasRequested(SensorSetting.LOCATION))
        assertEquals(1, launchCountAtRecord[SensorSetting.LOCATION])
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            launchedInputs[0],
        )

        assertFalse(tracker.hasRequested(SensorSetting.MOTION))
        compose.onNodeWithText("Allow Activity Recognition").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Set Up Weather") }
        assertTrue(tracker.hasRequested(SensorSetting.MOTION))
        assertEquals(2, launchCountAtRecord[SensorSetting.MOTION])

        // F155: LOCATION and WEATHER share Android's single Location permission group, so
        // requesting LOCATION already records location permission prompt history for WEATHER.
        assertTrue(tracker.hasRequested(SensorSetting.WEATHER))
        compose.onNodeWithText("Set Up Weather").performScrollTo().performClick()
        compose.onNodeWithText("Share Weather").performClick()
        compose.waitUntil(timeoutMillis = 5_000) { launchedInputs.size == 3 }
        compose.runOnIdle {
            assertTrue(tracker.hasRequested(SensorSetting.WEATHER))
            assertEquals(3, launchCountAtRecord[SensorSetting.WEATHER])
        }
        assertFalse(tracker.hasRequested(SensorSetting.LOCK))
    }

    // C0498: the main nav host path records only after a launch succeeds and never for LOCK.
    @Test
    fun mainHostLaunchAndRecordSkipsEmptyPermissionsAndRecordsOnlyAfterLaunch() {
        val tracker = SensorPermissionRequestTracker(
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("test-${UUID.randomUUID()}", Context.MODE_PRIVATE),
        )
        var lockLaunches = 0
        assertFalse(
            tracker.launchAndRecord(SensorSetting.LOCK, permissionsForSensor(SensorSetting.LOCK)) {
                lockLaunches += 1
            },
        )
        assertEquals(0, lockLaunches)
        assertFalse(tracker.hasRequested(SensorSetting.LOCK))

        try {
            tracker.launchAndRecord(SensorSetting.MOTION, permissionsForSensor(SensorSetting.MOTION)) {
                throw IllegalStateException("launcher not registered")
            }
            fail("Expected the launch failure to propagate")
        } catch (_: IllegalStateException) {
        }
        assertFalse(tracker.hasRequested(SensorSetting.MOTION))

        var recordedDuringLaunch: Boolean? = null
        assertTrue(
            tracker.launchAndRecord(SensorSetting.LOCATION, permissionsForSensor(SensorSetting.LOCATION)) {
                recordedDuringLaunch = tracker.hasRequested(SensorSetting.LOCATION)
            },
        )
        assertEquals(false, recordedDuringLaunch)
        assertTrue(tracker.hasRequested(SensorSetting.LOCATION))
    }

    private fun setOnboarding(
        auth: GoogleAuthRepository,
        preferences: SkipTestPreferencesRepository,
        onComplete: () -> Unit,
        requestGoogleSignIn: suspend () -> Result<FlashUser>,
    ) {
        val userRepository = SkipTestUserRepository()
        val haptics = RecordingHapticsEngine()
        compose.setContent {
            OnboardingScreen(
                authRepository = auth,
                userRepository = userRepository,
                preferencesRepository = preferences,
                haptics = haptics,
                onOnboardingComplete = onComplete,
                onProfileSetupSkipped = { user -> persistOnboardingProfileSkip(auth, user) },
                profileSetupContent = { profileUser, suggestedName, onDone, onDismiss ->
                    ProfileSetupContent(
                        user = profileUser,
                        userRepository = userRepository,
                        haptics = haptics,
                        suggestedName = suggestedName,
                        onComplete = onDone,
                        onDismiss = onDismiss,
                    )
                },
                requestGoogleSignIn = requestGoogleSignIn,
                environmentOverride = finishedEnvironment(),
                reduceMotionOverride = true,
            )
        }
    }

    private fun tapNotNow() {
        compose.onNode(
            hasClickAction() and hasAnyDescendant(hasTextSemantics("Not Now")),
            useUnmergedTree = true,
        ).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun hasText(text: String): Boolean =
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun finishedEnvironment() = OnboardingEnvironment(
        hasCameraHardware = false,
        cameraPermission = OnboardingPermissionState.UNAVAILABLE,
        hasMicrophoneHardware = false,
        microphonePermission = OnboardingPermissionState.UNAVAILABLE,
        requiresNotificationPermission = false,
        notificationsPermission = OnboardingPermissionState.GRANTED,
        locationPermission = OnboardingPermissionState.DENIED,
        isMotionAvailable = false,
        motionPermission = OnboardingPermissionState.UNAVAILABLE,
        hasWeatherDecision = true,
        hasLocationDecision = true,
        hasMotionDecision = true,
    )

    private fun undecidedSensorEnvironment() = OnboardingEnvironment(
        hasCameraHardware = false,
        cameraPermission = OnboardingPermissionState.UNAVAILABLE,
        hasMicrophoneHardware = false,
        microphonePermission = OnboardingPermissionState.UNAVAILABLE,
        requiresNotificationPermission = false,
        notificationsPermission = OnboardingPermissionState.GRANTED,
        locationPermission = OnboardingPermissionState.NOT_DETERMINED,
        isMotionAvailable = true,
        motionPermission = OnboardingPermissionState.NOT_DETERMINED,
        hasWeatherDecision = false,
        hasLocationDecision = false,
        hasMotionDecision = false,
    )
}

/** Answers every permission launch as if the user denied the system dialog. */
private class DenyingActivityResultRegistry(
    private val launchedInputs: MutableList<List<String>>,
) : ActivityResultRegistry() {
    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        val result: Any = when (contract) {
            is ActivityResultContracts.RequestMultiplePermissions -> {
                @Suppress("UNCHECKED_CAST")
                val permissions = input as Array<String>
                launchedInputs += permissions.toList()
                permissions.associateWith { false }
            }
            else -> {
                launchedInputs += listOf(input as String)
                false
            }
        }
        dispatchResult(requestCode, result)
    }
}

private class SkipTestUserRepository : UserRepository {
    override val currentUser = MutableStateFlow<FlashUser?>(null)
    override val friends = MutableStateFlow<List<FlashUser>>(emptyList())

    override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
        Result.failure(UnsupportedOperationException())

    override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
}

private class SkipTestPreferencesRepository : AppPreferencesRepository {
    override val autoSaveEnabled = MutableStateFlow(false)
    override val visualizerEnabled = MutableStateFlow(false)
    override val onboardingCompleted = MutableStateFlow(false)
    override val musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
    override val globalSensorPauses = MutableStateFlow(GlobalSensorPauses())

    override suspend fun setAutoSave(enabled: Boolean) {
        autoSaveEnabled.value = enabled
    }

    override suspend fun setVisualizerEnabled(enabled: Boolean) {
        visualizerEnabled.value = enabled
    }

    override suspend fun setOnboardingCompleted(completed: Boolean) {
        onboardingCompleted.value = completed
    }

    override suspend fun setMusicProvider(provider: MusicProviderType) {
        musicProvider.value = provider
    }

    override suspend fun updateGlobalSensorPauses(
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ) {
        globalSensorPauses.value = transform(globalSensorPauses.value)
    }
}
