package com.joeblau.flashpaper

import android.system.Os
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.fx.BurnChoreography
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.feature.messages.FlashIncomingIntentRouter
import com.joeblau.flashpaper.feature.messages.FlashIncomingRoute
import com.joeblau.flashpaper.feature.messages.FlashMessagesActivity
import com.joeblau.flashpaper.feature.messages.PickerMediaFilter
import com.joeblau.flashpaper.feature.saved.SavedTapMedia
import com.joeblau.flashpaper.feature.saved.SavedTapStore
import com.joeblau.flashpaper.feature.saved.SavedTapsTab
import com.joeblau.flashpaper.feature.saved.SavedTapsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * On-device / emulator Android instrumentation suite covering:
 * 1. MainActivity cold launch, launch burn reveal, Onboarding ("Your friends,\none tap away."),
 *    and demo/offline Google Sign-In transition.
 * 2. Standalone zero-auth FlashMessagesActivity companion launch without touching Google Sign-In
 *    or Cloud repositories.
 * 3. SavedTapStore POSIX Os.link hard-linking under context.noBackupFilesDir and SavedTapsViewModel
 *    tab-scoped Edit Mode selection, Done reset, and batch deletion (#77).
 */
@RunWith(AndroidJUnit4::class)
class FlashpaperInstrumentedTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityLaunchesAndCompletesOnboardingToCamera() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val app = targetContext.applicationContext as FlashpaperApplication
        val launchStartMs = System.currentTimeMillis()

        try {
            // Wait for FlashpaperLaunchBurnOverlay (1.26s animation / 1.65s hard safety deadline)
            // to finish and reveal Step 1 of Onboarding underneath.
            composeTestRule.waitUntil(timeoutMillis = 10_000L) {
                composeTestRule
                    .onAllNodesWithText("Your friends,\none tap away.")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // Ensure the full launch burn safety deadline has elapsed so the burn overlay is
            // completely detached and never intercepts the primary CTA tap.
            val elapsedMs = System.currentTimeMillis() - launchStartMs
            val remainingBurnMs = (BurnChoreography.LAUNCH_SAFETY_DEADLINE_MS + 250L) - elapsedMs
            if (remainingBurnMs > 0L) {
                Thread.sleep(remainingBurnMs)
            }
            composeTestRule.waitForIdle()

            composeTestRule
                .onNodeWithText("Your friends,\none tap away.")
                .assertIsDisplayed()

            val continueButton = composeTestRule.onNodeWithText("Continue with Google")
            runCatching { continueButton.performScrollTo() }
            continueButton.assertIsDisplayed()
            continueButton.performClick()

            // Wait for demo/offline sign-in to complete (or for the explicit demo fallback button
            // if Credential Manager is unavailable on a Play-less emulator).
            composeTestRule.waitUntil(timeoutMillis = 10_000L) {
                app.container.cloud.authRepository.authState.value is AuthState.SignedIn ||
                    hasNodeWithText("Your profile") ||
                    hasNodeWithText("Continue in Demo Mode") ||
                    hasNodeWithText("See it.\nSnap it.")
            }

            if (app.container.cloud.authRepository.authState.value !is AuthState.SignedIn &&
                hasNodeWithText("Continue in Demo Mode")
            ) {
                val demoButton = composeTestRule.onNodeWithText("Continue in Demo Mode")
                runCatching { demoButton.performScrollTo() }
                demoButton.performClick()

                composeTestRule.waitUntil(timeoutMillis = 10_000L) {
                    app.container.cloud.authRepository.authState.value is AuthState.SignedIn ||
                        hasNodeWithText("Your profile") ||
                        hasNodeWithText("See it.\nSnap it.")
                }
            }

            assertTrue(
                "Expected SignedIn auth state after onboarding sign-in tap, was ${app.container.cloud.authRepository.authState.value}",
                app.container.cloud.authRepository.authState.value is AuthState.SignedIn,
            )

            // Wait for Compose to reflect the post-sign-in transition: either inline Profile Setup
            // sheet opens ("Your profile") or Onboarding has already advanced past Step 1.
            composeTestRule.waitUntil(timeoutMillis = 10_000L) {
                hasNodeWithText("Your profile") ||
                    !hasNodeWithText("Your friends,\none tap away.")
            }

            // If inline Profile Setup sheet appeared after Step 1 sign-in, dismiss via "Not Now"
            // to advance cleanly into the next onboarding step or Camera.
            if (hasNodeWithText("Your profile") && hasNodeWithText("Not Now")) {
                val notNow = composeTestRule.onNodeWithText("Not Now")
                runCatching { notNow.performScrollTo() }
                notNow.performClick()
                composeTestRule.waitUntil(timeoutMillis = 8_000L) {
                    !hasNodeWithText("Your profile")
                }
            }

            // Verify MainActivity remained alive with zero crash and transitioned past Step 1.
            composeTestRule.waitUntil(timeoutMillis = 8_000L) {
                !hasNodeWithText("Your friends,\none tap away.")
            }
            assertFalse("MainActivity must not finish after sign-in", composeTestRule.activity.isFinishing)
            assertFalse("MainActivity must not crash/destroy after sign-in", composeTestRule.activity.isDestroyed)
        } finally {
            // Restore clean logged-out onboarding state for deterministic repeated emulator runs.
            runBlocking {
                runCatching { app.container.cloud.preferencesRepository.setOnboardingCompleted(false) }
                runCatching { app.container.cloud.authRepository.signOut() }
            }
        }
    }

    @Test
    fun messagesCompanionLaunchesWithoutAuthentication() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val app = targetContext.applicationContext as FlashpaperApplication

        // Explicitly guarantee no user is signed in before launching FlashMessagesActivity.
        runBlocking {
            app.container.cloud.authRepository.signOut()
        }
        assertEquals(AuthState.SignedOut, app.container.cloud.authRepository.authState.value)

        // Verify companion intent routing helpers do not require authentication.
        val pickerIntent = FlashMessagesActivity.createPickerIntent(targetContext, "image/*")
        assertEquals(
            FlashIncomingRoute.AttachmentPicker(filter = PickerMediaFilter.PHOTO_ONLY),
            FlashIncomingIntentRouter.resolve(pickerIntent),
        )
        val composeIntent = FlashMessagesActivity.createComposeIntent(targetContext, "thread-zero-auth")
        assertEquals(
            FlashIncomingRoute.DirectCompose(threadKey = "thread-zero-auth"),
            FlashIncomingIntentRouter.resolve(composeIntent),
        )

        ActivityScenario.launch(FlashMessagesActivity::class.java).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            scenario.onActivity { activity ->
                assertFalse("FlashMessagesActivity must remain active", activity.isFinishing)
                assertFalse("FlashMessagesActivity must not destroy on launch", activity.isDestroyed)
            }

            // MessagesCompanionScreen renders either the permission/startup welcome panel
            // ("Create a flash") or the live shutter control ("Take a photo" /
            // "Tap for photo · Hold for video") completely standalone.
            composeTestRule.waitUntil(timeoutMillis = 10_000L) {
                hasNodeWithText("Create a flash") ||
                    hasNodeWithText("Tap for photo · Hold for video") ||
                    hasNodeWithContentDescription("Take a photo")
            }

            // Launching the standalone companion MUST NEVER touch Google Sign-In or Cloud auth state.
            assertEquals(AuthState.SignedOut, app.container.cloud.authRepository.authState.value)
        }
    }

    @Test
    fun savedTapsStoreAndEditModeOnDevice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val noBackupDir = context.noBackupFilesDir
        assertNotNull("Android context.noBackupFilesDir must be available on API 29+", noBackupDir)

        val accountUid = "instrumented_saved_${UUID.randomUUID()}"
        val store = SavedTapStore.forAccount(
            context = context,
            accountUid = accountUid,
            ioDispatcher = Dispatchers.IO,
        )
        assertTrue(
            "SavedTapStore must store account archive under noBackupFilesDir",
            store.directory.absolutePath.startsWith(noBackupDir.absolutePath),
        )

        val ephemeralInboxDir = File(noBackupDir, "ephemeral_inbox_${UUID.randomUUID()}").apply {
            assertTrue(mkdirs() || isDirectory)
        }
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val videoBytes = ByteArray(16 * 1024) { index -> ((index * 31) and 0xFF).toByte() }
            val photo1Bytes = "instrumented-photo-1-payload".toByteArray()
            val photo2Bytes = "instrumented-photo-2-payload".toByteArray()

            val inboxVideo = File(ephemeralInboxDir, "20261213_0001.mp4").apply { writeBytes(videoBytes) }
            val inboxPhoto1 = File(ephemeralInboxDir, "20261213_0002.jpg").apply { writeBytes(photo1Bytes) }
            val inboxPhoto2 = File(ephemeralInboxDir, "20261213_0003.jpg").apply { writeBytes(photo2Bytes) }

            val savedVideo = store.save(inboxVideo).getOrThrow()
            val savedPhoto1 = store.save(inboxPhoto1).getOrThrow()
            val savedPhoto2 = store.save(inboxPhoto2).getOrThrow()

            // Verify .nomedia marker keeps private saved taps out of Android MediaStore scans.
            assertTrue(File(store.directory, SavedTapStore.NOMEDIA_FILENAME).exists())

            // Verify POSIX Os.link hard-link when SELinux allows link(), or verified atomic-copy fallback on API 30+ SELinux.
            val srcStat = Os.stat(inboxVideo.absolutePath)
            val savedStat = Os.stat(savedVideo.absolutePath)
            assertEquals("Saved copy must stay on same filesystem device", srcStat.st_dev, savedStat.st_dev)
            if (srcStat.st_ino == savedStat.st_ino) {
                assertTrue("Hard-linked inode link count must be >= 2, was ${savedStat.st_nlink}", savedStat.st_nlink >= 2L)
            } else {
                assertEquals("Atomic copy fallback must preserve exact file size", srcStat.st_size, savedStat.st_size)
                assertArrayEquals(videoBytes, savedVideo.readBytes())
            }

            // Deleting the ephemeral inbox copy must preserve the saved video intact.
            assertTrue(inboxVideo.delete())
            assertFalse(inboxVideo.exists())
            assertTrue(savedVideo.exists())
            assertEquals(1L, Os.stat(savedVideo.absolutePath).st_nlink)
            assertArrayEquals(videoBytes, savedVideo.readBytes())

            // Verify SavedTapsViewModel Edit Mode (#77): tab-scoped selection, Done reset & batch delete.
            val haptics = RecordingHapticsEngine()
            val viewModel = SavedTapsViewModel(store = store, haptics = haptics, customScope = vmScope)
            viewModel.reloadTaps()

            assertTrue(viewModel.uiState.value.showSegmentedToggle)
            assertTrue(viewModel.uiState.value.showEditButton)
            assertEquals(SavedTapsTab.VIDEOS, viewModel.uiState.value.selectedTab)
            assertEquals(1, viewModel.uiState.value.videos.size)
            assertEquals(2, viewModel.uiState.value.photos.size)

            // Switch to Photos tab and enter Edit Mode.
            viewModel.selectTab(SavedTapsTab.PHOTOS)
            assertEquals(SavedTapsTab.PHOTOS, viewModel.uiState.value.selectedTab)
            assertTrue(viewModel.canShowContextMenu(savedPhoto1))

            viewModel.enterEditMode()
            assertTrue(viewModel.uiState.value.isEditing)
            assertFalse(viewModel.uiState.value.showSegmentedToggle)
            assertTrue(viewModel.uiState.value.showBottomToolbar)
            assertFalse(viewModel.canShowContextMenu(savedPhoto1))
            assertFalse(viewModel.uiState.value.isDeleteButtonEnabled)
            assertEquals("Select Photos", viewModel.uiState.value.headerTitle)
            assertEquals("Done", viewModel.uiState.value.editButtonLabel)

            // Hidden tab video MUST NOT be selectable while Photos tab is open.
            viewModel.toggleSelection(savedVideo)
            assertEquals(0, viewModel.uiState.value.selectedCount)

            // Tap photo in Edit Mode selects it without opening full-screen pager.
            viewModel.onCardClick(savedPhoto1)
            assertNull(viewModel.uiState.value.activePager)
            assertEquals(1, viewModel.uiState.value.selectedCount)
            assertEquals("1 Selected", viewModel.uiState.value.headerTitle)
            assertTrue(viewModel.uiState.value.isDeleteButtonEnabled)

            // Select All selects ONLY the 2 visible photos.
            viewModel.toggleSelectAll()
            assertEquals(2, viewModel.uiState.value.selectedCount)
            assertEquals("2 Selected", viewModel.uiState.value.headerTitle)
            assertEquals("Deselect All", viewModel.uiState.value.selectAllButtonLabel)
            assertTrue(viewModel.uiState.value.selectedFiles.none { SavedTapMedia.isVideo(it) })

            // Tap Done (exitEditMode) resets selection and restores segmented toggle without deleting.
            viewModel.exitEditMode()
            assertFalse(viewModel.uiState.value.isEditing)
            assertEquals(0, viewModel.uiState.value.selectedCount)
            assertFalse(viewModel.uiState.value.showBottomToolbar)
            assertTrue(viewModel.uiState.value.showSegmentedToggle)
            assertEquals("Saved Taps", viewModel.uiState.value.headerTitle)
            assertEquals(3, store.listItems().getOrThrow().size)

            // Re-enter Edit Mode and confirm batch deletion of both photos.
            haptics.clear()
            viewModel.enterEditMode()
            viewModel.toggleSelectAll()
            viewModel.requestDeleteSelected()
            val pendingDelete = viewModel.uiState.value.pendingDelete
            assertNotNull(pendingDelete)
            assertEquals("Delete 2 Saved Taps?", pendingDelete!!.title)
            assertEquals(
                "Only saved copies in Flashpaper on this device will be deleted. Anything in Photos stays there.",
                pendingDelete.message,
            )
            assertTrue(HapticCue.WARNING in haptics.playedCues)

            viewModel.confirmDelete().join()
            assertFalse(viewModel.uiState.value.isEditing)
            assertFalse(viewModel.uiState.value.isDeleting)
            assertFalse(viewModel.uiState.value.showSegmentedToggle)
            assertEquals(SavedTapsTab.VIDEOS, viewModel.uiState.value.selectedTab)
            assertEquals(1, viewModel.uiState.value.visibleItems.size)
            assertEquals(HapticCue.SUCCESS, haptics.lastCue)

            // Deleted gallery photos are unlinked while original source files & archived video stay intact.
            assertFalse(savedPhoto1.exists())
            assertFalse(savedPhoto2.exists())
            assertTrue(inboxPhoto1.exists())
            assertTrue(inboxPhoto2.exists())
            assertArrayEquals(photo1Bytes, inboxPhoto1.readBytes())
            assertArrayEquals(photo2Bytes, inboxPhoto2.readBytes())
            assertTrue(savedVideo.exists())
            assertArrayEquals(videoBytes, savedVideo.readBytes())

            // Delete final saved video -> gallery empty & Edit button hidden.
            viewModel.deleteTaps(listOf(savedVideo))
            assertTrue(store.listItems().getOrThrow().isEmpty())
            assertTrue(viewModel.uiState.value.isEmpty)
            assertFalse(viewModel.uiState.value.showEditButton)
        } finally {
            vmScope.cancel()
            store.directory.deleteRecursively()
            ephemeralInboxDir.deleteRecursively()
        }
    }

    private fun hasNodeWithText(text: String): Boolean =
        composeTestRule
            .onAllNodesWithText(text)
            .fetchSemanticsNodes()
            .isNotEmpty()

    private fun hasNodeWithContentDescription(description: String): Boolean =
        composeTestRule
            .onAllNodesWithContentDescription(description)
            .fetchSemanticsNodes()
            .isNotEmpty()
}
