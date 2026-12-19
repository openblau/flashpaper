package com.joeblau.flashpaper.feature.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.joeblau.flashpaper.core.model.CaptureMediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackLifecycleRobolectricTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val players = mutableListOf<ExoPlayer>()

    @After
    fun releasePlayers() {
        players.filterNot { it.isReleased }.forEach { it.release() }
    }

    private class TestLifecycleOwner(initial: Lifecycle.State) : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = initial }
        override val lifecycle: Lifecycle
            get() = registry
    }

    private fun videoFile(name: String): File =
        tempFolder.newFile(name).apply { writeBytes(ByteArray(64) { it.toByte() }) }

    /**
     * Pumps composition until [condition] holds. Media plans load on Dispatchers.IO, and
     * `waitUntil` alone does not drive recomposition after a state write under Robolectric.
     */
    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (true) {
            compose.waitForIdle()
            if (compose.runOnIdle(condition)) return
            check(System.currentTimeMillis() < deadline) { "Condition still not satisfied after 5000 ms" }
            Thread.sleep(10L)
        }
    }

    private fun newPlayer(context: Context = this.context): ExoPlayer =
        createFlashpaperExoPlayer(context).also { players += it }

    // -------------------------------------------------------------------------
    // C0553: looping playback stays paused while the host is not resumed
    // -------------------------------------------------------------------------

    @Test
    fun loopStaysPausedWhileHostIsStartedButNotResumed() {
        val owner = TestLifecycleOwner(Lifecycle.State.STARTED)
        val player = newPlayer()
        val first = videoFile("first.mp4")
        val second = videoFile("second.mp4")
        var filePath by mutableStateOf(first.absolutePath)
        var isPaused by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                PlayerLooperView(
                    filePath = filePath,
                    isActive = true,
                    isPaused = isPaused,
                    sharedExoPlayer = player,
                )
            }
        }

        // The loop plan loads while the host is only STARTED: media is prepared but not played.
        awaitCondition { player.mediaItemCount > 0 }
        compose.waitForIdle()
        assertFalse(player.playWhenReady)

        // Toggling pause while inactive must not start playback either.
        compose.runOnIdle { isPaused = true }
        compose.runOnIdle { isPaused = false }
        compose.waitForIdle()
        assertFalse(player.playWhenReady)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertTrue(player.playWhenReady)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertFalse(player.playWhenReady)

        // A new card plan loaded while the host is paused stays paused.
        compose.runOnIdle { filePath = second.absolutePath }
        awaitCondition {
            player.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(second)
        }
        compose.waitForIdle()
        assertFalse(player.playWhenReady)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { isPaused = true }
        compose.runOnIdle { isPaused = false }
        compose.waitForIdle()
        assertFalse(player.playWhenReady)
    }

    // -------------------------------------------------------------------------
    // C0552: players are released only when the lifetime that owns them ends
    // -------------------------------------------------------------------------

    @Test
    fun sharedSessionPlayerIsStoppedButNeverReleasedByACard() {
        val owner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        val player = newPlayer()
        val file = videoFile("shared.mp4")
        var isActive by mutableStateOf(true)
        var showCard by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (showCard) {
                    PlayerLooperView(
                        filePath = file.absolutePath,
                        isActive = isActive,
                        isPaused = false,
                        sharedExoPlayer = player,
                        createLocalPlayer = { error("a card with a session player must not allocate one") },
                    )
                }
            }
        }
        awaitCondition { player.mediaItemCount > 0 }
        compose.waitForIdle()
        assertTrue(player.playWhenReady)

        compose.runOnIdle { isActive = false }
        compose.waitForIdle()
        assertFalse(player.isReleased)
        assertFalse(player.playWhenReady)
        assertEquals(0, player.mediaItemCount)

        compose.runOnIdle { isActive = true }
        awaitCondition { player.mediaItemCount > 0 }
        compose.runOnIdle { showCard = false }
        compose.waitForIdle()
        assertFalse(player.isReleased)
    }

    @Test
    fun localPlayerSurvivesLifecycleOwnerChangeAndIsReleasedWhenTheCardDeactivates() {
        val firstOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        val secondOwner = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var owner by mutableStateOf(firstOwner)
        val created = mutableListOf<ExoPlayer>()
        val file = videoFile("local.mp4")
        var isActive by mutableStateOf(true)
        var showCard by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (showCard) {
                    PlayerLooperView(
                        filePath = file.absolutePath,
                        isActive = isActive,
                        isPaused = false,
                        createLocalPlayer = { ctx -> newPlayer(ctx).also { created += it } },
                    )
                }
            }
        }
        awaitCondition { created.singleOrNull()?.mediaItemCount?.let { it > 0 } == true }
        val local = created.single()
        compose.waitForIdle()
        assertTrue(local.playWhenReady)

        // A new lifecycle owner re-keys the observers but must not end the player's lifetime.
        compose.runOnIdle { owner = secondOwner }
        compose.waitForIdle()
        assertEquals(1, created.size)
        assertFalse(local.isReleased)
        assertTrue(local.mediaItemCount > 0)
        assertTrue(local.playWhenReady)
        compose.runOnIdle { secondOwner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertFalse(local.playWhenReady)
        compose.runOnIdle { secondOwner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertTrue(local.playWhenReady)

        compose.runOnIdle { isActive = false }
        compose.waitForIdle()
        assertTrue(local.isReleased)

        compose.runOnIdle { isActive = true }
        awaitCondition { created.size == 2 && created[1].mediaItemCount > 0 }
        assertFalse(created[1].isReleased)
        compose.runOnIdle { showCard = false }
        compose.waitForIdle()
        assertTrue(created[1].isReleased)
    }

    // -------------------------------------------------------------------------
    // C0563: export success requires MediaStore to confirm the publication update
    // -------------------------------------------------------------------------

    class FakeMediaProvider : ContentProvider() {
        var updatedRows: Int = 1
        val inserted = mutableListOf<Uri>()
        val published = mutableListOf<Uri>()
        val deleted = mutableListOf<Uri>()

        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri =
            Uri.withAppendedPath(uri, "${inserted.size + 1}").also { inserted += it }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val target = File(requireNotNull(context).cacheDir, "media-${uri.lastPathSegment}")
            return ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            published += uri
            return updatedRows
        }

        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            deleted += uri
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            args: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null
    }

    @Test
    fun exportFailsAndDeletesThePendingRowWhenPublicationIsNotConfirmed() = runBlocking {
        val provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create("media").get()
        val exporter = MediaStoreExporter(context, ioDispatcher = Dispatchers.Unconfined)
        val video = videoFile("export.mp4")
        val photo = tempFolder.newFile("export.jpg").apply { writeBytes(ByteArray(32) { 7 }) }

        for ((file, type) in listOf(video to CaptureMediaType.VIDEO, photo to CaptureMediaType.PHOTO)) {
            provider.inserted.clear()
            provider.published.clear()
            provider.deleted.clear()

            provider.updatedRows = 0
            val unconfirmed = exporter.export(file, type)
            assertTrue("$type: $unconfirmed", unconfirmed is ExportResult.Failure)
            val pendingRow = provider.inserted.single()
            assertEquals(listOf(pendingRow), provider.published)
            assertEquals(listOf(pendingRow), provider.deleted)

            provider.updatedRows = 1
            val confirmed = exporter.export(file, type)
            val publishedRow = provider.inserted.last()
            assertEquals(ExportResult.Success(publishedRow.toString()), confirmed)
            assertEquals(listOf(pendingRow), provider.deleted)
        }
    }

    // -------------------------------------------------------------------------
    // C0396: the bytes MediaStore receives must have device metadata removed
    // -------------------------------------------------------------------------

    @Test
    fun photoExportWritesBytesWithDeviceMetadataRemoved() = runBlocking {
        val provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create("media").get()
        val exporter = MediaStoreExporter(context, ioDispatcher = Dispatchers.Unconfined)
        val photo = tempFolder.newFile("device_tagged.jpg").apply { writeBytes(minimalJpeg()) }
        ExifInterface(photo).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            setAttribute(ExifInterface.TAG_LENS_MODEL, "Pixel 9 Pro back camera")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:01 10:00:00")
            saveAttributes()
        }

        val result = exporter.export(photo, CaptureMediaType.PHOTO)

        val row = provider.inserted.single()
        assertEquals(ExportResult.Success(row.toString()), result)
        val written = File(context.cacheDir, "media-${row.lastPathSegment}").readBytes()
        val exif = ExifInterface(ByteArrayInputStream(written))
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(exif.getAttribute(ExifInterface.TAG_MODEL))
        assertNull(exif.getAttribute(ExifInterface.TAG_LENS_MODEL))
        assertEquals("2026:12:01 10:00:00", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertFalse(String(written, Charsets.ISO_8859_1).contains("Pixel 9 Pro"))
        // The source file itself is left untouched.
        assertEquals("Pixel 9 Pro", ExifInterface(photo).getAttribute(ExifInterface.TAG_MODEL))
    }

    /** 1x1 grayscale baseline JPEG that ExifInterface can add an APP1 segment to. */
    private fun minimalJpeg(): ByteArray {
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        val huffman = bytes(0x01, *IntArray(16))
        return bytes(0xFF, 0xD8) +
            bytes(0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00) +
            bytes(0xFF, 0xDB, 0x00, 0x43, 0x00) + ByteArray(64) { 1 } +
            bytes(0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00) +
            bytes(0xFF, 0xC4, 0x00, 0x14, 0x00) + huffman +
            bytes(0xFF, 0xC4, 0x00, 0x14, 0x10) + huffman +
            bytes(0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x3F, 0xFF, 0xD9)
    }
}
