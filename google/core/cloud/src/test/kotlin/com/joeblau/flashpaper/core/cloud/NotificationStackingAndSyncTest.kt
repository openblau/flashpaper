package com.joeblau.flashpaper.core.cloud

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class NotificationStackingAndSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDataStore(scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb") },
        )

    private fun createJpeg(file: File): File {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        return file
    }

    @Test
    fun tenSequentialMessagesStackIntoOneBundleWithExactTenBadgeAndDecrementOnConsume() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPki = InMemoryRemotePkiStoreBackend()
            val sharedMessages = InMemoryMessageStoreBackend()
            val bobDir = tempFolder.newFolder("bob")
            val senderDir = tempFolder.newFolder("senders")

            var bobForeground = false
            val bobAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            bobAuth.signInWithGoogle("tok-bob", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!
            val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = sharedPki)
            bobPki.ensureKeysBootstrapped().getOrThrow()

            val senderMembers = mutableListOf(
                GroupMember(uid = bobUid, displayName = "Bob", isOwner = true, isAccepted = true),
            )
            val senderRepos = mutableListOf<Pair<String, CloudMessageRepository>>()
            val senders = (1..10).map { idx ->
                val name = "Friend$idx"
                val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
                auth.signInWithGoogle("tok-$idx", name, "friend$idx@flashpaper.app", null).getOrThrow()
                val uid = auth.currentUidOrNull()!!
                val pki = CloudPkiRepository(InMemorySecretKeyStore(), { uid }, remoteBackendOverride = sharedPki)
                pki.ensureKeysBootstrapped().getOrThrow()
                senderMembers.add(GroupMember(uid = uid, displayName = name, isOwner = false, isAccepted = true))
                Triple(uid, auth, pki)
            }

            val group = FlashGroup(
                id = "group-ten",
                name = "Weekend Crew",
                ownerUid = bobUid,
                isOwned = true,
                members = senderMembers,
            )

            for ((_, auth, pki) in senders) {
                senderRepos.add(
                    auth.currentUidOrNull()!! to CloudMessageRepository(
                        dataStore = createDataStore(scope),
                        rootDir = File(senderDir, auth.currentUidOrNull()!!).apply { mkdirs() },
                        authRepository = auth,
                        pkiRepository = pki,
                        groupsProvider = { listOf(group.copy(isOwned = false)) },
                        remoteBackendOverride = sharedMessages,
                        scope = scope,
                    ),
                )
            }

            val notificationHelper = NotificationHelper(
                context = app,
                ioDispatcher = Dispatchers.Unconfined,
                isAppInForeground = { bobForeground },
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(group) },
                notificationHelper = notificationHelper,
                isAppInForeground = { bobForeground },
                remoteBackendOverride = sharedMessages,
                scope = scope,
            )

            // Deliver 10 messages one by one while Bob is backgrounded.
            for ((index, pair) in senderRepos.withIndex()) {
                val photo = createJpeg(File(senderDir, "photo_$index.jpg"))
                pair.second.sendMedia(
                    file = photo,
                    mediaType = CaptureMediaType.PHOTO,
                    group = group.copy(isOwned = false),
                    metadata = PlaybackMetadata(capturedAtEpochMs = 1_700_000_000_000L + index * 1_000L),
                ).getOrThrow()

                val synced = bobMessages.syncInbox(silent = true, triggeredByPush = true).getOrThrow()
                assertEquals(index + 1, synced.size)
            }

            val activeAfterTen = manager.activeNotifications.toList()
            val children = activeAfterTen.filter { it.tag == NotificationHelper.TAP_NOTIFICATION_TAG }
            val summary = activeAfterTen.singleOrNull {
                it.tag == null && it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID
            }

            assertEquals("Expected 10 grouped child cards", 10, children.size)
            assertNotNull("Expected 1 group summary card", summary)
            assertTrue(
                "Summary must set FLAG_GROUP_SUMMARY",
                (summary!!.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            )
            assertEquals(NotificationHelper.GROUP_KEY_TAPS, summary.notification.group)
            assertEquals(10, summary.notification.number)
            assertEquals("10 New Taps", summary.notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("+5 more", summary.notification.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString())

            // OEM launchers sum non-summary children's .number -> must sum cleanly to 10 (no double-counting!).
            assertEquals(10, children.sumOf { it.notification.number })
            assertTrue(
                "All child cards must belong to GROUP_KEY_TAPS with GROUP_ALERT_SUMMARY",
                children.all {
                    it.notification.group == NotificationHelper.GROUP_KEY_TAPS &&
                        it.notification.groupAlertBehavior == NotificationCompat.GROUP_ALERT_SUMMARY
                },
            )

            // User opens app and consumes 3 taps -> shade silently decrements 10 -> 7!
            bobForeground = true
            val currentTaps = bobMessages.inboxTaps.value
            for (tap in currentTaps.take(3)) {
                bobMessages.consumeLocalTap(tap.id).getOrThrow()
            }

            val afterSeven = manager.activeNotifications.toList()
            val childrenAfterSeven = afterSeven.filter { it.tag == NotificationHelper.TAP_NOTIFICATION_TAG }
            val summaryAfterSeven = afterSeven.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals(7, childrenAfterSeven.size)
            assertEquals(7, childrenAfterSeven.sumOf { it.notification.number })
            assertEquals(7, summaryAfterSeven.notification.number)
            assertEquals("7 New Taps", summaryAfterSeven.notification.extras.getString(Notification.EXTRA_TITLE))
            assertTrue(
                "Silent consumption update must set FLAG_ONLY_ALERT_ONCE",
                (summaryAfterSeven.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0,
            )

            // Consume 6 more taps (1 remaining) -> summary cancels cleanly, single card stays with number = 1.
            for (tap in bobMessages.inboxTaps.value.take(6)) {
                bobMessages.consumeLocalTap(tap.id).getOrThrow()
            }
            val afterOne = manager.activeNotifications.toList()
            assertEquals(1, afterOne.size)
            assertEquals(NotificationHelper.TAP_NOTIFICATION_TAG, afterOne.single().tag)
            assertEquals(1, afterOne.single().notification.number)

            // Consume final tap -> shade is completely cleared (badge = 0).
            bobMessages.consumeLocalTap(bobMessages.inboxTaps.value.single().id).getOrThrow()
            assertTrue(manager.activeNotifications.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun coldStartPushSyncAwaitsPersistedAuthAndCachedGroupsBeforeScanning() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        val sharedPki = InMemoryRemotePkiStoreBackend()
        val sharedMessages = InMemoryMessageStoreBackend()
        val bobDir = tempFolder.newFolder("bob-cold")
        val aliceDir = tempFolder.newFolder("alice-cold")
        val bobStoreFile = File(tempFolder.root, "bob_cold_start.preferences_pb")
        val bobKeyStore = InMemorySecretKeyStore()

        // 1. Seed Bob's signed-in session, keys, and cached group in a prior process, then shut down.
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val group: FlashGroup
        val aliceUid: String
        val bobUid: String
        try {
            val bobStore1 = PreferenceDataStoreFactory.create(scope = seedScope, produceFile = { bobStoreFile })
            val bobAuth1 = GoogleAuthRepository(bobStore1, scope = seedScope)
            bobAuth1.signInWithGoogle("tok-bob-cold", "Bob", "bob@flashpaper.app", null).getOrThrow()
            bobUid = bobAuth1.currentUidOrNull()!!
            val bobPki1 = CloudPkiRepository(bobKeyStore, { bobUid }, remoteBackendOverride = sharedPki)
            bobPki1.ensureKeysBootstrapped().getOrThrow()

            val aliceAuth = GoogleAuthRepository(createDataStore(seedScope), scope = seedScope)
            aliceAuth.signInWithGoogle("tok-alice-cold", "Alice", "alice@flashpaper.app", null).getOrThrow()
            aliceUid = aliceAuth.currentUidOrNull()!!
            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPki)
            alicePki.ensureKeysBootstrapped().getOrThrow()

            val bobGroups1 = CloudGroupRepository(
                dataStore = bobStore1,
                rootDir = bobDir,
                authRepository = bobAuth1,
                pkiRepository = bobPki1,
                secretKeyStore = bobKeyStore,
                scope = seedScope,
            )
            val created = bobGroups1.createGroup(
                name = "Cold Start Crew",
                iconSpec = GroupIconSpec(),
                iconPngBytes = null,
            ).getOrThrow()
            group = bobGroups1.addLocalMemberForTesting(
                created.id,
                GroupMember(uid = aliceUid, displayName = "Alice", isOwner = false, isAccepted = true),
            )!!

            // Alice sends a photo while Bob's process is dead.
            val aliceMessages = CloudMessageRepository(
                dataStore = createDataStore(seedScope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                remoteBackendOverride = sharedMessages,
                scope = seedScope,
            )
            aliceMessages.sendMedia(
                file = createJpeg(File(aliceDir, "cold.jpg")),
                mediaType = CaptureMediaType.PHOTO,
                group = group.copy(isOwned = false),
                metadata = PlaybackMetadata(capturedAtEpochMs = 1_700_000_000_000L),
            ).getOrThrow()
        } finally {
            seedScope.cancel()
        }

        // 2. Cold-start fresh repositories against a fresh DataStore copy of the persisted file
        // (authState starts Loading, groups start empty) and immediately execute runConcurrentPushSync.
        val bobStoreFile2 = File(tempFolder.root, "bob_cold_start_relaunch.preferences_pb")
        bobStoreFile.copyTo(bobStoreFile2, overwrite = true)
        val coldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val bobStore2 = PreferenceDataStoreFactory.create(scope = coldScope, produceFile = { bobStoreFile2 })
            val bobAuth2 = GoogleAuthRepository(bobStore2, scope = coldScope)
            val bobPki2 = CloudPkiRepository(bobKeyStore, { bobAuth2.currentUidOrNull() }, remoteBackendOverride = sharedPki)
            val bobGroups2 = CloudGroupRepository(
                dataStore = bobStore2,
                rootDir = bobDir,
                authRepository = bobAuth2,
                pkiRepository = bobPki2,
                secretKeyStore = bobKeyStore,
                scope = coldScope,
            )
            val helper = NotificationHelper(
                context = app,
                ioDispatcher = Dispatchers.Unconfined,
                isAppInForeground = { false },
            )
            val bobMessages2 = CloudMessageRepository(
                dataStore = bobStore2,
                rootDir = bobDir,
                authRepository = bobAuth2,
                pkiRepository = bobPki2,
                groupsProvider = { bobGroups2.groups.value },
                notificationHelper = helper,
                isAppInForeground = { false },
                remoteBackendOverride = sharedMessages,
                scope = coldScope,
            )

            val wrongAccount = FlashpaperMessagingService.runConcurrentPushSync(
                authRepository = bobAuth2,
                groupRepository = bobGroups2,
                messageRepository = bobMessages2,
                targetGroupId = group.id,
                targetAccountUid = "another-account",
            )
            assertTrue(wrongAccount.isFailure)

            val result = FlashpaperMessagingService.runConcurrentPushSync(
                authRepository = bobAuth2,
                groupRepository = bobGroups2,
                messageRepository = bobMessages2,
                targetGroupId = group.id,
            )
            assertTrue("Cold-start push sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
            assertEquals(1, manager.activeNotifications.size)
            assertEquals(
                "Photo from Alice",
                manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE),
            )
            assertEquals(
                "Cold Start Crew",
                manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TEXT),
            )
        } finally {
            coldScope.cancel()
        }
    }

    @Test
    fun upgradeClearsUntaggedTapCardsWithoutClearingInvitations() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val helper = NotificationHelper(app, ioDispatcher = Dispatchers.Unconfined)
        helper.createChannels()
        fun post(id: Int, channel: String) {
            manager.notify(id, NotificationCompat.Builder(app, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Test").build())
        }
        post(1001, NotificationHelper.CHANNEL_INVITES)
        post(1002, NotificationHelper.CHANNEL_TAPS)
        helper.reconcileInboxNotificationsSync(
            listOf(InboxNotificationItem("unread", "Photo", timestampMs = 1L)), alertNewArrival = false,
        )
        val unread = manager.activeNotifications.single { it.notification.channelId == NotificationHelper.CHANNEL_TAPS }
        assertEquals(NotificationHelper.TAP_NOTIFICATION_TAG, unread.tag)
        assertEquals(1, unread.notification.number)

        post(1003, NotificationHelper.CHANNEL_TAPS)
        helper.reconcileInboxNotificationsSync(emptyList(), alertNewArrival = false)
        assertEquals(1001, manager.activeNotifications.single().id)
    }

    @Test
    fun pendingSyncPlaceholderReplacesSilentlyAndExpeditedWorkerRetriesTransientFailure() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        var nowMs = 1_700_000_000_000L
        val helper = NotificationHelper(
            context = app,
            ioDispatcher = Dispatchers.Unconfined,
            isAppInForeground = { false },
            clockMs = { nowMs },
        )

        helper.showPendingSyncPlaceholder(recordType = "VideoEnvelope")
        val placeholder = manager.activeNotifications.single()
        assertEquals(NotificationHelper.PENDING_SYNC_TAG, placeholder.tag)
        assertEquals("New Video", placeholder.notification.extras.getString(Notification.EXTRA_TITLE))

        // Decryption finishes 3 seconds later -> replaces placeholder in place without double-alerting.
        nowMs += 3_000L
        helper.reconcileInboxNotificationsSync(
            items = listOf(
                InboxNotificationItem(
                    id = "tap-vid-1",
                    title = "Video from Alice",
                    body = "Crew",
                    timestampMs = nowMs,
                ),
            ),
            alertNewArrival = true,
        )
        val afterDecrypt = manager.activeNotifications.single()
        assertEquals(NotificationHelper.TAP_NOTIFICATION_TAG, afterDecrypt.tag)
        assertEquals("Video from Alice", afterDecrypt.notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(
            "Replacing a recent placeholder must suppress duplicate chime",
            (afterDecrypt.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0,
        )

        // Verify expedited InboxSyncWorker delegates both inbox_sync retry/success and peer_media_sync.
        val attempts = AtomicInteger(0)
        var syncedPeerId: String? = null
        var syncedMediaId: String? = null
        val testDelegate = object : CloudPushSyncDelegate {
            override suspend fun onFcmTokenRefreshed(token: String) = Unit
            override suspend fun onInvitePushReceived(groupName: String, inviteUrl: String) = Unit
            override suspend fun onSilentInboxSyncRequested(payload: Map<String, String>): Boolean {
                return attempts.incrementAndGet() >= 2
            }
            override suspend fun onPeerMediaBackgroundSyncRequested(
                peerId: String?,
                expectedMediaId: String?,
                timeoutMs: Long,
            ): Boolean {
                syncedPeerId = peerId
                syncedMediaId = expectedMediaId
                return true
            }
        }
        CloudPushBridge.register(testDelegate)
        try {
            val worker1 = TestListenableWorkerBuilder<InboxSyncWorker>(app)
                .setInputData(
                    Data.Builder()
                        .putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_INBOX_SYNC)
                        .putString(FlashpaperMessagingService.KEY_GROUP_ID, "g-1")
                        .build(),
                )
                .build()
            assertEquals(ListenableWorker.Result.retry(), worker1.doWork())

            val worker2 = TestListenableWorkerBuilder<InboxSyncWorker>(app)
                .setInputData(
                    Data.Builder()
                        .putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_INBOX_SYNC)
                        .putString(FlashpaperMessagingService.KEY_GROUP_ID, "g-1")
                        .build(),
                )
                .build()
            assertEquals(ListenableWorker.Result.success(), worker2.doWork())

            val peerWorker = TestListenableWorkerBuilder<InboxSyncWorker>(app)
                .setInputData(
                    Data.Builder()
                        .putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_PEER_MEDIA_SYNC)
                        .putString(InboxSyncWorker.KEY_PEER_ID, "peer-abc")
                        .putString(InboxSyncWorker.KEY_MEDIA_ID, "media-123")
                        .build(),
                )
                .build()
            assertEquals(ListenableWorker.Result.success(), peerWorker.doWork())
            assertEquals("peer-abc", syncedPeerId)
            assertEquals("media-123", syncedMediaId)
        } finally {
            CloudPushBridge.unregister(testDelegate)
        }
    }

    @Test
    fun pendingPeerMediaMergesWithLocalInboxWithoutDoubleCountingAndGroupEventsStayOnInvitesChannel() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var foreground = false
            val bobDir = tempFolder.newFolder("bob-peer")
            val bobStore = createDataStore(scope)
            val bobAuth = GoogleAuthRepository(bobStore, scope = scope)
            bobAuth.signInWithGoogle("tok-bob-p", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!
            val keyStore = InMemorySecretKeyStore()
            val ownerPair = PublicKeyCryptography.generateAgreementKeyPair()
            keyStore.storeAgreementKeyPair(ownerPair)

            val helper = NotificationHelper(
                context = app,
                ioDispatcher = Dispatchers.Unconfined,
                isAppInForeground = { false },
            )
            val peerPush = PeerPush(
                authState = MutableStateFlow(bobAuth.authState.value),
                context = app,
                keyStore = keyStore,
                notifications = helper,
                scope = scope,
                ownedGroup = { null },
                onInbox = {},
                uid = { bobUid },
            )
            val bobMessages = CloudMessageRepository(
                dataStore = bobStore,
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = CloudPkiRepository(keyStore, { bobUid }),
                groupsProvider = { emptyList() },
                peerPush = peerPush,
                notificationHelper = helper,
                isAppInForeground = { foreground },
                scope = scope,
            )

            // 2 local inbox files + 3 unresolved peer media hints = 5 stacked notifications!
            createJpeg(MediaStoragePaths.nextInboxFile(bobDir, bobUid, CaptureMediaType.PHOTO, 1_700_000_001_000L))
            createJpeg(MediaStoragePaths.nextInboxFile(bobDir, bobUid, CaptureMediaType.PHOTO, 1_700_000_002_000L))
            bobMessages.loadLocalInbox(bobUid)

            val now = System.currentTimeMillis()
            for (i in 1..3) {
                peerPush.recordPendingPeerMedia(
                    bobUid,
                    PendingPeerMediaRecord(
                        id = "peer-media-$i",
                        route = "route-1",
                        title = "Cross-Platform Crew",
                        body = "Alice sent a photo.",
                        groupId = "g-x",
                        timestampMs = now + i,
                    ),
                )
            }

            bobMessages.reconcileInboxNotifications(alertNewArrival = true, uid = bobUid)
            val summary5 = manager.activeNotifications.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals(5, summary5.notification.number)
            assertEquals("5 New Taps", summary5.notification.extras.getString(Notification.EXTRA_TITLE))

            // When peer-media-1 finishes downloading into inbox/, markPendingPeerMediaResolved deduplicates it!
            assertTrue(peerPush.markPendingPeerMediaResolved(bobUid, "peer-media-1"))
            createJpeg(MediaStoragePaths.nextInboxFile(bobDir, bobUid, CaptureMediaType.PHOTO, 1_700_000_003_000L))
            bobMessages.loadLocalInbox(bobUid)
            bobMessages.reconcileInboxNotifications(alertNewArrival = false, uid = bobUid)

            val summaryAfterCommit = manager.activeNotifications.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals("Resolved peer media must NOT double-count", 5, summaryAfterCommit.notification.number)

            // Group membership events go on CHANNEL_INVITES and do not inflate GROUP_KEY_TAPS!
            helper.showGroupEventNotification("Cross-Platform Crew", "A new member joined your group.", "g-x")
            val groupEvent = manager.activeNotifications.single { it.notification.channelId == NotificationHelper.CHANNEL_INVITES }
            assertEquals("A new member joined your group.", groupEvent.notification.extras.getString(Notification.EXTRA_TEXT))
            val tapsSummary = manager.activeNotifications.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals(5, tapsSummary.notification.number)
            assertFalse(groupEvent.tag == NotificationHelper.TAP_NOTIFICATION_TAG)

            foreground = true
            bobMessages.reconcileInboxNotifications(alertNewArrival = false, uid = bobUid)
            assertEquals(2, peerPush.activePendingNotificationItems(bobUid).size)
            val summary3 = manager.activeNotifications.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals(3, summary3.notification.number)

            foreground = false
            bobMessages.reconcileInboxNotifications(alertNewArrival = false, uid = bobUid)
            val summaryRestored = manager.activeNotifications.single { it.id == NotificationHelper.SUMMARY_NOTIFICATION_ID }
            assertEquals(5, summaryRestored.notification.number)

            foreground = true
            bobMessages.inboxTaps.value.forEach { bobMessages.consumeLocalTap(it.id).getOrThrow() }
            assertEquals(NotificationHelper.CHANNEL_INVITES, manager.activeNotifications.single().notification.channelId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun channelVerificationAndCategoryIdsSurviveOfflineReconciliation() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val helper = NotificationHelper(
                context = app,
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                isAppInForeground = { false },
            )
            helper.createChannels()
            listOf(
                NotificationHelper.CHANNEL_TAPS,
                NotificationHelper.CHANNEL_INVITES,
                NotificationHelper.CHANNEL_SYNC,
            ).forEach { assertNotNull(manager.getNotificationChannel(it)) }

            helper.reconcileInboxNotificationsSync(
                items = listOf(
                    InboxNotificationItem("tap-a", "Photo A", timestampMs = 2L),
                    InboxNotificationItem("tap-b", "Photo B", timestampMs = 1L),
                ),
                alertNewArrival = true,
            )
            helper.showGroupEventNotification("Crew", "A new member joined your group.", "group-a")
            helper.showInviteNotification("Crew", "https://flashpaper.joeblau.com/invite/synthetic-token-1234567890")
            helper.scheduleNoConnectivityAlert(delayMs = 0L)

            val active = manager.activeNotifications.toList()
            assertEquals(6, active.size)
            assertEquals(active.size, active.map { it.id }.toSet().size)
            assertEquals(active.size, active.map { it.tag to it.id }.toSet().size)
            val group = active.single { it.tag == NotificationHelper.GROUP_EVENT_NOTIFICATION_TAG }
            val invite = active.single { it.tag == NotificationHelper.INVITE_NOTIFICATION_TAG }
            assertTrue(group.id >= 100_000_000)
            assertTrue(invite.id >= 200_000_000)
            assertTrue(active.any { it.notification.channelId == NotificationHelper.CHANNEL_SYNC })

            helper.cancelNoConnectivityAlert()
            assertTrue(manager.activeNotifications.none { it.notification.channelId == NotificationHelper.CHANNEL_SYNC })
            helper.scheduleNoConnectivityAlert(delayMs = 10_000L)
            helper.cancelNoConnectivityAlert()
            assertTrue(manager.activeNotifications.none { it.notification.channelId == NotificationHelper.CHANNEL_SYNC })
        } finally {
            scope.cancel()
        }
    }
}
