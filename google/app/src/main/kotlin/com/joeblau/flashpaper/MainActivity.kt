package com.joeblau.flashpaper

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.joeblau.flashpaper.core.cloud.GoogleAuthRepository
import com.joeblau.flashpaper.core.cloud.InviteLinkParser
import com.joeblau.flashpaper.core.cloud.NotificationHelper
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.design.TouchVisualizerOverlay
import com.joeblau.flashpaper.core.fx.FlashpaperLaunchAudioEngine
import com.joeblau.flashpaper.core.fx.FlashpaperLaunchBurnOverlay
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.music.SpotifyAuthorization
import kotlinx.coroutines.launch

/**
 * Primary launcher [ComponentActivity] hosting Flashpaper's edge-to-edge Compose UI:
 * - Installs Android 12+ SplashScreen and hands off seamlessly to [FlashpaperLaunchBurnOverlay].
 * - Handles verified Android App Links (`https://flashpaper.joeblau.com/invite/{token}`), Spotify PKCE OAuth
 *   callbacks (`com.joeblau.flashpaper.spotify://callback`), and tap-notification inbox deep links.
 * - Wraps the entire app in [FlashpaperTheme] -> [TouchVisualizerOverlay] -> [FlashpaperAppRoot]
 *   with [FlashpaperLaunchBurnOverlay] layered cleanly on top.
 */
class MainActivity : ComponentActivity() {

    private var openInboxRequestCount by mutableIntStateOf(0)
    private lateinit var phoneLinkStore: PendingPhoneLinkStore
    private var pendingPhoneLink by mutableStateOf<PendingPhoneLink?>(null)

    private val container: FlashpaperAppContainer
        get() = (application as FlashpaperApplication).container

