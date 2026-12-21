package com.joeblau.flashpaper.feature.menu

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.music.MusicPreferenceStore
import com.joeblau.flashpaper.core.music.MusicProviderCoordinator
import com.joeblau.flashpaper.core.music.MusicProviderMeta
import com.joeblau.flashpaper.core.music.ProviderBadgeIcon
import com.joeblau.flashpaper.core.music.SpotifyAuthAndApiClient
import com.joeblau.flashpaper.core.music.SpotifyError
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Outcome of initiating Spotify account connection.
 */
enum class SpotifyConnectOutcome {
    /** Connection completed inline and refresh token is persisted. */
    CONNECTED,

    /** External Custom Tab / Spotify OAuth screen launched; completion arrives via deep link. */
    AUTHORIZATION_LAUNCHED,

    /** User dismissed the sign-in flow intentionally (no error banner or error haptic). */
    CANCELLED,
}

/**
 * Account connection contract decoupling [MusicSettingsController] from Android Custom Tabs and
 * OkHttp internals so music settings behavior is 100% deterministic in JVM unit tests.
 */
interface SpotifyAccountConnector {
    val isConnected: StateFlow<Boolean>
    val isConnecting: StateFlow<Boolean>
    val isConfigured: Boolean
    suspend fun connect(): Result<SpotifyConnectOutcome>
    suspend fun disconnect(): Result<Unit>
    fun cancelPendingIfNeeded() {}
}

/**
 * Production [SpotifyAccountConnector] backed by `:core:music`'s [SpotifyAuthAndApiClient].
 */
