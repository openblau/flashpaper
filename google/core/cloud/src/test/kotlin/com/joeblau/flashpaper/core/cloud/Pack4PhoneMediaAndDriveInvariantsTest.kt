package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.model.PhoneRoster
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SendMediaOutcome
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import com.joeblau.flashpaper.core.model.GroupIconMark
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Comprehensive Pack 4 invariant regression tests covering PhoneMedia, PersonalDrive,
 * CloudKitDelivery, PeerPush media/replay/reconciliation, and CloudMessageRepository bridging.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Pack4PhoneMediaAndDriveInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val app: Context get() = RuntimeEnvironment.getApplication()
    // Valid 1x1 JFIF JPEG with proper SOF0/DHT/SOS/EOI headers recognized by Android BitmapFactory & Robolectric.
    private val validJpegBytes: ByteArray = Base64.getDecoder().decode(
        "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q==",
    )

    @Before
    fun clearSharedPrefs() {
        app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("paired_phones", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
        File(app.filesDir, "inbox").deleteRecursively()
        File(app.cacheDir, "phone-rosters").deleteRecursively()
    }

    private fun pair(owner: AgreementKeyPair, peer: ByteArray) {
        val enc = Base64.getEncoder()
        app.getSharedPreferences("paired_phones", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("${enc.encodeToString(owner.publicKey)}.${enc.encodeToString(peer)}", true)
            .commit()
    }

    private class FakePeerDriveTransport : PeerDriveTransport {
        val blobs = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val deletedIds = CopyOnWriteArrayList<String>()
        val uploadCount = AtomicInteger(0)
        val pruneCount = AtomicInteger(0)
        @Volatile var failDelete: Boolean = false
        @Volatile var failDownload: ((String) -> Throwable?)? = null

        override suspend fun upload(
            uid: String,
            recipients: Set<String>,
            ciphertext: ByteArray,
            transferId: String,
            kind: String,
        ): String {
            val id = "drive_file_${uploadCount.incrementAndGet()}_${transferId.take(8)}"
            blobs[id] = ciphertext.copyOf()
            return id
        }

        override suspend fun download(uid: String, fileId: String, limit: Long): ByteArray {
            failDownload?.invoke(fileId)?.let { throw it }
            val bytes = blobs[fileId] ?: throw DriveFileNotFoundException("Not found")
            if (bytes.size.toLong() > limit) throw DriveFileTooLargeException("Too large")
            return bytes.copyOf()
        }

        override suspend fun delete(uid: String, fileId: String) {
            if (failDelete) throw IOException("transient delete error")
            deletedIds += fileId
            blobs.remove(fileId)
        }

        override suspend fun pruneExpired(uid: String, maxAgeMs: Long) {
            pruneCount.incrementAndGet()
        }
    }

    private fun createDataStore(scope: CoroutineScope) = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { File(tempFolder.newFolder("ds-${UUID.randomUUID()}"), "prefs.preferences_pb") },
    )

    // -------------------------------------------------------------------------
    // F015: Key rotation migrates PhoneMedia pending/tracked/outbound queues BEFORE store()
    // -------------------------------------------------------------------------
    @Test
    fun f015_keyRotationMigratesPhoneMediaQueuesAndTrackedPeers() = runBlocking {
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val nowMs = 1_800_000_000_000L
        val groupId = UUID.randomUUID().toString()
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.alice", local.publicKey)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val drive = FakePeerDriveTransport()
        try {
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser("alice", "Alice", "alice@example.com"), needsProfileSetup = false)),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { FlashGroup(groupId, "Crew", "alice", isOwned = true) },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, _ -> 204 to "" },
                uid = { "alice" },
                clockMs = { nowMs },
            )
            pair(local, oldPeer.publicKey)
            val oldPeerId = oldPeer.publicKey.web64()
            val newPeerId = newPeer.publicKey.web64()
            val oldChannel = PeerChannel(local, oldPeer.publicKey)
            val newChannel = PeerChannel(local, newPeer.publicKey)

            val memberRow = PhoneMembership(groupId, "Crew", oldPeerId, owned = true, generation = nowMs, state = State.MEMBER)
            val prefs = app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE)
            prefs.edit().putString("groups.${local.publicKey.web64()}", kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()),
                listOf(memberRow),
            )).commit()

            val mediaId = UUID.randomUUID()
            val snapId = UUID.randomUUID()
            val mediaPtr = PeerDriveMedia(
                type = 1, group = groupId, generation = nowMs, toOwner = true, id = mediaId,
                sent = nowMs, size = 10, contentKey = PublicKeyCryptography.generateSymmetricKey(),
                fileId = "file-media-1", senderName = "Bob",
            )
            val snapPtr = PeerDriveSnapshot(
                kind = PeerDriveSnapshot.PROFILE_KIND, group = groupId, generation = nowMs, toOwner = true,
                id = snapId, sent = nowMs, size = 10, contentKey = PublicKeyCryptography.generateSymmetricKey(),
                fileId = "file-snap-1",
            )
            push.media.enqueuePendingMedia("alice", oldPeerId, oldChannel.incoming, mediaPtr)
            push.media.enqueueIncomingSnapshot("alice", oldPeerId, oldChannel.incoming, snapPtr)
            // Seed a tracked upload and outbound pointer referencing oldPeerId.
            val upload = TrackedDriveUpload("t1", "file-out-1", setOf(oldPeerId), nowMs)
            val outbound = StoredOutboundPointer.from("file-out-1", oldPeerId, mediaPtr.copy(toOwner = false), nowMs)
            val history = app.getSharedPreferences("peer_media_receipts", Context.MODE_PRIVATE)
            val j = kotlinx.serialization.json.Json { encodeDefaults = true }
            history.edit()
                .putString(push.media.trackedUploadsKey("alice"), j.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(TrackedDriveUpload.serializer()), listOf(upload),
                ))
                .putString(push.media.outboundPointersKey("alice"), j.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(StoredOutboundPointer.serializer()), listOf(outbound),
                ))
                .commit()

            // Trigger FPK1 remote peer rotation.
            val rotate = PeerKeyRotate.create(oldPeer, newPeer, local.publicKey, nowMs / 1000)
            val senderChannel = PeerChannel(oldPeer, local.publicKey)
            val res = push.receive(mapOf("route" to senderChannel.destination, "box" to senderChannel.sealBytes(rotate)))
            assertTrue(res.handled)

            val migratedMedia = push.media.loadPendingMedia("alice").single()
            assertEquals(newPeerId, migratedMedia.peer)
            assertEquals(newChannel.incoming, migratedMedia.route)

            val migratedSnap = push.media.loadPendingSnapshots("alice").single()
            assertEquals(newPeerId, migratedSnap.peer)
            assertEquals(newChannel.incoming, migratedSnap.route)

            val migratedUpload = push.media.loadTrackedUploads("alice").single()
            assertEquals(setOf(newPeerId), migratedUpload.pendingPeers)

            val migratedOutbound = push.media.loadOutboundPointers("alice").single()
            assertEquals(newPeerId, migratedOutbound.peer)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F022, F081, F176: Owner forwarding durability, fresh UUID/clock, no ACK on failure, no duplicate inbox on retry
    // -------------------------------------------------------------------------
    @Test
    fun f022_f081_f176_ownerForwardingFailureRetriesWithoutDuplicateInboxOrEarlyAck() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val bob = PublicKeyCryptography.generateAgreementKeyPair()
        val carol = PublicKeyCryptography.generateAgreementKeyPair()
        val groupId = UUID.randomUUID().toString()
        var nowMs = 1_800_000_000_000L
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.alice", owner.publicKey)
        }
        val sentPosts = CopyOnWriteArrayList<Map<String, String>>()
        val failCarolSend = AtomicBoolean(true)
        val inboxCount = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val drive = FakePeerDriveTransport()
        try {
            val bobId = bob.publicKey.web64()
            val carolId = carol.publicKey.web64()
            val carolDest = PeerChannel(owner, carol.publicKey).destination
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser("alice", "Alice", "alice@example.com"), needsProfileSetup = false)),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { FlashGroup(groupId, "Crew", "alice", isOwned = true) },
                onInbox = { inboxCount.incrementAndGet() },
                driveTransport = drive,
                postForResponseOverride = { _, fields ->
                    if (failCarolSend.get() && fields["action"] == "notify" && fields["route"] == carolDest) {
                        500 to "transient"
                    } else {
                        sentPosts += fields
                        204 to ""
                    }
                },
                uid = { "alice" },
                clockMs = { nowMs },
            )
            pair(owner, bob.publicKey)
            pair(owner, carol.publicKey)
            val rows = listOf(
                PhoneMembership(groupId, "Crew", bobId, owned = true, generation = nowMs - 10_000L, state = State.MEMBER),
                PhoneMembership(groupId, "Crew", carolId, owned = true, generation = nowMs - 10_000L, state = State.MEMBER),
            )
            app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE).edit()
                .putString("groups.${owner.publicKey.web64()}", kotlinx.serialization.json.Json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()), rows,
                ))
                .putString("name.${owner.publicKey.web64()}.$bobId", "Private Nickname")
                .putString("profile.name.${owner.publicKey.web64()}.$bobId", "Bob Published")
                .commit()

            // Bob sends a photo that is 23h59m old (F176 test!).
            val staleSent = nowMs - (PeerDriveMedia.DAY_MS - 60_000L)
            val incomingId = UUID.randomUUID()
            val (cipher, contentKey) = PeerDriveMedia.seal(validJpegBytes, groupId, 1, incomingId)
            drive.blobs["bob-blob-1"] = cipher
            val bobChannel = PeerChannel(owner, bob.publicKey)
            val pointer = PeerDriveMedia(
                type = 1, group = groupId, generation = nowMs - 10_000L, toOwner = true,
                id = incomingId, sent = staleSent, size = validJpegBytes.size,
                contentKey = contentKey, fileId = "bob-blob-1", senderName = "",
            )
            push.media.enqueuePendingMedia("alice", bobId, bobChannel.incoming, pointer)

            // First sync: Carol send fails -> inbox committed ONCE, forwarding fails, NO receipt & NO FPD2 ACK!
            val firstOk = push.media.syncInBackground(bobId, incomingId.toString(), timeoutMs = 10_000L)
            assertFalse(firstOk)
            val inboxDir = MediaStoragePaths.inboxDirectory(app.filesDir, "alice")
            val filesAfterFirst = inboxDir.listFiles().orEmpty().filter { it.extension == "jpg" }
            assertEquals(1, filesAfterFirst.size)
            assertFalse(push.media.alreadyReceived(bobChannel.incoming, incomingId.toString()))
            assertEquals(0, sentPosts.count { it["action"] == "silent" })
            val checkpoint = push.media.loadPendingMedia("alice").single()
            assertTrue(checkpoint.committedToInbox)
            assertFalse(checkpoint.forwardedToPeers)

            // Second sync: Carol send succeeds -> NO duplicate inbox file, Carol receives fresh UUID + current clock + published name (F076, F176), Bob receives FPD2 ACK!
            failCarolSend.set(false)
            val secondOk = push.media.syncInBackground(bobId, incomingId.toString(), timeoutMs = 10_000L)
            assertTrue(secondOk)
            val filesAfterSecond = inboxDir.listFiles().orEmpty().filter { it.extension == "jpg" }
            assertEquals("Retry must NOT duplicate local inbox photo", 1, filesAfterSecond.size)
            assertTrue(push.media.alreadyReceived(bobChannel.incoming, incomingId.toString()))
            assertEquals(1, sentPosts.count { it["action"] == "silent" })

            // Verify Carol's forwarded FPD1 packet used a fresh transfer UUID, current clock, and published name (NOT private nickname!).
            val carolNotify = sentPosts.single { it["action"] == "notify" && it["route"] == carolDest }
            val carolChannel = PeerChannel(carol, owner.publicKey)
            val forwardedPtr = PeerDriveMedia.decode(carolChannel.decrypt(carolNotify.getValue("box")), nowMs)
            assertNotEquals("Forwarded packet must mint fresh UUID (F176)", incomingId, forwardedPtr.id)
            assertEquals("Forwarded packet must use current clock (F176)", nowMs, forwardedPtr.sent)
            assertEquals("Forwarded senderName must use published profile, never private nickname (F076)", "Bob Published", forwardedPtr.senderName)

            // Verify TrackedDriveUpload stamped current upload time (nowMs), NOT staleSent (F176)!
            val tracked = push.media.loadTrackedUploads("alice").single()
            assertEquals(nowMs, tracked.createdAtMs)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F035 & F139: CloudKitDelivery cooperative cancellation + bounded HTTPS allowlisted redirects
    // -------------------------------------------------------------------------
    @Test
    fun f035_cloudKitDownloadCancelsCooperatively() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val id = "ckp_${UUID.randomUUID()}_shortGuid1"
            val root = server.url("/database/1/iCloud.com.joeblau.flashpaper").toString().trimEnd('/')
            val job = launch(Dispatchers.IO) {
                CloudKitDelivery.downloadInternal(
                    id = id,
                    limit = 16,
                    root = root,
                    isDebugBuild = false,
                    devToken = "",
                    prodToken = "a".repeat(64),
                    urlValidator = { true },
                )
            }
            // The call is in flight once the server has read it. Time only the cancellation, not a slow start.
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(20, TimeUnit.SECONDS) })
            val started = System.nanoTime()
            job.cancel()
            job.join()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Cancelled CloudKit HTTP call must abort promptly (took ${elapsedMs}ms)", elapsedMs < 2_500L)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun f139_cloudKitRedirectValidationAndAllowlist() {
        val origin = "https://cvws.icloud-content.com/asset/1".toHttpUrl()
        // Allowlisted HTTPS redirect on Apple CDN passes up to MAX_REDIRECTS - 1.
        val valid = CloudKitDelivery.validatedRedirectUrl(
            current = origin,
            location = "https://cdn2.icloud-content.com/blob/abc",
            redirectCount = 0,
        )
        assertNotNull(valid)
        assertEquals("cdn2.icloud-content.com", valid!!.host)

        // Reject > MAX_REDIRECTS.
        assertNull(
            CloudKitDelivery.validatedRedirectUrl(
                current = origin,
                location = "https://cdn2.icloud-content.com/blob/abc",
                redirectCount = CloudKitDelivery.MAX_REDIRECTS,
            ),
        )
        // Reject HTTP downgrade.
        assertNull(
            CloudKitDelivery.validatedRedirectUrl(
                current = origin,
                location = "http://cdn2.icloud-content.com/blob/abc",
                redirectCount = 0,
            ),
        )
        // Reject foreign host.
        assertNull(
            CloudKitDelivery.validatedRedirectUrl(
                current = origin,
                location = "https://evil.example.com/payload",
                redirectCount = 0,
            ),
        )
        // Reject embedded userinfo.
        assertNull(
            CloudKitDelivery.validatedRedirectUrl(
                current = origin,
                location = "https://user:pass@cdn2.icloud-content.com/blob/abc",
                redirectCount = 0,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // F086 & F180 & F181: StorageBackend parsing + environment mismatch + debug prod fallback
    // -------------------------------------------------------------------------
    @Test
    fun f086_f180_cloudKitBackendParsingAndEnvironmentResolution() {
        val uid = UUID.randomUUID().toString()
        assertEquals(
            CloudKitDelivery.StorageBackend.CloudKitShare(uid, "abc123", CloudKitDelivery.Environment.DEVELOPMENT),
            CloudKitDelivery.parseBackend("ckd_${uid}_abc123"),
        )
        assertEquals(
            CloudKitDelivery.StorageBackend.CloudKitShare(uid, "abc123", CloudKitDelivery.Environment.PRODUCTION),
            CloudKitDelivery.parseBackend("ckp_${uid}_abc123"),
        )
        assertEquals(
            CloudKitDelivery.StorageBackend.CloudKitShare(uid, "abc123", null),
            CloudKitDelivery.parseBackend("cks_${uid}_abc123"),
        )
        assertEquals(
            CloudKitDelivery.StorageBackend.CloudKitPublic("ck1_$uid"),
            CloudKitDelivery.parseBackend("ck1_$uid"),
        )
        // Unknown future prefix must resolve to Unsupported, NEVER GoogleDrive!
        assertEquals(
            CloudKitDelivery.StorageBackend.Unsupported("ck2_"),
            CloudKitDelivery.parseBackend("ck2_${uid}_future"),
        )
        assertEquals(
            CloudKitDelivery.StorageBackend.GoogleDrive("1AbCdEfGhIjKlMnOpQrStUvWxYz"),
            CloudKitDelivery.parseBackend("1AbCdEfGhIjKlMnOpQrStUvWxYz"),
        )

        val devToken = "d".repeat(64)
        val prodToken = "p".repeat(64)
        // Debug build receiving untagged cks_ uses dev primary + prod fallback.
        val debugUntagged = CloudKitDelivery.resolveEnvironment(
            backend = CloudKitDelivery.parseBackend("cks_${uid}_abc"),
            isDebugBuild = true,
            devToken = devToken,
            prodToken = prodToken,
        )
        assertTrue(debugUntagged.primaryDevelopment)
        assertEquals(prodToken, debugUntagged.fallbackProductionToken)

        // Release build receiving ckd_ throws CloudKitEnvironmentMismatchException.
        try {
            CloudKitDelivery.resolveEnvironment(
                backend = CloudKitDelivery.parseBackend("ckd_${uid}_abc"),
                isDebugBuild = false,
                devToken = "",
                prodToken = prodToken,
            )
            fail("Expected CloudKitEnvironmentMismatchException")
        } catch (expected: CloudKitEnvironmentMismatchException) {
            assertEquals("production", expected.expected)
            assertEquals("development", expected.actual)
        }
    }

    // -------------------------------------------------------------------------
    // F087, F088, F254: PersonalDrive resumable >5MB, server timestamps & Date header, tolerant JSON list
    // -------------------------------------------------------------------------
    @Test
    fun f087_f088_f254_personalDriveResumableServerClockAndNullTolerantList() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val drive = PersonalDrive(
                authorization = { "fake-access-token" },
                root = server.url("/"),
                httpClient = OkHttpClient(),
            )

            // F254 & F088: files.list tolerates omitted files, null nextPageToken, null appProperties, and parses createdTime + HTTP Date.
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Date", "Sun, 20 Dec 2026 12:00:00 GMT")
                    .setBody(
                        """
                        {
                          "nextPageToken": null,
                          "files": [
                            {"id": "fileA", "name": "n1", "createdTime": "2026-12-20T10:00:00.000Z", "appProperties": {"sender": "u1", "created": "9999999999999"}},
                            {"id": "fileB", "name": "n2", "createdTime": "2026-12-20T11:30:00.000Z", "appProperties": null}
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            val listResult = drive.deliveriesWithServerTime("u1")
            assertNotNull(listResult.serverNowEpochMs)
            assertEquals(2, listResult.entries.size)
            assertNotNull(listResult.entries[0].createdTimeEpochMs)
            assertTrue(listResult.entries[1].properties.isEmpty())

            // Verify F088: even with a future-skewed client appProperties.created, server createdTime (2h old) beats it!
            val serverNow = listResult.serverNowEpochMs!!
            val orphaned = DeliveredMediaCleanup.orphanedDeliveryIds(
                files = listResult.entries,
                senderUid = "u1",
                liveStoragePaths = emptySet(),
                nowEpochMs = serverNow,
            )
            assertEquals(listOf("fileA"), orphaned)

            // F254: omitted "files" key does not throw.
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nextPageToken": null}"""))
            assertTrue(drive.deliveries("u1").isEmpty())

            // F087: payload > 5,000,000 bytes uses uploadType=resumable + Location PUT (NOT multipart).
            val resumablePath = "/upload/drive/v3/files?uploadType=resumable&upload_id=session123"
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Location", server.url(resumablePath).toString()))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"resumableFileId1"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"perm1"}"""))

            val largePayload = ByteArray(PersonalDrive.MULTIPART_UPLOAD_LIMIT_BYTES.toInt() + 1024) { 7 }
            val fileId = drive.deliverPeer(
                uid = "u1",
                addresses = emptySet(),
                ciphertext = largePayload,
                transferId = "transfer-large",
                kind = "video",
                linkReader = true,
            )
            assertEquals("resumableFileId1", fileId)
            // Skip the 2 list requests above; inspect the resumable init & PUT requests.
            server.takeRequest()
            server.takeRequest()
            val initReq = server.takeRequest()
            assertEquals("POST", initReq.method)
            assertTrue(initReq.path!!.contains("uploadType=resumable"))
            assertEquals(largePayload.size.toString(), initReq.getHeader("X-Upload-Content-Length"))
            val putReq = server.takeRequest()
            assertEquals("PUT", putReq.method)
            assertEquals(largePayload.size.toLong(), putReq.bodySize)
        } finally {
            server.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // F045 & F162: Bidirectional mixed-group bridging + SendMediaOutcome ordering & stable transfer UUID
    // -------------------------------------------------------------------------
    @Test
    fun f045_f162_bidirectionalBridgingAndMixedSendOutcome() = runBlocking {
        val iphone = PublicKeyCryptography.generateAgreementKeyPair()
        val groupId = UUID.randomUUID().toString()
        val nowMs = 1_800_000_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ownerKeys = InMemorySecretKeyStore()
        val androidMemberKeys = InMemorySecretKeyStore()
        val ownerRoot = tempFolder.newFolder("owner-bridge")
        val memberRoot = tempFolder.newFolder("member-bridge")
        val drive = FakePeerDriveTransport()
        val peerPosts = CopyOnWriteArrayList<Map<String, String>>()
        val dispatchOrder = CopyOnWriteArrayList<String>()
        try {
            val sharedCloudBackend = InMemoryMessageStoreBackend()
            val trackingBackend = object : RemoteMessageStoreBackend by sharedCloudBackend, DeviceScopedInboxScanBackend by sharedCloudBackend {
                override suspend fun uploadEncryptedMessages(messages: List<RemoteEncryptedMessage>) {
                    dispatchOrder += "cloud"
                    sharedCloudBackend.uploadEncryptedMessages(messages)
                }
            }
            val ownerAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            ownerAuth.signInWithGoogle("tok-o", "Owner", "owner@example.com", null).getOrThrow()
            val ownerUid = ownerAuth.currentUidOrNull()!!

            val memberAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            memberAuth.signInWithGoogle("tok-m", "AndroidMember", "member@example.com", null).getOrThrow()
            val memberUid = memberAuth.currentUidOrNull()!!

            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val ownerPki = CloudPkiRepository(
                secretKeyStore = ownerKeys,
                currentUidProvider = { ownerUid },
                isDemoSessionProvider = { true },
                localFallbackBackend = sharedPkiBackend,
            ).also { it.ensureKeysBootstrapped().getOrThrow() }
            val owner = requireNotNull(ownerKeys.readAgreementKeyPair())
            ownerKeys.storeKey("pairing.$ownerUid", owner.publicKey)
            val memberPki = CloudPkiRepository(
                secretKeyStore = androidMemberKeys,
                currentUidProvider = { memberUid },
                isDemoSessionProvider = { true },
                localFallbackBackend = sharedPkiBackend,
            ).also { it.ensureKeysBootstrapped().getOrThrow() }

            val group = FlashGroup(
                id = groupId,
                name = "Mixed Crew",
                ownerUid = ownerUid,
                isOwned = true,
                hasCloudDocument = true,
                members = listOf(
                    GroupMember(ownerUid, "Owner", isOwner = true, isAccepted = true),
                    GroupMember(memberUid, "AndroidMember", isOwner = false, isAccepted = true),
                ),
            )
            var ownerMsgRepoRef: CloudMessageRepository? = null
            val peerPush = PeerPush(
                authState = ownerAuth.authState,
                context = app,
                keyStore = ownerKeys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { group },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, fields ->
                    if (fields["action"] == "notify") dispatchOrder += "phone"
                    peerPosts += fields
                    204 to ""
                },
                uid = { ownerUid },
                clockMs = { nowMs },
                bridgePeerMediaToCloud = { uid, gId, file, type, sender ->
                    ownerMsgRepoRef?.bridgePeerMediaToCloud(uid, gId, file, type, sender)
                },
            )
            pair(owner, iphone.publicKey)
            val iphoneId = iphone.publicKey.web64()
            val iphoneRow = PhoneMembership(groupId, "Mixed Crew", iphoneId, owned = true, generation = nowMs - 1_000L, state = State.MEMBER)
            app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE).edit()
                .putString("groups.${owner.publicKey.web64()}", kotlinx.serialization.json.Json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()), listOf(iphoneRow),
                ))
                .putString("profile.name.${owner.publicKey.web64()}.$iphoneId", "iPhone Pal")
                .commit()

            val ownerMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = ownerRoot,
                authRepository = ownerAuth,
                pkiRepository = ownerPki,
                groupsProvider = { listOf(group) },
                peerPush = peerPush,
                remoteBackendOverride = trackingBackend,
                clockMs = { nowMs },
                scope = scope,
            ).also { ownerMsgRepoRef = it }

            val memberMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = memberRoot,
                authRepository = memberAuth,
                pkiRepository = memberPki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                remoteBackendOverride = sharedCloudBackend,
                clockMs = { nowMs },
                scope = scope,
            )

            // F162: Owner sends to mixed group -> cloud upload runs BEFORE phone push, returns Sent, uses stable transferId!
            val photoFile = File(ownerRoot, "send.jpg").apply { writeBytes(validJpegBytes) }
            val outcome = ownerMessages.sendMediaWithOutcome(
                file = photoFile,
                mediaType = CaptureMediaType.PHOTO,
                group = group,
                metadata = PlaybackMetadata(senderName = "Owner"),
                transferId = "stable-send-42",
            )
            assertEquals(SendMediaOutcome.Sent, outcome)
            assertEquals(listOf("cloud", "phone"), dispatchOrder)
            val iphoneChannel = PeerChannel(iphone, owner.publicKey)
            val ownerToIphonePtr = PeerDriveMedia.decode(
                iphoneChannel.decrypt(peerPosts.last { it["action"] == "notify" }.getValue("box")),
                nowMs,
            )
            assertEquals(CloudMessageRepository.deterministicSendTransferId(groupId, "stable-send-42"), ownerToIphonePtr.id)
            // Clear member's inbox from owner's send.
            memberMessages.syncInbox().getOrThrow()
            peerPosts.clear()

            // F045 Direction 1 (Cloud -> Phone): AndroidMember sends photo -> Owner syncInbox bridges to iPhone with deterministic UUID!
            val memberPhoto = File(memberRoot, "from-member.jpg").apply { writeBytes(validJpegBytes) }
            assertEquals(
                SendMediaOutcome.Sent,
                memberMessages.sendMediaWithOutcome(
                    file = memberPhoto,
                    mediaType = CaptureMediaType.PHOTO,
                    group = group.copy(isOwned = false),
                    metadata = PlaybackMetadata(senderName = "AndroidMember"),
                    transferId = null,
                ),
            )
            val sentRecordId = sharedCloudBackend.allMessageIds().single()
            ownerMessages.syncInbox().getOrThrow()
            val bridgedNotify = peerPosts.single { it["action"] == "notify" }
            val bridgedPtr = PeerDriveMedia.decode(iphoneChannel.decrypt(bridgedNotify.getValue("box")), nowMs)
            assertEquals(CloudMessageRepository.deterministicBridgeTransferId(groupId, sentRecordId), bridgedPtr.id)
            assertEquals("AndroidMember", bridgedPtr.senderName)
            assertFalse(bridgedPtr.toOwner)
            peerPosts.clear()

            // F045 Direction 2 (Phone -> Cloud): iPhone sends photo -> Owner PhoneMedia bridges to AndroidMember ONLY (zero phone echo)!
            val iphoneMediaId = UUID.randomUUID()
            val (cipher, cKey) = PeerDriveMedia.seal(validJpegBytes, groupId, 1, iphoneMediaId)
            drive.blobs["iphone-blob-1"] = cipher
            val ownerFromIphone = PeerChannel(owner, iphone.publicKey)
            val iphonePtr = PeerDriveMedia(
                type = 1, group = groupId, generation = nowMs - 1_000L, toOwner = true,
                id = iphoneMediaId, sent = nowMs, size = validJpegBytes.size,
                contentKey = cKey, fileId = "iphone-blob-1", senderName = "iPhone Pal",
            )
            peerPush.media.enqueuePendingMedia(ownerUid, iphoneId, ownerFromIphone.incoming, iphonePtr)
            assertTrue(peerPush.media.syncInBackground(iphoneId, iphoneMediaId.toString(), timeoutMs = 10_000L))
            // Zero phone notify echo! Only silent FPD2 ACK back to iPhone.
            assertEquals(0, peerPosts.count { it["action"] == "notify" })
            assertEquals(1, peerPosts.count { it["action"] == "silent" })
            // AndroidMember receives the bridged photo from Firestore!
            val memberTaps = memberMessages.syncInbox().getOrThrow()
            assertTrue(memberTaps.size >= 2)
            assertTrue(memberTaps.any { it.metadata.senderName == "iPhone Pal" })
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F046 & F150: Authoritative owned-group reconciliation & forward-compatible PrivateGroupFile
    // -------------------------------------------------------------------------
    @Test
    fun f046_f150_privateGroupFileForwardCompatAndOrphanGroupReconciliation() = runBlocking {
        // F150: Unknown future GroupIconMark polymorphic subtype + legacy >120 char name + empty icon.
        val futureGroupJson = """
            {
              "group": {
                "id": "group-future-1",
                "name": "${"A".repeat(145)}",
                "ownerUid": "owner-1",
                "isOwned": true,
                "iconSpec": {
                  "mark": { "type": "com.joeblau.flashpaper.core.model.GroupIconMark.StickerPack", "packId": "v99" },
                  "tint": "NEON_ULTRA"
                },
                "members": [{"uid": "owner-1", "displayName": "Owner", "isOwner": true, "isAccepted": true}]
              },
              "icon": ""
            }
        """.trimIndent().encodeToByteArray()

        val decoded = PrivateGroupFile.decode("owner-1", futureGroupJson)
        assertEquals("group-future-1", decoded.group.id)
        assertEquals(120, decoded.group.name.length)
        assertEquals(GroupIconSpec(), decoded.group.iconSpec)
        assertNull(decoded.icon)

        // F046: reconcileOwnedGroups closes orphaned owned memberships and persists PENDING_REVOKE for orphaned links.
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val presentGroupId = UUID.randomUUID().toString()
        val deletedGroupId = UUID.randomUUID().toString()
        val nowMs = 1_800_000_000_000L
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner-1", owner.publicKey)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser("owner-1", "Owner", "o@example.com"), needsProfileSetup = false)),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { null },
                onInbox = {},
                postForResponseOverride = { _, _ -> 503 to "" },
                uid = { "owner-1" },
                clockMs = { nowMs },
            )
            pair(owner, peer.publicKey)
            val peerId = peer.publicKey.web64()
            val rows = listOf(
                PhoneMembership(presentGroupId, "Still Here", peerId, owned = true, generation = nowMs, state = State.MEMBER),
                PhoneMembership(deletedGroupId, "Deleted Elsewhere", peerId, owned = true, generation = nowMs, state = State.MEMBER),
            )
            val prefs = app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE)
            prefs.edit().putString("groups.${owner.publicKey.web64()}", kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()), rows,
            )).commit()
            val orphanLink = PhoneGroupLink(
                owner.publicKey,
                GroupSignal(GroupSignal.Action.INVITE, deletedGroupId, nowMs, "Deleted Elsewhere", nowMs / 1000),
            )
            push.saveLink(orphanLink, "cred-orphan", nowMs)

            push.reconcileOwnedGroups("owner-1", setOf(presentGroupId))

            val updated = push.memberships()
            assertEquals(State.MEMBER, updated.single { it.group == presentGroupId }.state)
            assertTrue("Orphan group must no longer be active in memberships()", updated.none { it.group == deletedGroupId })
            val storedRows = kotlinx.serialization.json.Json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()),
                prefs.getString("groups.${owner.publicKey.web64()}", "[]")!!,
            )
            assertEquals(State.CLOSED, storedRows.single { it.group == deletedGroupId }.state)
            assertTrue("Orphan link revocation must be persisted durably in PENDING_REVOKE", prefs.contains(PeerPush.PENDING_REVOKE + orphanLink.route))
            assertTrue("Orphan group removal must queue durable FPG1 REMOVE departure", push.pendingDepartures(owner).any { it.row.group == deletedGroupId })
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F057: GroupInvitationInbox defers until DriveAccess consent is ready + DriveConsentRequired retryable
    // -------------------------------------------------------------------------
    @Test
    fun f057_driveConsentGatesInviteProcessingAndErrorIsRetryable() = runBlocking {
        assertTrue(GroupInvitationInbox.shouldRetry(CloudSyncError.DriveConsentRequired()))
        assertFalse(GroupInvitationInbox.shouldRetry(CloudSyncError.PermissionDenied()))

        var driveReady = false
        val accepted = CopyOnWriteArrayList<String>()
        val inbox = GroupInvitationInbox(
            storageFile = File(tempFolder.root, "invites-f057.enc"),
            secretKeyStore = InMemorySecretKeyStore(),
            isSignedIn = { true },
            currentAccountUid = { "alice" },
            canProcess = { driveReady },
            acceptInvite = { url ->
                accepted += url
                Result.success(
                    GroupInvitationOutcome.Joined(
                        FlashGroup("g1", "Crew", "bob", isOwned = false, shareUrl = url),
                    ),
                )
            },
        )
        val url = InviteLinkParser.buildInviteUrl("ConsentGateToken123")
        assertTrue(inbox.enqueue(url))
        assertEquals(0, inbox.processPending())
        assertTrue(accepted.isEmpty())
        assertEquals(1, inbox.pendingCount())

        driveReady = true
        assertEquals(1, inbox.processPending())
        assertEquals(listOf(url), accepted)
        assertEquals(0, inbox.pendingCount())
    }

    // -------------------------------------------------------------------------
    // F061 & F064: Download limit alignment + processed skip + missing/oversized Drive cleanup
    // -------------------------------------------------------------------------
    @Test
    fun f061_f064_downloadCapsProcessedSkipAndMissingBlobCleanup() = runBlocking {
        assertEquals(
            FirestoreMessageStoreBackend.MAX_VIDEO_DOWNLOAD_BYTES,
            FirestoreMessageStoreBackend.messageDownloadLimitBytes("movie-ABC", CaptureMediaType.PHOTO),
        )
        assertEquals(
            FirestoreMessageStoreBackend.MAX_VIDEO_DOWNLOAD_BYTES,
            FirestoreMessageStoreBackend.messageDownloadLimitBytes("plain-id", CaptureMediaType.VIDEO),
        )
        assertEquals(
            FirestoreMessageStoreBackend.MAX_MEDIA_DOWNLOAD_BYTES,
            FirestoreMessageStoreBackend.messageDownloadLimitBytes("plain-id", CaptureMediaType.PHOTO),
        )

        val downloadedIds = CopyOnWriteArrayList<String>()
        val batch = FirestoreMessageStoreBackend.scanAddressedDocumentBatch(
            documents = listOf("already-done", "missing-404", "too-big", "good-1"),
            recordId = { it },
            scope = CloudDatabaseScope.SHARED,
            groupId = { "g1" },
            processedRecordIds = setOf("already-done"),
            parseAndDownload = { id, _ ->
                downloadedIds += id
                when (id) {
                    "missing-404" -> throw DriveFileNotFoundException("Missing")
                    "too-big" -> throw DriveFileTooLargeException("Too big")
                    else -> id
                }
            },
        )
        assertFalse("Already-processed ID must NEVER trigger a Drive download (F064)", "already-done" in downloadedIds)
        assertEquals(listOf("good-1"), batch.items)
        assertTrue("404 and oversized errors must NOT fail sync (F061/F064)", batch.failures.isEmpty())
        assertEquals(
            setOf("already-done", "missing-404", "too-big"),
            batch.cleanable.map { it.third }.toSet(),
        )
    }

    // -------------------------------------------------------------------------
    // F074, F075, F080, F163, F166, F167: Outbound retry, durable FPD2/FPD3 follow-ups, dup ACK, durable delete, roster fan-out
    // -------------------------------------------------------------------------
    @Test
    fun f074_f075_f080_f163_f166_f167_endToEndPhoneMediaProtocolInvariants() = runBlocking {
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val bob = PublicKeyCryptography.generateAgreementKeyPair()
        val carol = PublicKeyCryptography.generateAgreementKeyPair()
        val groupId = UUID.randomUUID().toString()
        val nowMs = 1_800_000_000_000L
        val monoMs = AtomicLong(100_000L)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.alice", owner.publicKey)
        }
        val drive = FakePeerDriveTransport()
        val posts = CopyOnWriteArrayList<Map<String, String>>()
        val failCarolNotify = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val bobId = bob.publicKey.web64()
            val carolId = carol.publicKey.web64()
            val carolDest = PeerChannel(owner, carol.publicKey).destination
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser("alice", "Alice", "a@example.com"), needsProfileSetup = false)),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { FlashGroup(groupId, "Crew", "alice", isOwned = true) },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, fields ->
                    if (failCarolNotify.get() && fields["action"] == "notify" && fields["route"] == carolDest) {
                        503 to "offline"
                    } else {
                        posts += fields
                        204 to ""
                    }
                },
                uid = { "alice" },
                clockMs = { nowMs },
                monotonicClockMs = { monoMs.get() },
            )
            pair(owner, bob.publicKey)
            pair(owner, carol.publicKey)
            val bobRow = PhoneMembership(groupId, "Crew", bobId, owned = true, generation = nowMs, state = State.MEMBER)
            val carolRow = PhoneMembership(groupId, "Crew", carolId, owned = true, generation = nowMs, state = State.MEMBER)
            app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE).edit()
                .putString("groups.${owner.publicKey.web64()}", kotlinx.serialization.json.Json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(PhoneMembership.serializer()), listOf(bobRow, carolRow),
                )).commit()

            // F074: Partial multi-recipient send (Bob succeeds, Carol fails) queues durable outbound pointer for Carol.
            val sendId = UUID.randomUUID()
            push.media.enqueue(validJpegBytes, 1, listOf(bobRow, carolRow), id = sendId, sent = nowMs, sender = "Alice")
            assertEquals(1, push.media.loadOutboundPointers("alice").size)
            assertEquals(carolId, push.media.loadOutboundPointers("alice").single().peer)

            // Retry once Carol comes online -> outbound pointer delivers & clears!
            failCarolNotify.set(false)
            push.media.refreshAfterCurrent()
            withTimeout(20_000L) {
                while (push.media.loadOutboundPointers("alice").isNotEmpty()) delay(20)
            }
            assertTrue(posts.any { it["action"] == "notify" && it["route"] == carolDest })

            // F075 & F163: Bob and Carol send FPD2 ACKs; drive.delete fails transiently on final ACK ->
            // TrackedDriveUpload stays persisted (with empty pendingPeers) and deletes on next refresh()!
            drive.failDelete = true
            val bobSender = PeerChannel(bob, owner.publicKey)
            val carolSender = PeerChannel(carol, owner.publicKey)
            val bobAck = PeerDriveAck(PeerDriveAck.Kind.MEDIA, groupId, nowMs, toOwner = true, id = sendId, sent = nowMs)
            val bobAckRes = push.receive(mapOf("route" to bobSender.destination, "box" to bobSender.sealBytes(bobAck.encode())))
            assertTrue(bobAckRes.handled)
            assertEquals("FPD2 ACK must schedule awaited follow-up (F075)", 1, bobAckRes.followUps.size)
            bobAckRes.followUps.forEach { it() }

            val carolAck = PeerDriveAck(PeerDriveAck.Kind.MEDIA, groupId, nowMs, toOwner = true, id = sendId, sent = nowMs)
            val carolAckRes = push.receive(mapOf("route" to carolSender.destination, "box" to carolSender.sealBytes(carolAck.encode())))
            assertTrue(carolAckRes.handled)
            carolAckRes.followUps.forEach { it() }
            // Drive delete failed transiently -> TrackedDriveUpload MUST STILL EXIST with empty pendingPeers (F163)!
            val canonicalSendId = canonicalTransferId(sendId)
            val retained = push.media.loadTrackedUploads("alice").single { it.transferId == canonicalSendId }
            assertTrue(retained.pendingPeers.isEmpty())

            // Drive recovers -> refresh retries pending deletion and clears TrackedDriveUpload!
            drive.failDelete = false
            push.media.refreshAfterCurrent()
            withTimeout(20_000L) {
                while (push.media.loadTrackedUploads("alice").any { it.transferId == canonicalSendId }) delay(20)
            }
            assertTrue(retained.fileId in drive.deletedIds)

            // F080: Already-received FPD1 retried with same ID still emits paced duplicate FPD2 ACK!
            val dupId = UUID.randomUUID()
            val (dupCipher, dupKey) = PeerDriveMedia.seal(validJpegBytes, groupId, 1, dupId)
            drive.blobs["dup-file"] = dupCipher
            val dupPtr = PeerDriveMedia(1, groupId, nowMs, toOwner = true, dupId, nowMs, validJpegBytes.size, dupKey, "dup-file", "Bob")
            val firstRecv = push.receive(mapOf("route" to bobSender.destination, "box" to bobSender.sealBytes(dupPtr.encode())))
            assertTrue(firstRecv.handled)
            assertTrue(push.media.syncInBackground(bobId, dupId.toString(), timeoutMs = 10_000L))
            // Now Bob retries the exact same FPD1 packet (same ID) after missing our ACK.
            val retryRecv = push.receive(mapOf("route" to bobSender.destination, "box" to bobSender.sealBytes(dupPtr.encode())))
            assertTrue(retryRecv.handled)
            assertEquals("Duplicate FPD1 after receipt must emit duplicate FPD2 ACK follow-up (F080)", 1, retryRecv.followUps.size)

            // F167 & F075: Receiving PROFILE_KIND FPD3 snapshot from Bob schedules SYNC_SNAPSHOTS follow-up
            // and fans out ROSTER_KIND snapshot to Carol!
            val profileNameBytes = "Bobby".encodeToByteArray()
            val profilePayload = byteArrayOf(profileNameBytes.size.toByte()) + profileNameBytes + validJpegBytes
            val profSnapId = UUID.randomUUID()
            val (profCipher, profKey) = PeerDriveSnapshot.seal(profilePayload, groupId, PeerDriveSnapshot.PROFILE_KIND, profSnapId)
            drive.blobs["prof-blob-1"] = profCipher
            val profPtr = PeerDriveSnapshot(
                kind = PeerDriveSnapshot.PROFILE_KIND, group = groupId, generation = nowMs, toOwner = true,
                id = profSnapId, sent = nowMs, size = profilePayload.size, contentKey = profKey, fileId = "prof-blob-1",
            )
            posts.clear()
            val snapRes = push.receive(mapOf("route" to bobSender.destination, "box" to bobSender.sealBytes(profPtr.encode())))
            assertTrue(snapRes.handled)
            assertEquals("FPD3 snapshot must schedule SYNC_SNAPSHOTS follow-up (F075)", 1, snapRes.followUps.size)
            snapRes.followUps.forEach { it() }
            // Carol must receive a ROSTER_KIND silent control push!
            val carolSilent = posts.filter { it["action"] == "silent" && it["route"] == carolDest }
            assertTrue("Owner must fan out roster snapshot to sibling member Carol (F167)", carolSilent.isNotEmpty())
            val carolChannel = PeerChannel(carol, owner.publicKey)
            val rosterPackets = carolSilent.mapNotNull { post ->
                runCatching { PeerDriveSnapshot.decode(carolChannel.decrypt(post.getValue("box")), nowMs) }.getOrNull()
            }
            assertTrue(rosterPackets.any { it.kind == PeerDriveSnapshot.ROSTER_KIND })
        } finally {
            scope.cancel()
        }
    }

    /** The owner's group picture reaches a joined phone, updates when it changes and is resent on request. */
    @Test
    fun groupPictureReachesJoinedPhoneAndUpdates() = runBlocking {
        val ownerKey = PublicKeyCryptography.generateAgreementKeyPair()
        val memberKey = PublicKeyCryptography.generateAgreementKeyPair()
        val ownerId = ownerKey.publicKey.web64()
        val memberId = memberKey.publicKey.web64()
        val groupId = UUID.randomUUID().toString()
        val nowMs = 1_800_000_000_000L
        val icon = File(tempFolder.root, "$groupId.png").apply { writeBytes(solidPng(android.graphics.Color.RED)) }
        var owned = FlashGroup(groupId, "Trip", "alice", isOwned = true, iconUrl = icon.toURI().toString())
        val drive = FakePeerDriveTransport()
        val posts = CopyOnWriteArrayList<Map<String, String>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun phone(user: String, key: AgreementKeyPair) = PeerPush(
            authState = MutableStateFlow(AuthState.SignedIn(FlashUser(user, user, "$user@example.com"), needsProfileSetup = false)),
            context = app,
            keyStore = InMemorySecretKeyStore().apply {
                storeAgreementKeyPair(key)
                storeKey("pairing.$user", key.publicKey)
            },
            notifications = NotificationHelper(app, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = { owned.takeIf { user == "alice" } },
            onInbox = {},
            driveTransport = drive,
            postForResponseOverride = { _, fields -> posts += fields; 204 to "" },
            uid = { user },
            clockMs = { nowMs },
        )
        fun store(key: AgreementKeyPair, row: PhoneMembership) = app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE)
            .edit().putString("groups.${key.publicKey.web64()}", phoneMembershipJson.encodeToString(listOf(row))).commit()
        try {
            pair(ownerKey, memberKey.publicKey)
            pair(memberKey, ownerKey.publicKey)
            val ownedRow = PhoneMembership(groupId, "Trip", memberId, owned = true, generation = nowMs, state = State.MEMBER)
            val joinedRow = PhoneMembership(groupId, "Trip", ownerId, owned = false, generation = nowMs, state = State.MEMBER)
            store(ownerKey, ownedRow)
            store(memberKey, joinedRow)
            val alice = phone("alice", ownerKey)
            val bob = phone("bob", memberKey)
            val toBob = PeerChannel(ownerKey, memberKey.publicKey).destination
            val bobChannel = PeerChannel(memberKey, ownerKey.publicKey)
            fun pictures() = posts.filter { it["route"] == toBob && it["box"] != null }.filter { post ->
                runCatching { PeerDriveSnapshot.decode(bobChannel.decrypt(post.getValue("box")), nowMs) }
                    .getOrNull()?.kind == PeerDriveSnapshot.PICTURE_KIND
            }
            suspend fun awaitPictures(count: Int) = withTimeout(10_000L) { while (pictures().size < count) delay(20) }
            suspend fun deliver(post: Map<String, String>) {
                val received = bob.receive(mapOf("route" to post.getValue("route"), "box" to post.getValue("box")))
                assertTrue(received.handled)
                received.followUps.forEach { it() }
            }

            alice.media.refresh()
            awaitPictures(1)
            deliver(pictures().last())
            val red = requireNotNull(bob.phonePicture(joinedRow))
            val redBytes = red.readBytes()
            android.graphics.BitmapFactory.decodeByteArray(redBytes, 0, redBytes.size).let {
                assertEquals(512, it.width)
                assertEquals(512, it.height)
                assertTrue(android.graphics.Color.red(it.getPixel(256, 256)) > 240)
            }

            // Nothing changed, so nothing is sent again.
            alice.media.refreshAfterCurrent()
            delay(500)
            assertEquals(1, pictures().size)

            icon.writeBytes(solidPng(android.graphics.Color.BLUE))
            alice.ownedGroupsChanged()
            awaitPictures(2)
            deliver(pictures().last())
            assertFalse(redBytes.contentEquals(requireNotNull(bob.phonePicture(joinedRow)).readBytes()))

            alice.media.handleAck(
                "alice",
                memberId,
                PeerDriveAck(PeerDriveAck.Kind.ROSTER_REQUEST, groupId, nowMs, toOwner = true, id = UUID.randomUUID(), sent = nowMs),
            )
            assertEquals(3, pictures().size)

            // A member grid is drawn from the roster, and only the owner may describe the group.
            owned = owned.copy(iconSpec = owned.iconSpec.copy(mark = GroupIconMark.Members))
            assertNull(alice.pictureSnapshot("alice", ownedRow))
            assertNull(alice.pictureSnapshot("alice", joinedRow))
            assertFalse(bob.storePicture("bob", joinedRow, "not a picture".encodeToByteArray()))
            assertTrue(
                runCatching {
                    PeerDriveSnapshot(
                        kind = PeerDriveSnapshot.PICTURE_KIND, group = groupId, generation = nowMs, toOwner = true,
                        id = UUID.randomUUID(), sent = nowMs, size = 10, contentKey = ByteArray(32), fileId = "file-id-123",
                    ).encode()
                }.isFailure,
            )
        } finally {
            scope.cancel()
        }
    }

    private fun solidPng(color: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(800, 600, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return java.io.ByteArrayOutputStream().also {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
    }

    // -------------------------------------------------------------------------
    // F076 & F168: Photo-only profile decode + exact serialized count in encodePhoneRoster
    // -------------------------------------------------------------------------
    @Test
    fun f076_f168_profileDecodeAndRosterCountHeaderInvariants() {
        // Photo-only profile (length == 0 + valid JPEG) must succeed (F076).
        val photoOnly = decodePeerProfile(byteArrayOf(0) + validJpegBytes, sent = 123L)
        assertNotNull(photoOnly)
        assertNull(photoOnly!!.name)
        assertArrayEquals(validJpegBytes, photoOnly.jpeg)

        // Trailing non-JPEG garbage must be rejected (F076).
        assertNull(decodePeerProfile(byteArrayOf(0, 1, 2, 3, 4), sent = 123L))

        // Roster with >1024 people caps at 1024 and writes exact serialized count header (F168).
        val hugePeople = (1..1050).map { i -> GroupMember("u-$i", "Member $i", isOwner = i == 1) }
        val encoded = encodePhoneRoster(PhoneRoster(showMembers = true, people = hugePeople))
        assertNotNull(encoded)
        val decoded = decodePhoneRoster(encoded!!)
        assertEquals(1024, decoded.people.size)

        // Roster with large avatars exceeding total budget degrades trailing avatars cleanly while keeping exact header count (F168).
        val avatarDataUri = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(validJpegBytes)
        val manyWithPhotos = (1..40).map { i -> GroupMember("u-$i", "User $i", avatarUrl = avatarDataUri, isOwner = i == 1) }
        val budgeted = encodePhoneRoster(PhoneRoster(showMembers = true, people = manyWithPhotos))
        assertNotNull(budgeted)
        val headerCount = ((budgeted!![1].toInt() and 0xFF) shl 8) or (budgeted[2].toInt() and 0xFF)
        val decodedBudgeted = decodePhoneRoster(budgeted)
        assertEquals(headerCount, decodedBudgeted.people.size)
        assertEquals(40, decodedBudgeted.people.size)
    }

    // -------------------------------------------------------------------------
    // F112: Streaming ChaCha20-Poly1305 file-to-file + piecewise Ed25519 sign/verify parity
    // -------------------------------------------------------------------------
    @Test
    fun f112_streamingFileEncryptionAndPiecewiseEd25519Parity() {
        val dir = tempFolder.newFolder("crypto-f112")
        val plainFile = File(dir, "plain.bin")
        val cipherFile = File(dir, "cipher.bin")
        val outFile = File(dir, "out.bin")
        val sample = ByteArray(256 * 1024 + 37) { (it * 31).toByte() }
        plainFile.writeBytes(sample)

        val symKey = PublicKeyCryptography.generateSymmetricKey()
        val aad = "Flashpaper/test/v1".encodeToByteArray()
        PublicKeyCryptography.sealSymmetricFileToFile(plainFile, cipherFile, symKey, additionalData = aad)
        // Must be byte-for-byte compatible with openSymmetric in-memory!
        assertArrayEquals(sample, PublicKeyCryptography.openSymmetric(cipherFile.readBytes(), symKey, aad))
        // And openSymmetricFileToFile must round-trip cleanly!
        val plainLen = PublicKeyCryptography.openSymmetricFileToFile(cipherFile, outFile, symKey, additionalData = aad)
        assertEquals(sample.size.toLong(), plainLen)
        assertArrayEquals(sample, outFile.readBytes())

        // Piecewise Ed25519 signing/verifying inside PublicKeyCryptography.encrypt/decrypt.
        val crypto = PublicKeyCryptography()
        val senderSign = PublicKeyCryptography.generateSigningKeyPair()
        val recipientAgree = PublicKeyCryptography.generateAgreementKeyPair()
        val sealed = crypto.encrypt(sample, recipientAgree.publicKey, senderSign.privateKey, additionalData = aad)
        val opened = crypto.decrypt(sealed, recipientAgree.privateKey, senderSign.publicKey, additionalData = aad)
        assertArrayEquals(sample, opened)
    }

    // -------------------------------------------------------------------------
    // F113, F161, F173, F174, F193: Worker limits, composite keying, replay clamping, +-24h clock, monotonic throttle
    // -------------------------------------------------------------------------
    @Test
    fun f113_f161_f173_f174_f193_clockThrottleReplayAndKeyingInvariants() = runBlocking {
        // F113: Worker timeout and retry limits raised for large 64 MiB video downloads.
        assertEquals(120_000L, InboxSyncWorker.PEER_MEDIA_WORKER_TIMEOUT_MS)
        assertEquals(6, InboxSyncWorker.MAX_PEER_MEDIA_RETRIES)

        // F174: Symmetric +-24h clock window & overflow safety across all packets.
        val nowSec = 1_800_000_000L
        assertTrue(PeerPacketClock.isValidSeconds(nowSec + 86_400L, nowSec))
        assertFalse(PeerPacketClock.isValidSeconds(nowSec + 86_401L, nowSec))
        assertTrue(PeerPacketClock.isValidSeconds(nowSec - 86_400L, nowSec))
        assertFalse(PeerPacketClock.isValidSeconds(nowSec - 86_401L, nowSec))
        assertFalse(PeerPacketClock.isValidSeconds(Long.MIN_VALUE, nowSec))
        assertFalse(PeerPacketClock.isValidSeconds(Long.MAX_VALUE, nowSec))

        // F173: Future-dated replay timestamps are clamped to `now` on both recordReplayId and pruneRouteMetadata.
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val groupId = UUID.randomUUID().toString()
        var wallMs = 1_800_000_000_000L
        val monoMs = AtomicLong(10_000L)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.alice", local.publicKey)
        }
        val drive = FakePeerDriveTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser("alice", "Alice", "a@example.com"), needsProfileSetup = false)),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { FlashGroup(groupId, "Crew", "alice", isOwned = true) },
                onInbox = {},
                driveTransport = drive,
                postForResponseOverride = { _, _ -> 204 to "" },
                uid = { "alice" },
                clockMs = { wallMs },
                monotonicClockMs = { monoMs.get() },
            )
            // Seed a replay entry stamped 10 days in the future (clock jumped ahead then fell back).
            val futureTs = wallMs + 10L * 86_400_000L
            val prefs = app.getSharedPreferences("peer_push_v1", Context.MODE_PRIVATE)
            prefs.edit().putString("received.routeA", "pkt-future:$futureTs").commit()
            push.pruneRouteMetadata(wallMs)
            assertEquals("Future seenAt must be clamped to now (F173)", "pkt-future:$wallMs", prefs.getString("received.routeA", null))
            // After REPLAY_WINDOW_MS + 1, it expires cleanly instead of staying pinned for 10 days!
            push.pruneRouteMetadata(wallMs + 2L * 86_400_000L + 1L)
            assertNull(prefs.getString("received.routeA", null))

            // F161: Distinct routes with identical UUID do NOT overwrite each other in pending media queue.
            val sharedUuid = UUID.randomUUID()
            val ptr = PeerDriveMedia(1, groupId, wallMs, true, sharedUuid, wallMs, 10, PublicKeyCryptography.generateSymmetricKey(), "f1")
            push.media.enqueuePendingMedia("alice", "peer1", "route-1", ptr)
            push.media.enqueuePendingMedia("alice", "peer2", "route-2", ptr)
            assertEquals(2, push.media.loadPendingMedia("alice").size)

            // F193: Backward wall-clock jump does NOT wedge the 6-hour Drive prune gate (monotonic clock controls it!).
            push.media.refresh()
            withTimeout(20_000L) {
                while (drive.pruneCount.get() < 1) delay(20)
            }
            // Jump wall clock BACKWARD by 2 days, advance monotonic clock by 6h+1ms -> prune MUST run again!
            wallMs -= 2L * 86_400_000L
            monoMs.addAndGet(6L * 3_600_000L + 1L)
            push.media.refresh()
            withTimeout(20_000L) {
                while (drive.pruneCount.get() < 2) delay(20)
            }
            assertEquals(2, drive.pruneCount.get())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F202: CloudUserRepository.updateProfile runs Firestore/Drive/local rollback inside NonCancellable on cancellation
    // -------------------------------------------------------------------------
    @Test
    fun f202_updateProfileCancellationStillExecutesNonCancellableRollback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = tempFolder.newFolder("profile-f202")
        val writerEntered = CompletableDeferred<Unit>()
        val writerGate = CompletableDeferred<Unit>()
        val firestorePayloads = CopyOnWriteArrayList<Map<String, Any?>>()
        val driveOps = CopyOnWriteArrayList<String>()
        try {
            val fakeDrive = object : PersonalDrive(authorization = { "t" }) {
                private val store = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
                override suspend fun read(uid: String, name: String): ByteArray? = store["$uid:$name"]?.copyOf()
                override suspend fun put(uid: String, name: String, bytes: ByteArray) {
                    driveOps += "put:$name"
                    store["$uid:$name"] = bytes.copyOf()
                }
                override suspend fun remove(uid: String, name: String) {
                    driveOps += "remove:$name"
                    store.remove("$uid:$name")
                }
            }
            val fakeFirebase = object : FirebaseIdentityBackend {
                override fun currentIdentity() = FirebaseIdentity("alice-uid", "alice@example.com")
                override suspend fun signInWithGoogleIdToken(idToken: String) = currentIdentity()
                override suspend fun reauthenticateWithGoogleIdToken(idToken: String) = Unit
                override suspend fun fetchUserProfile(uid: String): Map<String, Any?> = mapOf(
                    CloudSchema.UserAliasKey.NAME.rawValue to "Alice Old",
                    "updatedAtEpochMs" to 100L,
                )
                override suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) {
                    firestorePayloads += fields.toMap()
                }
                override suspend fun deleteCurrentUser() = Unit
                override fun signOut() = Unit
                override fun addIdentityListener(onChange: () -> Unit): () -> Unit = {}
            }
            val auth = GoogleAuthRepository(
                dataStore = createDataStore(scope),
                scope = scope,
                firebaseIdentityBackend = fakeFirebase,
            ).apply {
                driveOverride = fakeDrive
            }
            auth.signInWithGoogle("tok-alice", "Alice Old", "alice@example.com", null).getOrThrow()

            val users = CloudUserRepository(
                authRepository = auth,
                rootDir = root,
                scope = scope,
            ).apply {
                avatarFileWriter = { file, bytes ->
                    MediaStoragePaths.writeAtomically(file, bytes)
                    writerEntered.complete(Unit)
                    writerGate.await()
                }
            }

            val saveJob = async(Dispatchers.IO) {
                users.updateProfile("Alice New", validJpegBytes)
            }
            writerEntered.await()
            // Cancel the save coroutine mid-flight (e.g., Activity config change) after Drive & Firestore writes succeeded!
            saveJob.cancel(CancellationException("Configuration change cancelled composition"))
            try {
                saveJob.await()
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
                // Expected!
            }

            // Compensating rollbacks MUST have completed under NonCancellable!
            assertTrue("Drive rollback must remove uncommitted avatar", "remove:avatar" in driveOps)
            assertEquals("Firestore rollback must restore original displayName", 2, firestorePayloads.size)
            assertEquals("Alice Old", firestorePayloads.last()[CloudSchema.UserAliasKey.NAME.rawValue])
            val avatarDir = MediaStoragePaths.avatarDirectoryForAccount(root, "alice-uid")
            assertTrue("Local uncommitted avatar file must be deleted on rollback", avatarDir.listFiles().orEmpty().isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
