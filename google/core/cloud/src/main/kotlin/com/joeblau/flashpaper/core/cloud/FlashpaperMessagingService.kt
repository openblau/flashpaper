package com.joeblau.flashpaper.core.cloud

import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.joeblau.flashpaper.core.model.AuthState
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** FCM can start a process without launching the first activity. */
interface CloudPushHost {
    fun preparePushDelivery()
}

/**
 * Process-wide push sync delegate registered by [FlashpaperCloudContainer] (or `:app` Application)
 * so [FlashpaperMessagingService] and [InboxSyncWorker] can hydrate auth/groups and trigger
 * push-coalesced inbox & peer media sync without tight DI coupling.
 */
interface CloudPushSyncDelegate {
    fun isAppInForeground(): Boolean = false

    /** Suspends until persisted peer state can be read (for example until auth restoration finishes). */
    suspend fun awaitPeerPushReady() {}

    /**
     * Processes a `peer_sync_v1` payload. Network follow-ups start in the delegate's process scope
     * so they can outlive this call; use [awaitPeerPushFollowUps] to wait for them.
     */
    suspend fun onPeerPushReceived(payload: Map<String, String>): PeerPushReceiveResult = PeerPushReceiveResult()

    /** Returns `true` when every follow-up started by earlier peer pushes finished within [timeoutMs]. */
    suspend fun awaitPeerPushFollowUps(timeoutMs: Long): Boolean = true

    /** Drains any persisted peer push follow-up outbox entries, returning `true` when empty (F119). */
    suspend fun drainPendingPeerFollowUps(): Boolean = true
    suspend fun onPeerMediaBackgroundSyncRequested(
        peerId: String?,
        expectedMediaId: String?,
        timeoutMs: Long,
    ): Boolean = false
    suspend fun onFcmTokenRefreshed(token: String)
    suspend fun onSilentInboxSyncRequested(payload: Map<String, String>): Boolean
    suspend fun onInvitePushReceived(groupName: String, inviteUrl: String)
    fun onSyncFallbackPlaceholderRequested(recordType: String?) {}
    fun onSyncFallbackExhausted() {}
}

/** Hands peer push work that did not finish inside FCM's processing window to WorkManager. */
internal interface PeerPushWorkScheduler {
    fun enqueuePeerPushReplay(payload: Map<String, String>)
    fun enqueuePeerMediaSync(peerId: String?, mediaId: String?)
    fun enqueuePeerFollowUps()
}

internal class WorkManagerPeerPushScheduler(private val context: Context) : PeerPushWorkScheduler {
    override fun enqueuePeerPushReplay(payload: Map<String, String>) =
        InboxSyncWorker.enqueuePeerPushReplay(context, payload)

    override fun enqueuePeerMediaSync(peerId: String?, mediaId: String?) =
        InboxSyncWorker.enqueuePeerMediaSync(context = context, peerId = peerId, mediaId = mediaId)

    override fun enqueuePeerFollowUps() = InboxSyncWorker.enqueuePeerFollowUps(context)
}

/**
 * Runs peer push network follow-ups (link confirmations, route revokes, group replies) in a
 * process-lifetime [scope] so a slow request is never cancelled by the FCM callback's budget,
 * and lets callers wait for whatever is still in flight.
 */
internal class PeerPushFollowUpRunner(private val scope: CoroutineScope) {
    private val running: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    fun start(followUps: List<PeerPushFollowUp>) {
        for (followUp in followUps) {
            val job = scope.launch(Dispatchers.IO) {
                runCatching { followUp() }
                    .onFailure { if (it is CancellationException) throw it }
            }
            running.add(job)
            job.invokeOnCompletion { running.remove(job) }
        }
    }

    suspend fun await(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        while (true) {
            val pending = running.toList()
            if (pending.isEmpty()) break
            pending.joinAll()
        }
        true
    } ?: false
}

/** Peer push handling shared by the push delegate: restore persisted state first, then receive. */
internal class PeerPushProcessor(
    private val awaitSessionRestored: suspend () -> Unit,
    private val receive: (Map<String, String>) -> PeerPushReceiveResult,
    private val followUps: PeerPushFollowUpRunner,
    private val drainOutbox: (suspend () -> Boolean)? = null,
) {
    suspend fun awaitReady() = awaitSessionRestored()

    suspend fun onPeerPushReceived(payload: Map<String, String>): PeerPushReceiveResult {
        awaitSessionRestored()
        val result = receive(payload)
        followUps.start(result.followUps)
        return result
    }

    suspend fun awaitFollowUps(timeoutMs: Long): Boolean {
        if (!followUps.await(timeoutMs)) return false
        val drainer = drainOutbox ?: return true
        return withTimeoutOrNull(timeoutMs) {
            runCatching { drainer() }.getOrDefault(false)
        } ?: false
    }

    suspend fun drainPendingFollowUps(): Boolean {
        awaitSessionRestored()
        return drainOutbox?.invoke() ?: true
    }
}

