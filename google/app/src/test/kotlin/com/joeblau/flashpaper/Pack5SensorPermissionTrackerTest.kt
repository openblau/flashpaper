package com.joeblau.flashpaper

import android.Manifest
import android.content.Context
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.feature.menu.resolveAndroidSensorAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack5SensorPermissionTrackerTest {

    @Test
    fun locationAndWeatherSharePermissionRequestHistoryAndMigrateLegacyKeys() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("pack5_sensor_tracker_test_1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val tracker = SensorPermissionRequestTracker(prefs)

        assertFalse(tracker.hasRequested(SensorSetting.LOCATION))
        assertFalse(tracker.hasRequested(SensorSetting.WEATHER))

        // Requesting via LOCATION records shared Android Location group so WEATHER also sees requested == true.
        tracker.recordLaunch(
            SensorSetting.LOCATION,
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
        assertTrue(tracker.hasRequested(SensorSetting.LOCATION))
        assertTrue(tracker.hasRequested(SensorSetting.WEATHER))
        assertFalse(tracker.hasRequested(SensorSetting.MOTION))

        // Both LOCATION and WEATHER now resolve identically to DENIED (not contradictory NOT_DETERMINED).
        assertEquals(
            SensorAccess.DENIED,
            resolveAndroidSensorAccess(context, SensorSetting.LOCATION, hasRequestedBefore = tracker.hasRequested(SensorSetting.LOCATION)),
        )
        assertEquals(
            SensorAccess.DENIED,
            resolveAndroidSensorAccess(context, SensorSetting.WEATHER, hasRequestedBefore = tracker.hasRequested(SensorSetting.WEATHER)),
        )

        // Legacy per-setting key ("requested.WEATHER") migrates to shared group so LOCATION also sees it.
        val legacyPrefs = context.getSharedPreferences("pack5_sensor_tracker_test_2", Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().putBoolean("requested.WEATHER", true).commit()
        val migratedTracker = SensorPermissionRequestTracker(legacyPrefs)
        assertTrue(migratedTracker.hasRequested(SensorSetting.LOCATION))
        assertTrue(migratedTracker.hasRequested(SensorSetting.WEATHER))
    }
}
