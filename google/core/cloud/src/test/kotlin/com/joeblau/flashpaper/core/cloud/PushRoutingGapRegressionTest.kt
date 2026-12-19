package com.joeblau.flashpaper.core.cloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.firebase.messaging.RemoteMessage
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Notification manager whose channel creation can be dropped or held open by a test. */
@Implements(NotificationManager::class)
class ControllableNotificationManagerShadow : ShadowNotificationManager() {
    companion object {
        @Volatile var dropChannels: Boolean = false
        @Volatile var creationEntered: CountDownLatch? = null
        @Volatile var releaseCreation: CountDownLatch? = null

        fun reset() {
            dropChannels = false
            creationEntered = null
            releaseCreation = null
        }
    }

    @Implementation
    override fun createNotificationChannels(channelList: List<NotificationChannel>) {
        creationEntered?.countDown()
        releaseCreation?.await(10, TimeUnit.SECONDS)
        if (!dropChannels) super.createNotificationChannels(channelList)
    }
}

/**
 * Regression coverage for verified gaps in issue #94 (push routing and paired transfers).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PushRoutingGapRegressionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class Fixture(
        val uid: String,
        val scope: CoroutineScope,
        val keys: InMemorySecretKeyStore,
        val current: AgreementKeyPair,
    )

    private class RecordingScheduler : PeerPushWorkScheduler {
        val replays = mutableListOf<Map<String, String>>()
        val mediaSyncs = mutableListOf<Pair<String?, String?>>()
        var followUps = 0

        override fun enqueuePeerPushReplay(payload: Map<String, String>) {
            replays += payload
        }

        override fun enqueuePeerMediaSync(peerId: String?, mediaId: String?) {
            mediaSyncs += peerId to mediaId
        }

        override fun enqueuePeerFollowUps() {
            followUps += 1
        }
    }

    private class ProcessorDelegate(private val processor: PeerPushProcessor) : CloudPushSyncDelegate {
        override suspend fun awaitPeerPushReady() = processor.awaitReady()
        override suspend fun onPeerPushReceived(payload: Map<String, String>) = processor.onPeerPushReceived(payload)
        override suspend fun awaitPeerPushFollowUps(timeoutMs: Long) = processor.awaitFollowUps(timeoutMs)
        override suspend fun onFcmTokenRefreshed(token: String) = Unit
        override suspend fun onSilentInboxSyncRequested(payload: Map<String, String>) = true
        override suspend fun onInvitePushReceived(groupName: String, inviteUrl: String) = Unit
    }

    /** Persisted state that is not readable until [gate] opens, so auth stays Loading. */
    private class GatedDataStore(
        private val delegate: DataStore<Preferences>,
        private val gate: CompletableDeferred<Unit>,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            gate.await()
            emitAll(delegate.data)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            gate.await()
            return delegate.updateData(transform)
        }
    }

    private class FailingWritesDataStore(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
        override val data: Flow<Preferences> get() = delegate.data
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw IOException("Storage unavailable")
    }

    /** java.lang.management is not on the Android compile classpath; the test JVM provides it. */
    private class TenuredHeapPools {
        private val poolClass = Class.forName("java.lang.management.MemoryPoolMXBean")
        private val usageClass = Class.forName("java.lang.management.MemoryUsage")
        private val pools: List<Any> = (
            Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getMemoryPoolMXBeans").invoke(null) as List<*>
            ).filterNotNull().filter { pool ->
            val type = poolClass.getMethod("getType").invoke(pool).toString()
            val name = poolClass.getMethod("getName").invoke(pool) as String
            type.contains("Heap", ignoreCase = true) && !name.contains("Eden") && !name.contains("Survivor")
        }
        val available get() = pools.isNotEmpty()

        private fun sum(method: String) = pools.sumOf { pool ->
            usageClass.getMethod("getUsed").invoke(poolClass.getMethod(method).invoke(pool)) as Long
        }

        fun used() = sum("getUsage")
        fun peak() = sum("getPeakUsage")
        fun resetPeak() = pools.forEach { poolClass.getMethod("resetPeakUsage").invoke(it) }
    }

    @Before
    fun clearTransferState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        app.getSharedPreferences("peer_push_v1", 0).edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
        ControllableNotificationManagerShadow.reset()
    }

    private fun fixture(uid: String = "owner"): Fixture {
        val keys = InMemorySecretKeyStore()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        keys.storeAgreementKeyPair(current)
        keys.storeKey("pairing.$uid", current.publicKey)
        return Fixture(uid, CoroutineScope(SupervisorJob() + Dispatchers.IO), keys, current)
    }

    private fun makePush(
        fixture: Fixture,
        uid: () -> String? = { fixture.uid },
        ownedGroup: (String) -> FlashGroup? = { null },
        backgroundConnector: PeerMediaConnector? = null,
        handler: suspend (String, Map<String, String>) -> Pair<Int, String> = { _, _ -> 204 to "" },
    ): PeerPush {
        val app = RuntimeEnvironment.getApplication()
        return PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = fixture.keys,
            notifications = NotificationHelper(app, scope = fixture.scope, isAppInForeground = { true }),
            scope = fixture.scope,
            ownedGroup = ownedGroup,
            onInbox = {},
            mediaBackgroundConnector = backgroundConnector,
            postForResponseOverride = handler,
            uid = uid,
        )
    }

    private fun storeRows(fixture: Fixture, rows: List<PhoneMembership>) {
        RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0).edit()
            .putString("groups." + fixture.current.publicKey.web64(), phoneMembershipJson.encodeToString(rows))
            .commit()
    }

    private fun pair(fixture: Fixture, peer: ByteArray) {
        val encoder = java.util.Base64.getEncoder()
        RuntimeEnvironment.getApplication().getSharedPreferences("paired_phones", 0).edit()
            .putBoolean(encoder.encodeToString(fixture.current.publicKey) + "." + encoder.encodeToString(peer), true)
            .commit()
    }

    private fun groupRows(owned: Boolean, vararg peers: AgreementKeyPair): List<PhoneMembership> {
        val group = UUID.randomUUID().toString()
        val generation = System.currentTimeMillis()
        return peers.map {
            PhoneMembership(group, "Crew", it.publicKey.web64(), owned, generation, PhoneMembership.State.MEMBER, viaLink = true)
        }
    }

    private fun tapPayload(sender: AgreementKeyPair, fixture: Fixture, row: PhoneMembership): Map<String, String> {
        val remote = PeerChannel(sender, fixture.current.publicKey)
        val signal = GroupSignal(GroupSignal.Action.SEND_TAP, row.group, row.generation, sentAt = row.generation / 1000)
        return mapOf("type" to "peer_sync_v1", "route" to remote.destination, "box" to remote.sealBytes(signal.encode()))
    }

    private fun createJpeg(file: File): File {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        return file
    }

    private fun createDataStore(scope: CoroutineScope, name: String = UUID.randomUUID().toString()): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(tempFolder.root, "$name.preferences_pb") })

    private fun waitUntil(message: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    // C0326: a slow follow-up no longer shares (or loses) the receive budget.
    @Test
    fun slowPeerFollowUpOutlivesPushWindowAndIsHandedToWorkManager() = runBlocking {
        val fixture = fixture()
        val sender = PublicKeyCryptography.generateAgreementKeyPair()
        val recipient = PublicKeyCryptography.generateAgreementKeyPair()
        val rows = groupRows(owned = true, sender, recipient)
        storeRows(fixture, rows)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val push = makePush(fixture) { _, fields ->
            if (fields["action"] == "notify") {
                started.complete(Unit)
                release.await()
            }
            synchronized(calls) { calls += fields["action"].orEmpty() }
            204 to ""
        }
        val delegate = ProcessorDelegate(PeerPushProcessor({}, push::receive, PeerPushFollowUpRunner(fixture.scope)))
        val scheduler = RecordingScheduler()

        val outcome = FlashpaperMessagingService.handlePeerPush(
            delegate, tapPayload(sender, fixture, rows[0]), scheduler,
            readyTimeoutMs = 2_000L, mediaTimeoutMs = 2_000L, followUpTimeoutMs = 200L,
        )
        assertNotNull("receive() must keep its result even when follow-ups are slow", outcome)
        assertTrue(outcome!!.handled)
        assertEquals(1, scheduler.followUps)
        assertTrue(scheduler.replays.isEmpty())
        withTimeout(5_000L) { started.await() }
        assertTrue("The slow follow-up must still be running, not cancelled", synchronized(calls) { calls.isEmpty() })

        // The handed-off worker keeps the process alive until the follow-up finishes.
        CloudPushBridge.register(delegate)
        try {
            val worker = TestListenableWorkerBuilder<InboxSyncWorker>(RuntimeEnvironment.getApplication())
                .setInputData(Data.Builder().putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_PEER_FOLLOW_UPS).build())
                .build()
            val result = async(Dispatchers.IO) { worker.doWork() }
            delay(200L)
            assertFalse(result.isCompleted)
            release.complete(Unit)
            assertEquals(ListenableWorker.Result.success(), withTimeout(5_000L) { result.await() })
            assertEquals(listOf("notify"), synchronized(calls) { calls.toList() })
        } finally {
            CloudPushBridge.unregister(delegate)
        }

        // A media hint survives a slow follow-up and still reaches the media handoff.
        val slow = CompletableDeferred<Unit>()
        val mediaDelegate = object : CloudPushSyncDelegate by delegate {
            val runner = PeerPushFollowUpRunner(fixture.scope)
            override suspend fun onPeerPushReceived(payload: Map<String, String>): PeerPushReceiveResult {
                val result = PeerPushReceiveResult(true, "peer-a", "media-a", listOf<PeerPushFollowUp>({ slow.await() }))
                runner.start(result.followUps)
                return result
            }
            override suspend fun awaitPeerPushFollowUps(timeoutMs: Long) = runner.await(timeoutMs)
        }
        val mediaScheduler = RecordingScheduler()
        val mediaOutcome = FlashpaperMessagingService.handlePeerPush(
            mediaDelegate, mapOf("type" to "peer_sync_v1"), mediaScheduler,
            readyTimeoutMs = 1_000L, mediaTimeoutMs = 200L, followUpTimeoutMs = 100L,
        )
        assertEquals("peer-a", mediaOutcome?.mediaPeerId)
        assertEquals(listOf<Pair<String?, String?>>("peer-a" to "media-a"), mediaScheduler.mediaSyncs)
        assertEquals(1, mediaScheduler.followUps)
        slow.complete(Unit)
        fixture.scope.cancel()
    }

    // C0327: a cold-start peer push waits for auth restoration and is replayed, never dropped.
    @Test
    fun coldStartPeerPushWaitsForAuthRestorationAndIsReplayedAfterTimeout() = runBlocking {
        val fixture = fixture()
        val sender = PublicKeyCryptography.generateAgreementKeyPair()
        val recipient = PublicKeyCryptography.generateAgreementKeyPair()
        val rows = groupRows(owned = true, sender, recipient)
        storeRows(fixture, rows)

        val storeFile = File(tempFolder.root, "cold_peer_auth.preferences_pb")
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val seedAuth = GoogleAuthRepository(
                PreferenceDataStoreFactory.create(scope = seedScope, produceFile = { storeFile }),
                scope = seedScope,
            )
            seedAuth.signInWithGoogle("tok-peer-cold", "Bob", "bob@flashpaper.app", null).getOrThrow()
        } finally {
            seedScope.cancel()
        }
        val relaunched = File(tempFolder.root, "cold_peer_auth_relaunch.preferences_pb")
        storeFile.copyTo(relaunched, overwrite = true)
        val gate = CompletableDeferred<Unit>()
        val auth = GoogleAuthRepository(
            GatedDataStore(PreferenceDataStoreFactory.create(scope = fixture.scope, produceFile = { relaunched }), gate),
            scope = fixture.scope,
        )
        assertTrue(auth.authState.value is AuthState.Loading)

        val calls = mutableListOf<String>()
        val push = makePush(fixture, uid = { if (auth.authState.value is AuthState.SignedIn) fixture.uid else null }) { _, fields ->
            synchronized(calls) { calls += fields["action"].orEmpty() }
            204 to ""
        }
        val delegate = ProcessorDelegate(
            PeerPushProcessor({ auth.awaitSessionRestored() }, push::receive, PeerPushFollowUpRunner(fixture.scope)),
        )
        val scheduler = RecordingScheduler()
        val first = tapPayload(sender, fixture, rows[0])

        assertNull(
            FlashpaperMessagingService.handlePeerPush(delegate, first, scheduler, readyTimeoutMs = 200L),
        )
        assertEquals("A push that outlasts restoration must be replayed by WorkManager", listOf(first), scheduler.replays)

        // Driving the delegate while auth is still Loading waits instead of dropping the push.
        val pending = async(Dispatchers.IO) { delegate.onPeerPushReceived(first) }
        delay(200L)
        assertFalse(pending.isCompleted)
        gate.complete(Unit)
        assertTrue(withTimeout(5_000L) { pending.await() }.handled)
        assertTrue(delegate.awaitPeerPushFollowUps(5_000L))
        assertEquals(listOf("notify"), synchronized(calls) { calls.toList() })

        // The replay worker processes a push the FCM window could not.
        val second = tapPayload(sender, fixture, rows[0])
        CloudPushBridge.register(delegate)
        try {
            val input = Data.Builder().putString(InboxSyncWorker.KEY_MODE, InboxSyncWorker.MODE_PEER_PUSH_REPLAY)
            second.forEach { (key, value) -> input.putString(key, value) }
            val worker = TestListenableWorkerBuilder<InboxSyncWorker>(RuntimeEnvironment.getApplication())
                .setInputData(input.build())
                .build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals(listOf("notify", "notify"), synchronized(calls) { calls.toList() })
        } finally {
            CloudPushBridge.unregister(delegate)
        }
        fixture.scope.cancel()
    }

    // C0335: connect() and the injected background connector share one relay session per route.
    @Test
    fun concurrentBackgroundSyncsOpenOneRelaySessionPerRouteAtATime() = runBlocking {
        val fixture = fixture()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val row = groupRows(owned = false, peer).single()
        storeRows(fixture, listOf(row))
        val inside = AtomicInteger(0)
        val maximum = AtomicInteger(0)
        val tickets = AtomicInteger(0)
        val push = makePush(fixture) { _, fields ->
            if (fields["action"] == "stream") {
                tickets.incrementAndGet()
                maximum.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                delay(300L)
                inside.decrementAndGet()
                503 to ""
            } else {
                204 to ""
            }
        }
        listOf(
            async { push.media.syncInBackground(row.peer, timeoutMs = 5_000L) },
            async { push.media.syncInBackground(row.peer, timeoutMs = 5_000L) },
        ).awaitAll()
        assertEquals(2, tickets.get())
        assertEquals("Only one relay ticket/socket may be open per route", 1, maximum.get())

        val connectorInside = AtomicInteger(0)
        val connectorMaximum = AtomicInteger(0)
        val connected = makePush(fixture, backgroundConnector = { _, _, _, _ ->
            connectorMaximum.accumulateAndGet(connectorInside.incrementAndGet(), ::maxOf)
            delay(200L)
            connectorInside.decrementAndGet()
        })
        listOf(
            async { connected.media.syncInBackground(row.peer, timeoutMs = 5_000L) },
            async { connected.media.syncInBackground(row.peer, timeoutMs = 5_000L) },
        ).awaitAll()
        assertEquals(1, connectorMaximum.get())
        fixture.scope.cancel()
    }

    // C0340: the production forwarding path (enqueue from a file) never holds the whole transfer in memory.
    @Test
    fun maximumSizeFileForwardingKeepsHeapGrowthBounded() = runBlocking {
        val fixture = fixture()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val row = groupRows(owned = false, peer).single()
        storeRows(fixture, listOf(row))
        val push = makePush(fixture)
        val source = tempFolder.newFile("forward.mov")
        source.outputStream().use { output ->
            val buffer = ByteArray(MediaFrame.CHUNK)
            repeat(MediaFrame.MAX / MediaFrame.CHUNK) { output.write(buffer) }
        }
        // Large arrays are allocated outside the young generation, so its peak shows a whole-file read.
        val pools = TenuredHeapPools()
        assumeTrue(pools.available)
        repeat(3) { System.gc(); Thread.sleep(20) }
        val before = pools.used()
        pools.resetPeak()
        val id = UUID.randomUUID()
        push.media.enqueue(source, MediaFrame.MAX, 3, listOf(row), id, System.currentTimeMillis())
        val growth = pools.peak() - before
        assertTrue("Forwarding a maximum-size file grew the heap by $growth bytes", growth < 32L * 1024L * 1024L)
        val channel = push.channel(fixture.uid, row.peer)
        val chunks = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "peer-media/${channel.incoming}/$id")
            .listFiles().orEmpty()
        assertEquals(MediaFrame.MAX / MediaFrame.CHUNK, chunks.size)
        fixture.scope.cancel()
    }

    // G1_065: closing the last membership retires the session, directory, receipts and pending media.
    @Test
    fun closingLastMembershipRetiresSessionDirectoryReceiptsAndPendingMedia() = runBlocking {
        val fixture = fixture()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val row = groupRows(owned = false, owner).single()
        storeRows(fixture, listOf(row))
        val sessionStarted = CompletableDeferred<Unit>()
        val sessionCancelled = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val push = makePush(fixture) { _, fields ->
            synchronized(calls) { calls += fields["action"].orEmpty() }
            if (fields["action"] == "stream") {
                sessionStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    sessionCancelled.complete(Unit)
                }
            }
            204 to ""
        }
        val route = push.channel(fixture.uid, row.peer).incoming
        push.media.enqueue(byteArrayOf(1, 2, 3), 1, listOf(row))
        val routeDir = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "peer-media/$route")
        assertTrue(routeDir.isDirectory)
        val receipts = RuntimeEnvironment.getApplication().getSharedPreferences("peer_media_receipts", 0)
        receipts.edit().putString("ids.$route", UUID.randomUUID().toString())
            .putLong("updated.$route", System.currentTimeMillis()).commit()
        push.recordPendingPeerMedia(
            fixture.uid,
            PendingPeerMediaRecord(UUID.randomUUID().toString(), route, "Crew", "Photo", timestampMs = System.currentTimeMillis()),
        )
        assertEquals(1, push.activePendingNotificationItems(fixture.uid).size)
        push.mediaForeground(true)
        withTimeout(5_000L) { sessionStarted.await() }

        val remote = PeerChannel(owner, fixture.current.publicKey)
        val removal = GroupSignal(GroupSignal.Action.REMOVE, row.group, row.generation, sentAt = System.currentTimeMillis() / 1000)
        val outcome = push.receive(mapOf("route" to remote.destination, "box" to remote.sealBytes(removal.encode())))
        assertTrue(outcome.handled)
        assertTrue(push.memberships().isEmpty())

        withTimeout(5_000L) { sessionCancelled.await() }
        waitUntil("Route directory must be deleted") { !routeDir.exists() }
        assertFalse(receipts.contains("ids.$route"))
        assertFalse(receipts.contains("updated.$route"))
        assertTrue(push.activePendingNotificationItems(fixture.uid).isEmpty())
        outcome.followUps.forEach { it() }
        assertTrue(synchronized(calls) { "revoke" in calls })
        push.mediaForeground(false)
        fixture.scope.cancel()
    }

    // C0322: a group renamed during background reconciliation shows its current name.
    @Test
    fun renamedGroupNameReachesPostedNotificationsAfterBackgroundRefresh() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPki = InMemoryRemotePkiStoreBackend()
            val sharedMessages = InMemoryMessageStoreBackend()
            val bobStore = createDataStore(scope, "bob_rename")
            val bobAuth = GoogleAuthRepository(bobStore, scope = scope)
            bobAuth.signInWithGoogle("tok-bob-rename", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!
            val bobKeys = InMemorySecretKeyStore()
            val bobPki = CloudPkiRepository(bobKeys, { bobUid }, remoteBackendOverride = sharedPki)
            bobPki.ensureKeysBootstrapped().getOrThrow()
            val aliceAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            aliceAuth.signInWithGoogle("tok-alice-rename", "Alice", "alice@flashpaper.app", null).getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPki)
            alicePki.ensureKeysBootstrapped().getOrThrow()

            val bobDir = tempFolder.newFolder("bob-rename")
            val bobGroups = CloudGroupRepository(
                dataStore = bobStore,
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                secretKeyStore = bobKeys,
                scope = scope,
            )
            val created = bobGroups.createGroup("Old Crew", GroupIconSpec(), null).getOrThrow()
            val group = bobGroups.addLocalMemberForTesting(
                created.id,
                GroupMember(uid = aliceUid, displayName = "Alice", isOwner = false, isAccepted = true),
            )!!
            val aliceDir = tempFolder.newFolder("alice-rename")
            CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                remoteBackendOverride = sharedMessages,
                scope = scope,
            ).sendMedia(
                file = createJpeg(File(aliceDir, "rename.jpg")),
                mediaType = CaptureMediaType.PHOTO,
                group = group.copy(isOwned = false),
                metadata = PlaybackMetadata(capturedAtEpochMs = 1_700_000_000_000L),
            ).getOrThrow()

            val bobMessages = CloudMessageRepository(
                dataStore = bobStore,
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { bobGroups.groups.value },
                notificationHelper = NotificationHelper(app, ioDispatcher = Dispatchers.Unconfined, isAppInForeground = { false }),
                isAppInForeground = { false },
                remoteBackendOverride = sharedMessages,
                scope = scope,
            )
            fun postedBody() = manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TEXT)

            assertTrue(
                FlashpaperMessagingService.runConcurrentPushSync(bobAuth, bobGroups, bobMessages, targetGroupId = group.id).isSuccess,
            )
            assertEquals("Old Crew", postedBody())

            // The group is renamed elsewhere: only the background refresh sees the new name.
            val cacheKey = stringPreferencesKey("cached_groups.$bobUid")
            val raw = bobStore.data.first()[cacheKey]!!
            bobStore.edit { it[cacheKey] = raw.replace("Old Crew", "New Crew") }
            assertEquals("Old Crew", bobGroups.groups.value.single { it.id == group.id }.name)

            assertTrue(
                FlashpaperMessagingService.runConcurrentPushSync(bobAuth, bobGroups, bobMessages, targetGroupId = group.id).isSuccess,
            )
            assertEquals("New Crew", bobGroups.groups.value.single { it.id == group.id }.name)
            assertEquals("New Crew", postedBody())
        } finally {
            scope.cancel()
        }
    }

    // C0330: unpair prunes lists against current values, so a concurrent list change survives.
    @Test
    fun unpairKeepsConcurrentPeerListChanges() = runBlocking {
        val fixture = fixture()
        val (a, b, d) = List(3) { PublicKeyCryptography.generateAgreementKeyPair().publicKey }
        listOf(a, b, d).forEach { pair(fixture, it) }
        val push = makePush(fixture)
        push.saveList("Friends", setOf(a.web64(), d.web64()))
        val field = "list." + fixture.current.publicKey.web64() + ".Friends"
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("peer_push_v1", 0)

        val unpaired: Job
        synchronized(push) {
            unpaired = fixture.scope.launch { push.unpair(d.web64()) }
            waitUntil("unpair must reach the peer-state lock") {
                Thread.getAllStackTraces().any { (thread, stack) ->
                    thread.state == Thread.State.BLOCKED && stack.any { it.className.contains("unpair") }
                }
            }
            // A concurrent saveList commits B while unpair waits for the lock.
            prefs.edit().putStringSet(field, setOf(a.web64(), b.web64(), d.web64())).commit()
        }
        unpaired.join()

        assertEquals(setOf(a.web64(), b.web64()), prefs.getStringSet(field, null))
        assertEquals(setOf(a.web64(), b.web64()), makePush(fixture).contacts().lists["Friends"])
        fixture.scope.cancel()
    }

    // C0341: forwarding commits nothing once the sender's or a target's membership ends mid-enqueue.
    @Test
    fun forwardingCommitsNothingWhenOwnerOrTargetMembershipEnds() = runBlocking {
        val fixture = fixture()
        val sender = PublicKeyCryptography.generateAgreementKeyPair()
        val target = PublicKeyCryptography.generateAgreementKeyPair()
        val other = PublicKeyCryptography.generateAgreementKeyPair()
        val (senderRow, targetRow, otherRow) = groupRows(owned = true, sender, target, other)
        storeRows(fixture, listOf(senderRow, targetRow, otherRow))
        val push = makePush(fixture)
        val file = tempFolder.newFile("forward.jpg").apply { writeBytes(ByteArray(MediaFrame.CHUNK + 9) { 7 }) }
        val root = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "peer-media")

        // The forwarding owner leaves after staging but before commit.
        val ownerGone = UUID.randomUUID()
        push.media.beforeEnqueueCommit = { push.endMembership(senderRow) }
        val ownerResult = runCatching {
            push.media.enqueue(file, file.length().toInt(), 1, listOf(targetRow), ownerGone, System.currentTimeMillis(), source = senderRow)
        }
        assertTrue(ownerResult.exceptionOrNull() is IllegalStateException)
        val targetRoute = push.channel(fixture.uid, targetRow.peer).incoming
        assertFalse(File(root, "$targetRoute/$ownerGone").exists())
        assertTrue(File(root, targetRoute).listFiles().orEmpty().none { it.name.startsWith(".") })

        // A target leaves after staging but before commit. Hold its route so retirement cannot mask a commit.
        val targetGone = UUID.randomUUID()
        push.media.beforeEnqueueCommit = { push.endMembership(targetRow) }
        push.media.withRouteSession(targetRoute) {
            val targetResult = runCatching {
                push.media.enqueue(file, file.length().toInt(), 1, listOf(targetRow, otherRow), targetGone, System.currentTimeMillis())
            }
            assertTrue(targetResult.exceptionOrNull() is IllegalStateException)
            assertFalse(File(root, "$targetRoute/$targetGone").exists())
            val otherRoute = push.channel(fixture.uid, otherRow.peer).incoming
            assertFalse(File(root, "$otherRoute/$targetGone").exists())
        }
        push.media.beforeEnqueueCommit = null
        fixture.scope.cancel()
    }

    // C0343: a peer whose clock rolled back still updates its profile.
    @Test
    fun profileUpdatesApplyWhenSenderClockRollsBack() = runBlocking {
        val fixture = fixture()
        val requester = PublicKeyCryptography.generateAgreementKeyPair()
        val member = PublicKeyCryptography.generateAgreementKeyPair()
        val (requesterRow, memberRow) = groupRows(owned = true, requester, member)
        storeRows(fixture, listOf(requesterRow, memberRow))
        val group = FlashGroup(requesterRow.group, "Crew", fixture.uid, isOwned = true)
        val push = makePush(fixture, ownedGroup = { id -> group.takeIf { it.id == id } })
        // The roster lists the owner first, then the member whose profile was stored.
        suspend fun memberName() = decodePhoneRoster(push.rosterSnapshot(fixture.uid, requesterRow)!!)
            .people.last().displayName

        push.storePeerProfile(fixture.uid, memberRow, PeerProfile("Alpha", null, sent = 2_000L))
        assertEquals("Alpha", memberName())
        push.storePeerProfile(fixture.uid, memberRow, PeerProfile("Beta", null, sent = 1_000L))
        assertEquals("Beta", memberName())
        fixture.scope.cancel()
    }

    // C0344: a failed follow-up overrides an earlier NEW_DATA pass for every waiter.
    @Test
    fun coalescedFollowUpFailureOverridesEarlierNewData() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val scans = AtomicInteger(0)
            val first = async {
                coordinator.request(triggeredByPush = false) {
                    if (scans.incrementAndGet() == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        InboxSyncOutcome.NEW_DATA
                    } else {
                        InboxSyncOutcome.FAILED
                    }
                }
            }
            firstStarted.await()
            val pushed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                coordinator.request(triggeredByPush = true) { InboxSyncOutcome.NO_DATA }
            }
            kotlinx.coroutines.yield()
            releaseFirst.complete(Unit)
            assertEquals(InboxSyncOutcome.FAILED, first.await())
            assertEquals(InboxSyncOutcome.FAILED, pushed.await())
            assertEquals(2, scans.get())
        } finally {
            scope.cancel()
        }
    }

    // C0355: a failed group refresh with an empty cache or missing target group fails the push sync.
    @Test
    fun missingGroupRefreshFailureFailsPushSyncForRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            auth.signInWithGoogle("tok-refresh-fail", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val uid = auth.currentUidOrNull()!!
            val keys = InMemorySecretKeyStore()
            val pki = CloudPkiRepository(keys, { uid }, remoteBackendOverride = InMemoryRemotePkiStoreBackend())
            pki.ensureKeysBootstrapped().getOrThrow()
            val dir = tempFolder.newFolder("refresh-fail")
            val groups = CloudGroupRepository(
                dataStore = FailingWritesDataStore(createDataStore(scope)),
                rootDir = dir,
                authRepository = auth,
                pkiRepository = pki,
                secretKeyStore = keys,
                scope = scope,
            )
            val messages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = dir,
                authRepository = auth,
                pkiRepository = pki,
                groupsProvider = { groups.groups.value },
                remoteBackendOverride = InMemoryMessageStoreBackend(),
                scope = scope,
            )
            assertTrue(groups.fetchAllGroups().isFailure)
            assertTrue(messages.syncInbox(silent = true, triggeredByPush = true).isSuccess)

            val emptyCache = FlashpaperMessagingService.runConcurrentPushSync(auth, groups, messages)
            assertTrue("An empty cache whose refresh failed must be retried", emptyCache.isFailure)
            val missingTarget = FlashpaperMessagingService.runConcurrentPushSync(
                auth, groups, messages, targetGroupId = "missing-group",
            )
            assertTrue("A missing target group whose refresh failed must be retried", missingTarget.isFailure)
        } finally {
            scope.cancel()
        }
    }

    // C0357: channels count as created only after they exist, and concurrent callers wait.
    @Test
    @Config(shadows = [ControllableNotificationManagerShadow::class])
    fun channelCreationIsVerifiedAndConcurrentCallersWaitForIt() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        val channelIds = listOf(NotificationHelper.CHANNEL_TAPS, NotificationHelper.CHANNEL_INVITES, NotificationHelper.CHANNEL_SYNC)
        channelIds.forEach { manager.deleteNotificationChannel(it) }

        ControllableNotificationManagerShadow.dropChannels = true
        val helper = NotificationHelper(app, ioDispatcher = Dispatchers.Unconfined)
        helper.createChannels()
        assertNull(manager.getNotificationChannel(NotificationHelper.CHANNEL_TAPS))
        ControllableNotificationManagerShadow.dropChannels = false
        helper.createChannels()
        channelIds.forEach { assertNotNull("A dropped channel must be retried: $it", manager.getNotificationChannel(it)) }

        channelIds.forEach { manager.deleteNotificationChannel(it) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ControllableNotificationManagerShadow.creationEntered = entered
        ControllableNotificationManagerShadow.releaseCreation = release
        val concurrent = NotificationHelper(app, ioDispatcher = Dispatchers.Unconfined)
        val first = thread { concurrent.createChannels() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val secondDone = CountDownLatch(1)
        val second = thread {
            concurrent.createChannels()
            secondDone.countDown()
        }
        assertFalse("A concurrent caller must not return before creation finishes", secondDone.await(200, TimeUnit.MILLISECONDS))
        release.countDown()
        first.join(5_000L)
        second.join(5_000L)
        assertTrue(secondDone.await(0, TimeUnit.MILLISECONDS))
        channelIds.forEach { assertNotNull(manager.getNotificationChannel(it)) }
    }

    // C0358: cancelling while the delayed alert is already posting leaves no offline alert.
    @Test
    @Config(shadows = [ControllableNotificationManagerShadow::class])
    fun offlineAlertCancelledWhilePostingLeavesNoAlert() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            ControllableNotificationManagerShadow.creationEntered = entered
            ControllableNotificationManagerShadow.releaseCreation = release
            val helper = NotificationHelper(app, scope = scope, ioDispatcher = Dispatchers.IO, isAppInForeground = { false })

            helper.scheduleNoConnectivityAlert(delayMs = 0L)
            // The delayed job is past delay() and inside the post when connectivity returns.
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cancel = thread { helper.cancelNoConnectivityAlert() }
            Thread.sleep(200L)
            release.countDown()
            cancel.join(5_000L)
            runBlocking { scope.coroutineContext[Job]!!.children.forEach { it.join() } }
            assertTrue(
                "Offline alert must not survive a cancel that raced its post",
                manager.activeNotifications.none { it.notification.extras.getString(Notification.EXTRA_TITLE) == NotificationHelper.NO_CONNECTIVITY_TITLE },
            )
        } finally {
            scope.cancel()
        }
    }

    // G1_114: a push for another account is dropped: no retry worker and no placeholder.
    @Test
    fun pushForAnotherAccountIsDroppedWithoutWorkerOrPlaceholder() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val container = FlashpaperCloudContainer(
            context = app,
            secretKeyStore = InMemorySecretKeyStore(),
            isAppInForeground = { false },
            fcmTokenRegistrar = object : FcmDeviceTokenRegistrar {
                override suspend fun registerDeviceToken(uid: String, deviceId: String, fcmToken: String, updatedAtEpochMs: Long) = Unit
                override suspend fun unregisterDeviceToken(uid: String, deviceId: String) = Unit
            },
        )
        try {
            container.authRepository.signInDemoOffline("Alice").getOrThrow()
            val service = Robolectric.buildService(FlashpaperMessagingService::class.java).create().get()
            service.onMessageReceived(
                RemoteMessage.Builder("sender@fcm.googleapis.com")
                    .setData(
                        mapOf(
                            FlashpaperMessagingService.KEY_TYPE to FlashpaperMessagingService.TYPE_INBOX_SYNC,
                            FlashpaperMessagingService.KEY_RECIPIENT_UID to "another-account",
                            FlashpaperMessagingService.KEY_RECORD_TYPE to "Message",
                        ),
                    )
                    .build(),
            )
            assertTrue(manager.activeNotifications.none { it.tag == NotificationHelper.PENDING_SYNC_TAG })
            assertTrue(
                WorkManager.getInstance(app).getWorkInfosForUniqueWork(InboxSyncWorker.UNIQUE_INBOX_SYNC_WORK).get().isEmpty(),
            )
        } finally {
            container.authRepository.signOut()
            container.close()
        }
    }
}
