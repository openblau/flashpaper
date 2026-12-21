package com.joeblau.flashpaper.core.sensors

import com.joeblau.flashpaper.core.model.CaptureSensorSnapshot
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.SensorSetting

/**
 * Combined capture-time shutter payload mirroring Apple's `CaptureSensors` struct:
 * immutable [snapshot] plus whether the destination group keeps camera edits locked.
 */
data class CaptureSensorsResult(
    val snapshot: CaptureSensorSnapshot,
    val keepsEdits: Boolean,
)

/**
 * Coordinates [GroupCapturePreferencesStore], [MotionSensor], and [LocationSensor] to manage
 * foreground sensor lifecycles and freeze deterministic, privacy-isolated [CaptureSensorSnapshot]
 * values at shutter time (1:1 Apple `GroupSensorControls` + `CaptureSensors` parity).
 */
class CaptureSensorCoordinator(
    private val preferencesStore: GroupCapturePreferencesStore,
    private val motionSensor: MotionSensor,
    private val locationSensor: LocationSensor,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lifecycleLock = Any()
    private var isCameraForeground = false
    private var activeAccountUid: String? = null
    private var lifecycleStopGeneration = 0L

    private fun isStillForegroundFor(accountUid: String, expectedStopGeneration: Long): Boolean =
        synchronized(lifecycleLock) {
            isCameraForeground &&
                activeAccountUid == accountUid &&
                lifecycleStopGeneration == expectedStopGeneration
        }

    /**
     * Synchronizes hardware sensor monitoring and weather-location freshness with camera
     * foreground/background state and the currently visible/active group targets.
     */
    suspend fun onCameraForegroundChanged(
        accountUid: String,
        activeGroupIds: Collection<String>,
        isForeground: Boolean,
    ): GroupCapturePreferences {
        if (!isForeground) {
            synchronized(lifecycleLock) {
                isCameraForeground = false
                lifecycleStopGeneration++
                motionSensor.stop()
            }
            return preferencesStore.read(accountUid)
        }

        val expectedStopGeneration = synchronized(lifecycleLock) {
            isCameraForeground = true
            activeAccountUid = accountUid
            lifecycleStopGeneration
        }

        // Apply Apple's legacy per-group weather approval migration before reading sharing state.
        preferencesStore.migrateLegacyWeatherConsentIfNeeded(
            accountUid = accountUid,
            groupIds = activeGroupIds,
        )
        val prefs = preferencesStore.read(accountUid)

        val anyMotionEnabled = activeGroupIds.any { groupId ->
            prefs.isEnabled(groupId, SensorSetting.MOTION)
        }
        val canStartSensors = synchronized(lifecycleLock) {
            if (!isCameraForeground ||
                activeAccountUid != accountUid ||
                lifecycleStopGeneration != expectedStopGeneration
            ) {
                false
            } else {
                motionSensor.updateMonitoring(
                    isForeground = true,
                    isGloballyAllowed = prefs.isSharingAllowed(SensorSetting.MOTION),
                    hasEnabledTargetGroup = anyMotionEnabled,
                )
                true
            }
        }
        if (!canStartSensors) return prefs

        val anyLocationEnabled = activeGroupIds.any { groupId ->
            prefs.isEffectiveEnabled(groupId, SensorSetting.LOCATION)
        }
        if (anyLocationEnabled && isStillForegroundFor(accountUid, expectedStopGeneration)) {
            locationSensor.refreshCurrentLocation(highAccuracy = true)
        }

        val anyWeatherEnabled = activeGroupIds.any { groupId ->
            prefs.isEffectiveEnabled(groupId, SensorSetting.WEATHER)
        }
        if (anyWeatherEnabled && isStillForegroundFor(accountUid, expectedStopGeneration)) {
            locationSensor.refreshWeatherLocationIfStale(clockMs())
        }

        return prefs
    }

    /** Immediately stops motion monitoring when the camera leaves the foreground. */
    fun onCameraBackgrounded() {
        synchronized(lifecycleLock) {
            isCameraForeground = false
            lifecycleStopGeneration++
            motionSensor.stop()
        }
    }

    fun resetForAccountChange() {
        synchronized(lifecycleLock) {
            isCameraForeground = false
            activeAccountUid = null
            lifecycleStopGeneration++
            motionSensor.stop()
            locationSensor.clear()
        }
    }

    /**
     * Toggles [setting] for [groupId] under [accountUid] and updates sensor monitoring /
     * weather location freshness to match the new state.
     */
    suspend fun toggleGroupSetting(
        accountUid: String,
        groupId: String,
        setting: SensorSetting,
        activeGroupIds: Collection<String>,
        isForeground: Boolean = true,
    ): GroupCapturePreferences {
        val expectedStopGeneration = captureSettingChangeLifecycle(accountUid, isForeground)
        val updated = preferencesStore.toggle(accountUid, groupId, setting)
        updateAfterGroupSettingChange(
            accountUid = accountUid,
            expectedStopGeneration = expectedStopGeneration,
            updated = updated,
            groupId = groupId,
            setting = setting,
            activeGroupIds = activeGroupIds,
            isForeground = isForeground,
        )
        return updated
    }

    suspend fun setGroupSetting(
        accountUid: String,
        groupId: String,
        setting: SensorSetting,
        enabled: Boolean,
        activeGroupIds: Collection<String>,
        isForeground: Boolean = true,
    ): GroupCapturePreferences {
        val expectedStopGeneration = captureSettingChangeLifecycle(accountUid, isForeground)
        val updated = preferencesStore.setEnabled(accountUid, groupId, setting, enabled)
        updateAfterGroupSettingChange(
            accountUid = accountUid,
            expectedStopGeneration = expectedStopGeneration,
            updated = updated,
            groupId = groupId,
            setting = setting,
            activeGroupIds = activeGroupIds,
            isForeground = isForeground,
        )
        return updated
    }

    private fun captureSettingChangeLifecycle(accountUid: String, isForeground: Boolean): Long =
        synchronized(lifecycleLock) {
            if (isForeground && activeAccountUid == null && lifecycleStopGeneration == 0L) {
                isCameraForeground = true
                activeAccountUid = accountUid
            }
            lifecycleStopGeneration
        }

    private suspend fun updateAfterGroupSettingChange(
        accountUid: String,
        expectedStopGeneration: Long,
        updated: GroupCapturePreferences,
        groupId: String,
        setting: SensorSetting,
        activeGroupIds: Collection<String>,
        isForeground: Boolean,
    ) {
        if (!isForeground) return
        val anyMotionEnabled = activeGroupIds.any { id ->
            updated.isEnabled(id, SensorSetting.MOTION)
        }
        val canStartSensors = synchronized(lifecycleLock) {
            if (!isCameraForeground ||
                activeAccountUid != accountUid ||
                lifecycleStopGeneration != expectedStopGeneration
            ) {
                false
            } else {
                motionSensor.updateMonitoring(
                    isForeground = true,
                    isGloballyAllowed = updated.isSharingAllowed(SensorSetting.MOTION),
                    hasEnabledTargetGroup = anyMotionEnabled,
                )
                true
            }
        }
        if (!canStartSensors) return
        if (setting == SensorSetting.WEATHER && updated.isEffectiveEnabled(groupId, SensorSetting.WEATHER)) {
            if (isStillForegroundFor(accountUid, expectedStopGeneration)) {
                locationSensor.refreshWeatherLocationIfStale(clockMs())
            }
        } else if (setting == SensorSetting.LOCATION && updated.isEffectiveEnabled(groupId, SensorSetting.LOCATION)) {
            if (isStillForegroundFor(accountUid, expectedStopGeneration)) {
                locationSensor.refreshCurrentLocation(highAccuracy = true)
            }
        }
    }

    /**
     * Reads current persisted preferences for [accountUid] and freezes a deterministic
     * [CaptureSensorSnapshot] for [groupId] at [nowEpochMs].
     */
    suspend fun captureSnapshot(
        accountUid: String,
        groupId: String,
        nowEpochMs: Long = clockMs(),
    ): CaptureSensorSnapshot {
        val preferences = preferencesStore.read(accountUid)
        return createSnapshot(
            groupId = groupId,
            preferences = preferences,
            globalPauses = preferences.globalPauses,
            nowEpochMs = nowEpochMs,
        )
    }

    /**
     * Reads current persisted preferences for [accountUid] and freezes both the
     * [CaptureSensorSnapshot] and edit-lock flag for [groupId].
     */
    suspend fun captureResult(
        accountUid: String,
        groupId: String,
        nowEpochMs: Long = clockMs(),
    ): CaptureSensorsResult {
        val preferences = preferencesStore.read(accountUid)
        return createCaptureResult(
            groupId = groupId,
            preferences = preferences,
            globalPauses = preferences.globalPauses,
            nowEpochMs = nowEpochMs,
        )
    }

    /**
     * Deterministically builds a shutter-time [CaptureSensorSnapshot] for [groupId]:
     * - `activity`: included ONLY if motion is enabled for [groupId], not globally paused,
     *   permitted, actively monitored, and confident.
     * - `weatherArea`: included ONLY if weather is enabled for [groupId], weather consent is
     *   granted and not paused, location permission is granted, and the cached fix is fresh
     *   (`<= 15 minutes` old). Never leaks exact GPS coordinates.
     * - `latitude`, `longitude`, `placeName`: included ONLY if location is enabled for [groupId],
     *   not globally paused, location permission is granted, and a valid fix is cached.
     *   When map location is disabled, `placeName` is strictly `null` even if weather is enabled.
     */
    fun createSnapshot(
        groupId: String,
        preferences: GroupCapturePreferences,
        globalPauses: GlobalSensorPauses = preferences.globalPauses,
        nowEpochMs: Long = clockMs(),
    ): CaptureSensorSnapshot {
        val selection = preferences.snapshotFor(groupId, globalPauses)

        val activity = if (selection.includeMotion) {
            motionSensor.current
        } else {
            null
        }

        val reading = if (selection.includeLocation) locationSensor.freshLocation(nowEpochMs) else null
        val validPin = reading?.fix
        val placeName = reading?.placeName?.trim()?.takeIf { it.isNotEmpty() }

        val weatherArea = if (selection.includeWeather) {
            locationSensor.resolveWeatherArea(nowEpochMs)
        } else {
            null
        }

        return CaptureSensorSnapshot(
            activity = activity,
            latitude = validPin?.latitude,
            longitude = validPin?.longitude,
            placeName = placeName,
            weatherArea = weatherArea,
            capturedAtEpochMs = nowEpochMs,
        )
    }

    /**
     * Deterministically builds both the [CaptureSensorSnapshot] and `keepsEdits` flag for [groupId].
     */
    fun createCaptureResult(
        groupId: String,
        preferences: GroupCapturePreferences,
        globalPauses: GlobalSensorPauses = preferences.globalPauses,
        nowEpochMs: Long = clockMs(),
    ): CaptureSensorsResult {
        val selection = preferences.snapshotFor(groupId, globalPauses)
        val snapshot = createSnapshot(
            groupId = groupId,
            preferences = preferences,
            globalPauses = globalPauses,
            nowEpochMs = nowEpochMs,
        )
        return CaptureSensorsResult(
            snapshot = snapshot,
            keepsEdits = selection.keepEdits,
        )
    }
}
