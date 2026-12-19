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

    private fun key(setting: SensorSetting): String = "requested.${setting.name}"

    companion object {
        const val PREFERENCES_NAME = "sensor_permission_requests"
    }
}
