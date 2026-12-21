package com.joeblau.flashpaper.feature.auth

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.min
import com.joeblau.flashpaper.core.design.R as DesignR

/**
 * Runtime permission state for an individual onboarding capability.
 */
enum class OnboardingPermissionState {
    GRANTED,
    NOT_DETERMINED,
    DENIED,
    UNAVAILABLE,
}

/**
 * Snapshot of hardware availability, OS permissions and Flashpaper sharing choices.
 * Pure Kotlin data class so all 7-step progression rules are exhaustively JVM unit-testable.
 */
data class OnboardingEnvironment(
    val hasCameraHardware: Boolean = true,
    val cameraPermission: OnboardingPermissionState = OnboardingPermissionState.NOT_DETERMINED,
    val hasMicrophoneHardware: Boolean = true,
    val microphonePermission: OnboardingPermissionState = OnboardingPermissionState.NOT_DETERMINED,
    val requiresNotificationPermission: Boolean = true,
    val notificationsPermission: OnboardingPermissionState = OnboardingPermissionState.NOT_DETERMINED,
    val locationPermission: OnboardingPermissionState = OnboardingPermissionState.NOT_DETERMINED,
    val isMotionAvailable: Boolean = true,
    val motionPermission: OnboardingPermissionState = OnboardingPermissionState.NOT_DETERMINED,
    val hasWeatherDecision: Boolean = false,
    val hasLocationDecision: Boolean = false,
    val hasMotionDecision: Boolean = false,
)

/**
 * Pure 7-step progression & permission-skip planner mirroring
 * `RootViewController.advance(after:)` and `RootViewController.needsPrompt(for:)` 1:1.
 */
object OnboardingFlowPlanner {

    // Android may have granted access before onboarding, or location may be for weather alone.
    private fun canAskAboutSharing(permission: OnboardingPermissionState): Boolean =
        permission == OnboardingPermissionState.GRANTED || permission == OnboardingPermissionState.NOT_DETERMINED

    fun needsPrompt(
        step: OnboardingStep,
        environment: OnboardingEnvironment,
    ): Boolean = when (step) {
        OnboardingStep.GOOGLE_ACCOUNT -> true
        OnboardingStep.CAMERA ->
            environment.hasCameraHardware &&
                environment.cameraPermission != OnboardingPermissionState.GRANTED

        OnboardingStep.MICROPHONE ->
            environment.hasMicrophoneHardware &&
                environment.microphonePermission != OnboardingPermissionState.GRANTED

        OnboardingStep.NOTIFICATIONS ->
            environment.requiresNotificationPermission &&
                environment.notificationsPermission == OnboardingPermissionState.NOT_DETERMINED

        OnboardingStep.LOCATION ->
            !environment.hasLocationDecision && canAskAboutSharing(environment.locationPermission)

        OnboardingStep.MOTION ->
            environment.isMotionAvailable && !environment.hasMotionDecision &&
                canAskAboutSharing(environment.motionPermission)

        OnboardingStep.WEATHER ->
            !environment.hasWeatherDecision
    }

    /**
     * Returns the next step after [current] that requires user attention, or `null` when
     * onboarding is complete.
     */
    fun nextStepAfter(
        current: OnboardingStep,
        environment: OnboardingEnvironment,
    ): OnboardingStep? {
        val remaining = OnboardingStep.entries.drop(current.stepIndex + 1)
        return remaining.firstOrNull { candidate -> needsPrompt(candidate, environment) }
    }

    /**
     * Returns the ordered sequence of steps that will be presented given [environment],
     * always beginning with [OnboardingStep.GOOGLE_ACCOUNT].
     */
    fun remainingStepsFrom(
        start: OnboardingStep,
        environment: OnboardingEnvironment,
    ): List<OnboardingStep> = buildList {
        if (needsPrompt(start, environment)) {
            add(start)
        }
        var cursor = start
        while (true) {
            val next = nextStepAfter(cursor, environment) ?: break
            add(next)
            cursor = next
        }
    }

    fun weatherLocationAccess(environment: OnboardingEnvironment): SensorAccess =
        when (environment.locationPermission) {
            OnboardingPermissionState.GRANTED -> SensorAccess.AUTHORIZED
            OnboardingPermissionState.NOT_DETERMINED -> SensorAccess.NOT_DETERMINED
            OnboardingPermissionState.DENIED -> SensorAccess.DENIED
            OnboardingPermissionState.UNAVAILABLE -> SensorAccess.UNAVAILABLE
        }

    fun isStepDenied(
        step: OnboardingStep,
        environment: OnboardingEnvironment,
    ): Boolean = when (step) {
        OnboardingStep.CAMERA -> environment.cameraPermission == OnboardingPermissionState.DENIED
        OnboardingStep.MICROPHONE -> environment.microphonePermission == OnboardingPermissionState.DENIED
        OnboardingStep.NOTIFICATIONS -> environment.notificationsPermission == OnboardingPermissionState.DENIED
        OnboardingStep.LOCATION -> environment.locationPermission == OnboardingPermissionState.DENIED
        OnboardingStep.MOTION -> environment.motionPermission == OnboardingPermissionState.DENIED
        OnboardingStep.GOOGLE_ACCOUNT,
        OnboardingStep.WEATHER,
        -> false
    }

