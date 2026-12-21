package com.joeblau.flashpaper

import android.content.Context
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.model.SensorSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PendingAccountStateTest {
    private fun preferences(): SharedPreferences = RuntimeEnvironment.getApplication()
        .getSharedPreferences("test-${UUID.randomUUID()}", Context.MODE_PRIVATE)

    @Test
    fun pendingPhoneLinksStayIsolatedAcrossAccountsAndStoreRecreation() {
        val preferences = preferences()
        val store = PendingPhoneLinkStore(preferences)
        store.save("account-a", "https://example.test/#synthetic-a")
        store.save("account-b", "https://example.test/#synthetic-b")

        assertEquals("https://example.test/#synthetic-a", store.pendingFor("account-a")?.url)
        assertEquals("https://example.test/#synthetic-b", store.pendingFor("account-b")?.url)
        assertNull(store.pendingFor(null))

        val recreated = PendingPhoneLinkStore(preferences)
        assertEquals("https://example.test/#synthetic-a", recreated.pendingFor("account-a")?.url)
        assertEquals("https://example.test/#synthetic-b", recreated.pendingFor("account-b")?.url)
    }

    @Test
    fun unassignedPhoneLinkIsClaimedOnceAndStaleClearCannotRemoveNewerLink() {
        val store = PendingPhoneLinkStore(preferences())
        val unassigned = store.save(null, "https://example.test/#synthetic-invite")
        assertEquals(unassigned, store.pendingFor(null))

        val claimed = store.pendingFor("account-a")
        assertEquals("account-a", claimed?.accountUid)
        assertNull(store.pendingFor(null))
        assertNull(store.pendingFor("account-b"))

        store.save("account-a", "https://example.test/#newer-invite")
        store.clear(claimed!!)
        assertEquals("https://example.test/#newer-invite", store.pendingFor("account-a")?.url)
    }

    @Test
    fun legacyPhoneLinkMigratesOnlyToTheCurrentAccount() {
        val preferences = preferences()
        preferences.edit().putString(PendingPhoneLinkStore.LEGACY_KEY, "https://example.test/#legacy").apply()
        val store = PendingPhoneLinkStore(preferences)

        assertEquals("account-a", store.pendingFor("account-a")?.accountUid)
        assertNull(store.pendingFor("account-b"))
        assertFalse(preferences.contains(PendingPhoneLinkStore.LEGACY_KEY))
    }

    @Test
    fun sensorPermissionTrackerRecordsOnlyRealLaunchesAndSurvivesRecreation() {
        val preferences = preferences()
        val tracker = SensorPermissionRequestTracker(preferences)
        assertFalse(tracker.hasRequested(SensorSetting.MOTION))

        tracker.recordLaunch(SensorSetting.LOCK, emptyArray())
        tracker.recordLaunch(SensorSetting.MOTION, emptyArray())
        assertFalse(tracker.hasRequested(SensorSetting.LOCK))
        assertFalse(tracker.hasRequested(SensorSetting.MOTION))

        tracker.recordLaunch(SensorSetting.MOTION, arrayOf("android.permission.ACTIVITY_RECOGNITION"))
        assertTrue(tracker.hasRequested(SensorSetting.MOTION))
        assertFalse(tracker.hasRequested(SensorSetting.LOCATION))
        assertTrue(SensorPermissionRequestTracker(preferences).hasRequested(SensorSetting.MOTION))
    }

    // F115: phone invite links opened during a Demo session stay unassigned across Demo sign-out
    // so the subsequent Google sign-in adopts them, and previously stranded demo keys migrate cleanly.
    @Test
    fun demoScopedPhoneLinksMigrateToUnassignedAndSurviveSignOutForGoogleSignIn() {
        val preferences = preferences()
        val demoUid = com.joeblau.flashpaper.core.cloud.GoogleAuthRepository.DEFAULT_DEMO_UID
        val store = PendingPhoneLinkStore(preferences)

        // Simulate a link stranded under demoUid by a prior build.
        store.save(demoUid, "https://flashpaper-app.web.app/join/#demo-stranded")
        assertNull(store.pendingFor(null))
        store.migrateDemoScopedToUnassigned(demoUid)

        // Now unassigned: visible while signed out / in demo, then claimed by real Google UID.
        assertEquals("https://flashpaper-app.web.app/join/#demo-stranded", store.pendingFor(null)?.url)
        val claimed = store.pendingFor("google-uid-123")
        assertEquals("google-uid-123", claimed?.accountUid)
        assertEquals("https://flashpaper-app.web.app/join/#demo-stranded", claimed?.url)
        assertNull(store.pendingFor(demoUid))
    }
}
