package com.joeblau.flashpaper.feature.menu

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.findActivity
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferences
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSettingsMetadata
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import com.joeblau.flashpaper.core.sensors.WeatherAttribution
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
 * Exact 1:1 sensor accent tint colors matching Apple's `GroupSensorControls` & `SensorSettingsViewController`.
 */
fun sensorAccentColor(setting: SensorSetting): Color = when (setting) {
    SensorSetting.MOTION -> FlashpaperColors.SensorMotionYellow
    SensorSetting.WEATHER -> FlashpaperColors.SensorWeatherGreen
    SensorSetting.LOCATION -> FlashpaperColors.SensorLocationMint
    SensorSetting.LOCK -> FlashpaperColors.SensorLockPurple
}

/**
 * Leading icon for each capture sensor row matching Flashpaper's camera sensor pills.
 */
fun sensorIcon(setting: SensorSetting): ImageVector = when (setting) {
    SensorSetting.MOTION -> Icons.AutoMirrored.Rounded.DirectionsWalk
    SensorSetting.WEATHER -> Icons.Rounded.WbSunny
    SensorSetting.LOCATION -> Icons.Rounded.LocationOn
    SensorSetting.LOCK -> Icons.Rounded.Settings
}

/**
 * Persistence contract for global sensor pause & consent state.
 * Global pauses hide sharing across all groups WITHOUT clearing per-group bitmasks.
 */
interface SensorGlobalSharingStore {
    val globalPauses: StateFlow<GlobalSensorPauses>
    suspend fun setGlobalSharing(setting: SensorSetting, enabled: Boolean): GlobalSensorPauses
}

/**
 * Pure helper applying global sharing toggles to [GlobalSensorPauses] with exact Apple semantics:
 * - [SensorSetting.LOCK] is unaffected (always allowed).
 * - Turning [SensorSetting.WEATHER] on grants explicit weather consent (`hasWeatherConsent = true`,
 *   `weatherPaused = false`); turning it off pauses weather without revoking per-group choices.
 */
fun GlobalSensorPauses.withGlobalSharing(
    setting: SensorSetting,
    enabled: Boolean,
): GlobalSensorPauses = when (setting) {
    SensorSetting.MOTION -> copy(
        motionPaused = !enabled,
        hasMotionConsent = if (enabled) true else hasMotionConsent,
    )
    SensorSetting.WEATHER -> copy(
        weatherPaused = !enabled,
        hasWeatherConsent = if (enabled) true else hasWeatherConsent,
    )
    SensorSetting.LOCATION -> copy(
        locationPaused = !enabled,
        hasLocationConsent = if (enabled) true else hasLocationConsent,
    )
    SensorSetting.LOCK -> this
}

/**
 * Production adapter backing [SensorGlobalSharingStore] with `:core:model`'s [AppPreferencesRepository].
 */
class AppPreferencesSensorGlobalSharingStore(
    private val appPreferences: AppPreferencesRepository,
) : SensorGlobalSharingStore {
    override val globalPauses: StateFlow<GlobalSensorPauses>
        get() = appPreferences.globalSensorPauses

    override suspend fun setGlobalSharing(
        setting: SensorSetting,
        enabled: Boolean,
    ): GlobalSensorPauses {
        if (setting == SensorSetting.LOCK) return appPreferences.globalSensorPauses.value
        appPreferences.updateGlobalSensorPauses { current ->
            current.withGlobalSharing(setting, enabled)
        }
        return appPreferences.globalSensorPauses.value
    }
}

/**
 * Production adapter backing [SensorGlobalSharingStore] with `:core:sensors`'s [GroupCapturePreferencesStore].
 */
class GroupPreferencesSensorGlobalSharingStore(
    private val store: GroupCapturePreferencesStore,
    scope: CoroutineScope,
    private val accountUid: String,
    initial: GlobalSensorPauses = GlobalSensorPauses(),
) : SensorGlobalSharingStore {
    init {
        require(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid(accountUid)) {
            "Sensor global sharing store requires a real authenticated account UID."
        }
    }
    private val _globalPauses = MutableStateFlow(initial)
    override val globalPauses: StateFlow<GlobalSensorPauses> = _globalPauses.asStateFlow()

    init {
        scope.launch {
            store.observeGlobalPauses(accountUid).collectLatest { pauses ->
                _globalPauses.value = pauses
            }
        }
    }

    override suspend fun setGlobalSharing(
        setting: SensorSetting,
        enabled: Boolean,
    ): GlobalSensorPauses {
        val updated = store.setGlobalSharing(accountUid, setting, enabled)
        _globalPauses.value = updated
        return updated
    }
}