    fun hasSecondarySkipAction(step: OnboardingStep): Boolean = !step.isRequired

    fun progressText(step: OnboardingStep): String =
        "Step ${step.stepNumber} of ${OnboardingStep.totalSteps}"

    @StringRes
    fun headlineRes(step: OnboardingStep): Int = when (step) {
        OnboardingStep.GOOGLE_ACCOUNT -> DesignR.string.onboarding_account
        OnboardingStep.CAMERA -> DesignR.string.onboarding_camera
        OnboardingStep.MICROPHONE -> DesignR.string.onboarding_microphone
        OnboardingStep.NOTIFICATIONS -> DesignR.string.onboarding_notifications
        OnboardingStep.LOCATION -> DesignR.string.onboarding_location
        OnboardingStep.MOTION -> DesignR.string.onboarding_motion
        OnboardingStep.WEATHER -> DesignR.string.onboarding_weather
    }

    @StringRes
    fun bodyRes(step: OnboardingStep): Int = when (step) {
        OnboardingStep.GOOGLE_ACCOUNT -> DesignR.string.onboarding_account_body
        OnboardingStep.CAMERA -> DesignR.string.body_camera_use
        OnboardingStep.MICROPHONE -> DesignR.string.body_microphone_use
        OnboardingStep.NOTIFICATIONS -> DesignR.string.body_notifications_use
        OnboardingStep.LOCATION -> DesignR.string.body_location_use
        OnboardingStep.MOTION -> DesignR.string.body_motion_use
        OnboardingStep.WEATHER -> DesignR.string.body_weather_use
    }

    @StringRes
    fun primaryButtonRes(
        step: OnboardingStep,
        isDenied: Boolean,
    ): Int = when {
        isDenied && (step == OnboardingStep.CAMERA || step == OnboardingStep.MICROPHONE) ->
            DesignR.string.onboarding_settings

        else -> when (step) {
            OnboardingStep.GOOGLE_ACCOUNT -> DesignR.string.onboarding_continue
            OnboardingStep.CAMERA -> DesignR.string.onboarding_allow_camera
            OnboardingStep.MICROPHONE -> DesignR.string.onboarding_allow_microphone
            OnboardingStep.NOTIFICATIONS -> DesignR.string.onboarding_allow_notifications
            OnboardingStep.LOCATION -> DesignR.string.onboarding_allow_location
            OnboardingStep.MOTION -> DesignR.string.onboarding_allow_motion
            OnboardingStep.WEATHER -> DesignR.string.onboarding_weather_ready
        }
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun inspectPermissionState(
    context: Context,
    permission: String,
    promptedPermissions: Set<String>,
): OnboardingPermissionState {
    if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) {
        return OnboardingPermissionState.GRANTED
    }
    val activity = context.findActivity()
    val rationale = activity?.let {
        runCatching { ActivityCompat.shouldShowRequestPermissionRationale(it, permission) }.getOrDefault(false)
    } ?: false
    return if (rationale || permission in promptedPermissions) {
        OnboardingPermissionState.DENIED
    } else {
        OnboardingPermissionState.NOT_DETERMINED
    }
}

internal fun inspectOnboardingEnvironment(
    context: Context,
    promptedPermissions: Set<String>,
    hasWeatherDecision: Boolean,
): OnboardingEnvironment {
    val pm = context.packageManager
    val hasCamera = runCatching {
        pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }.getOrDefault(true)
    val hasMic = runCatching {
        pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
    }.getOrDefault(true)
    val sensorManager = runCatching {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }.getOrNull()
    val hasMotion = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

    val cameraState = if (!hasCamera) {
        OnboardingPermissionState.UNAVAILABLE
    } else {
        inspectPermissionState(context, Manifest.permission.CAMERA, promptedPermissions)
    }
    val micState = if (!hasMic) {
        OnboardingPermissionState.UNAVAILABLE
    } else {
        inspectPermissionState(context, Manifest.permission.RECORD_AUDIO, promptedPermissions)
    }

    val requiresNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val notifState = if (!requiresNotif) {
        OnboardingPermissionState.GRANTED
    } else {
        inspectPermissionState(context, Manifest.permission.POST_NOTIFICATIONS, promptedPermissions)
    }

    val hasFineLocation = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED
    val hasCoarseLocation = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED
    val locationState = when {
        hasFineLocation || hasCoarseLocation -> OnboardingPermissionState.GRANTED
        Manifest.permission.ACCESS_FINE_LOCATION in promptedPermissions ||
            Manifest.permission.ACCESS_COARSE_LOCATION in promptedPermissions ->
            OnboardingPermissionState.DENIED

        else -> {
            val activity = context.findActivity()
            val showRationale = activity?.let {
                runCatching {
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        it,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                    )
                }.getOrDefault(false)
            } ?: false
            if (showRationale) OnboardingPermissionState.DENIED else OnboardingPermissionState.NOT_DETERMINED
        }
    }

    val motionState = if (!hasMotion) {
        OnboardingPermissionState.UNAVAILABLE
    } else {
        inspectPermissionState(context, Manifest.permission.ACTIVITY_RECOGNITION, promptedPermissions)
    }