    private val isContainerInitialized: Boolean
        get() = (application as? FlashpaperApplication)?.isContainerInitialized == true

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        preferHighestRefreshRate()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )

        phoneLinkStore = PendingPhoneLinkStore(
            getSharedPreferences(PendingPhoneLinkStore.PREFERENCES_NAME, MODE_PRIVATE),
        )
        phoneLinkStore.migrateDemoScopedToUnassigned(GoogleAuthRepository.DEFAULT_DEMO_UID)
        container.attachHostActivity(this)
        pendingPhoneLink = phoneLinkStore.pendingFor(cloudAccountUidForPhoneLinks())
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            val visualizerEnabled by container.cloud.preferencesRepository.visualizerEnabled
                .collectAsStateWithLifecycle()
            val authState by container.cloud.authRepository.authState.collectAsStateWithLifecycle()
            val cloudAccountUid = (authState as? AuthState.SignedIn)?.user?.uid
                ?.takeUnless { container.cloud.authRepository.isDemoSession() }
            var lastObservedSignedInUid by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(authState, cloudAccountUid) {
                when (val current = authState) {
                    is AuthState.Loading -> Unit
                    is AuthState.SignedOut -> {
                        openInboxRequestCount = 0
                        lastObservedSignedInUid = null
                        pendingPhoneLink = phoneLinkStore.pendingFor(cloudAccountUid)
                    }
                    is AuthState.SignedIn -> {
                        if (lastObservedSignedInUid != null && lastObservedSignedInUid != current.user.uid) {
                            openInboxRequestCount = 0
                        }
                        lastObservedSignedInUid = current.user.uid
                        pendingPhoneLink = phoneLinkStore.pendingFor(cloudAccountUid)
                    }
                }
            }
            var showBurnOverlay by rememberSaveable { mutableStateOf(true) }

            FlashpaperTheme {
                TouchVisualizerOverlay(enabled = visualizerEnabled) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        FlashpaperAppRoot(
                            container = container,
                            openInboxRequestCount = openInboxRequestCount,
                            onConsumeOpenInboxRequest = { openInboxRequestCount = 0 },
                            phoneLink = pendingPhoneLink?.url,
                            onDismissPhoneLink = ::dismissPhoneLink,
                        )
                        if (showBurnOverlay) {
                            val isLaunchingIntoCamera = authState is AuthState.SignedIn
                            LaunchedEffect(isLaunchingIntoCamera) {
                                if (isLaunchingIntoCamera) {
                                    FlashpaperLaunchAudioEngine.current?.attachOnFinish {}
                                }
                            }
                            FlashpaperLaunchBurnOverlay(
                                visible = true,
                                hapticsEngine = container.haptics,
                                fadeAudioForCameraHandoff = isLaunchingIntoCamera,
                                onFinished = { showBurnOverlay = false },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (isContainerInitialized) {
            container.attachHostActivity(this)
        }
        window?.decorView?.post {
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                container.cloud.peerPush.mediaForeground(true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A Spotify sign-in whose Custom Tab was dismissed never delivers a callback (callbacks
        // arrive through onNewIntent, before onResume), so end that abandoned attempt here.
        // Only touch spotifyClient if already initialized so cold onResume never eagerly creates it.
        if (isContainerInitialized) {
            container.attachHostActivity(this)
            if (container.isSpotifyClientInitialized) {
                container.spotifyClient.onAuthorizationHostResumed()
            }
        }
    }

    override fun onStop() {
        if (isContainerInitialized) {
            container.cloud.peerPush.mediaForeground(false)
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (isContainerInitialized) {
            container.detachHostActivity(this)
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun preferHighestRefreshRate() {
        runCatching {
            val activeWindow = window ?: return
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager?.defaultDisplay
            } ?: return
            val currentMode = activeDisplay.mode ?: return
            val supportedModes = activeDisplay.supportedModes ?: return
            val bestMode = supportedModes
                .asSequence()
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
                ?: return
            activeWindow.attributes = activeWindow.attributes.apply {
                preferredDisplayModeId = bestMode.modeId
                preferredRefreshRate = bestMode.refreshRate
            }
        }
    }

    private fun cloudAccountUidForPhoneLinks(): String? {
        val auth = container.cloud.authRepository
        return if (auth.isDemoSession()) null else auth.currentUidOrNull()
    }

    private fun savePhoneLink(link: String) {
        lifecycleScope.launch {
            val state = container.cloud.authRepository.awaitSessionRestored()
            val accountUid = if (container.cloud.authRepository.isDemoSession()) {
                null
            } else {
                (state as? AuthState.SignedIn)?.user?.uid
            }
            phoneLinkStore.save(accountUid, link)
            pendingPhoneLink = phoneLinkStore.pendingFor(cloudAccountUidForPhoneLinks())
        }
    }

    private fun dismissPhoneLink(url: String) {
        val pending = pendingPhoneLink?.takeIf { it.url == url } ?: return
        phoneLinkStore.clear(pending)
        pendingPhoneLink = phoneLinkStore.pendingFor(cloudAccountUidForPhoneLinks())
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val dataUri = intent.dataString
        val inviteCandidate = intent.getStringExtra(NotificationHelper.EXTRA_INVITE_URL) ?: dataUri
        val invite = inviteCandidate?.let { container.cloud.peerPush.canonicalPhoneLink(it) }
        if (invite != null) {
            savePhoneLink(invite)
            intent.removeExtra(NotificationHelper.EXTRA_INVITE_URL)
            intent.data = null
            return
        }

        // 1. Spotify PKCE OAuth redirect callback (`com.joeblau.flashpaper.spotify://callback`)
        if (!dataUri.isNullOrBlank() && SpotifyAuthorization.isCallbackUri(dataUri)) {
            lifecycleScope.launch {
                container.spotifyClient.completeAuthorization(callbackUri = dataUri)
            }
            return
        }

        // 2. Verified App Links or invite notification deep link (`https://flashpaper.joeblau.com/invite/{token}`)
        val canonicalInvite = InviteLinkParser.canonicalizeInviteUrl(inviteCandidate)
        if (canonicalInvite != null) {
            intent.removeExtra(NotificationHelper.EXTRA_INVITE_URL)
            intent.data = null
            lifecycleScope.launch {
                val groups = container.cloud.groupRepository
                groups.invitationInbox.enqueue(
                    inviteUrl = canonicalInvite,
                    opened = true,
                    requireConfirmation = true,
                )
            }
            return
        }

        // 3. Incoming Tap notification deep link -> open Playback deck
        if (intent.getBooleanExtra(NotificationHelper.EXTRA_OPEN_INBOX, false)) {
            intent.removeExtra(NotificationHelper.EXTRA_OPEN_INBOX)
            openInboxRequestCount += 1
        }
    }
}
