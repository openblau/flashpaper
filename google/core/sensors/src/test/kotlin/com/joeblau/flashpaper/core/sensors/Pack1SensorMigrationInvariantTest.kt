package com.joeblau.flashpaper.core.sensors

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class Pack1SensorMigrationInvariantTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // F128: synthetic "local" sentinel can never claim KEY_LEGACY_GLOBAL_OWNER, and already-affected
    // installs where "local" claimed ownership are repaired for the first real authenticated UID.
    @Test
    fun syntheticLocalSentinelCannotClaimLegacyOwnerAndIsRepairedForRealAccount() = runBlocking {
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid("local"))
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid("LOCAL"))
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid(""))
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid("   "))
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid("."))
        assertFalse(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid(".."))
        assertTrue(GroupCapturePreferencesStore.isEligibleLegacyOwnerUid("firebase-uid-alice"))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tempFolder.root, "sensors_${UUID.randomUUID()}.preferences_pb") },
            )
            // Seed an upgraded install with explicit global weather pause in legacy keys.
            dataStore.edit { prefs ->
                prefs[booleanPreferencesKey("camera.sharing.weatherPaused")] = true
                prefs[booleanPreferencesKey("camera.sharing.hasWeatherDecision")] = true
                prefs[booleanPreferencesKey("camera.sharing.locationPaused")] = true
            }
            val store = GroupCapturePreferencesStore(dataStore)

            // Attempting to observe under "local" must NOT claim legacy ownership.
            store.observeGlobalPauses("local").first()
            val afterLocal = dataStore.data.first()
            assertEquals(null, afterLocal[stringPreferencesKey("camera.sharing.legacyAccountUid")])

            // Real UID claims ownership and preserves the user's explicit weather pause.
            val alicePauses = store.observeGlobalPauses("alice-uid").first()
            assertTrue(alicePauses.weatherPaused)
            assertTrue(alicePauses.locationPaused)
            assertEquals(
                true,
                dataStore.data.first()[booleanPreferencesKey("camera.sharing.alice-uid.hasWeatherDecision")],
            )
            assertEquals(
                "alice-uid",
                dataStore.data.first()[stringPreferencesKey("camera.sharing.legacyAccountUid")],
            )

            // Repair branch: simulate a device already corrupted by a pre-fix build where "local"
            // claimed KEY_LEGACY_GLOBAL_OWNER and copied weatherPaused=true into local-scoped keys.
            val brokenDataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tempFolder.root, "sensors_repair_${UUID.randomUUID()}.preferences_pb") },
            )
            brokenDataStore.edit { prefs ->
                prefs[stringPreferencesKey("camera.sharing.legacyAccountUid")] = "local"
                prefs[booleanPreferencesKey("camera.sharing.local.weatherPaused")] = true
                prefs[booleanPreferencesKey("camera.sharing.local.hasWeatherDecision")] = true
                prefs[booleanPreferencesKey("camera.sharing.local.motionPaused")] = true
            }
            val repairStore = GroupCapturePreferencesStore(brokenDataStore)
            val repaired = repairStore.observeGlobalPauses("bob-uid").first()
            assertTrue("Repair must preserve user's explicit weather pause", repaired.weatherPaused)
            assertTrue("Repair must preserve motion pause", repaired.motionPaused)
            assertEquals(
                true,
                brokenDataStore.data.first()[booleanPreferencesKey("camera.sharing.bob-uid.hasWeatherDecision")],
            )
            assertEquals(
                "bob-uid",
                brokenDataStore.data.first()[stringPreferencesKey("camera.sharing.legacyAccountUid")],
            )
        } finally {
            scope.cancel()
        }
    }
}
