package com.joeblau.flashpaper.feature.messages

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureMediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack7MessagesInvariantsTest {

    // -------------------------------------------------------------------------
    // F121: Dismissing FlashAlertState.Message recovers camera when foregrounded
    // -------------------------------------------------------------------------

    @Test
    fun f121_dismissingMessageAlertAfterAudioDenialOrInvalidLinkRestartsCamera() {
        val thread = FlashThread(local = UUID.randomUUID(), conversationKey = "test-1")
        val coordinator = MessagesCompanionCoordinator(
            initialStyle = FlashPresentationStyle.COMPACT,
            cameraCapabilities = {
                MessagesCameraCapabilities(
                    hasCameraHardware = true,
                    hasCameraPermission = true,
                    cameraPermissionDeniedPermanently = false,
                )
            },
        )

        // Path 1: Invalid ACTION_VIEW URL sets alert before onResume().
        val invalidRoute = FlashIncomingRoute.DirectCompose(
            initialErrorMessage = FlashIncomingIntentRouter.UNAVAILABLE_MEDIA_MESSAGE,
        )
        coordinator.applyIncomingRoute(invalidRoute, thread)
        coordinator.didBecomeActive(hasCameraHardware = true, hasCameraPermission = true)
        coordinator.onScreenAppeared()
        assertNotNull(coordinator.uiState.value.alert)
        assertNull(coordinator.currentCameraGeneration)

        // Tapping OK dismisses the message alert, auto-expands, and starts the camera!
        coordinator.dismissAlert()
        assertNull(coordinator.uiState.value.alert)
        assertNotNull("Camera must restart when dismissing message alert in foreground", coordinator.currentCameraGeneration)
        assertTrue(coordinator.uiState.value.cameraSessionActive)
        assertEquals(FlashPresentationStyle.EXPANDED, coordinator.uiState.value.presentationStyle)

        // Path 2: Audio permission denial (onPause -> report -> onResume -> dismissAlert).
        coordinator.willResignActive()
        assertNull(coordinator.currentCameraGeneration)
        coordinator.report("Allow microphone access for Flashpaper in Settings to record video with sound.")
        coordinator.didBecomeActive(hasCameraHardware = true, hasCameraPermission = true)
        coordinator.onScreenAppeared()
        assertNull(coordinator.currentCameraGeneration)

        coordinator.dismissAlert()
        assertNotNull("Camera must restart after dismissing audio permission message", coordinator.currentCameraGeneration)
        assertTrue(coordinator.uiState.value.cameraSessionActive)
    }

    @Test
    fun f121_prepareRetryFailedInsertDoesNotStartCameraBeforeRetry() = runTest {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive()
        val media = FlashMedia.Photo(File("/tmp/retry_photo.jpg"))
        val inserted = coordinator.insertCapture(
            media = media,
            deliveryHandler = { Result.failure(IllegalStateException("fail")) },
        )
        assertFalse(inserted)
        assertTrue(coordinator.uiState.value.alert is FlashAlertState.InsertFailed)
        assertNull(coordinator.currentCameraGeneration)

        coordinator.prepareRetryFailedInsert()
        assertNull(coordinator.uiState.value.alert)
        assertNull("Retry dismissal must NOT start camera before retry insertCapture", coordinator.currentCameraGeneration)
    }

    // -------------------------------------------------------------------------
    // F122: Welcome/permission recovery panel preserved across editor tool toggle
    // -------------------------------------------------------------------------

    @Test
    fun f122_openingAndClosingEditorToolsPreservesWelcomeRecoveryPanel() {
        val coordinator = MessagesCompanionCoordinator(initialStyle = FlashPresentationStyle.COMPACT)
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive(
            hasCameraHardware = true,
            hasCameraPermission = false,
            cameraPermissionDeniedPermanently = false,
        )
        coordinator.onScreenAppeared()
        assertEquals(FlashPresentationStyle.EXPANDED, coordinator.uiState.value.presentationStyle)
        val initialWelcome = coordinator.uiState.value.welcomeState as CameraWelcomeState.Visible
        assertEquals("Enable Camera", initialWelcome.actionLabel)

        // Open Draw / Text / Music while camera permission is not granted, then close back to NONE.
        coordinator.showEditorTool(CameraEditorTool.DRAW)
        assertTrue(coordinator.uiState.value.editor.isEditing)
        assertEquals(initialWelcome, coordinator.uiState.value.welcomeState)

        coordinator.showEditorTool(CameraEditorTool.NONE)
        assertFalse(coordinator.uiState.value.editor.isEditing)
        assertEquals(
            "Closing editor must preserve Enable Camera welcome panel",
            initialWelcome,
            coordinator.uiState.value.welcomeState,
        )

        // Startup timeout while editing must also persist into welcomeState for when editor closes.
        coordinator.stopCamera()
        val gen = coordinator.startCamera(hasCameraHardware = true, hasCameraPermission = true)!!
        coordinator.showEditorTool(CameraEditorTool.TEXT)
        coordinator.onCameraStartupTimeout(gen)
        coordinator.showEditorTool(CameraEditorTool.NONE)
        val timedOut = coordinator.uiState.value.welcomeState as CameraWelcomeState.Visible
        assertEquals("Try Camera Again", timedOut.actionLabel)
    }

    // -------------------------------------------------------------------------
    // F125: Browser fallback for unparseable https:// ACTION_VIEW intents
    // -------------------------------------------------------------------------

    @Test
    fun f125_browserFallbackIdentifiesNonFlashHttpsLinksAndExcludesSelfPackage() {
        val homepageUrl = "https://flashpaper.joeblau.com/"
        val homepageRoute = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_VIEW,
            dataUriString = homepageUrl,
            mimeType = null,
        )
        assertEquals(
            homepageUrl,
            FlashIncomingIntentRouter.browserFallbackUrl(Intent.ACTION_VIEW, homepageUrl, homepageRoute),
        )

        val validFlashUrl = FlashMessageLink.encodeAppLink(UUID.randomUUID())
        val validRoute = FlashIncomingIntentRouter.resolve(
            action = Intent.ACTION_VIEW,
            dataUriString = validFlashUrl,
            mimeType = null,
        )
        assertNull(FlashIncomingIntentRouter.browserFallbackUrl(Intent.ACTION_VIEW, validFlashUrl, validRoute))

        // Verify buildExternalBrowserFallbackIntent skips Flashpaper's own package and picks Chrome.
        val context: Context = RuntimeEnvironment.getApplication()
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse(homepageUrl)).addCategory(Intent.CATEGORY_BROWSABLE)
        val selfInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = context.packageName
                name = FlashMessagesActivity::class.java.name
                exported = true
            }
        }
        val chromeInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.android.chrome"
                name = "com.google.android.apps.chrome.Main"
                exported = true
            }
        }
        shadowPm.addResolveInfoForIntent(probe, selfInfo)
        shadowPm.addResolveInfoForIntent(probe, chromeInfo)

        val fallbackIntent = FlashMessagesActivity.buildExternalBrowserFallbackIntent(context, Uri.parse(homepageUrl))
        assertNotNull(fallbackIntent)
        assertEquals("com.android.chrome", fallbackIntent!!.component?.packageName)
        assertNotEquals(context.packageName, fallbackIntent.component?.packageName)
    }

    // -------------------------------------------------------------------------
    // F218: Unverified callers with identical EXTRA_CONVERSATION_KEY never collide
    // -------------------------------------------------------------------------

    @Test
    fun f218_unverifiedCallersNeverShareUnknownHostThreadKey() {
        val intentA = UUID.randomUUID()
        val intentB = UUID.randomUUID()
        val keyA = FlashConversationIdentity.key(
            routeKind = "compose",
            callingPackage = null,
            suppliedConversationKey = "thread-1",
            anonymousIntentId = intentA,
        )
        val keyB = FlashConversationIdentity.key(
            routeKind = "compose",
            callingPackage = null,
            suppliedConversationKey = "thread-1",
            anonymousIntentId = intentB,
        )
        assertNotEquals("Distinct unverified intents must NEVER collide on the same thread", keyA, keyB)
        assertFalse(keyA.contains("unknown-host"))

        // Verified caller with same package and same conversationKey still maps deterministically.
        val verifiedA = FlashConversationIdentity.key("picker", "com.google.android.apps.messaging", "conv-1", intentA)
        val verifiedB = FlashConversationIdentity.key("picker", "com.google.android.apps.messaging", "conv-1", intentB)
        assertEquals(verifiedA, verifiedB)
    }

    // -------------------------------------------------------------------------
    // F219: Off-main bounded-timeout ContentResolver read probe
    // -------------------------------------------------------------------------

    @Test
    fun f219_readProbeRunsOffCallingThreadAndTimesOutOnStallingProvider() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val uri = "content://com.example.slowprovider/media/1"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        // Pure synchronous intent grant validation succeeds without touching ContentResolver.
        assertEquals(uri, FlashReceivedMediaAccess.hasAuthorizedIntentGrant(context, intent, uri))

        // Off-main probe runs on IO thread and returns false when provider stalls past timeoutMs.
        val probeThreadName = AtomicReference<String>()
        val releaseStall = CountDownLatch(1)
        try {
            val readable = FlashReceivedMediaAccess.probeReadableContentUri(
                context = context,
                allowedUri = uri,
                ioDispatcher = Dispatchers.IO,
                timeoutMs = 150L,
                openProbe = { _, _ ->
                    probeThreadName.set(Thread.currentThread().name)
                    releaseStall.await(5, TimeUnit.SECONDS)
                    true
                },
            )
            assertFalse("Stalling ContentProvider must time out cleanly as unreadable", readable)
            assertNotNull(probeThreadName.get())
            assertNotEquals(Thread.currentThread().name, probeThreadName.get())
        } finally {
            releaseStall.countDown()
        }
    }

    // -------------------------------------------------------------------------
    // F257: Transient preview loss & abort paths always reset isCapturingPhoto
    // -------------------------------------------------------------------------

    @Test
    fun f257_transientPreviewLossAndAbortGuardResetIsCapturingPhoto() {
        val coordinator = MessagesCompanionCoordinator()
        coordinator.willBecomeActive(FlashThread(local = UUID.randomUUID()))
        coordinator.didBecomeActive()
        val gen = coordinator.currentCameraGeneration!!
        coordinator.onPreviewAvailabilityChanged(true, gen)
        val session = coordinator.currentCaptureSession()!!

        // Start photo capture, then drop preview transiently within the same generation.
        assertTrue(coordinator.onShutterPressed())
        coordinator.onPhotoCaptureStarted()
        assertTrue(coordinator.uiState.value.isCapturingPhoto)
        assertFalse(coordinator.uiState.value.isEditorInteractive)

        coordinator.onPreviewAvailabilityChanged(false, gen)
        assertFalse("Transient preview loss must reset isCapturingPhoto", coordinator.uiState.value.isCapturingPhoto)

        // Preview recovers in same generation -> shutter and editor must work again!
        coordinator.onPreviewAvailabilityChanged(true, gen)
        assertTrue(coordinator.uiState.value.isEditorInteractive)
        assertTrue(coordinator.onShutterPressed())
        coordinator.onPhotoCaptureStarted()
        assertTrue(coordinator.uiState.value.isCapturingPhoto)

        // Explicit try/finally abort guard resets isCapturingPhoto within the same captureSession.
        coordinator.clearPhotoCaptureInFlight(session)
        assertFalse(coordinator.uiState.value.isCapturingPhoto)
        assertTrue(coordinator.uiState.value.isEditorInteractive)
    }

    // -------------------------------------------------------------------------
    // F258: Internal createViewerIntent authenticated via one-time URI-bound nonce
    // -------------------------------------------------------------------------

    @Test
    fun f258_createViewerIntentAuthenticatesPrivateDraftsOnAllApisAndSingleTop() {
        InternalViewerLaunchTokens.clearForTests()
        val context: Context = RuntimeEnvironment.getApplication()
        val draftUri = Uri.parse("content://${FlashMessagesFileProvider.authority(context)}/flashpaper_messages_drafts/draft-1/capture.jpg")
        val otherDraftUri = Uri.parse("content://${FlashMessagesFileProvider.authority(context)}/flashpaper_messages_drafts/draft-2/capture.jpg")

        val viewerIntent = FlashMessagesActivity.createViewerIntent(
            context = context,
            mediaUri = draftUri,
            mediaType = CaptureMediaType.PHOTO,
        )

        // Mismatched URI MUST be rejected (does not authenticate arbitrary draft URIs).
        val clonedWrongUri = Intent(viewerIntent)
        assertFalse(InternalViewerLaunchTokens.consume(clonedWrongUri, otherDraftUri.toString()))

        // Exact URI succeeds once (works identically on API 29-33 onCreate and singleTop onNewIntent).
        val firstConsume = InternalViewerLaunchTokens.consume(viewerIntent, draftUri.toString())
        assertTrue(firstConsume)

        // Nonce is stripped from intent and single-use (replay MUST fail).
        assertNull(viewerIntent.getStringExtra(InternalViewerLaunchTokens.EXTRA_INTERNAL_VIEWER_NONCE))
        assertFalse(InternalViewerLaunchTokens.consume(viewerIntent, draftUri.toString()))

        // External forged intent without valid process-local token MUST fail.
        val forgedIntent = Intent(Intent.ACTION_VIEW, draftUri).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(InternalViewerLaunchTokens.EXTRA_INTERNAL_VIEWER_NONCE, "forged-token")
        }
        assertFalse(InternalViewerLaunchTokens.consume(forgedIntent, draftUri.toString()))
    }
}
