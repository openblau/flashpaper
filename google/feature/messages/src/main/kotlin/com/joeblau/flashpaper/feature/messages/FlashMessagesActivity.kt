package com.joeblau.flashpaper.feature.messages

import android.Manifest
import android.app.Activity
import android.app.ComponentCaller
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.joeblau.flashpaper.core.camera.FlashCameraController
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.haptics.AndroidHapticsEngine
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID

/**
 * Standalone, 100% unauthenticated Android Messaging Companion Host Activity mirroring
 * `apple/FlashpaperMessages/MessagesViewController.swift`.
 *
 * Isolation guarantees:
 * - Zero dependency on Google Sign-In, Firebase Auth, Firestore, Cloud Storage, Location,
 *   Motion, Weather, or Google Play Billing.
 * - Never attaches activity, location, or weather metadata to photos or videos.
 *
 * Supported Android messaging entrypoints:
 * 1. `Intent.ACTION_GET_CONTENT` / `Intent.ACTION_PICK` — launched directly from Google Messages
 *    and Android RCS attachment pickers, returning a strictly scoped [FlashMessagesFileProvider]
 *    `content://` URI with `FLAG_GRANT_READ_URI_PERMISSION`.
 * 2. Direct Compose & Share (`Intent.ACTION_SEND`) — captures an ephemeral flash and hands it off
 *    via Android Sharesheet / Direct Share into Google Messages or any messaging app.
 * 3. Incoming verified App Link / Custom Scheme viewer (`https://flashpaper.joeblau.com/flash/v1/<id>`,
 *    `flashpaper://flash?v=1&id=<id>`, or Apple-compatible `https://flashpaper.joeblau.com/#flash/1/<ID>`)
 *    opening directly into [FlashViewerScreen] with the `"Flash back"` reply flow.
 */
class FlashMessagesActivity : ComponentActivity() {

    private lateinit var hapticsEngine: AndroidHapticsEngine
    private lateinit var cameraController: FlashCameraController
    private lateinit var coordinator: MessagesCompanionCoordinator

    private var activeRoute: FlashIncomingRoute = FlashIncomingRoute.DirectCompose()
    private var hasPromptedCameraPermission: Boolean = false
    private var hasPromptedAudioPermission: Boolean = false
    private val localDeviceThreadId: UUID = UUID.randomUUID()
    private var anonymousIntentId: UUID = UUID.randomUUID()
    /** True when the current intent is authenticated as an internal Flashpaper launch (F258). */
    private var currentIntentLaunchedBySelf: Boolean = false
    private var pendingNewIntentCallerPackage: String? = null
    private var pendingNewIntentCallerUid: Int? = null

