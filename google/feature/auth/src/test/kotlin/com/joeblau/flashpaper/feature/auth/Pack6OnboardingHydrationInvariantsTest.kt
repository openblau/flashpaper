package com.joeblau.flashpaper.feature.auth

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Pack 6 Onboarding hydration invariants covering F154:
 * - Account transitions during incomplete onboarding reset weatherDecisionMade and evaluate
 *   globalSensorPauses strictly for the newly signed-in account.
 * - Returning accounts await account-specific preference hydration before OnboardingFlowPlanner runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack6OnboardingHydrationInvariantsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun loadOnboardingSensorStateForAccount_resetsToFalseOnFreshAccountAndNullAccount() = runTest {
        val sensorStore = GroupCapturePreferencesStore.create(
            context = RuntimeEnvironment.getApplication(),
            scope = backgroundScope,
            fileName = "pack6_sensors_${UUID.randomUUID()}",
        )
        // Account A has all sharing decisions saved.
        sensorStore.setGlobalSharing("account-a", SensorSetting.LOCATION, enabled = true)
        sensorStore.setGlobalSharing("account-a", SensorSetting.MOTION, enabled = false)
        sensorStore.setGlobalSharing("account-a", SensorSetting.WEATHER, enabled = true)

        val accountPauses = mapOf(
            "account-a" to sensorStore.readGlobalPauses("account-a"),
            "account-b" to sensorStore.readGlobalPauses("account-b"),
        )
        // Simulate a lagging StateFlow still publishing Account A's values after switching to Account B.
        val prefs = PerAccountStubPreferencesRepository(
            laggingFlowValue = accountPauses.getValue("account-a"),
            perAccount = accountPauses,
        )

        val stateA = loadOnboardingSensorStateForAccount("account-a", prefs, sensorStore)
        assertEquals("account-a", stateA.accountUid)
        assertTrue(stateA.hasWeatherDecision)
        assertTrue(stateA.globalPauses.hasLocationConsent)
        assertTrue(stateA.globalPauses.motionPaused)

        // Switching to fresh Account B MUST reset weatherDecisionMade & pauses to false despite lagging StateFlow.
        val stateB = loadOnboardingSensorStateForAccount("account-b", prefs, sensorStore)
        assertEquals("account-b", stateB.accountUid)
        assertFalse("Fresh Account B must NOT inherit Account A's weatherDecisionMade", stateB.hasWeatherDecision)
        assertFalse(stateB.globalPauses.hasLocationConsent)
        assertFalse(stateB.globalPauses.motionPaused)
        assertFalse(stateB.globalPauses.hasWeatherConsent)

        // Signed-out (null) account always evaluates to empty defaults.
        val signedOut = loadOnboardingSensorStateForAccount(null, prefs, sensorStore)
        assertNull(signedOut.accountUid)
        assertFalse(signedOut.hasWeatherDecision)
        assertEquals(GlobalSensorPauses(), signedOut.globalPauses)

        // Step planning for Account B must prompt Steps 5, 6, 7 while Account A skips them.
        val baseGrantedEnv = OnboardingEnvironment(
            hasCameraHardware = true,
            cameraPermission = OnboardingPermissionState.GRANTED,
            hasMicrophoneHardware = true,
            microphonePermission = OnboardingPermissionState.GRANTED,
            requiresNotificationPermission = true,
            notificationsPermission = OnboardingPermissionState.GRANTED,
            locationPermission = OnboardingPermissionState.GRANTED,
            isMotionAvailable = true,
            motionPermission = OnboardingPermissionState.GRANTED,
        )
        val envA = baseGrantedEnv.copy(
            hasWeatherDecision = stateA.hasWeatherDecision,
            hasLocationDecision = stateA.globalPauses.hasLocationConsent || stateA.globalPauses.locationPaused,
            hasMotionDecision = stateA.globalPauses.hasMotionConsent || stateA.globalPauses.motionPaused,
        )
        val envB = baseGrantedEnv.copy(
            hasWeatherDecision = stateB.hasWeatherDecision,
            hasLocationDecision = stateB.globalPauses.hasLocationConsent || stateB.globalPauses.locationPaused,
            hasMotionDecision = stateB.globalPauses.hasMotionConsent || stateB.globalPauses.motionPaused,
        )
        assertNull(
            "Returning Account A with all decisions saved skips Steps 5-7",
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, envA),
        )
        assertEquals(
            "Fresh Account B must be prompted for Location first",
            OnboardingStep.LOCATION,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, envB),
        )
        assertEquals(
            "Fresh Account B must not skip Weather",
            OnboardingStep.WEATHER,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.MOTION, envB),
        )
    }

    // F154 Path 1: Account A's latched weather decision must reset when switching to fresh Account B
    // while OnboardingScreen stays mounted.
    @Test
    fun onboardingScreen_resetsWeatherDecisionWhenSwitchingFromDecidedAccountToFreshAccount() {
        val sensorStore = GroupCapturePreferencesStore.create(
            context = RuntimeEnvironment.getApplication(),
            fileName = "pack6_switch_${UUID.randomUUID()}",
        )
        runBlocking {
            sensorStore.setGlobalSharing("account-a", SensorSetting.LOCATION, enabled = true)
            sensorStore.setGlobalSharing("account-a", SensorSetting.MOTION, enabled = true)
            sensorStore.setGlobalSharing("account-a", SensorSetting.WEATHER, enabled = true)
        }
        val userA = FlashUser(uid = "account-a", displayName = "Alice")
        val userB = FlashUser(uid = "account-b", displayName = "Bob")
        val auth = StubAuthRepository(
            initialState = AuthState.SignedIn(userA, needsProfileSetup = false),
            completedProfileUids = setOf(userA.uid, userB.uid),
        )
        val userRepo = StubUserRepository(userA)
        val pausesA = GlobalSensorPauses(
            hasLocationConsent = true,
            hasMotionConsent = true,
            hasWeatherConsent = true,
        )
        // Deliberately leave globalSensorPauses lagging on Account A's flags to verify Account B does not inherit them.
        val prefs = PerAccountStubPreferencesRepository(
            laggingFlowValue = pausesA,
            perAccount = mapOf(
                userA.uid to pausesA,
                userB.uid to GlobalSensorPauses(),
            ),
        )
        var completed = false

        compose.setContent {
            OnboardingScreen(
                authRepository = auth,
                userRepository = userRepo,
                preferencesRepository = prefs,
                haptics = RecordingHapticsEngine(),
                onOnboardingComplete = { completed = true },
                groupCapturePreferencesStore = sensorStore,
                requestGoogleSignIn = {
                    auth.authState.value = AuthState.SignedIn(userB, needsProfileSetup = false)
                    userRepo.currentUser.value = userB
                    Result.success(userB)
                },
                reduceMotionOverride = true,
            )
        }
        // Let initial LaunchedEffect hydrate Account A (setting weatherDecisionMade = true for Account A).
        compose.waitForIdle()

        // Switch to fresh Account B at Step 1 without unmounting OnboardingScreen.
        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitForIdle()

        // Fresh Account B has NO weather decision; onboarding must NOT skip straight to completion.
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Step 1 of 7").fetchSemanticsNodes().isEmpty()
        }
        assertFalse("Fresh Account B must NOT finish onboarding skipping Weather", completed)
        // On Robolectric without granted permissions, Camera/Mic/Notifications/Location/Weather may come next;
        // verify we reached an onboarding step rather than silently completing.
        compose.onNodeWithText("Continue with Google").assertDoesNotExist()
    }

    // F154 Path 2: Returning account awaits account-specific preference hydration before advancing.
    @Test
    fun onboardingScreen_awaitsHydrationBeforeAdvancingForReturningAccount() {
        val gate = CompletableDeferred<Unit>()
        val returningUser = FlashUser(uid = "returning-user", displayName = "Carol")
        val auth = StubAuthRepository(
            initialState = AuthState.SignedOut,
            completedProfileUids = setOf(returningUser.uid),
        )
        val userRepo = StubUserRepository(null)
        val savedPauses = GlobalSensorPauses(
            hasLocationConsent = true,
            hasMotionConsent = true,
            hasWeatherConsent = true,
        )
        val prefs = PerAccountStubPreferencesRepository(
            laggingFlowValue = GlobalSensorPauses(), // Unhydrated default all-false
            perAccount = mapOf(returningUser.uid to savedPauses),
            readGate = gate,
        )

        compose.setContent {
            OnboardingScreen(
                authRepository = auth,
                userRepository = userRepo,
                preferencesRepository = prefs,
                haptics = RecordingHapticsEngine(),
                onOnboardingComplete = {},
                requestGoogleSignIn = {
                    auth.authState.value = AuthState.SignedIn(returningUser, needsProfileSetup = false)
                    userRepo.currentUser.value = returningUser
                    Result.success(returningUser)
                },
                reduceMotionOverride = true,
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("Continue with Google").performScrollTo().performClick()
        compose.waitForIdle()
        // While hydration is suspended at gate, step must NOT advance prematurely against default all-false flags.
        compose.onNodeWithText("Step 1 of 7").assertIsDisplayed()

        compose.runOnIdle { gate.complete(Unit) }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Step 1 of 7").fetchSemanticsNodes().isEmpty()
        }
    }

    private class PerAccountStubPreferencesRepository(
        laggingFlowValue: GlobalSensorPauses,
        private val perAccount: Map<String, GlobalSensorPauses>,
        private val readGate: CompletableDeferred<Unit>? = null,
    ) : AppPreferencesRepository {
        override val autoSaveEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val visualizerEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val onboardingCompleted: MutableStateFlow<Boolean> = MutableStateFlow(false)
        override val musicProvider: StateFlow<MusicProviderType> = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val globalSensorPauses: StateFlow<GlobalSensorPauses> = MutableStateFlow(laggingFlowValue)

        override suspend fun setAutoSave(enabled: Boolean) = Unit
        override suspend fun setVisualizerEnabled(enabled: Boolean) = Unit
        override suspend fun setOnboardingCompleted(completed: Boolean) {
            onboardingCompleted.value = completed
        }
        override suspend fun setMusicProvider(provider: MusicProviderType) = Unit
        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) = Unit

        override suspend fun readGlobalSensorPausesForAccount(accountUid: String?): GlobalSensorPauses {
            if (accountUid != null) {
                readGate?.await()
                return perAccount[accountUid] ?: GlobalSensorPauses()
            }
            return GlobalSensorPauses()
        }
    }

    private class StubAuthRepository(
        initialState: AuthState,
        private val completedProfileUids: Set<String>,
    ) : AuthRepository {
        override val authState = MutableStateFlow(initialState)
        override suspend fun signInWithGoogle(
            idToken: String,
            displayName: String?,
            email: String?,
            photoUrl: String?,
        ): Result<FlashUser> = Result.failure(UnsupportedOperationException())

        override suspend fun signInDemoOffline(displayName: String): Result<FlashUser> =
            Result.failure(UnsupportedOperationException())

        override suspend fun hasCompletedProfileSetup(uid: String): Boolean = uid in completedProfileUids
        override suspend fun refreshSession(): AuthState = authState.value
        override suspend fun signOut() {
            authState.value = AuthState.SignedOut
        }
    }

    private class StubUserRepository(initial: FlashUser?) : UserRepository {
        override val currentUser = MutableStateFlow(initial)
        override val friends = MutableStateFlow<List<FlashUser>>(emptyList())
        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.failure(UnsupportedOperationException())

        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
    }
}
