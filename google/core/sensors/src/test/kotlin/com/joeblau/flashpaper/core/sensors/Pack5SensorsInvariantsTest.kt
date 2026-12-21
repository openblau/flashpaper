package com.joeblau.flashpaper.core.sensors

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.SensorSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pack5SensorsInvariantsTest {

    private fun geocoder(block: suspend (Double, Double) -> String?): LocationGeocoder =
        object : LocationGeocoder {
            override suspend fun reverseGeocode(latitude: Double, longitude: Double): String? =
                block(latitude, longitude)
        }

    @Test
    fun f129_validGpsFixCommitsImmediatelyBeforeGeocoderCompletesAndTimesOutCleanly() = runTest {
        val nowMs = 1_700_000_000_000L
        val sf = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            horizontalAccuracyMeters = 10f,
            timestampEpochMs = nowMs,
        )
        val geocodeStarted = CompletableDeferred<Unit>()
        val hangingGeocoder = geocoder { _, _ ->
            geocodeStarted.complete(Unit)
            awaitCancellation()
        }
        val backend = object : LocationBackend {
            override fun hasLocationPermission(): Boolean = true
            override fun hasFineLocationPermission(): Boolean = true
            override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix = sf
            override suspend fun getLastKnownLocation(): LocationFix = sf
        }
        val sensor = LocationSensor(
            backend = backend,
            geocoder = hangingGeocoder,
            clockMs = { nowMs },
            reverseGeocodeTimeoutMs = 500L,
        )

        val refresh = async { sensor.refreshCurrentLocation(highAccuracy = true) }
        geocodeStarted.await()

        // Immediately while geocoder is still suspended, the raw GPS fix MUST already be cached!
        assertEquals(sf, sensor.currentLocation()?.fix)
        assertEquals(sf, sensor.freshLocation(nowMs)?.fix)
        assertNotNull(sensor.resolveWeatherArea(nowMs))
        assertNull(sensor.lastKnownPlaceName.value)

        // Advance past timeout: refreshCurrentLocation must complete instead of hanging forever.
        advanceTimeBy(600L)
        assertEquals(sf, refresh.await())
        assertEquals(sf, sensor.currentLocation()?.fix)
        assertNull(sensor.lastKnownPlaceName.value)
    }

    @Test
    fun f231_freshLocationEnforcesFiveMinuteExpiryAndFiltersStaleLastKnown() = runTest {
        val nowMs = 1_700_000_000_000L
        val fix = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            horizontalAccuracyMeters = 8f,
            timestampEpochMs = nowMs,
        )
        val staleLastKnown = fix.copy(timestampEpochMs = nowMs - 2 * 60 * 60_000L) // 2 hours old
        val backend = object : LocationBackend {
            override fun hasLocationPermission(): Boolean = true
            override fun hasFineLocationPermission(): Boolean = true
            override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix = fix
            override suspend fun getLastKnownLocation(): LocationFix = staleLastKnown
        }
        val sensor = LocationSensor(
            backend = backend,
            geocoder = geocoder { _, _ -> "San Francisco, CA" },
            clockMs = { nowMs },
        )

        // Hydrating a 2-hour-old last-known fix must be rejected.
        assertNull(sensor.hydrateLastKnownLocation())
        assertNull(sensor.currentLocation())

        // Seed fresh fix with placeName.
        sensor.seedLocation(fix, placeName = "San Francisco, CA")
        assertNotNull(sensor.freshLocation(nowMs))
        assertEquals("San Francisco, CA", sensor.freshLocation(nowMs + Constants.WEATHER_LOCATION_REFRESH_MS)?.placeName)

        // At 5m + 1ms, exact map location expires even while coarse 15m weather remains valid.
        val after5Min = nowMs + Constants.WEATHER_LOCATION_REFRESH_MS + 1L
        assertNull(sensor.freshLocation(after5Min))
        assertNotNull(sensor.resolveWeatherArea(after5Min))

        // CaptureSensorCoordinator.createSnapshot must omit exact GPS & placeName once > 5m old.
        val store = GroupCapturePreferencesStore(InMemoryDataStore())
        val coordinator = CaptureSensorCoordinator(
            preferencesStore = store,
            motionSensor = MotionSensor(StubMotionBackend()),
            locationSensor = sensor,
            clockMs = { after5Min },
        )
        val prefs = GroupCapturePreferences(
            accountUid = "u1",
            groupBitmasks = mapOf("g1" to (SensorSetting.LOCATION.bitMask or SensorSetting.WEATHER.bitMask)),
            globalPauses = GlobalSensorPauses(hasLocationConsent = true, hasWeatherConsent = true),
            hasWeatherDecision = true,
        )
        val snapshot = coordinator.createSnapshot(groupId = "g1", preferences = prefs, nowEpochMs = after5Min)
        assertNull(snapshot.latitude)
        assertNull(snapshot.longitude)
        assertNull(snapshot.placeName)
        assertNotNull(snapshot.weatherArea)
    }

    @Test
    fun f233_weatherRefreshDoesNotInvokeExternalGeocoder() = runTest {
        val nowMs = 1_700_000_000_000L
        val origin = LocationFix(37.7749, -122.4194, horizontalAccuracyMeters = 10f, timestampEpochMs = nowMs)
        val movedFar = LocationFix(
            37.8000,
            -122.4194,
            horizontalAccuracyMeters = 10f,
            timestampEpochMs = nowMs + Constants.WEATHER_LOCATION_REFRESH_MS,
        )
        var geocodeCalls = 0
        var nextFix = origin
        val backend = object : LocationBackend {
            override fun hasLocationPermission(): Boolean = true
            override fun hasFineLocationPermission(): Boolean = true
            override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix = nextFix
            override suspend fun getLastKnownLocation(): LocationFix? = null
        }
        val sensor = LocationSensor(
            backend = backend,
            geocoder = geocoder { _, _ ->
                geocodeCalls++
                "Should Not Be Called"
            },
            clockMs = { nowMs },
        )

        assertTrue(sensor.refreshWeatherLocationIfStale(nowMs))
        assertEquals(0, geocodeCalls)
        assertNull(sensor.lastKnownPlaceName.value)
        assertNotNull(sensor.resolveWeatherArea(nowMs))

        // Seed a placeName at origin, then move far away and trigger weather-only refresh:
        // must clear stale placeName WITHOUT calling geocoder!
        sensor.seedLocation(origin, placeName = "San Francisco, CA")
        nextFix = movedFar
        assertTrue(sensor.refreshWeatherLocationIfStale(movedFar.timestampEpochMs))
        assertEquals(0, geocodeCalls)
        assertNull(sensor.lastKnownPlaceName.value)
        assertEquals(movedFar, sensor.currentLocation()?.fix)
    }

    @Test
    fun f232_tiltingOnFootAndUnknownDoNotEraseConfirmedTransitionsOrBypassConfidenceHold() {
        var nowMs = 1_000L
        val backend = StubMotionBackend()
        val sensor = MotionSensor(backend = backend, monotonicClockMs = { nowMs })

        sensor.monitor(true)
        assertTrue(sensor.isMonitoring.value)
        assertEquals(1, backend.resolveCalls)
        assertEquals(0, backend.stopResolveCalls)

        // Confirmed ENTER(WALKING) stops continuous activity polling.
        backend.emitTransition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        assertEquals(CaptureActivity.WALKING, sensor.current)
        assertEquals(1, backend.stopResolveCalls)

        // Tilting phone to snap a photo or ON_FOOT aggregate must NOT erase WALKING.
        backend.emitDetected(listOf(DetectedActivity.TILTING to 100))
        assertEquals(CaptureActivity.WALKING, sensor.current)
        backend.emitDetected(listOf(DetectedActivity.ON_FOOT to 90))
        assertEquals(CaptureActivity.WALKING, sensor.current)

        // Transient UNKNOWN poll must NOT erase confirmed ActivityTransition ENTER state.
        backend.emitDetected(listOf(DetectedActivity.UNKNOWN to 100))
        assertEquals(CaptureActivity.WALKING, sensor.current)

        // Without a confirmed transition, UNKNOWN still respects MotionEstimate's 3s hold.
        backend.emitTransition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_EXIT)
        backend.emitDetected(listOf(DetectedActivity.RUNNING to 95))
        assertEquals(CaptureActivity.RUNNING, sensor.currentAt(nowMs))
        nowMs += 500L
        backend.emitDetected(listOf(DetectedActivity.UNKNOWN to 100))
        assertEquals(CaptureActivity.RUNNING, sensor.currentAt(nowMs))
        assertEquals(CaptureActivity.RUNNING, sensor.currentAt(nowMs + 2_999L))
        assertNull(sensor.currentAt(nowMs + 3_000L))
    }

    @Test
    fun f230_backgroundOrAccountResetDuringSuspendedStorePreventsStaleSensorStart() = runTest {
        val baseStore = InMemoryDataStore()
        val store = GroupCapturePreferencesStore(baseStore)
        store.setEnabled("uid_a", "g1", SensorSetting.MOTION, true)
        store.setEnabled("uid_a", "g1", SensorSetting.LOCATION, true)
        store.setGlobalSharing("uid_a", SensorSetting.MOTION, enabled = true)
        store.setGlobalSharing("uid_a", SensorSetting.LOCATION, enabled = true)

        val readEntered = CompletableDeferred<Unit>()
        val readGate = CompletableDeferred<Unit>()
        val gatingStore = GroupCapturePreferencesStore(
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow {
                    readEntered.complete(Unit)
                    readGate.await()
                    emit(baseStore.state.value)
                }

                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    baseStore.updateData(transform)
            },
        )

        val motionBackend = StubMotionBackend()
        val motionSensor = MotionSensor(motionBackend)
        var locationRequests = 0
        val locationSensor = LocationSensor(
            backend = object : LocationBackend {
                override fun hasLocationPermission(): Boolean = true
                override fun hasFineLocationPermission(): Boolean = true
                override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix {
                    locationRequests++
                    return LocationFix(37.77, -122.41, horizontalAccuracyMeters = 5f, timestampEpochMs = 1_000L)
                }
                override suspend fun getLastKnownLocation(): LocationFix? = null
            },
            geocoder = geocoder { _, _ -> "SF" },
            clockMs = { 1_000L },
        )
        val coordinator = CaptureSensorCoordinator(gatingStore, motionSensor, locationSensor, clockMs = { 1_000L })

        val fgJob = async {
            coordinator.onCameraForegroundChanged(
                accountUid = "uid_a",
                activeGroupIds = listOf("g1"),
                isForeground = true,
            )
        }
        readEntered.await()
        // Camera backgrounds while DataStore read is in flight.
        coordinator.onCameraBackgrounded()
        readGate.complete(Unit)
        fgJob.await()

        assertFalse("MotionSensor must not start after onCameraBackgrounded()", motionSensor.isMonitoring.value)
        assertEquals("LocationSensor must not refresh after onCameraBackgrounded()", 0, locationRequests)
    }

    private class InMemoryDataStore : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private class StubMotionBackend : MotionBackend {
        var resolveCalls = 0
        var stopResolveCalls = 0
        private var transitionCb: ((Int, Int) -> Unit)? = null
        private var detectedCb: ((List<Pair<Int, Int>>) -> Unit)? = null

        override fun isAvailable(): Boolean = true
        override fun hasPermission(): Boolean = true
        override fun startMonitoring(
            onTransition: (activityType: Int, transitionType: Int) -> Unit,
            onDetected: (activities: List<Pair<Int, Int>>) -> Unit,
            onRegistrationResult: (Boolean) -> Unit,
        ) {
            transitionCb = onTransition
            detectedCb = onDetected
            onRegistrationResult(true)
        }
        override fun resolveCurrentActivity() { resolveCalls++ }
        override fun stopCurrentActivityResolution() { stopResolveCalls++ }
        override fun stopMonitoring() {
            transitionCb = null
            detectedCb = null
        }

        fun emitTransition(type: Int, transition: Int) { transitionCb?.invoke(type, transition) }
        fun emitDetected(activities: List<Pair<Int, Int>>) { detectedCb?.invoke(activities) }
    }
}