    private val cameraAndAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasPromptedCameraPermission = true
        val cameraGranted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasAudioPermission()
        if (audioGranted) {
            cameraController.restoreMicrophone()
        }
        coordinator.stopCamera()
        coordinator.startCamera(
            hasCameraHardware = hasCameraHardware(),
            hasCameraPermission = cameraGranted,
            cameraPermissionDeniedPermanently = isCameraPermissionPermanentlyDenied(),
        )
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPromptedAudioPermission = true
        if (granted) {
            cameraController.restoreMicrophone()
        } else {
            coordinator.report(
                "Allow microphone access for Flashpaper in Settings to record video with sound.",
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
        )
        window.decorView.setBackgroundColor(AndroidColor.BLACK)
        requestHighestRefreshRate()

        val initialCallerPackage = resolveInitialCallerPackage()
        val initialRoute = FlashIncomingIntentRouter.resolve(intent, initialCallerPackage)
        if (forwardUnparseableWebIntentToBrowserIfPossible(intent, initialRoute)) {
            finish()
            return
        }

        hapticsEngine = AndroidHapticsEngine(context = this, scope = lifecycleScope)
        cameraController = FlashCameraController(
            context = this,
            haptics = hapticsEngine,
        )

        val initialMediaUri = (initialRoute as? FlashIncomingRoute.OpenReceivedFlash)?.mediaUriString
        val trustedByNonce = InternalViewerLaunchTokens.consume(intent, initialMediaUri)
        val trustedByPlatform = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            runCatching { launchedFromUid == Process.myUid() }.getOrDefault(false)
        currentIntentLaunchedBySelf = trustedByNonce || trustedByPlatform
        activeRoute = initialRoute

        val initialFilter = when (initialRoute) {
            is FlashIncomingRoute.AttachmentPicker -> initialRoute.filter
            else -> PickerMediaFilter.ALL
        }

        coordinator = MessagesCompanionCoordinator(
            haptics = hapticsEngine,
            initialStyle = FlashPresentationStyle.COMPACT,
            initialPickerFilter = initialFilter,
            cameraCapabilities = {
                MessagesCameraCapabilities(
                    hasCameraHardware = hasCameraHardware(),
                    hasCameraPermission = hasCameraPermission(),
                    cameraPermissionDeniedPermanently = isCameraPermissionPermanentlyDenied(),
                )
            },
            onDismissHost = {
                if (!isFinishing) {
                    finish()
                }
            },
        )

        applyIncomingRoute(initialRoute, verifiedCallerPackage = initialCallerPackage)

        setContent {
            FlashpaperTheme(followSystemTheme = false) {
                MessagesCompanionScreen(
                    coordinator = coordinator,
                    cameraController = cameraController,
                    onCaptureReady = { media, previewSizePx, referenceWidthDp ->
                        handleCapturedMedia(media, previewSizePx, referenceWidthDp)
                    },
                    onRequestCameraPermission = { requestCameraAndAudioPermissions() },
                    onRequestAudioPermission = { requestAudioPermissionForVideo() },
                    onOpenAppSettings = { openAppSettings() },
                    onOpenMusicAccessSettings = {
                        YouTubeMusicController.openNotificationListenerSettings(this)
                    },
                    onRetryCameraStart = { restartCameraSession() },
                    onRetryFailedInsert = { media, previewSizePx, referenceWidthDp ->
                        handleCapturedMedia(media, previewSizePx, referenceWidthDp)
                    },
                    hasCameraHardware = { hasCameraHardware() },
                    hasCameraPermission = { hasCameraPermission() },
                    isCameraPermissionDeniedPermanently = { isCameraPermissionPermanentlyDenied() },
                    hasAudioPermission = { hasAudioPermission() },
                    createDraftFiles = { FlashDraftFiles.create(this) },
                    haptics = hapticsEngine,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent, caller: ComponentCaller) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            pendingNewIntentCallerPackage = runCatching { caller.`package` }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            pendingNewIntentCallerUid = runCatching { caller.uid }.getOrNull()
        } else {
            pendingNewIntentCallerPackage = null
            pendingNewIntentCallerUid = null
        }
        try {
            super.onNewIntent(intent, caller)
        } finally {
            pendingNewIntentCallerPackage = null
            pendingNewIntentCallerUid = null
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // On API < 35 Activity.callingPackage and launchedFromUid stay bound to the initial launch,
        // never this new intent, so leave verifiedCallerPackage null unless ComponentCaller supplied it (F218).
        val verifiedCallerPackage = pendingNewIntentCallerPackage
        val verifiedCallerUid = pendingNewIntentCallerUid
        anonymousIntentId = UUID.randomUUID()
        val nextRoute = FlashIncomingIntentRouter.resolve(intent, verifiedCallerPackage)
        if (forwardUnparseableWebIntentToBrowserIfPossible(intent, nextRoute)) {
            finish()
            return
        }
        val nextMediaUri = (nextRoute as? FlashIncomingRoute.OpenReceivedFlash)?.mediaUriString
        val trustedByNonce = InternalViewerLaunchTokens.consume(intent, nextMediaUri)
        val trustedByCallerUid = verifiedCallerUid != null && verifiedCallerUid == Process.myUid()
        currentIntentLaunchedBySelf = trustedByNonce || trustedByCallerUid
        activeRoute = nextRoute
        applyIncomingRoute(nextRoute, verifiedCallerPackage = verifiedCallerPackage)
    }

    override fun onResume() {
        super.onResume()
        if (!::coordinator.isInitialized) return
        hapticsEngine.setForegroundActive(true)
        coordinator.didBecomeActive(
            hasCameraHardware = hasCameraHardware(),
            hasCameraPermission = hasCameraPermission(),
            cameraPermissionDeniedPermanently = isCameraPermissionPermanentlyDenied(),
        )
        coordinator.onScreenAppeared()
    }

    override fun onPause() {
        if (::hapticsEngine.isInitialized) {
            hapticsEngine.setForegroundActive(false)
        }
        if (::cameraController.isInitialized) {
            cameraController.stopRecording()
        }
        if (::coordinator.isInitialized) {
            coordinator.willResignActive()
        }
        if (::cameraController.isInitialized) {
            cameraController.unbind()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::coordinator.isInitialized) {
            coordinator.didResignActive()
        }
        if (::cameraController.isInitialized) {
            cameraController.release()
        }
        if (::hapticsEngine.isInitialized) {
            hapticsEngine.close()
        }
        super.onDestroy()
    }

    // MARK: - Incoming Route & Viewer Activation

    private fun resolveInitialCallerPackage(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { initialCaller.`package` }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        return callingPackage?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun forwardUnparseableWebIntentToBrowserIfPossible(
        incomingIntent: Intent?,
        route: FlashIncomingRoute,
    ): Boolean {
        val fallbackUrl = FlashIncomingIntentRouter.browserFallbackUrl(
            action = incomingIntent?.action,
            dataUriString = incomingIntent?.dataString,
            resolvedRoute = route,
        ) ?: return false
        val browserIntent = buildExternalBrowserFallbackIntent(this, Uri.parse(fallbackUrl)) ?: return false
        return runCatching {
            startActivity(browserIntent)
            true
        }.getOrDefault(false)
    }

    private fun applyIncomingRoute(
        route: FlashIncomingRoute,
        verifiedCallerPackage: String?,
    ) {
        cameraController.stopRecording()
        val threadKey = when (route) {
            is FlashIncomingRoute.AttachmentPicker -> FlashConversationIdentity.key(
                routeKind = "picker",
                callingPackage = verifiedCallerPackage,
                suppliedConversationKey = route.threadKey,
                anonymousIntentId = anonymousIntentId,
            )
            is FlashIncomingRoute.DirectCompose -> FlashConversationIdentity.key(
                routeKind = "compose",
                callingPackage = verifiedCallerPackage,
                suppliedConversationKey = route.threadKey,
                anonymousIntentId = anonymousIntentId,
            )
            is FlashIncomingRoute.OpenReceivedFlash -> "viewer:${route.link?.id ?: route.mediaUriString.orEmpty()}"
        }
        val thread = FlashThread(
            local = localDeviceThreadId,
            conversationKey = threadKey,
        )

        coordinator.applyIncomingRoute(route, thread)
        if (route is FlashIncomingRoute.OpenReceivedFlash) {
            openIncomingFlashAsync(route)
        }
    }

    private fun requestHighestRefreshRate() {
        runCatching {
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return
            val currentMode = activeDisplay.mode
            val highestMode = activeDisplay.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
                ?: activeDisplay.supportedModes.maxByOrNull { it.refreshRate }
                ?: return
            if (highestMode.modeId != window.attributes.preferredDisplayModeId) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = highestMode.modeId
                }
            }
        }
    }

    private fun openIncomingFlashAsync(route: FlashIncomingRoute.OpenReceivedFlash) {
        val linkUrl = route.link?.canonicalAppLink
        // Pure synchronous intent/flag/authority validation; never runs Binder IPC on Main (F219).
        val allowedUri = FlashReceivedMediaAccess.hasAuthorizedIntentGrant(
            context = this,
            intent = intent,
            uriString = route.mediaUriString,
            trustedInternalLaunch = currentIntentLaunchedBySelf,
        )
        if (allowedUri == null) {
            coordinator.replyInConversation()
            return
        }

        coordinator.beginValidatingReceivedMedia()
        val validationRequestId = coordinator.currentRequestId
        lifecycleScope.launch {
            val isReadable = FlashReceivedMediaAccess.probeReadableContentUri(
                context = this@FlashMessagesActivity,
                allowedUri = allowedUri,
            )
            if (coordinator.currentRequestId != validationRequestId) return@launch
            if (!isReadable) {
                coordinator.replyInConversation()
                return@launch
            }
            if (route.mediaTypeHint == CaptureMediaType.PHOTO) {
                coordinator.openReceivedFlash(
                    linkUrl = linkUrl,
                    mediaUriString = allowedUri,
                    mediaType = CaptureMediaType.PHOTO,
                    shouldExpire = route.shouldExpire,
                    isPending = false,
                    isMediaReadable = true,
                )
                return@launch
            }
            val inferredType = route.mediaTypeHint ?: withContext(Dispatchers.IO) {
                inferMediaTypeFromUriOrResolver(allowedUri)
            }
            if (coordinator.currentRequestId != validationRequestId) return@launch
            if (inferredType == CaptureMediaType.VIDEO) {
                val isValid = FlashVideoValidator.validateLocalVideo(this@FlashMessagesActivity, allowedUri)
                if (coordinator.currentRequestId != validationRequestId) return@launch
                coordinator.openReceivedFlash(
                    linkUrl = linkUrl,
                    mediaUriString = allowedUri,
                    mediaType = CaptureMediaType.VIDEO,
                    shouldExpire = route.shouldExpire,
                    isPending = false,
                    isMediaReadable = isValid,
                )
            } else {
                coordinator.openReceivedFlash(
                    linkUrl = linkUrl,
                    mediaUriString = allowedUri,
                    mediaType = CaptureMediaType.PHOTO,
                    shouldExpire = route.shouldExpire,
                    isPending = false,
                    isMediaReadable = true,
                )
            }
        }
    }

    private fun inferMediaTypeFromUriOrResolver(uriString: String): CaptureMediaType {
        val resolvedMime = runCatching { contentResolver.getType(Uri.parse(uriString)) }.getOrNull()
        if (resolvedMime?.startsWith("video/", ignoreCase = true) == true) {
            return CaptureMediaType.VIDEO
        }
        if (resolvedMime?.startsWith("image/", ignoreCase = true) == true) {
            return CaptureMediaType.PHOTO
        }
        val lower = uriString.lowercase()
        return if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm")) {
            CaptureMediaType.VIDEO
        } else {
            CaptureMediaType.PHOTO
        }
    }

