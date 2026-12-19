package com.joeblau.flashpaper

import android.content.SharedPreferences
import com.joeblau.flashpaper.core.model.SensorSetting

internal class SensorPermissionRequestTracker(
    private val preferences: SharedPreferences,
) {
    fun hasRequested(setting: SensorSetting): Boolean =
        preferences.getBoolean(key(setting), false)

    @Synchronized
    fun recordLaunch(setting: SensorSetting, permissions: Array<String>) {
        if (permissions.isEmpty()) return
        preferences.edit().putBoolean(key(setting), true).apply()
    }

    /**
     * Launches the system permission request for [setting] and records it only after [launch]
     * returned without throwing. Returns false, recording nothing, when there is nothing to ask
     * Android for (for example LOCK).
     */
    fun launchAndRecord(
        setting: SensorSetting,
        permissions: Array<String>,
        launch: (Array<String>) -> Unit,
    ): Boolean {
        if (permissions.isEmpty()) return false
        launch(permissions)
        recordLaunch(setting, permissions)
        return true
    }

    private fun key(setting: SensorSetting): String = "requested.${setting.name}"

    companion object {
        const val PREFERENCES_NAME = "sensor_permission_requests"
    }
}
