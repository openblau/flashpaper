package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
 * and `LoggedInViewController.swift`.
 */
enum class RootDestination {
    LOADING,
    ONBOARDING,
    LOGGED_OUT,
    PROFILE_SETUP,
    MAIN_CAMERA,
}

/** Wait for session restoration and finish first-run onboarding before entering the camera. */
fun resolveRootDestination(
    authState: AuthState,
    onboardingCompleted: Boolean,
    hasSeenOnboarding: Boolean = false,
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
            else -> RootDestination.MAIN_CAMERA
        }
    }
}

/**
 * Snapshot of all inputs driving root routing in `:app`.
 */
data class RootNavigationSnapshot(
    val authState: AuthState = AuthState.Loading,
    val onboardingCompleted: Boolean = false,
    val hasSeenOnboarding: Boolean = false,
) {
    val destination: RootDestination
        get() = resolveRootDestination(
            authState = authState,
            onboardingCompleted = onboardingCompleted,
            hasSeenOnboarding = hasSeenOnboarding,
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
    LOCAL_ONLY_READY,
    SYNCING_GROUPS,
    SYNCING_INBOX,
    READY,
    FAILED,
}

/**
 * Sealed representation of the post-login bootstrap pipeline (F116, F203).
 * Only post-PKI phases ([LocalOnlyReady], [SyncingGroups], [SyncingInbox], [Ready]) expose [keysReadyUid];
 * [Idle], [BootstrappingKeys], and [Failed] cannot represent ready E2EE keys.
 */
sealed interface LoggedInBootstrapPhase {
    val keysReadyUid: String? get() = null

    data object Idle : LoggedInBootstrapPhase
    data class BootstrappingKeys(val uid: String) : LoggedInBootstrapPhase
    data class LocalOnlyReady(override val keysReadyUid: String) : LoggedInBootstrapPhase
    data class SyncingGroups(override val keysReadyUid: String) : LoggedInBootstrapPhase
    data class SyncingInbox(
        override val keysReadyUid: String,
        val processedInvitesCount: Int = 0,
    ) : LoggedInBootstrapPhase
    data class Ready(
        override val keysReadyUid: String,
        val flushedExpiredCount: Int = 0,
        val processedInvitesCount: Int = 0,
    ) : LoggedInBootstrapPhase
    data class Failed(
        val uid: String?,
        val lastError: String?,
        val processedInvitesCount: Int = 0,
    ) : LoggedInBootstrapPhase
}

data class LoggedInBootstrapState(
    val stage: LoggedInBootstrapStage = LoggedInBootstrapStage.IDLE,
    val bootstrappedUid: String? = null,
    val flushedExpiredCount: Int = 0,
    val processedInvitesCount: Int = 0,
    val lastError: String? = null,
) {
    /**
     * Sealed phase where only post-PKI stages ([LoggedInBootstrapPhase.SyncingGroups],
     * [LoggedInBootstrapPhase.SyncingInbox], [LoggedInBootstrapPhase.Ready]) expose a non-null
     * [LoggedInBootstrapPhase.keysReadyUid] (F116).
     */
    val phase: LoggedInBootstrapPhase
        get() = when (stage) {
            LoggedInBootstrapStage.IDLE -> LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.BOOTSTRAPPING_KEYS ->
                bootstrappedUid?.let { LoggedInBootstrapPhase.BootstrappingKeys(it) } ?: LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.LOCAL_ONLY_READY ->
                bootstrappedUid?.let { LoggedInBootstrapPhase.LocalOnlyReady(it) } ?: LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.SYNCING_GROUPS ->
                bootstrappedUid?.let { LoggedInBootstrapPhase.SyncingGroups(it) } ?: LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.SYNCING_INBOX ->
                bootstrappedUid?.let { LoggedInBootstrapPhase.SyncingInbox(it, processedInvitesCount) }
                    ?: LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.READY ->
                bootstrappedUid?.let {
                    LoggedInBootstrapPhase.Ready(it, flushedExpiredCount, processedInvitesCount)
                } ?: LoggedInBootstrapPhase.Idle
            LoggedInBootstrapStage.FAILED ->
                LoggedInBootstrapPhase.Failed(bootstrappedUid, lastError, processedInvitesCount)
        }

    /**
     * Non-null ONLY after [PkiRepository.ensureKeysBootstrapped] has succeeded for this UID
     * (never in [LoggedInBootstrapStage.BOOTSTRAPPING_KEYS] or [LoggedInBootstrapStage.FAILED]).
     */
    val keysReadyUid: String?
        get() = phase.keysReadyUid
}

/**
 * Orchestrates the strict post-login bootstrap sequence (1:1 `LoggedInViewController.swift:31-39`):
 * 1. Ensure E2EE PKI keypair exists and is published BEFORE fetching messages so unread taps
 *    can be decrypted immediately.
 * 2. Fetch groups and process queued invitations in parallel.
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
    private val activeUidProvider: (() -> String?)? = null,
) {
    private val mutex = Mutex()
    private val transitionLock = Any()
    private var attemptVersion = 0L
    private var resetVersion = 0L
    private var activeJob: Job? = null
    private var activeTargetUid: String? = null
    private val _state = MutableStateFlow(LoggedInBootstrapState())
    val state: StateFlow<LoggedInBootstrapState> = _state.asStateFlow()

    suspend fun bootstrapForUser(
        uid: String,
        forceRefresh: Boolean = false,
    ): Result<LoggedInBootstrapState> {
        ensureUidStillActive(uid)
        val (requestedResetVersion, staleJobToCancel) = synchronized(transitionLock) {
            val existingJob = activeJob
            val existingUid = activeTargetUid
            val currentActiveUid = activeUidProvider?.invoke()
            val shouldCancelExisting = existingJob != null && (
                existingUid != uid || (currentActiveUid != null && existingUid != currentActiveUid)
            )
            if (shouldCancelExisting) {
                attemptVersion += 1
                activeJob = null
                activeTargetUid = null
                resetVersion to existingJob
            } else {
                resetVersion to null
            }
        }
        staleJobToCancel?.cancel()

        return mutex.withLock {
            val job = currentCoroutineContext()[Job] ?: error("Bootstrap requires a coroutine Job")
            val attempt = synchronized(transitionLock) {
                if (requestedResetVersion != resetVersion) {
                    throw CancellationException("Bootstrap was reset before starting")
                }
                ensureUidStillActive(uid)
                attemptVersion += 1
                activeJob = job
                activeTargetUid = uid
                attemptVersion
            }

            try {
                job.ensureActive()
                ensureUidStillActive(uid)
                val current = _state.value
                if (!forceRefresh && current.stage == LoggedInBootstrapStage.READY && current.bootstrappedUid == uid) {
                    job.ensureActive()
                    ensureUidStillActive(uid)
                    return@withLock Result.success(current)
                }

                publish(
                    attempt = attempt,
                    expectedUid = uid,
                    state = LoggedInBootstrapState(
                        stage = LoggedInBootstrapStage.BOOTSTRAPPING_KEYS,
                        bootstrappedUid = uid,
                    ),
                )

                // Step 1: E2EE keys MUST be ready before unread messages are fetched/decrypted.
                val keyResult = runCatchingCancellable { pkiRepository.ensureKeysBootstrapped().getOrThrow() }
                ensureUidStillActive(uid)
                if (keyResult.isFailure) {
                    val errorMessage = SignInRetryPolicy.sanitizeErrorMessage(keyResult.exceptionOrNull())
                    publish(
                        attempt = attempt,
                        expectedUid = uid,
                        state = LoggedInBootstrapState(
                            stage = LoggedInBootstrapStage.FAILED,
                            bootstrappedUid = uid,
                            lastError = errorMessage,
                        ),
                    )
                    return@withLock Result.failure(keyResult.exceptionOrNull() ?: IllegalStateException(errorMessage))
                }

                // Step 2: Fetch groups and replay pending invites in parallel.
                publish(
                    attempt = attempt,
                    expectedUid = uid,
                    state = _state.value.copy(stage = LoggedInBootstrapStage.SYNCING_GROUPS),
                )
                val (groupsResult, processedInvites) = coroutineScope {
                    val groupsJob = async { runCatchingCancellable { groupRepository.fetchAllGroups().getOrThrow() } }
                    val invitesJob = async {
                        runCatchingCancellable { groupRepository.processPendingInvites() }.getOrDefault(0)
                    }
                    groupsJob.await() to invitesJob.await()
                }
                ensureUidStillActive(uid)
                if (groupsResult.isFailure) {
                    val error = groupsResult.exceptionOrNull()
                    val errorMessage = SignInRetryPolicy.sanitizeErrorMessage(error)
                    publish(
                        attempt = attempt,
                        expectedUid = uid,
                        state = LoggedInBootstrapState(
                            stage = LoggedInBootstrapStage.FAILED,
                            bootstrappedUid = uid,
                            processedInvitesCount = processedInvites,
                            lastError = errorMessage,
                        ),
                    )
                    return@withLock Result.failure(error ?: IllegalStateException(errorMessage))
                }

                // Step 3: Fetch unread inbox messages now that keys and groups are synchronized.
                publish(
                    attempt = attempt,
                    expectedUid = uid,
                    state = _state.value.copy(
                        stage = LoggedInBootstrapStage.SYNCING_INBOX,
                        processedInvitesCount = processedInvites,
                    ),
                )
                val inboxResult = runCatchingCancellable { messageRepository.syncInbox().getOrThrow() }
                ensureUidStillActive(uid)
                if (inboxResult.isFailure) {
                    val error = inboxResult.exceptionOrNull()
                    val errorMessage = SignInRetryPolicy.sanitizeErrorMessage(error)
                    publish(
                        attempt = attempt,
                        expectedUid = uid,
                        state = LoggedInBootstrapState(
                            stage = LoggedInBootstrapStage.FAILED,
                            bootstrappedUid = uid,
                            processedInvitesCount = processedInvites,
                            lastError = errorMessage,
                        ),
                    )
                    return@withLock Result.failure(error ?: IllegalStateException(errorMessage))
                }

                // Step 4: Auto-flush expired undownloaded messages (non-manual background pass).
                val flushedCount = runCatchingCancellable {
                    messageRepository.flushUndownloadedMessages(manual = false).getOrDefault(0)
                }.getOrDefault(0)
                ensureUidStillActive(uid)

                val ready = LoggedInBootstrapState(
                    stage = LoggedInBootstrapStage.READY,
                    bootstrappedUid = uid,
                    flushedExpiredCount = flushedCount,
                    processedInvitesCount = processedInvites,
                )
                publish(attempt = attempt, expectedUid = uid, state = ready)
                job.ensureActive()
                ensureUidStillActive(uid)
                Result.success(ready)
            } catch (cancelled: CancellationException) {
                synchronized(transitionLock) {
                    if (attemptVersion == attempt) {
                        attemptVersion += 1
                        _state.value = LoggedInBootstrapState()
                    }
                }
                throw cancelled
            } finally {
                synchronized(transitionLock) {
                    if (activeJob === job) {
                        activeJob = null
                        activeTargetUid = null
                    }
                }
            }
        }
    }

    /**
     * Runs PKI-only local bootstrap when the user defers Google Drive consent ("Later") so E2EE
     * keys exist and non-Drive features like cross-platform `PhoneLinkDialog` still work (F203).
     */
    suspend fun bootstrapLocalOnlyForUser(uid: String): Result<LoggedInBootstrapState> {
        ensureUidStillActive(uid)
        val (requestedResetVersion, staleJobToCancel) = synchronized(transitionLock) {
            val existingJob = activeJob
            val existingUid = activeTargetUid
            val currentActiveUid = activeUidProvider?.invoke()
            val shouldCancelExisting = existingJob != null && (
                existingUid != uid || (currentActiveUid != null && existingUid != currentActiveUid)
            )
            if (shouldCancelExisting) {
                attemptVersion += 1
                activeJob = null
                activeTargetUid = null
                resetVersion to existingJob
            } else {
                resetVersion to null
            }
        }
        staleJobToCancel?.cancel()

        return mutex.withLock {
            val job = currentCoroutineContext()[Job] ?: error("Bootstrap requires a coroutine Job")
            val attempt = synchronized(transitionLock) {
                if (requestedResetVersion != resetVersion) {
                    throw CancellationException("Bootstrap was reset before starting")
                }
                ensureUidStillActive(uid)
                attemptVersion += 1
                activeJob = job
                activeTargetUid = uid
                attemptVersion
            }

            try {
                job.ensureActive()
                ensureUidStillActive(uid)
                val current = _state.value
                if (current.bootstrappedUid == uid && (
                        current.stage == LoggedInBootstrapStage.READY ||
                            current.stage == LoggedInBootstrapStage.LOCAL_ONLY_READY
                        )
                ) {
                    return@withLock Result.success(current)
                }

                publish(
                    attempt = attempt,
                    expectedUid = uid,
                    state = LoggedInBootstrapState(
                        stage = LoggedInBootstrapStage.BOOTSTRAPPING_KEYS,
                        bootstrappedUid = uid,
                    ),
                )

                val keyResult = runCatchingCancellable { pkiRepository.ensureKeysBootstrapped().getOrThrow() }
                ensureUidStillActive(uid)
                if (keyResult.isFailure) {
                    val errorMessage = SignInRetryPolicy.sanitizeErrorMessage(keyResult.exceptionOrNull())
                    publish(
                        attempt = attempt,
                        expectedUid = uid,
                        state = LoggedInBootstrapState(
                            stage = LoggedInBootstrapStage.FAILED,
                            bootstrappedUid = uid,
                            lastError = errorMessage,
                        ),
                    )
                    return@withLock Result.failure(keyResult.exceptionOrNull() ?: IllegalStateException(errorMessage))
                }

                val localReady = LoggedInBootstrapState(
                    stage = LoggedInBootstrapStage.LOCAL_ONLY_READY,
                    bootstrappedUid = uid,
                )
                publish(attempt = attempt, expectedUid = uid, state = localReady)
                job.ensureActive()
                ensureUidStillActive(uid)
                Result.success(localReady)
            } catch (cancelled: CancellationException) {
                synchronized(transitionLock) {
                    if (attemptVersion == attempt) {
                        attemptVersion += 1
                        _state.value = LoggedInBootstrapState()
                    }
                }
                throw cancelled
            } finally {
                synchronized(transitionLock) {
                    if (activeJob === job) {
                        activeJob = null
                        activeTargetUid = null
                    }
                }
            }
        }
    }

    private fun ensureUidStillActive(expectedUid: String) {
        val provider = activeUidProvider ?: return
        if (provider() != expectedUid) {
            throw CancellationException("Active account changed during bootstrap")
        }
    }

    private fun publish(attempt: Long, expectedUid: String, state: LoggedInBootstrapState) {
        synchronized(transitionLock) {
            if (attemptVersion != attempt) throw CancellationException("Bootstrap was reset")
            ensureUidStillActive(expectedUid)
            _state.value = state
        }
    }

    fun reset() {
        val job = synchronized(transitionLock) {
            attemptVersion += 1
            resetVersion += 1
            _state.value = LoggedInBootstrapState()
            activeTargetUid = null
            activeJob.also { activeJob = null }
        }
        job?.cancel()
    }
}

private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}
