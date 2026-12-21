package com.joeblau.flashpaper.core.metadata

import androidx.exifinterface.media.ExifInterface
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Base64
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Privacy-preserving ~11 km x ~11 km latitude-compensated coarse grid cell matching
 * `apple/Flashpaper/Types/World/Models/FlashWeather.swift` 1:1.
 *
 * Only `(row, column)` grid indices are transmitted on the wire (`"v1/<row>/<col>"`).
 * The cell center MUST NEVER be used as the sender's map pin or for distance display.
 */
object WeatherAreaGrid {
    const val VERSION_PREFIX = "v1"
    const val LATITUDE_ROWS = 1800
    const val MAX_ENCODED_UTF8_BYTES = 12

    data class GridCell(
        val row: Int,
        val column: Int,
        val centerLatitude: Double,
        val centerLongitude: Double,
    ) {
        val encoded: String
            get() = "$VERSION_PREFIX/$row/$column"

        fun toWeatherArea(): WeatherArea = WeatherArea(
            latitudeCell = centerLatitude,
            longitudeCell = centerLongitude,
        )
    }

    fun latitudeForRow(row: Int): Double = (row.toDouble() + 0.5) / 10.0 - 90.0

    fun columnsForRow(row: Int): Int =
        max(1, (3600.0 * cos(latitudeForRow(row) * Math.PI / 180.0)).toInt())

    fun cellForCoordinates(latitude: Double, longitude: Double): GridCell? {
        if (!isValidCoordinate(latitude, longitude)) return null
        val row = min(LATITUDE_ROWS - 1, max(0, ((latitude + 90.0) * 10.0).toInt()))
        val count = columnsForRow(row)
        val column = min(count - 1, max(0, (((longitude + 180.0) * count.toDouble()) / 360.0).toInt()))
        return GridCell(
            row = row,
            column = column,
            centerLatitude = latitudeForRow(row),
            centerLongitude = (column.toDouble() + 0.5) * 360.0 / count.toDouble() - 180.0,
        )
    }

    /**
     * Converts a location sample into a coarse [GridCell], mirroring Apple's
     * `WeatherArea(location:now:)` validity checks: finite coordinates, non-negative
     * horizontal accuracy, and timestamp within 15 minutes ([Constants.WEATHER_LOCATION_MAX_AGE_MS]).
     */
    fun cellForLocation(
        latitude: Double,
        longitude: Double,
        timestampEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        horizontalAccuracyMeters: Double = 0.0,
    ): GridCell? {
        if (!horizontalAccuracyMeters.isFinite() || horizontalAccuracyMeters < 0.0) return null
        if (abs(timestampEpochMs - nowEpochMs) > Constants.WEATHER_LOCATION_MAX_AGE_MS) return null
        return cellForCoordinates(latitude, longitude)
    }

    fun encodeV1(latitude: Double, longitude: Double): String? =
        cellForCoordinates(latitude, longitude)?.encoded

    fun encodeV1(area: WeatherArea): String? =
        encodeV1(area.latitudeCell, area.longitudeCell)

    fun decodeV1Cell(encoded: String): GridCell? {
        if (encoded.toByteArray(StandardCharsets.UTF_8).size > MAX_ENCODED_UTF8_BYTES) return null
        val parts = encoded.split("/")
        if (parts.size != 3 || parts[0] != VERSION_PREFIX) return null
        val rowPart = parts[1]
        val colPart = parts[2]
        if (rowPart.isEmpty() || colPart.isEmpty()) return null
        if (!rowPart.all { it in '0'..'9' } || !colPart.all { it in '0'..'9' }) return null
        val row = rowPart.toIntOrNull() ?: return null
        if (row !in 0 until LATITUDE_ROWS) return null
        val count = columnsForRow(row)
        val column = colPart.toIntOrNull() ?: return null
        if (column !in 0 until count) return null
        return GridCell(
            row = row,
            column = column,
            centerLatitude = latitudeForRow(row),
            centerLongitude = (column.toDouble() + 0.5) * 360.0 / count.toDouble() - 180.0,
        )
    }

    fun decodeV1(encoded: String): WeatherArea? = decodeV1Cell(encoded)?.toWeatherArea()

    internal fun isValidCoordinate(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0
}

/**
 * Serializable metadata envelope embedded in Flashpaper media (MP4 `uuid` atoms and JSON codecs).
 *
 * Privacy invariant: [weatherArea] and [weatherAreaCode] encode ONLY a coarse ~11 km cell and
 * NEVER exact GPS coordinates. Exact [latitude]/[longitude] are populated exclusively when
 * the sender opted into map location sharing for the target group.
 */
@Serializable
data class EmbeddedFlashMetadata(
    val senderName: String? = null,
    val senderUid: String? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val activity: String? = null,
    val weatherArea: WeatherArea? = null,
    val weatherAreaCode: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val placeName: String? = null,
    val musicTitle: String? = null,
    val musicArtist: String? = null,
    val musicUrl: String? = null,
    val musicArtworkUrl: String? = null,
    val musicProvider: String? = null,
    val capturedAtEpochMs: Long = 0L,
    val avatarData: String? = null,
) {
    fun toPlaybackMetadata(
        includeMusic: Boolean = true,
        fallbackCapturedAtEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackMetadata {
        val lat = latitude
        val lon = longitude
        val hasValidCoords = lat != null && lon != null && WeatherAreaGrid.isValidCoordinate(lat, lon)
        val validLat = if (hasValidCoords) lat else null
        val validLon = if (hasValidCoords) lon else null
        val resolvedWeather = weatherAreaCode?.let(WeatherAreaGrid::decodeV1)
            ?: weatherArea?.takeIf {
                WeatherAreaGrid.isValidCoordinate(it.latitudeCell, it.longitudeCell)
            }?.let { WeatherAreaGrid.cellForCoordinates(it.latitudeCell, it.longitudeCell)?.toWeatherArea() }

        return PlaybackMetadata(
            senderName = senderName?.takeIf { it.isNotBlank() },
            avatarData = if (hasValidCoords) FlashpaperMetadataCodec.portrait(avatarData) else null,
            senderUid = senderUid?.takeIf { it.isNotBlank() },
            groupId = groupId?.takeIf { it.isNotBlank() },
            groupName = groupName?.takeIf { it.isNotBlank() },
            capturedAtEpochMs = if (capturedAtEpochMs > 0L) capturedAtEpochMs else fallbackCapturedAtEpochMs,
            latitude = validLat,
            longitude = validLon,
            placeName = if (hasValidCoords) placeName?.takeIf { it.isNotBlank() } else null,
            activity = FlashpaperMetadataCodec.activityFromWireOrLabel(activity),
            weatherArea = resolvedWeather,
            musicTitle = if (includeMusic) musicTitle?.takeIf { it.isNotBlank() } else null,
            musicArtist = if (includeMusic) musicArtist?.takeIf { it.isNotBlank() } else null,
            musicUrl = if (includeMusic) musicUrl?.takeIf { it.isNotBlank() } else null,
            musicArtworkUrl = if (includeMusic) musicArtworkUrl?.takeIf { it.isNotBlank() } else null,
            musicProvider = if (includeMusic) musicProvider?.let(MusicProviderType::fromRaw) else null,
        )
    }

    companion object {
        fun fromPlaybackMetadata(
            metadata: PlaybackMetadata,
            includeMusic: Boolean = true,
        ): EmbeddedFlashMetadata {
            val effective = if (includeMusic) metadata else FlashpaperMetadataCodec.stripPhotoMusicMetadata(metadata)
            val lat = effective.latitude
            val lon = effective.longitude
            val validExactLocation = lat != null && lon != null && WeatherAreaGrid.isValidCoordinate(lat, lon)
            val weatherCell = effective.weatherArea?.takeIf {
                WeatherAreaGrid.isValidCoordinate(it.latitudeCell, it.longitudeCell)
            }?.let { WeatherAreaGrid.cellForCoordinates(it.latitudeCell, it.longitudeCell) }
            val coarseWeather = weatherCell?.toWeatherArea()
            val weatherCode = weatherCell?.encoded

            return EmbeddedFlashMetadata(
                senderName = effective.senderName?.takeIf { it.isNotBlank() },
                avatarData = if (validExactLocation) FlashpaperMetadataCodec.portrait(effective.avatarData) else null,
                senderUid = null,
                groupId = null,
                groupName = effective.groupName?.takeIf { it.isNotBlank() },
                activity = effective.activity?.let(FlashpaperMetadataCodec::activityToWireValue),
                weatherArea = coarseWeather,
                weatherAreaCode = weatherCode,
                latitude = if (validExactLocation) lat else null,
                longitude = if (validExactLocation) lon else null,
                placeName = if (validExactLocation) effective.placeName?.takeIf { it.isNotBlank() } else null,
                musicTitle = if (includeMusic) effective.musicTitle?.takeIf { it.isNotBlank() } else null,
                musicArtist = if (includeMusic) effective.musicArtist?.takeIf { it.isNotBlank() } else null,
                musicUrl = if (includeMusic) effective.musicUrl?.takeIf { it.isNotBlank() } else null,
                musicArtworkUrl = if (includeMusic) effective.musicArtworkUrl?.takeIf { it.isNotBlank() } else null,
                musicProvider = if (includeMusic) effective.musicProvider?.rawValue else null,
                capturedAtEpochMs = effective.capturedAtEpochMs.coerceAtLeast(0L),
            )
        }
    }
}

/**
 * Cross-platform Photo EXIF & Video MP4/QuickTime metadata codec matching
 * `apple/Flashpaper/Types/World/Models/EXIFProperties.swift` and
 * `apple/Flashpaper/Types/World/Extensions/EXIFData+Extensions.swift` 1:1.
 */
object FlashpaperMetadataCodec {

    /**
     * 16-byte ISO-BMFF `uuid` extended box type for Flashpaper video metadata:
     * `f1a5b4a0-464c-4153-4850-415045524d31` (embeds ASCII `"FLASHPAPERM1"`).
     */
    const val FLASHPAPER_META_UUID_STRING: String = "f1a5b4a0-464c-4153-4850-415045524d31"

    private val FLASHPAPER_META_UUID_BYTES: ByteArray = byteArrayOf(
        0xF1.toByte(), 0xA5.toByte(), 0xB4.toByte(), 0xA0.toByte(),
        0x46, 0x4C, 0x41, 0x53,
        0x48, 0x50, 0x41, 0x50,
        0x45, 0x52, 0x4D, 0x31,
    )

    val FLASHPAPER_META_UUID: ByteArray
        get() = FLASHPAPER_META_UUID_BYTES.copyOf()

    // Apple stores the profile thumbnail as Codable Data (Base64 in the JSON).
    internal fun portrait(encoded: String?): String? {
        if (encoded.isNullOrBlank() || encoded.length > 43_692) return null
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
        return encoded.takeIf { bytes.size in 1..32_768 }
    }

    private const val MAX_METADATA_PAYLOAD_BYTES = 1024 * 1024 // 1 MiB safety bound
    internal const val MAX_SCANNED_BOXES_PER_READ = 4096

    private val LEGACY_PHOTO_MUSIC_KEYS: Set<String> = setOf(
        "songTitle",
        "songArtist",
        "songId",
        "songCoverArt",
        "musicTitle",
        "musicArtist",
        "musicUrl",
        "musicArtworkUrl",
        "musicProvider",
    )

    private val DEVICE_FINGERPRINT_EXIF_TAGS: List<String> = listOf(
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_MAKER_NOTE,
        ExifInterface.TAG_DEVICE_SETTING_DESCRIPTION,
    )

    /** TIFF tag numbers of [DEVICE_FINGERPRINT_EXIF_TAGS], for formats edited without ExifInterface. */
    private val DEVICE_FINGERPRINT_TIFF_TAGS: Set<Int> = setOf(
        0x010F, // Make
        0x0110, // Model
        0x0131, // Software
        0xA433, // LensMake
        0xA434, // LensModel
        0xA435, // LensSerialNumber
        0xA431, // BodySerialNumber
        0xA430, // CameraOwnerName
        0x927C, // MakerNote
        0xA40B, // DeviceSettingDescription
    )

    private val ALL_GPS_EXIF_TAGS: List<String> = listOf(
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_DEST_BEARING,
        ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LONGITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_DEST_DISTANCE,
        ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
        ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_DIFFERENTIAL,
        ExifInterface.TAG_GPS_DOP,
    )

    private val EXIF_ASCII_PREFIX = byteArrayOf(0x41, 0x53, 0x43, 0x49, 0x49, 0x00, 0x00, 0x00)
    private val EXIF_UNICODE_PREFIX = byteArrayOf(0x55, 0x4E, 0x49, 0x43, 0x4F, 0x44, 0x45, 0x00)
    private val EXIF_JIS_PREFIX = byteArrayOf(0x4A, 0x49, 0x53, 0x00, 0x00, 0x00, 0x00, 0x00)
    private val EXIF_UNDEFINED_PREFIX = ByteArray(8)

    private val EXIF_DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US)

    private val ISO_8601_FRACTIONAL_UTC_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)