/** A push addressed to another account: it is dropped, not retried, and shows no placeholder. */
internal class PushRecipientMismatch : Exception("Push is addressed to a different account.")

/**
 * Global hook connecting Android's system-instantiated [FlashpaperMessagingService] and
 * [InboxSyncWorker] to the active [FlashpaperCloudContainer] repositories.
 */
object CloudPushBridge {
    internal const val TOKEN_RETRIEVAL_TIMEOUT_MS = 5_000L

    private val delegateRef = AtomicReference<CloudPushSyncDelegate?>(null)

    @Volatile
    var latestFcmToken: String? = null
        private set

    fun register(delegate: CloudPushSyncDelegate) {
        delegateRef.set(delegate)
    }

    fun unregister(delegate: CloudPushSyncDelegate? = null) {
        if (delegate == null) {
            delegateRef.set(null)
        } else {
            delegateRef.compareAndSet(delegate, null)
        }
    }

    internal fun currentDelegate(): CloudPushSyncDelegate? = delegateRef.get()

    internal fun recordToken(token: String) {
        latestFcmToken = token
    }

    internal fun clearRecordedToken() {
        latestFcmToken = null
    }

    internal suspend fun <T> withTokenRetrievalTimeout(block: suspend () -> T): T? =
        withTimeoutOrNull(TOKEN_RETRIEVAL_TIMEOUT_MS) { block() }

    /**
     * Fetches the current FCM registration token when Firebase is configured, returning `null`
     * safely when `google-services.json` is absent.
     */
    suspend fun fetchCurrentTokenIfConfigured(context: android.content.Context): String? {
        if (!FirebaseRuntime.isConfigured(context)) return null
        return runCatching {
            withTokenRetrievalTimeout {
                FirebaseMessaging.getInstance().token.await()
            }?.also(::recordToken)
        }.getOrNull()
    }

    /**
     * Rotates/deletes the local FCM registration token when online revocation or Firestore device
     * unregistration fails on sign-out/account switch, ensuring Google FCM invalidates the prior
     * token and stops cross-account push delivery (F097).
     */
    suspend fun deleteTokenIfConfigured(context: android.content.Context): Boolean {
        clearRecordedToken()
        if (!FirebaseRuntime.isConfigured(context)) return false
        return runCatching {
            withTokenRetrievalTimeout {
                FirebaseMessaging.getInstance().deleteToken().await()
                true
            } == true
        }.getOrDefault(false)
    }
}

/**
 * Firebase Cloud Messaging service handling data-only inbox wakeups, group updates, cross-platform
 * `peer_sync_v1` pushes, invite pushes, and FCM token rotation.
 *
 * Unlike fire-and-forget coroutines (which Android cancels when `onMessageReceived` returns and
 * releases FCM's wake lock), work executes synchronously inside [onMessageReceived] within a
 * bounded timeout and hands off long downloads / transient retries to expedited [InboxSyncWorker].
 */
class FlashpaperMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationHelper: NotificationHelper by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NotificationHelper(
            context = applicationContext,
            scope = serviceScope,
            ioDispatcher = Dispatchers.IO,
        )
    }

    override fun onCreate() {
        super.onCreate()
        (application as? CloudPushHost)?.preparePushDelivery()
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (token.isBlank()) return
        CloudPushBridge.recordToken(token)
        val delegate = CloudPushBridge.currentDelegate() ?: return
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(TOKEN_REFRESH_TIMEOUT_MS) {
                runCatching { delegate.onFcmTokenRefreshed(token) }
                    .onFailure { error ->
                        FirebaseRuntime.safeLogWarn(TAG, "Failed uploading refreshed FCM token: ${error.javaClass.simpleName}")
                    }
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        if (message.originalPriority == RemoteMessage.PRIORITY_HIGH &&
            message.priority != RemoteMessage.PRIORITY_HIGH
        ) {
            FirebaseRuntime.safeLogWarn(
                TAG,
                "FCM deprioritized high-priority push to priority=${message.priority}",
            )
        }

        val data = message.data
        val delegate = CloudPushBridge.currentDelegate()
        if (data[KEY_TYPE] == "peer_sync_v1") {
            runBlocking(Dispatchers.IO) {
                handlePeerPush(delegate, data, WorkManagerPeerPushScheduler(applicationContext))
            }
            return
        }

        val type = data[KEY_TYPE].orEmpty()
        if (type == TYPE_INVITE) {
            val inviteUrl = data[KEY_INVITE_URL]
            val groupName = data[KEY_GROUP_NAME] ?: "Flashpaper group"
            if (!inviteUrl.isNullOrBlank()) {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(IMMEDIATE_SYNC_TIMEOUT_MS) {
                        if (delegate != null) {
                            runCatching { delegate.onInvitePushReceived(groupName, inviteUrl) }
                        } else {
                            notificationHelper.showInviteNotification(groupName = groupName, inviteUrl = inviteUrl)
                        }
                    }
                }
                return
            }
        }

        if (delegate != null) {
            val completed = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(IMMEDIATE_SYNC_TIMEOUT_MS) {
                    runCatching { delegate.onSilentInboxSyncRequested(data) }
                        .onFailure { error ->
                            FirebaseRuntime.safeLogError(TAG, "Silent inbox push sync failed", error)
                        }
                        .getOrDefault(false)
                }
            }
            if (completed != true) {
                // Timed out (e.g., slow cellular or large VideoEnvelope) or hit a transient error:
                // hand off to expedited WorkManager and, for incoming message pushes while backgrounded,
                // post a privacy-safe placeholder so FCM never deprioritizes future high-priority pushes.
                InboxSyncWorker.enqueueInboxSync(applicationContext, data)
                val recordType = data[KEY_RECORD_TYPE]
                val isMessagePush = type == TYPE_INBOX_SYNC ||
                    recordType == "Message" ||
                    recordType == "VideoEnvelope"
                if (isMessagePush && !delegate.isAppInForeground()) {
                    delegate.onSyncFallbackPlaceholderRequested(recordType)
                }
            }
            return
        }

        // Fallback alert if process woke up without an initialized container.
        if (type == TYPE_INBOX_SYNC) {
            InboxSyncWorker.enqueueInboxSync(applicationContext, data)
            notificationHelper.showPendingSyncPlaceholder(data[KEY_RECORD_TYPE])
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "FlashpaperFcmService"
        private const val IMMEDIATE_SYNC_TIMEOUT_MS: Long = 8_000L
        private const val IMMEDIATE_PEER_MEDIA_TIMEOUT_MS: Long = 6_000L
        private const val PEER_FOLLOW_UP_TIMEOUT_MS: Long = 3_000L
        private const val TOKEN_REFRESH_TIMEOUT_MS: Long = 5_000L

        const val KEY_TYPE: String = "type"
        const val KEY_GROUP_ID: String = "groupId"
        const val KEY_GROUP_NAME: String = "groupName"
        const val KEY_RECORD_ID: String = "recordId"
        const val KEY_RECORD_TYPE: String = "recordType"
        const val KEY_SENDER_NAME: String = "senderName"
        const val KEY_RECIPIENT_UID: String = "recipientUid"
        const val KEY_MEDIA_TYPE: String = "mediaType"
        const val KEY_INVITE_URL: String = "inviteUrl"

        const val TYPE_INBOX_SYNC: String = "inbox_sync"
        const val TYPE_GROUP_UPDATE: String = "group_update"
        const val TYPE_INVITE: String = "invite"

        /**
         * Handles a `peer_sync_v1` push inside FCM's processing window without losing work:
         * 1. Waits up to [readyTimeoutMs] for persisted peer state (auth restoration). If that does
         *    not finish, the payload is replayed later by WorkManager instead of being dropped.
         * 2. Runs `receive()` outside any timeout so its recorded replay IDs, pending media and
         *    media hint are never discarded.
         * 3. Tries an immediate media download within the remaining budget, then hands off to WorkManager.
         * 4. Waits up to [followUpTimeoutMs] for network follow-ups and hands any unfinished ones
         *    to WorkManager, which keeps the process alive until they complete.
         */
        internal suspend fun handlePeerPush(
            delegate: CloudPushSyncDelegate?,
            data: Map<String, String>,
            scheduler: PeerPushWorkScheduler,
            readyTimeoutMs: Long = IMMEDIATE_PEER_MEDIA_TIMEOUT_MS,
            mediaTimeoutMs: Long = IMMEDIATE_PEER_MEDIA_TIMEOUT_MS,
            followUpTimeoutMs: Long = PEER_FOLLOW_UP_TIMEOUT_MS,
        ): PeerPushReceiveResult? {
            if (delegate == null) return null
            val startedAt = System.nanoTime()
            val ready = withTimeoutOrNull(readyTimeoutMs) {
                runCatching { delegate.awaitPeerPushReady() }.isSuccess
            } == true
            if (!ready) {
                scheduler.enqueuePeerPushReplay(data)
                return null
            }
            val outcome = runCatching { delegate.onPeerPushReceived(data) }
                .onFailure { error ->
                    FirebaseRuntime.safeLogWarn(TAG, "Peer push processing failed: ${error.javaClass.simpleName}")
                }
                .getOrNull()
            if (outcome == null) {
                scheduler.enqueuePeerPushReplay(data)
                return null
            }
            val mediaPeerId = outcome.mediaPeerId
            if (mediaPeerId != null && !delegate.isAppInForeground()) {
                // Attempt a short immediate background download while the sender's phone is still awake;
                // if transfer is still in flight or peer is waking, hand off to expedited WorkManager.
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
                val remainingMs = (mediaTimeoutMs - elapsedMs).coerceAtLeast(1L)
                val downloaded = withTimeoutOrNull(remainingMs) {
                    runCatching {
                        delegate.onPeerMediaBackgroundSyncRequested(
                            peerId = mediaPeerId,
                            expectedMediaId = outcome.mediaId,
                            timeoutMs = remainingMs,
                        )
                    }.getOrDefault(false)
                } ?: false
                if (!downloaded) scheduler.enqueuePeerMediaSync(mediaPeerId, outcome.mediaId)
            }
            val followUpsFinished = withTimeoutOrNull(followUpTimeoutMs) {
                runCatching { delegate.awaitPeerPushFollowUps(followUpTimeoutMs) }.getOrDefault(false)
            } ?: false
            if (!followUpsFinished) scheduler.enqueuePeerFollowUps()
            return outcome
        }

        /**
         * Captures membership authorization state (owner + accepted/owner flags per member) so
         * callers never mistake UID-only equality for unchanged authorization.
         */
        internal fun membershipAuthorizationSignature(
            groups: List<com.joeblau.flashpaper.core.model.FlashGroup>,
        ): Map<String, Pair<String, Set<Triple<String, Boolean, Boolean>>>> =
            groups.associate { group ->
                group.id to (
                    group.ownerUid to group.members.map { member ->
                        Triple(member.uid, member.isAccepted, member.isOwner)
                    }.toSet()
                    )
            }

        /**
         * Cold-start-safe push sync helper:
         * 1. Awaits persisted session hydration so `authState` is never still [AuthState.Loading].
         * 2. Snapshots cached group names for post-sync rename reconciliation (C0322).
         * 3. Always awaits an authoritative `fetchAllGroups(requireAuthoritative = true)` BEFORE
         *    calling `syncInbox()` so revoked senders/recipients cannot bypass membership checks
         *    and transient refresh failures propagate for WorkManager retry.
         * 4. Reconciles already-posted notifications when a group rename is observed.
         */
        suspend fun runConcurrentPushSync(
            authRepository: GoogleAuthRepository,
            groupRepository: CloudGroupRepository,
            messageRepository: CloudMessageRepository,
            targetGroupId: String? = null,
            targetAccountUid: String? = null,
        ): Result<List<com.joeblau.flashpaper.core.model.InboxTap>> = coroutineScope {
            val authState = authRepository.awaitSessionRestored()
            if (authState is AuthState.SignedOut) {
                // Signed-out devices must drop incoming pushes without retry workers or placeholder alerts (F097).
                return@coroutineScope Result.failure(PushRecipientMismatch())
            }
            val uid = (authState as? AuthState.SignedIn)?.user?.uid
                ?: return@coroutineScope Result.failure(CloudSyncError.AccountUnavailable())
            if (!targetAccountUid.isNullOrBlank() && targetAccountUid != uid) {
                return@coroutineScope Result.failure(PushRecipientMismatch())
            }

            val cachedGroups = groupRepository.ensureCachedGroupsLoaded(uid)
            val cachedNames = cachedGroups.associate { it.id to it.name }

            val refreshedGroups = try {
                groupRepository.fetchAllGroups(requireAuthoritative = true).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return@coroutineScope Result.failure(error)
            }

            val inboxResult = messageRepository.syncInbox(silent = true, triggeredByPush = true)
            // A rename found by the authoritative refresh must reach already-posted notifications (C0322).
            if (inboxResult.isSuccess && refreshedGroups.associate { it.id to it.name } != cachedNames) {
                messageRepository.reconcileInboxNotifications(alertNewArrival = false, uid = uid)
            }
            inboxResult
        }

        /** Backward-compatible overload for existing callers and tests. */
        suspend fun runConcurrentPushSync(
            groupRepository: CloudGroupRepository,
            messageRepository: CloudMessageRepository,
        ): Result<Result<List<com.joeblau.flashpaper.core.model.InboxTap>>> = coroutineScope {
            val refreshResult = try {
                groupRepository.fetchAllGroups(requireAuthoritative = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return@coroutineScope Result.failure(error)
            }
            if (refreshResult.isFailure) {
                return@coroutineScope Result.failure(
                    refreshResult.exceptionOrNull() ?: CloudSyncError.NetworkError(),
                )
            }
            try {
                Result.success(messageRepository.syncInbox(silent = true, triggeredByPush = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
        }
    }
}
