package com.joeblau.flashpaper.feature.playback

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTapRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pack 2 Playback invariants covering:
 * - F030 & F126: Heart/Export retain the inbox file across immediate swipe/Back dismissal and
 *   ViewModel teardown, completing save/export before unlink AND still unlinking the inbox file.
 * - F108: MediaStoreExporter.buildExportSpec sniffs ISO BMFF `ftyp` container brand (`qt  ` vs
 *   ISO MP4) so misnamed files get the accurate extension and MIME type.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack2PlaybackRetentionTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun heartThenImmediateSwipe_completesSaveBeforeUnlinkingInboxFile() = runBlocking {
        val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val inboxFile = File(tempFolder.newFolder("inbox"), "tap1.jpg").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val saveStarted = CompletableDeferred<Unit>()
            val allowSaveToFinish = CompletableDeferred<Unit>()
            val saveFinished = CompletableDeferred<Boolean>()
            val consumedDone = CompletableDeferred<Boolean>()
            var fileExistedDuringSave = false
            val events = mutableListOf<String>()

            val tap = InboxTap(
                id = "tap-1",
                filePath = inboxFile.absolutePath,
                mediaType = CaptureMediaType.PHOTO,
                receivedAtEpochMs = 1_000L,
                metadata = PlaybackMetadata(senderName = "Alice"),
            )
            val messages = object : MessageRepository {
                override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(listOf(tap))
                override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
                override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
                override suspend fun syncInbox() = Result.success(emptyList<InboxTap>())
                override suspend fun sendMedia(
                    file: File,
                    mediaType: CaptureMediaType,
                    group: com.joeblau.flashpaper.core.model.FlashGroup,
                    metadata: PlaybackMetadata,
                ) = Result.success(Unit)
                override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
                    events.add("consume:$tapId")
                    val existedBeforeDelete = inboxFile.exists()
                    inboxFile.delete()
                    consumedDone.complete(existedBeforeDelete)
                    return Result.success(Unit)
                }
                override suspend fun flushUndownloadedMessages(manual: Boolean) = Result.success(0)
            }
            val savedRepo = object : SavedTapRepository {
                override suspend fun save(source: File): Result<File> {
                    events.add("save-start")
                    saveStarted.complete(Unit)
                    allowSaveToFinish.await()
                    fileExistedDuringSave = source.exists()
                    events.add("save-end")
                    saveFinished.complete(fileExistedDuringSave)
                    return Result.success(source)
                }
                override suspend fun remove(source: File) = Result.success(Unit)
                override suspend fun removeAll(sources: List<File>) = Result.success(Unit)
                override suspend fun contains(source: File) = false
                override suspend fun listItems() = Result.success(emptyList<File>())
            }

            val vm = PlaybackViewModel(
                source = PlaybackSource.INBOX,
                messageRepository = messages,
                savedTapRepository = savedRepo,
                ioDispatcher = Dispatchers.IO,
                persistenceScope = persistenceScope,
                metadataReader = { _, _ -> null },
            )
            withTimeout(5_000L) {
                while (vm.uiState.value.activeCard?.id != "tap-1") {
                    kotlinx.coroutines.delay(10)
                }
            }

            // Tap Heart, wait until save begins, then immediately swipe away!
            vm.onToggleHeart()
            withTimeout(5_000L) { saveStarted.await() }
            vm.onCardSwipedAway()

            // Allow save to finish — consume must NOT have unlinked the file yet!
            kotlinx.coroutines.delay(50)
            assertTrue("Inbox file must remain intact while Heart save is in flight", inboxFile.exists())
            allowSaveToFinish.complete(Unit)

            assertTrue(withTimeout(5_000L) { saveFinished.await() })
            assertTrue(withTimeout(5_000L) { consumedDone.await() })
            assertTrue(fileExistedDuringSave)
            assertFalse("Inbox file must be unlinked once save completes", inboxFile.exists())
            assertEquals(listOf("save-start", "save-end", "consume:tap-1"), events)
        } finally {
            persistenceScope.cancel()
        }
    }

    @Test
    fun exportThenImmediateBack_completesExportBeforeUnlinkingInboxFile() = runBlocking {
        val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val inboxFile = File(tempFolder.newFolder("inbox-export"), "tap2.mp4").apply {
                writeBytes(byteArrayOf(9, 8, 7, 6))
            }
            val exportStarted = CompletableDeferred<Unit>()
            val allowExportToFinish = CompletableDeferred<Unit>()
            val exportFinished = CompletableDeferred<Boolean>()
            val consumedDone = CompletableDeferred<Boolean>()
            val events = mutableListOf<String>()

            val tap = InboxTap(
                id = "tap-2",
                filePath = inboxFile.absolutePath,
                mediaType = CaptureMediaType.VIDEO,
                receivedAtEpochMs = 2_000L,
                metadata = PlaybackMetadata(senderName = "Bob"),
            )
            val messages = object : MessageRepository {
                override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(listOf(tap))
                override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
                override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
                override suspend fun syncInbox() = Result.success(emptyList<InboxTap>())
                override suspend fun sendMedia(
                    file: File,
                    mediaType: CaptureMediaType,
                    group: com.joeblau.flashpaper.core.model.FlashGroup,
                    metadata: PlaybackMetadata,
                ) = Result.success(Unit)
                override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
                    events.add("consume:$tapId")
                    val existed = inboxFile.exists()
                    inboxFile.delete()
                    consumedDone.complete(existed)
                    return Result.success(Unit)
                }
                override suspend fun flushUndownloadedMessages(manual: Boolean) = Result.success(0)
            }
            val exporter = object : PlaybackMediaExporter {
                override suspend fun export(file: File, mediaType: CaptureMediaType): ExportResult {
                    events.add("export-start")
                    exportStarted.complete(Unit)
                    allowExportToFinish.await()
                    val intact = file.exists() && file.length() == 4L
                    events.add("export-end")
                    exportFinished.complete(intact)
                    return if (intact) ExportResult.Success("content://media/external/video/1") else ExportResult.Failure("missing")
                }
            }

            val vm = PlaybackViewModel(
                source = PlaybackSource.INBOX,
                messageRepository = messages,
                mediaExporter = exporter,
                ioDispatcher = Dispatchers.IO,
                persistenceScope = persistenceScope,
                metadataReader = { _, _ -> null },
            )
            withTimeout(5_000L) {
                while (vm.uiState.value.activeCard?.id != "tap-2") {
                    kotlinx.coroutines.delay(10)
                }
            }

            vm.onExportTap()
            withTimeout(5_000L) { exportStarted.await() }
            vm.onBackPressed()

            kotlinx.coroutines.delay(50)
            assertTrue("Inbox file must remain intact while MediaStore export is in flight", inboxFile.exists())
            allowExportToFinish.complete(Unit)

            assertTrue(withTimeout(5_000L) { exportFinished.await() })
            assertTrue(withTimeout(5_000L) { consumedDone.await() })
            assertFalse("Inbox file must be unlinked once export completes", inboxFile.exists())
            assertEquals(listOf("export-start", "export-end", "consume:tap-2"), events)
        } finally {
            persistenceScope.cancel()
        }
    }

    @Test
    fun mediaStoreExporter_sniffsIsoBmffFtypBrandOverMisleadingExtension() {
        val dir = tempFolder.newFolder("containers")
        // MP4 payload misnamed with .mov extension -> must export as mp4 / video/mp4
        val misnamedMp4 = File(dir, "wrong_ext.mov").apply {
            writeBytes(ftypHeader("mp42"))
        }
        val mp4Spec = MediaStoreExporter.buildExportSpec(misnamedMp4, CaptureMediaType.VIDEO, nowEpochMs = 1_700_000_000_000L)
        assertEquals("mp4", mp4Spec.extension)
        assertEquals("video/mp4", mp4Spec.mimeType)
        assertTrue(mp4Spec.displayName.endsWith(".mp4"))

        // QuickTime MOV payload misnamed with .mp4 extension -> must export as mov / video/quicktime
        val misnamedMov = File(dir, "wrong_ext.mp4").apply {
            writeBytes(ftypHeader("qt  "))
        }
        val movSpec = MediaStoreExporter.buildExportSpec(misnamedMov, CaptureMediaType.VIDEO, nowEpochMs = 1_700_000_000_000L)
        assertEquals("mov", movSpec.extension)
        assertEquals("video/quicktime", movSpec.mimeType)
        assertTrue(movSpec.displayName.endsWith(".mov"))

        // Non-existent path still falls back cleanly to file extension.
        val missingMov = File(dir, "nonexistent.mov")
        val fallbackSpec = MediaStoreExporter.buildExportSpec(missingMov, CaptureMediaType.VIDEO, nowEpochMs = 1_700_000_000_000L)
        assertEquals("mov", fallbackSpec.extension)
        assertEquals("video/quicktime", fallbackSpec.mimeType)
    }

    private fun ftypHeader(majorBrand: String): ByteArray {
        val buf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(20)
        buf.put("ftyp".toByteArray(Charsets.US_ASCII))
        buf.put(majorBrand.toByteArray(Charsets.US_ASCII))
        buf.putInt(0)
        buf.put("isom".toByteArray(Charsets.US_ASCII))
        return buf.array()
    }
}