    // MARK: - Capture Compositing & Ephemeral FileProvider Handoff

    private fun handleCapturedMedia(
        media: FlashMedia,
        previewSizePx: IntSize,
        referenceWidthDp: Float,
    ) {
        lifecycleScope.launch {
            coordinator.insertCapture(
                media = media,
                prepareMedia = { rawMedia, editorSnapshot ->
                    val widthPx = previewSizePx.width.takeIf { it > 0 } ?: 1080
                    val heightPx = previewSizePx.height.takeIf { it > 0 } ?: 1920
                    val watermarkBitmap = withContext(Dispatchers.Default) {
                        renderMessagesWatermarkBitmap(
                            editor = editorSnapshot,
                            mediaType = rawMedia.mediaType,
                            canvasWidthPx = widthPx,
                            canvasHeightPx = heightPx,
                            referenceWidthDp = referenceWidthDp,
                        )
                    }
                    if (editorSnapshot.hasAnyEdits && watermarkBitmap == null) {
                        Result.failure(IllegalArgumentException("Unable to allocate the editor overlay."))
                    } else {
                        try {
                            FlashMediaCompositor.applyWatermark(
                                context = this@FlashMessagesActivity,
                                media = rawMedia,
                                watermarkBitmap = watermarkBitmap,
                            )
                        } finally {
                            watermarkBitmap?.recycle()
                        }
                    }
                },
                deliveryHandler = { payload ->
                    deliverFinalizedFlash(payload)
                },
            )
        }
    }

