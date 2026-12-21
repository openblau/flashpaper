package com.joeblau.flashpaper.core.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionClient
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.joeblau.flashpaper.core.model.CaptureActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Confidence buckets mirroring Apple's `CMMotionActivityConfidence` (`.low`, `.medium`, `.high`).
 */
enum class MotionConfidence {
    LOW,
    MEDIUM,
    HIGH,
    ;

    companion object {
        const val MEDIUM_CONFIDENCE_THRESHOLD = 50
        const val HIGH_CONFIDENCE_THRESHOLD = 75

        /** Maps a Google Play Services [DetectedActivity] confidence score (0..100) to [MotionConfidence]. */
        fun fromScore(score: Int): MotionConfidence = when {
            score >= HIGH_CONFIDENCE_THRESHOLD -> HIGH
            score >= MEDIUM_CONFIDENCE_THRESHOLD -> MEDIUM
            else -> LOW
        }
    }
}

/**
 * Stable cross-platform wire encoding matching Apple's `FlashActivity` raw values.
 */
fun CaptureActivity.toWireValue(): String = when (this) {
    CaptureActivity.STATIONARY -> "stationary"
    CaptureActivity.WALKING -> "walking"
    CaptureActivity.RUNNING -> "running"
    CaptureActivity.CYCLING -> "cycling"
    CaptureActivity.AUTOMOTIVE -> "automotive"
}

/**
 * Decodes an Apple/Android wire activity string (`stationary`, `walking`, `running`, `cycling`, `automotive`).
 * Unrecognized values return `null` without invalidating the rest of a flash's metadata.
 */
fun parseWireCaptureActivity(raw: String?): CaptureActivity? = when (raw) {
    "stationary" -> CaptureActivity.STATIONARY
    "walking" -> CaptureActivity.WALKING
    "running" -> CaptureActivity.RUNNING
    "cycling" -> CaptureActivity.CYCLING
    "automotive" -> CaptureActivity.AUTOMOTIVE
    else -> null
}

/**
 * 1:1 port of Apple's `MotionEstimate` (`apple/Flashpaper/Types/World/Models/CaptureSensors.swift:27-61`).
 *
 * Resolves simultaneous activity flags using strict moving-mode priority
 * (`AUTOMOTIVE > CYCLING > RUNNING > WALKING > STATIONARY`) and holds a recent
 * [MotionConfidence.HIGH] reading for up to 3 seconds across brief confidence dips without
 * reviving a previously cleared activity.
 */
class MotionEstimate(
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Reading(
        val activity: CaptureActivity,
        val confidence: MotionConfidence,
    )

    private var latest: Reading? = null
    private var lastHigh: CaptureActivity? = null
    private var transitionAtMs: Long? = null

    fun update(
        flags: Set<CaptureActivity>,
        confidence: MotionConfidence,
        atMs: Long = monotonicClockMs(),
    ) {
        val activity = PRIORITY_ORDER.firstOrNull { it in flags }
        if (activity == null) {
            reset()
            return
        }
        latest = Reading(activity = activity, confidence = confidence)
        if (confidence == MotionConfidence.HIGH) {
            lastHigh = activity
            transitionAtMs = null
        } else if (transitionAtMs == null) {
            // Subsequent non-high updates must NOT extend the 3-second hold window.
            transitionAtMs = atMs
        }
    }

    fun best(atMs: Long = monotonicClockMs()): CaptureActivity? {
        val currentLatest = latest ?: return null
        val high = lastHigh
        val transition = transitionAtMs
        if (high != null && transition != null && (atMs - transition) < CONFIDENCE_DIP_HOLD_MS) {
            return high
        }
        return if (currentLatest.confidence == MotionConfidence.LOW) null else currentLatest.activity
    }

    fun recordUncertaintyDip(atMs: Long = monotonicClockMs()) {
        val currentLatest = latest ?: return
        latest = currentLatest.copy(confidence = MotionConfidence.LOW)
        if (transitionAtMs == null) {
            transitionAtMs = atMs
        }
    }

    fun reset() {
        latest = null
        lastHigh = null
        transitionAtMs = null
    }

    companion object {
        const val CONFIDENCE_DIP_HOLD_MS = 3_000L

        /** Strict moving-mode priority order matching iOS `CaptureSensors.swift:39`. */
        val PRIORITY_ORDER: List<CaptureActivity> = listOf(
            CaptureActivity.AUTOMOTIVE,
            CaptureActivity.CYCLING,
            CaptureActivity.RUNNING,
            CaptureActivity.WALKING,
            CaptureActivity.STATIONARY,
        )
    }
}

