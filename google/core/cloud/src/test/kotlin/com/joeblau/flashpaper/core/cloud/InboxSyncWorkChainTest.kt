package com.joeblau.flashpaper.core.cloud

import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InboxSyncWorkChainTest {
    private class RecordingDelegate(private val succeeds: Boolean) : CloudPushSyncDelegate {
        val syncedGroups: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        var exhausted = 0

        override suspend fun onFcmTokenRefreshed(token: String) = Unit
        override suspend fun onInvitePushReceived(groupName: String, inviteUrl: String) = Unit
        override suspend fun onSilentInboxSyncRequested(payload: Map<String, String>): Boolean {
            syncedGroups += payload[FlashpaperMessagingService.KEY_GROUP_ID]
            return succeeds
        }
        override fun onSyncFallbackExhausted() {
            exhausted += 1
        }
    }

    @After
    fun clearDelegate() {
        CloudPushBridge.unregister()
    }

    @Test
    fun secondSyncIsKeptBehindTheFirstAndStillRunsWhenTheFirstEndsWithoutADelegate() {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val driver = requireNotNull(WorkManagerTestInitHelper.getTestDriver(app))
        val workManager = WorkManager.getInstance(app)
        fun state(id: UUID) = requireNotNull(workManager.getWorkInfoById(id).get()).state
        CloudPushBridge.unregister()

        InboxSyncWorker.enqueueInboxSync(app, mapOf(FlashpaperMessagingService.KEY_GROUP_ID to "first"))
        InboxSyncWorker.enqueueInboxSync(app, mapOf(FlashpaperMessagingService.KEY_GROUP_ID to "second"))
        val queued = workManager.getWorkInfosForUniqueWork(InboxSyncWorker.UNIQUE_INBOX_SYNC_WORK).get()
        assertEquals(2, queued.size)
        // The second request is appended behind the first, never replacing it.
        val first = queued.single { it.state == WorkInfo.State.ENQUEUED }.id
        val second = queued.single { it.state == WorkInfo.State.BLOCKED }.id

        // The first attempt runs before the process has a push delegate and cannot sync.
        driver.setAllConstraintsMet(first)
        assertEquals(WorkInfo.State.SUCCEEDED, state(first))

        // Its terminal outcome must not cancel the newer push's sync that was queued behind it.
        val delegate = RecordingDelegate(succeeds = true)
        CloudPushBridge.register(delegate)
        assertEquals(WorkInfo.State.ENQUEUED, state(second))
        driver.setAllConstraintsMet(second)
        assertEquals(WorkInfo.State.SUCCEEDED, state(second))
        assertEquals(listOf<String?>("second"), delegate.syncedGroups.toList())
    }

    @Test
    fun exhaustedRetriesShowTheFallbackAndEndWithoutFailingTheChain() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val delegate = RecordingDelegate(succeeds = false)
        CloudPushBridge.register(delegate)
        val worker = TestListenableWorkerBuilder<InboxSyncWorker>(app)
            .setInputData(
                Data.Builder()
                    .putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_INBOX_SYNC)
                    .putString(FlashpaperMessagingService.KEY_GROUP_ID, "group")
                    .build(),
            )
            .setRunAttemptCount(3)
            .build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(1, delegate.exhausted)
        assertTrue(delegate.syncedGroups.isNotEmpty())
    }
}
