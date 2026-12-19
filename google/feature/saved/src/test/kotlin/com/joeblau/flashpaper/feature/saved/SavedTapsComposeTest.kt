package com.joeblau.flashpaper.feature.saved

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTapRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/** Compose-level regressions for issue #107 (C0568, C0571). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavedTapsComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pagerScreenReusedForANewSession_opensAtTheNewSessionsInitialPage() {
        val items = (5 downTo 0).map { File("000$it.jpg") }
        val loader = RecordingPreviewLoader()
        val haptics = RecordingHapticsEngine()
        val repo = object : SavedTapRepository {
            override suspend fun save(source: File): Result<File> = Result.success(source)
            override suspend fun contains(source: File): Boolean = source in items
            override suspend fun remove(source: File): Result<Unit> = Result.success(Unit)
            override suspend fun removeAll(sources: List<File>): Result<Unit> = Result.success(Unit)
            override suspend fun listItems(): Result<List<File>> = Result.success(items)
        }
        var session by mutableStateOf(SavedTapsPagerSession(items, initialIndex = 4))

        compose.setContent {
            SavedTapPagerScreen(
                items = session.items,
                initialIndex = session.initialIndex,
                store = repo,
                haptics = haptics,
                onDismiss = {},
                previewLoader = loader,
                mediaExporter = NoOpExporter,
            )
        }
        compose.waitForIdle()
        assertTrue(items[4] in loader.loadedPhotos)
        assertFalse(items[0] in loader.loadedPhotos)

        // A second card is opened while the same pager composable is still on screen (as it is
        // during AnimatedVisibility's exit). It must open at its own card, not the old page.
        loader.loadedPhotos.clear()
        haptics.clear()
        compose.runOnIdle { session = SavedTapsPagerSession(items, initialIndex = 0) }
        compose.waitForIdle()

        assertTrue(
            "new session must show its requested card; loaded=${loader.loadedPhotos}",
            items[0] in loader.loadedPhotos,
        )
        assertFalse(items[4] in loader.loadedPhotos)
        // A stale page would be fed back into the new controller as a page turn.
        assertFalse(HapticCue.SELECTION in haptics.playedCues)
    }

    @Test
    fun savedTapsRoute_listAndPagerUseTheSameStoreAfterTheStoreChanges() {
        val aliceStore = storeWith("alice", "0001-alice.jpg")
        val bobStore = storeWith("bob", "0003-bob.jpg", "0002-bob.jpg")
        var store by mutableStateOf<SavedTapRepository>(aliceStore)

        compose.setContent {
            SavedTapsRoute(
                store = store,
                haptics = RecordingHapticsEngine(),
                onNavigateBack = {},
                previewLoader = RecordingPreviewLoader(),
                mediaExporter = NoOpExporter,
            )
        }
        compose.waitUntil(5_000) { photoCards().fetchSemanticsNodes().size == 1 }

        // Account store changes while the route's back-stack entry stays alive.
        compose.runOnIdle { store = bobStore }
        compose.waitUntil(5_000) { photoCards().fetchSemanticsNodes().size == 2 }

        // Remove through the integrated pager; the list must reflect it from the same store.
        photoCards().onFirst().performClick()
        compose.waitUntil(5_000) {
            removeButtons().fetchSemanticsNodes().isNotEmpty()
        }
        val removeCount = removeButtons().fetchSemanticsNodes().size
        (0 until removeCount).map { removeButtons()[it] }.first { it.isDisplayed() }.performClick()
        compose.onNode(hasText("Remove") and hasClickAction()).performClick()

        compose.waitUntil(5_000) {
            removeButtons().fetchSemanticsNodes().isEmpty() &&
                photoCards().fetchSemanticsNodes().size == 1
        }
        assertEquals(1, bobStore.directory.listFiles { f -> !f.isHidden }!!.size)
        assertEquals(listOf("0001-alice.jpg"), aliceStore.directory.listFiles { f -> !f.isHidden }!!.map { it.name })
    }

    private fun photoCards(): SemanticsNodeInteractionCollection =
        compose.onAllNodes(hasContentDescription("Photo") and hasClickAction())

    private fun removeButtons(): SemanticsNodeInteractionCollection =
        compose.onAllNodes(hasContentDescription("Remove from Saved Taps"))

    private fun storeWith(account: String, vararg names: String): SavedTapStore {
        val dir = tempFolder.newFolder("saved_$account")
        names.forEach { File(dir, it).writeText(it) }
        return SavedTapStore(directory = dir)
    }

    private class RecordingPreviewLoader : SavedTapPreviewLoader {
        val loadedPhotos: MutableSet<File> = Collections.synchronizedSet(LinkedHashSet())

        override suspend fun loadCardPreview(file: File): SavedTapPreview = SavedTapPreview()
        override suspend fun loadPlaybackMetadata(file: File): PlaybackMetadata =
            PlaybackMetadata(capturedAtEpochMs = 0L)

        override suspend fun loadFullPhoto(file: File): Bitmap? {
            loadedPhotos += file
            return null
        }
    }

    private object NoOpExporter : SavedTapMediaExporter {
        override suspend fun exportToPhotos(file: File): Result<Unit> = Result.success(Unit)
    }
}