    private val ISO_8601_OFFSET_NO_COLON_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .appendOffset("+HHMM", "Z")
            .toFormatter(Locale.US)

    private val ISO_6709_REGEX = Regex("""([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)?/""")

    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    // -------------------------------------------------------------------------
    // Activity, Date/Time & ISO-6709 Wire Helpers (1:1 Apple parity)
    // -------------------------------------------------------------------------

    fun activityToWireValue(activity: CaptureActivity): String = when (activity) {
        CaptureActivity.STATIONARY -> "stationary"
        CaptureActivity.WALKING -> "walking"
        CaptureActivity.RUNNING -> "running"
        CaptureActivity.CYCLING -> "cycling"
        CaptureActivity.AUTOMOTIVE -> "automotive"
    }

    /**
     * Decodes Apple wire strings (`stationary|walking|running|cycling|automotive`),
     * Android [CaptureActivity.label] values (`Driving`, etc.), and Apple display labels
     * (`In a vehicle`). Unrecognized strings decode to `null` without failing metadata parsing.
     */
    fun activityFromWireOrLabel(raw: String?): CaptureActivity? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when (cleaned.lowercase(Locale.US)) {
            "stationary" -> CaptureActivity.STATIONARY
            "walking" -> CaptureActivity.WALKING
            "running" -> CaptureActivity.RUNNING
            "cycling" -> CaptureActivity.CYCLING
            "automotive", "driving", "in a vehicle" -> CaptureActivity.AUTOMOTIVE
            else -> CaptureActivity.fromLabel(cleaned)
        }
    }

    fun formatExifUtcDate(epochMs: Long): String =
        EXIF_DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

    fun parseExifUtcDate(value: String): Long? = parseExifDateWithOffset(value, "+00:00")

    fun parseExifDateWithOffset(dateTime: String?, offset: String?): Long? {
        val cleaned = dateTime?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val local = LocalDateTime.parse(cleaned, EXIF_DATE_FORMATTER)
            val zoneOffset = offset?.trim()?.takeIf { it.isNotEmpty() }?.let {
                runCatching { ZoneOffset.of(it) }.getOrNull()
            } ?: ZoneOffset.UTC
            local.toInstant(zoneOffset).toEpochMilli()
        }.getOrNull()
    }

    fun formatIso8601Utc(epochMs: Long): String =
        ISO_8601_FRACTIONAL_UTC_FORMATTER.format(Instant.ofEpochMilli(epochMs))

    /**
     * Mirrors Apple's `Formatter.dateFromISO8601OrTimestamp`: supports ISO-8601 with/without
     * fractional seconds, EXIF UTC dates (`yyyy:MM:dd HH:mm:ss`), and positive finite Unix
     * epoch seconds. Invalid strings and non-positive values return `null` instead of 1970.
     */
    fun parseIso8601OrTimestamp(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
        runCatching {
            OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()?.let { return it }
        runCatching {
            OffsetDateTime.parse(trimmed, ISO_8601_OFFSET_NO_COLON_FORMATTER).toInstant().toEpochMilli()
        }.getOrNull()?.let { return it }

        parseExifUtcDate(trimmed)?.let { return it }

        val seconds = trimmed.toDoubleOrNull()
        if (seconds != null && seconds.isFinite() && seconds > 0.0) {
            return (seconds * 1000.0).roundToLong()
        }
        return null
    }

    fun formatIso6709Location(
        latitude: Double,
        longitude: Double,
        altitudeMeters: Double = 0.0,
    ): String = String.format(
        Locale.US,
        "%+09.5f%+010.5f%+.2f/",
        latitude,
        longitude,
        altitudeMeters,
    )

    /**
     * Parses both standard ISO-6709 strings (`+37.77490-122.41940+015.50/`) and legacy
     * comma-separated Flashpaper strings (`+37.77490,-122.41940,+15,CRSWGS_84`).
     */
    fun parseIso6709Location(raw: String?): Pair<Double, Double>? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        if (trimmed.contains(',')) {
            val parts = trimmed.split(',')
            if (parts.size >= 2) {
                val lat = parts[0].trim().toDoubleOrNull()
                val lon = parts[1].trim().toDoubleOrNull()
                if (lat != null && lon != null && WeatherAreaGrid.isValidCoordinate(lat, lon)) {
                    return lat to lon
                }
            }
        }

        val match = ISO_6709_REGEX.matchEntire(trimmed) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        if (!WeatherAreaGrid.isValidCoordinate(lat, lon)) return null
        return lat to lon
    }

    // -------------------------------------------------------------------------
    // JSON Envelope Helpers & Photo Music Stripping
    // -------------------------------------------------------------------------

    fun stripPhotoMusicMetadata(metadata: PlaybackMetadata): PlaybackMetadata =
        metadata.copy(
            musicTitle = null,
            musicArtist = null,
            musicUrl = null,
            musicArtworkUrl = null,
            musicProvider = null,
        )

    fun encodeEmbeddedJson(payload: EmbeddedFlashMetadata): String =
        json.encodeToString(EmbeddedFlashMetadata.serializer(), payload)

    /**
     * Decodes the app envelope only when every value uses the JSON representation Apple's
     * `Codable` decoder requires. kotlinx accepts quoted numerics such as `"37.7"` for `Double`
     * fields, so numeric representations are validated on the tree before decoding; Apple
     * rejects the whole envelope on a type mismatch, and so does this decoder.
     */
    fun decodeEmbeddedJson(rawJson: String): EmbeddedFlashMetadata? = runCatching {
        val element = json.parseToJsonElement(rawJson) as? JsonObject ?: return null
        if (!element.hasNumericRepresentation(EMBEDDED_NUMERIC_KEYS)) return null
        when (val area = element["weatherArea"]) {
            null, JsonNull -> Unit
            is JsonObject -> if (!area.hasNumericRepresentation(WEATHER_AREA_NUMERIC_KEYS)) return null
            else -> return null
        }
        json.decodeFromJsonElement(EmbeddedFlashMetadata.serializer(), element)
    }.getOrNull()

    private val EMBEDDED_NUMERIC_KEYS = listOf("capturedAtEpochMs", "latitude", "longitude")
    private val WEATHER_AREA_NUMERIC_KEYS = listOf("latitudeCell", "longitudeCell")

    private fun JsonObject.hasNumericRepresentation(keys: List<String>): Boolean = keys.all { key ->
        when (val value = this[key]) {
            null, JsonNull -> true
            is JsonPrimitive -> !value.isString
            else -> false
        }
    }

    fun encodeMetadataJson(metadata: PlaybackMetadata, includeMusic: Boolean = true): String =
        encodeEmbeddedJson(EmbeddedFlashMetadata.fromPlaybackMetadata(metadata, includeMusic = includeMusic))

    fun decodeMetadataJson(
        rawJson: String,
        includeMusic: Boolean = true,
        fallbackCapturedAtEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackMetadata? = decodeEmbeddedJson(rawJson)?.toPlaybackMetadata(
        includeMusic = includeMusic,
        fallbackCapturedAtEpochMs = fallbackCapturedAtEpochMs,
    )

    // -------------------------------------------------------------------------
    // Photo EXIF Codec (Apple EXIFProperties + Android ExifInterface parity)
    // -------------------------------------------------------------------------

    /**
     * Writes Flashpaper photo metadata into [jpegFile] using [ExifInterface].
     *
     * - Encodes a cross-platform Base64 JSON envelope into `TAG_USER_COMMENT` containing
     *   Apple `EXIFProperties` keys (`group`, `author`, `address`, `timestamp`, `activity`,
     *   `weatherArea` as `"v1/<row>/<col>"`) plus Android extension fields (`senderUid`,
     *   `groupId`, `capturedAtEpochMs`, `weatherLatitudeCell`, `weatherLongitudeCell`).
     * - Writes `TAG_ARTIST`, `TAG_DATETIME_ORIGINAL`, `TAG_DATETIME_DIGITIZED`, and UTC
     *   `+00:00` offset tags.
     * - Writes GPS tags ONLY when [PlaybackMetadata.hasExactLocation] is true; otherwise
     *   explicitly erases all GPS tags so camera/source GPS never leaks.
     * - Always omits music metadata on photos matching Apple's "Photos omit music" rule.
     */
    fun writePhotoMetadata(jpegFile: File, metadata: PlaybackMetadata) {
        val clean = stripPhotoMusicMetadata(metadata)
        val commentBase64 = encodePhotoExifUserComment(clean)

        val exif = ExifInterface(jpegFile)
        exif.setAttribute(ExifInterface.TAG_ARTIST, clean.senderName?.takeIf { it.isNotBlank() })

        if (clean.capturedAtEpochMs > 0L) {
            val utcDate = formatExifUtcDate(clean.capturedAtEpochMs)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, utcDate)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, utcDate)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+00:00")
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, "+00:00")
        }

        // Strip camera hardware, lens, serial, and software fingerprinting tags before sharing.
        for (deviceTag in DEVICE_FINGERPRINT_EXIF_TAGS) {
            exif.setAttribute(deviceTag, null)
        }

        // Always wipe existing GPS tags first so re-sending without location cannot inherit stale GPS.
        for (gpsTag in ALL_GPS_EXIF_TAGS) {
            exif.setAttribute(gpsTag, null)
        }
        val lat = clean.latitude
        val lon = clean.longitude
        if (lat != null && lon != null && WeatherAreaGrid.isValidCoordinate(lat, lon)) {
            exif.setLatLong(lat, lon)
        }

        savePhotoComment(jpegFile, exif, commentBase64)
    }

    /**
     * AndroidX writes UserComment as a NUL-terminated TIFF ASCII (type 2) string. ImageIO ignores
     * that tag unless its type is UNDEFINED (7) with an eight-byte EXIF charset prefix
     * (`ASCII\0\0\0` for pure ASCII, `UNICODE\0` + UTF-16BE with BOM for non-ASCII).
     * Write an exact-length ASCII placeholder through AndroidX, then patch the entry's type,
     * count, and raw bytes in-place inside the JPEG APP1 EXIF segment without touching scan data.
     */
    private fun savePhotoComment(file: File, exif: ExifInterface, comment: String) {
        val isPureAscii = comment.all { it.code in 0..0x7F }
        val payloadBytes = if (isPureAscii) {
            EXIF_ASCII_PREFIX + comment.toByteArray(StandardCharsets.US_ASCII)
        } else {
            EXIF_UNICODE_PREFIX +
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
                comment.toByteArray(StandardCharsets.UTF_16BE)
        }
        val placeholder = buildString(payloadBytes.size) {
            val tag = "FP_UC_"
            for (i in 0 until payloadBytes.size) {
                append(if (i < tag.length) tag[i] else 'A')
            }
        }
        val placeholderBytes = placeholder.toByteArray(StandardCharsets.US_ASCII)

        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, placeholder)
        exif.saveAttributes()

        var patched = false
        RandomAccessFile(file, "rw").use { jpeg ->
            val fileLength = jpeg.length()
            if (fileLength < 4 || jpeg.readUnsignedShort() != 0xffd8) return@use
            while (jpeg.filePointer + 4 <= fileLength) {
                var markerPrefix = jpeg.readUnsignedByte()
                while (markerPrefix != 0xff && jpeg.filePointer < fileLength) {
                    markerPrefix = jpeg.readUnsignedByte()
                }
                if (markerPrefix != 0xff || jpeg.filePointer >= fileLength) break
                var marker = jpeg.readUnsignedByte()
                while (marker == 0xff && jpeg.filePointer < fileLength) {
                    marker = jpeg.readUnsignedByte()
                }
                // Stop at SOS (0xDA) or EOI (0xD9).
                if (marker == 0xda || marker == 0xd9) break
                // Standalone markers without a length field.
                if (marker == 0x01 || marker in 0xd0..0xd8) continue
                if (jpeg.filePointer + 2 > fileLength) break
                val segmentLength = jpeg.readUnsignedShort()
                if (segmentLength < 2) break
                val segmentBodyStart = jpeg.filePointer
                val segmentEnd = segmentBodyStart + (segmentLength - 2)
                if (segmentEnd > fileLength) break
                if (marker == 0xe1 && segmentLength >= 16) {
                    val headerMagic = jpeg.readInt()
                    val headerPad = jpeg.readUnsignedShort()
                    if (headerMagic == 0x45786966 && headerPad == 0) {
                        val tiffLength = segmentLength - 8
                        val tiffStart = jpeg.filePointer
                        val tiffBytes = ByteArray(tiffLength).also { jpeg.readFully(it) }
                        val tiff = ByteBuffer.wrap(tiffBytes)
                        when (tiff.getShort(0).toInt()) {
                            0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN)
                            0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN)
                            else -> {
                                jpeg.seek(segmentEnd)
                                continue
                            }
                        }
                        fun entry(directory: Int, tag: Int): Int? {
                            if (directory !in 8..tiffLength - 2) return null
                            val count = tiff.getShort(directory).toInt() and 0xffff
                            if (count > (tiffLength - directory - 2) / 12) return null
                            return (0 until count).firstOrNull {
                                tiff.getShort(directory + 2 + 12 * it) == tag.toShort()
                            }?.let { directory + 2 + 12 * it }
                        }
                        val pointer = entry(tiff.getInt(4), 0x8769)
                        val field = pointer?.let { entry(tiff.getInt(it + 8), 0x9286) }
                        if (field != null) {
                            val offset = tiff.getInt(field + 8)
                            if (tiff.getShort(field + 2).toInt() == 2 &&
                                tiff.getInt(field + 4) == payloadBytes.size + 1 &&
                                offset in 0..tiffLength - payloadBytes.size &&
                                tiffBytes.copyOfRange(offset, offset + payloadBytes.size).contentEquals(placeholderBytes)
                            ) {
                                payloadBytes.copyInto(tiffBytes, offset)
                                tiff.putShort(field + 2, 7)
                                tiff.putInt(field + 4, payloadBytes.size)
                                jpeg.seek(tiffStart + offset)
                                jpeg.write(payloadBytes)
                                jpeg.seek(tiffStart + field + 2)
                                jpeg.write(tiffBytes, field + 2, 6)
                                patched = true
                                break
                            }
                        }
                    }
                }
                jpeg.seek(segmentEnd)
            }
        }
        check(patched) { "Failed to encode EXIF UserComment (0x9286) as TIFF UNDEFINED (7)" }
    }

    /**
     * Reads Flashpaper photo metadata from [jpegFile] via [ExifInterface].
     * Decodes both Android-written envelopes and Apple iOS `EXIFProperties` comments,
     * falling back to standard EXIF tags (`TAG_ARTIST`, `TAG_DATETIME_*`, GPS IFD).
     * Never populates music fields on photos and never leaks [WeatherArea] into exact GPS.
     */
    fun readPhotoMetadata(jpegFile: File): PlaybackMetadata {
        val fallbackTime = jpegFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        val exif = runCatching { ExifInterface(jpegFile) }.getOrNull()
            ?: return PlaybackMetadata(capturedAtEpochMs = fallbackTime)
        return parsePhotoExif(exif, fallbackCapturedAtEpochMs = fallbackTime)
    }

    /**
     * In-memory overload of [readPhotoMetadata] for JPEG byte payloads.
     */
    fun readPhotoMetadata(
        jpegBytes: ByteArray,
        fallbackCapturedAtEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackMetadata {
        val exif = runCatching { ExifInterface(ByteArrayInputStream(jpegBytes)) }.getOrNull()
            ?: return PlaybackMetadata(capturedAtEpochMs = fallbackCapturedAtEpochMs)
        return parsePhotoExif(exif, fallbackCapturedAtEpochMs = fallbackCapturedAtEpochMs)
    }

    /** Removes legacy song fields from any photo format supported by AndroidX ExifInterface. */
    fun stripLegacyPhotoMusic(photoBytes: ByteArray): ByteArray =
        sanitizePhotoMetadata(photoBytes, removeMusic = true, removeDeviceMetadata = false)

    /** Removes legacy song fields and camera/device fingerprints before a photo leaves the app. */
    fun stripPhotoMetadataForExport(photoBytes: ByteArray): ByteArray =
        sanitizePhotoMetadata(photoBytes, removeMusic = true, removeDeviceMetadata = true)

    private fun sanitizePhotoMetadata(
        photoBytes: ByteArray,
        removeMusic: Boolean,
        removeDeviceMetadata: Boolean,
    ): ByteArray {
        if (photoBytes.isEmpty()) return photoBytes
        if (HeifExifEditor.isIsoBmffImage(photoBytes)) {
            return sanitizeHeifPhotoMetadata(photoBytes, removeMusic, removeDeviceMetadata)
        }
        val exifRead = runCatching { ExifInterface(ByteArrayInputStream(photoBytes)) }.getOrNull()
            ?: return photoBytes
        val rawComment = extractExifUserCommentString(exifRead)
        val decodedComment = rawComment?.let { decodeCommentJsonObject(it) }
        val hasLegacyMusic = removeMusic && decodedComment?.first?.let { comment ->
            LEGACY_PHOTO_MUSIC_KEYS.any { it in comment }
        } == true
        val hasDeviceMetadata = removeDeviceMetadata && DEVICE_FINGERPRINT_EXIF_TAGS.any { tag ->
            exifRead.getAttribute(tag) != null || runCatching { exifRead.getAttributeBytes(tag) }.getOrNull() != null
        }
        if (!hasLegacyMusic && !hasDeviceMetadata) return photoBytes

        val cleanedComment = if (hasLegacyMusic) {
            val (commentObj, wasBase64) = requireNotNull(decodedComment)
            val cleanedObj = buildJsonObject {
                for ((key, value) in commentObj) {
                    if (key !in LEGACY_PHOTO_MUSIC_KEYS) put(key, value)
                }
            }
            val cleanedJson = cleanedObj.toString()
            if (wasBase64) {
                Base64.getEncoder().encodeToString(cleanedJson.toByteArray(StandardCharsets.UTF_8))
            } else {
                cleanedJson
            }
        } else {
            rawComment
        }

        val tempFile = File.createTempFile("flashpaper_strip_", photoTempSuffix(photoBytes))
        return try {
            tempFile.writeBytes(photoBytes)
            val exifWrite = ExifInterface(tempFile)
            if (removeDeviceMetadata) {
                for (deviceTag in DEVICE_FINGERPRINT_EXIF_TAGS) {
                    exifWrite.setAttribute(deviceTag, null)
                }
            }
            if (isJpegBytes(photoBytes) && cleanedComment != null) {
                savePhotoComment(tempFile, exifWrite, cleanedComment)
            } else {
                if (cleanedComment != null) {
                    exifWrite.setAttribute(ExifInterface.TAG_USER_COMMENT, cleanedComment)
                }
                exifWrite.saveAttributes()
            }
            tempFile.readBytes()
        } finally {
            tempFile.delete()
        }
    }

    /**
     * `ExifInterface.saveAttributes()` cannot write HEIF, so HEIC/HEIF photos are edited in
     * place by [HeifExifEditor]: device tags are removed and the comment is rewritten without
     * legacy song keys, keeping the format and image data byte-identical. A HEIF without an
     * editable `Exif` item has nothing to strip and is returned unchanged.
     */
    private fun sanitizeHeifPhotoMetadata(
        photoBytes: ByteArray,
        removeMusic: Boolean,
        removeDeviceMetadata: Boolean,
    ): ByteArray = HeifExifEditor.sanitize(
        bytes = photoBytes,
        removeTags = if (removeDeviceMetadata) DEVICE_FINGERPRINT_TIFF_TAGS else emptySet(),
        rewriteUserComment = if (removeMusic) ::userCommentWithoutLegacyMusic else null,
    ) ?: photoBytes

    /** Re-encodes a cleaned comment in the charset of [raw], or null when it has no song keys. */
    private fun userCommentWithoutLegacyMusic(raw: ByteArray): ByteArray? {
        val decoded = decodeExifUserCommentBytes(raw) ?: return null
        val (commentObj, wasBase64) = decodeCommentJsonObject(decoded) ?: return null
        if (LEGACY_PHOTO_MUSIC_KEYS.none { it in commentObj }) return null
        val cleanedJson = buildJsonObject {
            for ((key, value) in commentObj) {
                if (key !in LEGACY_PHOTO_MUSIC_KEYS) put(key, value)
            }
        }.toString()
        val cleaned = if (wasBase64) {
            Base64.getEncoder().encodeToString(cleanedJson.toByteArray(StandardCharsets.UTF_8))
        } else {
            cleanedJson
        }
        if (raw.size < 8 || !(raw.startsWith(EXIF_ASCII_PREFIX) || raw.startsWith(EXIF_JIS_PREFIX) ||
                raw.startsWith(EXIF_UNDEFINED_PREFIX) || raw.startsWith(EXIF_UNICODE_PREFIX))
        ) {
            return cleaned.toByteArray(StandardCharsets.UTF_8)
        }
        val prefix = raw.copyOfRange(0, 8)
        if (!raw.startsWith(EXIF_UNICODE_PREFIX)) return prefix + cleaned.toByteArray(StandardCharsets.UTF_8)
        val content = raw.copyOfRange(8, raw.size)
        val encoded = when {
            content.size >= 2 && content[0] == 0xFE.toByte() && content[1] == 0xFF.toByte() ->
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + cleaned.toByteArray(StandardCharsets.UTF_16BE)
            content.size >= 2 && content[0] == 0xFF.toByte() && content[1] == 0xFE.toByte() ->
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + cleaned.toByteArray(StandardCharsets.UTF_16LE)
            content.size >= 2 && content.size % 2 == 0 && content[0] == 0.toByte() && content[1] != 0.toByte() ->
                cleaned.toByteArray(StandardCharsets.UTF_16BE)
            content.size >= 2 && content.size % 2 == 0 && content[0] != 0.toByte() && content[1] == 0.toByte() ->
                cleaned.toByteArray(StandardCharsets.UTF_16LE)
            else -> cleaned.toByteArray(StandardCharsets.UTF_8)
        }
        return prefix + encoded
    }

    private fun photoTempSuffix(bytes: ByteArray): String = when {
        isJpegBytes(bytes) -> ".jpg"
        bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        ) -> ".png"
        bytes.size >= 12 && String(bytes, 0, 4, StandardCharsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, StandardCharsets.US_ASCII) == "WEBP" -> ".webp"
        bytes.size >= 12 && String(bytes, 4, 4, StandardCharsets.US_ASCII) == "ftyp" -> ".heic"
        else -> ".jpg"
    }

    internal fun encodePhotoExifUserComment(metadata: PlaybackMetadata): String {
        val clean = stripPhotoMusicMetadata(metadata)
        val weatherCell = clean.weatherArea?.takeIf {
            WeatherAreaGrid.isValidCoordinate(it.latitudeCell, it.longitudeCell)
        }?.let { WeatherAreaGrid.cellForCoordinates(it.latitudeCell, it.longitudeCell) }
        val coarseWeather = weatherCell?.toWeatherArea()
        val weatherV1 = weatherCell?.encoded

        val payload = buildJsonObject {
            // Apple EXIFProperties wire keys (1:1 cross-platform parity)
            if (clean.hasExactLocation) {
                clean.placeName?.takeIf { it.isNotBlank() }?.let { put("address", it) }
            }
            clean.groupName?.takeIf { it.isNotBlank() }?.let { put("group", it) }
            clean.senderName?.takeIf { it.isNotBlank() }?.let { put("author", it) }
            if (clean.capturedAtEpochMs > 0L) {
                put("timestamp", clean.capturedAtEpochMs.toDouble() / 1000.0)
            }
            clean.activity?.let { put("activity", activityToWireValue(it)) }
            weatherV1?.let { put("weatherArea", it) }

            if (clean.hasExactLocation) portrait(clean.avatarData)?.let { put("avatarData", it) }

            // Android extension keys (ignored safely by Apple's Codable decoder).
            // Never embed internal Firebase UIDs or group UUIDs inside photo EXIF bytes.
            if (clean.capturedAtEpochMs > 0L) {
                put("capturedAtEpochMs", clean.capturedAtEpochMs)
            }
            if (coarseWeather != null) {
                put("weatherLatitudeCell", coarseWeather.latitudeCell)
                put("weatherLongitudeCell", coarseWeather.longitudeCell)
            }
        }
        return Base64.getEncoder().encodeToString(payload.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun parsePhotoExif(
        exif: ExifInterface,
        fallbackCapturedAtEpochMs: Long,
    ): PlaybackMetadata {
        var senderName: String? = null
        var senderUid: String? = null
        var groupId: String? = null
        var groupName: String? = null
        var placeName: String? = null
        var activity: CaptureActivity? = null
        var weatherArea: WeatherArea? = null
        var capturedAtEpochMs: Long? = null

        val rawComment = extractExifUserCommentString(exif)
        val commentObj = rawComment?.let { decodeCommentJsonObject(it)?.first }

        if (commentObj != null) {
            senderName = commentObj.stringField("author") ?: commentObj.stringField("senderName")
            senderUid = commentObj.stringField("senderUid")
            groupId = commentObj.stringField("groupId")
            groupName = commentObj.stringField("group") ?: commentObj.stringField("groupName")
            placeName = commentObj.stringField("address") ?: commentObj.stringField("placeName")
            activity = activityFromWireOrLabel(commentObj.stringField("activity"))
            weatherArea = extractWeatherAreaFromJson(commentObj)

            val explicitMs = commentObj.longField("capturedAtEpochMs")?.takeIf { it > 0L }
            val timestampSec = commentObj.doubleField("timestamp")?.takeIf { it.isFinite() && it > 0.0 }
            capturedAtEpochMs = explicitMs ?: timestampSec?.let { (it * 1000.0).roundToLong() }
        }

        if (senderName == null) {
            senderName = exif.getAttribute(ExifInterface.TAG_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
        }

        if (capturedAtEpochMs == null) {
            capturedAtEpochMs =
                parseExifDateWithOffset(
                    exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
                    exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED),
                ) ?: parseExifDateWithOffset(
                    exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                ) ?: parseExifDateWithOffset(
                    exif.getAttribute(ExifInterface.TAG_DATETIME),
                    exif.getAttribute(ExifInterface.TAG_OFFSET_TIME),
                )
        }

        val validGps = runCatching { exif.latLong }.getOrNull()?.takeIf {
            it.size >= 2 && WeatherAreaGrid.isValidCoordinate(it[0], it[1])
        }
        val exactLat = validGps?.get(0)
        val exactLon = validGps?.get(1)

        return PlaybackMetadata(
            senderName = senderName,
            senderUid = senderUid,
            groupId = groupId,
            groupName = groupName,
            capturedAtEpochMs = capturedAtEpochMs ?: fallbackCapturedAtEpochMs,
            latitude = exactLat,
            longitude = exactLon,
            avatarData = portrait(commentObj?.stringField("avatarData")),
            placeName = placeName,
            activity = activity,
            weatherArea = weatherArea,
            musicTitle = null,
            musicArtist = null,
            musicUrl = null,
            musicArtworkUrl = null,
            musicProvider = null,
        )
    }

    private fun extractWeatherAreaFromJson(obj: JsonObject): WeatherArea? {
        val weatherElement = obj["weatherArea"]
        if (weatherElement is JsonPrimitive && weatherElement.isString) {
            WeatherAreaGrid.decodeV1(weatherElement.content)?.let { return it }
        }
        obj.stringField("weatherAreaCode")?.let { code ->
            WeatherAreaGrid.decodeV1(code)?.let { return it }
        }

        val objectLat = (weatherElement as? JsonObject)?.doubleField("latitudeCell")
        val objectLon = (weatherElement as? JsonObject)?.doubleField("longitudeCell")
        val latCell = objectLat ?: obj.doubleField("weatherLatitudeCell")
        val lonCell = objectLon ?: obj.doubleField("weatherLongitudeCell")
        if (latCell != null && lonCell != null && WeatherAreaGrid.isValidCoordinate(latCell, lonCell)) {
            return WeatherAreaGrid.cellForCoordinates(latCell, lonCell)?.toWeatherArea()
        }
        return null
    }

    private fun extractExifUserCommentString(exif: ExifInterface): String? {
        val rawBytes = runCatching { exif.getAttributeBytes(ExifInterface.TAG_USER_COMMENT) }.getOrNull()
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            decodeExifUserCommentBytes(rawBytes)?.let { return it }
        }
        return exif.getAttribute(ExifInterface.TAG_USER_COMMENT)?.trim()?.takeIf { it.isNotEmpty() }
    }

    internal fun decodeExifUserCommentBytes(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val decoded = when {
            bytes.startsWith(EXIF_ASCII_PREFIX) ||
                bytes.startsWith(EXIF_JIS_PREFIX) ||
                bytes.startsWith(EXIF_UNDEFINED_PREFIX) -> {
                String(bytes, 8, bytes.size - 8, StandardCharsets.UTF_8)
            }
            bytes.startsWith(EXIF_UNICODE_PREFIX) -> {
                val content = bytes.copyOfRange(8, bytes.size)
                when {
                    content.size >= 2 && content[0] == 0xFE.toByte() && content[1] == 0xFF.toByte() -> {
                        if (content.size % 2 != 0) return null
                        String(content, 2, content.size - 2, StandardCharsets.UTF_16BE)
                    }
                    content.size >= 2 && content[0] == 0xFF.toByte() && content[1] == 0xFE.toByte() -> {
                        if (content.size % 2 != 0) return null
                        String(content, 2, content.size - 2, StandardCharsets.UTF_16LE)
                    }
                    content.size >= 2 && content.size % 2 == 0 && content[0] == 0.toByte() && content[1] != 0.toByte() ->
                        String(content, StandardCharsets.UTF_16BE)
                    content.size >= 2 && content.size % 2 == 0 && content[0] != 0.toByte() && content[1] == 0.toByte() ->
                        String(content, StandardCharsets.UTF_16LE)
                    else -> String(content, StandardCharsets.UTF_8)
                }
            }
            else -> String(bytes, StandardCharsets.UTF_8)
        }
        return decoded.trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeCommentJsonObject(comment: String): Pair<JsonObject, Boolean>? {
        val trimmed = comment.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            if (obj != null) return obj to false
        }
        val base64Bytes = runCatching { Base64.getMimeDecoder().decode(trimmed) }.getOrNull() ?: return null
        val decodedText = String(base64Bytes, StandardCharsets.UTF_8).trim()
        if (!decodedText.startsWith("{")) return null
        val obj = runCatching { json.parseToJsonElement(decodedText) as? JsonObject }.getOrNull() ?: return null
        return obj to true
    }

    private fun isJpegBytes(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

    // -------------------------------------------------------------------------
    // Video MP4 / QuickTime Metadata Codec (ISO-BMFF uuid + QuickTime atoms)
    // -------------------------------------------------------------------------

    /**
     * Appends a valid ISO-BMFF container-level `uuid` box ([FLASHPAPER_META_UUID]) containing
     * UTF-8 JSON for [metadata] to [mp4File] without disturbing `moov` or `mdat` byte offsets.
     *
     * - If a previous trailing `FLASHPAPER_META_UUID` box exists, it is replaced cleanly.
     * - If an earlier non-trailing `FLASHPAPER_META_UUID` box exists, its type is rewritten to
     *   `"free"` and its payload zeroed in place so `stco`/`co64` offsets remain valid while
     *   stale metadata is erased.
     * - If the final existing box uses ISO-BMFF open-ended `size == 0`, its 32-bit size header
     *   is finalized before appending so the new `uuid` box stays a top-level sibling.
     */
    fun writeVideoMetadata(mp4File: File, metadata: PlaybackMetadata) {
        val boxBytes = buildFlashpaperUuidBox(metadata)

        RandomAccessFile(mp4File, "rw").use { raf ->
            val fileLength = raf.length()
            val topBoxes = scanTopLevelBoxes(raf, fileLength)

            var truncateTo: Long? = null
            for ((index, box) in topBoxes.withIndex()) {
                if (box.type == "uuid" && isFlashpaperUuidBox(raf, box)) {
                    val isLast = index == topBoxes.lastIndex && box.endOffset == fileLength
                    if (isLast) {
                        truncateTo = box.startOffset
                    } else {
                        // Neutralize earlier box in-place as a zeroed "free" box so chunk offsets never shift.
                        raf.seek(box.startOffset + 4L)
                        raf.write(byteArrayOf('f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte()))
                        val bodyLen = (box.endOffset - box.bodyOffset).toInt().coerceAtLeast(0)
                        if (bodyLen > 0) {
                            raf.seek(box.bodyOffset)
                            raf.write(ByteArray(bodyLen))
                        }
                    }
                } else if (box.isOpenEndedZeroSize && box.endOffset == fileLength) {
                    val actualSize = box.endOffset - box.startOffset
                    if (actualSize in 8L..0xFFFFFFFFL) {
                        raf.seek(box.startOffset)
                        raf.write(intToBigEndian(actualSize.toInt()))
                    }
                }
            }

            if (truncateTo != null) {
                raf.setLength(truncateTo)
                raf.seek(truncateTo)
            } else {
                raf.seek(fileLength)
            }
            raf.write(boxBytes)
        }
    }

    /**
     * In-memory variant of [writeVideoMetadata] returning a new MP4 byte array with the
     * container-level `FLASHPAPER_META_UUID` box cleanly appended/updated.
     */
    fun writeVideoMetadataToBytes(mp4Bytes: ByteArray, metadata: PlaybackMetadata): ByteArray {
        val boxBytes = buildFlashpaperUuidBox(metadata)
        val working = mp4Bytes.copyOf()
        val topBoxes = scanBoxesInArray(working, 0, working.size)

        var truncateTo = working.size
        for ((index, box) in topBoxes.withIndex()) {
            if (box.type == "uuid" && isFlashpaperUuidBox(working, box)) {
                val isLast = index == topBoxes.lastIndex && box.endOffset == working.size.toLong()
                if (isLast) {
                    truncateTo = box.startOffset.toInt()
                } else {
                    val typePos = box.startOffset.toInt() + 4
                    working[typePos] = 'f'.code.toByte()
                    working[typePos + 1] = 'r'.code.toByte()
                    working[typePos + 2] = 'e'.code.toByte()
                    working[typePos + 3] = 'e'.code.toByte()
                    working.fill(0, box.bodyOffset.toInt(), box.endOffset.toInt())
                }
            } else if (box.isOpenEndedZeroSize && box.endOffset == working.size.toLong()) {
                val actualSize = box.endOffset - box.startOffset
                if (actualSize in 8L..0xFFFFFFFFL) {
                    val sizeBytes = intToBigEndian(actualSize.toInt())
                    System.arraycopy(sizeBytes, 0, working, box.startOffset.toInt(), 4)
                }
            }
        }

        val out = ByteArrayOutputStream(truncateTo + boxBytes.size)
        out.write(working, 0, truncateTo)
        out.write(boxBytes)
        return out.toByteArray()
    }

    /**
     * Reads Flashpaper video metadata from [mp4File]:
     * 1. Parses any top-level `FLASHPAPER_META_UUID` box (preferring the latest one if multiple exist).
     * 2. Parses QuickTime/ISO-BMFF `moov -> udta` (`©nam`, `©ART`, `©alb`, `©day`, `©xyz`, `©inf`,
     *    `udta -> meta -> ilst`) and Apple QuickTime `moov -> meta` (`keys` + `ilst` including
     *    `mdta/com.apple.quicktime.*`, `mdta/com.joeblau.flashpaper.activity`, `mdta/com.joeblau.flashpaper.weather`).
     *
     * When a `FLASHPAPER_META_UUID` box is present, exact GPS and weather cell are taken strictly
     * from that envelope so stripped location metadata cannot be resurrected from a stale `©xyz` atom.
     */
    fun readVideoMetadata(mp4File: File): PlaybackMetadata {
        val fallbackTime = mp4File.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        if (!mp4File.exists() || mp4File.length() < 8L) {
            return PlaybackMetadata(capturedAtEpochMs = fallbackTime)
        }
        return runCatching {
            RandomAccessFile(mp4File, "r").use { raf ->
                readVideoMetadataFromRaf(raf, fallbackTime)
            }
        }.getOrElse { PlaybackMetadata(capturedAtEpochMs = fallbackTime) }
    }

    /** Returns only the app-owned UUID envelope, or null when the movie has no valid envelope. */
    fun readEmbeddedVideoMetadataOrNull(mp4File: File): PlaybackMetadata? {
        if (!mp4File.exists() || mp4File.length() < 8L) return null
        return runCatching {
            RandomAccessFile(mp4File, "r").use { raf ->
                val topBoxes = scanTopLevelBoxes(raf, raf.length())
                var payload: EmbeddedFlashMetadata? = null
                for (box in topBoxes) {
                    if (box.type != "uuid" || !isFlashpaperUuidBox(raf, box)) continue
                    val payloadLen = box.endOffset - (box.bodyOffset + 16L)
                    if (payloadLen !in 2L..MAX_METADATA_PAYLOAD_BYTES.toLong()) continue
                    val bytes = ByteArray(payloadLen.toInt())
                    raf.seek(box.bodyOffset + 16L)
                    raf.readFully(bytes)
                    decodeEmbeddedJson(String(bytes, StandardCharsets.UTF_8))?.let { payload = it }
                }
                payload?.toPlaybackMetadata(
                    fallbackCapturedAtEpochMs = mp4File.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                )
            }
        }.getOrNull()
    }

    /**
     * In-memory variant of [readVideoMetadata].
     */
    fun readVideoMetadata(
        mp4Bytes: ByteArray,
        fallbackCapturedAtEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackMetadata {
        if (mp4Bytes.size < 8) return PlaybackMetadata(capturedAtEpochMs = fallbackCapturedAtEpochMs)
        val scanBudget = MediaBoxScanBudget()
        val topBoxes = scanBoxesInArray(mp4Bytes, 0, mp4Bytes.size, scanBudget)

        var uuidPayload: EmbeddedFlashMetadata? = null
        val qtAccumulator = QuickTimeMetadataAccumulator()

        for (box in topBoxes) {
            when (box.type) {
                "uuid" -> {
                    if (isFlashpaperUuidBox(mp4Bytes, box)) {
                        val payloadStart = box.bodyOffset.toInt() + 16
                        val payloadLen = box.endOffset.toInt() - payloadStart
                        if (payloadLen in 2..MAX_METADATA_PAYLOAD_BYTES) {
                            val rawJson = String(mp4Bytes, payloadStart, payloadLen, StandardCharsets.UTF_8)
                            decodeEmbeddedJson(rawJson)?.let { uuidPayload = it }
                        }
                    }
                }
                "moov" -> {
                    val moovSize = box.endOffset - box.bodyOffset
                    if (moovSize in 8L..(32L * 1024L * 1024L)) {
                        parseMoovContainer(mp4Bytes, box.bodyOffset.toInt(), box.endOffset.toInt(), qtAccumulator, scanBudget)
                    }
                }
            }
        }

        return mergeVideoMetadata(uuidPayload, qtAccumulator, fallbackCapturedAtEpochMs)
    }

    internal fun buildFlashpaperUuidBox(metadata: PlaybackMetadata): ByteArray {
        val payloadJson = encodeMetadataJson(metadata, includeMusic = true)
        val payloadBytes = payloadJson.toByteArray(StandardCharsets.UTF_8)
        val totalSize = 4 + 4 + 16 + payloadBytes.size
        val buffer = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(totalSize)
        buffer.put('u'.code.toByte())
        buffer.put('u'.code.toByte())
        buffer.put('i'.code.toByte())
        buffer.put('d'.code.toByte())
        buffer.put(FLASHPAPER_META_UUID_BYTES)
        buffer.put(payloadBytes)
        return buffer.array()
    }

    private fun readVideoMetadataFromRaf(
        raf: RandomAccessFile,
        fallbackCapturedAtEpochMs: Long,
    ): PlaybackMetadata {
        val fileLength = raf.length()
        val scanBudget = MediaBoxScanBudget()
        val topBoxes = scanTopLevelBoxes(raf, fileLength, scanBudget)

        var uuidPayload: EmbeddedFlashMetadata? = null
        val qtAccumulator = QuickTimeMetadataAccumulator()

        for (box in topBoxes) {
            when (box.type) {
                "uuid" -> {
                    if (isFlashpaperUuidBox(raf, box)) {
                        val payloadLen = box.endOffset - (box.bodyOffset + 16L)
                        if (payloadLen in 2L..MAX_METADATA_PAYLOAD_BYTES.toLong()) {
                            val bytes = ByteArray(payloadLen.toInt())
                            raf.seek(box.bodyOffset + 16L)
                            raf.readFully(bytes)
                            val rawJson = String(bytes, StandardCharsets.UTF_8)
                            decodeEmbeddedJson(rawJson)?.let { uuidPayload = it }
                        }
                    }
                }
                "moov" -> {
                    // Only load `udta` and `meta` children inside `moov` without reading giant `trak` tables.
                    val moovChildren = scanChildBoxes(raf, box.bodyOffset, box.endOffset, scanBudget)
                    for (child in moovChildren) {
                        if (child.type == "udta" || child.type == "meta") {
                            val childBodySize = child.endOffset - child.bodyOffset
                            if (childBodySize in 4L..(8L * 1024L * 1024L)) {
                                val bytes = ByteArray(childBodySize.toInt())
                                raf.seek(child.bodyOffset)
                                raf.readFully(bytes)
                                if (child.type == "udta") {
                                    parseUdtaContainer(bytes, 0, bytes.size, qtAccumulator, scanBudget)
                                } else {
                                    parseMetaContainer(bytes, 0, bytes.size, qtAccumulator, isInsideUdta = false, budget = scanBudget)
                                }
                            }
                        }
                    }
                }
            }
        }

        return mergeVideoMetadata(uuidPayload, qtAccumulator, fallbackCapturedAtEpochMs)
    }

    /**
     * The app-owned UUID envelope wins for privacy-sensitive fields. Container strings may fill
     * absent display/music fields from older envelopes, and its capture date is only a fallback.
     */
    private fun mergeVideoMetadata(
        uuidPayload: EmbeddedFlashMetadata?,
        qt: QuickTimeMetadataAccumulator,
        fallbackCapturedAtEpochMs: Long,
    ): PlaybackMetadata {
        if (uuidPayload != null) {
            val fromUuid = uuidPayload.toPlaybackMetadata(
                includeMusic = true,
                fallbackCapturedAtEpochMs = qt.capturedAtEpochMs ?: fallbackCapturedAtEpochMs,
            )
            return fromUuid.copy(
                senderName = fromUuid.senderName ?: qt.senderName,
                groupName = fromUuid.groupName ?: qt.groupName,
                musicTitle = fromUuid.musicTitle ?: qt.musicTitle,
                musicArtist = fromUuid.musicArtist ?: qt.musicArtist,
                musicUrl = fromUuid.musicUrl ?: qt.musicUrl,
                musicProvider = fromUuid.musicProvider ?: qt.musicProvider,
            )
        }

        return PlaybackMetadata(
            senderName = qt.senderName,
            avatarData = qt.avatarData,
            groupName = qt.groupName,
            capturedAtEpochMs = qt.capturedAtEpochMs ?: fallbackCapturedAtEpochMs,
            latitude = qt.latitude,
            longitude = qt.longitude,
            placeName = qt.placeName,
            activity = qt.activity,
            weatherArea = qt.weatherArea,
            musicTitle = qt.musicTitle,
            musicArtist = qt.musicArtist,
            musicUrl = qt.musicUrl,
            musicProvider = qt.musicProvider,
        )
    }

    // -------------------------------------------------------------------------
    // ISO-BMFF / QuickTime Box Scanning & Parsing
    // -------------------------------------------------------------------------

    internal data class Mp4Box(
        val type: String,
        val startOffset: Long,
        val bodyOffset: Long,
        val endOffset: Long,
        val isOpenEndedZeroSize: Boolean,
    )

    internal class MediaBoxScanBudget(
        private val maxBoxes: Int = MAX_SCANNED_BOXES_PER_READ,
    ) {
        var scannedBoxes: Int = 0
            private set

        fun tryScanBox(): Boolean {
            if (scannedBoxes >= maxBoxes) return false
            scannedBoxes++
            return true
        }
    }

    private class QuickTimeMetadataAccumulator {
        var avatarData: String? = null
        var senderName: String? = null
        var groupName: String? = null
        var capturedAtEpochMs: Long? = null
        var latitude: Double? = null
        var longitude: Double? = null
        var placeName: String? = null
        var activity: CaptureActivity? = null
        var weatherArea: WeatherArea? = null
        var musicTitle: String? = null
        var musicArtist: String? = null
        var musicUrl: String? = null
        var musicProvider: MusicProviderType? = null
    }

    private fun scanTopLevelBoxes(
        raf: RandomAccessFile,
        fileLength: Long,
        budget: MediaBoxScanBudget = MediaBoxScanBudget(),
    ): List<Mp4Box> = scanChildBoxes(raf, 0L, fileLength, budget)

    private fun scanChildBoxes(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        budget: MediaBoxScanBudget = MediaBoxScanBudget(),
    ): List<Mp4Box> {
        val boxes = mutableListOf<Mp4Box>()
        val header = ByteArray(16)
        var pos = start
        while (pos + 8L <= end) {
            raf.seek(pos)
            raf.readFully(header, 0, 8)
            val rawSize = readUInt32BE(header, 0)
            val type = String(header, 4, 4, StandardCharsets.ISO_8859_1)
            val headerSize: Long
            val boxSize: Long
            val zeroSize = rawSize == 0L
            when {
                rawSize == 0L -> {
                    headerSize = 8L
                    boxSize = end - pos
                }
                rawSize == 1L -> {
                    if (pos + 16L > end) break
                    raf.readFully(header, 8, 8)
                    headerSize = 16L
                    boxSize = readUInt64BE(header, 8)
                    if (boxSize < 16L) break
                }
                rawSize >= 8L -> {
                    headerSize = 8L
                    boxSize = rawSize
                }
                else -> break
            }
            val boxEnd = pos + boxSize
            if (boxEnd <= pos || boxEnd > end) break
            if (!budget.tryScanBox()) break
            boxes.add(
                Mp4Box(
                    type = type,
                    startOffset = pos,
                    bodyOffset = pos + headerSize,
                    endOffset = boxEnd,
                    isOpenEndedZeroSize = zeroSize,
                ),
            )
            pos = boxEnd
        }
        return boxes
    }

    internal fun scanBoxesInArray(
        data: ByteArray,
        start: Int,
        end: Int,
        budget: MediaBoxScanBudget = MediaBoxScanBudget(),
    ): List<Mp4Box> {
        val boxes = mutableListOf<Mp4Box>()
        var pos = start
        while (pos + 8 <= end) {
            val rawSize = readUInt32BE(data, pos)
            val type = String(data, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val headerSize: Int
            val boxSize: Long
            val zeroSize = rawSize == 0L
            when {
                rawSize == 0L -> {
                    headerSize = 8
                    boxSize = (end - pos).toLong()
                }
                rawSize == 1L -> {
                    if (pos + 16 > end) break
                    headerSize = 16
                    boxSize = readUInt64BE(data, pos + 8)
                    if (boxSize < 16L) break
                }
                rawSize >= 8L -> {
                    headerSize = 8
                    boxSize = rawSize
                }
                else -> break
            }
            val boxEnd = pos.toLong() + boxSize
            if (boxEnd <= pos.toLong() || boxEnd > end.toLong()) break
            if (!budget.tryScanBox()) break
            boxes.add(
                Mp4Box(
                    type = type,
                    startOffset = pos.toLong(),
                    bodyOffset = (pos + headerSize).toLong(),
                    endOffset = boxEnd,
                    isOpenEndedZeroSize = zeroSize,
                ),
            )
            pos = boxEnd.toInt()
        }
        return boxes
    }

    private fun isFlashpaperUuidBox(raf: RandomAccessFile, box: Mp4Box): Boolean {
        if (box.endOffset - box.bodyOffset < 16L) return false
        val uuid = ByteArray(16)
        raf.seek(box.bodyOffset)
        raf.readFully(uuid)
        return uuid.contentEquals(FLASHPAPER_META_UUID_BYTES)
    }

    private fun isFlashpaperUuidBox(data: ByteArray, box: Mp4Box): Boolean {
        val bodyStart = box.bodyOffset.toInt()
        if (box.endOffset.toInt() - bodyStart < 16) return false
        for (i in 0 until 16) {
            if (data[bodyStart + i] != FLASHPAPER_META_UUID_BYTES[i]) return false
        }
        return true
    }

    private fun parseMoovContainer(
        data: ByteArray,
        start: Int,
        end: Int,
        out: QuickTimeMetadataAccumulator,
        budget: MediaBoxScanBudget,
    ) {
        for (child in scanBoxesInArray(data, start, end, budget)) {
            when (child.type) {
                "udta" -> parseUdtaContainer(data, child.bodyOffset.toInt(), child.endOffset.toInt(), out, budget)
                "meta" -> parseMetaContainer(data, child.bodyOffset.toInt(), child.endOffset.toInt(), out, isInsideUdta = false, budget = budget)
            }
        }
    }

    private fun parseUdtaContainer(
        data: ByteArray,
        start: Int,
        end: Int,
        out: QuickTimeMetadataAccumulator,
        budget: MediaBoxScanBudget,
    ) {
        for (child in scanBoxesInArray(data, start, end, budget)) {
            val bodyStart = child.bodyOffset.toInt()
            val bodyEnd = child.endOffset.toInt()
            when (child.type) {
                "meta" -> parseMetaContainer(data, bodyStart, bodyEnd, out, isInsideUdta = true, budget = budget)
                "\u00A9nam" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    if (!value.isNullOrBlank() && out.musicTitle == null) out.musicTitle = value
                }
                "\u00A9ART" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    if (!value.isNullOrBlank() && out.senderName == null) out.senderName = value
                }
                "\u00A9alb" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    if (!value.isNullOrBlank() && out.groupName == null) out.groupName = value
                }
                "\u00A9day" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    if (!value.isNullOrBlank() && out.capturedAtEpochMs == null) {
                        out.capturedAtEpochMs = parseIso8601OrTimestamp(value)
                    }
                }
                "\u00A9xyz" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    val coords = parseIso6709Location(value)
                    if (coords != null && out.latitude == null) {
                        out.latitude = coords.first
                        out.longitude = coords.second
                    }
                }
                "\u00A9inf", "\u00A9des" -> {
                    val value = decodeQuickTimeUserDataString(data, bodyStart, bodyEnd, budget)
                    if (!value.isNullOrBlank() && out.placeName == null) out.placeName = value
                }
            }
        }
    }

    private fun parseMetaContainer(
        data: ByteArray,
        start: Int,
        end: Int,
        out: QuickTimeMetadataAccumulator,
        isInsideUdta: Boolean,
        budget: MediaBoxScanBudget,
    ) {
        if (end - start < 8) return
        val knownChildren = setOf("hdlr", "keys", "ilst", "free", "pitm", "dinf")
        val contentStart = when {
            end - start >= 8 && String(data, start + 4, 4, StandardCharsets.ISO_8859_1) in knownChildren -> start
            end - start >= 12 && String(data, start + 8, 4, StandardCharsets.ISO_8859_1) in knownChildren -> start + 4
            else -> start + 4
        }

        val children = scanBoxesInArray(data, contentStart, end, budget)
        val keysBox = children.firstOrNull { it.type == "keys" }
        val ilstBox = children.firstOrNull { it.type == "ilst" } ?: return

        val mdtaKeys = if (keysBox != null) {
            parseMdtaKeysBox(data, keysBox.bodyOffset.toInt(), keysBox.endOffset.toInt())
        } else {
            emptyList()
        }

        val ilstEntries = scanBoxesInArray(data, ilstBox.bodyOffset.toInt(), ilstBox.endOffset.toInt(), budget)
        for (entry in ilstEntries) {
            val entryStart = entry.bodyOffset.toInt()
            val entryEnd = entry.endOffset.toInt()
            // QuickTime artwork is binary. iTunes "covr" is music artwork and must
            // never be used for the sender pin.
            val index = readUInt32BE(data, entry.startOffset.toInt() + 4)
            if (index in 1L..mdtaKeys.size.toLong() && mdtaKeys[index.toInt() - 1] == "com.apple.quicktime.artwork") {
                val artwork = scanBoxesInArray(data, entryStart, entryEnd, budget).firstOrNull { it.type == "data" } ?: continue
                val start = artwork.bodyOffset.toInt() + 8
                val end = artwork.endOffset.toInt()
                if (end - start in 1..32_768) {
                    out.avatarData = Base64.getEncoder().encodeToString(data.copyOfRange(start, end))
                }
                continue
            }
            val value = extractIlstDataString(data, entryStart, entryEnd, budget) ?: continue

            if (mdtaKeys.isNotEmpty()) {
                val keyIndex = readUInt32BE(data, entry.startOffset.toInt() + 4).toInt()
                if (keyIndex in 1..mdtaKeys.size) {
                    applyMdtaKeyValue(mdtaKeys[keyIndex - 1], value, out)
                    continue
                }
            }

            when (entry.type) {
                "\u00A9nam" -> if (out.musicTitle == null) out.musicTitle = value
                "\u00A9ART" -> {
                    if (isInsideUdta) {
                        if (out.musicArtist == null) out.musicArtist = value
                    } else if (out.senderName == null) {
                        out.senderName = value
                    }
                }
                "\u00A9alb" -> if (out.groupName == null) out.groupName = value
                "\u00A9day" -> if (out.capturedAtEpochMs == null) out.capturedAtEpochMs = parseIso8601OrTimestamp(value)
                "\u00A9xyz" -> {
                    val coords = parseIso6709Location(value)
                    if (coords != null && out.latitude == null) {
                        out.latitude = coords.first
                        out.longitude = coords.second
                    }
                }
                "desc", "\u00A9inf" -> if (out.placeName == null) out.placeName = value
                "cnID" -> {
                    if (out.musicUrl == null && value.isNotBlank()) {
                        out.musicUrl = value
                    }
                }
            }
        }
    }

    private fun parseMdtaKeysBox(data: ByteArray, start: Int, end: Int): List<String> {
        if (end - start < 8) return emptyList()
        val entryCount = readUInt32BE(data, start + 4).toInt().coerceIn(0, 1024)
        val keys = ArrayList<String>(entryCount)
        var pos = start + 8
        repeat(entryCount) {
            if (pos + 8 > end) return keys
            val keySize = readUInt32BE(data, pos)
            if (keySize < 8L || keySize > (end - pos).toLong()) return keys
            val keyValue = String(data, pos + 8, keySize.toInt() - 8, StandardCharsets.UTF_8)
            keys.add(keyValue)
            pos += keySize.toInt()
        }
        return keys
    }

    private fun applyMdtaKeyValue(key: String, value: String, out: QuickTimeMetadataAccumulator) {
        if (value.isBlank()) return
        when (key) {
            "com.apple.quicktime.album" -> out.groupName = value
            "com.apple.quicktime.artist" -> out.senderName = value
            "com.apple.quicktime.creationdate" -> {
                parseIso8601OrTimestamp(value)?.let { out.capturedAtEpochMs = it }
            }
            "com.apple.quicktime.location.ISO6709" -> {
                parseIso6709Location(value)?.let { (lat, lon) ->
                    out.latitude = lat
                    out.longitude = lon
                }
            }
            "com.apple.quicktime.description" -> out.placeName = value
            "com.apple.quicktime.content.identifier" -> {
                if (value.startsWith("spotify:", ignoreCase = true)) {
                    out.musicUrl = value
                    out.musicProvider = MusicProviderType.SPOTIFY
                }
            }
            "com.joeblau.flashpaper.activity" -> {
                activityFromWireOrLabel(value)?.let { out.activity = it }
            }
            "com.joeblau.flashpaper.weather" -> {
                WeatherAreaGrid.decodeV1(value)?.let { out.weatherArea = it }
            }
        }
    }

    private fun extractIlstDataString(data: ByteArray, start: Int, end: Int, budget: MediaBoxScanBudget): String? {
        for (sub in scanBoxesInArray(data, start, end, budget)) {
            if (sub.type != "data") continue
            val bodyStart = sub.bodyOffset.toInt()
            val bodyEnd = sub.endOffset.toInt()
            if (bodyEnd - bodyStart < 8) continue
            val dataType = readUInt32BE(data, bodyStart).toInt()
            val valueStart = bodyStart + 8
            val valueLen = bodyEnd - valueStart
            if (valueLen <= 0) continue
            val parsed = when (dataType) {
                1 -> String(data, valueStart, valueLen, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
                2 -> if (valueLen % 2 == 0) {
                    String(data, valueStart, valueLen, StandardCharsets.UTF_16BE).trimEnd('\u0000').trim()
                } else {
                    null
                }
                21, 22 -> readBigEndianInteger(data, valueStart, valueLen)?.toString()
                else -> null
            }?.takeIf { it.isNotEmpty() }
            if (parsed != null) return parsed
        }
        return null
    }

    private fun decodeQuickTimeUserDataString(data: ByteArray, start: Int, end: Int, budget: MediaBoxScanBudget): String? {
        val len = end - start
        if (len <= 0) return null

        // Check for nested iTunes `data` atom first
        extractIlstDataString(data, start, end, budget)?.let { return it }

        // Standard QuickTime international text atom: [u16 stringLength][u16 languageCode][UTF-8 bytes]
        if (len >= 4) {
            val textLen = ((data[start].toInt() and 0xFF) shl 8) or (data[start + 1].toInt() and 0xFF)
            if (textLen > 0 && 4 + textLen <= len) {
                return String(data, start + 4, textLen, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
                    .takeIf { it.isNotEmpty() }
            }
        }

        // Fallback: plain UTF-8 bytes
        return String(data, start, len, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
            .takeIf { it.isNotEmpty() }
    }

    // -------------------------------------------------------------------------
    // Byte & JSON Utility Helpers
    // -------------------------------------------------------------------------

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.doubleField(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

    private fun JsonObject.longField(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)

    private fun readUInt64BE(bytes: ByteArray, offset: Int): Long {
        var result = 0L
        for (i in 0 until 8) {
            result = (result shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return result
    }

    private fun readBigEndianInteger(bytes: ByteArray, offset: Int, length: Int): Long? {
        if (length !in 1..8) return null
        var result = 0L
        for (i in 0 until length) {
            result = (result shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return result
    }

    private fun intToBigEndian(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )
}
