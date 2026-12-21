package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Expedited [CoroutineWorker] handling background inbox sync retries, slow-network / large
 * `VideoEnvelope` downloads, and cross-platform `PhoneMedia` background transfer bursts after
 * [FlashpaperMessagingService.onMessageReceived] hands off work beyond its immediate window.
 */
class InboxSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val helper = NotificationHelper(applicationContext)
        return ForegroundInfo(
            NotificationHelper.SYNC_FOREGROUND_NOTIFICATION_ID,
            helper.buildSyncForegroundNotification(),
        )
    }

    // Work is enqueued with APPEND_OR_REPLACE so a newer push's sync queues behind a running one
    // instead of replacing it. WorkManager fails every appended request when its prerequisite
    // fails, so a finished attempt ends in success, never failure, and later syncs still run.
    override suspend fun doWork(): Result {
        (applicationContext as? CloudPushHost)?.preparePushDelivery()
        val delegate = CloudPushBridge.currentDelegate() ?: return Result.success()

        val mode = inputData.getString(KEY_MODE) ?: MODE_INBOX_SYNC
        return when (mode) {
            MODE_PEER_MEDIA_SYNC -> {
                val peerId = inputData.getString(KEY_PEER_ID)
                val mediaId = inputData.getString(KEY_MEDIA_ID)
                val completed = runCatching {
                    delegate.onPeerMediaBackgroundSyncRequested(
                        peerId = peerId,
                        expectedMediaId = mediaId,
                        timeoutMs = PEER_MEDIA_WORKER_TIMEOUT_MS,
                    )
                }.getOrDefault(false)
                if (completed || runAttemptCount >= MAX_PEER_MEDIA_RETRIES) {
                    Result.success()
                } else {
                    Result.retry()
                }
            }

            MODE_PEER_PUSH_REPLAY -> {
                // FCM's window closed before peer state was restored: process the push now.
                val payload = PEER_PUSH_KEYS.mapNotNull { key -> inputData.getString(key)?.let { key to it } }.toMap()
                val outcome = runCatching { delegate.onPeerPushReceived(payload) }.getOrNull()
                if (outcome == null) {
                    return if (runAttemptCount < MAX_PEER_PUSH_RETRIES) Result.retry() else Result.failure()
                }
                val mediaPeerId = outcome.mediaPeerId
                if (mediaPeerId != null && !delegate.isAppInForeground()) {
                    val downloaded = runCatching {
                        delegate.onPeerMediaBackgroundSyncRequested(
                            peerId = mediaPeerId,
                            expectedMediaId = outcome.mediaId,
                            timeoutMs = PEER_MEDIA_WORKER_TIMEOUT_MS,
                        )
                    }.getOrDefault(false)
                    if (!downloaded) enqueuePeerMediaSync(applicationContext, mediaPeerId, outcome.mediaId)
                }
                awaitFollowUps(delegate)
            }

            MODE_PEER_FOLLOW_UPS -> awaitFollowUps(delegate)

            else -> {
                val payload = buildMap {
                    inputData.getString(FlashpaperMessagingService.KEY_TYPE)?.let {
                        put(FlashpaperMessagingService.KEY_TYPE, it)
                    }
                    inputData.getString(FlashpaperMessagingService.KEY_GROUP_ID)?.let {
                        put(FlashpaperMessagingService.KEY_GROUP_ID, it)
                    }
                    inputData.getString(FlashpaperMessagingService.KEY_RECORD_ID)?.let {
                        put(FlashpaperMessagingService.KEY_RECORD_ID, it)
                    }
                    inputData.getString(FlashpaperMessagingService.KEY_RECIPIENT_UID)?.let {
                        put(FlashpaperMessagingService.KEY_RECIPIENT_UID, it)
                    }
                    inputData.getString(KEY_RECORD_TYPE)?.let {
                        put(KEY_RECORD_TYPE, it)
                    }
                }
                val succeeded = runCatching {
                    delegate.onSilentInboxSyncRequested(payload)
                }.getOrDefault(false)
                if (succeeded) {
                    Result.success()
                } else if (runAttemptCount < MAX_INBOX_SYNC_RETRIES) {
                    Result.retry()
                } else {
                    delegate.onSyncFallbackExhausted()
                    Result.success()
                }
            }
        }
    }

    // Follow-ups are persisted in PeerPush's durable outbox and also tracked in memory while in flight.
    // Running this worker restores persisted state, awaits in-flight follow-ups, and drains any
    // remaining outbox items across process death or transient network outages (F119).
    private suspend fun awaitFollowUps(delegate: CloudPushSyncDelegate): Result {
        val ready = runCatching {
            delegate.awaitPeerPushReady()
            true
        }.getOrDefault(false)
        if (!ready) {
            return if (runAttemptCount >= MAX_PEER_PUSH_RETRIES) Result.success() else Result.retry()
        }
        val inFlightFinished = runCatching { delegate.awaitPeerPushFollowUps(PEER_FOLLOW_UP_WORKER_TIMEOUT_MS) }
            .getOrDefault(false)
        val outboxDrained = runCatching { delegate.drainPendingPeerFollowUps() }
            .getOrDefault(false)
        return if ((inFlightFinished && outboxDrained) || runAttemptCount >= MAX_PEER_PUSH_RETRIES) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "InboxSyncWorker"
        const val UNIQUE_INBOX_SYNC_WORK: String = "flashpaper_inbox_sync"
        const val UNIQUE_PEER_MEDIA_WORK_PREFIX: String = "flashpaper_peer_media_"

        const val KEY_MODE: String = "mode"
        const val KEY_RECORD_TYPE: String = "recordType"
        const val KEY_PEER_ID: String = "peerId"
        const val KEY_MEDIA_ID: String = "mediaId"

        const val MODE_INBOX_SYNC: String = "inbox_sync"
        const val MODE_PEER_MEDIA_SYNC: String = "peer_media_sync"
        const val MODE_PEER_PUSH_REPLAY: String = "peer_push_replay"
        const val MODE_PEER_FOLLOW_UPS: String = "peer_follow_ups"
        const val UNIQUE_PEER_FOLLOW_UP_WORK: String = "flashpaper_peer_follow_ups"
        private val PEER_PUSH_KEYS = listOf(FlashpaperMessagingService.KEY_TYPE, "route", "box")
        private const val MAX_PEER_PUSH_RETRIES: Int = 2
        private const val PEER_FOLLOW_UP_WORKER_TIMEOUT_MS: Long = 60_000L

        private const val MAX_INBOX_SYNC_RETRIES: Int = 3
        internal const val MAX_PEER_MEDIA_RETRIES: Int = 6
        internal const val PEER_MEDIA_WORKER_TIMEOUT_MS: Long = 120_000L

        fun enqueueInboxSync(
            context: Context,
            payload: Map<String, String>,
        ) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_INBOX_SYNC)
                .putString(FlashpaperMessagingService.KEY_TYPE, payload[FlashpaperMessagingService.KEY_TYPE])
                .putString(FlashpaperMessagingService.KEY_GROUP_ID, payload[FlashpaperMessagingService.KEY_GROUP_ID])
                .putString(FlashpaperMessagingService.KEY_RECORD_ID, payload[FlashpaperMessagingService.KEY_RECORD_ID])
                .putString(FlashpaperMessagingService.KEY_RECIPIENT_UID, payload[FlashpaperMessagingService.KEY_RECIPIENT_UID])
                .putString(KEY_RECORD_TYPE, payload[KEY_RECORD_TYPE])
                .build()

            val request = OneTimeWorkRequestBuilder<InboxSyncWorker>()
                .setInputData(data)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()

            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_INBOX_SYNC_WORK,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request,
                )
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Unable to enqueue InboxSyncWorker: ${error.javaClass.simpleName}")
            }
        }

        fun enqueuePeerMediaSync(
            context: Context,
            peerId: String?,
            mediaId: String?,
        ) {
            val data = Data.Builder()
                .putString(KEY_MODE, MODE_PEER_MEDIA_SYNC)
                .putString(KEY_PEER_ID, peerId)
                .putString(KEY_MEDIA_ID, mediaId)
                .build()

            val request = OneTimeWorkRequestBuilder<InboxSyncWorker>()
                .setInputData(data)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            val workName = UNIQUE_PEER_MEDIA_WORK_PREFIX + (peerId?.take(24) ?: "all")
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    workName,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request,
                )
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Unable to enqueue peer media worker: ${error.javaClass.simpleName}")
            }
        }

        fun enqueuePeerPushReplay(context: Context, payload: Map<String, String>) {
            val data = Data.Builder().putString(KEY_MODE, MODE_PEER_PUSH_REPLAY)
            PEER_PUSH_KEYS.forEach { key -> data.putString(key, payload[key]) }
            val request = OneTimeWorkRequestBuilder<InboxSyncWorker>()
                .setInputData(data.build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueue(request)
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Unable to enqueue peer push replay: ${error.javaClass.simpleName}")
            }
        }

        fun enqueuePeerFollowUps(context: Context) {
            val request = OneTimeWorkRequestBuilder<InboxSyncWorker>()
                .setInputData(Data.Builder().putString(KEY_MODE, MODE_PEER_FOLLOW_UPS).build())
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_PEER_FOLLOW_UP_WORK,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Unable to enqueue peer follow-ups: ${error.javaClass.simpleName}")
            }
        }
    }
}
