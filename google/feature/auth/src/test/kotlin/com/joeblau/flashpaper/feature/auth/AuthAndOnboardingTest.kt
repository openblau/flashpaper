package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.BillingRepository
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SubscriptionState
import com.joeblau.flashpaper.core.model.SubscriptionStatus
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.math.abs

class AuthAndOnboardingTest {

    private val testUser = FlashUser(
        uid = "uid-123",
        displayName = "Joe Blau",
        email = "joe@flashpaper.app",
        avatarUrl = "https://example.com/avatar.jpg",
    )

    // -------------------------------------------------------------------------
    // 1. RootStateMachine transitions & policies
    // -------------------------------------------------------------------------

    @Test
    fun `resolveRootDestination stays LOADING whenever authState is Loading`() {
        assertEquals(
            RootDestination.LOADING,
            resolveRootDestination(
                authState = AuthState.Loading,
                onboardingCompleted = false,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = false,
            ),
        )
        assertEquals(
            RootDestination.LOADING,
            resolveRootDestination(
                authState = AuthState.Loading,
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.EXPIRED),
                hasSeenOnboarding = true,
            ),
        )
    }

    @Test
    fun `resolveRootDestination routes first-run users to ONBOARDING even mid-step after sign-in`() {
        assertEquals(
            RootDestination.ONBOARDING,
            resolveRootDestination(
                authState = AuthState.SignedOut,
                onboardingCompleted = false,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = false,
            ),
        )
        assertEquals(
            RootDestination.ONBOARDING,
            resolveRootDestination(
                authState = AuthState.SignedIn(testUser, needsProfileSetup = true),
                onboardingCompleted = false,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.EXPIRED),
                hasSeenOnboarding = false,
            ),
        )
    }

    @Test
    fun `resolveRootDestination routes signed-out returning users to LOGGED_OUT`() {
        assertEquals(
            RootDestination.LOGGED_OUT,
            resolveRootDestination(
                authState = AuthState.SignedOut,
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = true,
            ),
        )
        assertEquals(
            RootDestination.LOGGED_OUT,
            resolveRootDestination(
                authState = AuthState.SignedOut,
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = false,
            ),
        )
        assertEquals(
            RootDestination.LOGGED_OUT,
            resolveRootDestination(
                authState = AuthState.SignedOut,
                onboardingCompleted = false,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = true,
            ),
        )
    }

    @Test
    fun `resolveRootDestination prioritizes PROFILE_SETUP over PAYWALL and MAIN_CAMERA`() {
        assertEquals(
            RootDestination.PROFILE_SETUP,
            resolveRootDestination(
                authState = AuthState.SignedIn(testUser, needsProfileSetup = true),
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.EXPIRED),
                hasSeenOnboarding = true,
            ),
        )
        assertEquals(
            RootDestination.PROFILE_SETUP,
            resolveRootDestination(
                authState = AuthState.SignedIn(testUser, needsProfileSetup = true),
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                hasSeenOnboarding = true,
            ),
        )
    }

    @Test
    fun `resolveRootDestination handles all SubscriptionStatus values and paywall flag`() {
        val signedIn = AuthState.SignedIn(testUser, needsProfileSetup = false)

        // ACTIVE and UNKNOWN never block camera.
        assertEquals(
            RootDestination.MAIN_CAMERA,
            resolveRootDestination(signedIn, true, SubscriptionState(status = SubscriptionStatus.ACTIVE), true),
        )
        assertEquals(
            RootDestination.MAIN_CAMERA,
            resolveRootDestination(signedIn, true, SubscriptionState(status = SubscriptionStatus.UNKNOWN), true),
        )

        // Unentitled states route to PAYWALL when paywallEnabled = true.
        val paywallStatuses = listOf(
            SubscriptionStatus.EXPIRED,
            SubscriptionStatus.PURCHASING,
            SubscriptionStatus.DEFERRED,
            SubscriptionStatus.FAILED,
        )
        for (status in paywallStatuses) {
            assertEquals(
                "Expected PAYWALL for $status when paywallEnabled=true",
                RootDestination.PAYWALL,
                resolveRootDestination(
                    authState = signedIn,
                    onboardingCompleted = true,
                    subscriptionState = SubscriptionState(status = status),
                    hasSeenOnboarding = true,
                    paywallEnabled = true,
                ),
            )
            assertEquals(
                "Expected MAIN_CAMERA for $status when paywallEnabled=false (ungated Apple parity)",
                RootDestination.MAIN_CAMERA,
                resolveRootDestination(
                    authState = signedIn,
                    onboardingCompleted = true,
                    subscriptionState = SubscriptionState(status = status),
                    hasSeenOnboarding = true,
                    paywallEnabled = false,
                ),
            )
        }
    }

    @Test
    fun `SignInRetryPolicy enforces strict 0 to 5 second finite retry window and sanitizes errors`() = runTest {
        assertEquals(0L, SignInRetryPolicy.retryDelayMs(0.0))
        assertEquals(2500L, SignInRetryPolicy.retryDelayMs(2.5))
        assertEquals(5000L, SignInRetryPolicy.retryDelayMs(5.0))
        assertNull(SignInRetryPolicy.retryDelayMs(5.01))
        assertNull(SignInRetryPolicy.retryDelayMs(45.0))
        assertNull(SignInRetryPolicy.retryDelayMs(-0.5))
        assertNull(SignInRetryPolicy.retryDelayMs(Double.NaN))
        assertNull(SignInRetryPolicy.retryDelayMs(Double.POSITIVE_INFINITY))
        assertNull(SignInRetryPolicy.retryDelayMs(null))

        // Retries once when retryAfter is within 0..5s
        var attempts = 0
        val delays = mutableListOf<Long>()
        val recovered = SignInRetryPolicy.executeWithSingleRetry(delayFn = { delays.add(it) }) {
            attempts++
            if (attempts == 1) {
                Result.failure(RetryableAuthException("transient", retryAfterSeconds = 1.5))
            } else {
                Result.success(testUser)
            }
        }
        assertTrue(recovered.isSuccess)
        assertEquals(2, attempts)
        assertEquals(listOf(1500L), delays)

        // Fails immediately on 45s rate-limit backoff
        var rateLimitedAttempts = 0
        val rateLimited = SignInRetryPolicy.executeWithSingleRetry(delayFn = { error("Should not sleep") }) {
            rateLimitedAttempts++
            Result.failure<FlashUser>(RetryableAuthException("rate limited", retryAfterSeconds = 45.0))
        }
        assertTrue(rateLimited.isFailure)
        assertEquals(1, rateLimitedAttempts)

        // Never leaks raw exception details or internal tokens/IDs
        val leaked = IllegalStateException("internal_uid=secret_991823 token=eyJhbGc")
        val sanitized = SignInRetryPolicy.sanitizeErrorMessage(leaked)
        assertFalse(sanitized.contains("secret_991823"))
        assertFalse(sanitized.contains("eyJhbGc"))
        assertEquals(
            "Check your internet connection and try again.",
            SignInRetryPolicy.sanitizeErrorMessage(IOException("dns failure")),
        )
    }

    @Test
    fun `LoggedInBootstrapCoordinator enforces strict keys then groups then inbox then auto-flush order`() = runTest {
        val events = mutableListOf<String>()
        val coordinator = LoggedInBootstrapCoordinator(
            pkiRepository = FakePkiRepository(events),
            groupRepository = FakeGroupRepository(events, pendingInvitesProcessed = 2),
            messageRepository = FakeMessageRepository(events, flushedCount = 3),
            billingRepository = FakeBillingRepository(events),
        )

        val result = coordinator.bootstrapForUser("uid-123")
        assertTrue(result.isSuccess)
        val state = result.getOrThrow()
        assertEquals(LoggedInBootstrapStage.READY, state.stage)
        assertEquals("uid-123", state.bootstrappedUid)
        assertEquals(2, state.processedInvitesCount)
        assertEquals(3, state.flushedExpiredCount)

        // Verify strict ordering invariants: keys MUST precede groups/invites/billing,
        // groups MUST precede syncInbox, and syncInbox MUST precede auto-flush.
        val keysIdx = events.indexOf("pki.bootstrap")
        val groupsIdx = events.indexOf("groups.fetch")
        val invitesIdx = events.indexOf("groups.invites")
        val inboxIdx = events.indexOf("messages.syncInbox")
        val flushIdx = events.indexOf("messages.flush:auto")

        assertEquals(0, keysIdx)
        assertTrue(groupsIdx > keysIdx)
        assertTrue(invitesIdx > keysIdx)
        assertTrue(inboxIdx > groupsIdx)
        assertTrue(inboxIdx > invitesIdx)
        assertTrue(flushIdx > inboxIdx)

        // Second call for same UID is idempotent (no duplicate network work)
        val countBefore = events.size
        coordinator.bootstrapForUser("uid-123")
        assertEquals(countBefore, events.size)
    }

    @Test
    fun `LoggedInBootstrapCoordinator aborts pipeline when key bootstrap fails`() = runTest {
        val events = mutableListOf<String>()
        val coordinator = LoggedInBootstrapCoordinator(
            pkiRepository = FakePkiRepository(events, shouldFail = true),
            groupRepository = FakeGroupRepository(events),
            messageRepository = FakeMessageRepository(events),
        )

        val result = coordinator.bootstrapForUser("uid-fail")
        assertTrue(result.isFailure)
        assertEquals(LoggedInBootstrapStage.FAILED, coordinator.state.value.stage)
        assertEquals(listOf("pki.bootstrap"), events)
    }

    // -------------------------------------------------------------------------
    // 2. 7-Step Onboarding progression & permission-skip logic
    // -------------------------------------------------------------------------

    @Test
    fun `OnboardingFlowPlanner walks all 7 steps in exact order on fresh device`() {
        val freshEnv = OnboardingEnvironment()
        val steps = OnboardingFlowPlanner.remainingStepsFrom(OnboardingStep.GOOGLE_ACCOUNT, freshEnv)
        assertEquals(
            listOf(
                OnboardingStep.GOOGLE_ACCOUNT,
                OnboardingStep.CAMERA,
                OnboardingStep.MICROPHONE,
                OnboardingStep.NOTIFICATIONS,
                OnboardingStep.LOCATION,
                OnboardingStep.MOTION,
                OnboardingStep.WEATHER,
            ),
            steps,
        )
        assertEquals("Step 1 of 7", OnboardingFlowPlanner.progressText(OnboardingStep.GOOGLE_ACCOUNT))
        assertEquals("Step 7 of 7", OnboardingFlowPlanner.progressText(OnboardingStep.WEATHER))
    }

    @Test
    fun `OnboardingFlowPlanner skips unavailable hardware, pre-granted required steps, and decided optional steps`() {
        val emulatorNoCameraOrMotion = OnboardingEnvironment(
            hasCameraHardware = false,
            cameraPermission = OnboardingPermissionState.UNAVAILABLE,
            hasMicrophoneHardware = true,
            microphonePermission = OnboardingPermissionState.GRANTED,
            requiresNotificationPermission = false, // Android 12 or lower
            notificationsPermission = OnboardingPermissionState.GRANTED,
            locationPermission = OnboardingPermissionState.DENIED, // already decided
            isMotionAvailable = false,
            motionPermission = OnboardingPermissionState.UNAVAILABLE,
            hasWeatherDecision = false,
        )

        assertFalse(OnboardingFlowPlanner.needsPrompt(OnboardingStep.CAMERA, emulatorNoCameraOrMotion))
        assertFalse(OnboardingFlowPlanner.needsPrompt(OnboardingStep.MICROPHONE, emulatorNoCameraOrMotion))
        assertFalse(OnboardingFlowPlanner.needsPrompt(OnboardingStep.NOTIFICATIONS, emulatorNoCameraOrMotion))
        assertFalse(OnboardingFlowPlanner.needsPrompt(OnboardingStep.LOCATION, emulatorNoCameraOrMotion))
        assertFalse(OnboardingFlowPlanner.needsPrompt(OnboardingStep.MOTION, emulatorNoCameraOrMotion))
        assertTrue(OnboardingFlowPlanner.needsPrompt(OnboardingStep.WEATHER, emulatorNoCameraOrMotion))

        assertEquals(
            OnboardingStep.WEATHER,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, emulatorNoCameraOrMotion),
        )
        assertNull(
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.WEATHER, emulatorNoCameraOrMotion),
        )
    }

    @Test
    fun `pregranted Android permissions still require unanswered sharing choices before weather`() {
        val granted = OnboardingEnvironment(
            cameraPermission = OnboardingPermissionState.GRANTED,
            microphonePermission = OnboardingPermissionState.GRANTED,
            notificationsPermission = OnboardingPermissionState.GRANTED,
            locationPermission = OnboardingPermissionState.GRANTED,
            motionPermission = OnboardingPermissionState.GRANTED,
        )
        assertEquals(
            listOf(OnboardingStep.GOOGLE_ACCOUNT, OnboardingStep.LOCATION, OnboardingStep.MOTION, OnboardingStep.WEATHER),
            OnboardingFlowPlanner.remainingStepsFrom(OnboardingStep.GOOGLE_ACCOUNT, granted),
        )
        assertEquals(
            OnboardingStep.MOTION,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, granted.copy(hasLocationDecision = true)),
        )
        assertEquals(
            OnboardingStep.LOCATION,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, granted.copy(hasWeatherDecision = true)),
        )
        assertNull(OnboardingFlowPlanner.nextStepAfter(OnboardingStep.WEATHER, granted))
    }

    @Test
    fun `OnboardingFlowPlanner keeps denied required steps visible and skips everything when all resolved`() {
        val deniedCameraAndMic = OnboardingEnvironment(
            cameraPermission = OnboardingPermissionState.DENIED,
            microphonePermission = OnboardingPermissionState.DENIED,
            notificationsPermission = OnboardingPermissionState.GRANTED,
            locationPermission = OnboardingPermissionState.GRANTED,
            motionPermission = OnboardingPermissionState.GRANTED,
            hasLocationDecision = true,
            hasMotionDecision = true,
            hasWeatherDecision = true,
        )
        assertTrue(OnboardingFlowPlanner.needsPrompt(OnboardingStep.CAMERA, deniedCameraAndMic))
        assertTrue(OnboardingFlowPlanner.needsPrompt(OnboardingStep.MICROPHONE, deniedCameraAndMic))
        assertEquals(
            OnboardingStep.CAMERA,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, deniedCameraAndMic),
        )
        assertEquals(
            OnboardingStep.MICROPHONE,
            OnboardingFlowPlanner.nextStepAfter(OnboardingStep.CAMERA, deniedCameraAndMic),
        )
        assertNull(OnboardingFlowPlanner.nextStepAfter(OnboardingStep.MICROPHONE, deniedCameraAndMic))

        // Required steps never have "Not Now"; optional steps always do.
        assertFalse(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.GOOGLE_ACCOUNT))
        assertFalse(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.CAMERA))
        assertFalse(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.MICROPHONE))
        assertTrue(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.NOTIFICATIONS))
        assertTrue(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.LOCATION))
        assertTrue(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.MOTION))
        assertTrue(OnboardingFlowPlanner.hasSecondarySkipAction(OnboardingStep.WEATHER))

        // Weather consent prompt appends Settings hint only when location access is DENIED.
        val deniedAccess = OnboardingFlowPlanner.weatherLocationAccess(
            OnboardingEnvironment(locationPermission = OnboardingPermissionState.DENIED),
        )
        assertEquals(SensorAccess.DENIED, deniedAccess)
        assertTrue(
            SensorSharingPrompt.WEATHER.formattedMessage(deniedAccess)
                .contains("Android Settings"),
        )
    }

    // -------------------------------------------------------------------------
    // 3. ProfileName, ProfileSetupPolicy & AvatarCompressor byte-size enforcement
    // -------------------------------------------------------------------------

    @Test
    fun `ProfileName trims, rejects placeholders, preserves Unicode and extracts initials`() {
        assertNull(ProfileName.usable(null))
        assertNull(ProfileName.usable("   \n\t  "))
        assertNull(ProfileName.usable("Flashpaper User"))
        assertNull(ProfileName.usable("  flashpaper user "))
        assertNull(ProfileName.usable("iPhone"))
        assertNull(ProfileName.usable("IPAD"))
        assertNull(ProfileName.usable("Android"))

        assertEquals("Jo 🌍", ProfileName.usable("  Jo 🌍\n"))
        assertEquals("JB", ProfileName.initials("Joe Blau"))
        assertEquals("J", ProfileName.initials("Joe"))
        assertEquals("🌍J", ProfileName.initials("🌍 Joe"))
        assertEquals("", ProfileName.initials("Flashpaper User"))
    }

    @Test
    fun `ProfileSetupPolicy respects completion gate and onboarding vs post-login rules`() {
        val noNameNoAvatar = FlashUser(uid = "u1", displayName = "Flashpaper User", avatarUrl = null)
        val namedNoAvatar = FlashUser(uid = "u1", displayName = "Alex", avatarUrl = null)
        val completeProfile = FlashUser(uid = "u1", displayName = "Alex", avatarUrl = "https://img/a.jpg")

        assertTrue(ProfileSetupPolicy.shouldPresent(noNameNoAvatar, duringOnboarding = true, hasCompletedProfileSetup = false))
        assertTrue(ProfileSetupPolicy.shouldPresent(noNameNoAvatar, duringOnboarding = false, hasCompletedProfileSetup = false))

        // Named without avatar: prompts during onboarding, skipped post-onboarding.
        assertTrue(ProfileSetupPolicy.shouldPresent(namedNoAvatar, duringOnboarding = true, hasCompletedProfileSetup = false))
        assertFalse(ProfileSetupPolicy.shouldPresent(namedNoAvatar, duringOnboarding = false, hasCompletedProfileSetup = false))

        // Complete profile never auto-prompts.
        assertFalse(ProfileSetupPolicy.shouldPresent(completeProfile, duringOnboarding = true, hasCompletedProfileSetup = false))

        // Once completed for this account, never auto-prompts again.
        assertFalse(ProfileSetupPolicy.shouldPresent(noNameNoAvatar, duringOnboarding = true, hasCompletedProfileSetup = true))
        assertEquals("profile_setup.u1", ProfileSetupPolicy.completionKey("u1"))
    }

    @Test
    fun `AvatarCompressor computes exact center-square crops and subsampling`() {
        // Landscape 1600x900 -> center 900x900 crop at x=350, y=0 scaled to 256px
        val landscape = AvatarCompressor.computeCenterSquareCrop(1600, 900)
        assertNotNull(landscape)
        assertEquals(SquareCropRect(srcLeft = 350, srcTop = 0, srcSize = 900, outputSize = 256), landscape)

        // Portrait 900x1600 -> center 900x900 crop at x=0, y=350 scaled to 256px
        val portrait = AvatarCompressor.computeCenterSquareCrop(900, 1600)
        assertEquals(SquareCropRect(srcLeft = 0, srcTop = 350, srcSize = 900, outputSize = 256), portrait)

        // Smaller than 256px does not upscale beyond crop edge
        val tiny = AvatarCompressor.computeCenterSquareCrop(120, 80)
        assertEquals(SquareCropRect(srcLeft = 20, srcTop = 0, srcSize = 80, outputSize = 80), tiny)

        // Invalid dimensions rejected
        assertNull(AvatarCompressor.computeCenterSquareCrop(0, 100))
        assertNull(AvatarCompressor.computeCenterSquareCrop(100, -1))

        // Power-of-two inSampleSize
        assertEquals(1, AvatarCompressor.computeInSampleSize(256, 256))
        assertEquals(4, AvatarCompressor.computeInSampleSize(2048, 1024))
        assertEquals(8, AvatarCompressor.computeInSampleSize(4032, 3024))
    }

    @Test
    fun `AvatarCompressor strictly enforces 32 KiB ceiling across iterative quality and downscale steps`() {
        assertEquals(256, AvatarCompressor.MAX_DIMENSION_PX)
        assertEquals(32_768, AvatarCompressor.MAX_BYTES)

        // Selects first quality that fits <= 32,768 bytes (exact boundary allowed, 32,769 rejected)
        val triedQualities = mutableListOf<Int>()
        val selected = AvatarCompressor.selectEncodedBytesWithinBudget { quality ->
            triedQualities.add(quality)
            when (quality) {
                82 -> ByteArray(48_000)
                65 -> ByteArray(32_769) // 1 byte over ceiling -> MUST reject
                45 -> ByteArray(32_768) // exact 32 KiB ceiling -> MUST accept
                else -> ByteArray(10_000)
            }
        }
        assertNotNull(selected)
        assertEquals(32_768, selected!!.size)
        assertEquals(listOf(82, 65, 45), triedQualities)

        // Downscale fallback triggers only when every quality at 256px exceeds 32 KiB
        val triedPairs = mutableListOf<Pair<Int, Int>>()
        val downscaled = AvatarCompressor.selectWithDownscaleFallback { dimension, quality ->
            triedPairs.add(dimension to quality)
            val simulatedBytes = (dimension * dimension * quality) / 140
            ByteArray(simulatedBytes.coerceAtLeast(1))
        }
        assertNotNull(downscaled)
        assertTrue(downscaled!!.size <= AvatarCompressor.MAX_BYTES)
        assertTrue(triedPairs.first().first == 256)

        // Returns null when no dimension/quality fits within budget
        val impossible = AvatarCompressor.selectWithDownscaleFallback { _, _ ->
            ByteArray(AvatarCompressor.MAX_BYTES + 1)
        }
        assertNull(impossible)
    }

    // -------------------------------------------------------------------------
    // 4. OnboardingPhotoStackMath circular index wrapping, poses & drift
    // -------------------------------------------------------------------------

    @Test
    fun `OnboardingPhotoStackMath wraps all 7 cards around every focus index cleanly`() {
        for (focus in 0 until OnboardingPhotoStackMath.CARD_COUNT) {
            val all = OnboardingPhotoStackMath.resolveAll(focus)
            assertEquals(7, all.size)

            val visible = all.filter { it.visible }
            val hidden = all.filterNot { it.visible }
            assertEquals("Focus $focus must show exactly 5 cards", 5, visible.size)
            assertEquals("Focus $focus must hide exactly 2 cards", 2, hidden.size)

            // Every slot 0..4 appears exactly once among visible cards.
            assertEquals(setOf(0, 1, 2, 3, 4), visible.map { it.slot }.toSet())

            // Foreground card is always at slot 0 with zIndex 48 and alpha 1.
            val fg = all[focus]
            assertTrue(fg.isForeground)
            assertEquals(0, fg.slot)
            assertEquals(1f, fg.alpha)
            assertEquals(OnboardingPhotoStackMath.FOREGROUND_Z_INDEX, fg.zIndex)
            assertTrue(OnboardingPhotoStackMath.BADGE_Z_INDEX > fg.zIndex)

            // Hidden cards sit behind slot 0 with alpha 0 and zIndex 0.
            for (card in hidden) {
                assertEquals(0, card.slot)
                assertEquals(3, card.distance)
                assertEquals(0f, card.alpha)
                assertEquals(0f, card.zIndex)
            }
        }

        // Verify explicit wrap-around at focus = 0 and focus = 6
        val atZero = OnboardingPhotoStackMath.resolveAll(0)
        assertEquals(0, atZero[0].slot)
        assertEquals(1, atZero[1].slot)
        assertEquals(2, atZero[2].slot)
        assertFalse(atZero[3].visible)
        assertFalse(atZero[4].visible)
        assertEquals(3, atZero[5].slot)
        assertEquals(4, atZero[6].slot)

        val atSix = OnboardingPhotoStackMath.resolveAll(6)
        assertEquals(0, atSix[6].slot)
        assertEquals(1, atSix[0].slot) // wrapped from end -> 0
        assertEquals(2, atSix[1].slot) // wrapped from end -> 1
        assertFalse(atSix[2].visible)
        assertFalse(atSix[3].visible)
        assertEquals(3, atSix[4].slot)
        assertEquals(4, atSix[5].slot)

        // Negative & overflow focus indices normalize identically
        assertEquals(atSix, OnboardingPhotoStackMath.resolveAll(-1))
        assertEquals(atZero, OnboardingPhotoStackMath.resolveAll(7))
        assertEquals(OnboardingStep.WEATHER, OnboardingStep.fromIndex(-1))
        assertEquals(OnboardingStep.GOOGLE_ACCOUNT, OnboardingStep.fromIndex(7))
    }

    @Test
    fun `OnboardingPhotoStackMath drift and tilt parallax stay strictly bounded`() {
        for (cardIndex in 0 until OnboardingPhotoStackMath.CARD_COUNT) {
            for (step in 0..40) {
                val t = step * 0.37
                val fgDrift = OnboardingPhotoStackMath.driftOffsetDp(cardIndex, isForeground = true, elapsedSeconds = t)
                val bgDrift = OnboardingPhotoStackMath.driftOffsetDp(cardIndex, isForeground = false, elapsedSeconds = t)
                assertTrue(abs(fgDrift) <= OnboardingPhotoStackMath.FOREGROUND_DRIFT_DP + 0.001f)
                assertTrue(abs(bgDrift) <= OnboardingPhotoStackMath.BACKGROUND_DRIFT_DP + 0.001f)
            }
        }

        assertEquals(6f, OnboardingPhotoStackMath.tiltParallaxX(1f, isForeground = true), 0.001f)
        assertEquals(6f, OnboardingPhotoStackMath.tiltParallaxX(5f, isForeground = true), 0.001f)
        assertEquals(-4f, OnboardingPhotoStackMath.tiltParallaxX(1f, isForeground = false), 0.001f)
        assertEquals(4f, OnboardingPhotoStackMath.tiltParallaxX(-1f, isForeground = false), 0.001f)
    }

    // -------------------------------------------------------------------------
    // 5. SubscriptionPaywallCatalog plans & status feedback
    // -------------------------------------------------------------------------

    @Test
    fun `SubscriptionPaywallCatalog maps Google Play SKUs and all billing statuses accurately`() {
        val plans = SubscriptionPaywallCatalog.defaultPlans()
        assertEquals(2, plans.size)
        assertEquals(Constants.SUBSCRIPTION_PRODUCT_ID, plans[0].productId)
        assertEquals(Constants.SUBSCRIPTION_MONTHLY_ID, plans[1].productId)
        assertEquals(3, SubscriptionPaywallCatalog.DEFAULT_VALUE_PAGES.size)

        assertEquals("Purchasing", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.PURCHASING))
        assertEquals("Purchased", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.ACTIVE, wasRestoreFlow = false))
        assertEquals("Restored", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.ACTIVE, wasRestoreFlow = true))
        assertEquals("Deferred", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.DEFERRED))
        assertEquals("Failed", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.FAILED))
        assertNull(SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.EXPIRED))
        assertNull(SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.UNKNOWN))
    }

    // -------------------------------------------------------------------------
    // Test fakes for LoggedInBootstrapCoordinator
    // -------------------------------------------------------------------------

    private class FakePkiRepository(
        private val events: MutableList<String>,
        private val shouldFail: Boolean = false,
    ) : PkiRepository {
        override suspend fun ensureKeysBootstrapped(): Result<Unit> {
            events.add("pki.bootstrap")
            return if (shouldFail) Result.failure(IllegalStateException("key error")) else Result.success(Unit)
        }

        override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun keyByteCount(): Int = 32
    }

    private class FakeGroupRepository(
        private val events: MutableList<String>,
        private val pendingInvitesProcessed: Int = 0,
    ) : GroupRepository {
        override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
            events.add("groups.fetch")
            return Result.success(emptyList())
        }

        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.success("https://flashpaper.app/invite/1")
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit

        override suspend fun processPendingInvites(): Int {
            events.add("groups.invites")
            return pendingInvitesProcessed
        }
    }

    private class FakeMessageRepository(
        private val events: MutableList<String>,
        private val flushedCount: Int = 0,
    ) : MessageRepository {
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)

        override suspend fun syncInbox(): Result<List<InboxTap>> {
            events.add("messages.syncInbox")
            return Result.success(emptyList())
        }

        override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata): Result<Unit> =
            Result.success(Unit)

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)

        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> {
            events.add("messages.flush:${if (manual) "manual" else "auto"}")
            return Result.success(flushedCount)
        }
    }

    private class FakeBillingRepository(
        private val events: MutableList<String>,
    ) : BillingRepository {
        override val subscriptionState: StateFlow<SubscriptionState> = MutableStateFlow(SubscriptionState())

        override suspend fun refreshEntitlements(): SubscriptionState {
            events.add("billing.refresh")
            return subscriptionState.value
        }

        override suspend fun restorePurchases(): Result<SubscriptionState> = Result.success(subscriptionState.value)
        override suspend fun launchPurchase(productId: String): Result<SubscriptionState> = Result.success(subscriptionState.value)
    }
}
