package com.joeblau.flashpaper

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.model.SensorSetting
import java.io.File
import java.util.UUID

/**
 * Tracks whether Android runtime permission dialogs have already been presented on this OS
 * installation, keyed by the underlying Android permission group so [SensorSetting.LOCATION] and
 * [SensorSetting.WEATHER] (which share `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`) always
 * report identical permission history.
 *
 * When constructed via [forContext], prompt history is bound to a random installation token stored
 * inside `context.noBackupFilesDir`, making stale cross-install backup/transfer restore
 * unrepresentable even if XML backup rules drift (F156).
 */
internal class SensorPermissionRequestTracker(
    private val preferences: SharedPreferences,
    private val installInstanceId: String? = null,
) {
    init {
        ensureCurrentInstallLocked()
    }

    @Synchronized
    private fun ensureCurrentInstallLocked() {
        val expectedInstallId = installInstanceId ?: return
        val storedInstallId = preferences.getString(KEY_INSTALL_INSTANCE_ID, null)
        if (storedInstallId != expectedInstallId) {
            preferences.edit()
                .clear()
                .putString(KEY_INSTALL_INSTANCE_ID, expectedInstallId)
                .apply()
        }
    }

    @Synchronized
    fun hasRequested(setting: SensorSetting): Boolean {
        ensureCurrentInstallLocked()
        val groupKey = permissionGroupKey(setting) ?: return false
        val sharedKey = prefKey(groupKey)
        if (preferences.getBoolean(sharedKey, false)) return true

        // Migrate any pre-grouping per-setting flags into the shared Android permission group key.
        val legacyKeys = when (groupKey) {
            GROUP_LOCATION -> listOf("requested.${SensorSetting.LOCATION.name}", "requested.${SensorSetting.WEATHER.name}")
            GROUP_MOTION -> listOf("requested.${SensorSetting.MOTION.name}")
            else -> emptyList()
        }
        val hadLegacy = legacyKeys.any { preferences.getBoolean(it, false) }
        if (hadLegacy) {
            preferences.edit().putBoolean(sharedKey, true).apply()
            return true
        }
        return false
    }

    @Synchronized
    fun recordLaunch(setting: SensorSetting, permissions: Array<String>) {
        ensureCurrentInstallLocked()
        if (permissions.isEmpty()) return
        val groups = permissionGroupKeysFor(setting, permissions)
        if (groups.isEmpty()) return
        val editor = preferences.edit()
        for (group in groups) {
            editor.putBoolean(prefKey(group), true)
        }
        editor.apply()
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

    private fun prefKey(groupKey: String): String = "requested.group.$groupKey"

    companion object {
        const val PREFERENCES_NAME = "sensor_permission_requests"
        const val GROUP_LOCATION = "LOCATION"
        const val GROUP_MOTION = "MOTION"
        internal const val KEY_INSTALL_INSTANCE_ID = "install_instance_id"
        internal const val INSTALL_ID_FILE_NAME = "sensor_permission_install_id"
        private val installIdLock = Any()

        fun forContext(context: Context): SensorPermissionRequestTracker {
            val appContext = context.applicationContext
            val installId = readOrCreateInstallInstanceId(appContext)
            val prefs = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            return SensorPermissionRequestTracker(
                preferences = prefs,
                installInstanceId = installId,
            )
        }

        internal fun readOrCreateInstallInstanceId(context: Context): String = synchronized(installIdLock) {
            val baseDir = context.noBackupFilesDir ?: context.filesDir
            val file = File(baseDir, INSTALL_ID_FILE_NAME)
            val existing = runCatching { file.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
            if (existing != null) return existing

            val fresh = UUID.randomUUID().toString()
            runCatching {
                baseDir.mkdirs()
                val tmp = File(baseDir, "$INSTALL_ID_FILE_NAME.tmp")
                tmp.writeText(fresh, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(fresh, Charsets.UTF_8)
                    tmp.delete()
                }
            }
            fresh
        }

        fun permissionGroupKey(setting: SensorSetting): String? = when (setting) {
            SensorSetting.LOCATION, SensorSetting.WEATHER -> GROUP_LOCATION
            SensorSetting.MOTION -> GROUP_MOTION
            SensorSetting.LOCK -> null
        }

        fun permissionGroupKeysFor(setting: SensorSetting, permissions: Array<String>): Set<String> {
            val resolved = LinkedHashSet<String>(2)
            for (permission in permissions) {
                when (permission) {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    -> resolved += GROUP_LOCATION
                    Manifest.permission.ACTIVITY_RECOGNITION -> resolved += GROUP_MOTION
                }
            }
            if (resolved.isEmpty()) {
                permissionGroupKey(setting)?.let { resolved += it }
            }
            return resolved
        }
    }
}
