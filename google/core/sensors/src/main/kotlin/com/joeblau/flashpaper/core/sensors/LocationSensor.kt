package com.joeblau.flashpaper.core.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Pure Kotlin location sample decoupled from `android.location.Location` so staleness,
 * validity, and weather-grid quantization execute identically on Android and JVM tests.
 */
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val horizontalAccuracyMeters: Float = 0f,
    val timestampEpochMs: Long,
) {
    val isValidCoordinates: Boolean
        get() = latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0

    val hasValidAccuracy: Boolean
        get() = horizontalAccuracyMeters.isFinite() && horizontalAccuracyMeters >= 0f

    /** Absolute time delta from [nowEpochMs], guarding against both stale fixes and clock skew. */
    fun ageMs(nowEpochMs: Long): Long = abs(nowEpochMs - timestampEpochMs)

    /**
     * Resolves a coarse ~11 km [WeatherArea] if coordinates and accuracy are valid and
     * the fix is at most 15 minutes (`900_000 ms`) from [nowEpochMs].
     */
    fun toWeatherArea(nowEpochMs: Long): WeatherArea? {
        if (!isValidCoordinates || !hasValidAccuracy) return null
        if (ageMs(nowEpochMs) > Constants.WEATHER_LOCATION_MAX_AGE_MS) return null
        return WeatherArea.fromCoordinates(latitude = latitude, longitude = longitude)
    }

    /**
     * Resolves an Apple 1:1 `v1/<row>/<col>` [WeatherGridCell] enforcing the same
     * 15-minute staleness ceiling.
     */
    fun toWeatherGridCell(nowEpochMs: Long): WeatherGridCell? =
        WeatherGridCell.fromLocationFix(fix = this, nowEpochMs = nowEpochMs)

    companion object {
        fun fromAndroidLocation(location: Location): LocationFix = LocationFix(
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeMeters = if (location.hasAltitude()) location.altitude else null,
            horizontalAccuracyMeters = if (location.hasAccuracy()) location.accuracy else -1f,
            timestampEpochMs = location.time,
        )
    }
}

/**
 * Platform abstraction over Google Play Services [FusedLocationProviderClient].
 */
interface LocationBackend {
    fun hasLocationPermission(): Boolean
    fun hasFineLocationPermission(): Boolean
    suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix?
    suspend fun getLastKnownLocation(): LocationFix?
}

/**
 * Platform abstraction over Android [Geocoder] reverse geocoding.
 */
interface LocationGeocoder {
    suspend fun reverseGeocode(latitude: Double, longitude: Double): String?
}

/**
 * Production [LocationBackend] wrapping Google Play Services [FusedLocationProviderClient].
 */
class PlayServicesLocationBackend(
    context: Context,
    private val client: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context.applicationContext),
) : LocationBackend {
    private val appContext: Context = context.applicationContext

    override fun hasLocationPermission(): Boolean =
        hasFineLocationPermission() ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

    override fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override suspend fun getCurrentLocation(highAccuracy: Boolean): LocationFix? {
        if (!hasLocationPermission()) return null
        val priority = if (highAccuracy && hasFineLocationPermission()) {
            Priority.PRIORITY_HIGH_ACCURACY
        } else {
            Priority.PRIORITY_BALANCED_POWER_ACCURACY
        }
        val request = CurrentLocationRequest.Builder()
            .setPriority(priority)
            .setMaxUpdateAgeMillis(Constants.WEATHER_LOCATION_REFRESH_MS)
            .setDurationMillis(CURRENT_LOCATION_TIMEOUT_MS)
            .build()

        val cts = CancellationTokenSource()
        val currentLocation = try {
            awaitLocationTask(client.getCurrentLocation(request, cts.token), cts)
        } catch (_: SecurityException) {
            null
        }
        val resolved = currentLocation ?: getLastKnownLocation()
        return resolved
    }

    @SuppressLint("MissingPermission")
    override suspend fun getLastKnownLocation(): LocationFix? {
        if (!hasLocationPermission()) return null
        return try {
            awaitLocationTask(client.lastLocation, cancellationTokenSource = null)
        } catch (_: SecurityException) {
            null
        }
    }

    private suspend fun <T : Location?> awaitLocationTask(
        task: Task<T>,
        cancellationTokenSource: CancellationTokenSource?,
    ): LocationFix? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            cancellationTokenSource?.cancel()
        }
        task
            .addOnSuccessListener { location ->
                if (continuation.isActive) {
                    val fix = if (location != null) {
                        LocationFix.fromAndroidLocation(location)
                    } else {
                        null
                    }
                    continuation.resume(fix)
                }
            }
            .addOnFailureListener {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
            .addOnCanceledListener {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
    }

    companion object {
        private const val CURRENT_LOCATION_TIMEOUT_MS = 10_000L
    }
}

