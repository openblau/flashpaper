package com.joeblau.flashpaper.core.sensors

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SensorsAndWeatherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. Per-Group Bitmask Preferences, Account Isolation, Pauses & Migration
    // -------------------------------------------------------------------------

    @Test
    fun perGroupBitmaskTogglingAndAccountIsolationPersistInDataStore() = runTest {
        val file = newPreferencesFile()
        val store = createTestStore(file, backgroundScope)

        assertEquals("camera.groupSensors.alice", GroupCapturePreferencesStore.accountPreferencesKeyName("alice"))

        // Initially all settings are disabled.
        val initialAlice = store.read("alice")
        for (setting in SensorSetting.entries) {
            assertFalse(initialAlice.isEnabled("friends", setting))
            assertTrue(initialAlice.activeGroupsFor(setting).isEmpty())
        }

        // Toggle settings independently for groups and accounts.
        store.toggle("alice", "friends", SensorSetting.MOTION)
        store.toggle("alice", "friends", SensorSetting.LOCK)
        store.toggle("alice", "family", SensorSetting.LOCATION)
        store.toggle("bob", "friends", SensorSetting.WEATHER)

        val alice = store.read("alice")
        val bob = store.read("bob")

        assertTrue(alice.isEnabled("friends", SensorSetting.MOTION))
        assertTrue(alice.isEnabled("friends", SensorSetting.LOCK))
        assertFalse(alice.isEnabled("friends", SensorSetting.LOCATION))
        assertFalse(alice.isEnabled("friends", SensorSetting.WEATHER))
        assertTrue(alice.isEnabled("family", SensorSetting.LOCATION))
        assertEquals(setOf("friends"), alice.activeGroupsFor(SensorSetting.MOTION))
        assertEquals(setOf("family"), alice.activeGroupsFor(SensorSetting.LOCATION))
        assertTrue(alice.activeGroupsFor(SensorSetting.WEATHER).isEmpty())

        // Bob's preferences for the same group ID are completely isolated from Alice's.
        assertTrue(bob.isEnabled("friends", SensorSetting.WEATHER))
        assertFalse(bob.isEnabled("friends", SensorSetting.MOTION))
        assertEquals(setOf("friends"), bob.activeGroupsFor(SensorSetting.WEATHER))

        // Toggling off clears the entry cleanly when bitmask becomes zero.
        store.toggle("alice", "family", SensorSetting.LOCATION)
        val afterClear = store.read("alice")
        assertFalse(afterClear.isEnabled("family", SensorSetting.LOCATION))
        assertEquals(0, afterClear.bitmaskFor("family"))
        assertFalse("family" in afterClear.groupBitmasks)
    }

    @Test
    fun globalPausesOverrideSharingWithoutClearingPerGroupChoicesAndMigrateLegacyWeather() = runTest {
        val file = newPreferencesFile()
        val store = createTestStore(file, backgroundScope)

        // Enable all 4 settings on "friends" before any global weather consent decision exists.
        for (setting in SensorSetting.entries) {
            store.setEnabled("alice", "friends", setting, true)
        }
        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("alice", SensorSetting.LOCATION, enabled = true)

        // Before weather consent is granted or migrated, weather sharing is OFF.
        val beforeMigration = store.read("alice")
        assertFalse(beforeMigration.hasWeatherDecision)
        assertFalse(beforeMigration.snapshotFor("friends").includeWeather)
        assertTrue(beforeMigration.snapshotFor("friends").includeLocation)
        assertTrue(beforeMigration.snapshotFor("friends").includeMotion)
        assertTrue(beforeMigration.snapshotFor("friends").keepEdits)

        // Legacy migration detects per-group WEATHER bit with !hasWeatherDecision and grants consent.
        val migrated = store.migrateLegacyWeatherConsentIfNeeded("alice", listOf("friends"))
        assertTrue(migrated)

        val afterMigration = store.read("alice")
        assertTrue(afterMigration.hasWeatherDecision)
        assertTrue(afterMigration.globalPauses.hasWeatherConsent)
        assertFalse(afterMigration.globalPauses.weatherPaused)
        assertTrue(afterMigration.snapshotFor("friends").includeWeather)

        // Pause location and motion globally: per-group bits stay set, effective selection turns off.
        store.setGlobalSharing("alice", SensorSetting.LOCATION, enabled = false)
        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = false)

        val pausedLocationAndMotion = store.read("alice")
        assertTrue(pausedLocationAndMotion.isEnabled("friends", SensorSetting.LOCATION))
        assertTrue(pausedLocationAndMotion.isEnabled("friends", SensorSetting.MOTION))
        val weatherOnly = pausedLocationAndMotion.snapshotFor("friends")
        assertFalse(weatherOnly.includeLocation)
        assertFalse(weatherOnly.includeMotion)
        assertTrue(weatherOnly.includeWeather)
        assertTrue(weatherOnly.keepEdits)

        // Pause weather globally: decision stays recorded so legacy migration will NOT re-enable it.
        store.setGlobalSharing("alice", SensorSetting.WEATHER, enabled = false)
        assertFalse(store.migrateLegacyWeatherConsentIfNeeded("alice", listOf("friends")))

        val pausedWeather = store.read("alice")
        assertTrue(pausedWeather.hasWeatherDecision)
        assertTrue(pausedWeather.isEnabled("friends", SensorSetting.WEATHER))
        assertFalse(pausedWeather.snapshotFor("friends").includeWeather)

        // Unpausing restores all saved per-group choices without re-selecting groups.
        store.setGlobalSharing("alice", SensorSetting.LOCATION, enabled = true)
        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("alice", SensorSetting.WEATHER, enabled = true)

        val restored = store.read("alice").snapshotFor("friends")
        assertTrue(restored.includeLocation)
        assertTrue(restored.includeMotion)
        assertTrue(restored.includeWeather)
        assertTrue(restored.keepEdits)
    }

    @Test
    fun globalSharingAndConsentRemainSeparateAcrossAccounts() = runTest {
        val store = createTestStore(newPreferencesFile(), backgroundScope)

        store.setGlobalSharing(SensorSetting.WEATHER, enabled = true, accountUid = "alice")
        store.setGlobalSharing(SensorSetting.LOCATION, enabled = false, accountUid = "alice")

        val alice = store.readGlobalPauses("alice")
        val bob = store.readGlobalPauses("bob")
        assertTrue(alice.hasWeatherConsent)
        assertTrue(alice.locationPaused)
        assertFalse(bob.hasWeatherConsent)
        assertFalse(bob.locationPaused)

        store.setGlobalSharing(SensorSetting.MOTION, enabled = false, accountUid = "bob")
        assertTrue(store.readGlobalPauses("bob").motionPaused)
        assertFalse(store.readGlobalPauses("alice").motionPaused)
        assertTrue(store.read("alice").globalPauses.hasWeatherConsent)
        assertFalse(store.read("bob").globalPauses.hasWeatherConsent)
    }

    @Test
    fun corruptGroupJsonIsRebuiltOnWriteWithoutLosingGlobalPauses() = runTest {
        val file = newPreferencesFile()
        val dataStore = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
        val store = GroupCapturePreferencesStore(dataStore)
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey(GroupCapturePreferencesStore.accountPreferencesKeyName("alice"))] = "{broken"
        }
        store.updateGlobalPauses("alice") {
            it.copy(motionPaused = true, hasMotionConsent = true, hasLocationConsent = true)
        }

        store.setEnabled("alice", "friends", SensorSetting.LOCATION, true)

        val restored = store.read("alice")
        assertTrue(restored.isEnabled("friends", SensorSetting.LOCATION))
        assertEquals(1, restored.groupBitmasks.size)
        assertTrue(restored.globalPauses.motionPaused)
        assertTrue(restored.globalPauses.hasMotionConsent)
        assertTrue(restored.globalPauses.hasLocationConsent)
    }

    @Test
    fun renamingGroupsMovesBitmasksKeepsNewIdChoicesAndIsIdempotent() = runTest {
        // #85 C0123: a remote key rotation renames phone tiles; saved choices follow the new id.
        val file = newPreferencesFile()
        val store = GroupCapturePreferencesStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { file })
        store.setEnabled("alice", "phone.old.crew", SensorSetting.MOTION, true)
        store.setEnabled("alice", "phone.old.crew", SensorSetting.LOCK, true)
        store.setEnabled("alice", "phone.old.club", SensorSetting.LOCATION, true)
        store.setEnabled("alice", "phone.new.club", SensorSetting.WEATHER, true)
        store.setEnabled("bob", "phone.old.crew", SensorSetting.LOCATION, true)
        val renames = mapOf("phone.old.crew" to "phone.new.crew", "phone.old.club" to "phone.new.club")

        store.renameGroups("alice", renames)
        store.renameGroups("alice", renames)

        val alice = store.read("alice")
        assertEquals(SensorSetting.MOTION.bitMask or SensorSetting.LOCK.bitMask, alice.bitmaskFor("phone.new.crew"))
        assertEquals("existing new-id choices win", SensorSetting.WEATHER.bitMask, alice.bitmaskFor("phone.new.club"))
        assertEquals(setOf("phone.new.crew", "phone.new.club"), alice.groupBitmasks.keys)
        assertEquals(SensorSetting.LOCATION.bitMask, store.read("bob").bitmaskFor("phone.old.crew"))
    }

    @Test
    fun accountPausesConsentAndRemovalAreIsolated() = runTest {
        val store = createTestStore(newPreferencesFile(), backgroundScope)
        store.setEnabled("alice", "friends", SensorSetting.MOTION, true)
        store.setEnabled("bob", "friends", SensorSetting.WEATHER, true)
        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("bob", SensorSetting.WEATHER, enabled = true)

        assertTrue(store.read("alice").globalPauses.hasMotionConsent)
        assertFalse(store.read("alice").globalPauses.hasWeatherConsent)
        assertTrue(store.read("bob").globalPauses.hasWeatherConsent)
        assertFalse(store.read("bob").globalPauses.hasMotionConsent)

        store.clearAccount("alice")

        val cleared = store.read("alice")
        assertTrue(cleared.groupBitmasks.isEmpty())
        assertEquals(GlobalSensorPauses(), cleared.globalPauses)
        assertFalse(cleared.hasWeatherDecision)
        assertTrue(store.read("bob").isEnabled("friends", SensorSetting.WEATHER))
        assertTrue(store.read("bob").globalPauses.hasWeatherConsent)
    }

    @Test
    fun concurrentGlobalPauseUpdatesPreserveAllFields() = runTest {
        val store = createTestStore(newPreferencesFile(), backgroundScope)
        coroutineScope {
            listOf<(GlobalSensorPauses) -> GlobalSensorPauses>(
                { it.copy(motionPaused = true) },
                { it.copy(weatherPaused = true) },
                { it.copy(locationPaused = true) },
                { it.copy(hasMotionConsent = true) },
                { it.copy(hasWeatherConsent = true) },
                { it.copy(hasLocationConsent = true) },
            ).forEach { transform ->
                launch(Dispatchers.IO) {
                    store.updateGlobalPauses("alice", transform)
                }
            }
        }

        assertEquals(
            GlobalSensorPauses(
                motionPaused = true,
                weatherPaused = true,
                locationPaused = true,
                hasMotionConsent = true,
                hasWeatherConsent = true,
                hasLocationConsent = true,
            ),
            store.readGlobalPauses("alice"),
        )
    }

    @Test
    fun productionStoreFactorySharesOneDataStorePerFile() = runTest {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = tempFolder.root
        }

        val first = GroupCapturePreferencesStore.create(context, backgroundScope, fileName = "shared")
        val second = GroupCapturePreferencesStore.create(context, backgroundScope, fileName = "shared")
        val different = GroupCapturePreferencesStore.create(context, backgroundScope, fileName = "different")

        assertSame(first, second)
        assertTrue(first !== different)
    }

    @Test
    fun productionStoreRecoversFromCorruptPreferencesFileOnWrites() = runTest {
        // #101 C0481: an unreadable file must not make writes throw CorruptionException.
        val filesDir = tempFolder.newFolder("corrupt_${UUID.randomUUID()}")
        val fileName = "corrupt_${UUID.randomUUID()}"
        val file = File(filesDir, "datastore/$fileName.preferences_pb")
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(0x0A, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F, 0x01, 0x02))
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
        }
        val store = GroupCapturePreferencesStore.create(context, backgroundScope, fileName = fileName)

        store.setEnabled("alice", "friends", SensorSetting.MOTION, true)
        store.updateGlobalPauses("alice") { it.copy(hasMotionConsent = true, locationPaused = true) }

        val restored = store.read("alice")
        assertTrue(restored.isEnabled("friends", SensorSetting.MOTION))
        assertTrue(restored.globalPauses.hasMotionConsent)
        assertTrue(restored.globalPauses.locationPaused)
    }

    // -------------------------------------------------------------------------
    // 2. MotionEstimate Priority, 3-Second Confidence Smoothing & MotionSensor
    // -------------------------------------------------------------------------

    @Test
    fun pureInMemoryGroupCapturePreferencesRespectGlobalPausesAndLockInvariant() {
        val prefs = GroupCapturePreferences(accountUid = "u1")
            .toggle("g1", SensorSetting.MOTION)
            .toggle("g1", SensorSetting.WEATHER)
            .toggle("g1", SensorSetting.LOCATION)
            .toggle("g1", SensorSetting.LOCK)
            .toggle("g2", SensorSetting.WEATHER)

        assertEquals(setOf("g1"), prefs.activeGroupsFor(SensorSetting.MOTION))
        assertEquals(setOf("g1", "g2"), prefs.activeGroupsFor(SensorSetting.WEATHER))
        assertEquals(setOf("g1"), prefs.activeGroupsFor(SensorSetting.LOCATION))
        assertEquals(setOf("g1"), prefs.activeGroupsFor(SensorSetting.LOCK))

        // Global pauses suppress motion and location while weather with consent stays active,
        // and LOCK is never pauseable.
        val pauses = GlobalSensorPauses(
            motionPaused = true,
            locationPaused = true,
            weatherPaused = false,
            hasWeatherConsent = true,
        )
        val selection = prefs.snapshotFor("g1", pauses)
        assertFalse(selection.includeMotion)
        assertFalse(selection.includeLocation)
        assertTrue(selection.includeWeather)
        assertTrue(selection.keepEdits)
        // Per-group choices remain intact even while paused.
        assertTrue(prefs.isEnabled("g1", SensorSetting.MOTION))
        assertTrue(prefs.isEnabled("g1", SensorSetting.LOCATION))
    }

    @Test
    fun motionEstimateEnforcesPriorityAndThreeSecondConfidenceDipSmoothing() {
        val nowMs = 10_000L
        val estimate = MotionEstimate(monotonicClockMs = { nowMs })

        assertNull(estimate.best(nowMs))

        // Uncertain reading omitted when no prior high confidence reading exists.
        estimate.update(setOf(CaptureActivity.STATIONARY), MotionConfidence.LOW, atMs = nowMs)
        assertNull(estimate.best(nowMs))

        // Simultaneous stationary + automotive -> moving mode (automotive) wins and persists.
        estimate.update(
            setOf(CaptureActivity.STATIONARY, CaptureActivity.AUTOMOTIVE),
            MotionConfidence.HIGH,
            atMs = nowMs,
        )
        assertEquals(CaptureActivity.AUTOMOTIVE, estimate.best(nowMs + 60_000L))

        // Non-high reading starts 3-second hold window; subsequent non-high does NOT extend it.
        estimate.update(setOf(CaptureActivity.WALKING), MotionConfidence.MEDIUM, atMs = nowMs + 61_000L)
        assertEquals(CaptureActivity.AUTOMOTIVE, estimate.best(nowMs + 62_000L))
        estimate.update(setOf(CaptureActivity.WALKING), MotionConfidence.MEDIUM, atMs = nowMs + 63_000L)
        assertEquals(CaptureActivity.AUTOMOTIVE, estimate.best(nowMs + 63_999L))
        assertEquals(CaptureActivity.WALKING, estimate.best(nowMs + 64_000L))

        // Simultaneous walking + running -> running wins.
        estimate.update(
            setOf(CaptureActivity.WALKING, CaptureActivity.RUNNING),
            MotionConfidence.HIGH,
            atMs = nowMs + 66_000L,
        )
        assertEquals(CaptureActivity.RUNNING, estimate.best(nowMs + 66_000L))

        // Empty flags clear all state without reviving prior high reading.
        estimate.update(emptySet(), MotionConfidence.HIGH, atMs = nowMs + 67_000L)
        assertNull(estimate.best(nowMs + 67_000L))
    }

    @Test
    fun motionWireCodecRoundTripsAndIgnoresUnknownValues() {
        for (activity in CaptureActivity.entries) {
            assertEquals(activity, parseWireCaptureActivity(activity.toWireValue()))
        }
        assertNull(parseWireCaptureActivity("teleporting"))
        assertNull(parseWireCaptureActivity(""))
        assertNull(parseWireCaptureActivity(null))
    }

    @Test
    fun motionSensorLifecycleGatesForegroundPermissionAndTargetGroups() {
        val nowMs = 1_000L
        val backend = FakeMotionBackend(available = true, permitted = true)
        val sensor = MotionSensor(backend = backend, monotonicClockMs = { nowMs })

        // Does not start when backgrounded or when no target group enables motion.
        sensor.updateMonitoring(isForeground = false, isGloballyAllowed = true, hasEnabledTargetGroup = true)
        assertFalse(sensor.isMonitoring.value)
        assertEquals(0, backend.startCount)

        sensor.updateMonitoring(isForeground = true, isGloballyAllowed = true, hasEnabledTargetGroup = false)
        assertFalse(sensor.isMonitoring.value)
        assertEquals(0, backend.startCount)

        // Starts only when foreground + allowed + target group + available + permitted.
        sensor.updateMonitoring(isForeground = true, isGloballyAllowed = true, hasEnabledTargetGroup = true)
        assertTrue(sensor.isMonitoring.value)
        assertEquals(1, backend.startCount)
        assertEquals(1, backend.resolveCount)

        sensor.updateMonitoring(isForeground = true, isGloballyAllowed = true, hasEnabledTargetGroup = true)
        assertEquals(1, backend.startCount)
        assertEquals(2, backend.resolveCount)

        // Uncertain detected activity (< 50) is omitted.
        backend.emitDetected(listOf(DetectedActivity.WALKING to 30))
        assertNull(sensor.current)

        // Confirmed transition reports activity; moving mode wins over simultaneous STILL.
        backend.emitTransition(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        backend.emitTransition(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        assertEquals(CaptureActivity.AUTOMOTIVE, sensor.current)

        // Backgrounding immediately stops monitoring and clears cached estimate.
        sensor.stop()
        assertFalse(sensor.isMonitoring.value)
        assertEquals(1, backend.stopCount)
        assertNull(sensor.current)

        // Late callback after stop() is ignored.
        backend.emitTransition(DetectedActivity.RUNNING, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        assertNull(sensor.current)
    }

    @Test
    fun failedMotionRegistrationStaysInactiveAndIgnoresRegistrationCallbacks() {
        val backend = FakeMotionBackend(available = true, permitted = true).apply {
            startResult = false
            emitDuringStart = true
        }
        val sensor = MotionSensor(backend = backend, monotonicClockMs = { 1_000L })

        sensor.monitor(true)

        assertFalse(sensor.isMonitoring.value)
        assertNull(sensor.current)
        assertEquals(0, backend.resolveCount)
    }

    @Test
    fun lateMotionRegistrationCannotReactivateStoppedSession() {
        val backend = FakeMotionBackend(available = true, permitted = true).apply {
            deferRegistration = true
        }
        val sensor = MotionSensor(backend = backend, monotonicClockMs = { 1_000L })
        sensor.monitor(true)
        assertFalse(sensor.isMonitoring.value)

        sensor.stop()
        backend.completeRegistration(started = true)

        assertFalse(sensor.isMonitoring.value)
        assertNull(sensor.current)
        assertEquals(0, backend.resolveCount)
    }

    @Test
    fun detectedActivityReplacesStaleTransitionModes() {
        val backend = FakeMotionBackend(available = true, permitted = true)
        val sensor = MotionSensor(backend = backend, monotonicClockMs = { 1_000L })
        sensor.monitor(true)
        backend.emitTransition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        backend.emitTransition(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER)

        backend.emitDetected(listOf(DetectedActivity.IN_VEHICLE to 95))
        assertEquals(CaptureActivity.AUTOMOTIVE, sensor.current)

        backend.emitTransition(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_EXIT)
        backend.emitTransition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_EXIT)
        assertEquals(CaptureActivity.AUTOMOTIVE, sensor.current)
    }

    // -------------------------------------------------------------------------
    // 3. LocationSensor 5-Min Refresh / 15-Min Expiry & WeatherArea Grid Math
    // -------------------------------------------------------------------------

    @Test
    fun locationSensorEnforcesFiveMinuteRefreshAndFifteenMinuteExpiry() = runTest {
        var nowMs = 1_700_000_000_000L
        val sf = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            horizontalAccuracyMeters = 12f,
            timestampEpochMs = nowMs,
        )
        val backend = FakeLocationBackend(permitted = true, currentFixProvider = { sf.copy(timestampEpochMs = nowMs) })
        var geocodeCalls = 0
        val geocoder = FakeLocationGeocoder { _, _ ->
            geocodeCalls += 1
            "San Francisco, CA"
        }
        val sensor = LocationSensor(backend = backend, geocoder = geocoder, clockMs = { nowMs })

        // First call with missing fix refreshes coarse weather location without reverse-geocoding (F233).
        assertTrue(sensor.refreshWeatherLocationIfStale(nowMs))
        assertEquals(1, backend.currentLocationRequests)
        assertEquals(0, geocodeCalls)
        assertNull(sensor.lastKnownPlaceName.value)
        assertEquals(WeatherArea(37.75, -122.38229093464511), sensor.resolveWeatherArea(nowMs))

        // At 4m 59.999s (299_999 ms < 300s), fix is NOT stale -> skip refresh.
        nowMs += Constants.WEATHER_LOCATION_REFRESH_MS - 1L
        assertFalse(sensor.isWeatherLocationStale(nowMs))
        assertFalse(sensor.refreshWeatherLocationIfStale(nowMs))
        assertEquals(1, backend.currentLocationRequests)

        // At exact 5m (300_000 ms), fix IS stale -> refresh triggers.
        nowMs += 1L
        assertTrue(sensor.isWeatherLocationStale(nowMs))
        assertTrue(sensor.refreshWeatherLocationIfStale(nowMs))
        assertEquals(2, backend.currentLocationRequests)

        // Exact 15-minute expiry boundary (900_000 ms accepted; 900_001 ms rejected).
        val fixTime = sensor.lastKnownLocation.value!!.timestampEpochMs
        assertEquals(
            WeatherArea(37.75, -122.38229093464511),
            sensor.resolveWeatherArea(fixTime + Constants.WEATHER_LOCATION_MAX_AGE_MS),
        )
        assertNull(sensor.resolveWeatherArea(fixTime + Constants.WEATHER_LOCATION_MAX_AGE_MS + 1L))
        // Future clock skew > 15m also rejected.
        assertNull(sensor.resolveWeatherArea(fixTime - Constants.WEATHER_LOCATION_MAX_AGE_MS - 1L))

        // Revoking location permission blocks weather area resolution.
        backend.permitted = false
        assertNull(sensor.resolveWeatherArea(fixTime))
    }

    @Test
    fun weatherAreaCoarseRoundingAndAppleV1GridCellMatchExactBounds() {
        // Apple latitude-compensated cell centers, not independent 0.1-degree rounding.
        val area = WeatherArea.fromCoordinates(37.7749, -122.4194)
        assertEquals(WeatherArea(37.75, -122.38229093464511), area)
        assertNull(WeatherArea.fromCoordinates(91.0, 0.0))
        assertNull(WeatherArea.fromCoordinates(Double.NaN, -122.0))

        // Apple 1:1 WeatherGridCell ("v1/<row>/<col>") math and bounds.
        val nowMs = 1_700_000_000_000L
        val cell = WeatherGridCell.fromCoordinates(
            latitude = 37.7749,
            longitude = -122.4194,
            fixTimestampEpochMs = nowMs,
            nowEpochMs = nowMs,
            horizontalAccuracyMeters = 10f,
        )
        assertNotNull(cell)
        cell!!

        val distanceMeters = Formatters.haversineMeters(
            37.7749,
            -122.4194,
            cell.centerLatitude,
            cell.centerLongitude,
        )
        assertTrue("Expected cell center >100m from exact GPS, was $distanceMeters", distanceMeters > 100.0)
        assertTrue("Expected cell center <9000m from exact GPS, was $distanceMeters", distanceMeters < 9_000.0)

        // Exact wire round-trip and conversion back from WeatherArea.
        assertEquals(cell, WeatherGridCell.decode(cell.encoded))
        assertEquals(cell, cell.toWeatherArea().toWeatherGridCell())

        // Exact Apple rejection cases (CaptureSensorTests.swift:197-200).
        assertNull(WeatherGridCell.decode("v2/0/0"))
        assertNull(WeatherGridCell.decode("v1/1800/1"))
        assertNull(WeatherGridCell.decode("v1/0/1000"))
        assertNull(WeatherGridCell.decode("v1/1799/35990")) // > 12 UTF-8 bytes
        assertNull(WeatherGridCell.decode("v1/-1/0"))
        assertNull(
            WeatherGridCell.fromCoordinates(
                latitude = 37.7749,
                longitude = -122.4194,
                fixTimestampEpochMs = nowMs,
                nowEpochMs = nowMs + 901_000L,
            ),
        )
        assertNull(
            WeatherGridCell.fromCoordinates(
                latitude = 37.7749,
                longitude = -122.4194,
                horizontalAccuracyMeters = -1f,
            ),
        )
    }

    @Test
    fun olderLocationReadCannotReplaceNewerFixOrItsPlaceName() = runTest {
        val nowMs = 1_700_000_000_000L
        val older = LocationFix(37.0, -122.0, horizontalAccuracyMeters = 10f, timestampEpochMs = nowMs - 1_000L)
        val newer = LocationFix(40.0, -74.0, horizontalAccuracyMeters = 10f, timestampEpochMs = nowMs)
        val fixes = ArrayDeque(listOf(older, newer))
        val backend = FakeLocationBackend(permitted = true, currentFixProvider = { fixes.removeFirst() })
        val firstGeocodeStarted = CompletableDeferred<Unit>()
        val releaseFirstGeocode = CompletableDeferred<Unit>()
        val geocoder = FakeLocationGeocoder { latitude, _ ->
            if (latitude == older.latitude) {
                firstGeocodeStarted.complete(Unit)
                releaseFirstGeocode.await()
                "Old City"
            } else {
                "New City"
            }
        }
        val sensor = LocationSensor(backend, geocoder, clockMs = { nowMs })

        val firstRead = async { sensor.refreshCurrentLocation() }
        firstGeocodeStarted.await()
        val secondRead = async { sensor.refreshCurrentLocation() }
        assertEquals(newer, secondRead.await())
        releaseFirstGeocode.complete(Unit)
        assertNull(firstRead.await())

        val current = sensor.currentLocation()
        assertEquals(newer, current?.fix)
        assertEquals("New City", current?.placeName)

        sensor.seedLocation(older, placeName = "Paired City")
        sensor.seedLocation(newer)
        assertEquals(newer, sensor.currentLocation()?.fix)
        assertNull(sensor.currentLocation()?.placeName)
    }

    @Test
    fun reusedPlaceNameKeepsItsGeocodedAnchorSoSmallStepsCannotDrift() = runTest {
        // #101 C0474: each step is under 50 m from the last, but the run moves well past 50 m.
        val nowMs = 1_700_000_000_000L
        val stepDegrees = 30.0 / 111_320.0
        val origin = LocationFix(37.0, -122.0, horizontalAccuracyMeters = 5f, timestampEpochMs = nowMs)
        val steps = (1..3).map { i ->
            origin.copy(latitude = origin.latitude + i * stepDegrees, timestampEpochMs = nowMs + i)
        }
        val fixes = ArrayDeque(steps)
        val backend = FakeLocationBackend(permitted = true, currentFixProvider = { fixes.removeFirst() })
        var geocodes = 0
        val geocoder = FakeLocationGeocoder { _, _ ->
            geocodes++
            "Moved City"
        }
        val sensor = LocationSensor(backend, geocoder, clockMs = { nowMs })
        sensor.seedLocation(origin, placeName = "Origin City")

        // ~30 m from the anchor: reuse the name.
        assertEquals(steps[0], sensor.refreshCurrentLocation())
        assertEquals("Origin City", sensor.currentLocation()?.placeName)
        assertEquals(0, geocodes)

        // ~60 m from the anchor (only ~30 m from the previous fix): must geocode again.
        assertEquals(steps[1], sensor.refreshCurrentLocation())
        assertEquals(1, geocodes)
        assertEquals(LocationReading(steps[1], "Moved City"), sensor.currentLocation())

        // The new anchor is steps[1], so the next ~30 m step reuses its name.
        assertEquals(steps[2], sensor.refreshCurrentLocation())
        assertEquals(1, geocodes)
        assertEquals(LocationReading(steps[2], "Moved City"), sensor.currentLocation())
    }

    @Test
    fun reusedPlaceNameIsRecheckedAgainstAnchorCommittedConcurrently() = runBlocking {
        // #101 C0474: a geocoded fix far away commits between a near fix's checks and its commit.
        val nowMs = 1_700_000_000_000L
        val origin = LocationFix(37.0, -122.0, horizontalAccuracyMeters = 5f, timestampEpochMs = nowMs)
        val far = origin.copy(latitude = 37.01, timestampEpochMs = nowMs + 1)
        val near = origin.copy(latitude = 37.0 + 10.0 / 111_320.0, timestampEpochMs = nowMs + 2)
        val farGeocodeStarted = CompletableDeferred<Unit>()
        val releaseFarGeocode = CompletableDeferred<Unit>()
        val farCommitted = CountDownLatch(1)
        val nearThreadName = "near-location-read"
        var nearChecks = 0
        val backend = object : LocationBackend {
            override fun hasLocationPermission(): Boolean {
                if (Thread.currentThread().name.startsWith(nearThreadName)) {
                    nearChecks++
                    // Checks 1-2 run before the near fix's decision; any later check sits between
                    // its decision and its commit, which is where the far fix lands.
                    if (nearChecks == 3) {
                        releaseFarGeocode.complete(Unit)
                        farCommitted.await(5, TimeUnit.SECONDS)
                    }
                }
                return true
            }

            override fun hasFineLocationPermission(): Boolean = true
            override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix =
                if (Thread.currentThread().name.startsWith(nearThreadName)) near else far

            override suspend fun getLastKnownLocation(): LocationFix? = null
        }
        val geocoder = FakeLocationGeocoder { latitude, _ ->
            when (latitude) {
                far.latitude -> {
                    farGeocodeStarted.complete(Unit)
                    releaseFarGeocode.await()
                    "Far City"
                }
                else -> "Near City"
            }
        }
        val sensor = LocationSensor(backend, geocoder, clockMs = { nowMs })
        sensor.seedLocation(origin, placeName = "Origin City")
        val nearDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, nearThreadName) }
            .asCoroutineDispatcher()
        try {
            val farRead = async(Dispatchers.Default) {
                sensor.refreshCurrentLocation().also {
                    if (sensor.currentLocation()?.fix == far) farCommitted.countDown()
                }
            }
            farGeocodeStarted.await()
            val nearRead = async(nearDispatcher) { sensor.refreshCurrentLocation() }
            nearRead.await()
            releaseFarGeocode.complete(Unit)
            farRead.await()

            val reading = sensor.currentLocation()!!
            val pairedNames = when (reading.fix) {
                far -> setOf("Far City")
                // Near the origin anchor, or geocoded on its own: never the far fix's name.
                near -> setOf("Origin City", "Near City")
                else -> error("unexpected fix ${reading.fix}")
            }
            assertTrue("${reading.placeName} is not paired with ${reading.fix}", reading.placeName in pairedNames)
        } finally {
            nearDispatcher.close()
        }
    }

    @Test
    fun locationAgeUsesMonotonicClockWhenWallClockIsSkewed() = runTest {
        // #101 C0477: the wall clock is 20 minutes ahead of the provider's fix time.
        val fixEpochMs = 1_700_000_000_000L
        var wallClockMs = fixEpochMs + 20 * 60_000L
        var elapsedNanos = 50_000_000_000L
        val fix = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            horizontalAccuracyMeters = 12f,
            timestampEpochMs = fixEpochMs,
            elapsedRealtimeNanos = elapsedNanos,
        )
        val backend = FakeLocationBackend(permitted = true, currentFixProvider = { fix })
        val sensor = LocationSensor(
            backend = backend,
            geocoder = FakeLocationGeocoder { _, _ -> "San Francisco, CA" },
            clockMs = { wallClockMs },
            elapsedRealtimeNanos = { elapsedNanos },
        )
        sensor.seedLocation(fix)

        // Just captured on the monotonic clock: fresh and usable despite the wall-clock skew.
        assertFalse(sensor.isWeatherLocationStale())
        assertFalse(sensor.refreshWeatherLocationIfStale())
        assertEquals(0, backend.currentLocationRequests)
        assertEquals(WeatherArea(37.75, -122.38229093464511), sensor.resolveWeatherArea())
        assertNotNull(sensor.resolveWeatherGridCell())

        // Wall clock jumps back to match the fix, but 16 real minutes pass: stale and expired.
        wallClockMs = fixEpochMs
        elapsedNanos += 16 * 60_000L * 1_000_000L
        assertTrue(sensor.isWeatherLocationStale())
        assertNull(sensor.resolveWeatherArea())
        assertNull(sensor.resolveWeatherGridCell())

        // Exact boundaries: 5 minutes is stale, 15 minutes is the last accepted expiry instant.
        elapsedNanos = fix.elapsedRealtimeNanos!! + Constants.WEATHER_LOCATION_REFRESH_MS * 1_000_000L - 1_000_000L
        assertFalse(sensor.isWeatherLocationStale())
        elapsedNanos += 1_000_000L
        assertTrue(sensor.isWeatherLocationStale())
        elapsedNanos = fix.elapsedRealtimeNanos!! + Constants.WEATHER_LOCATION_MAX_AGE_MS * 1_000_000L
        assertNotNull(sensor.resolveWeatherArea())
        elapsedNanos += 1_000_000L
        assertNull(sensor.resolveWeatherArea())
    }

    @Test
    fun permissionLossClearsCacheAndInvalidatesInflightGeocoding() = runTest {
        val nowMs = 1_700_000_000_000L
        val initial = LocationFix(37.0, -122.0, horizontalAccuracyMeters = 10f, timestampEpochMs = nowMs)
        val next = initial.copy(latitude = 40.0, timestampEpochMs = nowMs + 1_000L)
        val backend = FakeLocationBackend(permitted = true, currentFixProvider = { next })
        val geocodeStarted = CompletableDeferred<Unit>()
        val releaseGeocode = CompletableDeferred<Unit>()
        val geocoder = FakeLocationGeocoder { _, _ ->
            geocodeStarted.complete(Unit)
            releaseGeocode.await()
            "Delayed City"
        }
        val sensor = LocationSensor(backend, geocoder, clockMs = { nowMs })
        sensor.seedLocation(initial, placeName = "Initial City")

        backend.permitted = false
        assertFalse(sensor.onPermissionStateChanged())
        assertNull(sensor.lastKnownLocation.value)
        assertNull(sensor.lastKnownPlaceName.value)

        backend.permitted = true
        val read = async { sensor.refreshCurrentLocation() }
        geocodeStarted.await()
        backend.permitted = false
        sensor.onPermissionStateChanged()
        releaseGeocode.complete(Unit)

        assertNull(read.await())
        assertNull(sensor.currentLocation())
        assertNull(sensor.lastKnownPlaceName.value)
    }

    // -------------------------------------------------------------------------
    // 4. GoogleWeatherClient HTTP Parsing, Hourly Cache & Offline Fallbacks
    // -------------------------------------------------------------------------

    @Test
    fun googleWeatherClientParsesHourlyHistoryCachesByHourAndUsesCoarseCoordinatesOnly() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val captureMs = Instant.parse("2026-12-13T16:25:00Z").toEpochMilli()
            val nowMs = Instant.parse("2026-12-13T18:30:00Z").toEpochMilli()

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "historyHours": [
                            {
                              "interval": {
                                "startTime": "2026-12-13T15:00:00Z",
                                "endTime": "2026-12-13T16:00:00Z"
                              },
                              "isDaytime": true,
                              "temperature": { "degrees": 13.0, "unit": "CELSIUS" },
                              "weatherCondition": {
                                "type": "CLOUDY",
                                "description": { "text": "Cloudy", "languageCode": "en" }
                              }
                            },
                            {
                              "interval": {
                                "startTime": "2026-12-13T16:00:00Z",
                                "endTime": "2026-12-13T17:00:00Z"
                              },
                              "isDaytime": true,
                              "temperature": { "degrees": 15.5, "unit": "CELSIUS" },
                              "weatherCondition": {
                                "type": "RAIN",
                                "description": { "text": "Rain", "languageCode": "en" }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            val client = GoogleWeatherClient(
                apiKey = "test-api-key",
                baseUrl = server.url("/").toString(),
                clockMs = { nowMs },
                androidPackageName = "com.joeblau.flashpaper.debug",
                androidCertSha1 = "8f:9f:a6:f0:2b:b1:aa:0a:89:8a:86:f2:9b:0c:f7:14:b2:b7:b8:91",
            )

            assertEquals("Google Weather", client.attribution.providerName)
            assertEquals(Constants.GOOGLE_WEATHER_ATTRIBUTION_URL, client.attribution.legalUrl)

            val area = WeatherArea.fromCoordinates(37.7749, -122.4194)!!
            val firstResult = client.lookupHourlyWeather(area, captureMs)
            assertTrue(firstResult.isSuccess)
            val weather = firstResult.getOrNull()
            assertNotNull(weather)
            assertEquals(15.5, weather!!.temperatureCelsius, 0.001)
            assertEquals("Rain", weather.conditionDescription)
            assertEquals("cloud.rain.fill", weather.conditionSymbol)
            assertTrue(weather.isDaylight)

            val recorded = server.takeRequest()
            val url = recorded.requestUrl!!
            assertEquals("/v1/history/hours:lookup", url.encodedPath)
            assertEquals("37.75", url.queryParameter("location.latitude"))
            assertEquals("-122.3823", url.queryParameter("location.longitude"))
            assertEquals("METRIC", url.queryParameter("unitsSystem"))
            assertEquals("test-api-key", url.queryParameter("key"))
            assertEquals("com.joeblau.flashpaper.debug", recorded.getHeader(GoogleWeatherClient.HEADER_ANDROID_PACKAGE))
            assertEquals(
                "8F9FA6F02BB1AA0A898A86F29B0CF714B2B7B891",
                recorded.getHeader(GoogleWeatherClient.HEADER_ANDROID_CERT),
            )
            assertEquals(1, server.requestCount)
            assertEquals(1, client.cacheSize())

            // Second lookup in the same hour (16:50Z vs 16:25Z) hits the in-memory hourly LRU cache!
            val sameHourCaptureMs = Instant.parse("2026-12-13T16:50:00Z").toEpochMilli()
            val cachedResult = client.lookupHourlyWeather(area, sameHourCaptureMs)
            assertEquals(weather, cachedResult.getOrNull())
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun googleWeatherClientCurrentConditionsAndGracefulFallbacks() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val nowMs = Instant.parse("2026-12-13T18:30:00Z").toEpochMilli()
            val recentCaptureMs = nowMs - 60_000L
            val area = WeatherArea(37.8, -122.4)

            // 1. Missing API key returns null gracefully without hitting the network.
            val unconfigured = GoogleWeatherClient(
                apiKey = "",
                baseUrl = server.url("/").toString(),
                clockMs = { nowMs },
            )
            assertNull(unconfigured.lookupHourlyWeather(area, recentCaptureMs).getOrNull())
            assertEquals(0, server.requestCount)

            // 2. Offline returns null gracefully without hitting the network.
            val offline = GoogleWeatherClient(
                apiKey = "key",
                baseUrl = server.url("/").toString(),
                isOnline = { false },
                clockMs = { nowMs },
            )
            assertNull(offline.lookupHourlyWeather(area, recentCaptureMs).getOrNull())
            assertEquals(0, server.requestCount)

            // 3. Future timestamp (> 5 minutes ahead) rejected without network call.
            val online = GoogleWeatherClient(
                apiKey = "key",
                baseUrl = server.url("/").toString(),
                clockMs = { nowMs },
            )
            assertNull(online.lookupHourlyWeather(area, nowMs + 301_000L).getOrNull())
            assertEquals(0, server.requestCount)

            // 4. Recent capture calls currentConditions:lookup and converts Fahrenheit if returned.
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "currentTime": "2026-12-13T18:29:00Z",
                          "isDaytime": false,
                          "temperature": { "degrees": 68.0, "unit": "FAHRENHEIT" },
                          "weatherCondition": {
                            "type": "CLEAR",
                            "description": { "text": "Clear", "languageCode": "en" }
                          }
                        }
                        """.trimIndent(),
                    ),
            )
            val recent = online.lookupHourlyWeather(area, recentCaptureMs).getOrNull()
            assertNotNull(recent)
            assertEquals(20.0, recent!!.temperatureCelsius, 0.001)
            assertEquals("Clear", recent.conditionDescription)
            assertEquals("moon.stars.fill", recent.conditionSymbol)
            assertFalse(recent.isDaylight)
            assertEquals("/v1/currentConditions:lookup", server.takeRequest().requestUrl!!.encodedPath)

            // 5. Server 500 error degrades gracefully to null and does NOT poison cache.
            online.clearCache()
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(500))
            assertNull(online.lookupHourlyWeather(area, recentCaptureMs).getOrNull())
            assertEquals(0, online.cacheSize())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun googleWeatherClientLazilyResolvesCertSha1ProviderOnceOnFirstRequest() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val nowMs = Instant.parse("2026-12-13T18:30:00Z").toEpochMilli()
            val recentCaptureMs = nowMs - 60_000L
            var providerInvocations = 0

            val client = GoogleWeatherClient(
                apiKey = "test-key",
                baseUrl = server.url("/").toString(),
                clockMs = { nowMs },
                androidPackageName = "com.joeblau.flashpaper",
                androidCertSha1Provider = {
                    providerInvocations++
                    "aa:bb:cc:dd"
                },
            )
            // Must NOT invoke cert SHA-1 provider during construction (cold start main thread!).
            assertEquals(0, providerInvocations)

            val responseBody = """
                {
                  "currentTime": "2026-12-13T18:29:00Z",
                  "isDaytime": true,
                  "temperature": { "degrees": 21.0, "unit": "CELSIUS" },
                  "weatherCondition": { "type": "CLEAR", "description": { "text": "Clear" } }
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))
            server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

            assertNotNull(client.lookupHourlyWeather(WeatherArea(37.8, -122.4), recentCaptureMs).getOrNull())
            assertNotNull(client.lookupHourlyWeather(WeatherArea(40.7, -74.0), recentCaptureMs).getOrNull())

            assertEquals(1, providerInvocations)
            val firstReq = server.takeRequest()
            val secondReq = server.takeRequest()
            assertEquals("AABBCCDD", firstReq.getHeader(GoogleWeatherClient.HEADER_ANDROID_CERT))
            assertEquals("AABBCCDD", secondReq.getHeader(GoogleWeatherClient.HEADER_ANDROID_CERT))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun weatherSigningCertificateSelectionPrefersCurrentSignerAndLatestHistoryEntry() {
        assertEquals(
            "current",
            GoogleWeatherClient.selectCurrentSigningCertificate(
                currentSigners = listOf("current"),
                signingHistory = listOf("oldest", "previous"),
            ),
        )
        assertEquals(
            "current",
            GoogleWeatherClient.selectCurrentSigningCertificate(
                currentSigners = emptyList(),
                signingHistory = listOf("oldest", "current"),
            ),
        )
        assertNull(GoogleWeatherClient.selectCurrentSigningCertificate<String>(null, null))
    }

    // -------------------------------------------------------------------------
    // 5. CaptureSensorCoordinator Snapshot Isolation & Lifecycle
    // -------------------------------------------------------------------------

    @Test
    fun snapshotIsolationEmitsWeatherAreaWithNullGpsWhenLocationDisabled() = runTest {
        val wallMs = 1_700_000_000_000L
        val monoMs = 5_000L

        val store = createTestStore(newPreferencesFile(), backgroundScope)
        val motionBackend = FakeMotionBackend(available = true, permitted = true)
        val motionSensor = MotionSensor(motionBackend, monotonicClockMs = { monoMs })
        val sfFix = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            horizontalAccuracyMeters = 8f,
            timestampEpochMs = wallMs,
        )
        val locationBackend = FakeLocationBackend(permitted = true, currentFixProvider = { sfFix })
        val geocoder = FakeLocationGeocoder { _, _ -> "San Francisco, CA" }
        val locationSensor = LocationSensor(locationBackend, geocoder, clockMs = { wallMs })

        val coordinator = CaptureSensorCoordinator(
            preferencesStore = store,
            motionSensor = motionSensor,
            locationSensor = locationSensor,
            clockMs = { wallMs },
        )

        // "friends": weather ONLY (location OFF, motion OFF).
        // "family": location ONLY (weather OFF, motion OFF).
        // "runners": motion + lock ONLY.
        store.setEnabled("alice", "friends", SensorSetting.WEATHER, true)
        store.setEnabled("alice", "family", SensorSetting.LOCATION, true)
        store.setEnabled("alice", "runners", SensorSetting.MOTION, true)
        store.setEnabled("alice", "runners", SensorSetting.LOCK, true)
        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("alice", SensorSetting.LOCATION, enabled = true)

        // Foregrounding runs legacy weather migration, starts motion, and refreshes stale weather fix.
        coordinator.onCameraForegroundChanged(
            accountUid = "alice",
            activeGroupIds = listOf("friends", "family", "runners"),
            isForeground = true,
        )
        assertTrue(motionSensor.isMonitoring.value)
        assertEquals(1, locationBackend.currentLocationRequests)

        motionBackend.emitTransition(DetectedActivity.RUNNING, ActivityTransition.ACTIVITY_TRANSITION_ENTER)

        // Weather-only group MUST emit coarse weatherArea and strictly null GPS/placeName/activity!
        val friendsSnapshot = coordinator.captureSnapshot("alice", "friends", nowEpochMs = wallMs)
        assertEquals(WeatherArea(37.75, -122.38229093464511), friendsSnapshot.weatherArea)
        assertNull(friendsSnapshot.latitude)
        assertNull(friendsSnapshot.longitude)
        assertNull(friendsSnapshot.placeName)
        assertNull(friendsSnapshot.activity)
        assertEquals(wallMs, friendsSnapshot.capturedAtEpochMs)

        // Location-only group MUST emit GPS + placeName and strictly null weatherArea!
        val familySnapshot = coordinator.captureSnapshot("alice", "family", nowEpochMs = wallMs)
        assertEquals(37.7749, familySnapshot.latitude!!, 0.0001)
        assertEquals(-122.4194, familySnapshot.longitude!!, 0.0001)
        assertEquals("San Francisco, CA", familySnapshot.placeName)
        assertNull(familySnapshot.weatherArea)
        assertNull(familySnapshot.activity)

        // Runners group emits activity + keepsEdits, null GPS and null weatherArea.
        val runnersResult = coordinator.captureResult("alice", "runners", nowEpochMs = wallMs)
        assertEquals(CaptureActivity.RUNNING, runnersResult.snapshot.activity)
        assertTrue(runnersResult.keepsEdits)
        assertNull(runnersResult.snapshot.latitude)
        assertNull(runnersResult.snapshot.weatherArea)

        // Stale location fix (> 15 minutes) drops weatherArea even when weather is enabled.
        val staleWeatherSnapshot = coordinator.captureSnapshot(
            accountUid = "alice",
            groupId = "friends",
            nowEpochMs = wallMs + Constants.WEATHER_LOCATION_MAX_AGE_MS + 1_000L,
        )
        assertNull(staleWeatherSnapshot.weatherArea)

        // Backgrounding immediately stops motion monitoring so motion is omitted.
        coordinator.onCameraBackgrounded()
        assertFalse(motionSensor.isMonitoring.value)
        val afterBackground = coordinator.captureSnapshot("alice", "runners", nowEpochMs = wallMs)
        assertNull(afterBackground.activity)
    }

    @Test
    fun foregroundAndCaptureRequireCurrentEligibilityAndAccountResetClearsSensors() = runTest {
        val nowMs = 1_700_000_000_000L
        val store = createTestStore(newPreferencesFile(), backgroundScope)
        val motionBackend = FakeMotionBackend(available = true, permitted = true)
        val motionSensor = MotionSensor(motionBackend, monotonicClockMs = { 5_000L })
        val fix = LocationFix(37.7749, -122.4194, horizontalAccuracyMeters = 8f, timestampEpochMs = nowMs)
        val locationBackend = FakeLocationBackend(permitted = true, currentFixProvider = { fix })
        val locationSensor = LocationSensor(locationBackend, FakeLocationGeocoder { _, _ -> "San Francisco, CA" })
        val coordinator = CaptureSensorCoordinator(store, motionSensor, locationSensor, clockMs = { nowMs })
        store.setEnabled("alice", "friends", SensorSetting.MOTION, true)
        store.setEnabled("alice", "friends", SensorSetting.LOCATION, true)

        coordinator.onCameraForegroundChanged("alice", listOf("friends"), isForeground = true)

        assertFalse(motionSensor.isMonitoring.value)
        assertEquals(0, locationBackend.currentLocationRequests)
        val withoutConsent = coordinator.captureSnapshot("alice", "friends", nowMs)
        assertNull(withoutConsent.activity)
        assertNull(withoutConsent.latitude)
        assertNull(withoutConsent.placeName)

        store.setGlobalSharing("alice", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("alice", SensorSetting.LOCATION, enabled = true)
        coordinator.onCameraForegroundChanged("alice", listOf("friends"), isForeground = true)

        assertTrue(motionSensor.isMonitoring.value)
        assertEquals(1, locationBackend.currentLocationRequests)
        assertEquals(true, locationBackend.lastHighAccuracy)
        motionBackend.emitTransition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        val eligible = coordinator.captureSnapshot("alice", "friends", nowMs)
        assertEquals(CaptureActivity.WALKING, eligible.activity)
        assertEquals(fix.latitude, eligible.latitude!!, 0.0001)
        assertEquals("San Francisco, CA", eligible.placeName)

        locationBackend.permitted = false
        motionBackend.permitted = false
        val afterPermissionLoss = coordinator.captureSnapshot("alice", "friends", nowMs)
        assertNull(afterPermissionLoss.activity)
        assertNull(afterPermissionLoss.latitude)
        assertNull(afterPermissionLoss.placeName)

        locationBackend.permitted = true
        motionBackend.permitted = true
        locationSensor.seedLocation(fix, placeName = "Private City")
        coordinator.resetForAccountChange()
        assertFalse(motionSensor.isMonitoring.value)
        assertNull(locationSensor.lastKnownLocation.value)
        assertNull(locationSensor.lastKnownPlaceName.value)
    }

    @Test
    fun sensorSharingPromptsAndSettingsMetadataMatchAppleParity() {
        assertEquals(
            listOf(SensorSetting.MOTION, SensorSetting.WEATHER, SensorSetting.LOCATION),
            SensorSettingsMetadata.SETTINGS_ROW_ORDER,
        )
        assertTrue(SensorSharingPrompt.WEATHER.detail.contains("11 km"))
        assertTrue(SensorSharingPrompt.requiresConsentDialog(SensorSetting.WEATHER, SensorAccess.NOT_DETERMINED))
        assertFalse(SensorSharingPrompt.requiresConsentDialog(SensorSetting.LOCATION, SensorAccess.NOT_DETERMINED))
        assertFalse(SensorSharingPrompt.requiresConsentDialog(SensorSetting.MOTION, SensorAccess.NOT_DETERMINED))
        assertTrue(SensorSharingPrompt.requiresConsentDialog(SensorSetting.LOCATION, SensorAccess.DENIED))
        assertTrue(
            SensorSharingPrompt.WEATHER.formattedMessage(SensorAccess.DENIED)
                .contains("\n\n${SensorSharingPrompt.WEATHER.deniedSettingsHint}"),
        )
        assertEquals(
            "San Francisco, CA",
            AndroidLocationGeocoder.formatPlaceName("San Francisco", null, "CA", "United States", null),
        )
    }

    // -------------------------------------------------------------------------
    // Helpers & Fakes
    // -------------------------------------------------------------------------

    private fun newPreferencesFile(): File =
        File(tempFolder.root, "sensors_${UUID.randomUUID()}.preferences_pb")

    private fun createTestStore(file: File, scope: CoroutineScope): GroupCapturePreferencesStore {
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        return GroupCapturePreferencesStore(dataStore)
    }

    private class FakeMotionBackend(
        var available: Boolean = true,
        var permitted: Boolean = true,
    ) : MotionBackend {
        var startCount: Int = 0
            private set
        var stopCount: Int = 0
            private set
        var startResult: Boolean = true
        var emitDuringStart: Boolean = false
        var deferRegistration: Boolean = false
        var resolveCount: Int = 0
            private set

        private var registrationCallback: ((Boolean) -> Unit)? = null
        private var onTransition: ((Int, Int) -> Unit)? = null
        private var onDetected: ((List<Pair<Int, Int>>) -> Unit)? = null

        override fun isAvailable(): Boolean = available

        override fun hasPermission(): Boolean = permitted

        override fun startMonitoring(
            onTransition: (activityType: Int, transitionType: Int) -> Unit,
            onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
            onRegistrationResult: (Boolean) -> Unit,
        ) {
            if (!available || !permitted) {
                onRegistrationResult(false)
                return
            }
            startCount++
            this.onTransition = onTransition
            this.onDetected = onDetected
            if (emitDuringStart) {
                onTransition(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
            }
            if (deferRegistration) {
                registrationCallback = onRegistrationResult
            } else {
                onRegistrationResult(startResult)
            }
        }

        fun completeRegistration(started: Boolean) {
            registrationCallback?.invoke(started)
            registrationCallback = null
        }

        override fun resolveCurrentActivity() {
            resolveCount++
        }

        override fun stopMonitoring() {
            stopCount++
            onTransition = null
            onDetected = null
        }

        fun emitTransition(activityType: Int, transitionType: Int) {
            onTransition?.invoke(activityType, transitionType)
        }

        fun emitDetected(activities: List<Pair<Int, Int>>) {
            onDetected?.invoke(activities)
        }
    }

    private class FakeLocationBackend(
        var permitted: Boolean = true,
        var finePermitted: Boolean = true,
        private val currentFixProvider: () -> LocationFix?,
        private val lastKnownProvider: () -> LocationFix? = currentFixProvider,
    ) : LocationBackend {
        var currentLocationRequests: Int = 0
            private set
        var lastHighAccuracy: Boolean? = null
            private set

        override fun hasLocationPermission(): Boolean = permitted

        override fun hasFineLocationPermission(): Boolean = permitted && finePermitted

        override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix? {
            if (!permitted) return null
            currentLocationRequests++
            lastHighAccuracy = highAccuracy
            return currentFixProvider()
        }

        override suspend fun getLastKnownLocation(): LocationFix? {
            if (!permitted) return null
            return lastKnownProvider()
        }
    }

    private class FakeLocationGeocoder(
        private val resolver: suspend (Double, Double) -> String?,
    ) : LocationGeocoder {
        override suspend fun reverseGeocode(latitude: Double, longitude: Double): String? =
            resolver(latitude, longitude)
    }
}