/**
 * Deterministic in-memory [SensorGlobalSharingStore] for JVM unit tests and previews.
 */
class InMemorySensorGlobalSharingStore(
    initial: GlobalSensorPauses = GlobalSensorPauses(),
) : SensorGlobalSharingStore {
    private val _globalPauses = MutableStateFlow(initial)
    override val globalPauses: StateFlow<GlobalSensorPauses> = _globalPauses.asStateFlow()

    override suspend fun setGlobalSharing(
        setting: SensorSetting,
        enabled: Boolean,
    ): GlobalSensorPauses {
        val updated = _globalPauses.value.withGlobalSharing(setting, enabled)
        _globalPauses.value = updated
        return updated
    }
}

/**
 * Active explicit consent confirmation prompt displayed before enabling a sensor.
 */
data class SensorConsentDialogState(
    val setting: SensorSetting,
    val prompt: SensorSharingPrompt,
    val access: SensorAccess,
) {
    val title: String get() = prompt.title
    val message: String get() = prompt.formattedMessage(access)
    val confirmLabel: String get() = prompt.actionLabel
    val cancelLabel: String get() = prompt.cancelLabel
}

/**
 * Presentation model for a single row in `Menu -> Sensors`.
 */
data class SensorRowState(
    val setting: SensorSetting,
    val title: String,
    val subtitle: String?,
    val access: SensorAccess,
    val isGloballyAllowed: Boolean,
) {
    val isSwitchEnabled: Boolean
        get() = access != SensorAccess.UNAVAILABLE

    val isSwitchChecked: Boolean
        get() = access == SensorAccess.AUTHORIZED && isGloballyAllowed
}

/**
 * Immutable UI state for [SensorSettingsScreen].
 */
data class SensorSettingsUiState(
    val rows: List<SensorRowState> = emptyList(),
    val globalPauses: GlobalSensorPauses = GlobalSensorPauses(),
    val pendingAccess: SensorSetting? = null,
    val consentDialog: SensorConsentDialogState? = null,
    val weatherAttribution: WeatherAttribution = WeatherAttribution(),
)

/**
 * OS-level side-effect actions requested by [SensorSettingsController].
 */
sealed interface SensorSettingsAction {
    data class RequestPermission(val setting: SensorSetting) : SensorSettingsAction
    data object OpenAppSettings : SensorSettingsAction
}

/**
 * Exact 1:1 port of Apple's `SensorSettingsViewController` toggle-revert-before-confirm state machine:
 * - Turning a sensor OFF pauses global sharing across all groups while preserving per-group bitmasks.
 * - Turning a sensor ON keeps the switch visually OFF until consent & OS authorization succeed.
 * - Weather ALWAYS requires explicit consent (`SensorSharingPrompt.WEATHER`) even when OS location
 *   permission is [SensorAccess.NOT_DETERMINED], because weather can share a coarse ~11 km grid area
 *   even when map sharing is off.
 * - Returning from OS permission dialogs or Android App Settings calls [refreshPermissions] to
 *   auto-enable any [pendingAccess] sensor that became [SensorAccess.AUTHORIZED].
 */
