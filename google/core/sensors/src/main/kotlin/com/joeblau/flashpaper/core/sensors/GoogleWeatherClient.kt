package com.joeblau.flashpaper.core.sensors

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.WeatherArea
import com.joeblau.flashpaper.core.model.WeatherRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * [WeatherRepository] backed by the Google Maps Platform Weather API
 * (`v1/history/hours:lookup` and `v1/currentConditions:lookup`).
 *
 * Privacy & policy invariants:
 * - Sends ONLY coarse ~11 km [WeatherArea.latitudeCell] / [WeatherArea.longitudeCell] coordinates.
 * - Never persists weather responses to disk or media metadata (in-memory LRU cache only).
 * - Exposes [attribution] (`Google Weather` + legal URL) for compliance with Google Maps Platform terms.
 * - Gracefully falls back to `Result.success(null)` when offline, unconfigured (blank API key),
 *   or when the capture timestamp is outside the queryable window.
 */
class GoogleWeatherClient(
    private val apiKey: String,
    private val okHttpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val isOnline: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val androidPackageName: String? = null,
    private val androidCertSha1: String? = null,
    private val androidCertSha1Provider: (() -> String?)? = null,
) : WeatherRepository {

    private val resolvedAndroidCertSha1: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val raw = androidCertSha1 ?: androidCertSha1Provider?.invoke()
        raw?.replace(":", "")?.trim()?.uppercase(Locale.US).orEmpty()
    }

    /** Required Google Maps Platform Weather API attribution metadata. */
    val attribution: WeatherAttribution = WeatherAttribution(
        providerName = ATTRIBUTION_PROVIDER_NAME,
        legalUrl = Constants.GOOGLE_WEATHER_ATTRIBUTION_URL,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private data class CacheEntry(
        val weather: FlashWeather,
        val cachedAtEpochMs: Long,
    )

    private val cacheLock = Any()
    private val hourlyCache = object : LinkedHashMap<String, CacheEntry>(
        maxCacheEntries.coerceAtLeast(1),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > maxCacheEntries.coerceAtLeast(1)
    }

    override suspend fun lookupHourlyWeather(
        area: WeatherArea,
        capturedAtEpochMs: Long,
    ): Result<FlashWeather?> {
        if (!isValidArea(area)) return Result.success(null)

        val nowEpochMs = clockMs()
        // Reject capture timestamps more than 5 minutes in the future (1:1 Apple FlashWeather.swift:59).
        if (capturedAtEpochMs - nowEpochMs > FUTURE_CAPTURE_TOLERANCE_MS) {
            return Result.success(null)
        }

        val hourEpochSeconds = Math.floorDiv(capturedAtEpochMs, 1_000L)
        val cacheKey = area.cacheKey(hourEpochSeconds)

        getCached(cacheKey, nowEpochMs)?.let { cached ->
            return Result.success(cached)
        }

        // Graceful fallback when API key is absent or device is offline.
        if (apiKey.isBlank() || !isOnline()) {
            return Result.success(null)
        }

        val ageMs = nowEpochMs - capturedAtEpochMs
        if (ageMs > MAX_HISTORY_WINDOW_MS) {
            return Result.success(null)
        }

        return try {
            val resolved = if (ageMs <= CURRENT_CONDITIONS_WINDOW_MS) {
                fetchCurrentConditions(area, nowEpochMs)
                    ?: fetchHistoryHour(area, capturedAtEpochMs, ageMs, nowEpochMs)
            } else {
                fetchHistoryHour(area, capturedAtEpochMs, ageMs, nowEpochMs)
            }

            if (resolved != null) {
                putCached(cacheKey, resolved, nowEpochMs)
            }
            Result.success(resolved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SerializationException) {
            Result.success(null)
        } catch (_: IllegalArgumentException) {
            Result.success(null)
        } catch (_: IOException) {
            Result.success(null)
        }
    }

    /** Clears all in-memory cached hourly weather entries. */
    fun clearCache() {
        synchronized(cacheLock) {
            hourlyCache.clear()
        }
    }

    /** Current number of entries held in the in-memory LRU hourly cache. */
    fun cacheSize(): Int = synchronized(cacheLock) { hourlyCache.size }

    private fun getCached(key: String, nowEpochMs: Long): FlashWeather? = synchronized(cacheLock) {
        val entry = hourlyCache[key] ?: return null
        if (nowEpochMs - entry.cachedAtEpochMs > cacheTtlMs) {
            hourlyCache.remove(key)
            return null
        }
        entry.weather
    }

    private fun putCached(key: String, weather: FlashWeather, nowEpochMs: Long) {
        synchronized(cacheLock) {
            hourlyCache[key] = CacheEntry(weather = weather, cachedAtEpochMs = nowEpochMs)
        }
    }

    private suspend fun fetchCurrentConditions(
        area: WeatherArea,
        nowEpochMs: Long,
    ): FlashWeather? {
        val url = buildUrl(
            pathSegments = PATH_CURRENT_CONDITIONS,
            area = area,
            hours = null,
        )
        val body = executeGet(url) ?: return null
        val dto = json.decodeFromString(CurrentConditionsResponseDto.serializer(), body)
        return toFlashWeather(
            temperature = dto.temperature,
            condition = dto.weatherCondition,
            isDaytime = dto.isDaytime,
            fetchedAtEpochMs = nowEpochMs,
        )
    }

    private suspend fun fetchHistoryHour(
        area: WeatherArea,
        capturedAtEpochMs: Long,
        ageMs: Long,
        nowEpochMs: Long,
    ): FlashWeather? {
        val hoursNeeded = ((ageMs.coerceAtLeast(0L) / ONE_HOUR_MS).toInt() + 2)
            .coerceIn(1, MAX_HISTORY_HOURS)
        val url = buildUrl(
            pathSegments = PATH_HISTORY_HOURS,
            area = area,
            hours = hoursNeeded,
        )
        val body = executeGet(url) ?: return null
        val dto = json.decodeFromString(HistoryHoursResponseDto.serializer(), body)

        val matched = dto.historyHours.firstOrNull { hour ->
            intervalContains(hour.interval, capturedAtEpochMs)
        } ?: return null

        return toFlashWeather(
            temperature = matched.temperature,
            condition = matched.weatherCondition,
            isDaytime = matched.isDaytime,
            fetchedAtEpochMs = nowEpochMs,
        )
    }

    private fun buildUrl(
        pathSegments: String,
        area: WeatherArea,
        hours: Int?,
    ): HttpUrl {
        val builder = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments(pathSegments)
            .addQueryParameter("key", apiKey)
            .addQueryParameter("location.latitude", formatCoordinate(area.latitudeCell))
            .addQueryParameter("location.longitude", formatCoordinate(area.longitudeCell))
            .addQueryParameter("unitsSystem", "METRIC")
        if (hours != null) {
            builder.addQueryParameter("hours", hours.toString())
        }
        return builder.build()
    }

    private suspend fun executeGet(url: HttpUrl): String? = withContext(ioDispatcher) {
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
        val pkg = androidPackageName?.trim().orEmpty()
        val cert = resolvedAndroidCertSha1
        if (pkg.isNotEmpty() && cert.isNotEmpty()) {
            requestBuilder
                .header(HEADER_ANDROID_PACKAGE, pkg)
                .header(HEADER_ANDROID_CERT, cert)
        }
        val request = requestBuilder.build()

        val call = okHttpClient.newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(null)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            if (continuation.isActive) continuation.resume(null)
                            return
                        }
                        val body = try {
                            res.body?.string()
                        } catch (_: IOException) {
                            null
                        }
                        if (continuation.isActive) {
                            continuation.resume(body)
                        }
                    }
                }
            })
        }
    }

    private fun intervalContains(interval: IntervalDto?, capturedAtEpochMs: Long): Boolean {
        val startMs = parseRfc3339EpochMs(interval?.startTime) ?: return false
        val endMs = parseRfc3339EpochMs(interval?.endTime) ?: (startMs + ONE_HOUR_MS)
        return capturedAtEpochMs in startMs until endMs
    }

    private fun parseRfc3339EpochMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching { Instant.parse(raw).toEpochMilli() }
            .recoverCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
            .getOrNull()
    }

    private fun toFlashWeather(
        temperature: TemperatureDto?,
        condition: WeatherConditionDto?,
        isDaytime: Boolean?,
        fetchedAtEpochMs: Long,
    ): FlashWeather? {
        val rawDegrees = temperature?.degrees ?: return null
        if (!rawDegrees.isFinite()) return null
        val celsius = when (temperature.unit?.uppercase(Locale.US)) {
            "FAHRENHEIT" -> (rawDegrees - 32.0) * 5.0 / 9.0
            else -> rawDegrees
        }
        val daylight = isDaytime ?: true
        val type = condition?.type?.uppercase(Locale.US)
        val description = condition?.description?.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: formatConditionType(type)
            ?: return null
        val symbol = mapConditionSymbol(type, daylight)

        return FlashWeather(
            temperatureCelsius = celsius,
            conditionSymbol = symbol,
            conditionDescription = description,
            isDaylight = daylight,
            fetchedAtEpochMs = fetchedAtEpochMs,
        )
    }

    private fun isValidArea(area: WeatherArea): Boolean =
        area.latitudeCell.isFinite() &&
            area.longitudeCell.isFinite() &&
            area.latitudeCell in -90.0..90.0 &&
            area.longitudeCell in -180.0..180.0

    @Serializable
    private data class HistoryHoursResponseDto(
        val historyHours: List<HistoryHourDto> = emptyList(),
    )

    @Serializable
    private data class HistoryHourDto(
        val interval: IntervalDto? = null,
        val isDaytime: Boolean? = null,
        val temperature: TemperatureDto? = null,
        val weatherCondition: WeatherConditionDto? = null,
    )

    @Serializable
    private data class IntervalDto(
        val startTime: String? = null,
        val endTime: String? = null,
    )

    @Serializable
    private data class CurrentConditionsResponseDto(
        val currentTime: String? = null,
        val isDaytime: Boolean? = null,
        val temperature: TemperatureDto? = null,
        val weatherCondition: WeatherConditionDto? = null,
    )

    @Serializable
    private data class TemperatureDto(
        val degrees: Double? = null,
        val unit: String? = null,
    )

    @Serializable
    private data class WeatherConditionDto(
        val type: String? = null,
        val description: LocalizedTextDto? = null,
        val iconBaseUri: String? = null,
    )

    @Serializable
    private data class LocalizedTextDto(
        val text: String? = null,
        val languageCode: String? = null,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://weather.googleapis.com/"
        const val ATTRIBUTION_PROVIDER_NAME = "Google Weather"
        const val PATH_HISTORY_HOURS = "v1/history/hours:lookup"
        const val PATH_CURRENT_CONDITIONS = "v1/currentConditions:lookup"
        const val HEADER_ANDROID_PACKAGE = "X-Android-Package"
        const val HEADER_ANDROID_CERT = "X-Android-Cert"

        /**
         * Resolves the uppercase hex SHA-1 fingerprint (without colons) of the current app's
         * APK signing certificate for Android-restricted Google Maps Platform API keys.
         */
        @Suppress("DEPRECATION")
        fun resolveAndroidSigningCertSha1(context: Context): String? = runCatching {
            val pm = context.packageManager
            val pkgName = context.packageName
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    pkgName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
            val signer = packageInfo.signingInfo?.let { info ->
                selectCurrentSigningCertificate(
                    currentSigners = info.apkContentsSigners?.asList(),
                    signingHistory = info.signingCertificateHistory?.asList(),
                )
            } ?: return@runCatching null
            val digest = MessageDigest.getInstance("SHA-1").digest(signer.toByteArray())
            digest.joinToString(separator = "") { byte ->
                String.format(Locale.US, "%02X", byte.toInt() and 0xFF)
            }
        }.getOrNull()

        internal fun <T> selectCurrentSigningCertificate(
            currentSigners: List<T>?,
            signingHistory: List<T>?,
        ): T? = currentSigners?.firstOrNull() ?: signingHistory?.lastOrNull()

        const val FUTURE_CAPTURE_TOLERANCE_MS = 300_000L // 5 minutes (Apple parity)
        const val CURRENT_CONDITIONS_WINDOW_MS = 900_000L // 15 minutes
        const val ONE_HOUR_MS = 3_600_000L
        const val MAX_HISTORY_HOURS = 24
        const val MAX_HISTORY_WINDOW_MS = 25L * ONE_HOUR_MS
        const val DEFAULT_MAX_CACHE_ENTRIES = 64
        const val DEFAULT_CACHE_TTL_MS = 30L * 60L * 1_000L // 30 minutes in-memory TTL

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        internal fun formatCoordinate(value: Double): String {
            val formatted = String.format(Locale.US, "%.4f", value)
            val trimmed = formatted.trimEnd('0').trimEnd('.')
            return if (trimmed == "-0" || trimmed.isEmpty()) "0" else trimmed
        }

        internal fun formatConditionType(type: String?): String? {
            if (type.isNullOrBlank()) return null
            val words = type.lowercase(Locale.US).split('_').filter { it.isNotEmpty() }
            if (words.isEmpty()) return null
            return words.joinToString(" ") { word ->
                word.replaceFirstChar { ch -> ch.titlecase(Locale.US) }
            }
        }

        internal fun mapConditionSymbol(type: String?, isDaylight: Boolean): String =
            when (type) {
                "CLEAR", "MOSTLY_CLEAR" -> if (isDaylight) "sun.max.fill" else "moon.stars.fill"
                "PARTLY_CLOUDY" -> if (isDaylight) "cloud.sun.fill" else "cloud.moon.fill"
                "MOSTLY_CLOUDY", "CLOUDY" -> "cloud.fill"
                "WINDY" -> "wind"
                "LIGHT_RAIN_SHOWERS",
                "CHANCE_OF_SHOWERS",
                "SCATTERED_SHOWERS",
                "RAIN_SHOWERS",
                "LIGHT_RAIN",
                "LIGHT_TO_MODERATE_RAIN",
                "RAIN",
                "RAIN_PERIODICALLY_HEAVY",
                "WIND_AND_RAIN",
                -> "cloud.rain.fill"

                "HEAVY_RAIN_SHOWERS",
                "MODERATE_TO_HEAVY_RAIN",
                "HEAVY_RAIN",
                "RAIN_AND_SNOW",
                -> "cloud.heavyrain.fill"

                "LIGHT_SNOW_SHOWERS",
                "CHANCE_OF_SNOW_SHOWERS",
                "SCATTERED_SNOW_SHOWERS",
                "SNOW_SHOWERS",
                "HEAVY_SNOW_SHOWERS",
                "LIGHT_TO_MODERATE_SNOW",
                "MODERATE_TO_HEAVY_SNOW",
                "SNOW",
                "LIGHT_SNOW",
                "HEAVY_SNOW",
                "SNOWSTORM",
                "SNOW_PERIODICALLY_HEAVY",
                "HEAVY_SNOW_STORM",
                "BLOWING_SNOW",
                -> "cloud.snow.fill"

                "HAIL", "HAIL_SHOWERS" -> "cloud.hail.fill"
                "THUNDERSTORM",
                "THUNDERSHOWER",
                "LIGHT_THUNDERSTORM_RAIN",
                "SCATTERED_THUNDERSTORMS",
                "HEAVY_THUNDERSTORM",
                -> "cloud.bolt.rain.fill"

                "FOG", "MIST", "HAZE" -> "cloud.fog.fill"
                else -> if (isDaylight) "cloud.sun.fill" else "cloud.moon.fill"
            }
    }
}
