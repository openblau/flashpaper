package com.joeblau.flashpaper

import android.Manifest
import android.app.Activity
import android.content.Context
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.feature.menu.resolveAndroidSensorAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack7AppInvariantsTest {

    @Test
    fun f156_sensorPermissionTrackerDiscardsRestoredHistoryFromPreviousInstall() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(SensorPermissionRequestTracker.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val noBackupDir = context.noBackupFilesDir ?: context.filesDir
        val installTokenFile = File(noBackupDir, SensorPermissionRequestTracker.INSTALL_ID_FILE_NAME)
        installTokenFile.delete()

        // Simulate Android Auto Backup / D2D transfer restoring sensor_permission_requests.xml
        // from Install 1 onto a fresh Install 2 where noBackupFilesDir is empty.
        prefs.edit()
            .clear()
            .putString(SensorPermissionRequestTracker.KEY_INSTALL_INSTANCE_ID, "install-1-old-uuid")
            .putBoolean("requested.group.${SensorPermissionRequestTracker.GROUP_LOCATION}", true)
            .putBoolean("requested.group.${SensorPermissionRequestTracker.GROUP_MOTION}", true)
            .commit()

        val tracker = SensorPermissionRequestTracker.forContext(context)
        assertFalse(
            "Restored LOCATION prompt flag from prior install must be discarded",
            tracker.hasRequested(SensorSetting.LOCATION),
        )
        assertFalse(
            "Restored WEATHER prompt flag from prior install must be discarded",
            tracker.hasRequested(SensorSetting.WEATHER),
        )
        assertFalse(
            "Restored MOTION prompt flag from prior install must be discarded",
            tracker.hasRequested(SensorSetting.MOTION),
        )

        // Recording a prompt on the current install persists across tracker instances for the same install.
        tracker.recordLaunch(
            SensorSetting.LOCATION,
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
        val sameInstallTracker = SensorPermissionRequestTracker.forContext(context)
        assertTrue(sameInstallTracker.hasRequested(SensorSetting.LOCATION))
        assertTrue(sameInstallTracker.hasRequested(SensorSetting.WEATHER))
        assertFalse(sameInstallTracker.hasRequested(SensorSetting.MOTION))
    }

    @Test
    fun f156_softDenialOrExpiredOneTimeGrantRePromptsNativelyWhenRationaleIsTrue() {
        val activity = Robolectric.buildActivity(RationaleActivity::class.java).create().get()
        activity.rationalePermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION)

        // With hasRequestedBefore = true AND shouldShowRequestPermissionRationale = true,
        // Android will display the native OS prompt, so access must resolve to NOT_DETERMINED.
        assertEquals(
            SensorAccess.NOT_DETERMINED,
            resolveAndroidSensorAccess(
                context = activity,
                setting = SensorSetting.LOCATION,
                hasRequestedBefore = true,
                activity = activity,
            ),
        )

        // Once permanently denied (shouldShowRequestPermissionRationale = false), access is DENIED.
        activity.rationalePermissions = emptySet()
        assertEquals(
            SensorAccess.DENIED,
            resolveAndroidSensorAccess(
                context = activity,
                setting = SensorSetting.LOCATION,
                hasRequestedBefore = true,
                activity = activity,
            ),
        )
    }

    class RationaleActivity : Activity() {
        var rationalePermissions: Set<String> = emptySet()

        override fun shouldShowRequestPermissionRationale(permission: String): Boolean =
            permission in rationalePermissions
    }
}