class SensorSettingsController(
    private val sharingStore: SensorGlobalSharingStore,
    private val accessProvider: (SensorSetting) -> SensorAccess,
    private val haptics: HapticsEngine? = null,
    private val onAction: (SensorSettingsAction) -> Unit = {},
    private val weatherAttribution: WeatherAttribution = WeatherAttribution(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    scope: CoroutineScope? = null,
) {
    private var pendingAccess: SensorSetting? = null
    private var consentDialog: SensorConsentDialogState? = null
    @Volatile
    private var cachedAccess: Map<SensorSetting, SensorAccess> = readAllAccess()

    private val _uiState = MutableStateFlow(buildUiState(sharingStore.globalPauses.value))
    val uiState: StateFlow<SensorSettingsUiState> = _uiState.asStateFlow()

    init {
        scope?.launch {
            sharingStore.globalPauses.collectLatest { pauses -> publish(pauses) }
        }
    }

    /**
     * Handles a user switch toggle request for [setting].
     * When [desiredChecked] is `true`, the switch remains visually unchecked until consent and
     * OS authorization succeed (exact Apple toggle-revert-before-confirm parity).
     */
    suspend fun onToggleRequested(setting: SensorSetting, desiredChecked: Boolean) {
        if (setting == SensorSetting.LOCK) return
        if (!desiredChecked) {
            if (pendingAccess == setting) {
                pendingAccess = null
            }
            if (consentDialog?.setting == setting) {
                consentDialog = null
            }
            haptics?.play(HapticCue.SELECTION)
            val updatedPauses = sharingStore.setGlobalSharing(setting, enabled = false)
            publish(updatedPauses)
            return
        }

        // Guard against duplicate dialogs while one is already presented.
        if (consentDialog != null) return

        // Returning from Settings with "Ask every time" can leave access undecided;
        // a new tap supersedes that pending request even for a different sensor.
        pendingAccess = null
        val access = queryAndCacheAccess(setting)
        if (access == SensorAccess.UNAVAILABLE) {
            publish(sharingStore.globalPauses.value)
            return
        }

        if (!SensorSharingPrompt.requiresConsentDialog(setting, access)) {
            haptics?.play(HapticCue.SELECTION)
            requestAccess(setting)
            return
        }

        val prompt = SensorSharingPrompt.forSetting(setting) ?: return
        consentDialog = SensorConsentDialogState(
            setting = setting,
            prompt = prompt,
            access = access,
        )
        publish(sharingStore.globalPauses.value)
    }

    /**
     * Handles user decision inside [SensorSharingConsentDialog].
     */
    suspend fun onConsentDecision(approved: Boolean) {
        val activeDialog = consentDialog ?: return
        consentDialog = null
        if (!approved) {
            haptics?.play(HapticCue.CANCEL)
            publish(sharingStore.globalPauses.value)
            return
        }
        haptics?.play(HapticCue.SELECTION)
        requestAccess(activeDialog.setting)
    }

    /**
     * Executes OS permission or immediate global enablement for [setting] after consent approval
     * (or direct OS prompt for Motion/Location when [SensorAccess.NOT_DETERMINED]).
     */
    suspend fun requestAccess(setting: SensorSetting) {
        if (setting == SensorSetting.LOCK) return
        when (queryAndCacheAccess(setting)) {
            SensorAccess.AUTHORIZED -> {
                val updatedPauses = sharingStore.setGlobalSharing(setting, enabled = true)
                haptics?.play(HapticCue.SUCCESS)
                publish(updatedPauses)
            }
            SensorAccess.NOT_DETERMINED -> {
                pendingAccess = setting
                publish(sharingStore.globalPauses.value)
                onAction(SensorSettingsAction.RequestPermission(setting))
            }
            SensorAccess.DENIED -> {
                pendingAccess = setting
                publish(sharingStore.globalPauses.value)
                onAction(SensorSettingsAction.OpenAppSettings)
            }
            SensorAccess.UNAVAILABLE -> {
                publish(sharingStore.globalPauses.value)
            }
        }
    }

    /**
     * Re-evaluates live OS permissions off the Main Thread (invoked on screen resume and after
     * permission callbacks). Automatically activates [pendingAccess] when OS authorization
     * transitions to [SensorAccess.AUTHORIZED].
     */
    suspend fun refreshPermissions() {
        val refreshed = withContext(ioDispatcher) { readAllAccess() }
        cachedAccess = refreshed
        var latestPauses = sharingStore.globalPauses.value
        val pending = pendingAccess
        if (pending != null) {
            val status = refreshed[pending] ?: withContext(ioDispatcher) { accessProvider(pending) }
            if (status != SensorAccess.NOT_DETERMINED) {
                pendingAccess = null
                if (status == SensorAccess.AUTHORIZED) {
                    latestPauses = sharingStore.setGlobalSharing(pending, enabled = true)
                    haptics?.play(HapticCue.SUCCESS)
                }
            }
        }
        publish(latestPauses)
    }

    private suspend fun queryAndCacheAccess(setting: SensorSetting): SensorAccess {
        val status = withContext(ioDispatcher) { accessProvider(setting) }
        cachedAccess = cachedAccess + (setting to status)
        return status
    }

    private fun readAllAccess(): Map<SensorSetting, SensorAccess> =
        SensorSettingsMetadata.SETTINGS_ROW_ORDER.associateWith { accessProvider(it) }

    private fun publish(pauses: GlobalSensorPauses) {
        _uiState.value = buildUiState(pauses)
    }

    private fun buildUiState(pauses: GlobalSensorPauses): SensorSettingsUiState {
        val accessSnapshot = cachedAccess
        val rows = SensorSettingsMetadata.SETTINGS_ROW_ORDER.map { setting ->
            val access = accessSnapshot[setting] ?: SensorAccess.UNAVAILABLE
            SensorRowState(
                setting = setting,
                title = SensorSettingsMetadata.settingsRowTitle(setting),
                subtitle = SensorSettingsMetadata.settingsRowSubtitle(setting, access),
                access = access,
                isGloballyAllowed = GroupCapturePreferences.isGloballyAllowed(setting, pauses),
            )
        }
        return SensorSettingsUiState(
            rows = rows,
            globalPauses = pauses,
            pendingAccess = pendingAccess,
            consentDialog = consentDialog,
            weatherAttribution = weatherAttribution,
        )
    }
}

@Volatile
private var cachedHasAccelerometerHardware: Boolean? = null

/**
 * Resolves live Android hardware availability and runtime permission state for [setting].
 */
fun resolveAndroidSensorAccess(
    context: Context,
    setting: SensorSetting,
    hasRequestedBefore: Boolean = false,
    activity: Activity? = context.findActivity(),
): SensorAccess {
    val appContext = context.applicationContext
    return when (setting) {
        SensorSetting.MOTION -> {
            val hasAccelerometer = cachedHasAccelerometerHardware ?: run {
                val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                (sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null).also {
                    cachedHasAccelerometerHardware = it
                }
            }
            if (!hasAccelerometer) {
                SensorAccess.UNAVAILABLE
            } else if (
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACTIVITY_RECOGNITION,
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                SensorAccess.AUTHORIZED
            } else {
                val showRationale = activity?.let {
                    runCatching {
                        ActivityCompat.shouldShowRequestPermissionRationale(
                            it,
                            Manifest.permission.ACTIVITY_RECOGNITION,
                        )
                    }.getOrDefault(false)
                } ?: false
                if (hasRequestedBefore && !showRationale) {
                    SensorAccess.DENIED
                } else {
                    SensorAccess.NOT_DETERMINED
                }
            }
        }
        SensorSetting.WEATHER, SensorSetting.LOCATION -> {
            val hasFine = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val showRationale = activity?.let {
                runCatching {
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        it,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                    ) || ActivityCompat.shouldShowRequestPermissionRationale(
                        it,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                }.getOrDefault(false)
            } ?: false
            when {
                hasFine || hasCoarse -> SensorAccess.AUTHORIZED
                hasRequestedBefore && !showRationale -> SensorAccess.DENIED
                else -> SensorAccess.NOT_DETERMINED
            }
        }
        SensorSetting.LOCK -> SensorAccess.AUTHORIZED
    }
}

/**
 * Reusable explicit consent dialog mirroring Apple's `SensorSharingPrompt.alert(...)`.
 * Shared between `Menu -> Sensors` and Onboarding Weather setup.
 */
@Composable
fun SensorSharingConsentDialog(
    dialogState: SensorConsentDialogState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(
                text = dialogState.title,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Text(
                text = dialogState.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dialogState.cancelLabel, color = Color.White)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = dialogState.confirmLabel,
                    color = sensorAccentColor(dialogState.setting),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}

/**
 * Stateful `Menu -> Sensors` entrypoint wired to [SensorSettingsController] with automatic
 * `ON_RESUME` permission refresh.
 */
@Composable
fun SensorSettingsScreen(
    controller: SensorSettingsController,
    onNavigateBack: () -> Unit,
    onOpenWeatherDataSources: () -> Unit,
    onOpenAppSettings: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by controller.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            controller.refreshPermissions()
        }
    }

    SensorSettingsScreen(
        uiState = uiState,
        onToggleSensor = { setting, desiredChecked ->
            scope.launch {
                controller.onToggleRequested(setting, desiredChecked)
            }
        },
        onConsentDecision = { approved ->
            scope.launch {
                controller.onConsentDecision(approved)
            }
        },
        onOpenAppSettings = {
            haptics?.play(HapticCue.TAP)
            if (onOpenAppSettings != null) {
                onOpenAppSettings()
            } else {
                openAndroidAppSettings(context)
            }
        },
        onOpenWeatherDataSources = {
            haptics?.play(HapticCue.TAP)
            onOpenWeatherDataSources()
        },
        onNavigateBack = onNavigateBack,
        modifier = modifier,
    )
}