class SpotifyClientAccountConnector(
    private val spotifyClient: SpotifyAuthAndApiClient,
    private val context: Context,
) : SpotifyAccountConnector {
    override val isConnected: StateFlow<Boolean>
        get() = spotifyClient.connectedState

    override val isConnecting: StateFlow<Boolean>
        get() = spotifyClient.isConnecting

    override val isConfigured: Boolean
        get() = spotifyClient.isConfigured

    override suspend fun connect(): Result<SpotifyConnectOutcome> {
        // A rejected begin means another attempt is already in flight: report it without cancelling it.
        val authorization = try {
            spotifyClient.beginAuthorization()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return try {
            if (spotifyClient.launchAuthorizationInCustomTab(context, authorization)) {
                Result.success(SpotifyConnectOutcome.AUTHORIZATION_LAUNCHED)
            } else {
                spotifyClient.cancelAuthorization(authorization)
                Result.failure(SpotifyError.Unavailable)
            }
        } catch (e: CancellationException) {
            spotifyClient.cancelAuthorization(authorization)
            throw e
        } catch (t: Throwable) {
            spotifyClient.cancelAuthorization(authorization)
            Result.failure(t)
        }
    }

    override suspend fun disconnect(): Result<Unit> = try {
        spotifyClient.disconnectAndFlush()
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

    override fun cancelPendingIfNeeded() {
        spotifyClient.onAuthorizationHostResumed()
    }
}

/**
 * Immutable UI state for [MusicSettingsScreen] and the Music row in [MenuScreen].
 */
data class MusicSettingsUiState(
    val preference: MusicProviderType = MusicProviderType.AUTOMATIC,
    val resolvedProvider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC,
    val spotifyConnected: Boolean = false,
    val spotifyConnecting: Boolean = false,
    val spotifyConfigured: Boolean = true,
    val hasNotificationAccess: Boolean = false,
    val youtubeMusicInstalled: Boolean = false,
    val spotifyInstalled: Boolean = false,
    val statusMessage: String? = null,
) {
    /** Subtitle shown under the `Automatic` row when `Automatic` is selected (exact Apple copy). */
    val automaticSubtitle: String?
        get() = if (preference == MusicProviderType.AUTOMATIC) {
            "Using ${MusicProviderMeta.title(resolvedProvider)}"
        } else {
            null
        }

    /** Subtitle shown in the Main Menu's Music row (exact Apple formula). */
    val menuRowSubtitle: String
        get() = if (preference == MusicProviderType.AUTOMATIC) {
            "Automatic · ${MusicProviderMeta.title(resolvedProvider)}"
        } else {
            MusicProviderMeta.title(resolvedProvider)
        }

    /** Section 0 explanatory footer matching `MusicSettingsViewController.swift:44`. */
    val providerFooterText: String
        get() = "Automatic checks YouTube Music and connected Spotify playback when you open the music panel. Choose an app to always use it."

    /** Section 1 explanatory footer matching `MusicSettingsViewController.swift:46-49`. */
    val spotifyFooterText: String
        get() {
            val info = if (spotifyConnected) {
                "Flashpaper can read your current track and control Spotify playback. Only songs you select are shared as links."
            } else {
                "Connect to show what’s playing and control playback. Spotify asks for permission through your browser or Spotify app."
            }
            return listOfNotNull(
                statusMessage?.takeIf { it.isNotBlank() },
                info,
            ).joinToString("\n\n")
        }
}

/**
 * Stateful controller implementing `MusicSettingsViewController.swift` with 1:1 parity:
 * - Selecting a provider clears any stale frozen attachment before persisting the preference.
 * - Interactions are disabled while Spotify OAuth is in flight (`isConnecting`).
 * - Exact haptics: `.selection` on row/button taps, `.success` on connect/disconnect success,
 *   `.error` on failure, and silent cancellation on user-cancelled sign-in.
 */
class MusicSettingsController(
    private val preferenceStore: MusicPreferenceStore,
    private val spotifyConnector: SpotifyAccountConnector,
    private val haptics: HapticsEngine? = null,
    private val notificationAccessProvider: () -> Boolean = { false },
    private val youtubeMusicPlayingProvider: () -> Boolean = { false },
    private val youtubeMusicInstalledProvider: () -> Boolean = { false },
    private val spotifyInstalledProvider: () -> Boolean = { false },
    private val otherAudioPlayingProvider: () -> Boolean = { false },
    private val onAttachmentCleared: () -> Unit = {},
    scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class EnvironmentSnapshot(
        val hasNotificationAccess: Boolean = false,
        val youtubeMusicPlaying: Boolean = false,
        val youtubeMusicInstalled: Boolean = false,
        val spotifyInstalled: Boolean = false,
        val otherAudioPlaying: Boolean = false,
    )

    private var statusMessage: String? = null
    private var lastObservedSpotifyConnected: Boolean = spotifyConnector.isConnected.value

    // When a coroutine scope is supplied (UI), defer PackageManager/AudioManager/Settings.Secure
    // Binder IPCs off the Main Thread via Dispatchers.IO; when null (unit tests), read inline.
    @Volatile
    private var cachedEnv: EnvironmentSnapshot = if (scope == null) {
        readEnvironmentSnapshot()
    } else {
        EnvironmentSnapshot()
    }

    private val _uiState = MutableStateFlow(buildUiState())
    val uiState: StateFlow<MusicSettingsUiState> = _uiState.asStateFlow()

    init {
        if (scope != null) {
            scope.launch {
                refreshEnvironmentAsync()
            }
        }
        scope?.launch {
            preferenceStore.preference.collectLatest {
                publish()
            }
        }
        scope?.launch {
            spotifyConnector.isConnected.collectLatest { connected ->
                if (connected != lastObservedSpotifyConnected) {
                    val becameConnected = !lastObservedSpotifyConnected && connected
                    lastObservedSpotifyConnected = connected
                    statusMessage = null
                    if (becameConnected) {
                        haptics?.play(HapticCue.SUCCESS)
                    }
                }
                publish()
            }
        }
        scope?.launch {
            spotifyConnector.isConnecting.collectLatest {
                publish()
            }
        }
    }

    /**
     * Selects a preferred music provider (`Automatic`, `YouTube Music`, or `Spotify`).
     * Clears any previously attached song when switching to a different provider.
     */
    suspend fun selectProvider(provider: MusicProviderType) {
        if (spotifyConnector.isConnecting.value) return
        haptics?.play(HapticCue.SELECTION)
        if (preferenceStore.preference.value != provider) {
            onAttachmentCleared()
            preferenceStore.setPreference(provider)
        }
        statusMessage = null
        if (provider == MusicProviderType.AUTOMATIC) {
            cachedEnv = withContext(ioDispatcher) { readEnvironmentSnapshot() }
        }
        publish()
    }

    /**
     * Initiates Spotify OAuth connection.
     * Emits `.selection` on tap, `.success` on immediate connect, `.error` + status message on
     * error, and stays silent on user cancellation (`SpotifyError.Cancelled` / `CANCELLED`).
     */
    suspend fun connectSpotify() {
        if (spotifyConnector.isConnecting.value || spotifyConnector.isConnected.value) return
        haptics?.play(HapticCue.SELECTION)
        statusMessage = null
        publish()

        val result = try {
            spotifyConnector.connect()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

        result.fold(
            onSuccess = { outcome ->
                when (outcome) {
                    SpotifyConnectOutcome.CONNECTED -> {
                        lastObservedSpotifyConnected = true
                        statusMessage = null
                        haptics?.play(HapticCue.SUCCESS)
                    }
                    SpotifyConnectOutcome.AUTHORIZATION_LAUNCHED,
                    SpotifyConnectOutcome.CANCELLED,
                    -> {
                        // Silent when Custom Tab launches or user cancels login.
                    }
                }
            },
            onFailure = { error ->
                if (error is SpotifyError.Cancelled) {
                    // Exact Apple parity: ASWebAuthenticationSessionError.canceledLogin is silent.
                } else {
                    statusMessage = (error as? SpotifyError)?.message
                        ?: "Couldn’t connect to Spotify. Try again."
                    haptics?.play(HapticCue.ERROR)
                }
            },
        )
        publish()
    }

    /**
     * Disconnects the stored Spotify session and clears any Spotify attachment.
     */
    suspend fun disconnectSpotify() {
        if (spotifyConnector.isConnecting.value || !spotifyConnector.isConnected.value) return
        haptics?.play(HapticCue.SELECTION)
        statusMessage = null
        publish()

        val result = try {
            spotifyConnector.disconnect()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

        result.fold(
            onSuccess = {
                lastObservedSpotifyConnected = false
                onAttachmentCleared()
                statusMessage = null
                haptics?.play(HapticCue.SUCCESS)
            },
            onFailure = {
                statusMessage = "Couldn’t remove the Spotify connection. Try again."
                haptics?.play(HapticCue.ERROR)
            },
        )
        publish()
    }

    /**
     * Refreshes notification listener permission state, installed providers, and resolved provider.
     */
    fun refreshEnvironment() {
        cachedEnv = readEnvironmentSnapshot()
        publish()
    }

    /**
     * Offloads PackageManager/AudioManager/Settings.Secure queries onto [ioDispatcher] and
     * updates UI state. Invoked automatically on `ON_RESUME` and initial setup.
     */
    suspend fun refreshEnvironmentAsync() {
        cachedEnv = withContext(ioDispatcher) { readEnvironmentSnapshot() }
        publish()
    }

    private fun readEnvironmentSnapshot(): EnvironmentSnapshot = EnvironmentSnapshot(
        hasNotificationAccess = notificationAccessProvider(),
        youtubeMusicPlaying = youtubeMusicPlayingProvider(),
        youtubeMusicInstalled = youtubeMusicInstalledProvider(),
        spotifyInstalled = spotifyInstalledProvider(),
        otherAudioPlaying = otherAudioPlayingProvider(),
    )

    private fun publish() {
        _uiState.value = buildUiState()
    }

    private fun buildUiState(): MusicSettingsUiState {
        val env = cachedEnv
        val preference = preferenceStore.preference.value
        val connected = spotifyConnector.isConnected.value
        val connecting = spotifyConnector.isConnecting.value
        val resolved = MusicProviderCoordinator.resolveProvider(
            preference = preference,
            youtubeMusicPlaying = env.youtubeMusicPlaying,
            spotifyConnected = connected,
            youtubeMusicInstalled = env.youtubeMusicInstalled,
            spotifyInstalled = env.spotifyInstalled,
            otherAudioPlaying = env.otherAudioPlaying,
        )
        return MusicSettingsUiState(
            preference = preference,
            resolvedProvider = resolved,
            spotifyConnected = connected,
            spotifyConnecting = connecting,
            spotifyConfigured = spotifyConnector.isConfigured,
            hasNotificationAccess = env.hasNotificationAccess,
            youtubeMusicInstalled = env.youtubeMusicInstalled,
            spotifyInstalled = env.spotifyInstalled,
            statusMessage = statusMessage,
        )
    }
}

/**
 * Stateful `Menu -> Music` entrypoint wired to [MusicSettingsController] with automatic
 * `ON_RESUME` environment refresh for Android Notification Listener & Spotify OAuth return.
 */
@Composable
fun MusicSettingsScreen(
    controller: MusicSettingsController,
    onNavigateBack: () -> Unit,
    onOpenNotificationAccessSettings: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by controller.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            controller.refreshEnvironmentAsync()
        }
    }

    MusicSettingsScreen(
        uiState = uiState,
        onSelectPreference = { provider ->
            scope.launch {
                controller.selectProvider(provider)
            }
        },
        onConnectSpotify = {
            scope.launch {
                controller.connectSpotify()
            }
        },
        onDisconnectSpotify = {
            scope.launch {
                controller.disconnectSpotify()
            }
        },
        onOpenNotificationAccessSettings = {
            haptics?.play(HapticCue.SELECTION)
            if (onOpenNotificationAccessSettings != null) {
                onOpenNotificationAccessSettings()
            } else {
                YouTubeMusicController.openNotificationListenerSettings(context)
            }
        },
        onNavigateBack = onNavigateBack,
        modifier = modifier,
    )
}

/**
 * Stateless `Menu -> Music` screen mirroring `MusicSettingsViewController.swift`:
 * - Section 0 ("Music app"): Automatic (with live `"Using <Provider>"` subtitle), YouTube Music,
 *   and Spotify rows with crisp [ProviderBadgeIcon] badges and selection checkmarks.
 * - Section 1 ("Spotify account"): Live `Connected` green badge + `Disconnect` or `Connect Spotify`
 *   / `Connecting…` with exact status & explanatory footer copy.
 * - Section 2 ("YouTube Music access"): Android Notification Listener helper card explaining why
 *   session access is requested and deep-linking to Notification Access settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicSettingsScreen(
    uiState: MusicSettingsUiState,
    onSelectPreference: (MusicProviderType) -> Unit,
    onConnectSpotify: () -> Unit,
    onDisconnectSpotify: () -> Unit,
    onOpenNotificationAccessSettings: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            TopAppBar(
                title = { Text("Music", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = FlashpaperColors.BackgroundDark,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                ),
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // Section 0: Music app
            MenuSectionGroup(
                header = "Music app",
                footer = uiState.providerFooterText,
            ) {
                val providers = MusicProviderType.entries
                providers.forEachIndexed { index, provider ->
                    val isSelected = provider == uiState.preference
                    val subtitle = if (provider == MusicProviderType.AUTOMATIC) {
                        uiState.automaticSubtitle
                    } else {
                        null
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 58.dp)
                            .clickable(
                                enabled = !uiState.spotifyConnecting,
                                role = Role.RadioButton,
                                onClick = { onSelectPreference(provider) },
                            )
                            .semantics { selected = isSelected }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProviderBadgeIcon(
                            provider = provider,
                            size = 32.dp,
                            cornerRadius = 7.dp,
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = MusicProviderMeta.title(provider),
                                color = Color.White.copy(
                                    alpha = if (uiState.spotifyConnecting) 0.55f else 1f,
                                ),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            if (subtitle != null) {
                                Text(
                                    text = subtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected",
                                tint = FlashpaperColors.SelectionBlue,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    if (index < providers.lastIndex) {
                        MenuDivider(startPadding = 62.dp)
                    }
                }
            }

            // Section 1: Spotify account
            MenuSectionGroup(
                header = "Spotify account",
                footer = uiState.spotifyFooterText,
            ) {
                if (uiState.spotifyConnected) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = FlashpaperColors.ExportSuccessGreen,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "Connected",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    MenuDivider(startPadding = 16.dp)
                }

                val actionLabel = when {
                    uiState.spotifyConnected -> "Disconnect"
                    uiState.spotifyConnecting -> "Connecting…"
                    else -> "Connect Spotify"
                }
                val actionColor = if (uiState.spotifyConnected) {
                    FlashpaperColors.RecordCrimson
                } else {
                    FlashpaperColors.SelectionBlue
                }
                val canClickAction = !uiState.spotifyConnecting &&
                    (uiState.spotifyConnected || uiState.spotifyConfigured)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(
                            enabled = canClickAction,
                            role = Role.Button,
                            onClick = {
                                if (uiState.spotifyConnected) {
                                    onDisconnectSpotify()
                                } else {
                                    onConnectSpotify()
                                }
                            },
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (uiState.spotifyConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = FlashpaperColors.SelectionBlue,
                        )
                    }
                    Text(
                        text = actionLabel,
                        color = actionColor.copy(alpha = if (canClickAction) 1f else 0.55f),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Section 2: YouTube Music Notification Listener Helper Card
            YouTubeMusicAccessHelperCard(
                hasNotificationAccess = uiState.hasNotificationAccess,
                onOpenSettings = onOpenNotificationAccessSettings,
            )
        }
    }
}

@Composable
private fun YouTubeMusicAccessHelperCard(
    hasNotificationAccess: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "YOUTUBE MUSIC ACCESS",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = FlashpaperColors.SurfaceDark,
            border = if (!hasNotificationAccess) {
                BorderStroke(1.dp, FlashpaperColors.YouTubeMusicRed.copy(alpha = 0.35f))
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = if (hasNotificationAccess) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.NotificationsActive
                        },
                        contentDescription = null,
                        tint = if (hasNotificationAccess) {
                            FlashpaperColors.ExportSuccessGreen
                        } else {
                            FlashpaperColors.YouTubeMusicRed
                        },
                        modifier = Modifier.size(24.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (hasNotificationAccess) {
                                "Now Playing access enabled"
                            } else {
                                "Allow Now Playing access"
                            },
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (hasNotificationAccess) {
                                "Flashpaper can sync with YouTube Music playback."
                            } else {
                                "Required to detect and control YouTube Music sessions on Android."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp,
                        )
                    }
                }

                Button(
                    onClick = onOpenSettings,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (hasNotificationAccess) {
                            FlashpaperColors.SurfaceElevatedDark
                        } else {
                            FlashpaperColors.SelectionBlue
                        },
                        contentColor = Color.White,
                    ),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (hasNotificationAccess) {
                            "Manage Notification Access"
                        } else {
                            "Open Notification Access Settings"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Rounded.NorthEast,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Text(
            text = "Allows Flashpaper to read the active YouTube Music session and control play, pause, and seek. Flashpaper never reads your notifications.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}
