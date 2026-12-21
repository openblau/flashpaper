package com.joeblau.flashpaper.feature.saved

import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.SavedTapRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class Pack7SavedInvariantsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // F201: App-scoped export survives Compose dismissal & blocks removal until snapshot
    // -------------------------------------------------------------------------

    @Test
    fun f201_exportOnContainerScopeSurvivesComposeScopeCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        val composeScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val file = tempFolder.newFile("tap_export.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val exportStarted = CompletableDeferred<Unit>()
            val exportRelease = CompletableDeferred<Unit>()
            val exportCompleted = AtomicBoolean(false)

            val exporter = object : SavedTapMediaExporter {
                override suspend fun exportToPhotos(file: File): Result<Unit> {
                    exportStarted.complete(Unit)
                    exportRelease.await()
                    exportCompleted.set(true)
                    return Result.success(Unit)
                }
            }
            val store = SavedTapStore(tempFolder.newFolder("saved_f201_a"), ioDispatcher = dispatcher)
            val savedFile = store.save(file).getOrThrow()
            val controller = SavedTapPagerController(
                items = listOf(savedFile),
                initialIndex = 0,
                store = store,
                exporter = exporter,
                haptics = RecordingHapticsEngine(),
                exportScope = appScope,
            )

            // Launch export, then immediately cancel Compose's scope (simulating immediate sheet dismissal).
            val exportJob = controller.launchExportToPhotos(savedFile, fallbackScope = composeScope)
            composeScope.cancel()
            runCurrent()
            exportStarted.await()

            exportRelease.complete(Unit)
            exportJob.join()

            assertTrue("Export must complete independently of Compose scope cancellation", exportCompleted.get())
            assertEquals(SavedTapExportState.EXPORTED, controller.uiState.value.exportState(savedFile))
        } finally {
            composeScope.cancel()
            appScope.cancel()
        }
    }

    @Test
    fun f201_confirmRemoveWaitsForExportSourceCaptureBeforeUnlinkingFile() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val src = tempFolder.newFile("tap_race.mp4").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
            val store = SavedTapStore(tempFolder.newFolder("saved_f201_b"), ioDispatcher = dispatcher)
            val savedFile = store.save(src).getOrThrow()
            assertTrue(savedFile.exists())

            val captureAllowed = CompletableDeferred<Unit>()
            val publishRelease = CompletableDeferred<Unit>()
            var fileExistedAtCaptureTime = false
            var exportFinished = false

            val exporter = object : SavedTapMediaExporter {
                override suspend fun exportToPhotos(file: File): Result<Unit> = Result.success(Unit)

                override suspend fun exportToPhotos(
                    file: File,
                    onSourceCaptured: () -> Unit,
                ): Result<Unit> {
                    captureAllowed.await()
                    fileExistedAtCaptureTime = file.exists() && file.readBytes().contentEquals(byteArrayOf(9, 8, 7, 6))
                    onSourceCaptured()
                    publishRelease.await()
                    exportFinished = true
                    return Result.success(Unit)
                }
            }

            val controller = SavedTapPagerController(
                items = listOf(savedFile),
                initialIndex = 0,
                store = store,
                exporter = exporter,
                haptics = RecordingHapticsEngine(),
                exportScope = appScope,
            )

            // Start export, then immediately request and confirm removal before snapshot finishes!
            val exportJob = controller.launchExportToPhotos(savedFile, fallbackScope = appScope)
            controller.requestRemove(savedFile)
            val removeJob = launch { controller.confirmRemove() }
            runCurrent()

            // Source file MUST STILL EXIST until export finishes capturing its bytes/snapshot!
            assertTrue("Saved tap must not be unlinked before export captures source", savedFile.exists())

            // Allow export to capture source -> confirmRemove can now proceed while MediaStore publish continues!
            captureAllowed.complete(Unit)
            runCurrent()
            removeJob.join()
            assertTrue("Export must observe intact source file at capture time", fileExistedAtCaptureTime)
            assertFalse("File is unlinked after source snapshot completes", savedFile.exists())

            // Export finishes publishing cleanly even though source file is already unlinked.
            publishRelease.complete(Unit)
            exportJob.join()
            assertTrue(exportFinished)
        } finally {
            appScope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // F225: Confirmed batch deletion survives ViewModel scope cancellation when
    // backed by container deletionScope
    // -------------------------------------------------------------------------

    @Test
    fun f225_confirmedBatchDeletionCompletesOnDeletionScopeEvenIfViewModelScopeCancels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val viewModelScope = CoroutineScope(SupervisorJob() + dispatcher)
        val containerDeletionScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val file1 = tempFolder.newFile("batch_1.jpg").apply { writeText("one") }
            val file2 = tempFolder.newFile("batch_2.jpg").apply { writeText("two") }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val deleted = mutableListOf<File>()

            val repo = object : SavedTapRepository {
                override suspend fun save(source: File): Result<File> = Result.success(source)
                override suspend fun contains(source: File): Boolean = source !in deleted
                override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
                override suspend fun removeAll(sources: List<File>): Result<Unit> {
                    started.complete(Unit)
                    gate.await()
                    deleted += sources
                    return Result.success(Unit)
                }

                override suspend fun listItems(): Result<List<File>> =
                    Result.success(listOf(file1, file2).filterNot { it in deleted })
            }

            val vm = SavedTapsViewModel(
                store = repo,
                haptics = RecordingHapticsEngine(),
                customScope = viewModelScope,
                deletionScope = containerDeletionScope,
            )
            vm.reloadTaps()
            vm.enterEditMode()
            vm.toggleSelectAll()
            vm.requestDeleteSelected()
            vm.confirmDelete()
            runCurrent()
            started.await()

            // Simulate route pop / sheet dismissal cancelling ViewModel scope mid-delete!
            viewModelScope.cancel()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals("Confirmed deletion must still complete on containerDeletionScope", listOf(file1, file2), deleted)
            assertFalse("ViewModel must reset isDeleting cleanly on cancellation", vm.uiState.value.isDeleting)
        } finally {
            viewModelScope.cancel()
            containerDeletionScope.cancel()
        }
    }
}
