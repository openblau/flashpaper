package com.joeblau.flashpaper.core.cloud

import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicReference

/** FCM can start a process without launching the first activity. */
interface CloudPushHost {
    fun preparePushDelivery()
}

/**
 * Process-wide push sync delegate registered by [FlashpaperCloudContainer] (or `:app` Application)
 * so [FlashpaperMessagingService] can trigger concurrent group refresh + silent push-coalesced
 * inbox sync without tight DI coupling.
 */
interface CloudPushSyncDelegate {
    fun onPeerPushReceived(payload: Map<String, String>) {}
    suspend fun onFcmTokenRefreshed(token: String)
    suspend fun onSilentInboxSyncRequested(payload: Map<String, String>)
    suspend fun onInvitePushReceived(groupName: String, inviteUrl: String)
}

/**
 * Global hook connecting Android's system-instantiated [FlashpaperMessagingService] to the
 * active [FlashpaperCloudContainer] repositories.
 */
object CloudPushBridge {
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

    /**
     * Fetches the current FCM registration token when Firebase is configured, returning `null`
     * safely when `google-services.json` is absent.
     */
    suspend fun fetchCurrentTokenIfConfigured(context: android.content.Context): String? {
        if (!FirebaseRuntime.isConfigured(context)) return null
        return runCatching {
            FirebaseMessaging.getInstance().token.await().also(::recordToken)
        }.getOrNull()
    }
}

/**
 * Firebase Cloud Messaging service handling data-only silent inbox wakeups, group updates,
 * invite pushes, and FCM token rotation with 1:1 parity to Apple's
 * `AppDelegate.application(_:didReceiveRemoteNotification:)`.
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
        serviceScope.launch {
            runCatching { delegate.onFcmTokenRefreshed(token) }
                .onFailure { error ->
                    FirebaseRuntime.safeLogWarn(TAG, "Failed uploading refreshed FCM token: ${error.javaClass.simpleName}")
                }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        val delegate = CloudPushBridge.currentDelegate()
        if (data[KEY_TYPE] == "peer_sync_v1") {
            // FCM already invokes this on a worker thread. Finish the local authenticated
            // notification before the service can be stopped. No network access here.
            runCatching { delegate?.onPeerPushReceived(data) }
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            val type = data[KEY_TYPE].orEmpty()
            if (type == TYPE_INVITE) {
                val inviteUrl = data[KEY_INVITE_URL]
                val groupName = data[KEY_GROUP_NAME] ?: "Flashpaper group"
                if (!inviteUrl.isNullOrBlank()) {
                    if (delegate != null) {
                        runCatching { delegate.onInvitePushReceived(groupName, inviteUrl) }
                    } else {
                        notificationHelper.showInviteNotification(groupName = groupName, inviteUrl = inviteUrl)
                    }
                    return@launch
                }
            }

            if (delegate != null) {
                runCatching { delegate.onSilentInboxSyncRequested(data) }
                    .onFailure { error ->
                        FirebaseRuntime.safeLogError(TAG, "Silent inbox push sync failed", error)
                    }
                return@launch
            }

            // Fallback alert if process woke up without an initialized container and payload has sender copy.
            val senderName = data[KEY_SENDER_NAME]
            val mediaType = data[KEY_MEDIA_TYPE]
            if (!senderName.isNullOrBlank()) {
                val title = if (mediaType.equals("video", ignoreCase = true)) {
                    NotificationHelper.formatVideoFrom(senderName)
                } else {
                    NotificationHelper.formatPhotoFrom(senderName)
                }
                notificationHelper.showInboxNotification(
                    titles = listOf(title),
                    tapId = data[KEY_RECORD_ID],
                    groupId = data[KEY_GROUP_ID],
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "FlashpaperFcmService"
        const val KEY_TYPE: String = "type"
        const val KEY_GROUP_ID: String = "groupId"
        const val KEY_GROUP_NAME: String = "groupName"
        const val KEY_RECORD_ID: String = "recordId"
        const val KEY_SENDER_NAME: String = "senderName"
        const val KEY_MEDIA_TYPE: String = "mediaType"
        const val KEY_INVITE_URL: String = "inviteUrl"

        const val TYPE_INBOX_SYNC: String = "inbox_sync"
        const val TYPE_GROUP_UPDATE: String = "group_update"
        const val TYPE_INVITE: String = "invite"

        /**
         * Helper mirroring Apple's `AppDelegate.didReceiveRemoteNotification`: runs `fetchAllGroups()`
         * concurrently alongside silent push-coalesced `syncInbox(silent = true, triggeredByPush = true)`.
         */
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
