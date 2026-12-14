package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.BillingRepository
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.SubscriptionState
import com.joeblau.flashpaper.core.model.SubscriptionStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import kotlin.math.roundToLong

/**
 * Top-level navigation destination resolved by [resolveRootDestination].
 *
 * 1:1 Android parity with `RootViewController.swift`, `LoggedOutViewController.swift`,
 * `LoggedInViewController.swift`, and `SubscriptionViewController.swift`.
 */
enum class RootDestination {
    LOADING,
    ONBOARDING,
    LOGGED_OUT,
    PROFILE_SETUP,
    PAYWALL,
    MAIN_CAMERA,
}

/**
 * Pure, deterministic state machine mapping auth, onboarding, and subscription state
 * into the active root destination.
 *
 * Resolution rules (1:1 Apple parity):
 * 1. While [authState] is [AuthState.Loading], stay in [RootDestination.LOADING] so returning
 *    users never flash Onboarding before session/DataStore hydration completes.
 * 2. If neither [onboardingCompleted] nor [hasSeenOnboarding] is true, route to
 *    [RootDestination.ONBOARDING] (step 0 handles Google sign-in and inline profile setup).
 * 3. If [authState] is [AuthState.SignedOut], route to [RootDestination.LOGGED_OUT].
 * 4. If [authState] is [AuthState.SignedIn]:
 *    - When [AuthState.SignedIn.needsProfileSetup] is true, route to [RootDestination.PROFILE_SETUP].
 *    - When [paywallEnabled] is true and [subscriptionState] is explicitly unentitled
 *      ([SubscriptionStatus.EXPIRED], [SubscriptionStatus.PURCHASING],
 *      [SubscriptionStatus.DEFERRED], or [SubscriptionStatus.FAILED]), route to
 *      [RootDestination.PAYWALL].
 *    - Otherwise (including [SubscriptionStatus.ACTIVE] and [SubscriptionStatus.UNKNOWN], or when
 *      [paywallEnabled] is false matching Apple's currently ungated camera flow), route to
 *      [RootDestination.MAIN_CAMERA].
 */
fun resolveRootDestination(
    authState: AuthState,
    onboardingCompleted: Boolean,
    subscriptionState: SubscriptionState = SubscriptionState(),
    hasSeenOnboarding: Boolean = false,
    paywallEnabled: Boolean = true,
): RootDestination {
    if (authState is AuthState.Loading) {
        return RootDestination.LOADING
    }
    if (!onboardingCompleted && !hasSeenOnboarding) {
        return RootDestination.ONBOARDING
    }
    return when (authState) {
        AuthState.Loading -> RootDestination.LOADING
        AuthState.SignedOut -> RootDestination.LOGGED_OUT
        is AuthState.SignedIn -> when {
            authState.needsProfileSetup -> RootDestination.PROFILE_SETUP
            shouldPresentPaywall(subscriptionState, paywallEnabled) -> RootDestination.PAYWALL
            else -> RootDestination.MAIN_CAMERA
        }
    }
}

/**
 * Determines whether [subscriptionState] requires the paywall under [paywallEnabled].
 *
 * [SubscriptionStatus.ACTIVE] and [SubscriptionStatus.UNKNOWN] never gate the camera so that
 * cold launches before Play Billing resolves and ungated builds match Apple's live behavior.
 */
fun shouldPresentPaywall(
    subscriptionState: SubscriptionState,
    paywallEnabled: Boolean = true,
): Boolean {
    if (!paywallEnabled) return false
    return when (subscriptionState.status) {
        SubscriptionStatus.ACTIVE,
        SubscriptionStatus.UNKNOWN,
        -> false

        SubscriptionStatus.EXPIRED,
        SubscriptionStatus.PURCHASING,
        SubscriptionStatus.DEFERRED,
        SubscriptionStatus.FAILED,
        -> true
    }
}

/**
 * Snapshot of all inputs driving root routing in `:app`.
 */
