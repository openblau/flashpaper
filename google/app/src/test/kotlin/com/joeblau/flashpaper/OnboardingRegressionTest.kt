package com.joeblau.flashpaper

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText as hasTextSemantics
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.feature.auth.LoggedOutScreen
import com.joeblau.flashpaper.feature.auth.OnboardingEnvironment
import com.joeblau.flashpaper.feature.auth.OnboardingPermissionState
import com.joeblau.flashpaper.feature.auth.OnboardingScreen
import com.joeblau.flashpaper.feature.auth.OnboardingStep
import com.joeblau.flashpaper.feature.auth.ProfileSetupContent
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingRegressionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun googleSignInUsesAccountSuggestionAndProfileSkipCompletesOnboarding() {
        val user = FlashUser(uid = "synthetic-user", displayName = "Flashpaper User")
        val auth = FakeAuthRepository()
        val preferences = FakePreferencesRepository()
        val userRepository = FakeUserRepository()
        val haptics = RecordingHapticsEngine()
        var credentialCalls = 0
        var skippedUid: String? = null
        var completed = false

        compose.setContent {
            OnboardingScreen(
                authRepository = auth,
                userRepository = userRepository,
                preferencesRepository = preferences,
                haptics = haptics,
                onOnboardingComplete = { completed = true },
                suggestedProfileName = { "Ada Lovelace" },
                onProfileSetupSkipped = {
                    skippedUid = it.uid
                    auth.profileSetupCompleted = true
                },
                profileSetupContent = { profileUser, suggestedName, onComplete, onDismiss ->
                    ProfileSetupContent(
                        user = profileUser,
                        userRepository = userRepository,
                        haptics = haptics,
                        suggestedName = suggestedName,
                        onComplete = onComplete,
                        onDismiss = onDismiss,
                    )
                },
                requestGoogleSignIn = {
                    credentialCalls += 1
                    auth.completeSignIn(user)
                    Result.success(user)
                },
                environmentOverride = finishedEnvironment(),
                reduceMotionOverride = true,
            )
        }

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, credentialCalls) }
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Your profile") }
        assertEquals(1, credentialCalls)
        assertEquals(0, auth.demoSignInCalls)
        compose.waitUntil(timeoutMillis = 5_000) { hasText("Ada Lovelace") }
        compose.onNodeWithText("Ada Lovelace").assertExists()

        compose.onNode(
            hasClickAction() and hasAnyDescendant(hasTextSemantics("Not Now")),
            useUnmergedTree = true,
        ).performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertTrue(haptics.playedCues.contains(HapticCue.CANCEL)) }
        compose.runOnIdle { assertEquals(user.uid, skippedUid) }
        compose.waitUntil(timeoutMillis = 5_000) { completed }
        assertEquals(user.uid, skippedUid)
        assertTrue(auth.profileSetupCompleted)
        assertTrue(preferences.onboardingCompleted.value)
        assertEquals(0, auth.demoSignInCalls)
    }

    @Test
    fun unavailableGoogleCredentialDoesNotTurnPrimaryButtonIntoDemoSignIn() {
        val auth = FakeAuthRepository()
        compose.setContent {
            OnboardingScreen(
                authRepository = auth,
                userRepository = FakeUserRepository(),
                preferencesRepository = FakePreferencesRepository(),
                haptics = RecordingHapticsEngine(),
                onOnboardingComplete = {},
                requestGoogleSignIn = null,
                environmentOverride = finishedEnvironment(),
                reduceMotionOverride = true,
            )
        }

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            hasText("Couldn’t connect to your Google Account. Please try again.")
        }
        assertEquals(0, auth.demoSignInCalls)
        assertTrue(auth.authState.value is AuthState.SignedOut)
    }

    @Test
    fun loggedOutGoogleButtonAlsoRequiresTheCredentialFlow() {
        val auth = FakeAuthRepository()
        compose.setContent {
            LoggedOutScreen(
                authRepository = auth,
                haptics = RecordingHapticsEngine(),
                requestGoogleSignIn = null,
            )
        }

        compose.onNodeWithText("Continue with Google").performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            hasText("Couldn’t connect to your Google Account. Please try again.")
        }
        assertEquals(0, auth.demoSignInCalls)
    }

    @Test
    fun onboardingStepAndSharingDecisionSurviveActivityRecreation() {
        val auth = FakeAuthRepository()
        val preferences = FakePreferencesRepository()
        val content: @Composable () -> Unit = {
            OnboardingScreen(
                authRepository = auth,
                userRepository = FakeUserRepository(),
                preferencesRepository = preferences,
                haptics = RecordingHapticsEngine(),
                onOnboardingComplete = {},
                initialStep = OnboardingStep.NOTIFICATIONS,
                environmentOverride = recreationEnvironment(),
                reduceMotionOverride = true,
            )
        }
        compose.activity.setContent(content = content)
        compose.onNodeWithText("Step 4 of 7").assertIsDisplayed()
        compose.onNodeWithText("Not Now").performScrollTo().performClick()
        compose.onNodeWithText("Step 5 of 7").assertIsDisplayed()

        compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent(content = content)
        }
        compose.onNodeWithText("Step 5 of 7").assertIsDisplayed()

        compose.onNodeWithText("Not Now").performScrollTo().performClick()
        compose.onNodeWithText("Step 6 of 7").assertIsDisplayed()
        assertTrue(preferences.globalSensorPauses.value.locationPaused)
        assertFalse(preferences.globalSensorPauses.value.hasLocationConsent)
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

    private fun recreationEnvironment() = OnboardingEnvironment(
        hasCameraHardware = false,
        cameraPermission = OnboardingPermissionState.UNAVAILABLE,
        hasMicrophoneHardware = false,
        microphonePermission = OnboardingPermissionState.UNAVAILABLE,
        requiresNotificationPermission = true,
        notificationsPermission = OnboardingPermissionState.NOT_DETERMINED,
        locationPermission = OnboardingPermissionState.NOT_DETERMINED,
        isMotionAvailable = true,
        motionPermission = OnboardingPermissionState.NOT_DETERMINED,
        hasWeatherDecision = false,
        hasLocationDecision = false,
        hasMotionDecision = false,
    )
}

private class FakeAuthRepository : AuthRepository {
    override val authState = MutableStateFlow<AuthState>(AuthState.SignedOut)
    var demoSignInCalls = 0
    var profileSetupCompleted = false

    fun completeSignIn(user: FlashUser) {
        authState.value = AuthState.SignedIn(user, needsProfileSetup = true)
    }

    override suspend fun signInWithGoogle(
        idToken: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): Result<FlashUser> = Result.failure(UnsupportedOperationException())

    override suspend fun signInDemoOffline(displayName: String): Result<FlashUser> {
        demoSignInCalls += 1
        val user = FlashUser(uid = "demo-user", displayName = displayName)
        authState.value = AuthState.SignedIn(user, needsProfileSetup = true)
        return Result.success(user)
    }

    override suspend fun hasCompletedProfileSetup(uid: String): Boolean = profileSetupCompleted

    override suspend fun refreshSession(): AuthState = authState.value

    override suspend fun signOut() {
        authState.value = AuthState.SignedOut
    }
}

private class FakeUserRepository : UserRepository {
    override val currentUser = MutableStateFlow<FlashUser?>(null)
    override val friends = MutableStateFlow<List<FlashUser>>(emptyList())

    override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> {
        val updated = FlashUser(uid = "synthetic-user", displayName = displayName)
        currentUser.value = updated
        return Result.success(updated)
    }

    override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
}

private class FakePreferencesRepository : AppPreferencesRepository {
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
