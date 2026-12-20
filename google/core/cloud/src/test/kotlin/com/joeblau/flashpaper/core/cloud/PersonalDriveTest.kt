package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.model.FlashGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PersonalDriveTest {
    private fun withDrive(test: suspend CoroutineScope.(PersonalDrive, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            val drive = PersonalDrive(authorization = { uid ->
                assertEquals("owner", uid)
                "test-token"
            }, root = server.url("/"))
            test(drive, server)
        }
    }

    @Test fun createPersonalGroupDoesNotGrantPermissionsOrPersistLocalUrls() = withDrive { drive, server ->
        val group = FlashGroup("id", "Test", "owner", true, iconUrl = "file:///private/path")
        val icon = byteArrayOf(1, 3, 7)
        val data = PrivateGroupFile.encode(group, icon)
        val result = PrivateGroupFile.decode("owner", data)
        assertNull(result.group.shareUrl)
        assertNull(result.group.iconUrl)
        assertEquals("Test", result.group.name)
        assertTrue(runCatching { PrivateGroupFile.decode("other", data) }.isFailure)
        server.enqueue(MockResponse().setBody("""{"files":[]}"""))
        server.enqueue(MockResponse().setBody("""{"id":"abc"}"""))
        drive.put("owner", "group-id", data)
        val list = server.takeRequest()
        assertEquals("appDataFolder", list.requestUrl!!.queryParameter("spaces"))
        assertEquals("Bearer test-token", list.getHeader("Authorization"))
        val write = server.takeRequest()
        assertEquals("POST", write.method)
        assertEquals("multipart", write.requestUrl!!.queryParameter("uploadType"))
        val body = write.body.readUtf8()
        assertTrue(body.contains(""""parents":["appDataFolder"]"""))
        assertFalse(body.contains("file:///"))
        assertFalse(body.contains("permissions"))
        assertEquals(2, server.requestCount)
    }

    @Test fun replacePrivateFileAndRefuseInvalidIds() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"files":[{"id":"old","name":"owner-avatar"}]}"""))
        server.enqueue(MockResponse().setBody("{}"))
        drive.put("owner", "avatar", byteArrayOf(7))
        server.takeRequest()
        val patch = server.takeRequest()
        assertEquals("PATCH", patch.method)
        assertEquals("/upload/drive/v3/files/old", patch.requestUrl!!.encodedPath)
        assertTrue(runCatching { drive.download("owner", "../bad", 20) }.isFailure)
        assertEquals(2, server.requestCount)
    }

    @Test fun explicitReadersOnlyBeforePublishingCiphertext() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"abc"}"""))
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        val readers = setOf("one@example.com", "two@example.com")
        drive.deliver("owner", readers, byteArrayOf(23), "groups/a/messages/b") {
            assertEquals(3, server.requestCount)
            assertEquals("drive:abc", it)
        }
        assertFalse(server.takeRequest().body.readUtf8().contains("appDataFolder"))
        readers.forEach { reader ->
            val request = server.takeRequest()
            assertEquals("/drive/v3/files/abc/permissions", request.requestUrl!!.encodedPath)
            assertEquals("false", request.requestUrl!!.queryParameter("sendNotificationEmail"))
            assertEquals("""{"type":"user","role":"reader","emailAddress":"$reader"}""", request.body.readUtf8())
        }
    }

    @Test fun rejectedShareRollsBackFileAndNeverPublishes() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"abc"}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(204))
        var published = false
        val attempt = runCatching {
            drive.deliver("owner", setOf("one@example.com"), byteArrayOf(5), "publicMessages/a") { published = true }
        }
        assertTrue(attempt.isFailure)
        assertFalse(published)
        repeat(2) { server.takeRequest() }
        assertEquals("DELETE", server.takeRequest().method)
    }

    @Test fun duplicatePrivateFilesKeepNewestAndRemoveOlderCopies() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody(
            """{"files":[{"id":"newest","name":"owner-group-id"},{"id":"older","name":"owner-group-id"}]}""",
        ))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(204))
        drive.put("owner", "group-id", byteArrayOf(9))
        server.takeRequest()
        val cleanup = server.takeRequest()
        assertEquals("DELETE", cleanup.method)
        assertEquals("/drive/v3/files/older", cleanup.requestUrl!!.encodedPath)
        assertEquals("/upload/drive/v3/files/newest", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(3, server.requestCount)
    }

    @Test fun deliveryRejectsUnsupportedGroupIdBeforeUpload() = withDrive { drive, server ->
        val groupId = "g".repeat(129)
        val result = runCatching {
            drive.deliver("owner", setOf("one@example.com"), byteArrayOf(5), "groups/$groupId/messages/a") {}
        }
        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun ambiguousPublishResultIsReconciledWithoutRollingBackLiveMedia() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"abc"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val attempt = runCatching {
            drive.deliver(
                uid = "owner",
                addresses = setOf("one@example.com"),
                ciphertext = byteArrayOf(5),
                documentPath = "publicMessages/a",
                reconcilePublication = { path ->
                    assertEquals("drive:abc", path)
                    true
                },
                publish = { throw IOException("Publish outcome is unknown") },
            )
        }
        assertTrue(attempt.isFailure)
        assertEquals(2, server.requestCount)
        assertEquals("POST", server.takeRequest().method)
        assertEquals("POST", server.takeRequest().method)
    }

    @Test fun collectionLockWaitsForPublicationToFinish() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"abc"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val publishing = CompletableDeferred<Unit>()
        val finishPublishing = CompletableDeferred<Unit>()
        val delivery = async {
            drive.deliver("owner", setOf("one@example.com"), byteArrayOf(5), "publicMessages/a") {
                publishing.complete(Unit)
                finishPublishing.await()
            }
        }
        publishing.await()
        val collection = async {
            drive.withDeliveryLock { "collected" }
        }
        delay(100)
        assertFalse(collection.isCompleted)
        finishPublishing.complete(Unit)
        delivery.await()
        assertEquals("collected", collection.await())
    }

    @Test fun privateKeysRoundTripAndTruncationFailsClosed() {
        val keys = RemotePrivateKeyRecord("owner", ByteArray(32) { 42 }, ByteArray(32) { 10 }, 1234L)
        val backup = PrivateKeyBackup.encode(keys)
        val restored = PrivateKeyBackup.decode("owner", backup)
        assertArrayEquals(keys.agreementPrivateKey, restored.agreementPrivateKey)
        assertArrayEquals(keys.signingPrivateKey, restored.signingPrivateKey)
        assertEquals(keys.updatedAtEpochMs, restored.updatedAtEpochMs)
        assertTrue(runCatching { PrivateKeyBackup.decode("owner", backup.copyOf(71)) }.isFailure)
    }

    @Test fun peerLinkGrantsOnlyUnlistedReadAccess() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"delivery"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        drive.deliverPeer("owner", emptySet(), ByteArray(32), "transfer", "photo", linkReader = true)
        server.takeRequest()
        val grant = server.takeRequest()
        assertEquals("/drive/v3/files/delivery/permissions", grant.path)
        assertEquals("""{"type":"anyone","role":"reader","allowFileDiscovery":false}""", grant.body.readUtf8())
    }

    @Test fun deliverPeerSkipsSelfReaderGrantWhenOwnerMatchesRecipient() = withDrive { drive, server ->
        server.enqueue(MockResponse().setBody("""{"id":"self-only"}"""))
        val selfId = drive.deliverPeer(
            uid = "owner",
            addresses = setOf("same@example.com"),
            ciphertext = byteArrayOf(1, 2, 3),
            transferId = "t-self",
            kind = "photo",
            ownerEmail = "SAME@example.com",
        )
        assertEquals("self-only", selfId)
        assertEquals(1, server.requestCount)
        assertEquals("/upload/drive/v3/files", server.takeRequest().requestUrl!!.encodedPath)

        server.enqueue(MockResponse().setBody("""{"id":"mixed-id"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val mixedId = drive.deliverPeer(
            uid = "owner",
            addresses = setOf("same@example.com", "friend@example.com"),
            ciphertext = byteArrayOf(4, 5, 6),
            transferId = "t-mixed",
            kind = "photo",
            ownerEmail = "same@example.com",
        )
        assertEquals("mixed-id", mixedId)
        assertEquals(3, server.requestCount)
        assertEquals("/upload/drive/v3/files", server.takeRequest().requestUrl!!.encodedPath)
        val grant = server.takeRequest()
        assertEquals("/drive/v3/files/mixed-id/permissions", grant.requestUrl!!.encodedPath)
        assertEquals("""{"type":"user","role":"reader","emailAddress":"friend@example.com"}""", grant.body.readUtf8())
    }
}
