package com.joeblau.flashpaper.feature.saved

import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException as NioNoSuchFileException
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class SavedTapsAndEditModeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. Exact 1:1 Mirror of Apple's PlaybackCardTests.savedGalleryEditing()
    // -------------------------------------------------------------------------

    @Test
    fun savedGalleryEditing_mirrorsAppleTestEndToEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("saved_gallery_editing")
        val store = SavedTapStore(
            directory = File(root, "gallery"),
            ioDispatcher = dispatcher,
        )
        val haptics = RecordingHapticsEngine()

        val videoBytes = "synthetic-mov-payload".toByteArray()
        val video = File(root, "0001.mov").apply { writeBytes(videoBytes) }
        assertTrue(store.save(video).isSuccess)

        val photoBytes = "synthetic-png-payload".toByteArray()
        val photos = listOf("0002.png", "0003.png").map { name ->
            File(root, name).apply { writeBytes(photoBytes) }
        }
        photos.forEach { photo -> assertTrue(store.save(photo).isSuccess) }

        val vm = SavedTapsViewModel(store = store, haptics = haptics, customScope = this)
        vm.reloadTaps()

        // Initial state: both videos and photos exist -> segmented toggle visible, Edit button visible, Videos selected.
        assertTrue(vm.uiState.value.showSegmentedToggle)
        assertTrue(vm.uiState.value.showEditButton)
        assertEquals(SavedTapsTab.VIDEOS, vm.uiState.value.selectedTab)
        assertEquals(1, vm.uiState.value.visibleItems.size)
        assertEquals("Saved Taps", vm.uiState.value.headerTitle)

        // Switch to Photos tab -> 2 items, context menu enabled.
        vm.selectTab(SavedTapsTab.PHOTOS)
        assertEquals(SavedTapsTab.PHOTOS, vm.uiState.value.selectedTab)
        assertEquals(2, vm.uiState.value.visibleItems.size)
        assertEquals(HapticCue.SELECTION, haptics.lastCue)
        val firstPhoto = vm.uiState.value.visibleItems[0]
        assertTrue(vm.canShowContextMenu(firstPhoto))

        // Enter Edit Mode -> segmented toggle hidden, bottom toolbar shown, context menu disabled, delete disabled.
        vm.enterEditMode()
        assertTrue(vm.uiState.value.isEditing)
        assertFalse(vm.uiState.value.showSegmentedToggle)
        assertTrue(vm.uiState.value.showBottomToolbar)
        assertFalse(vm.canShowContextMenu(firstPhoto))
        assertFalse(vm.uiState.value.isDeleteButtonEnabled)
        assertEquals("Select Photos", vm.uiState.value.headerTitle)
        assertEquals("Select All", vm.uiState.value.selectAllButtonLabel)
        assertEquals("Done", vm.uiState.value.editButtonLabel)

        // Tap first item in edit mode -> selects item without opening pager, enables delete.
        haptics.clear()
        vm.onCardClick(firstPhoto)
        assertNull(vm.uiState.value.activePager)
        assertTrue(vm.uiState.value.isDeleteButtonEnabled)
        assertEquals(listOf(firstPhoto), vm.uiState.value.selectedFiles)
        assertEquals("1 Selected", vm.uiState.value.headerTitle)
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)

        // Tap Select All -> selects both photos (and NOT the hidden video), switches label to "Deselect All".
        vm.toggleSelectAll()
        assertEquals(2, vm.uiState.value.selectedCount)
        assertEquals("Deselect All", vm.uiState.value.selectAllButtonLabel)
        assertEquals("2 Selected", vm.uiState.value.headerTitle)
        assertTrue(vm.uiState.value.selectedFiles.none { SavedTapMedia.isVideo(it) })

        // Tap Deselect All -> clears selection, disables delete.
        vm.toggleSelectAll()
        assertEquals(0, vm.uiState.value.selectedCount)
        assertFalse(vm.uiState.value.isDeleteButtonEnabled)
        assertEquals("Select All", vm.uiState.value.selectAllButtonLabel)
        assertEquals("Select Photos", vm.uiState.value.headerTitle)

        // Tap Select All then Done (exitEditMode) -> clears selection, hides toolbar, restores toggle, keeps all 3 items.
        vm.toggleSelectAll()
        assertEquals(2, vm.uiState.value.selectedCount)
        vm.exitEditMode()
        assertFalse(vm.uiState.value.isEditing)
        assertEquals(0, vm.uiState.value.selectedCount)
        assertFalse(vm.uiState.value.showBottomToolbar)
        assertTrue(vm.uiState.value.showSegmentedToggle)
        assertEquals("Saved Taps", vm.uiState.value.headerTitle)
        assertEquals(3, store.listItems().getOrThrow().size)

        // Re-enter edit mode and delete the two photos -> exits edit mode, hides toggle, auto-switches to Videos (1 item).
        vm.enterEditMode()
        haptics.clear()
        vm.deleteTaps(photos)
        assertFalse(vm.uiState.value.isEditing)
        assertFalse(vm.uiState.value.showBottomToolbar)
        assertFalse(vm.uiState.value.isDeleting)
        assertFalse(vm.uiState.value.showSegmentedToggle)
        assertEquals(SavedTapsTab.VIDEOS, vm.uiState.value.selectedTab)
        assertEquals(1, vm.uiState.value.visibleItems.size)
        assertEquals(listOf(HapticCue.SUCCESS), haptics.playedCues)
        assertTrue(store.contains(video))
        for (photo in photos) {
            assertFalse(store.contains(photo))
            assertTrue(photo.exists())
            assertArrayEquals(photoBytes, photo.readBytes())
        }

        // Delete remaining video -> store empty, empty state active, Edit button hidden, source file untouched!
        vm.deleteTaps(listOf(video))
        assertTrue(store.listItems().getOrThrow().isEmpty())
        assertTrue(vm.uiState.value.isEmpty)
        assertFalse(vm.uiState.value.showEditButton)
        assertFalse(vm.uiState.value.showSegmentedToggle)
        assertTrue(video.exists())
        assertArrayEquals(videoBytes, video.readBytes())
    }

    // -------------------------------------------------------------------------
    // 2. SavedTapStore: Account Scoping, Hard-Link Isolation & Best-Effort Removal
    // -------------------------------------------------------------------------

    @Test
    fun savedTapStore_accountScopingAndSha256Path() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val baseDir = tempFolder.newFolder("files_root")

        val localDir = SavedTapStore.directoryForAccount(baseDir, null)
        val blankDir = SavedTapStore.directoryForAccount(baseDir, "   ")
        val aliceDir = SavedTapStore.directoryForAccount(baseDir, "uid-alice")
        val bobDir = SavedTapStore.directoryForAccount(baseDir, "uid-bob")

        assertEquals(localDir, blankDir)
        assertNotEquals(localDir, aliceDir)
        assertNotEquals(aliceDir, bobDir)
        assertEquals("SavedTaps", aliceDir.parentFile?.name)
        assertEquals(64, aliceDir.name.length)
        assertTrue(aliceDir.name.all { it in '0'..'9' || it in 'a'..'f' })

        val aliceStore = SavedTapStore.forBaseDirectory(baseDir, "uid-alice", dispatcher)
        val bobStore = SavedTapStore.forBaseDirectory(baseDir, "uid-bob", dispatcher)

        // Uncreated directory lists cleanly as empty.
        assertEquals(emptyList<File>(), aliceStore.listItems().getOrThrow())

        val src = File(tempFolder.root, "1001-tap.mp4").apply { writeText("video") }
        assertTrue(aliceStore.save(src).isSuccess)

        // .nomedia created and hidden files/subdirectories excluded from listItems().
        assertTrue(File(aliceStore.directory, SavedTapStore.NOMEDIA_FILENAME).exists())
        File(aliceStore.directory, ".hidden_file").writeText("ignored")
        File(aliceStore.directory, "nested_dir").mkdirs()

        val aliceItems = aliceStore.listItems().getOrThrow()
        assertEquals(listOf("1001-tap.mp4"), aliceItems.map { it.name })
        assertTrue(bobStore.listItems().getOrThrow().isEmpty())
    }

    @Test
    fun savedTapStore_hardLinkIsolationIdempotencyAndNewestFirstSorting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val inbox = tempFolder.newFolder("inbox")
        val archiveDir = File(tempFolder.root, "SavedTaps/hardlink_test")
        val store = SavedTapStore(directory = archiveDir, ioDispatcher = dispatcher)

        val payload1 = ByteArray(4096) { (it % 251).toByte() }
        val first = File(inbox, "0001-first.mp4").apply { writeBytes(payload1) }
        val second = File(inbox, "0002-second.mp4").apply { writeBytes("second-video".toByteArray()) }

        val savedFirst = store.save(first).getOrThrow()
        assertTrue(store.contains(first))
        // Real POSIX hard link shares the same inode on JVM/Android.
        assertTrue(Files.isSameFile(first.toPath(), savedFirst.toPath()))

        // Idempotent second save succeeds without duplicating or failing.
        val savedAgain = store.save(first).getOrThrow()
        assertEquals(savedFirst.absolutePath, savedAgain.absolutePath)
        assertEquals(1, store.listItems().getOrThrow().size)

        // Destructively unlinking the inbox source leaves the hard-linked saved copy intact!
        assertTrue(first.delete())
        assertFalse(first.exists())
        assertTrue(savedFirst.exists())
        assertArrayEquals(payload1, savedFirst.readBytes())

        // Save second file -> listItems returns newest-first descending by filename.
        assertTrue(store.save(second).isSuccess)
        val listed = store.listItems().getOrThrow()
        assertEquals(listOf("0002-second.mp4", "0001-first.mp4"), listed.map { it.name })

        // Removing saved copy by source URL unlinks ONLY gallery copy, never touching inbox source.
        assertTrue(store.remove(second).isSuccess)
        assertFalse(store.contains(second))
        assertTrue(second.exists())
        assertEquals("second-video", second.readText())
    }

    @Test
    fun savedTapStore_atomicCopyFallbackLeavesNoTempResidue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val inbox = tempFolder.newFolder("inbox_copy")
        val archiveDir = File(tempFolder.root, "SavedTaps/copy_fallback")
        val attributes = mutableMapOf<Pair<File, String>, ByteArray>()
        val store = SavedTapStore(
            directory = archiveDir,
            ioDispatcher = dispatcher,
            linkFile = { src, dst -> SavedTapStore.DefaultFileLinker.atomicCopy(src, dst) },
            readExtendedAttribute = { file, name -> attributes[file to name] },
            writeExtendedAttribute = { file, name, value -> attributes[file to name] = value },
        )

        val bytes = "cross-filesystem-video".toByteArray()
        val src = File(inbox, "0005-copy.mp4").apply { writeBytes(bytes) }
        attributes[src to "user.flashpaper.sender"] = "sender-uid".toByteArray()
        attributes[src to "user.flashpaper.group"] = "group-id".toByteArray()
        val saved = store.save(src).getOrThrow()

        assertArrayEquals(bytes, saved.readBytes())
        assertArrayEquals("sender-uid".toByteArray(), attributes[saved to "user.flashpaper.sender"])
        assertArrayEquals("group-id".toByteArray(), attributes[saved to "user.flashpaper.group"])
        assertEquals(listOf("0005-copy.mp4"), store.listItems().getOrThrow().map { it.name })
        val tempFiles = archiveDir.listFiles()?.filter { it.name.startsWith(".tmp_") }.orEmpty()
        assertTrue(tempFiles.isEmpty())
    }

    @Test
    fun savedTapStore_removeAll_bestEffortIgnoresMissingAndRethrowsFirstNonMissingError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("best_effort")
        val archiveDir = File(root, "gallery")

        val attemptedNames = mutableListOf<String>()
        val store = SavedTapStore(
            directory = archiveDir,
            ioDispatcher = dispatcher,
            deleteFile = { file ->
                attemptedNames.add(file.name)
                when (file.name) {
                    "missing.mp4" -> throw NioNoSuchFileException(file.path)
                    "0002-fail-first.mp4" -> throw IOException("Permission denied on first")
                    "0003-fail-second.mp4" -> throw IOException("Disk I/O error on second")
                    else -> Files.deleteIfExists(file.toPath())
                }
            },
        )

        val files = listOf("0001-ok.mp4", "0002-fail-first.mp4", "0003-fail-second.mp4", "0004-ok.mp4").map { name ->
            File(root, name).apply { writeText(name) }.also { assertTrue(store.save(it).isSuccess) }
        }
        val missing = File(root, "missing.mp4")

        // Missing file alone succeeds cleanly for both remove and removeAll.
        assertTrue(store.remove(missing).isSuccess)
        assertTrue(store.removeAll(listOf(missing)).isSuccess)

        attemptedNames.clear()
        val batchResult = store.removeAll(listOf(missing, files[0], files[1], files[2], files[3]))

        assertTrue(batchResult.isFailure)
        assertEquals("Permission denied on first", batchResult.exceptionOrNull()?.message)
        // All items were attempted even after failures.
        assertEquals(
            listOf("missing.mp4", "0001-ok.mp4", "0002-fail-first.mp4", "0003-fail-second.mp4", "0004-ok.mp4"),
            attemptedNames,
        )
        // Healthy files were deleted despite errors on siblings; failed ones remain; inbox sources intact.
        assertFalse(store.contains(files[0]))
        assertTrue(store.contains(files[1]))
        assertTrue(store.contains(files[2]))
        assertFalse(store.contains(files[3]))
        files.forEach { assertTrue(it.exists()) }
    }

    // -------------------------------------------------------------------------
    // 3. Edit Mode Invariants: Tab Scoping, Long-Press Gating & Control Locking
    // -------------------------------------------------------------------------

    @Test
    fun editMode_enforcesTabScopedSelection_andExitsOnDisappear() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("tab_scoping")
        val store = SavedTapStore(File(root, "gallery"), ioDispatcher = dispatcher)
        val haptics = RecordingHapticsEngine()

        val vidMp4 = File(root, "0001.mp4").apply { writeText("v1") }
        val vidMov = File(root, "0002.mov").apply { writeText("v2") }
        val photoJpg = File(root, "0003.jpg").apply { writeText("p1") }
        val photoPng = File(root, "0004.png").apply { writeText("p2") }
        listOf(vidMp4, vidMov, photoJpg, photoPng).forEach { store.save(it) }

        val vm = SavedTapsViewModel(store, haptics, customScope = this)
        vm.reloadTaps()

        // Both .mp4 and .mov partition into videos; .jpg and .png into photos.
        assertEquals(2, vm.uiState.value.videos.size)
        assertEquals(2, vm.uiState.value.photos.size)

        vm.enterEditMode()
        assertEquals("Select Videos", vm.uiState.value.headerTitle)

        // Switching tabs while editing is ignored.
        vm.selectTab(SavedTapsTab.PHOTOS)
        assertEquals(SavedTapsTab.VIDEOS, vm.uiState.value.selectedTab)

        // Trying to select a photo from the hidden tab is strictly ignored.
        haptics.clear()
        val hiddenPhoto = vm.uiState.value.photos.first()
        vm.toggleSelection(hiddenPhoto)
        assertEquals(0, vm.uiState.value.selectedCount)
        assertTrue(haptics.playedCues.isEmpty())

        // Selecting visible videos updates count and header properly.
        val visibleVideos = vm.uiState.value.visibleItems
        vm.toggleSelection(visibleVideos[0])
        assertEquals("1 Selected", vm.uiState.value.headerTitle)
        assertEquals("Select All", vm.uiState.value.selectAllButtonLabel)
        vm.toggleSelection(visibleVideos[1])
        assertEquals("2 Selected", vm.uiState.value.headerTitle)
        assertEquals("Deselect All", vm.uiState.value.selectAllButtonLabel)

        // Screen disappearance exits edit mode and clears selection cleanly.
        vm.onScreenDisappear()
        assertFalse(vm.uiState.value.isEditing)
        assertEquals(0, vm.uiState.value.selectedCount)
        assertTrue(vm.uiState.value.showSegmentedToggle)
    }

    @Test
    fun contextMenuLongPress_gatedByEditMode_andConfirmsSingleDeletion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("context_menu")
        val store = SavedTapStore(File(root, "gallery"), ioDispatcher = dispatcher)
        val haptics = RecordingHapticsEngine()

        val photo1 = File(root, "0001.jpg").apply { writeText("p1") }
        val photo2 = File(root, "0002.jpg").apply { writeText("p2") }
        store.save(photo1)
        store.save(photo2)

        val vm = SavedTapsViewModel(store, haptics, customScope = this)
        vm.reloadTaps()

        // Only photos exist -> auto-selected PHOTOS tab, segmented toggle hidden.
        assertEquals(SavedTapsTab.PHOTOS, vm.uiState.value.selectedTab)
        assertFalse(vm.uiState.value.showSegmentedToggle)
        assertTrue(vm.uiState.value.showEditButton)

        val target = vm.uiState.value.visibleItems.first()
        assertTrue(vm.canShowContextMenu(target))

        // Request context delete -> warning haptic + singular confirmation copy.
        haptics.clear()
        vm.requestContextDelete(target)
        val pending = vm.uiState.value.pendingDelete
        assertNotNull(pending)
        assertEquals("Delete Saved Tap?", pending!!.title)
        assertEquals(
            "Only saved copies in Flashpaper on this device will be deleted. Anything in Photos stays there.",
            pending.message,
        )
        assertEquals(listOf(HapticCue.WARNING), haptics.playedCues)

        // Cancel confirmation -> cancel haptic, nothing deleted.
        haptics.clear()
        vm.cancelPendingDelete()
        assertNull(vm.uiState.value.pendingDelete)
        assertEquals(listOf(HapticCue.CANCEL), haptics.playedCues)
        assertEquals(2, store.listItems().getOrThrow().size)

        // Inside edit mode, context menu is completely disabled.
        vm.enterEditMode()
        haptics.clear()
        assertFalse(vm.canShowContextMenu(target))
        vm.requestContextDelete(target)
        assertNull(vm.uiState.value.pendingDelete)
        assertTrue(haptics.playedCues.isEmpty())

        // Exit edit mode, request context delete, and confirm -> deletes single item.
        vm.exitEditMode()
        vm.requestContextDelete(target)
        haptics.clear()
        vm.confirmDelete()
        advanceUntilIdle()
        assertEquals(listOf(HapticCue.SUCCESS), haptics.playedCues)
        assertEquals(1, vm.uiState.value.visibleItems.size)
        assertEquals(1, store.listItems().getOrThrow().size)
    }

    @Test
    fun batchDelete_locksControlsMidFlight_andShowsErrorDialogOnPartialFailure() = runTest {
        val gate = CompletableDeferred<Unit>()
        val root = tempFolder.newFolder("mid_flight")
        val f1 = File(root, "0001.jpg").apply { writeText("1") }
        val f2 = File(root, "0002.jpg").apply { writeText("2") }
        val v1 = File(root, "0003.mp4").apply { writeText("3") }

        val backingItems = mutableListOf(v1, f2, f1)
        val fakeRepo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.success(source)
            override suspend fun contains(source: File): Boolean = source in backingItems
            override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
            override suspend fun removeAll(sources: List<File>): Result<Unit> {
                gate.await()
                // Simulate partial removal: f1 removed, f2 fails.
                backingItems.remove(f1)
                return Result.failure(IOException("Disk full"))
            }

            override suspend fun listItems(): Result<List<File>> = Result.success(backingItems.toList())
        }

        val haptics = RecordingHapticsEngine()
        val vm = SavedTapsViewModel(fakeRepo, haptics, customScope = this)
        vm.reloadTaps()
        vm.selectTab(SavedTapsTab.PHOTOS)
        vm.enterEditMode()
        vm.toggleSelectAll()

        // Request multi-delete -> plural confirmation copy.
        vm.requestDeleteSelected()
        assertEquals("Delete 2 Saved Taps?", vm.uiState.value.pendingDelete?.title)

        haptics.clear()
        val job = launch { vm.confirmDelete().join() }
        testScheduler.runCurrent()

        // While removeAll is suspended: edit mode exited AND all controls locked.
        val midState = vm.uiState.value
        assertFalse(midState.isEditing)
        assertTrue(midState.isDeleting)
        assertFalse(midState.isEditButtonEnabled)
        assertFalse(midState.isSegmentedToggleEnabled)
        assertFalse(midState.isGridInteractionEnabled)
        assertFalse(midState.isContextMenuEnabled)
        assertFalse(midState.isDeleteButtonEnabled)

        // Interactions while deleting are blocked.
        vm.enterEditMode()
        vm.selectTab(SavedTapsTab.VIDEOS)
        vm.onCardClick(f2)
        assertFalse(vm.uiState.value.isEditing)
        assertEquals(SavedTapsTab.PHOTOS, vm.uiState.value.selectedTab)
        assertNull(vm.uiState.value.activePager)

        // Complete deletion with partial failure -> error haptic, error dialog, reloaded grid, unlocked.
        gate.complete(Unit)
        job.join()

        val afterState = vm.uiState.value
        assertFalse(afterState.isDeleting)
        assertTrue(afterState.isGridInteractionEnabled)
        assertEquals(listOf(HapticCue.ERROR), haptics.playedCues)
        assertEquals("Disk full", afterState.deleteErrorMessage)
        assertEquals(1, afterState.photos.size)
        assertEquals(f2, afterState.photos.single())

        vm.dismissDeleteError()
        assertNull(vm.uiState.value.deleteErrorMessage)
    }

    @Test
    fun reloadTaps_staleResultCannotUndoNewerSavedTapChanges() = runTest {
        val root = tempFolder.newFolder("reload_race")
        val original = File(root, "0001-original.jpg")
        val replacement = File(root, "0002-replacement.jpg")
        val firstLoadGate = CompletableDeferred<Unit>()
        var backingItems = listOf(original)
        var loadCount = 0
        val repo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.success(source)
            override suspend fun contains(source: File): Boolean = source in backingItems
            override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
            override suspend fun removeAll(sources: List<File>): Result<Unit> = Result.success(Unit)
            override suspend fun listItems(): Result<List<File>> {
                val call = loadCount++
                if (call == 0) {
                    val staleSnapshot = backingItems.toList()
                    firstLoadGate.await()
                    return Result.success(staleSnapshot)
                }
                return Result.success(backingItems.toList())
            }
        }
        val vm = SavedTapsViewModel(repo, RecordingHapticsEngine(), customScope = this)

        val staleReload = vm.reload()
        testScheduler.runCurrent()
        backingItems = listOf(replacement)
        vm.reloadTaps()
        assertEquals(listOf(replacement), vm.uiState.value.photos)

        firstLoadGate.complete(Unit)
        staleReload.join()

        assertEquals(listOf(replacement), vm.uiState.value.photos)
        assertEquals(2, loadCount)
    }

    @Test
    fun deleteTaps_cancellationResetsDeletionProgress() = runTest {
        val target = File(tempFolder.root, "cancel-delete.jpg")
        val removalStarted = CompletableDeferred<Unit>()
        val removalGate = CompletableDeferred<Unit>()
        val repo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.success(source)
            override suspend fun contains(source: File): Boolean = true
            override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
            override suspend fun removeAll(sources: List<File>): Result<Unit> {
                removalStarted.complete(Unit)
                removalGate.await()
                return Result.success(Unit)
            }

            override suspend fun listItems(): Result<List<File>> {
                yield()
                return Result.success(listOf(target))
            }
        }
        val vm = SavedTapsViewModel(repo, RecordingHapticsEngine(), customScope = this)
        vm.reloadTaps()

        val job = launch { vm.deleteTaps(listOf(target)) }
        removalStarted.await()
        assertTrue(vm.uiState.value.isDeleting)
        job.cancelAndJoin()

        assertFalse(vm.uiState.value.isDeleting)
        assertTrue(vm.uiState.value.isGridInteractionEnabled)
    }

    @Test
    fun loadFailure_showsLoadErrorStateAndHidesControls() = runTest {
        val failingRepo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.failure(IOException())
            override suspend fun contains(source: File): Boolean = false
            override suspend fun remove(source: File): Result<Unit> = Result.failure(IOException())
            override suspend fun removeAll(sources: List<File>): Result<Unit> = Result.failure(IOException())
            override suspend fun listItems(): Result<List<File>> = Result.failure(IOException("Storage unreadable"))
        }
        val vm = SavedTapsViewModel(failingRepo, RecordingHapticsEngine(), customScope = this)
        vm.reloadTaps()

        val state = vm.uiState.value
        assertEquals("Storage unreadable", state.loadErrorMessage)
        assertFalse(state.isEmpty)
        assertFalse(state.showEditButton)
        assertFalse(state.showSegmentedToggle)
        assertTrue(state.videos.isEmpty())
        assertTrue(state.photos.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 4. SavedTapPager: Bidirectional Snapshot, Haptics, Pause, Export & Remove
    // -------------------------------------------------------------------------

    @Test
    fun savedPages_bidirectionalNavigationWithoutConsumingSavedTaps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("saved_pages")
        val store = SavedTapStore(File(root, "gallery"), ioDispatcher = dispatcher)
        val haptics = RecordingHapticsEngine()

        val first = File(root, "0001-first.mov").apply { writeText("first") }
        val second = File(root, "0002-second.mov").apply { writeText("second") }
        store.save(first)
        store.save(second)

        val items = store.listItems().getOrThrow()
        assertEquals(listOf("0002-second.mov", "0001-first.mov"), items.map { it.name })

        val pager = SavedTapPagerController(
            items = items,
            initialIndex = 1,
            store = store,
            exporter = FakeMediaExporter(),
            haptics = haptics,
        )

        assertEquals(items[1], pager.currentItem)
        assertNull(pager.itemAfter(items[1]))
        val previous = pager.itemBefore(items[1])
        assertEquals(items[0], previous)
        assertNull(pager.itemBefore(previous!!))
        assertEquals(items[1], pager.itemAfter(previous))

        // Initial settled page emits NO haptic.
        pager.onPageSettled(1)
        assertTrue(haptics.playedCues.isEmpty())

        // Vertical swipe settling on previous page emits .selection haptic.
        pager.onPageSettled(0)
        assertEquals(items[0], pager.currentItem)
        assertEquals(listOf(HapticCue.SELECTION), haptics.playedCues)

        // Dismissing plays .cancel haptic and NEVER consumes saved taps.
        pager.onDismissRequested()
        assertEquals(listOf(HapticCue.SELECTION, HapticCue.CANCEL), haptics.playedCues)
        assertEquals(items, store.listItems().getOrThrow())
    }

    @Test
    fun pagerController_pauseExportMusicAndHeartRemovalFlows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("pager_actions")
        val store = SavedTapStore(File(root, "gallery"), ioDispatcher = dispatcher)
        val haptics = RecordingHapticsEngine()
        val exporter = FakeMediaExporter()

        val videoSrc = File(root, "0002-clip.mp4").apply { writeText("video-bytes") }
        val photoSrc = File(root, "0001-pic.jpg").apply { writeText("photo-bytes") }
        val savedVideo = store.save(videoSrc).getOrThrow()
        val savedPhoto = store.save(photoSrc).getOrThrow()

        val pager = SavedTapPagerController(
            items = listOf(savedVideo, savedPhoto),
            initialIndex = 0,
            store = store,
            exporter = exporter,
            haptics = haptics,
        )

        // Pause / resume works on videos and is a no-op on photos.
        assertFalse(pager.uiState.value.isPaused(savedVideo))
        pager.toggleVideoPause(savedVideo)
        assertTrue(pager.uiState.value.isPaused(savedVideo))
        pager.toggleVideoPause(savedVideo)
        assertFalse(pager.uiState.value.isPaused(savedVideo))
        assertEquals(listOf(HapticCue.TAP, HapticCue.TAP), haptics.playedCues)

        haptics.clear()
        pager.toggleVideoPause(savedPhoto)
        assertFalse(pager.uiState.value.isPaused(savedPhoto))
        assertTrue(haptics.playedCues.isEmpty())

        // MediaStore export success -> .tap then .success, locks button to EXPORTED.
        haptics.clear()
        assertTrue(pager.exportToPhotos(savedVideo))
        assertEquals(SavedTapExportState.EXPORTED, pager.uiState.value.exportState(savedVideo))
        assertEquals(listOf(HapticCue.TAP, HapticCue.SUCCESS), haptics.playedCues)
        // Duplicate export call is ignored.
        assertFalse(pager.exportToPhotos(savedVideo))

        // MediaStore export failure -> .tap then .error, resets to IDLE, shows error message.
        exporter.nextFailure = IOException("Permission denied")
        haptics.clear()
        assertFalse(pager.exportToPhotos(savedPhoto))
        assertEquals(SavedTapExportState.IDLE, pager.uiState.value.exportState(savedPhoto))
        assertEquals("Permission denied", pager.uiState.value.exportErrorMessage)
        assertEquals(listOf(HapticCue.TAP, HapticCue.ERROR), haptics.playedCues)
        pager.dismissExportError()
        assertNull(pager.uiState.value.exportErrorMessage)
        assertEquals(HapticCue.TAP, haptics.lastCue)

        // Song pill deep link: success (.tap) and failure (.tap, .error).
        val meta = PlaybackMetadata(
            musicTitle = "Starlight",
            musicArtist = "Muse",
            musicUrl = "spotify:track:3skn2lauGk7Dx6bVIt5DVj",
            musicProvider = MusicProviderType.SPOTIFY,
        )
        haptics.clear()
        var openedUrl: String? = null
        assertTrue(pager.onSongPillTap(meta) { url -> openedUrl = url; true })
        assertEquals("https://open.spotify.com/track/3skn2lauGk7Dx6bVIt5DVj", openedUrl)
        assertEquals(listOf(HapticCue.TAP), haptics.playedCues)

        haptics.clear()
        assertFalse(pager.onSongPillTap(meta) { false })
        assertEquals(listOf(HapticCue.TAP, HapticCue.ERROR), haptics.playedCues)

        // Gallery Heart removal: warning -> cancel keeps tap -> warning -> confirm removes ONLY gallery copy!
        haptics.clear()
        pager.requestRemove(savedVideo)
        assertEquals(savedVideo, pager.uiState.value.pendingRemoveFile)
        assertEquals(listOf(HapticCue.WARNING), haptics.playedCues)

        pager.cancelRemove()
        assertNull(pager.uiState.value.pendingRemoveFile)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.CANCEL), haptics.playedCues)
        assertTrue(store.contains(videoSrc))

        haptics.clear()
        pager.requestRemove(savedVideo)
        val removed = pager.confirmRemove()
        assertEquals(savedVideo, removed)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.SELECTION), haptics.playedCues)
        assertFalse(store.contains(videoSrc))
        assertTrue(videoSrc.exists())
    }

    @Test
    fun exportSnapshotSurvivesSavedTapEvictionBeforeStreaming() {
        val root = tempFolder.newFolder("export_snapshot")
        val source = File(root, "0001-saved.mp4").apply {
            writeBytes(ByteArray(8192) { (it % 253).toByte() })
        }
        val expected = source.readBytes()
        val snapshot = SavedTapExportSnapshots.create(
            source = source,
            tempDirectory = File(tempFolder.root, "snapshot_cache"),
        )

        try {
            assertNotEquals(source.absolutePath, snapshot.absolutePath)
            assertTrue(source.delete())
            assertFalse(source.exists())
            assertArrayEquals(expected, snapshot.readBytes())
        } finally {
            snapshot.delete()
        }
    }

    @Test
    fun pagerSessions_startAtEachRequestedCard() = runTest {
        val items = listOf(File("0003.jpg"), File("0002.jpg"), File("0001.jpg"))
        val repo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.success(source)
            override suspend fun contains(source: File): Boolean = source in items
            override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
            override suspend fun removeAll(sources: List<File>): Result<Unit> = Result.success(Unit)
            override suspend fun listItems(): Result<List<File>> = Result.success(items)
        }
        val haptics = RecordingHapticsEngine()
        val vm = SavedTapsViewModel(repo, haptics, customScope = this)
        vm.reloadTaps()

        vm.onCardClick(items[2])
        val firstSession = vm.uiState.value.activePager
        assertNotNull(firstSession)
        assertEquals(2, firstSession!!.initialIndex)
        assertEquals(
            items[2],
            SavedTapPagerController(
                items = firstSession.items,
                initialIndex = firstSession.initialIndex,
                store = repo,
                exporter = FakeMediaExporter(),
                haptics = haptics,
            ).currentItem,
        )

        vm.dismissPager(shouldReload = false)
        vm.onCardClick(items[1])
        val secondSession = vm.uiState.value.activePager
        assertNotNull(secondSession)
        assertEquals(1, secondSession!!.initialIndex)
        assertEquals(items[1], secondSession.items[secondSession.initialIndex])
    }

    @Test
    fun pagerRemoval_updatesTheSameAccountScopedGallery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val baseDir = tempFolder.newFolder("shared_account_store")
        val aliceStore = SavedTapStore.forBaseDirectory(baseDir, "alice", dispatcher)
        val bobStore = SavedTapStore.forBaseDirectory(baseDir, "bob", dispatcher)
        val sourceDir = tempFolder.newFolder("shared_account_sources")
        val aliceSource = File(sourceDir, "0002-alice.jpg").apply { writeText("alice") }
        val bobSource = File(sourceDir, "0001-bob.jpg").apply { writeText("bob") }
        val savedAlice = aliceStore.save(aliceSource).getOrThrow()
        bobStore.save(bobSource).getOrThrow()
        val haptics = RecordingHapticsEngine()
        val vm = SavedTapsViewModel(aliceStore, haptics, customScope = this)
        vm.reloadTaps()
        val pager = SavedTapPagerController(
            items = vm.uiState.value.visibleItems,
            initialIndex = 0,
            store = aliceStore,
            exporter = FakeMediaExporter(),
            haptics = haptics,
        )

        pager.requestRemove(savedAlice)
        assertEquals(savedAlice, pager.confirmRemove())
        vm.dismissPager(shouldReload = false)
        vm.reloadTaps()

        assertTrue(vm.uiState.value.visibleItems.isEmpty())
        assertEquals(listOf("0001-bob.jpg"), bobStore.listItems().getOrThrow().map { it.name })
        assertTrue(aliceSource.exists())
    }

    // -------------------------------------------------------------------------
    // 5. Media Classification, Accessibility & Formatting Helpers
    // -------------------------------------------------------------------------

    @Test
    fun mediaClassificationAndFormattingHelpers_matchAppleParity() {
        assertTrue(SavedTapMedia.isVideo(File("clip.mp4")))
        assertTrue(SavedTapMedia.isVideo(File("clip.MOV")))
        assertTrue(SavedTapMedia.isVideo(File("clip.m4v")))
        assertFalse(SavedTapMedia.isVideo(File("shot.jpg")))
        assertFalse(SavedTapMedia.isVideo(File("shot.PNG")))
        assertEquals(CaptureMediaType.VIDEO, SavedTapMedia.mediaType(File("clip.mov")))
        assertEquals(CaptureMediaType.PHOTO, SavedTapMedia.mediaType(File("shot.jpg")))
        assertEquals("video/quicktime", SavedTapMedia.mimeType(File("clip.mov")))
        assertEquals("video/mp4", SavedTapMedia.mimeType(File("clip.mp4")))
        assertEquals("image/png", SavedTapMedia.mimeType(File("shot.png")))
        assertEquals("image/jpeg", SavedTapMedia.mimeType(File("shot.jpg")))

        // Author sanitization & TalkBack accessibility labels.
        assertNull(AndroidSavedTapPreviewLoader.sanitizeSenderName("-"))
        assertNull(AndroidSavedTapPreviewLoader.sanitizeSenderName("   "))
        assertEquals("Alex", AndroidSavedTapPreviewLoader.sanitizeSenderName(" Alex "))
        assertEquals(
            "Video, Alex, 0:09",
            AndroidSavedTapPreviewLoader.buildCardAccessibilityLabel(true, "Alex", "0:09"),
        )
        assertEquals(
            "Photo",
            AndroidSavedTapPreviewLoader.buildCardAccessibilityLabel(false, "-", null),
        )
        assertEquals(4, AndroidSavedTapPreviewLoader.computeInSampleSize(2048, 2560, 512, 640))
        assertEquals(1, AndroidSavedTapPreviewLoader.computeInSampleSize(400, 500, 512, 640))

        // Sender header omits placeholder "-".
        assertEquals(
            "Alex · Friends",
            SavedTapPagerFormatting.buildSenderHeader(
                PlaybackMetadata(senderName = "Alex", groupName = "Friends"),
            ),
        )
        assertEquals(
            "Alex",
            SavedTapPagerFormatting.buildSenderHeader(
                PlaybackMetadata(senderName = "Alex", groupName = "-"),
            ),
        )

        // Music deep link resolution for Apple catalog ID & YouTube Music search fallback.
        assertEquals(
            "https://music.apple.com/song/1440857781",
            SavedTapPagerFormatting.resolveMusicDeepLinkUrl(
                PlaybackMetadata(musicTitle = "Track", musicUrl = "1440857781"),
            ),
        )
        assertEquals(
            "https://music.youtube.com/search?q=Dreams%20Fleetwood%20Mac",
            SavedTapPagerFormatting.resolveMusicDeepLinkUrl(
                PlaybackMetadata(
                    musicTitle = "Dreams",
                    musicArtist = "Fleetwood Mac",
                    musicProvider = MusicProviderType.YOUTUBE_MUSIC,
                ),
            ),
        )

        // Footer formatting respects exact location privacy invariant: weather-only taps omit placeName & distance.
        val now = 1_700_000_600_000L
        val weatherOnlyMeta = PlaybackMetadata(
            capturedAtEpochMs = now - 300_000L, // 5m ago
            activity = CaptureActivity.WALKING,
            placeName = "Should Not Leak Without Exact Coords",
            weatherArea = WeatherArea(37.8, -122.4),
        )
        val (topPrivacy, bottomPrivacy) = SavedTapPagerFormatting.formatFooterLines(
            metadata = weatherOnlyMeta,
            weather = FlashWeather(temperatureCelsius = 20.0, conditionSymbol = "sun.max", conditionDescription = "Clear"),
            viewerLocation = 37.77 to -122.42,
            locale = Locale.US,
            nowEpochMs = now,
        )
        assertEquals("Walking", topPrivacy)
        assertEquals("68° Clear · 5m ago", bottomPrivacy)
    }

    private class FakeMediaExporter : SavedTapMediaExporter {
        var nextFailure: Throwable? = null
        val exportedFiles = mutableListOf<File>()

        override suspend fun exportToPhotos(file: File): Result<Unit> {
            val failure = nextFailure
            nextFailure = null
            return if (failure != null) {
                Result.failure(failure)
            } else {
                exportedFiles.add(file)
                Result.success(Unit)
            }
        }
    }
}