data class RootNavigationSnapshot(
    val authState: AuthState = AuthState.Loading,
    val onboardingCompleted: Boolean = false,
    val subscriptionState: SubscriptionState = SubscriptionState(),
    val hasSeenOnboarding: Boolean = false,
    val paywallEnabled: Boolean = false,
) {
    val destination: RootDestination
        get() = resolveRootDestination(
            authState = authState,
            onboardingCompleted = onboardingCompleted,
            subscriptionState = subscriptionState,
            hasSeenOnboarding = hasSeenOnboarding,
            paywallEnabled = paywallEnabled,
        )
}

/**
 * Optional metadata carried by backend/auth exceptions that advertise a server retry delay.
 */
class RetryableAuthException(
    message: String,
    val retryAfterSeconds: Double? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 1:1 port of Apple `CKContainer.signIn()`, `signInRetryDelay(for:)`, and `signInMessage(for:)`
 * (`apple/Flashpaper/Types/World/CloudKit/CKContainer+User.swift:8-40`).
 *
 * - Retries at most once when a transient failure provides a finite `retryAfterSeconds`
 *   strictly within `0.0..5.0` seconds. Longer rate limits (e.g., 45s) and non-finite values
 *   fail immediately.
 * - Sanitizes all user-facing messages so raw record IDs, tokens, or internal diagnostics are
 *   never shown in UI copy.
 */
object SignInRetryPolicy {
    const val MAX_RETRY_AFTER_SECONDS: Double = 5.0

    fun retryDelayMs(retryAfterSeconds: Double?): Long? {
        if (retryAfterSeconds == null) return null
        if (!retryAfterSeconds.isFinite()) return null
        if (retryAfterSeconds < 0.0 || retryAfterSeconds > MAX_RETRY_AFTER_SECONDS) return null
        return (retryAfterSeconds * 1_000.0).roundToLong()
    }

    suspend fun <T> executeWithSingleRetry(
        delayFn: suspend (Long) -> Unit = { delay(it) },
        attempt: suspend () -> Result<T>,
    ): Result<T> {
        val first = attempt()
        if (first.isSuccess) return first
        val error = first.exceptionOrNull()
        val retryAfter = (error as? RetryableAuthException)?.retryAfterSeconds
        val delayMs = retryDelayMs(retryAfter) ?: return first
        if (delayMs > 0L) {
            delayFn(delayMs)
        }
        return attempt()
    }

    fun sanitizeErrorMessage(
        error: Throwable?,
        isOffline: Boolean = false,
    ): String {
        if (isOffline || error is IOException) {
            return "Check your internet connection and try again."
        }
        val raw = error?.message.orEmpty().lowercase()
        return when {
            raw.contains("network") ||
                raw.contains("offline") ||
                raw.contains("timeout") ||
                raw.contains("unable to resolve host") ||
                raw.contains("unavailable") && raw.contains("internet") ->
                "Check your internet connection and try again."

            raw.contains("not authenticated") ||
                raw.contains("unauthenticated") ||
                raw.contains("no credential") ||
                raw.contains("no google account") ||
                raw.contains("sign in required") ->
                "Sign in to your Google Account in Settings, then try again."

            raw.contains("cancel") ->
                "Google sign-in was canceled. Tap below to try again."

            raw.contains("permission") ||
                raw.contains("entitlement") ||
                raw.contains("configuration") ||
                raw.contains("developer_error") ||
                raw.contains("sha-1") ||
                raw.contains("play services") ->
                "Flashpaper can’t access your Google Account right now. Please try again in a few minutes."

            else ->
                "Couldn’t connect to your Google Account. Please try again."
        }
    }
}

/**
 * Post-login initialization pipeline stage mirroring `LoggedInViewController.swift:31-39`.
 */
enum class LoggedInBootstrapStage {
    IDLE,
    BOOTSTRAPPING_KEYS,
    SYNCING_GROUPS,
    SYNCING_INBOX,
    READY,
    FAILED,
}

data class LoggedInBootstrapState(
    val stage: LoggedInBootstrapStage = LoggedInBootstrapStage.IDLE,
    val bootstrappedUid: String? = null,
    val flushedExpiredCount: Int = 0,
    val processedInvitesCount: Int = 0,
    val lastError: String? = null,
)

/**
 * Orchestrates the strict post-login bootstrap sequence (1:1 `LoggedInViewController.swift:31-39`):
 * 1. Ensure E2EE PKI keypair exists and is published BEFORE fetching messages so unread taps
 *    can be decrypted immediately.
 * 2. In parallel, fetch all groups, process any queued invitations, and refresh billing
 *    entitlements.
 * 3. Sync unread inbox taps.
 * 4. Auto-flush expired undownloaded messages (`> 6h`) if enabled.
 *
 * Serialized with a [Mutex] so concurrent recompositions or lifecycle triggers never double-run
 * bootstrap for the same signed-in UID.
 */
class LoggedInBootstrapCoordinator(
    private val pkiRepository: PkiRepository,
    private val groupRepository: GroupRepository,
    private val messageRepository: MessageRepository,
    private val billingRepository: BillingRepository? = null,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(LoggedInBootstrapState())
    val state: StateFlow<LoggedInBootstrapState> = _state.asStateFlow()

    suspend fun bootstrapForUser(
        uid: String,
        forceRefresh: Boolean = false,
    ): Result<LoggedInBootstrapState> = mutex.withLock {
        val current = _state.value
        if (!forceRefresh && current.stage == LoggedInBootstrapStage.READY && current.bootstrappedUid == uid) {
            return Result.success(current)
        }

        _state.value = LoggedInBootstrapState(
            stage = LoggedInBootstrapStage.BOOTSTRAPPING_KEYS,
            bootstrappedUid = uid,
        )

        // Step 1: E2EE keys MUST be ready before unread messages are fetched/decrypted.
        val keyResult = runCatching { pkiRepository.ensureKeysBootstrapped().getOrThrow() }
        if (keyResult.isFailure) {
            val errorMessage = SignInRetryPolicy.sanitizeErrorMessage(keyResult.exceptionOrNull())
            _state.value = LoggedInBootstrapState(
                stage = LoggedInBootstrapStage.FAILED,
                bootstrappedUid = uid,
                lastError = errorMessage,
            )
            return Result.failure(keyResult.exceptionOrNull() ?: IllegalStateException(errorMessage))
        }

        // Step 2: Parallel group fetch, pending-invite replay, and Play Billing entitlement sync.
        _state.value = _state.value.copy(stage = LoggedInBootstrapStage.SYNCING_GROUPS)
        val processedInvites = coroutineScope {
            val groupsJob = async { runCatching { groupRepository.fetchAllGroups() } }
            val invitesJob = async { runCatching { groupRepository.processPendingInvites() }.getOrDefault(0) }
            val billingJob = async { billingRepository?.let { runCatching { it.refreshEntitlements() } } }
            groupsJob.await()
            billingJob.await()
            invitesJob.await()
        }

        // Step 3: Fetch unread inbox messages now that keys and groups are synchronized.
        _state.value = _state.value.copy(
            stage = LoggedInBootstrapStage.SYNCING_INBOX,
            processedInvitesCount = processedInvites,
        )
        runCatching { messageRepository.syncInbox() }

        // Step 4: Auto-flush expired undownloaded messages (non-manual background pass).
        val flushedCount = runCatching {
            messageRepository.flushUndownloadedMessages(manual = false).getOrDefault(0)
        }.getOrDefault(0)

        val ready = LoggedInBootstrapState(
            stage = LoggedInBootstrapStage.READY,
            bootstrappedUid = uid,
            flushedExpiredCount = flushedCount,
            processedInvitesCount = processedInvites,
        )
        _state.value = ready
        return Result.success(ready)
    }

    fun reset() {
        _state.value = LoggedInBootstrapState()
    }
}