/**
 * Platform abstraction over Google Play Services [ActivityRecognitionClient] so [MotionSensor]
 * can be driven deterministically in JVM unit tests.
 */
interface MotionBackend {
    fun isAvailable(): Boolean
    fun hasPermission(): Boolean
    fun startMonitoring(
        onTransition: (activityType: Int, transitionType: Int) -> Unit,
        onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
        onRegistrationResult: (Boolean) -> Unit,
    )

    fun resolveCurrentActivity() = Unit

    fun stopCurrentActivityResolution() = Unit

    fun stopMonitoring()
}

/**
 * Production [MotionBackend] wrapping Google Play Services [ActivityRecognitionClient]
 * and [ActivityTransitionRequest] for `WALKING`, `RUNNING`, `ON_BICYCLE`, `IN_VEHICLE`, and `STILL`.
 */
class PlayServicesMotionBackend(
    context: Context,
    private val client: ActivityRecognitionClient = ActivityRecognition.getClient(context.applicationContext),
) : MotionBackend {
    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val actionName: String = "${appContext.packageName}.ACTION_FLASHPAPER_ACTIVITY_TRANSITION"

    private var receiver: BroadcastReceiver? = null
    private var pendingIntent: PendingIntent? = null
    private var registrationGeneration = 0L
    private var resolvingCurrentActivity = false

    override fun isAvailable(): Boolean {
        val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return false
        return sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    }

    override fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACTIVITY_RECOGNITION,
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun startMonitoring(
        onTransition: (activityType: Int, transitionType: Int) -> Unit,
        onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
        onRegistrationResult: (Boolean) -> Unit,
    ) {
        if (!isAvailable() || !hasPermission()) {
            onRegistrationResult(false)
            return
        }
        synchronized(lock) {
            if (receiver != null) {
                onRegistrationResult(true)
                return
            }

            val broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null) return
                    if (ActivityTransitionResult.hasResult(intent)) {
                        val result = ActivityTransitionResult.extractResult(intent)
                        result?.transitionEvents?.forEach { event ->
                            onTransition(event.activityType, event.transitionType)
                        }
                    }
                    if (ActivityRecognitionResult.hasResult(intent)) {
                        val result = ActivityRecognitionResult.extractResult(intent)
                        val detected = result?.probableActivities
                            ?.map { it.type to it.confidence }
                            .orEmpty()
                        if (detected.isNotEmpty()) {
                            onDetected(detected)
                        }
                    }
                }
            }

            val intent = Intent(actionName).setPackage(appContext.packageName)
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(
                appContext,
                TRANSITION_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
            )
            val registrationId = ++registrationGeneration

            try {
                ContextCompat.registerReceiver(
                    appContext,
                    broadcastReceiver,
                    IntentFilter(actionName),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                receiver = broadcastReceiver
                pendingIntent = pi

                val request = MotionSensor.buildActivityTransitionRequest()
                client.requestActivityTransitionUpdates(request, pi)
                    .addOnSuccessListener {
                        completeRegistration(registrationId, broadcastReceiver, true, onRegistrationResult)
                    }
                    .addOnFailureListener {
                        completeRegistration(registrationId, broadcastReceiver, false, onRegistrationResult)
                    }
                    .addOnCanceledListener {
                        completeRegistration(registrationId, broadcastReceiver, false, onRegistrationResult)
                    }
            } catch (_: SecurityException) {
                cleanupLocked()
                onRegistrationResult(false)
            } catch (_: IllegalArgumentException) {
                cleanupLocked()
                onRegistrationResult(false)
            }
        }
    }

    private fun completeRegistration(
        registrationId: Long,
        expectedReceiver: BroadcastReceiver,
        started: Boolean,
        onRegistrationResult: (Boolean) -> Unit,
    ) {
        val isCurrent = synchronized(lock) {
            if (registrationId != registrationGeneration || receiver !== expectedReceiver) {
                false
            } else {
                if (!started) cleanupLocked()
                true
            }
        }
        if (isCurrent) onRegistrationResult(started)
    }

    @SuppressLint("MissingPermission")
    override fun resolveCurrentActivity() {
        if (!hasPermission()) return
        val pi = synchronized(lock) {
            val current = pendingIntent ?: return
            resolvingCurrentActivity = true
            current
        }
        runCatching { client.requestActivityUpdates(CURRENT_ACTIVITY_RESOLUTION_INTERVAL_MS, pi) }
    }

    @SuppressLint("MissingPermission")
    override fun stopCurrentActivityResolution() {
        val pi = synchronized(lock) {
            if (!resolvingCurrentActivity) return
            resolvingCurrentActivity = false
            pendingIntent ?: return
        }
        runCatching { client.removeActivityUpdates(pi) }
    }

    @SuppressLint("MissingPermission")
    override fun stopMonitoring() {
        synchronized(lock) {
            registrationGeneration++
            resolvingCurrentActivity = false
            val pi = pendingIntent
            if (pi != null) {
                runCatching { client.removeActivityTransitionUpdates(pi) }
                runCatching { client.removeActivityUpdates(pi) }
            }
            cleanupLocked()
        }
    }

    private fun cleanupLocked() {
        receiver?.let { registered ->
            runCatching { appContext.unregisterReceiver(registered) }
        }
        receiver = null
        pendingIntent?.let { pi ->
            runCatching { pi.cancel() }
        }
        pendingIntent = null
    }

    companion object {
        private const val TRANSITION_REQUEST_CODE = 4039
        private const val CURRENT_ACTIVITY_RESOLUTION_INTERVAL_MS = 10_000L
    }
}