    return OnboardingEnvironment(
        hasCameraHardware = hasCamera,
        cameraPermission = cameraState,
        hasMicrophoneHardware = hasMic,
        microphonePermission = micState,
        requiresNotificationPermission = requiresNotif,
        notificationsPermission = notifState,
        locationPermission = locationState,
        isMotionAvailable = hasMotion,
        motionPermission = motionState,
        hasWeatherDecision = hasWeatherDecision,
    )
}

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private val PendingProfileUserSaver = Saver<FlashUser?, Bundle>(
    save = { user ->
        user?.let {
            Bundle().apply {
                putString("uid", it.uid)
                putString("displayName", it.displayName)
                putString("email", it.email)
                putString("avatarUrl", it.avatarUrl)
                putString("localAvatarPath", it.localAvatarPath)
                putLong("updatedAtEpochMs", it.updatedAtEpochMs)
            }
        }
    },
    restore = { bundle ->
        FlashUser(
            uid = bundle.getString("uid").orEmpty(),
            displayName = bundle.getString("displayName").orEmpty(),
            email = bundle.getString("email"),
            avatarUrl = bundle.getString("avatarUrl"),
            localAvatarPath = bundle.getString("localAvatarPath"),
            updatedAtEpochMs = bundle.getLong("updatedAtEpochMs"),
        ).takeIf { it.uid.isNotEmpty() }
    },
)

private val PromptedPermissionsSaver = Saver<Set<String>, ArrayList<String>>(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)

/**
 * Complete 7-step Onboarding flow (`Step 1 of 7` through `Step 7 of 7`) with 1:1 Apple parity:
 * 1. Google Account sign-in (with inline Profile Setup sheet + offline demo fallback on emulator)
 * 2. Camera permission (required, Settings-return resume)
 * 3. Microphone permission (required, Settings-return resume)
 * 4. Notifications permission (optional, API 33+ gated)
 * 5. Location permission (optional)
 * 6. Activity Recognition / Motion permission (optional)
 * 7. Local Weather (two-stage explicit `SensorSharingPrompt.WEATHER` consent dialog)
 *
 * CRITICAL: Wrapped in `FlashpaperTheme(followSystemTheme = true)` so Onboarding dynamically
 * follows system Light/Dark mode (matching Apple's `AppDelegate.swift:56-57` split).
 */
/**
 * Account-tagged sensor decision snapshot hydrated for onboarding step planning (F154).
 * Ensures stale decisions from a previous account or unhydrated default `false` flags never drive
 * [OnboardingFlowPlanner.nextStepAfter].
 */
internal data class AccountOnboardingSensorState(
    val accountUid: String?,
    val globalPauses: GlobalSensorPauses = GlobalSensorPauses(),
    val hasWeatherDecision: Boolean = globalPauses.hasWeatherConsent || globalPauses.weatherPaused,
)

internal suspend fun loadOnboardingSensorStateForAccount(
    accountUid: String?,
    preferencesRepository: AppPreferencesRepository,
    groupCapturePreferencesStore: GroupCapturePreferencesStore?,
): AccountOnboardingSensorState {
    if (accountUid == null) {
        return AccountOnboardingSensorState(
            accountUid = null,
            globalPauses = GlobalSensorPauses(),
            hasWeatherDecision = false,
        )
    }
    val pauses = preferencesRepository.readGlobalSensorPausesForAccount(accountUid)
    val storeDecision = groupCapturePreferencesStore?.hasWeatherDecision(accountUid) ?: false
    return AccountOnboardingSensorState(
        accountUid = accountUid,
        globalPauses = pauses,
        hasWeatherDecision = storeDecision || pauses.hasWeatherConsent || pauses.weatherPaused,
    )
}