/**
 * Stateless `Menu -> Sensors` screen matching `SensorSettingsViewController.swift` 1:1:
 * - Section 0 ("Share with groups"): Motion Activity (Yellow #FFD60A), Local Weather (Green #30D158),
 *   Map Location (Mint #63E6E2).
 * - Section 1 ("Permissions"): Open Android Settings + Location Services explanation.
 * - Section 2 ("Google Weather"): Data Sources attribution entry.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SensorSettingsScreen(
    uiState: SensorSettingsUiState,
    onToggleSensor: (SensorSetting, Boolean) -> Unit,
    onConsentDecision: (Boolean) -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenWeatherDataSources: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            TopAppBar(
                title = { Text("Sensors", fontWeight = FontWeight.SemiBold) },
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
            // Section 0: Share with groups (exact Apple camera order & tint colors)
            MenuSectionGroup(
                header = SensorSettingsMetadata.SECTION_SHARE_HEADER,
                footer = SensorSettingsMetadata.SECTION_SHARE_FOOTER,
            ) {
                uiState.rows.forEachIndexed { index, row ->
                    val accent = sensorAccentColor(row.setting)
                    MenuToggleRow(
                        title = row.title,
                        subtitle = row.subtitle,
                        icon = sensorIcon(row.setting),
                        iconTint = accent,
                        checked = row.isSwitchChecked,
                        enabled = row.isSwitchEnabled,
                        checkedTrackColor = accent,
                        onCheckedChange = { desired ->
                            onToggleSensor(row.setting, desired)
                        },
                    )
                    if (index < uiState.rows.lastIndex) {
                        MenuDivider()
                    }
                }
            }

            // Section 1: Permissions
            MenuSectionGroup(
                header = SensorSettingsMetadata.SECTION_PERMISSIONS_HEADER,
                footer = SensorSettingsMetadata.SECTION_PERMISSIONS_FOOTER,
            ) {
                MenuActionRow(
                    title = "Open Android Settings",
                    icon = Icons.Rounded.Settings,
                    showDisclosure = true,
                    onClick = onOpenAppSettings,
                )
            }

            // Section 2: Google Weather Attribution & Data Sources
            MenuSectionGroup(
                header = uiState.weatherAttribution.providerName,
                footer = "Local weather conditions are provided by Google Maps Platform Weather API using an approximate 11 km area.",
            ) {
                MenuActionRow(
                    title = uiState.weatherAttribution.providerName,
                    subtitle = "Data Sources",
                    icon = Icons.Rounded.WbSunny,
                    iconTint = FlashpaperColors.SensorWeatherGreen,
                    showDisclosure = true,
                    accessibilityLabel = "${uiState.weatherAttribution.providerName} data sources",
                    onClick = onOpenWeatherDataSources,
                )
            }
        }
    }

    val activeConsent = uiState.consentDialog
    if (activeConsent != null) {
        SensorSharingConsentDialog(
            dialogState = activeConsent,
            onConfirm = { onConsentDecision(true) },
            onDismiss = { onConsentDecision(false) },
        )
    }
}

/**
 * Dedicated Weather Data Sources & Attribution screen for Google Maps Platform Weather API
 * compliance (`Constants.GOOGLE_WEATHER_ATTRIBUTION_URL`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WeatherDataSourcesScreen(
    onNavigateBack: () -> Unit,
    attribution: WeatherAttribution = WeatherAttribution(),
    onOpenAttributionUrl: ((String) -> Boolean)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showUnavailableAlert by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            TopAppBar(
                title = { Text(attribution.providerName, fontWeight = FontWeight.SemiBold) },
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
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(FlashpaperColors.SensorWeatherGreen.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.WbSunny,
                    contentDescription = null,
                    tint = FlashpaperColors.SensorWeatherGreen,
                    modifier = Modifier.size(36.dp),
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = attribution.providerName,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "Powered by Google Maps Platform Weather API",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            MenuSectionGroup(
                header = "Privacy & Weather Data",
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = SensorSharingPrompt.WEATHER.detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.90f),
                    )
                    Text(
                        text = "Weather lookups use only your coarse ~11 km grid area and capture hour. Weather results are shown live during playback and are never archived inside saved photo or video files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = FlashpaperColors.SurfaceDark,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = attribution.dataSourcesLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        text = attribution.legalUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = FlashpaperColors.SelectionBlue,
                    )
                }
            }

            Button(
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    val targetUrl = attribution.legalUrl.ifBlank { Constants.GOOGLE_WEATHER_ATTRIBUTION_URL }
                    val opened = onOpenAttributionUrl?.invoke(targetUrl) ?: openExternalUrl(context, targetUrl)
                    if (!opened) {
                        haptics?.play(HapticCue.ERROR)
                        showUnavailableAlert = true
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlashpaperColors.SelectionBlue,
                    contentColor = Color.White,
                ),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(vertical = 14.dp, horizontal = 20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Open Weather Data Sources",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Rounded.NorthEast,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }

    if (showUnavailableAlert) {
        AlertDialog(
            onDismissRequest = { showUnavailableAlert = false },
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(attribution.providerName, fontWeight = FontWeight.SemiBold) },
            text = { Text("Data sources are unavailable. Try again later.") },
            confirmButton = {
                TextButton(onClick = { showUnavailableAlert = false }) {
                    Text("OK", color = FlashpaperColors.SelectionBlue, fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }
}