/**
 * Capture-time motion activity monitor mirroring Apple's `MotionSensor`.
 *
 * Enforces strict lifecycle & privacy invariants:
 * - Starts monitoring ONLY when foregrounded, permitted, globally unpaused, and at least one
 *   active target group enables [com.joeblau.flashpaper.core.model.SensorSetting.MOTION].
 * - Immediately stops hardware updates and resets all cached estimates on [stop] / backgrounding.
 * - Filters out low-confidence / uncertain readings via [MotionEstimate].
 */
class MotionSensor(
    private val backend: MotionBackend,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(context: Context) : this(PlayServicesMotionBackend(context.applicationContext))

    private val lock = Any()
    private val estimate = MotionEstimate(monotonicClockMs)
    private val activeTransitionFlags = LinkedHashSet<CaptureActivity>()
    private val confirmedTransitionFlags = LinkedHashSet<CaptureActivity>()
    private var generation: UUID? = null
    private var pendingGeneration: UUID? = null

    private val _isMonitoring = MutableStateFlow(false)
    val isMonitoring: StateFlow<Boolean> = _isMonitoring.asStateFlow()

    private val _currentActivity = MutableStateFlow<CaptureActivity?>(null)
    val currentActivity: StateFlow<CaptureActivity?> = _currentActivity.asStateFlow()

    val isAvailable: Boolean
        get() = backend.isAvailable()

    val hasPermission: Boolean
        get() = backend.hasPermission()

    /**
     * Current confident activity reading at this instant, or `null` when not actively
     * monitoring, lacking permission, or uncertain.
     */
    val current: CaptureActivity?
        get() = currentAt(monotonicClockMs())

    /** Deterministic read at [atMs] for testing confidence dip windows. */
    fun currentAt(atMs: Long = monotonicClockMs()): CaptureActivity? = synchronized(lock) {
        if (generation == null || !backend.hasPermission()) return null
        estimate.best(atMs)
    }

    /**
     * Evaluates all four gating conditions and starts or stops monitoring accordingly:
     * must be foreground + globally allowed + at least one target group enables motion +
     * sensor available + permission granted.
     */
    fun updateMonitoring(
        isForeground: Boolean,
        isGloballyAllowed: Boolean,
        hasEnabledTargetGroup: Boolean,
    ) {
        monitor(isForeground && isGloballyAllowed && hasEnabledTargetGroup)
    }

    /** Starts or stops activity monitoring, matching iOS `MotionSensor.monitor(_:)`. */
    fun monitor(enabled: Boolean) {
        if (!enabled || !backend.isAvailable() || !backend.hasPermission()) {
            stop()
            return
        }
        synchronized(lock) {
            if (generation != null) {
                backend.resolveCurrentActivity()
                return
            }
            if (pendingGeneration != null) return
            val id = UUID.randomUUID()
            pendingGeneration = id
            backend.startMonitoring(
                onTransition = { activityType, transitionType ->
                    handleTransition(id, activityType, transitionType, monotonicClockMs())
                },
                onDetected = { activities ->
                    handleDetectedActivities(id, activities, monotonicClockMs())
                },
                onRegistrationResult = { started ->
                    completeMonitoringRegistration(id, started)
                },
            )
        }
    }

    private fun completeMonitoringRegistration(id: UUID, started: Boolean) {
        synchronized(lock) {
            if (pendingGeneration != id) return
            pendingGeneration = null
            if (started && backend.isAvailable() && backend.hasPermission()) {
                generation = id
                _isMonitoring.value = true
                backend.resolveCurrentActivity()
            } else {
                generation = null
                activeTransitionFlags.clear()
                confirmedTransitionFlags.clear()
                estimate.reset()
                _isMonitoring.value = false
                _currentActivity.value = null
                backend.stopMonitoring()
            }
        }
    }

    /** Immediately stops activity updates, invalidates in-flight callbacks, and clears estimates. */
    fun stop() {
        synchronized(lock) {
            val wasMonitoring = generation != null || pendingGeneration != null
            generation = null
            pendingGeneration = null
            activeTransitionFlags.clear()
            confirmedTransitionFlags.clear()
            estimate.reset()
            _isMonitoring.value = false
            _currentActivity.value = null
            if (wasMonitoring) {
                backend.stopMonitoring()
            }
        }
    }

    /** Feeds an [ActivityTransition] event into the active session (ignored when not monitoring). */
    fun onActivityTransition(
        activityType: Int,
        transitionType: Int,
        atMs: Long = monotonicClockMs(),
    ) {
        val currentGen = synchronized(lock) { generation } ?: return
        handleTransition(currentGen, activityType, transitionType, atMs)
    }

    /** Feeds Play Services `(DetectedActivity.type, confidence)` readings into the active session. */
    fun onDetectedActivities(
        activities: List<Pair<Int, Int>>,
        atMs: Long = monotonicClockMs(),
    ) {
        val currentGen = synchronized(lock) { generation } ?: return
        handleDetectedActivities(currentGen, activities, atMs)
    }

    /** Feeds a direct activity flag set + confidence bucket into the active session. */
    fun onMotionUpdate(
        flags: Set<CaptureActivity>,
        confidence: MotionConfidence,
        atMs: Long = monotonicClockMs(),
    ) {
        val currentGen = synchronized(lock) { generation } ?: return
        synchronized(lock) {
            if (generation != currentGen) return
            estimate.update(flags, confidence, atMs)
            _currentActivity.value = estimate.best(atMs)
        }
    }

    private fun handleTransition(
        expectedGeneration: UUID,
        activityType: Int,
        transitionType: Int,
        atMs: Long,
    ) {
        synchronized(lock) {
            if (generation != expectedGeneration) return
            val mapped = detectedActivityTypeToCaptureActivity(activityType) ?: return
            when (transitionType) {
                ActivityTransition.ACTIVITY_TRANSITION_ENTER -> {
                    activeTransitionFlags.add(mapped)
                    confirmedTransitionFlags.add(mapped)
                    estimate.update(activeTransitionFlags.toSet(), MotionConfidence.HIGH, atMs)
                    backend.stopCurrentActivityResolution()
                }

                ActivityTransition.ACTIVITY_TRANSITION_EXIT -> {
                    activeTransitionFlags.remove(mapped)
                    confirmedTransitionFlags.remove(mapped)
                    estimate.update(activeTransitionFlags.toSet(), MotionConfidence.HIGH, atMs)
                }
            }
            _currentActivity.value = estimate.best(atMs)
        }
    }

    private fun handleDetectedActivities(
        expectedGeneration: UUID,
        activities: List<Pair<Int, Int>>,
        atMs: Long,
    ) {
        synchronized(lock) {
            if (generation != expectedGeneration) return
            if (activities.isEmpty()) return
            val recognized = activities.mapNotNull { (type, score) ->
                detectedActivityTypeToCaptureActivity(type)?.let { it to score }
            }
            if (recognized.isEmpty()) {
                // Device orientation / aggregate events (TILTING, ON_FOOT) carry no semantic
                // activity change: ignore completely so confirmed state and estimates stay intact.
                val onlyOrientationOrAggregate = activities.all { (type, _) ->
                    type == DetectedActivity.TILTING || type == DetectedActivity.ON_FOOT
                }
                if (onlyOrientationOrAggregate) return

                // Transient UNKNOWN / unmapped polls must not erase confirmed ActivityTransition
                // ENTER state or bypass MotionEstimate's 3-second confidence-dip hold.
                if (confirmedTransitionFlags.isEmpty()) {
                    estimate.recordUncertaintyDip(atMs)
                    _currentActivity.value = estimate.best(atMs)
                }
                return
            }

            val maxScore = recognized.maxOf { it.second }
            val confidence = MotionConfidence.fromScore(maxScore)
            val candidateFlags = recognized
                .filter { (_, score) ->
                    if (confidence == MotionConfidence.LOW) {
                        score == maxScore
                    } else {
                        score >= MotionConfidence.MEDIUM_CONFIDENCE_THRESHOLD
                    }
                }
                .mapTo(LinkedHashSet()) { it.first }

            activeTransitionFlags.clear()
            activeTransitionFlags.addAll(candidateFlags)
            estimate.update(candidateFlags, confidence, atMs)
            _currentActivity.value = estimate.best(atMs)
            if (confidence != MotionConfidence.LOW) {
                backend.stopCurrentActivityResolution()
            }
        }
    }

    companion object {
        /** The 5 Google Play Services activity types supported by [ActivityTransitionRequest]. */
        val SUPPORTED_ACTIVITY_TYPES: List<Int> = listOf(
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.STILL,
        )

        /** Maps a Google Play Services [DetectedActivity] type constant to [CaptureActivity]. */
        fun detectedActivityTypeToCaptureActivity(activityType: Int): CaptureActivity? =
            when (activityType) {
                DetectedActivity.IN_VEHICLE -> CaptureActivity.AUTOMOTIVE
                DetectedActivity.ON_BICYCLE -> CaptureActivity.CYCLING
                DetectedActivity.RUNNING -> CaptureActivity.RUNNING
                DetectedActivity.WALKING -> CaptureActivity.WALKING
                DetectedActivity.STILL -> CaptureActivity.STATIONARY
                else -> null
            }

        /** Builds the [ActivityTransitionRequest] covering ENTER and EXIT for all 5 activity modes. */
        fun buildActivityTransitionRequest(): ActivityTransitionRequest {
            val transitions = buildList(SUPPORTED_ACTIVITY_TYPES.size * 2) {
                for (type in SUPPORTED_ACTIVITY_TYPES) {
                    add(
                        ActivityTransition.Builder()
                            .setActivityType(type)
                            .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                            .build(),
                    )
                    add(
                        ActivityTransition.Builder()
                            .setActivityType(type)
                            .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                            .build(),
                    )
                }
            }
            return ActivityTransitionRequest(transitions)
        }
    }
}
