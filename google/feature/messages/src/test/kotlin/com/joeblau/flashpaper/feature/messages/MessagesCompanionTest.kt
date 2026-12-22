package com.joeblau.flashpaper.feature.messages

import android.content.Intent
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.TextOverlayState
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class MessagesCompanionTest {

    // MARK: - 1. FlashMessageLink Format v1 Encode / Parse / Validation

    @Test
    fun flashMessageLinkEncodesAndParsesAndroidAppLinkV1() {
        val id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val encoded = FlashMessageLink.encodeAppLink(id)

        assertEquals("https://flashpaper.joeblau.com/flash/v1/123e4567-e89b-12d3-a456-426614174000", encoded)

        val parsed = FlashMessageLink.parse(encoded)
        assertNotNull(parsed)
        assertEquals(id, parsed!!.id)
        assertEquals(1, parsed.version)
        assertEquals(FlashLinkFormat.ANDROID_APP_LINK, parsed.format)
        assertTrue(parsed.shouldExpire)
        assertEquals(id, FlashMessageLink.identifier(encoded))
        assertTrue(FlashMessageLink.isValid(encoded))
    }

    @Test
    fun flashMessageLinkEncodesAndParsesCustomSchemeV1() {
        val id = UUID.randomUUID()
        val encoded = FlashMessageLink.encodeCustomScheme(id)

        assertEquals("flashpaper://flash?v=1&id=$id", encoded)

        val parsed = FlashMessageLink.parse(encoded)
        assertNotNull(parsed)
        assertEquals(id, parsed!!.id)
        assertEquals(1, parsed.version)
        assertEquals(FlashLinkFormat.CUSTOM_SCHEME, parsed.format)
        assertTrue(parsed.shouldExpire)
        assertEquals(FlashMessageLink.encodeAppLink(id), parsed.canonicalAppLink)

        // Parameter order reversed should still parse cleanly when strictly v=1 and id=<uuid>.
        val reversedOrder = FlashMessageLink.parse("flashpaper://flash?id=$id&v=1")
        assertNotNull(reversedOrder)
        assertEquals(id, reversedOrder!!.id)
    }

    @Test
    fun flashLinksSentByBuild33OnTheOldHostStillOpen() {
        val id = UUID.randomUUID()
        val parsed = FlashMessageLink.parse("https://flashpaper.app/flash/v1/$id")
        assertEquals(id, parsed?.id)
        assertEquals("https://flashpaper.joeblau.com/flash/v1/$id", parsed?.canonicalAppLink)
    }

    @Test
    fun flashMessageLinkEncodesAndParsesAppleCrossPlatformFragmentUrl() {
        val id = UUID.randomUUID()
        val appleUrl = FlashMessageLink.encodeAppleCanonicalLink(id)

        assertEquals("https://flashpaper.joeblau.com/#flash/1/${id.toString().uppercase(Locale.US)}", appleUrl)

        val parsed = FlashMessageLink.parse(appleUrl)
        assertNotNull(parsed)
        assertEquals(id, parsed!!.id)
        assertEquals(1, parsed.version)
        assertEquals(FlashLinkFormat.APPLE_CANONICAL_FRAGMENT, parsed.format)
        assertTrue(parsed.shouldExpire)
    }

    @Test
    fun flashMessageLinkRejectsUnexpectedHostsVersionsQueriesAndMalformedIds() {
        val validId = UUID.randomUUID().toString()
        val invalidUrls = listOf(
            null,
            "",
            "   ",
            "https://example.com/flash/v1/$validId",
            "https://example.com/#flash/1/$validId",
            "http://flashpaper.app/flash/v1/$validId", // Non-HTTPS rejected
            "file:///private/video.mov",
            "https://flashpaper.joeblau.com/flash/v2/$validId", // Unsupported version
            "https://flashpaper.joeblau.com/flash/v0/$validId",
            "https://flashpaper.joeblau.com/flash/v1/bad",
            "https://flashpaper.joeblau.com/flash/v1/1-2-3-4-5", // Non-36-char UUID rejected
            "https://flashpaper.joeblau.com/flash/v1/$validId/extra",
            "https://flashpaper.joeblau.com/flash/v1/$validId?caption=secret",
            "https://flashpaper.joeblau.com/flash/v1/$validId#fragment",
            "https://user@flashpaper.app/flash/v1/$validId",
            "https://flashpaper.joeblau.com:8443/flash/v1/$validId",
            "https://flashpaper.joeblau.com/#flash/1/bad",
            "https://flashpaper.joeblau.com/extra/#flash/1/$validId",
            "https://flashpaper.joeblau.com/#flash/2/$validId",
            "flashpaper://flash?v=2&id=$validId",
            "flashpaper://flash?v=1&id=not-a-uuid",
            "flashpaper://flash?v=1&id=$validId&uid=leaked_account",
            "flashpaper://other?v=1&id=$validId",
            "flashpaper://flash/path?v=1&id=$validId",
            " https://flashpaper.joeblau.com/flash/v1/$validId ",
        )

        for (candidate in invalidUrls) {
            assertNull("Expected rejection for: $candidate", FlashMessageLink.parse(candidate))
            assertNull("Expected null identifier for: $candidate", FlashMessageLink.identifier(candidate))
            assertFalse("Expected invalid for: $candidate", FlashMessageLink.isValid(candidate))
        }
    }

    @Test
    fun makePayloadProducesEphemeralPhotoAndVideoDescriptorsWithZeroAccountLeak() {
        val root = Files.createTempDirectory("flashpaper-payload-test").toFile()
        try {
            val draft = FlashDraftFiles.create(root)
            val id = UUID.randomUUID()

            val photoPayload = FlashMessageLink.makePayload(FlashMedia.Photo(draft.photoFile, draft), id = id)
            assertTrue(photoPayload.shouldExpire)
            assertEquals(1, photoPayload.version)
            assertEquals(id, photoPayload.id)
            assertEquals("Photo flash", photoPayload.summaryText)
            assertEquals("Photo flash · Tap to open", photoPayload.caption)
            assertEquals("Flashpaper photo. Tap to open or reply.", photoPayload.accessibilityLabel)
            assertEquals("image/jpeg", photoPayload.mimeType)
            assertEquals("https://flashpaper.joeblau.com/flash/v1/$id", photoPayload.linkUrl)
            assertFalse(photoPayload.linkUrl.contains(draft.photoFile.name))

            val secondPayload = FlashMessageLink.makePayload(FlashMedia.Photo(draft.photoFile, draft))
            assertNotEquals(id, secondPayload.id)

            val videoPayload = FlashMessageLink.makePayload(FlashMedia.Video(draft), id = id)
            assertTrue(videoPayload.shouldExpire)
            assertEquals("Video flash", videoPayload.summaryText)
            assertEquals("Video flash · Tap to open", videoPayload.caption)
            assertEquals("Flashpaper video. Tap to open or reply.", videoPayload.accessibilityLabel)
            assertEquals("video/mp4", videoPayload.mimeType)
            assertFalse(videoPayload.linkUrl.contains("capture.mp4"))
        } finally {
            root.deleteRecursively()
        }
    }

    // MARK: - 2. Incoming Intent & App Link Routing

    @Test
    fun incomingIntentRouterHandlesPickerAppLinksAndInvalidDestinations() {
        val photoPicker = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_GET_CONTENT,
            dataUriString = null,
            mimeType = "image/*",
        )
        assertEquals(FlashIncomingRoute.AttachmentPicker(PickerMediaFilter.PHOTO_ONLY), photoPicker)

        val videoPicker = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_PICK,
            dataUriString = null,
            mimeType = "video/mp4",
        )
        assertEquals(FlashIncomingRoute.AttachmentPicker(PickerMediaFilter.VIDEO_ONLY), videoPicker)

        val anyPicker = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_GET_CONTENT,
            dataUriString = null,
            mimeType = "*/*",
        )
        assertEquals(FlashIncomingRoute.AttachmentPicker(PickerMediaFilter.ALL), anyPicker)

        val id = UUID.randomUUID()
        val appLink = FlashMessageLink.encodeAppLink(id)
        val viewerRoute = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_VIEW,
            dataUriString = appLink,
            mimeType = "video/mp4",
            extraMediaUriString = "content://com.joeblau.flashpaper.messages.fileprovider/flashpaper_messages_drafts/a/capture.mp4",
        )
        assertTrue(viewerRoute is FlashIncomingRoute.OpenReceivedFlash)
        val open = viewerRoute as FlashIncomingRoute.OpenReceivedFlash
        assertEquals(id, open.link?.id)
        assertEquals(CaptureMediaType.VIDEO, open.mediaTypeHint)
        assertTrue(open.shouldExpire)
        assertNotNull(open.mediaUriString)

        for (sharedLink in listOf(
            FlashMessageLink.encodeCustomScheme(id),
            FlashMessageLink.encodeAppleCanonicalLink(id),
        )) {
            val route = FlashIncomingIntentRouter.resolve(
                action = Intent.ACTION_VIEW,
                dataUriString = sharedLink,
                mimeType = "video/mp4",
                extraMediaUriString = "content://com.joeblau.flashpaper.messages.fileprovider/flashpaper_messages_drafts/a/capture.mp4",
            )
            assertTrue(route is FlashIncomingRoute.OpenReceivedFlash)
            assertEquals(id, (route as FlashIncomingRoute.OpenReceivedFlash).link?.id)
        }

        // Spoofed/invalid remote URL falls back safely to DirectCompose with unavailable message.
        val invalidRoute = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_VIEW,
            dataUriString = "https://evil.example/flash/v1/$id",
            mimeType = null,
        )
        assertTrue(invalidRoute is FlashIncomingRoute.DirectCompose)
        assertEquals(
            FlashIncomingIntentRouter.UNAVAILABLE_MEDIA_MESSAGE,
            (invalidRoute as FlashIncomingRoute.DirectCompose).initialErrorMessage,
        )

        // Remote video URL is strictly rejected by FlashVideoValidator.
        assertFalse(FlashVideoValidator.isAllowedLocalVideoUri("https://example.com/video.mp4"))
        assertFalse(FlashVideoValidator.isAllowedLocalVideoUri("http://example.com/video.mp4"))
        assertFalse(FlashVideoValidator.isAllowedLocalVideoUri("file:///tmp/capture.mp4"))
        assertTrue(FlashVideoValidator.isAllowedLocalVideoUri("content://com.joeblau.flashpaper.messages.fileprovider/draft/1"))
    }

    // MARK: - 3. Song Placement Rule (TOP for Photo vs BOTTOM CENTER for Video)

    @Test
    fun songSitsAtTopEdgeOfPhotosAndBottomCenterOfVideos() {
        assertEquals(SongPlacementEdge.TOP_CENTER, FlashSongPlacement.edgeFor(CaptureMediaType.PHOTO))
        assertEquals(SongPlacementEdge.BOTTOM_CENTER, FlashSongPlacement.edgeFor(CaptureMediaType.VIDEO))
        assertFalse(FlashSongPlacement.isSongAtBottom(CaptureMediaType.PHOTO))
        assertTrue(FlashSongPlacement.isSongAtBottom(CaptureMediaType.VIDEO))

        val photoY = FlashSongPlacement.computeSongTopYPx(
            canvasHeightPx = 1000f,
            labelHeightPx = 40f,
            edgeInsetPx = 18f,
            mediaType = CaptureMediaType.PHOTO,
        )
        val videoY = FlashSongPlacement.computeSongTopYPx(
            canvasHeightPx = 1000f,
            labelHeightPx = 40f,
            edgeInsetPx = 18f,
            mediaType = CaptureMediaType.VIDEO,
        )
        // Mirrors Apple FlashMessageTests: photo song inside top 20%, video song inside bottom 20%.
        assertTrue(photoY + 40f < 1000f * 0.2f)
        assertTrue(videoY > 1000f * 0.8f)

        val formattedCandidate = FlashSongPlacement.formatCandidateSong("Signal Fire", "North")
        assertEquals("Signal Fire · North", formattedCandidate)
        assertEquals("♫  Signal Fire · North", FlashSongPlacement.formatSongOverlayText(formattedCandidate))

        var editor = FlashEditorDraftState().selectSong(formattedCandidate)
        assertEquals("♫  Signal Fire · North", editor.songOverlayText)
        assertEquals(SongPlacementEdge.TOP_CENTER, editor.songPreviewEdge)
        assertFalse(editor.isSongAtBottomInPreview)

        editor = editor.setRecordingVideo(true)
        assertEquals(SongPlacementEdge.BOTTOM_CENTER, editor.songPreviewEdge)
        assertTrue(editor.isSongAtBottomInPreview)

        editor = editor.setRecordingVideo(false)
        assertEquals(SongPlacementEdge.TOP_CENTER, editor.songPreviewEdge)
        assertFalse(editor.isSongAtBottomInPreview)
    }

    @Test
    fun flashMusicPanelRequiresExplicitOptInAndKeepsAttachedSongStable() {
        val noAccess = FlashMusicPanelUiState(selectedSong = null, hasMusicAccess = false, candidate = null)
        assertEquals("Allow Music Access", noAccess.actionButtonTitle)
        assertFalse(noAccess.showCandidateArtwork)

        val nothingPlaying = FlashMusicPanelUiState(selectedSong = null, hasMusicAccess = true, candidate = null)
        assertEquals("Refresh", nothingPlaying.actionButtonTitle)

        val playing = FlashMusicPanelUiState(
            selectedSong = null,
            hasMusicAccess = true,
            candidate = FlashMusicCandidate(title = "Signal Fire", artist = "North"),
        )
        assertEquals("Add Song Info", playing.actionButtonTitle)
        assertEquals("Signal Fire", playing.headlineText)
        assertEquals("North", playing.detailText)
        assertTrue(playing.showCandidateArtwork)

        // Once explicitly attached, background track changes NEVER alter the attached label.
        val attached = FlashMusicPanelUiState(
            selectedSong = "Signal Fire · North",
            hasMusicAccess = true,
            candidate = FlashMusicCandidate(title = "Different Track", artist = "Other Artist"),
        )
        assertEquals("Signal Fire · North", attached.headlineText)
        assertEquals("Title and artist will appear on your flash.", attached.detailText)
        assertEquals("Remove Song", attached.actionButtonTitle)
        assertFalse(attached.showCandidateArtwork)
    }

    // MARK: - 4. 36sp Caption Override & 4-Line Cap

    @Test
    fun messagesEditorEnforces36SpCaptionOverrideAndFourLineLimit() {
        var editor = FlashEditorDraftState()
        assertEquals(TextOverlayState.MESSAGES_FONT_SIZE_SP, editor.editState.text.fontSizeSp)
        assertEquals(36f, editor.editState.text.fontSizeSp)
        assertNotEquals(TextOverlayState.CAMERA_FONT_SIZE_SP, editor.editState.text.fontSizeSp)

        editor = editor.updateCaption("Line 1\nLine 2\nLine 3\nLine 4")
        assertEquals("Line 1\nLine 2\nLine 3\nLine 4", editor.editState.text.text)
        assertEquals(36f, editor.editState.text.fontSizeSp)

        // 5th line is rejected (max 4 lines, mirroring FlashEditor.swift:196).
        val rejected = editor.updateCaption("Line 1\nLine 2\nLine 3\nLine 4\nLine 5")
        assertEquals("Line 1\nLine 2\nLine 3\nLine 4", rejected.editState.text.text)

        // Transforms, clear, and full reset preserve the 36sp Messages override.
        val transformed = editor.updateCaptionTransform(0.1f, -0.05f, 1.25f, 15f)
        assertEquals(36f, transformed.editState.text.fontSizeSp)

        val cleared = transformed.clearDrawingAndCaption()
        assertEquals("", cleared.editState.text.text)
        assertEquals(36f, cleared.editState.text.fontSizeSp)

        val reset = transformed.selectSong("Song · Artist").reset()
        assertEquals("", reset.editState.text.text)
        assertNull(reset.selectedSong)
        assertEquals(36f, reset.editState.text.fontSizeSp)
        assertFalse(reset.hasAnyEdits)
    }

    @Test
    fun messagesEditorRejectsCaptionsUsingRenderedLineCount() {
        val editor = FlashEditorDraftState().updateCaption("Keep this caption", renderedLineCount = 4)
        assertEquals("Keep this caption", editor.editState.text.text)

        val wrappedTooFar = editor.updateCaption(
            proposed = "One logical line that wraps beyond the badge-safe area",
            renderedLineCount = 5,
        )
        assertEquals(editor, wrappedTooFar)

        val sameLengthButWider = editor.updateCaption(
            proposed = "Keep this CAPTION",
            renderedLineCount = 5,
        )
        assertEquals(editor, sameLengthButWider)
    }

    // MARK: - 5. 10-Second Playback Cap & Received Flash Viewer Lifecycle

    @Test
    fun receivedVideoViewerStartsPausedWith10sCapAndFlashBackReplyFlow() {
        val haptics = RecordingHapticsEngine()
        var dismissed = false
        val coordinator = MessagesCompanionCoordinator(
            haptics = haptics,
            initialStyle = FlashPresentationStyle.COMPACT,
            onDismissHost = { dismissed = true },
        )

        val thread = FlashThread(local = UUID.randomUUID())
        val messageId = UUID.randomUUID()
        val link = FlashMessageLink.encodeAppLink(messageId)

        coordinator.willBecomeActive(
            thread = thread,
            presentationStyle = FlashPresentationStyle.COMPACT,
            selectedMessageLink = link,
            selectedMediaUri = "content://flashpaper.test/received.mp4",
            selectedMediaType = CaptureMediaType.VIDEO,
            isPendingMessage = false,
            isSelectedMediaReadable = true,
        )

        val state = coordinator.uiState.value
        assertTrue(state.isExpanded) // Auto-expanded from compact
        val viewer = state.viewer
        assertNotNull(viewer)
        assertTrue(viewer!!.isVideo)
        assertTrue(viewer.shouldExpire)
        assertFalse(viewer.isPlaying) // Starts PAUSED (never autoplays)
        assertEquals("Play video", viewer.playPauseAccessibilityLabel)
        assertEquals(Constants.MAX_VIDEO_DURATION_MS, viewer.maxPlaybackDurationMs)
        assertEquals(10_000L, viewer.maxPlaybackDurationMs)

        // Toggle Play -> Pause -> Ended
        coordinator.toggleViewerPlayback()
        assertTrue(coordinator.uiState.value.viewer!!.isPlaying)
        assertEquals("Pause video", coordinator.uiState.value.viewer!!.playPauseAccessibilityLabel)
        assertEquals(HapticCue.TAP, haptics.lastCue)

        coordinator.onViewerPlaybackEnded()
        assertFalse(coordinator.uiState.value.viewer!!.isPlaying)
        assertEquals("Play video", coordinator.uiState.value.viewer!!.playPauseAccessibilityLabel)

        // Flash back immediately closes viewer and starts companion camera for reply
        coordinator.onViewerFlashBack()
        assertNull(coordinator.uiState.value.viewer)
        assertTrue(coordinator.uiState.value.cameraSessionActive)
        assertFalse(dismissed)
        assertEquals(2, haptics.countOf(HapticCue.TAP))
    }

    @Test
    fun unavailableReceivedMediaFallsBackToNewFlashAndErrorAlert() {
        val haptics = RecordingHapticsEngine()
        val coordinator = MessagesCompanionCoordinator(haptics = haptics)
        val thread = FlashThread(local = UUID.randomUUID())
        val link = FlashMessageLink.encodeAppLink()

        coordinator.willBecomeActive(
            thread = thread,
            presentationStyle = FlashPresentationStyle.COMPACT,
            selectedMessageLink = link,
            selectedMediaUri = null,
            selectedMediaType = CaptureMediaType.VIDEO,
            isPendingMessage = false,
            isSelectedMediaReadable = false,
        )

        val state = coordinator.uiState.value
        assertNull(state.viewer)
        assertTrue(state.cameraSessionActive)
        assertTrue(state.alert is FlashAlertState.Message)
        assertEquals(
            FlashIncomingIntentRouter.UNAVAILABLE_MEDIA_MESSAGE,
            (state.alert as FlashAlertState.Message).body,
        )
        assertEquals(HapticCue.ERROR, haptics.lastCue)
    }

    // MARK: - 6. Zero-Auth Lifecycle, Presentation Expansion & Preview Recovery (Apple 12-Case Parity)

    @Test
    fun interruptedPreviewRecoversWithoutReopeningMessages() {
        val coordinator = MessagesCompanionCoordinator()
        val gen = coordinator.startCamera(hasCameraHardware = true, hasCameraPermission = true)
        assertNotNull(gen)

        // Initially hidden with loading message
        assertFalse(coordinator.uiState.value.isShutterVisible)
        assertFalse(coordinator.uiState.value.isResizeButtonVisible)
        assertEquals(
            "Starting Camera…",
            (coordinator.uiState.value.welcomeState as CameraWelcomeState.Visible).actionLabel,
        )

        // 3s startup timeout transitions to "Try Camera Again" while still listening
        coordinator.onCameraStartupTimeout(gen)
        assertEquals(
            "Try Camera Again",
            (coordinator.uiState.value.welcomeState as CameraWelcomeState.Visible).actionLabel,
        )

        // Preview comes online -> shutter & resize visible
        coordinator.onPreviewAvailabilityChanged(true, gen)
        assertTrue(coordinator.uiState.value.isShutterVisible)
        assertTrue(coordinator.uiState.value.isResizeButtonVisible)
        assertEquals(CameraWelcomeState.Hidden, coordinator.uiState.value.welcomeState)

        // Preview drops mid-press -> cancels press and hides shutter
        assertTrue(coordinator.onShutterPressed())
        coordinator.onPreviewAvailabilityChanged(false, gen)
        assertFalse(coordinator.uiState.value.isShutterPressed)
        assertFalse(coordinator.uiState.value.isShutterVisible)

        // Stopping camera ignores subsequent stale availability events
        coordinator.stopCamera()
        coordinator.onPreviewAvailabilityChanged(true, gen)
        assertFalse(coordinator.uiState.value.isShutterVisible)
    }

    @Test
    fun sizeControlFollowsHostAndNeverReExpandsAfterExplicitCollapse() {
        val haptics = RecordingHapticsEngine()
        val coordinator = MessagesCompanionCoordinator(
            haptics = haptics,
            initialStyle = FlashPresentationStyle.COMPACT,
        )
        val thread = FlashThread(local = UUID.randomUUID())

        coordinator.willBecomeActive(thread, FlashPresentationStyle.COMPACT)
        coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)
        coordinator.onPreviewAvailabilityChanged(true)

        assertTrue(coordinator.uiState.value.isExpanded)
        assertEquals(1, coordinator.expansionRequestCount)
        assertEquals("Collapse camera", coordinator.uiState.value.resizeButtonAccessibilityLabel)

        // Collapse via resize button
        coordinator.togglePresentationSize()
        assertFalse(coordinator.uiState.value.isExpanded)
        assertEquals("Expand camera", coordinator.uiState.value.resizeButtonAccessibilityLabel)
        assertEquals(HapticCue.TAP, haptics.lastCue)

        // Re-activating same thread does NOT re-expand
        coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)
        assertFalse(coordinator.uiState.value.isExpanded)
        assertEquals(1, coordinator.expansionRequestCount)

        // Expanding again via resize button works
        coordinator.togglePresentationSize()
        assertTrue(coordinator.uiState.value.isExpanded)
        assertEquals("Collapse camera", coordinator.uiState.value.resizeButtonAccessibilityLabel)
        assertEquals(2, coordinator.expansionRequestCount)
    }

    @Test
    fun expandedCameraReopensWithoutResizingOtherPresentations() {
        val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.EXPANDED)
        val thread = FlashThread(local = UUID.randomUUID())

        // Already expanded -> 0 expansion requests
        coordinator.willBecomeActive(thread, FlashPresentationStyle.EXPANDED)
        coordinator.didBecomeActive(FlashPresentationStyle.EXPANDED)
        assertEquals(0, coordinator.expansionRequestCount)
        coordinator.willResignActive()
        coordinator.didResignActive()

        // Reopen in compact -> 1 expansion request
        coordinator.willBecomeActive(thread, FlashPresentationStyle.COMPACT)
        coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)
        assertEquals(1, coordinator.expansionRequestCount)
        coordinator.willResignActive()
        coordinator.didResignActive()

        // Transcript presentation -> stays transcript, no expansion
        coordinator.willBecomeActive(thread, FlashPresentationStyle.TRANSCRIPT)
        coordinator.didBecomeActive(FlashPresentationStyle.TRANSCRIPT)
        assertEquals(FlashPresentationStyle.TRANSCRIPT, coordinator.uiState.value.presentationStyle)
        assertEquals(1, coordinator.expansionRequestCount)
    }

    @Test
    fun toolsShareOneDraftAndClearWhenConversationChanges() {
        val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.COMPACT)
        val threadA = FlashThread(local = UUID.randomUUID(), conversationKey = "chat-a")
        val threadB = FlashThread(local = UUID.randomUUID(), conversationKey = "chat-b")

        coordinator.willBecomeActive(threadA, FlashPresentationStyle.COMPACT)
        coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)
        coordinator.onPreviewAvailabilityChanged(true)

        // Edit text, drawing, and music in one draft
        coordinator.showEditorTool(CameraEditorTool.TEXT)
        coordinator.updateCaption("Only here")
        coordinator.showEditorTool(CameraEditorTool.DRAW)
        coordinator.addInkStroke(
            InkStroke(
                points = listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.8f, 0.8f)),
                colorArgb = 0xFFFFFFFFL,
                widthDp = 12f,
            ),
        )
        coordinator.showEditorTool(CameraEditorTool.MUSIC)
        coordinator.selectSong("Song · Artist")
        coordinator.showEditorTool(CameraEditorTool.NONE)

        assertTrue(coordinator.uiState.value.editor.hasAnyEdits)
        assertTrue(coordinator.uiState.value.isClearEditsButtonVisible)

        // Collapsing to compact keeps edits in draft while hiding tool stack
        coordinator.requestPresentationStyle(FlashPresentationStyle.COMPACT)
        assertTrue(coordinator.uiState.value.editor.hasAnyEdits)
        assertFalse(coordinator.uiState.value.isEditorToolsVisible)

        // Switching conversations clears caption, ink, and song completely
        coordinator.willBecomeActive(threadB, FlashPresentationStyle.COMPACT)
        assertFalse(coordinator.uiState.value.editor.hasAnyEdits)
        assertEquals("", coordinator.uiState.value.editor.editState.text.text)
        assertTrue(coordinator.uiState.value.editor.editState.drawing.isEmpty)
        assertNull(coordinator.uiState.value.editor.selectedSong)
    }

    // MARK: - 7. Single-Flight Capture Delivery, Conversation Switch Cancellation & Isolated Draft Files

    @Test
    fun photoGoesStraightToDraftOnceAndPlaysSuccessHaptic() = runTest {
        val root = Files.createTempDirectory("flashpaper-singleflight").toFile()
        try {
            val haptics = RecordingHapticsEngine()
            var dismissed = false
            val coordinator = MessagesCompanionCoordinator(
                haptics = haptics,
                onDismissHost = { dismissed = true },
            )
            val thread = FlashThread(local = UUID.randomUUID())
            coordinator.willBecomeActive(thread, FlashPresentationStyle.COMPACT)
            coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)

            val files = FlashDraftFiles.create(root)
            files.photoFile.writeBytes(byteArrayOf(1, 2, 3))
            val media = FlashMedia.Photo(files.photoFile, files)

            val gate = CompletableDeferred<Unit>()
            val delivered = mutableListOf<FlashMessagePayload>()

            val firstJob = launch {
                coordinator.insertCapture(
                    media = media,
                    prepareMedia = { raw, _ ->
                        gate.await()
                        Result.success(raw)
                    },
                    deliveryHandler = { payload ->
                        delivered.add(payload)
                        Result.success(Unit)
                    },
                )
            }

            // Let first insert enter in-flight state
            testScheduler.runCurrent()
            // Second duplicate capture while first is in flight is ignored
            val secondAccepted = coordinator.insertCapture(
                media = media,
                deliveryHandler = { payload ->
                    delivered.add(payload)
                    Result.success(Unit)
                },
            )
            assertFalse(secondAccepted)

            gate.complete(Unit)
            firstJob.join()

            assertEquals(1, delivered.size)
            assertEquals(CaptureMediaType.PHOTO, delivered.first().mediaType)
            assertTrue(dismissed)
            assertNull(coordinator.uiState.value.viewer)
            assertEquals(HapticCue.SUCCESS, haptics.lastCue)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun changingConversationsCancelsPendingInsert() = runTest {
        val root = Files.createTempDirectory("flashpaper-switch-cancel").toFile()
        try {
            val coordinator = MessagesCompanionCoordinator()
            val threadA = FlashThread(local = UUID.randomUUID(), conversationKey = "A")
            val threadB = FlashThread(local = UUID.randomUUID(), conversationKey = "B")
            coordinator.willBecomeActive(threadA, FlashPresentationStyle.COMPACT)
            coordinator.didBecomeActive(FlashPresentationStyle.COMPACT)

            val files = FlashDraftFiles.create(root)
            files.photoFile.writeBytes(byteArrayOf(7, 8, 9))
            val media = FlashMedia.Photo(files.photoFile, files)

            val gate = CompletableDeferred<Unit>()
            var deliveryCount = 0
            val job = launch {
                coordinator.insertCapture(
                    media = media,
                    prepareMedia = { raw, _ ->
                        gate.await()
                        Result.success(raw)
                    },
                    deliveryHandler = {
                        deliveryCount += 1
                        Result.success(Unit)
                    },
                )
            }

            testScheduler.runCurrent()
            // Switch conversation mid-flight
            coordinator.willBecomeActive(threadB, FlashPresentationStyle.COMPACT)
            gate.complete(Unit)
            job.join()

            assertEquals(0, deliveryCount)
            assertFalse(files.directory.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun videoDraftKeepsOriginalRecordingUntilDiscardedAndDraftsStayIsolated() = runTest {
        val root = Files.createTempDirectory("flashpaper-draft-isolation").toFile()
        try {
            val draftA = FlashDraftFiles.create(root)
            val draftB = FlashDraftFiles.create(root)
            draftA.recordingFile.writeBytes(byteArrayOf(1, 2, 3))
            draftB.recordingFile.writeBytes(byteArrayOf(4))

            assertTrue(draftA.recordingFile.exists())
            assertTrue(draftB.recordingFile.exists())

            val coordinator = MessagesCompanionCoordinator()
            coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()), FlashPresentationStyle.COMPACT)
            var deliveredId: UUID? = null
            val ok = coordinator.insertCapture(
                media = FlashMedia.Video(draftA),
                deliveryHandler = { payload ->
                    deliveredId = payload.id
                    Result.success(Unit)
                },
            )
            assertTrue(ok)
            assertNotNull(deliveredId)
            assertTrue(coordinator.hasStagedVideo)
            assertTrue(draftA.recordingFile.exists())

            // Cancelling send removes only draftA, leaving draftB completely intact!
            coordinator.didCancelSending(deliveredId)
            assertFalse(coordinator.hasStagedVideo)
            assertFalse(draftA.recordingFile.exists())
            assertTrue(draftB.recordingFile.exists())

            // Stale pruning deletes directories older than 24h while keeping fresh ones
            val draftsRoot = File(root, FlashDraftFiles.ROOT_DIR_NAME)
            val staleDir = File(draftsRoot, UUID.randomUUID().toString()).apply { mkdirs() }
            val nowMs = System.currentTimeMillis()
            staleDir.setLastModified(nowMs - FlashDraftFiles.STALE_DRAFT_MAX_AGE_MS - 10_000L)
            val pruned = FlashDraftFiles.pruneStaleDrafts(draftsRoot, nowEpochMs = nowMs)
            assertEquals(1, pruned)
            assertFalse(staleDir.exists())
            assertTrue(draftB.recordingFile.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    // MARK: - 8. Crop-Matched Export & Shutter Geometry + Unreadable Photo Rejection

    @Test
    fun cropMatchedSizeProducesEvenVideoCodecDimensionsMatchingAppleTest() {
        // Exact numbers from Apple FlashMessageTests.songSitsAtOppositeEdgesOfEditedPhotosAndMovies:
        // Expanded canvas (402 x 420) fitted inside portrait 180 x 320 source -> 180 x 188!
        val cropped = FlashMediaGeometry.computeCropMatchedSize(
            canvasWidth = 402f,
            canvasHeight = 420f,
            sourceWidth = 180,
            sourceHeight = 320,
        )
        assertEquals(180, cropped.width)
        assertEquals(188, cropped.height)
        assertEquals(0, cropped.width % 2)
        assertEquals(0, cropped.height % 2)

        val placement = FlashMediaGeometry.computeCropPlacement(
            canvasWidth = 402f,
            canvasHeight = 420f,
            sourceWidth = 180,
            sourceHeight = 320,
        )
        assertEquals(0f, placement.sourceOriginX, 0.001f)
        assertEquals(-66f, placement.sourceOriginY, 0.001f)

        // Expanded preview height reserves panelHeight + 44dp bar + 18dp gap
        val previewH = FlashMediaGeometry.computeExpandedPreviewHeightDp(
            totalHeightDp = 810f,
            viewportWidthDp = 402f,
        )
        assertEquals(420f, previewH, 0.01f)

        // Shutter geometry parity
        assertEquals(58f, FlashMediaGeometry.computeShutterDiameterDp(false, 402f, 330f), 0.01f)
        assertTrue(FlashMediaGeometry.computeShutterDiameterDp(true, 402f, 390f) <= 116f)
        assertEquals(
            100f * 0.39f,
            FlashMediaGeometry.computeShutterMarkSizeDp(
                expanded = true,
                recording = true,
                highlighted = false,
                shutterDiameterDp = 100f,
            ),
            0.01f,
        )
    }

    @Test
    fun reopeningCanChangeToCompactBeforeAppearance() {
        val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.EXPANDED)
        val thread = FlashThread(local = UUID.randomUUID())

        coordinator.willBecomeActive(thread, FlashPresentationStyle.EXPANDED)
        coordinator.didBecomeActive(FlashPresentationStyle.EXPANDED)
        assertEquals(0, coordinator.expansionRequestCount)

        coordinator.didTransition(FlashPresentationStyle.COMPACT)
        coordinator.onScreenAppeared()
        assertEquals(1, coordinator.expansionRequestCount)

        // Explicit collapse afterwards is respected even if onScreenAppeared fires again.
        coordinator.requestPresentationStyle(FlashPresentationStyle.COMPACT)
        coordinator.onScreenAppeared()
        assertEquals(FlashPresentationStyle.COMPACT, coordinator.uiState.value.presentationStyle)
        assertEquals(1, coordinator.expansionRequestCount)
    }

    @Test
    fun insertFailurePreservesOriginalForRetryAndPlaysErrorHaptic() = runTest {
        val root = Files.createTempDirectory("flashpaper-retry-test").toFile()
        try {
            val haptics = RecordingHapticsEngine()
            var dismissed = false
            val coordinator = MessagesCompanionCoordinator(
                haptics = haptics,
                onDismissHost = { dismissed = true },
            )
            coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()), FlashPresentationStyle.COMPACT)
            val files = FlashDraftFiles.create(root)
            files.photoFile.writeBytes(byteArrayOf(42, 43))
            val media = FlashMedia.Photo(files.photoFile, files)

            val firstAttempt = coordinator.insertCapture(
                media = media,
                deliveryHandler = { Result.failure(IllegalStateException("Transient IPC error")) },
            )
            assertFalse(firstAttempt)
            assertFalse(dismissed)
            assertEquals(HapticCue.ERROR, haptics.lastCue)
            val alert = coordinator.uiState.value.alert
            assertTrue(alert is FlashAlertState.InsertFailed)
            assertEquals("Couldn’t add this flash", (alert as FlashAlertState.InsertFailed).title)
            assertEquals(media, alert.pendingMedia)

            // Retry with preserved original media succeeds cleanly
            coordinator.dismissAlert()
            val retryAttempt = coordinator.insertCapture(
                media = alert.pendingMedia,
                deliveryHandler = { Result.success(Unit) },
            )
            assertTrue(retryAttempt)
            assertTrue(dismissed)
            assertEquals(HapticCue.SUCCESS, haptics.lastCue)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingIncomingMessageIsIgnoredAndDoesNotOpenViewer() {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(
            thread = FlashThread(local = UUID.randomUUID()),
            presentationStyle = FlashPresentationStyle.COMPACT,
            selectedMessageLink = FlashMessageLink.encodeAppLink(),
            selectedMediaUri = "content://flashpaper.test/pending.jpg",
            selectedMediaType = CaptureMediaType.PHOTO,
            isPendingMessage = true,
            isSelectedMediaReadable = true,
        )
        assertNull(coordinator.uiState.value.viewer)
    }

    @Test
    fun normalizePhotoBytesRejectsEmptyDataWithUnreadableFailure() = runTest {
        val root = Files.createTempDirectory("flashpaper-unreadable").toFile()
        try {
            val dest = File(root, "out.jpg")
            val result = FlashMediaCompositor.normalizePhotoBytes(ByteArray(0), dest)
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull()
            assertTrue(err is FlashMediaException)
            assertEquals(FlashMediaFailure.UNREADABLE, (err as FlashMediaException).failure)
        } finally {
            root.deleteRecursively()
        }
    }
}