    private fun deliverFinalizedFlash(payload: FlashMessagePayload): Result<Unit> = runCatching {
        val contentUri = FlashMessagesFileProvider.getUriForDraftFile(this, payload.localFile)
        when (activeRoute) {
            is FlashIncomingRoute.AttachmentPicker -> {
                val resultIntent = buildPickerResultIntent(this, payload, contentUri)
                setResult(Activity.RESULT_OK, resultIntent)
            }

            is FlashIncomingRoute.DirectCompose,
            is FlashIncomingRoute.OpenReceivedFlash,
            -> {
                val shareIntent = buildShareFlashIntent(this, payload, contentUri)
                val chooser = Intent.createChooser(shareIntent, payload.summaryText)
                startActivity(chooser)
            }
        }
    }

    // MARK: - Permissions & Camera Restart Helpers

    private fun hasCameraHardware(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun isCameraPermissionPermanentlyDenied(): Boolean =
        !hasCameraPermission() &&
            hasPromptedCameraPermission &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)

    private fun requestCameraAndAudioPermissions() {
        if (hasCameraPermission()) {
            restartCameraSession()
            return
        }
        val toRequest = buildList {
            add(Manifest.permission.CAMERA)
            if (!hasAudioPermission()) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
        cameraAndAudioPermissionLauncher.launch(toRequest.toTypedArray())
    }

    private fun requestAudioPermissionForVideo() {
        if (hasAudioPermission()) return
        if (hasPromptedAudioPermission && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            coordinator.report(
                "Allow microphone access for Flashpaper in Settings to record video with sound.",
            )
            return
        }
        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun restartCameraSession() {
        coordinator.stopCamera()
        cameraController.stopRecording()
        cameraController.unbind()
        coordinator.startCamera(
            hasCameraHardware = hasCameraHardware(),
            hasCameraPermission = hasCameraPermission(),
            cameraPermissionDeniedPermanently = isCameraPermissionPermanentlyDenied(),
        )
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        runCatching { startActivity(intent) }
    }

    companion object {
        const val GOOGLE_MESSAGES_PACKAGE: String = "com.google.android.apps.messaging"

        /** Launches the standalone zero-auth Messages companion camera for compose & share. */
        fun createComposeIntent(
            context: Context,
            conversationKey: String? = null,
        ): Intent = Intent(context, FlashMessagesActivity::class.java).apply {
            if (!conversationKey.isNullOrBlank()) {
                putExtra(FlashMessageLink.EXTRA_CONVERSATION_KEY, conversationKey)
            }
        }

        /** Launches the Messages companion in attachment-picker mode (`ACTION_GET_CONTENT`). */
        fun createPickerIntent(
            context: Context,
            mimeType: String = "*/*",
        ): Intent = Intent(context, FlashMessagesActivity::class.java).apply {
            action = Intent.ACTION_GET_CONTENT
            type = mimeType
        }

        /** Launches the received flash viewer (`FlashViewerScreen`) directly for a readable content URI. */
        fun createViewerIntent(
            context: Context,
            mediaUri: Uri,
            mediaType: CaptureMediaType,
            flashLink: String? = null,
            shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
        ): Intent = Intent(context, FlashMessagesActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = flashLink?.let { Uri.parse(it) } ?: mediaUri
            putExtra(FlashMessageLink.EXTRA_MEDIA_URI, mediaUri.toString())
            putExtra(FlashMessageLink.EXTRA_MEDIA_TYPE, mediaType.name)
            putExtra(FlashMessageLink.EXTRA_SHOULD_EXPIRE, shouldExpire)
            if (!flashLink.isNullOrBlank()) {
                putExtra(FlashMessageLink.EXTRA_FLASH_LINK, flashLink)
            }
            putExtra(
                InternalViewerLaunchTokens.EXTRA_INTERNAL_VIEWER_NONCE,
                InternalViewerLaunchTokens.issue(mediaUri.toString()),
            )
            clipData = ClipData.newUri(context.contentResolver, "Received flash", mediaUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        /**
         * Resolves an external `CATEGORY_BROWSABLE` activity for [uri], strictly excluding this
         * app's own [Context.getPackageName] so non-flash web URLs fall back cleanly to a browser
         * instead of looping back into [FlashMessagesActivity] (F125).
         */
        internal fun buildExternalBrowserFallbackIntent(
            context: Context,
            uri: Uri,
        ): Intent? {
            val probeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            val candidates = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.queryIntentActivities(
                        probeIntent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.queryIntentActivities(probeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                }
            }.getOrDefault(emptyList())

            val externalActivity = candidates
                .mapNotNull { it.activityInfo }
                .firstOrNull { info ->
                    info.exported && !info.packageName.equals(context.packageName, ignoreCase = true)
                } ?: return null

            return Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = ComponentName(externalActivity.packageName, externalActivity.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        /**
         * Builds the `Activity.RESULT_OK` payload returned to Google Messages / Android attachment pickers.
         */
        fun buildPickerResultIntent(
            context: Context,
            payload: FlashMessagePayload,
            contentUri: Uri,
        ): Intent = Intent().apply {
            setDataAndType(contentUri, payload.mimeType)
            clipData = ClipData.newUri(context.contentResolver, payload.summaryText, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_TITLE, payload.summaryText)
            putExtra(Intent.EXTRA_TEXT, "${payload.caption}\n${payload.linkUrl}")
            putExtra(FlashMessageLink.EXTRA_FLASH_LINK, payload.linkUrl)
            putExtra(FlashMessageLink.EXTRA_SHOULD_EXPIRE, payload.shouldExpire)
            putExtra(FlashMessageLink.EXTRA_MEDIA_TYPE, payload.mediaType.name)
        }

        /**
         * Builds an `Intent.ACTION_SEND` handoff intent for Android Sharesheet / Google Messages Direct Share.
         */
        fun buildShareFlashIntent(
            context: Context,
            payload: FlashMessagePayload,
            contentUri: Uri,
            targetPackage: String? = null,
        ): Intent = Intent(Intent.ACTION_SEND).apply {
            type = payload.mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, payload.summaryText)
            putExtra(Intent.EXTRA_TEXT, "${payload.caption}\n${payload.linkUrl}")
            putExtra(FlashMessageLink.EXTRA_FLASH_LINK, payload.linkUrl)
            putExtra(FlashMessageLink.EXTRA_SHOULD_EXPIRE, payload.shouldExpire)
            putExtra(FlashMessageLink.EXTRA_MEDIA_TYPE, payload.mediaType.name)
            clipData = ClipData.newUri(context.contentResolver, payload.summaryText, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
    }
}

/**
 * In-process, unforgeable one-time launch token store binding internal
 * [FlashMessagesActivity.createViewerIntent] launches to a specific target `Uri` (F258).
 * Works uniformly across minSdk 29+ and both `onCreate` and `singleTop` `onNewIntent` deliveries.
 */
internal object InternalViewerLaunchTokens {
    const val EXTRA_INTERNAL_VIEWER_NONCE: String = "com.joeblau.flashpaper.extra.INTERNAL_VIEWER_NONCE"
    private const val NONCE_BYTES: Int = 32
    private const val MAX_PENDING_TOKENS: Int = 64
    private const val TOKEN_TTL_MS: Long = 60_000L

    private data class PendingToken(
        val uriString: String,
        val expiresAtMs: Long,
    )

    private val secureRandom = SecureRandom()
    private val pending = LinkedHashMap<String, PendingToken>()

    @Synchronized
    fun issue(
        uriString: String,
        nowMs: Long = defaultClockMs(),
    ): String {
        pruneExpiredLocked(nowMs)
        val raw = ByteArray(NONCE_BYTES)
        secureRandom.nextBytes(raw)
        val token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        pending[token] = PendingToken(uriString = uriString, expiresAtMs = nowMs + TOKEN_TTL_MS)
        while (pending.size > MAX_PENDING_TOKENS) {
            val eldestKey = pending.entries.firstOrNull()?.key ?: break
            pending.remove(eldestKey)
        }
        return token
    }

    @Synchronized
    fun consume(
        intent: Intent?,
        expectedUriString: String?,
        nowMs: Long = defaultClockMs(),
    ): Boolean {
        val token = intent?.getStringExtra(EXTRA_INTERNAL_VIEWER_NONCE)
        intent?.removeExtra(EXTRA_INTERNAL_VIEWER_NONCE)
        if (token.isNullOrBlank() || expectedUriString.isNullOrBlank()) return false
        pruneExpiredLocked(nowMs)
        val entry = pending[token] ?: return false
        if (entry.uriString != expectedUriString) return false
        pending.remove(token)
        return true
    }

    @Synchronized
    internal fun clearForTests() {
        pending.clear()
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (nowMs > entry.expiresAtMs) {
                iterator.remove()
            }
        }
    }

    private fun defaultClockMs(): Long = runCatching {
        SystemClock.elapsedRealtime()
    }.getOrElse { System.nanoTime() / 1_000_000L }
}
