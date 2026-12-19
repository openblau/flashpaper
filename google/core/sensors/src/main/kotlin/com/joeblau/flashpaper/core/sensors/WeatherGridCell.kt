package com.joeblau.flashpaper.core.sensors

import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Byte-identical 1:1 port of Apple's `WeatherArea` (~11 km latitude-compensated grid cell
 * from `apple/Flashpaper/Types/World/Models/FlashWeather.swift`).
 *
 * Wire format: `"v1/<row>/<column>"` (max 12 UTF-8 bytes, e.g. `"v1/1799/3599"`).
 * Only the two cell indices are serialized into media metadata. Never use [centerLatitude]
 * or [centerLongitude] as the sender's map pin or for distance calculation.
 */
data class WeatherGridCell(
    val row: Int,
    val column: Int,
) {
    init {
        require(row in 0 until ROW_COUNT) {
            "WeatherGridCell row $row out of range 0 until $ROW_COUNT"
        }
        val columnCount = columnsForRow(row)
        require(column in 0 until columnCount) {
            "WeatherGridCell column $column out of range 0 until $columnCount for row $row"
        }
    }

    /** Wire encoding matching iOS (`"v1/<row>/<column>"`, max 12 UTF-8 bytes). */
    val encoded: String
        get() = "$WIRE_VERSION/$row/$column"

    /** Center latitude of this coarse ~11 km grid cell, for weather lookup only. */
    val centerLatitude: Double
        get() = centerLatitudeForRow(row)

    /** Center longitude of this coarse ~11 km grid cell, for weather lookup only. */
    val centerLongitude: Double
        get() = (column.toDouble() + 0.5) * 360.0 / columnsForRow(row).toDouble() - 180.0

    /**
     * Converts this grid cell to a [WeatherArea] centered at this cell for hourly weather lookup.
     * Never use this center as a map pin or for viewer distance calculations.
     */
    fun toWeatherArea(): WeatherArea = WeatherArea(
        latitudeCell = centerLatitude,
        longitudeCell = centerLongitude,
    )

    companion object {
        const val WIRE_VERSION = "v1"
        const val ROW_COUNT = 1800
        const val MAX_ENCODED_UTF8_BYTES = 12
        const val MAX_LOCATION_AGE_MS = Constants.WEATHER_LOCATION_MAX_AGE_MS

        /** Row center latitude in degrees: `(row + 0.5) / 10.0 - 90.0`. */
        fun centerLatitudeForRow(row: Int): Double =
            (row.toDouble() + 0.5) / 10.0 - 90.0

        /**
         * Cosine-compensated column count so cells stay ~11 km wide toward the poles.
         * Exact match with Swift: `max(1, Int(3600 * cos(latitude(row) * .pi / 180)))`.
         */
        fun columnsForRow(row: Int): Int {
            val latRadians = centerLatitudeForRow(row) * PI / 180.0
            return max(1, (3600.0 * cos(latRadians)).toInt())
        }

        /**
         * Quantizes valid, non-stale coordinates into a [WeatherGridCell].
         * Returns `null` when coordinates are invalid, accuracy is negative/non-finite,
         * or the fix timestamp differs from [nowEpochMs] by more than 15 minutes (900 seconds).
         */
        fun fromCoordinates(
            latitude: Double,
            longitude: Double,
            fixTimestampEpochMs: Long? = null,
            nowEpochMs: Long = System.currentTimeMillis(),
            horizontalAccuracyMeters: Float = 0f,
        ): WeatherGridCell? {
            if (!latitude.isFinite() || !longitude.isFinite()) return null
            if (latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) {
                return null
            }
            if (!horizontalAccuracyMeters.isFinite() || horizontalAccuracyMeters < 0f) return null
            if (fixTimestampEpochMs != null && abs(nowEpochMs - fixTimestampEpochMs) > MAX_LOCATION_AGE_MS) {
                return null
            }

            val row = min(ROW_COUNT - 1, ((latitude + 90.0) * 10.0).toInt()).coerceAtLeast(0)
            val columnCount = columnsForRow(row)
            val column = min(
                columnCount - 1,
                ((longitude + 180.0) * columnCount.toDouble() / 360.0).toInt(),
            ).coerceAtLeast(0)
            return WeatherGridCell(row = row, column = column)
        }

        /** Quantizes a [LocationFix] enforcing validity and the 15-minute staleness ceiling. */
        fun fromLocationFix(
            fix: LocationFix,
            nowEpochMs: Long = System.currentTimeMillis(),
            nowElapsedRealtimeNanos: Long? = null,
        ): WeatherGridCell? {
            // Age uses the fix's monotonic clock when available (#101 C0477).
            if (fix.ageMs(nowEpochMs, nowElapsedRealtimeNanos) > MAX_LOCATION_AGE_MS) return null
            return fromCoordinates(
                latitude = fix.latitude,
                longitude = fix.longitude,
                fixTimestampEpochMs = null,
                nowEpochMs = nowEpochMs,
                horizontalAccuracyMeters = fix.horizontalAccuracyMeters,
            )
        }

        /**
         * Decodes an encoded `"v1/<row>/<column>"` string with exact Apple bounds validation.
         */
        fun decode(encoded: String): WeatherGridCell? {
            if (encoded.toByteArray(Charsets.UTF_8).size > MAX_ENCODED_UTF8_BYTES) return null
            val parts = encoded.split("/")
            if (parts.size != 3 || parts[0] != WIRE_VERSION) return null
            val rowStr = parts[1]
            val colStr = parts[2]
            if (rowStr.isEmpty() || !rowStr.all { it.isDigit() }) return null
            if (colStr.isEmpty() || !colStr.all { it.isDigit() }) return null
            val row = rowStr.toIntOrNull() ?: return null
            if (row !in 0 until ROW_COUNT) return null
            val column = colStr.toIntOrNull() ?: return null
            if (column !in 0 until columnsForRow(row)) return null
            return WeatherGridCell(row = row, column = column)
        }
    }
}

/**
 * Attribution metadata required by Google Maps Platform Weather API terms.
 */
data class WeatherAttribution(
    val providerName: String = "Google Weather",
    val legalUrl: String = Constants.GOOGLE_WEATHER_ATTRIBUTION_URL,
    val dataSourcesLabel: String = "Weather Data Sources",
)

/** Converts a coarse [WeatherArea] to its corresponding Apple-compatible [WeatherGridCell]. */
fun WeatherArea.toWeatherGridCell(): WeatherGridCell? =
    WeatherGridCell.fromCoordinates(latitude = latitudeCell, longitude = longitudeCell)

/** Encodes a coarse [WeatherArea] into Apple's `"v1/<row>/<column>"` wire format. */
fun WeatherArea.encodeWireV1(): String? = toWeatherGridCell()?.encoded