@Composable
fun OnboardingScreen(
    authRepository: AuthRepository,
    userRepository: UserRepository,
    preferencesRepository: AppPreferencesRepository,
    haptics: HapticsEngine,
    onOnboardingComplete: () -> Unit,
    modifier: Modifier = Modifier,
    suggestedProfileName: () -> String? = { null },
    onProfileSetupSkipped: suspend (FlashUser) -> Unit = {},
    onProfileSetupCompleted: suspend (FlashUser) -> Unit = onProfileSetupSkipped,
    profileSaveScope: CoroutineScope? = null,
    profileSetupContent: @Composable (
        user: FlashUser,
        suggestedName: String?,
        onComplete: (FlashUser) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit = { user, suggestedName, onComplete, onDismiss ->
        ProfileSetupSheet(
            user = user,
            userRepository = userRepository,
            haptics = haptics,
            mode = ProfileSetupMode.SETUP,
            suggestedName = suggestedName,
            onComplete = onComplete,
            onDismiss = onDismiss,
            saveScope = profileSaveScope,
        )
    },
    groupCapturePreferencesStore: GroupCapturePreferencesStore? = null,
    requestGoogleSignIn: (suspend () -> Result<FlashUser>)? = null,
    enableDemoSignInFallback: Boolean = true,
    /**
     * Called right after Android accepted a sensor permission launch, so the app can remember
     * that the system dialog was really shown (a later denial then reads as DENIED, not
     * NOT_DETERMINED).
     */
    onSensorPermissionLaunched: (SensorSetting, Array<String>) -> Unit = { _, _ -> },
    initialStep: OnboardingStep = OnboardingStep.GOOGLE_ACCOUNT,
    environmentOverride: OnboardingEnvironment? = null,
    reduceMotionOverride: Boolean? = null,
) {
    FlashpaperTheme(followSystemTheme = true) {
        val context = LocalContext.current
        val density = LocalDensity.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val scope = rememberCoroutineScope()
        val reduceMotion = reduceMotionOverride ?: remember(context) { isSystemReduceMotionEnabled(context) }
        val slideOffsetPx = remember(density) { with(density) { 24.dp.roundToPx() } }
        val latestEnvironmentOverride by rememberUpdatedState(environmentOverride)
        val authState by authRepository.authState.collectAsStateWithLifecycle()
        val globalSensorPauses by preferencesRepository.globalSensorPauses.collectAsStateWithLifecycle()
        val onboardingUser by userRepository.currentUser.collectAsStateWithLifecycle()
        val onboardingAccountUid = onboardingUser?.uid ?: (authState as? AuthState.SignedIn)?.user?.uid

        var currentStep by rememberSaveable(initialStep) { mutableStateOf(initialStep) }
        var isLoading by remember { mutableStateOf(false) }
        var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }
        var promptedPermissions by rememberSaveable(stateSaver = PromptedPermissionsSaver) {
            mutableStateOf(emptySet<String>())
        }
        var awaitingSettingsReturnForStep by rememberSaveable { mutableStateOf<OnboardingStep?>(null) }
        var weatherDecisionMade by rememberSaveable(onboardingAccountUid) { mutableStateOf(false) }
        var hydratedSensorState by remember(onboardingAccountUid) {
            mutableStateOf<AccountOnboardingSensorState?>(null)
        }
        var showWeatherConsentDialog by rememberSaveable { mutableStateOf(false) }
        var pendingProfileUser by rememberSaveable(stateSaver = PendingProfileUserSaver) {
            mutableStateOf<FlashUser?>(null)
        }
        var cameraDeniedButtonOverride by rememberSaveable { mutableStateOf(false) }
        var micDeniedButtonOverride by rememberSaveable { mutableStateOf(false) }
        var completionTriggered by remember { mutableStateOf(false) }
        var resumeRefreshTick by rememberSaveable { mutableIntStateOf(0) }

        val activeSensorPauses = remember(onboardingAccountUid, hydratedSensorState, globalSensorPauses) {
            val hydrated = hydratedSensorState
            when {
                onboardingAccountUid == null -> globalSensorPauses
                hydrated != null && hydrated.accountUid == onboardingAccountUid -> hydrated.globalPauses
                else -> GlobalSensorPauses()
            }
        }

        val liveEnv = remember(
            environmentOverride,
            currentStep,
            promptedPermissions,
            weatherDecisionMade,
            activeSensorPauses,
            resumeRefreshTick,
        ) {
            environmentOverride ?: inspectOnboardingEnvironment(
                context = context,
                promptedPermissions = promptedPermissions,
                hasWeatherDecision = weatherDecisionMade,
            ).copy(
                hasLocationDecision = activeSensorPauses.hasLocationConsent || activeSensorPauses.locationPaused,
                hasMotionDecision = activeSensorPauses.hasMotionConsent || activeSensorPauses.motionPaused,
            )
        }

        LaunchedEffect(groupCapturePreferencesStore, preferencesRepository, onboardingAccountUid) {
            // #101 / F154: unconditionally re-evaluate and reset when the onboarding account changes.
            // #95: no account, no stored decision.
            val hydrated = loadOnboardingSensorStateForAccount(
                accountUid = onboardingAccountUid,
                preferencesRepository = preferencesRepository,
                groupCapturePreferencesStore = groupCapturePreferencesStore,
            )
            hydratedSensorState = hydrated
            weatherDecisionMade = hydrated.hasWeatherDecision
        }

        fun currentEnvironment(
            pausesOverride: GlobalSensorPauses? = null,
            weatherDecisionOverride: Boolean? = null,
        ): OnboardingEnvironment {
            latestEnvironmentOverride?.let { return it }
            val pauses = pausesOverride ?: when {
                onboardingAccountUid == null -> preferencesRepository.globalSensorPauses.value
                hydratedSensorState?.accountUid == onboardingAccountUid -> hydratedSensorState!!.globalPauses
                else -> GlobalSensorPauses()
            }
            return inspectOnboardingEnvironment(
                context = context,
                promptedPermissions = promptedPermissions,
                hasWeatherDecision = weatherDecisionOverride ?: weatherDecisionMade,
            ).copy(
                hasLocationDecision = pauses.hasLocationConsent || pauses.locationPaused,
                hasMotionDecision = pauses.hasMotionConsent || pauses.motionPaused,
            )
        }

        fun showError(message: String) {
            val clean = message.trim()
            errorMessage = clean.ifEmpty { null }
            if (clean.isNotEmpty()) {
                haptics.play(HapticCue.WARNING)
            }
        }

        fun completeOnboarding() {
            if (completionTriggered) return
            completionTriggered = true
            awaitingSettingsReturnForStep = null
            isLoading = true
            errorMessage = null
            scope.launch {
                try {
                    preferencesRepository.setOnboardingCompleted(true)
                } catch (_: java.io.IOException) {
                    completionTriggered = false
                    isLoading = false
                    showError("Couldn’t save your setup. Please try again.")
                    return@launch
                }
                haptics.play(HapticCue.SUCCESS)
                onOnboardingComplete()
            }
        }

        fun advanceAfter(
            step: OnboardingStep,
            pausesOverride: GlobalSensorPauses? = null,
            weatherDecisionOverride: Boolean? = null,
        ) {
            errorMessage = null
            isLoading = false
            val env = currentEnvironment(
                pausesOverride = pausesOverride,
                weatherDecisionOverride = weatherDecisionOverride,
            )
            val next = OnboardingFlowPlanner.nextStepAfter(step, env)
            if (next != null) {
                currentStep = next
            } else {
                completeOnboarding()
            }
        }

        fun finishSharingStep(step: OnboardingStep, approved: Boolean) {
            isLoading = true
            scope.launch {
                try {
                    preferencesRepository.updateGlobalSensorPauses { current ->
                        when (step) {
                            OnboardingStep.LOCATION -> current.copy(
                                hasLocationConsent = approved,
                                locationPaused = !approved,
                            )
                            OnboardingStep.MOTION -> current.copy(
                                hasMotionConsent = approved,
                                motionPaused = !approved,
                            )
                            OnboardingStep.WEATHER -> current.copy(hasWeatherConsent = approved, weatherPaused = !approved)
                            else -> error("Unexpected sharing step: $step")
                        }
                    }
                    val activeUid = onboardingUser?.uid
                        ?: (authRepository.authState.value as? AuthState.SignedIn)?.user?.uid
                    val refreshed = if (activeUid != null) {
                        loadOnboardingSensorStateForAccount(
                            accountUid = activeUid,
                            preferencesRepository = preferencesRepository,
                            groupCapturePreferencesStore = groupCapturePreferencesStore,
                        )
                    } else {
                        val pauses = preferencesRepository.globalSensorPauses.value
                        AccountOnboardingSensorState(
                            accountUid = null,
                            globalPauses = pauses,
                            hasWeatherDecision = weatherDecisionMade ||
                                step == OnboardingStep.WEATHER ||
                                pauses.hasWeatherConsent ||
                                pauses.weatherPaused,
                        )
                    }
                    hydratedSensorState = refreshed
                    val nextWeatherDecision = refreshed.hasWeatherDecision || step == OnboardingStep.WEATHER
                    weatherDecisionMade = nextWeatherDecision
                    advanceAfter(
                        step = step,
                        pausesOverride = refreshed.globalPauses,
                        weatherDecisionOverride = nextWeatherDecision,
                    )
                } catch (_: java.io.IOException) {
                    isLoading = false
                    showError("Couldn’t save your sharing choice. Please try again.")
                }
            }
        }

        fun finishWeather(approved: Boolean) {
            awaitingSettingsReturnForStep = null
            finishSharingStep(OnboardingStep.WEATHER, approved)
        }

        // Settings-return ON_RESUME auto-resume (1:1 RootViewController.swift:406-426).
        // ONLY re-checks after an explicit trip to Android Settings, never after normal system dialogs.
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
                resumeRefreshTick += 1
                val waitingStep = awaitingSettingsReturnForStep ?: return@LifecycleEventObserver
                if (waitingStep != currentStep) return@LifecycleEventObserver
                awaitingSettingsReturnForStep = null

                val env = currentEnvironment()
                when (waitingStep) {
                    OnboardingStep.WEATHER -> {
                        if (env.locationPermission == OnboardingPermissionState.GRANTED) {
                            haptics.play(HapticCue.SELECTION)
                            finishWeather(approved = true)
                        }
                    }

                    else -> {
                        if (!OnboardingFlowPlanner.needsPrompt(waitingStep, env)) {
                            errorMessage = null
                            cameraDeniedButtonOverride = false
                            micDeniedButtonOverride = false
                            haptics.play(HapticCue.SELECTION)
                            advanceAfter(waitingStep)
                        }
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        val cameraPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            isLoading = false
            promptedPermissions = promptedPermissions + Manifest.permission.CAMERA
            if (granted) {
                cameraDeniedButtonOverride = false
                haptics.play(HapticCue.SELECTION)
                advanceAfter(OnboardingStep.CAMERA)
            } else {
                cameraDeniedButtonOverride = true
                showError("Camera access is required to capture taps. Tap below to enable it in Settings.")
            }
        }

        val microphonePermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            isLoading = false
            promptedPermissions = promptedPermissions + Manifest.permission.RECORD_AUDIO
            if (granted) {
                micDeniedButtonOverride = false
                haptics.play(HapticCue.SELECTION)
                advanceAfter(OnboardingStep.MICROPHONE)
            } else {
                micDeniedButtonOverride = true
                showError("Microphone access is required to record audio with video taps. Tap below to enable it in Settings.")
            }
        }

        val notificationsPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            isLoading = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                promptedPermissions = promptedPermissions + Manifest.permission.POST_NOTIFICATIONS
            }
            if (granted) {
                haptics.play(HapticCue.SELECTION)
            }
            advanceAfter(OnboardingStep.NOTIFICATIONS)
        }

        val locationPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions(),
        ) { grants ->
            isLoading = false
            promptedPermissions = promptedPermissions +
                Manifest.permission.ACCESS_FINE_LOCATION +
                Manifest.permission.ACCESS_COARSE_LOCATION
            val anyGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (anyGranted) {
                haptics.play(HapticCue.SELECTION)
            }
            finishSharingStep(OnboardingStep.LOCATION, approved = anyGranted)
        }

        val motionPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            isLoading = false
            promptedPermissions = promptedPermissions + Manifest.permission.ACTIVITY_RECOGNITION
            if (granted) {
                haptics.play(HapticCue.SELECTION)
            }
            finishSharingStep(OnboardingStep.MOTION, approved = granted)
        }

        val weatherLocationLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            isLoading = false
            promptedPermissions = promptedPermissions + Manifest.permission.ACCESS_COARSE_LOCATION
            if (granted) {
                haptics.play(HapticCue.SELECTION)
            }
            finishWeather(approved = granted)
        }

        suspend fun handleSignedInUser(user: FlashUser) {
            haptics.play(HapticCue.SELECTION)
            val hydrated = loadOnboardingSensorStateForAccount(
                accountUid = user.uid,
                preferencesRepository = preferencesRepository,
                groupCapturePreferencesStore = groupCapturePreferencesStore,
            )
            hydratedSensorState = hydrated
            weatherDecisionMade = hydrated.hasWeatherDecision
            val needsSetup = ProfileSetupPolicy.shouldPresent(
                user = user,
                duringOnboarding = true,
                hasCompletedProfileSetup = authRepository.hasCompletedProfileSetup(user.uid),
            )
            if (needsSetup) {
                isLoading = false
                pendingProfileUser = user
            } else {
                advanceAfter(
                    step = OnboardingStep.GOOGLE_ACCOUNT,
                    pausesOverride = hydrated.globalPauses,
                    weatherDecisionOverride = hydrated.hasWeatherDecision,
                )
            }
        }

        fun triggerGoogleSignIn() {
            errorMessage = null
            isLoading = true
            scope.launch {
                try {
                    val result = SignInRetryPolicy.executeWithSingleRetry {
                        runCatching {
                            requestGoogleSignIn?.invoke() ?: Result.failure(
                                IllegalStateException("Google Sign-In is unavailable on this device."),
                            )
                        }.getOrElse { Result.failure(it) }
                    }
                    result.fold(
                        onSuccess = { user -> handleSignedInUser(user) },
                        onFailure = { error ->
                            isLoading = false
                            showError(SignInRetryPolicy.sanitizeErrorMessage(error))
                        },
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    isLoading = false
                    throw cancelled
                }
            }
        }

        fun triggerDemoOfflineSignIn() {
            haptics.play(HapticCue.TAP)
            errorMessage = null
            isLoading = true
            scope.launch {
                try {
                    val result = runCatching { authRepository.signInDemoOffline() }
                        .getOrElse { Result.failure(it) }
                    result.fold(
                        onSuccess = { user -> handleSignedInUser(user) },
                        onFailure = { error ->
                            isLoading = false
                            showError(SignInRetryPolicy.sanitizeErrorMessage(error))
                        },
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    isLoading = false
                    throw cancelled
                }
            }
        }

        fun handlePrimaryAction() {
            if (isLoading) return
            haptics.play(HapticCue.TAP)
            errorMessage = null
            val env = currentEnvironment()

            when (currentStep) {
                OnboardingStep.GOOGLE_ACCOUNT -> triggerGoogleSignIn()

                OnboardingStep.CAMERA -> {
                    if (!env.hasCameraHardware || env.cameraPermission == OnboardingPermissionState.GRANTED) {
                        advanceAfter(OnboardingStep.CAMERA)
                    } else if (cameraDeniedButtonOverride || env.cameraPermission == OnboardingPermissionState.DENIED) {
                        cameraDeniedButtonOverride = true
                        showError("Camera access is disabled. Enable Camera for Flashpaper in Settings, then return here.")
                        awaitingSettingsReturnForStep = OnboardingStep.CAMERA
                        openAppSettings(context)
                    } else {
                        isLoading = true
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }

                OnboardingStep.MICROPHONE -> {
                    if (!env.hasMicrophoneHardware || env.microphonePermission == OnboardingPermissionState.GRANTED) {
                        advanceAfter(OnboardingStep.MICROPHONE)
                    } else if (micDeniedButtonOverride || env.microphonePermission == OnboardingPermissionState.DENIED) {
                        micDeniedButtonOverride = true
                        showError("Microphone access is disabled. Enable Microphone for Flashpaper in Settings, then return here.")
                        awaitingSettingsReturnForStep = OnboardingStep.MICROPHONE
                        openAppSettings(context)
                    } else {
                        isLoading = true
                        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                OnboardingStep.NOTIFICATIONS -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        env.notificationsPermission == OnboardingPermissionState.NOT_DETERMINED
                    ) {
                        isLoading = true
                        notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        advanceAfter(OnboardingStep.NOTIFICATIONS)
                    }
                }

                OnboardingStep.LOCATION -> {
                    if (env.locationPermission == OnboardingPermissionState.NOT_DETERMINED) {
                        isLoading = true
                        val permissions = arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        )
                        locationPermissionLauncher.launch(permissions)
                        onSensorPermissionLaunched(SensorSetting.LOCATION, permissions)
                    } else {
                        finishSharingStep(OnboardingStep.LOCATION, env.locationPermission == OnboardingPermissionState.GRANTED)
                    }
                }

                OnboardingStep.MOTION -> {
                    if (env.isMotionAvailable && env.motionPermission == OnboardingPermissionState.NOT_DETERMINED) {
                        isLoading = true
                        motionPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        onSensorPermissionLaunched(
                            SensorSetting.MOTION,
                            arrayOf(Manifest.permission.ACTIVITY_RECOGNITION),
                        )
                    } else {
                        finishSharingStep(OnboardingStep.MOTION, env.motionPermission == OnboardingPermissionState.GRANTED)
                    }
                }

                OnboardingStep.WEATHER -> {
                    showWeatherConsentDialog = true
                }
            }
        }

        fun handleSecondaryAction() {
            if (isLoading) return
            haptics.play(HapticCue.TAP)
            when (currentStep) {
                OnboardingStep.WEATHER -> finishWeather(approved = false)
                OnboardingStep.LOCATION,
                OnboardingStep.MOTION,
                -> finishSharingStep(currentStep, approved = false)

                OnboardingStep.NOTIFICATIONS -> advanceAfter(currentStep)

                OnboardingStep.GOOGLE_ACCOUNT,
                OnboardingStep.CAMERA,
                OnboardingStep.MICROPHONE,
                -> Unit
            }
        }

        // Explicit Weather consent AlertDialog (1:1 SensorSharingPrompt.WEATHER).
        if (showWeatherConsentDialog) {
            val weatherAccess = OnboardingFlowPlanner.weatherLocationAccess(liveEnv)
            val prompt = SensorSharingPrompt.WEATHER
            AlertDialog(
                onDismissRequest = {
                    showWeatherConsentDialog = false
                },
                title = { Text(text = prompt.title) },
                text = { Text(text = prompt.formattedMessage(weatherAccess)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showWeatherConsentDialog = false
                            haptics.play(HapticCue.SELECTION)
                            val env = currentEnvironment()
                            when (env.locationPermission) {
                                OnboardingPermissionState.GRANTED -> finishWeather(approved = true)
                                OnboardingPermissionState.NOT_DETERMINED -> {
                                    isLoading = true
                                    weatherLocationLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                                    onSensorPermissionLaunched(
                                        SensorSetting.WEATHER,
                                        arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                                    )
                                }

                                OnboardingPermissionState.DENIED -> {
                                    awaitingSettingsReturnForStep = OnboardingStep.WEATHER
                                    openAppSettings(context)
                                }

                                OnboardingPermissionState.UNAVAILABLE -> finishWeather(approved = false)
                            }
                        },
                    ) {
                        Text(text = prompt.actionLabel)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showWeatherConsentDialog = false
                            finishWeather(approved = false)
                        },
                    ) {
                        Text(text = prompt.cancelLabel)
                    }
                },
            )
        }

        // Inline Profile Setup sheet right after Step 0 sign-in (1:1 RootViewController.swift:46-50).
        pendingProfileUser?.let { signedInUser ->
            profileSetupContent(
                signedInUser,
                suggestedProfileName(),
                { completedUser ->
                    if (!isLoading) {
                        isLoading = true
                        scope.launch {
                            try {
                                onProfileSetupCompleted(completedUser)
                                val hydrated = loadOnboardingSensorStateForAccount(
                                    accountUid = completedUser.uid,
                                    preferencesRepository = preferencesRepository,
                                    groupCapturePreferencesStore = groupCapturePreferencesStore,
                                )
                                hydratedSensorState = hydrated
                                weatherDecisionMade = hydrated.hasWeatherDecision
                                pendingProfileUser = null
                                advanceAfter(
                                    step = OnboardingStep.GOOGLE_ACCOUNT,
                                    pausesOverride = hydrated.globalPauses,
                                    weatherDecisionOverride = hydrated.hasWeatherDecision,
                                )
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                isLoading = false
                                throw cancelled
                            } catch (_: java.io.IOException) {
                                isLoading = false
                                showError("Couldn’t save your profile choice. Please try again.")
                            }
                        }
                    }
                },
                {
                    if (!isLoading) {
                        isLoading = true
                        scope.launch {
                            try {
                                onProfileSetupSkipped(signedInUser)
                                val hydrated = loadOnboardingSensorStateForAccount(
                                    accountUid = signedInUser.uid,
                                    preferencesRepository = preferencesRepository,
                                    groupCapturePreferencesStore = groupCapturePreferencesStore,
                                )
                                hydratedSensorState = hydrated
                                weatherDecisionMade = hydrated.hasWeatherDecision
                                pendingProfileUser = null
                                advanceAfter(
                                    step = OnboardingStep.GOOGLE_ACCOUNT,
                                    pausesOverride = hydrated.globalPauses,
                                    weatherDecisionOverride = hydrated.hasWeatherDecision,
                                )
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                isLoading = false
                                throw cancelled
                            } catch (_: java.io.IOException) {
                                isLoading = false
                                showError("Couldn’t save your profile choice. Please try again.")
                            }
                        }
                    }
                },
            )
        }

        val ambientColorState = animateColorAsState(
            targetValue = currentStep.ambientColor,
            animationSpec = tween(durationMillis = if (reduceMotion) 140 else 420),
            label = "onboardingAmbientLight",
        )

        val isPrimaryDenied = when (currentStep) {
            OnboardingStep.CAMERA ->
                cameraDeniedButtonOverride || OnboardingFlowPlanner.isStepDenied(currentStep, liveEnv)

            OnboardingStep.MICROPHONE ->
                micDeniedButtonOverride || OnboardingFlowPlanner.isStepDenied(currentStep, liveEnv)

            else -> false
        }
        val primaryButtonTitle = stringResource(
            id = OnboardingFlowPlanner.primaryButtonRes(currentStep, isPrimaryDenied),
        )
        val showSecondaryButton = OnboardingFlowPlanner.hasSecondarySkipAction(currentStep)
        val progressDescription = stringResource(
            id = DesignR.string.onboarding_progress,
            currentStep.stepNumber,
            OnboardingStep.totalSteps,
        )

        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .drawBehind {
                    val ambientColor = ambientColorState.value
                    val center = Offset(x = size.width * 0.5f, y = size.height * 0.31f)
                    val radius = min(size.width, size.height * 0.62f).coerceAtLeast(1f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                ambientColor.copy(alpha = 0.24f),
                                ambientColor.copy(alpha = 0f),
                            ),
                            center = center,
                            radius = radius,
                        ),
                        radius = radius,
                        center = center,
                    )
                }
                .safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val viewportHeight = maxHeight
                val contentWidth = min(maxWidth.value - 48f, 480f).coerceAtLeast(240f)
                val photoStageHeight = (contentWidth * 0.84f).coerceIn(164f, 340f).dp

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 480.dp)
                            .fillMaxWidth()
                            .heightIn(min = viewportHeight)
                            .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(DesignR.string.app_name),
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                            textAlign = TextAlign.Center,
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            OnboardingPhotoStack(
                                step = currentStep,
                                reduceMotionOverride = reduceMotion,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(photoStageHeight),
                            )

                            Spacer(modifier = Modifier.height(22.dp))

                            AnimatedContent(
                                targetState = currentStep,
                                transitionSpec = {
                                    if (reduceMotion) {
                                        fadeIn(tween(150)) togetherWith fadeOut(tween(150))
                                    } else {
                                        (
                                            fadeIn(tween(340, delayMillis = 50)) +
                                                slideInVertically(tween(380, delayMillis = 50)) { slideOffsetPx }
                                            ) togetherWith fadeOut(tween(160))
                                    }
                                },
                                label = "onboardingStepCopy",
                            ) { step ->
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    val headlineText = stringResource(OnboardingFlowPlanner.headlineRes(step))
                                    Text(
                                        text = headlineText,
                                        fontSize = 36.sp,
                                        lineHeight = 41.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.semantics {
                                            heading()
                                            contentDescription = headlineText.replace("\n", " ")
                                        },
                                    )

                                    Spacer(modifier = Modifier.height(14.dp))

                                    Text(
                                        text = stringResource(OnboardingFlowPlanner.bodyRes(step)),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.68f),
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.widthIn(max = 316.dp),
                                    )
                                }
                            }

                            if (!errorMessage.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = errorMessage.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = FlashpaperColors.RecordCrimson,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.widthIn(max = 340.dp),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            // Step progress indicator ("Step X of 7" + 7 animated dots)
                            OnboardingProgressIndicator(
                                currentStep = currentStep,
                                progressLabel = progressDescription,
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            Button(
                                onClick = ::handlePrimaryAction,
                                enabled = !isLoading,
                                shape = RoundedCornerShape(percent = 50),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FlashpaperColors.SelectionBlue,
                                    contentColor = Color.White,
                                    disabledContainerColor = FlashpaperColors.SelectionBlue.copy(alpha = 0.6f),
                                    disabledContentColor = Color.White,
                                ),
                                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 15.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp),
                            ) {
                                if (isLoading) {
                                    CircularProgressIndicator(
                                        color = Color.White,
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(22.dp),
                                    )
                                } else {
                                    Text(
                                        text = primaryButtonTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            // Reserve the exact same 48dp slot so the primary CTA stays under the thumb.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (showSecondaryButton) {
                                    TextButton(
                                        onClick = ::handleSecondaryAction,
                                        enabled = !isLoading,
                                    ) {
                                        Text(
                                            text = stringResource(DesignR.string.onboarding_not_now),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                } else if (
                                    currentStep == OnboardingStep.GOOGLE_ACCOUNT &&
                                    enableDemoSignInFallback
                                ) {
                                    TextButton(
                                        onClick = ::triggerDemoOfflineSignIn,
                                        enabled = !isLoading,
                                    ) {
                                        Text(
                                            text = "Continue in Demo Mode",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingProgressIndicator(
    currentStep: OnboardingStep,
    progressLabel: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = progressLabel
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = progressLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f),
            textAlign = TextAlign.Center,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OnboardingStep.entries.forEach { step ->
                val isCurrent = step == currentStep
                val dotWidth by animateDpAsState(
                    targetValue = if (isCurrent) 18.dp else 7.dp,
                    animationSpec = tween(durationMillis = 260),
                    label = "dotWidth_${step.stepIndex}",
                )
                val dotColor by animateColorAsState(
                    targetValue = if (isCurrent) {
                        MaterialTheme.colorScheme.onBackground
                    } else {
                        MaterialTheme.colorScheme.onBackground.copy(alpha = 0.24f)
                    },
                    animationSpec = tween(durationMillis = 260),
                    label = "dotColor_${step.stepIndex}",
                )
                Box(
                    modifier = Modifier
                        .size(width = dotWidth, height = 7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
        }
    }
}
