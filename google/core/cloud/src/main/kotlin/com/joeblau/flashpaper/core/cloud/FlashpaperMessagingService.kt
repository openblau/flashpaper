package com.joeblau.flashpaper.core.cloud

import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.joeblau.flashpaper.core.model.AuthState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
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
    suspend fun onPeerPushReceived(payload: Map<String, String>): PeerPushReceiveResult = PeerPushReceiveResult()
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
            val startedAt = System.nanoTime()
            val outcome = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(IMMEDIATE_PEER_MEDIA_TIMEOUT_MS) {
                    runCatching { delegate?.onPeerPushReceived(data) }.getOrNull()
                }
            }
            if (outcome != null && outcome.mediaPeerId != null && delegate != null && !delegate.isAppInForeground()) {
                // Attempt a short immediate background download while the sender's phone is still awake;
                // if transfer is still in flight or peer is waking, hand off to expedited WorkManager.
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
                val remainingMs = (IMMEDIATE_PEER_MEDIA_TIMEOUT_MS - elapsedMs).coerceAtLeast(1L)
                val downloaded = runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(remainingMs) {
                        runCatching {
                            delegate.onPeerMediaBackgroundSyncRequested(
                                peerId = outcome.mediaPeerId,
                                expectedMediaId = outcome.mediaId,
                                timeoutMs = remainingMs,
                            )
                        }.getOrDefault(false)
                    } ?: false
                }
                if (!downloaded) {
                    InboxSyncWorker.enqueuePeerMediaSync(
                        context = applicationContext,
                        peerId = outcome.mediaPeerId,
                        mediaId = outcome.mediaId,
                    )
                }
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
         * Cold-start-safe push sync helper:
         * 1. Awaits persisted session hydration so `authState` is never still [AuthState.Loading].
         * 2. Hydrates cached groups from DataStore before scanning.
         * 3. If cached groups are empty or missing [targetGroupId], awaits `fetchAllGroups()` FIRST
         *    so `syncInbox()` scans the right group immediately.
         * 4. Otherwise refreshes groups concurrently with `syncInbox()`, and runs one follow-up
         *    `syncInbox()` pass if `fetchAllGroups()` discovered any new or updated group roster.
         */
        suspend fun runConcurrentPushSync(
            authRepository: GoogleAuthRepository,
            groupRepository: CloudGroupRepository,
            messageRepository: CloudMessageRepository,
            targetGroupId: String? = null,
            targetAccountUid: String? = null,
        ): Result<List<com.joeblau.flashpaper.core.model.InboxTap>> = coroutineScope {
            val authState = authRepository.awaitSessionRestored()
            val uid = (authState as? AuthState.SignedIn)?.user?.uid
                ?: return@coroutineScope Result.failure(CloudSyncError.AccountUnavailable())
            if (!targetAccountUid.isNullOrBlank() && targetAccountUid != uid) {
                return@coroutineScope Result.failure(CloudSyncError.AccountUnavailable())
            }

            val cachedGroups = groupRepository.ensureCachedGroupsLoaded(uid)
            val missingTargetGroup = !targetGroupId.isNullOrBlank() &&
                targetGroupId != "public" &&
                cachedGroups.none { it.id == targetGroupId }

            if (cachedGroups.isEmpty() || missingTargetGroup) {
                val refreshed = runCatching { groupRepository.fetchAllGroups().getOrThrow() }
                if (refreshed.isFailure) {
                    return@coroutineScope Result.failure(refreshed.exceptionOrNull() ?: CloudSyncError.NetworkError())
                }
                return@coroutineScope messageRepository.syncInbox(silent = true, triggeredByPush = true)
            }

            val cachedSignature = cachedGroups.associate { it.id to it.members.map { m -> m.uid }.toSet() }
            val groupsJob = async { runCatching { groupRepository.fetchAllGroups() } }
            val inboxResult = messageRepository.syncInbox(silent = true, triggeredByPush = true)
            val refreshedGroups = groupsJob.await().getOrNull()?.getOrNull()
            if (refreshedGroups != null) {
                val refreshedSignature = refreshedGroups.associate { it.id to it.members.map { m -> m.uid }.toSet() }
                if (refreshedSignature != cachedSignature) {
                    return@coroutineScope messageRepository.syncInbox(silent = true, triggeredByPush = true)
                }
            }
            inboxResult
        }

        /** Backward-compatible overload for existing callers and tests. */
        suspend fun runConcurrentPushSync(
            groupRepository: CloudGroupRepository,
            messageRepository: CloudMessageRepository,
        ) = coroutineScope {
            val groupsJob = async { runCatching { groupRepository.fetchAllGroups() } }
            val inboxResult = runCatching {
                messageRepository.syncInbox(silent = true, triggeredByPush = true)
            }
            groupsJob.await()
            inboxResult
        }
    }
}
