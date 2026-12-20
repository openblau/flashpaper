package com.joeblau.flashpaper

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.cloud.CloudDatabaseScope
import com.joeblau.flashpaper.core.cloud.CloudMessageRepository
import com.joeblau.flashpaper.core.cloud.CloudPkiRepository
import com.joeblau.flashpaper.core.cloud.CloudSyncError
import com.joeblau.flashpaper.core.cloud.GoogleAuthRepository
import com.joeblau.flashpaper.core.cloud.InMemoryMessageStoreBackend
import com.joeblau.flashpaper.core.cloud.RemoteEncryptedMessage
import com.joeblau.flashpaper.core.cloud.RemoteMessageStoreBackend
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.feature.menu.MessageFlushWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManualFlushReportingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun menuFlushReportsFailedDeletionsInsteadOfSuccess() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tempFolder.root, "manual-flush.preferences_pb") },
            )
            val auth = GoogleAuthRepository(dataStore, scope = scope)
            auth.signInWithGoogle("manual-flush", "Alice", "alice@example.com", null).getOrThrow()
            val uid = requireNotNull(auth.currentUidOrNull())
            val group = FlashGroup("manual-flush-group", "Cleanup", uid, isOwned = true)
            val store = InMemoryMessageStoreBackend()
            store.uploadEncryptedMessages(
                listOf("old-a", "old-b").map { id ->
                    RemoteEncryptedMessage(
                        recordId = id,
                        groupId = group.id,
                        scope = CloudDatabaseScope.PRIVATE,
                        senderUid = uid,
                        recipientUid = "recipient",
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "",
                        senderSigningPublicKey = byteArrayOf(1),
                        ephemeralPublicKey = byteArrayOf(2),
                        ciphertext = byteArrayOf(3),
                        signature = byteArrayOf(4),
                        createdAtEpochMs = 1L,
                    )
                },
            )
            // Only one of the two matched records can be deleted.
            val partiallyFailing = object : RemoteMessageStoreBackend by store {
                override suspend fun deleteMessages(
                    scope: CloudDatabaseScope,
                    groupId: String?,
                    recordIds: List<String>,
                ): Int = store.deleteMessages(scope, groupId, recordIds.take(1))
            }
            val messages = CloudMessageRepository(
                dataStore = dataStore,
                rootDir = tempFolder.newFolder("manual-flush"),
                authRepository = auth,
                pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { uid }),
                groupsProvider = { listOf(group) },
                remoteBackendOverride = partiallyFailing,
                scope = scope,
            )

            val failure = messages.flushForMenu(MessageFlushWindow.ALL).exceptionOrNull()
            assertTrue("Expected PartialCleanup, got $failure", failure is CloudSyncError.PartialCleanup)
            assertEquals(1, (failure as CloudSyncError.PartialCleanup).deletedCount)
            assertEquals(1, failure.failedCount)

            // Once the rest is deleted, the menu reports the plain deleted count.
            val retry = CloudMessageRepository(
                dataStore = dataStore,
                rootDir = tempFolder.newFolder("manual-flush-retry"),
                authRepository = auth,
                pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { uid }),
                groupsProvider = { listOf(group) },
                remoteBackendOverride = store,
                scope = scope,
            )
            assertEquals(1, retry.flushForMenu(MessageFlushWindow.ALL).getOrThrow())
        } finally {
            scope.cancel()
        }
    }
}