/**
 * Production [LocationGeocoder] wrapping Android [Geocoder] for API 29-36.
 */
class AndroidLocationGeocoder(
    context: Context,
    private val locale: Locale = Locale.getDefault(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LocationGeocoder {
    private val appContext: Context = context.applicationContext

    override suspend fun reverseGeocode(latitude: Double, longitude: Double): String? {
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        return withContext(ioDispatcher) {
            if (!Geocoder.isPresent()) return@withContext null
            val geocoder = Geocoder(appContext, locale)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                reverseGeocodeApi33(geocoder, latitude, longitude)
            } else {
                reverseGeocodeLegacy(geocoder, latitude, longitude)
            }
        }
    }

    private suspend fun reverseGeocodeApi33(
        geocoder: Geocoder,
        latitude: Double,
        longitude: Double,
    ): String? = suspendCancellableCoroutine { continuation ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        try {
            geocoder.getFromLocation(
                latitude,
                longitude,
                1,
                object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (continuation.isActive) {
                            val place = addresses.firstOrNull()?.let(::formatAndroidAddress)
                            continuation.resume(place)
                        }
                    }

                    override fun onError(errorMessage: String?) {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                },
            )
        } catch (_: IllegalArgumentException) {
            if (continuation.isActive) continuation.resume(null)
        } catch (_: IOException) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeLegacy(
        geocoder: Geocoder,
        latitude: Double,
        longitude: Double,
    ): String? = try {
        geocoder.getFromLocation(latitude, longitude, 1)
            ?.firstOrNull()
            ?.let(::formatAndroidAddress)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IOException) {
        null
    }

    companion object {
        internal fun formatAndroidAddress(address: Address): String? = formatPlaceName(
            locality = address.locality,
            subAdminArea = address.subAdminArea,
            adminArea = address.adminArea,
            countryName = address.countryName,
            addressLine = if (address.maxAddressLineIndex >= 0) address.getAddressLine(0) else null,
        )

        /**
         * Formats reverse-geocoded address components into a concise city/locality label
         * matching Apple's `cityWithContext` (`"San Francisco, CA"` / `"San Francisco"`).
         */
        fun formatPlaceName(
            locality: String?,
            subAdminArea: String?,
            adminArea: String?,
            countryName: String?,
            addressLine: String?,
        ): String? {
            val cleanLocality = locality?.trim()?.takeIf { it.isNotEmpty() }
            val cleanSubAdmin = subAdminArea?.trim()?.takeIf { it.isNotEmpty() }
            val cleanAdmin = adminArea?.trim()?.takeIf { it.isNotEmpty() }
            val cleanCountry = countryName?.trim()?.takeIf { it.isNotEmpty() }
            val cleanLine = addressLine?.trim()?.takeIf { it.isNotEmpty() }

            return when {
                cleanLocality != null && cleanAdmin != null && !cleanLocality.equals(cleanAdmin, ignoreCase = true) ->
                    "$cleanLocality, $cleanAdmin"

                cleanLocality != null -> cleanLocality
                cleanSubAdmin != null && cleanAdmin != null && !cleanSubAdmin.equals(cleanAdmin, ignoreCase = true) ->
                    "$cleanSubAdmin, $cleanAdmin"

                cleanAdmin != null -> cleanAdmin
                cleanCountry != null -> cleanCountry
                else -> cleanLine
            }
        }
    }
}

/**
 * Capture-time location & reverse-geocoding sensor with exact Apple 5-minute refresh
 * (`WEATHER_LOCATION_REFRESH_MS = 300s`) and 15-minute expiry (`WEATHER_LOCATION_MAX_AGE_MS = 900s`)
 * semantics.
 */
class LocationSensor(
    private val backend: LocationBackend,
    private val geocoder: LocationGeocoder,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        backend = PlayServicesLocationBackend(context.applicationContext),
        geocoder = AndroidLocationGeocoder(context.applicationContext),
    )

    private val _lastKnownLocation = MutableStateFlow<LocationFix?>(null)
    val lastKnownLocation: StateFlow<LocationFix?> = _lastKnownLocation.asStateFlow()

    private val _lastKnownPlaceName = MutableStateFlow<String?>(null)
    val lastKnownPlaceName: StateFlow<String?> = _lastKnownPlaceName.asStateFlow()

    private var lastGeocodedFix: LocationFix? = null

    val hasLocationPermission: Boolean
        get() = backend.hasLocationPermission()

    val hasFineLocationPermission: Boolean
        get() = backend.hasFineLocationPermission()

    /**
     * Returns `true` when there is no valid cached location fix or the cached fix is
     * at least 5 minutes (`300_000 ms`) old/skewed from [nowEpochMs], matching
     * Apple `GroupSensorControls.swift:124` (`abs(fix.timestamp.timeIntervalSinceNow) < 300`).
     */
    fun isWeatherLocationStale(nowEpochMs: Long = clockMs()): Boolean {
        val fix = _lastKnownLocation.value ?: return true
        if (!fix.isValidCoordinates || !fix.hasValidAccuracy) return true
        return fix.ageMs(nowEpochMs) >= Constants.WEATHER_LOCATION_REFRESH_MS
    }

    /**
     * Refreshes location ONLY when permission is granted and the cached fix is missing or
     * at least 5 minutes (`300s`) old. Returns `true` if a fresh fix was fetched and stored.
     */
    suspend fun refreshWeatherLocationIfStale(nowEpochMs: Long = clockMs()): Boolean {
        if (!backend.hasLocationPermission()) return false
        if (!isWeatherLocationStale(nowEpochMs)) return false
        val fresh = backend.getCurrentLocation(highAccuracy = false) ?: return false
        return acceptLocationFix(fresh, reverseGeocode = true)
    }

    /**
     * Explicitly requests an updated location fix (e.g., on camera launch or enabling Map Location).
     */
    suspend fun refreshCurrentLocation(highAccuracy: Boolean = true): LocationFix? {
        if (!backend.hasLocationPermission()) return null
        val fresh = backend.getCurrentLocation(highAccuracy = highAccuracy) ?: return null
        return if (acceptLocationFix(fresh, reverseGeocode = true)) fresh else null
    }

    /**
     * Hydrates the cache from Play Services' passive last-known location without spinning up GPS.
     */
    suspend fun hydrateLastKnownLocation(): LocationFix? {
        if (!backend.hasLocationPermission()) return null
        val cached = backend.getLastKnownLocation() ?: return null
        val existing = _lastKnownLocation.value
        if (existing != null && cached.timestampEpochMs <= existing.timestampEpochMs) {
            return existing
        }
        return if (acceptLocationFix(cached, reverseGeocode = true)) cached else null
    }

    /**
     * Resolves a coarse ~11 km [WeatherArea] from [lastKnownLocation], rejecting fixes when
     * permission is missing, coordinates/accuracy are invalid, or age exceeds 15 minutes (`900s`).
     */
    fun resolveWeatherArea(nowEpochMs: Long = clockMs()): WeatherArea? {
        if (!backend.hasLocationPermission()) return null
        val fix = _lastKnownLocation.value ?: return null
        return fix.toWeatherArea(nowEpochMs)
    }

    /**
     * Resolves an Apple 1:1 `v1/<row>/<col>` [WeatherGridCell] enforcing the same 15-minute ceiling.
     */
    fun resolveWeatherGridCell(nowEpochMs: Long = clockMs()): WeatherGridCell? {
        if (!backend.hasLocationPermission()) return null
        val fix = _lastKnownLocation.value ?: return null
        return fix.toWeatherGridCell(nowEpochMs)
    }

    /** Seeds a known location fix (e.g., from persisted cache or unit tests). */
    fun seedLocation(fix: LocationFix, placeName: String? = null) {
        if (!fix.isValidCoordinates || !fix.hasValidAccuracy) return
        _lastKnownLocation.value = fix
        if (placeName != null) {
            _lastKnownPlaceName.value = placeName.trim().takeIf { it.isNotEmpty() }
            lastGeocodedFix = fix
        }
    }

    /** Clears all cached location and place-name state (e.g., on permission revocation or sign-out). */
    fun clear() {
        _lastKnownLocation.value = null
        _lastKnownPlaceName.value = null
        lastGeocodedFix = null
    }

    private suspend fun acceptLocationFix(
        fix: LocationFix,
        reverseGeocode: Boolean,
    ): Boolean {
        if (!fix.isValidCoordinates || !fix.hasValidAccuracy) return false
        _lastKnownLocation.value = fix
        if (reverseGeocode && shouldReverseGeocode(fix)) {
            val resolvedPlace = geocoder.reverseGeocode(fix.latitude, fix.longitude)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (resolvedPlace != null) {
                _lastKnownPlaceName.value = resolvedPlace
                lastGeocodedFix = fix
            }
        }
        return true
    }

    private fun shouldReverseGeocode(fix: LocationFix): Boolean {
        val previous = lastGeocodedFix ?: return true
        if (_lastKnownPlaceName.value.isNullOrBlank()) return true
        val movedMeters = Formatters.haversineMeters(
            previous.latitude,
            previous.longitude,
            fix.latitude,
            fix.longitude,
        )
        return movedMeters >= GEOCODE_REQUERY_DISTANCE_METERS
    }

    companion object {
        private const val GEOCODE_REQUERY_DISTANCE_METERS = 50.0
    }
}
