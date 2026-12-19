package com.joeblau.flashpaper.core.metadata

import androidx.exifinterface.media.ExifInterface
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.WeatherArea
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MetadataAndGroupIconTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // 1. JSON Metadata Envelope & Photo Music Stripping
    // =========================================================================

    @Test
    fun embeddedMetadataJsonRoundTripsAllVideoFields() {
        val weather = WeatherArea(latitudeCell = 37.8, longitudeCell = -122.4)
        val original = PlaybackMetadata(
            senderName = "Joe Blau",
            senderUid = "uid_joe_42",
            groupId = "grp_weekend",
            groupName = "Weekend Crew",
            capturedAtEpochMs = 1_797_085_413_250L,
            latitude = 37.7749,
            longitude = -122.4194,
            placeName = "San Francisco, CA",
            activity = CaptureActivity.CYCLING,
            weatherArea = weather,
            musicTitle = "Midnight City",
            musicArtist = "M83",
            musicUrl = "spotify:track:6GyFP1nfCDB8lbD2bG0Hq9",
            musicArtworkUrl = "https://i.scdn.co/image/abc123",
            musicProvider = MusicProviderType.SPOTIFY,
        )

        val encoded = FlashpaperMetadataCodec.encodeMetadataJson(original, includeMusic = true)
        assertFalse(encoded.contains("uid_joe_42"))
        assertFalse(encoded.contains("grp_weekend"))
        val decoded = FlashpaperMetadataCodec.decodeMetadataJson(encoded, includeMusic = true)

        assertNotNull(decoded)
        val normalizedWeather = WeatherAreaGrid.cellForCoordinates(weather.latitudeCell, weather.longitudeCell)!!.toWeatherArea()
        assertEquals(original.copy(senderUid = null, groupId = null, weatherArea = normalizedWeather), decoded)
    }

    @Test
    fun photoJsonEncodingOmitsAllMusicFields() {
        val original = PlaybackMetadata(
            senderName = "Alice",
            groupName = "Friends",
            capturedAtEpochMs = 1_797_085_413_000L,
            activity = CaptureActivity.WALKING,
            musicTitle = "Starlight",
            musicArtist = "Muse",
            musicUrl = "https://music.youtube.com/watch?v=123",
            musicArtworkUrl = "https://example.com/art.jpg",
            musicProvider = MusicProviderType.YOUTUBE_MUSIC,
        )

        val photoJson = FlashpaperMetadataCodec.encodeMetadataJson(original, includeMusic = false)
        assertFalse(photoJson.contains("Starlight"))
        assertFalse(photoJson.contains("Muse"))

        val decoded = FlashpaperMetadataCodec.decodeMetadataJson(photoJson, includeMusic = false)
        assertNotNull(decoded)
        assertEquals("Alice", decoded!!.senderName)
        assertEquals("Friends", decoded.groupName)
        assertEquals(CaptureActivity.WALKING, decoded.activity)
        assertNull(decoded.musicTitle)
        assertNull(decoded.musicArtist)
        assertNull(decoded.musicUrl)
        assertNull(decoded.musicArtworkUrl)
        assertNull(decoded.musicProvider)
        assertFalse(decoded.hasMusic)
    }

    @Test
    fun stripPhotoMusicMetadataClearsOnlyMusicFields() {
        val withMusic = PlaybackMetadata(
            senderName = "Sam",
            senderUid = "u1",
            groupId = "g1",
            groupName = "Runners",
            capturedAtEpochMs = 1_797_000_000_000L,
            latitude = 37.77,
            longitude = -122.41,
            placeName = "Golden Gate Park",
            activity = CaptureActivity.RUNNING,
            weatherArea = WeatherArea(37.8, -122.4),
            musicTitle = "Blinding Lights",
            musicArtist = "The Weeknd",
            musicUrl = "spotify:track:0VjIjW4GlUZAMYd2vXMi3b",
            musicArtworkUrl = "https://example.com/cover.png",
            musicProvider = MusicProviderType.SPOTIFY,
        )

        val stripped = FlashpaperMetadataCodec.stripPhotoMusicMetadata(withMusic)
        assertEquals("Sam", stripped.senderName)
        assertEquals("u1", stripped.senderUid)
        assertEquals("g1", stripped.groupId)
        assertEquals("Runners", stripped.groupName)
        assertEquals(37.77, stripped.latitude!!, 1e-6)
        assertEquals(-122.41, stripped.longitude!!, 1e-6)
        assertEquals("Golden Gate Park", stripped.placeName)
        assertEquals(CaptureActivity.RUNNING, stripped.activity)
        assertEquals(WeatherArea(37.8, -122.4), stripped.weatherArea)
        assertNull(stripped.musicTitle)
        assertNull(stripped.musicArtist)
        assertNull(stripped.musicUrl)
        assertNull(stripped.musicArtworkUrl)
        assertNull(stripped.musicProvider)
        assertFalse(stripped.hasMusic)
    }

    @Test
    fun unknownActivityWireStringDecodesToNullWithoutBreakingOtherFields() {
        val raw = """{"senderName":"Alex","groupName":"Crew","activity":"teleporting","capturedAtEpochMs":1797085413000}"""
        val decoded = FlashpaperMetadataCodec.decodeMetadataJson(raw)
        assertNotNull(decoded)
        assertEquals("Alex", decoded!!.senderName)
        assertEquals("Crew", decoded.groupName)
        assertNull(decoded.activity)
        assertEquals(1_797_085_413_000L, decoded.capturedAtEpochMs)
    }

    @Test
    fun activityWireAndDisplayLabelsMapBidirectionally() {
        val expectedWire = mapOf(
            CaptureActivity.STATIONARY to "stationary",
            CaptureActivity.WALKING to "walking",
            CaptureActivity.RUNNING to "running",
            CaptureActivity.CYCLING to "cycling",
            CaptureActivity.AUTOMOTIVE to "automotive",
        )
        for ((activity, wire) in expectedWire) {
            assertEquals(wire, FlashpaperMetadataCodec.activityToWireValue(activity))
            assertEquals(activity, FlashpaperMetadataCodec.activityFromWireOrLabel(wire))
            assertEquals(activity, FlashpaperMetadataCodec.activityFromWireOrLabel(activity.label))
        }
        // Apple display description for automotive
        assertEquals(CaptureActivity.AUTOMOTIVE, FlashpaperMetadataCodec.activityFromWireOrLabel("In a vehicle"))
        assertNull(FlashpaperMetadataCodec.activityFromWireOrLabel("unknown"))
        assertNull(FlashpaperMetadataCodec.activityFromWireOrLabel(""))
        assertNull(FlashpaperMetadataCodec.activityFromWireOrLabel(null))
    }

    // =========================================================================
    // 2. WeatherArea Coarse ~11 km Grid & Exact GPS Isolation
    // =========================================================================

    @Test
    fun weatherAreaV1GridMatchesAppleGeometryAndValidation() {
        val sfLat = 37.7749
        val sfLon = -122.4194
        val cell = WeatherAreaGrid.cellForCoordinates(sfLat, sfLon)
        assertNotNull(cell)
        assertEquals("v1/1277/455", cell!!.encoded)
        assertEquals(cell.toWeatherArea(), WeatherArea.fromCoordinates(sfLat, sfLon))
        assertTrue(cell.encoded.toByteArray(StandardCharsets.UTF_8).size <= WeatherAreaGrid.MAX_ENCODED_UTF8_BYTES)
        assertEquals(cell, WeatherAreaGrid.decodeV1Cell(cell.encoded))

        // Cell center is offset from exact GPS (> 100 m) yet within ~11 km cell (< 9000 m)
        val distanceMeters = Formatters.haversineMeters(sfLat, sfLon, cell.centerLatitude, cell.centerLongitude)
        assertTrue("Expected > 100m, was $distanceMeters", distanceMeters > 100.0)
        assertTrue("Expected < 9000m, was $distanceMeters", distanceMeters < 9000.0)

        // Exact Apple invalid test vectors
        assertNull(WeatherAreaGrid.decodeV1("v2/0/0"))
        assertNull(WeatherAreaGrid.decodeV1("v1/1800/1"))
        assertNull(WeatherAreaGrid.decodeV1("v1/0/1000"))
        assertNull(WeatherAreaGrid.decodeV1("v1//0"))
        assertNull(WeatherAreaGrid.decodeV1("v1/0/0/0"))
        assertNull(WeatherAreaGrid.decodeV1("v1/1234567890"))
        assertNull(WeatherAreaGrid.decodeV1(""))

        // 15-minute age & accuracy checks matching Apple's WeatherArea(location:now:)
        val nowMs = 1_797_085_413_000L
        assertNotNull(WeatherAreaGrid.cellForLocation(sfLat, sfLon, nowMs - 900_000L, nowMs, 10.0))
        assertNull(WeatherAreaGrid.cellForLocation(sfLat, sfLon, nowMs - 901_000L, nowMs, 10.0))
        assertNull(WeatherAreaGrid.cellForLocation(sfLat, sfLon, nowMs, nowMs, -1.0))
    }

    @Test
    fun weatherAreaNeverLeaksIntoExactGpsCoordinates() {
        val weatherOnly = PlaybackMetadata(
            senderName = "Sam",
            groupName = "Friends",
            capturedAtEpochMs = 1_797_085_413_000L,
            latitude = null,
            longitude = null,
            placeName = null,
            activity = CaptureActivity.WALKING,
            weatherArea = WeatherArea.fromCoordinates(37.7749, -122.4194),
        )

        val encodedJson = FlashpaperMetadataCodec.encodeMetadataJson(weatherOnly)
        val decodedJson = FlashpaperMetadataCodec.decodeMetadataJson(encodedJson)
        assertNotNull(decodedJson)
        assertNotNull(decodedJson!!.weatherArea)
        assertNull(decodedJson.latitude)
        assertNull(decodedJson.longitude)
        assertFalse(decodedJson.hasExactLocation)
        assertNull(decodedJson.placeName)

        // Verify isolation through MP4 uuid round-trip as well
        val mp4File = tempFolder.newFile("weather_only.mp4")
        mp4File.writeBytes(buildMinimalMp4())
        FlashpaperMetadataCodec.writeVideoMetadata(mp4File, weatherOnly)
        val fromMp4 = FlashpaperMetadataCodec.readVideoMetadata(mp4File)
        val sourceWeather = requireNotNull(weatherOnly.weatherArea)
        val normalizedWeather = WeatherAreaGrid.cellForCoordinates(
            sourceWeather.latitudeCell,
            sourceWeather.longitudeCell,
        )!!.toWeatherArea()
        assertEquals(normalizedWeather, fromMp4.weatherArea)
        assertNull(fromMp4.latitude)
        assertNull(fromMp4.longitude)
        assertFalse(fromMp4.hasExactLocation)
    }

    @Test
    fun locationDependentFieldsAreRemovedWithoutDiscardingApprovedWeatherAndMotion() {
        val portrait = Base64.getEncoder().encodeToString(createMinimalJpeg())
        val privateCapture = PlaybackMetadata(
            senderName = "Sender",
            capturedAtEpochMs = 1_797_085_413_000L,
            latitude = null,
            longitude = null,
            placeName = "Private exact address",
            avatarData = portrait,
            activity = CaptureActivity.WALKING,
            weatherArea = WeatherAreaGrid.cellForCoordinates(37.7749, -122.4194)!!.toWeatherArea(),
        )

        val encoded = FlashpaperMetadataCodec.encodeMetadataJson(privateCapture)
        val decoded = FlashpaperMetadataCodec.decodeMetadataJson(encoded)!!
        assertNull(decoded.placeName)
        assertNull(decoded.avatarData)
        assertNull(decoded.latitude)
        assertNull(decoded.longitude)
        assertEquals(CaptureActivity.WALKING, decoded.activity)
        assertEquals(privateCapture.weatherArea, decoded.weatherArea)

        val jpegFile = tempFolder.newFile("location_disabled.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        FlashpaperMetadataCodec.writePhotoMetadata(jpegFile, privateCapture)
        val photo = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)
        assertNull(photo.placeName)
        assertNull(photo.avatarData)
        assertNull(photo.latitude)
        assertNull(photo.longitude)
        assertEquals(CaptureActivity.WALKING, photo.activity)
        assertEquals(privateCapture.weatherArea, photo.weatherArea)
        val comment = ExifInterface(jpegFile).getAttributeBytes(ExifInterface.TAG_USER_COMMENT)!!
            .let(FlashpaperMetadataCodec::decodeExifUserCommentBytes)!!
        val fields = Json.parseToJsonElement(String(Base64.getDecoder().decode(comment), StandardCharsets.UTF_8)) as JsonObject
        assertFalse("address" in fields)
        assertFalse("avatarData" in fields)
        assertTrue("weatherArea" in fields)
    }

    @Test
    fun metadataBoundaryNormalizesWeatherPrecisionToItsWireGridCell() {
        val precise = WeatherArea(latitudeCell = 37.774909123, longitudeCell = -122.41941111)
        val expectedCell = WeatherAreaGrid.cellForCoordinates(precise.latitudeCell, precise.longitudeCell)!!

        val decoded = FlashpaperMetadataCodec.decodeMetadataJson(
            FlashpaperMetadataCodec.encodeMetadataJson(PlaybackMetadata(weatherArea = precise)),
        )

        assertEquals(expectedCell.toWeatherArea(), decoded?.weatherArea)
        assertEquals(expectedCell.encoded, WeatherAreaGrid.encodeV1(decoded!!.weatherArea!!))
    }

    // =========================================================================
    // 3. Dates & ISO-6709 Location Parity
    // =========================================================================

    @Test
    fun exifAndIso8601DateParsingMatchesAppleTestVectors() {
        val refMs = 1_797_056_613_000L // 2026-12-12T06:23:33Z
        val formatted = FlashpaperMetadataCodec.formatExifUtcDate(refMs)
        assertEquals("2026:12:12 06:23:33", formatted)
        val parsed = FlashpaperMetadataCodec.parseExifUtcDate(formatted)
        assertNotNull(parsed)
        assertTrue(abs(parsed!! - refMs) < 1000L)

        val validInputs = listOf(
            "2026-12-12T14:23:33.456Z",
            "2026-12-12T14:23:33Z",
            "2026:12:12 14:23:33",
            "1797085413.456",
        )
        for (input in validInputs) {
            val epochMs = FlashpaperMetadataCodec.parseIso8601OrTimestamp(input)
            assertNotNull("Expected valid timestamp for '$input'", epochMs)
            assertTrue(epochMs!! > 1_700_000_000_000L)
        }

        val invalidInputs = listOf("", "not-a-date", "0", "-100", "NaN")
        for (input in invalidInputs) {
            assertNull("Expected null for '$input'", FlashpaperMetadataCodec.parseIso8601OrTimestamp(input))
        }
    }

    @Test
    fun iso6709LocationFormattingAndParsingMatchesAppleTestVectors() {
        val formatted = FlashpaperMetadataCodec.formatIso6709Location(37.7749, -122.4194, 15.5)
        assertEquals("+37.77490-122.41940+15.50/", formatted)

        val vectors = listOf(
            Triple("+37.77490-122.41940+015.50/", 37.7749, -122.4194),
            Triple("-33.86880+151.20930+005.00/", -33.8688, 151.2093),
            Triple("+37.77490,-122.41940,+15,CRSWGS_84", 37.7749, -122.4194),
        )
        for ((input, expectedLat, expectedLon) in vectors) {
            val parsed = FlashpaperMetadataCodec.parseIso6709Location(input)
            assertNotNull("Failed to parse '$input'", parsed)
            assertEquals(expectedLat, parsed!!.first, 0.001)
            assertEquals(expectedLon, parsed.second, 0.001)
        }
        assertNull(FlashpaperMetadataCodec.parseIso6709Location(""))
        assertNull(FlashpaperMetadataCodec.parseIso6709Location("invalid"))
        assertNull(FlashpaperMetadataCodec.parseIso6709Location("+37.77490-122.41940+015.50"))
        assertNull(FlashpaperMetadataCodec.parseIso6709Location("+37.77490-122.41940+015.50/trailing"))
    }

    // =========================================================================
    // 4. Photo EXIF Write/Read, GPS Redaction, Apple Interop & Legacy Music Strip
    // =========================================================================

    @Test
    fun photoExifRoundTripPreservesMetadataAndOmitsMusicAndRedactsGpsWhenDisabled() {
        val jpegFile = tempFolder.newFile("tap_photo.jpg")
        jpegFile.writeBytes(createMinimalJpeg())

        val captureMs = 1_797_085_413_250L
        val weather = WeatherArea.fromCoordinates(-33.8688, -151.2093)!!
        val normalizedWeather = WeatherAreaGrid.cellForCoordinates(weather.latitudeCell, weather.longitudeCell)!!.toWeatherArea()
        val tagged = PlaybackMetadata(
            senderName = "Joe",
            senderUid = "uid_joe",
            groupId = "grp_crew",
            groupName = "Weekend Crew",
            capturedAtEpochMs = captureMs,
            latitude = -33.8688, // South + West hemisphere parity test
            longitude = -151.2093,
            placeName = "Sydney, NSW",
            activity = CaptureActivity.CYCLING,
            weatherArea = weather,
            musicTitle = "Should Be Omitted On Photos",
            musicArtist = "Artist",
            musicUrl = "spotify:track:123",
            musicProvider = MusicProviderType.SPOTIFY,
        )

        val head = Base64.getEncoder().encodeToString(createMinimalJpeg())
        // Seed camera hardware EXIF tags to verify writePhotoMetadata strips device fingerprinting tags.
        androidx.exifinterface.media.ExifInterface(jpegFile).apply {
            setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MAKE, "Google")
            setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            setAttribute(androidx.exifinterface.media.ExifInterface.TAG_SOFTWARE, "HDR+ 1.0")
            saveAttributes()
        }
        FlashpaperMetadataCodec.writePhotoMetadata(jpegFile, tagged.copy(avatarData = head))
        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)

        val strippedExif = androidx.exifinterface.media.ExifInterface(jpegFile)
        assertNull(strippedExif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_MAKE))
        assertNull(strippedExif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_MODEL))
        assertNull(strippedExif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_SOFTWARE))

        assertEquals("Joe", parsed.senderName)
        assertEquals(head, parsed.avatarData)
        // Never embed internal Firebase UIDs or group UUIDs inside photo EXIF bytes.
        assertNull(parsed.senderUid)
        assertNull(parsed.groupId)
        assertEquals("Weekend Crew", parsed.groupName)
        assertEquals("Sydney, NSW", parsed.placeName)
        assertEquals(CaptureActivity.CYCLING, parsed.activity)
        assertEquals(normalizedWeather, parsed.weatherArea)
        assertEquals(captureMs, parsed.capturedAtEpochMs)
        assertNotNull(parsed.latitude)
        assertNotNull(parsed.longitude)
        assertEquals(-33.8688, parsed.latitude!!, 0.0005)
        assertEquals(-151.2093, parsed.longitude!!, 0.0005)
        // Photos MUST omit music
        assertNull(parsed.musicTitle)
        assertNull(parsed.musicArtist)
        assertNull(parsed.musicUrl)
        assertNull(parsed.musicProvider)

        // Re-sending the same JPEG to a group with location OFF must erase source EXIF GPS
        val weatherOnlyResend = PlaybackMetadata(
            senderName = "Joe",
            groupName = "Weather Only Group",
            capturedAtEpochMs = captureMs,
            latitude = null,
            longitude = null,
            placeName = null,
            activity = CaptureActivity.WALKING,
            weatherArea = weather,
        )
        FlashpaperMetadataCodec.writePhotoMetadata(jpegFile, weatherOnlyResend.copy(avatarData = head))
        val redacted = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)
        assertNull(redacted.avatarData)
        assertEquals("Weather Only Group", redacted.groupName)
        assertEquals(CaptureActivity.WALKING, redacted.activity)
        assertEquals(normalizedWeather, redacted.weatherArea)
        assertNull(redacted.latitude)
        assertNull(redacted.longitude)
        assertFalse(redacted.hasExactLocation)
        assertNull(redacted.placeName)
    }

    @Test
    fun photoExifReadsAppleIosExifPropertiesAndAsciiPrefix() {
        val jpegFile = tempFolder.newFile("apple_photo.jpg")
        jpegFile.writeBytes(createMinimalJpeg())

        val sfCell = WeatherAreaGrid.cellForCoordinates(37.7749, -122.4194)!!
        val appleJson = """{"address":"San Francisco","group":"Friends","author":"Taylor","timestamp":1797085413.25,"activity":"automotive","weatherArea":"${sfCell.encoded}"}"""
        val appleBase64 = Base64.getEncoder().encodeToString(appleJson.toByteArray(StandardCharsets.UTF_8))

        val exif = ExifInterface(jpegFile)
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, appleBase64)
        exif.saveAttributes()

        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)
        assertEquals("Friends", parsed.groupName)
        assertEquals("Taylor", parsed.senderName)
        assertEquals("San Francisco", parsed.placeName)
        assertEquals(CaptureActivity.AUTOMOTIVE, parsed.activity)
        assertEquals(sfCell.toWeatherArea(), parsed.weatherArea)
        assertEquals(1_797_085_413_250L, parsed.capturedAtEpochMs)
        assertNull(parsed.latitude)
        assertNull(parsed.longitude)

        // Also verify EXIF 8-byte ASCII\0\0\0 prefix stripping helper directly
        val prefixed = byteArrayOf(0x41, 0x53, 0x43, 0x49, 0x49, 0x00, 0x00, 0x00) +
            appleBase64.toByteArray(StandardCharsets.UTF_8) +
            byteArrayOf(0x00)
        assertEquals(appleBase64, FlashpaperMetadataCodec.decodeExifUserCommentBytes(prefixed))
    }

    @Test
    fun photoExifRoundTripPreservesInternationalCommentText() {
        val jpegFile = tempFolder.newFile("international_photo.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        val original = PlaybackMetadata(
            senderName = "Zoë 李 🌍",
            groupName = "Famille 東京",
            capturedAtEpochMs = 1_797_085_413_250L,
            latitude = -23.5505,
            longitude = -46.6333,
            placeName = "São Paulo, Brasil 🇧🇷",
            activity = CaptureActivity.WALKING,
        )

        FlashpaperMetadataCodec.writePhotoMetadata(jpegFile, original)
        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)
        assertEquals(original.senderName, parsed.senderName)
        assertEquals(original.groupName, parsed.groupName)
        assertEquals(original.placeName, parsed.placeName)
        assertEquals(original.capturedAtEpochMs, parsed.capturedAtEpochMs)

        val comment = ExifInterface(jpegFile).getAttributeBytes(ExifInterface.TAG_USER_COMMENT)!!
            .let(FlashpaperMetadataCodec::decodeExifUserCommentBytes)!!
        val fields = Json.parseToJsonElement(String(Base64.getDecoder().decode(comment), StandardCharsets.UTF_8)) as JsonObject
        assertEquals(original.senderName, (fields["author"] as JsonPrimitive).content)
        assertEquals(original.groupName, (fields["group"] as JsonPrimitive).content)
        assertEquals(original.placeName, (fields["address"] as JsonPrimitive).content)
    }

    @Test
    fun unicodePhotoCommentsDecodeUtf16InBothByteOrders() {
        val json = """{"author":"Zoë 🌍","group":"友達"}"""
        val prefix = "UNICODE\u0000".toByteArray(StandardCharsets.US_ASCII)

        val bigEndian = prefix + json.toByteArray(StandardCharsets.UTF_16BE)
        val littleEndian = prefix + json.toByteArray(StandardCharsets.UTF_16LE)
        val bomBigEndian = prefix + byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + json.toByteArray(StandardCharsets.UTF_16BE)
        val bomLittleEndian = prefix + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + json.toByteArray(StandardCharsets.UTF_16LE)

        assertEquals(json, FlashpaperMetadataCodec.decodeExifUserCommentBytes(bigEndian))
        assertEquals(json, FlashpaperMetadataCodec.decodeExifUserCommentBytes(littleEndian))
        assertEquals(json, FlashpaperMetadataCodec.decodeExifUserCommentBytes(bomBigEndian))
        assertEquals(json, FlashpaperMetadataCodec.decodeExifUserCommentBytes(bomLittleEndian))
    }

    @Test
    fun stripLegacyPhotoMusicRemovesOnlyLegacySongKeysWithoutRecompressingScanData() {
        val jpegFile = tempFolder.newFile("legacy_music_photo.jpg")
        jpegFile.writeBytes(createMinimalJpeg())

        val legacyJson = """{"group":"Weekend","author":"Jane","address":"Austin","songTitle":"Title","songArtist":"Artist","songId":"12345","songCoverArt":"Y292ZXI="}"""
        val legacyBase64 = Base64.getEncoder().encodeToString(legacyJson.toByteArray(StandardCharsets.UTF_8))
        ExifInterface(jpegFile).apply {
            setAttribute(ExifInterface.TAG_USER_COMMENT, legacyBase64)
            saveAttributes()
        }
        val originalBytes = jpegFile.readBytes()

        // Reader ignores legacy song fields on photos
        val readBefore = FlashpaperMetadataCodec.readPhotoMetadata(originalBytes)
        assertEquals("Weekend", readBefore.groupName)
        assertEquals("Jane", readBefore.senderName)
        assertNull(readBefore.musicTitle)
        assertNull(readBefore.musicArtist)

        // Strip removes ONLY the 4 song keys and leaves JPEG SOS..EOI scan bytes untouched
        val strippedBytes = FlashpaperMetadataCodec.stripLegacyPhotoMusic(originalBytes)
        assertArrayEquals(
            extractJpegScanSection(originalBytes),
            extractJpegScanSection(strippedBytes),
        )

        val strippedFile = tempFolder.newFile("stripped_photo.jpg").apply { writeBytes(strippedBytes) }
        val strippedExif = ExifInterface(strippedFile)
        val commentAfter = strippedExif.getAttributeBytes(ExifInterface.TAG_USER_COMMENT)
            ?.let(FlashpaperMetadataCodec::decodeExifUserCommentBytes)
            ?: strippedExif.getAttribute(ExifInterface.TAG_USER_COMMENT)!!
        val decodedJson = String(Base64.getDecoder().decode(commentAfter), StandardCharsets.UTF_8)
        val obj = Json.parseToJsonElement(decodedJson) as JsonObject
        assertEquals("Weekend", (obj["group"] as JsonPrimitive).content)
        assertEquals("Jane", (obj["author"] as JsonPrimitive).content)
        assertEquals("Austin", (obj["address"] as JsonPrimitive).content)
        assertFalse("songTitle" in obj)
        assertFalse("songArtist" in obj)
        assertFalse("songId" in obj)
        assertFalse("songCoverArt" in obj)

        // Running stripLegacyPhotoMusic again on already-clean bytes is a byte-identical no-op
        val secondPass = FlashpaperMetadataCodec.stripLegacyPhotoMusic(strippedBytes)
        assertArrayEquals(strippedBytes, secondPass)
    }

    @Test
    fun pngExportRemovesLegacyMusicAndDeviceMetadataWithoutChangingFormat() {
        val pngFile = tempFolder.newFile("legacy.png")
        pngFile.writeBytes(GroupIconCodec.createMinimalSolidPng(4, 4, 0xFF123456.toInt()))
        val legacyJson = """{"group":"Weekend","songTitle":"Title","musicArtist":"Artist"}"""
        val legacyComment = Base64.getEncoder().encodeToString(legacyJson.toByteArray(StandardCharsets.UTF_8))
        ExifInterface(pngFile).apply {
            setAttribute(ExifInterface.TAG_USER_COMMENT, legacyComment)
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            saveAttributes()
        }
        val original = pngFile.readBytes()

        fun commentObject(file: File): JsonObject {
            val exif = ExifInterface(file)
            val comment = exif.getAttributeBytes(ExifInterface.TAG_USER_COMMENT)
                ?.let(FlashpaperMetadataCodec::decodeExifUserCommentBytes)
                ?: exif.getAttribute(ExifInterface.TAG_USER_COMMENT)!!
            return Json.parseToJsonElement(String(Base64.getDecoder().decode(comment), StandardCharsets.UTF_8)) as JsonObject
        }

        val musicCleaned = tempFolder.newFile("music_cleaned.png").apply {
            writeBytes(FlashpaperMetadataCodec.stripLegacyPhotoMusic(original))
        }
        val musicObject = commentObject(musicCleaned)
        assertFalse("songTitle" in musicObject)
        assertFalse("musicArtist" in musicObject)
        assertEquals("Weekend", (musicObject["group"] as JsonPrimitive).content)
        assertEquals("Google", ExifInterface(musicCleaned).getAttribute(ExifInterface.TAG_MAKE))

        val fullyCleaned = tempFolder.newFile("fully_cleaned.png").apply {
            writeBytes(FlashpaperMetadataCodec.stripPhotoMetadataForExport(original))
        }
        val exportExif = ExifInterface(fullyCleaned)
        assertNull(exportExif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(exportExif.getAttribute(ExifInterface.TAG_MODEL))
        assertFalse("songTitle" in commentObject(fullyCleaned))
        assertTrue(GroupIconCodec.validatePngChunks(fullyCleaned.readBytes()))
    }

    @Test
    fun jpegExportRemovesLegacyMusicAndDeviceMetadataWithoutRecompressingScanData() {
        val jpegFile = tempFolder.newFile("device_tagged.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        val legacyJson = """{"group":"Weekend","author":"Jane","songTitle":"Title","songArtist":"Artist"}"""
        ExifInterface(jpegFile).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            setAttribute(ExifInterface.TAG_SOFTWARE, "HDR+ 1.0.123")
            setAttribute(ExifInterface.TAG_LENS_MAKE, "Google")
            setAttribute(ExifInterface.TAG_LENS_MODEL, "Pixel 9 Pro back camera")
            setAttribute(ExifInterface.TAG_BODY_SERIAL_NUMBER, "SN-123456")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:01 10:00:00")
            setAttribute(ExifInterface.TAG_USER_COMMENT, legacyJson)
            saveAttributes()
        }
        val original = jpegFile.readBytes()

        val exported = FlashpaperMetadataCodec.stripPhotoMetadataForExport(original)
        assertEquals(0xFF.toByte(), exported[0])
        assertEquals(0xD8.toByte(), exported[1])
        assertArrayEquals(extractJpegScanSection(original), extractJpegScanSection(exported))

        val exportedFile = tempFolder.newFile("device_tagged_exported.jpg").apply { writeBytes(exported) }
        val exif = ExifInterface(exportedFile)
        for (tag in listOf(
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_LENS_MAKE,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_BODY_SERIAL_NUMBER,
        )) {
            assertNull(tag, exif.getAttribute(tag))
        }
        assertEquals("2026:12:01 10:00:00", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        val comment = exif.getAttributeBytes(ExifInterface.TAG_USER_COMMENT)
            ?.let(FlashpaperMetadataCodec::decodeExifUserCommentBytes)
            ?: exif.getAttribute(ExifInterface.TAG_USER_COMMENT)!!
        val obj = Json.parseToJsonElement(comment) as JsonObject
        assertEquals("Weekend", (obj["group"] as JsonPrimitive).content)
        assertEquals("Jane", (obj["author"] as JsonPrimitive).content)
        assertFalse("songTitle" in obj)
        assertFalse("songArtist" in obj)
        for (secret in listOf("Pixel 9 Pro", "HDR+", "SN-123456", "songTitle")) {
            assertFalse(secret, String(exported, Charsets.ISO_8859_1).contains(secret))
        }

        // Music-only stripping keeps device tags; export stripping is idempotent.
        val musicOnlyFile = tempFolder.newFile("device_tagged_music_only.jpg").apply {
            writeBytes(FlashpaperMetadataCodec.stripLegacyPhotoMusic(original))
        }
        assertEquals("Pixel 9 Pro", ExifInterface(musicOnlyFile).getAttribute(ExifInterface.TAG_MODEL))
        assertArrayEquals(exported, FlashpaperMetadataCodec.stripPhotoMetadataForExport(exported))
    }

    @Test
    fun heicExportRemovesLegacyMusicAndDeviceMetadataInPlace() {
        val legacyJson = """{"group":"Weekend","author":"Joe","songTitle":"Title","musicArtist":"Artist"}"""
        val original = buildMinimalHeic(
            make = "Apple",
            model = "iPhone 15 Pro",
            lensModel = "iPhone 15 Pro back triple camera",
            userComment = "ASCII\u0000\u0000\u0000$legacyJson".toByteArray(StandardCharsets.UTF_8),
        )

        // AndroidX ExifInterface cannot save HEIF, so this used to throw and fail the export.
        val exported = FlashpaperMetadataCodec.stripPhotoMetadataForExport(original)
        assertEquals(original.size, exported.size)
        assertEquals("ftyp", String(exported, 4, 4, StandardCharsets.US_ASCII))
        assertArrayEquals(HEIC_IMAGE_DATA, exported.copyOfRange(exported.size - HEIC_IMAGE_DATA.size, exported.size))
        val exportedTiff = heicTiffTags(exported)
        assertFalse(0x010F in exportedTiff) // Make
        assertFalse(0x0110 in exportedTiff) // Model
        assertFalse(0xA434 in exportedTiff) // LensModel
        assertEquals("2026:12:01 10:00:00", exportedTiff[0x9003]?.trimEnd('\u0000'))
        val exportedComment = Json.parseToJsonElement(
            FlashpaperMetadataCodec.decodeExifUserCommentBytes(exportedTiff.getValue(0x9286).toByteArray(Charsets.ISO_8859_1))!!,
        ) as JsonObject
        assertEquals("Weekend", (exportedComment["group"] as JsonPrimitive).content)
        assertEquals("Joe", (exportedComment["author"] as JsonPrimitive).content)
        assertFalse("songTitle" in exportedComment)
        assertFalse("musicArtist" in exportedComment)
        for (secret in listOf("Apple", "iPhone", "songTitle", "Artist")) {
            assertFalse(secret, String(exported, Charsets.ISO_8859_1).contains(secret))
        }

        // Music-only stripping keeps device tags; an already-clean file is returned unchanged.
        val musicOnly = FlashpaperMetadataCodec.stripLegacyPhotoMusic(original)
        val musicOnlyTiff = heicTiffTags(musicOnly)
        assertEquals("Apple", musicOnlyTiff[0x010F]?.trimEnd('\u0000'))
        assertFalse(musicOnlyTiff.getValue(0x9286).contains("songTitle"))
        assertArrayEquals(exported, FlashpaperMetadataCodec.stripPhotoMetadataForExport(exported))

        // Base64 and UTF-16 comments keep their encoding after cleaning.
        val base64 = Base64.getEncoder().encodeToString(legacyJson.toByteArray(StandardCharsets.UTF_8))
        val unicode = byteArrayOf(0x55, 0x4E, 0x49, 0x43, 0x4F, 0x44, 0x45, 0x00) +
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + legacyJson.toByteArray(StandardCharsets.UTF_16BE)
        for (comment in listOf("ASCII\u0000\u0000\u0000$base64".toByteArray(StandardCharsets.UTF_8), unicode)) {
            val cleaned = FlashpaperMetadataCodec.stripLegacyPhotoMusic(buildMinimalHeic("Apple", "iPhone", "Lens", comment))
            val decoded = FlashpaperMetadataCodec.decodeExifUserCommentBytes(
                heicTiffTags(cleaned).getValue(0x9286).toByteArray(Charsets.ISO_8859_1),
            )!!
            val text = if (decoded.startsWith("{")) decoded else String(Base64.getDecoder().decode(decoded), StandardCharsets.UTF_8)
            val obj = Json.parseToJsonElement(text) as JsonObject
            assertEquals("Weekend", (obj["group"] as JsonPrimitive).content)
            assertFalse("songTitle" in obj)
        }

        // A HEIF without an Exif item has nothing to strip and is returned as-is.
        val noExif = buildIsoBox("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray()) +
            buildIsoBox("mdat", HEIC_IMAGE_DATA)
        assertArrayEquals(noExif, FlashpaperMetadataCodec.stripPhotoMetadataForExport(noExif))
    }

    // =========================================================================
    // 5. MP4 Container UUID Atom & QuickTime/ISO Atom Codec
    // =========================================================================

    @Test
    fun mp4UuidAtomAppendReadAndReplacePreservesMoovAndMdat() {
        val baseMp4 = buildMinimalMp4()
        val mp4File = tempFolder.newFile("flash_video.mp4")
        mp4File.writeBytes(baseMp4)

        val meta1 = PlaybackMetadata(
            avatarData = Base64.getEncoder().encodeToString(createMinimalJpeg()),
            senderName = "Alice",
            senderUid = "uid_alice",
            groupId = "grp_trip",
            groupName = "Road Trip",
            capturedAtEpochMs = 1_797_085_413_000L,
            latitude = 37.7749,
            longitude = -122.4194,
            placeName = "San Francisco, CA",
            activity = CaptureActivity.RUNNING,
            weatherArea = WeatherArea(37.8, -122.4),
            musicTitle = "Midnight City",
            musicArtist = "M83",
            musicUrl = "spotify:track:12345",
            musicArtworkUrl = "https://example.com/m83.jpg",
            musicProvider = MusicProviderType.SPOTIFY,
        )

        FlashpaperMetadataCodec.writeVideoMetadata(mp4File, meta1)
        val writtenBytes = mp4File.readBytes()

        // Original ftyp + moov + mdat prefix must remain 100% byte-identical
        assertArrayEquals(baseMp4, writtenBytes.copyOfRange(0, baseMp4.size))

        // Verify valid ISO-BMFF uuid box structure at appended offset
        val boxOffset = baseMp4.size
        val boxSize = ByteBuffer.wrap(writtenBytes, boxOffset, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(writtenBytes.size - boxOffset, boxSize)
        assertEquals("uuid", String(writtenBytes, boxOffset + 4, 4, StandardCharsets.ISO_8859_1))
        assertArrayEquals(
            FlashpaperMetadataCodec.FLASHPAPER_META_UUID,
            writtenBytes.copyOfRange(boxOffset + 8, boxOffset + 24),
        )

        val read1 = FlashpaperMetadataCodec.readVideoMetadata(mp4File)
        assertEquals(meta1.avatarData, read1.avatarData)
        val sourceWeather = requireNotNull(meta1.weatherArea)
        val normalizedWeather = WeatherAreaGrid.cellForCoordinates(
            sourceWeather.latitudeCell,
            sourceWeather.longitudeCell,
        )!!.toWeatherArea()
        assertEquals(meta1.copy(senderUid = null, groupId = null, weatherArea = normalizedWeather), read1)
        assertEquals(read1, FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(mp4File))
        assertNull(FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(tempFolder.newFile("bare.mp4").apply { writeBytes(baseMp4) }))

        // Updating metadata replaces trailing uuid cleanly and erases exact GPS when turned off
        val meta2 = meta1.copy(
            latitude = null,
            longitude = null,
            placeName = null,
            groupName = "Private Crew",
        )
        FlashpaperMetadataCodec.writeVideoMetadata(mp4File, meta2)
        val read2 = FlashpaperMetadataCodec.readVideoMetadata(mp4File)
        assertEquals("Private Crew", read2.groupName)
        assertEquals(normalizedWeather, read2.weatherArea)
        assertNull(read2.latitude)
        assertNull(read2.longitude)
        assertFalse(read2.hasExactLocation)
        assertEquals("Midnight City", read2.musicTitle)
        // Ensure file did not grow by duplicating old uuid box
        assertTrue(mp4File.length() < writtenBytes.size + 32L)
    }

    @Test
    fun mp4NonTrailingUuidBoxIsNeutralizedAsFreeWithoutShiftingMdat() {
        val ftyp = buildIsoBox("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(StandardCharsets.ISO_8859_1))
        val oldMeta = PlaybackMetadata(
            senderName = "Old",
            latitude = 37.7749,
            longitude = -122.4194,
            capturedAtEpochMs = 1_700_000_000_000L,
        )
        val embeddedOldUuid = FlashpaperMetadataCodec.buildFlashpaperUuidBox(oldMeta)
        val mdatPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val mdat = buildIsoBox("mdat", mdatPayload)

        val originalMdatOffset = ftyp.size + embeddedOldUuid.size
        val fileBytes = ftyp + embeddedOldUuid + mdat
        val mp4File = tempFolder.newFile("non_trailing.mp4").apply { writeBytes(fileBytes) }

        val newMeta = PlaybackMetadata(
            senderName = "New",
            groupName = "Clean Group",
            capturedAtEpochMs = 1_797_085_413_000L,
            latitude = null,
            longitude = null,
        )
        FlashpaperMetadataCodec.writeVideoMetadata(mp4File, newMeta)
        val updatedBytes = mp4File.readBytes()

        // Old uuid box became a zeroed "free" box of exact same size; mdat stayed at exact same offset!
        assertEquals("free", String(updatedBytes, ftyp.size + 4, 4, StandardCharsets.ISO_8859_1))
        assertEquals("mdat", String(updatedBytes, originalMdatOffset + 4, 4, StandardCharsets.ISO_8859_1))
        assertArrayEquals(mdat, updatedBytes.copyOfRange(originalMdatOffset, originalMdatOffset + mdat.size))

        val parsed = FlashpaperMetadataCodec.readVideoMetadata(mp4File)
        assertEquals("New", parsed.senderName)
        assertEquals("Clean Group", parsed.groupName)
        assertNull(parsed.latitude)
        assertNull(parsed.longitude)
    }

    @Test
    fun mp4OpenEndedZeroSizeMdatIsFinalizedBeforeAppendingUuid() {
        val ftyp = buildIsoBox("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(StandardCharsets.ISO_8859_1))
        val openMdat = byteArrayOf(0, 0, 0, 0, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 1, 2, 3, 4)
        val mp4File = tempFolder.newFile("open_mdat.mp4").apply { writeBytes(ftyp + openMdat) }

        val meta = PlaybackMetadata(
            senderName = "ZeroSizeTest",
            groupName = "Cinema",
            capturedAtEpochMs = 1_797_085_413_000L,
        )
        FlashpaperMetadataCodec.writeVideoMetadata(mp4File, meta)

        val parsed = FlashpaperMetadataCodec.readVideoMetadata(mp4File)
        assertEquals("ZeroSizeTest", parsed.senderName)
        assertEquals("Cinema", parsed.groupName)
    }

    @Test
    fun mp4ReadsQuickTimeUdtaAndAppleMdtaAtomsAndNeverResurrectsStaleGps() {
        // 1) QuickTime moov -> udta with ©nam, ©ART, ©alb, ©day, ©xyz, ©inf
        val udtaChildren = buildQuickTimeTextAtom("\u00A9nam", "Sunset Drive") +
            buildQuickTimeTextAtom("\u00A9ART", "Maya") +
            buildQuickTimeTextAtom("\u00A9alb", "Beach Trip") +
            buildQuickTimeTextAtom("\u00A9day", "2026-12-12T14:23:33.000Z") +
            buildQuickTimeTextAtom("\u00A9xyz", "+37.77490-122.41940+010.00/") +
            buildQuickTimeTextAtom("\u00A9inf", "Santa Cruz, CA")
        val moovWithUdta = buildIsoBox("moov", buildIsoBox("udta", udtaChildren))
        val qtMp4 = buildIsoBox("ftyp", "qt  \u0000\u0000\u0000\u0000qt  ".toByteArray(StandardCharsets.ISO_8859_1)) + moovWithUdta

        val parsedQt = FlashpaperMetadataCodec.readVideoMetadata(qtMp4)
        assertEquals("Sunset Drive", parsedQt.musicTitle)
        assertEquals("Maya", parsedQt.senderName)
        assertNull(parsedQt.musicArtist)
        assertEquals("Beach Trip", parsedQt.groupName)
        assertEquals("Santa Cruz, CA", parsedQt.placeName)
        assertEquals(37.7749, parsedQt.latitude!!, 0.0001)
        assertEquals(-122.4194, parsedQt.longitude!!, 0.0001)
        assertTrue(parsedQt.capturedAtEpochMs > 1_700_000_000_000L)

        // When Flashpaper writes a location-disabled uuid envelope onto that video, stale ©xyz MUST NOT leak!
        val redactedBytes = FlashpaperMetadataCodec.writeVideoMetadataToBytes(
            qtMp4,
            PlaybackMetadata(
                senderName = "Maya",
                groupName = "No Pin Group",
                capturedAtEpochMs = 1_797_085_413_000L,
                latitude = null,
                longitude = null,
                weatherArea = WeatherArea(37.8, -122.4),
            ),
        )
        val parsedRedacted = FlashpaperMetadataCodec.readVideoMetadata(redactedBytes)
        assertEquals("No Pin Group", parsedRedacted.groupName)
        assertEquals(WeatherAreaGrid.cellForCoordinates(37.8, -122.4)!!.toWeatherArea(), parsedRedacted.weatherArea)
        assertNull(parsedRedacted.latitude)
        assertNull(parsedRedacted.longitude)
        assertFalse(parsedRedacted.hasExactLocation)

        // 2) Apple QuickTime moov -> meta -> keys + ilst (mdta/* including flashpaper activity & weather)
        val sfCell = WeatherAreaGrid.cellForCoordinates(37.7749, -122.4194)!!
        val mdtaEntries = listOf(
            "com.apple.quicktime.album" to "Ski Crew",
            "com.apple.quicktime.artist" to "Liam",
            "com.apple.quicktime.artwork" to "sample-portrait",
            "com.apple.quicktime.creationdate" to "2026-12-12T18:00:00.000Z",
            "com.apple.quicktime.location.ISO6709" to "+39.19110-106.81750+2438.00/",
            "com.apple.quicktime.description" to "Aspen, CO",
            "com.apple.quicktime.content.identifier" to "spotify:track:7xGfFoTpQ2E7fRF5lN10tr",
            "com.joeblau.flashpaper.activity" to "running",
            "com.joeblau.flashpaper.weather" to sfCell.encoded,
        )
        val appleMov = buildIsoBox("ftyp", "qt  \u0000\u0000\u0000\u0000qt  ".toByteArray(StandardCharsets.ISO_8859_1)) +
            buildIsoBox("moov", buildQuickTimeMdtaMetaBox(mdtaEntries))

        val parsedAppleMov = FlashpaperMetadataCodec.readVideoMetadata(appleMov)
        assertEquals("Ski Crew", parsedAppleMov.groupName)
        assertEquals("Liam", parsedAppleMov.senderName)
        assertEquals(Base64.getEncoder().encodeToString("sample-portrait".toByteArray()), parsedAppleMov.avatarData)
        assertEquals("Aspen, CO", parsedAppleMov.placeName)
        assertEquals(CaptureActivity.RUNNING, parsedAppleMov.activity)
        assertEquals(sfCell.toWeatherArea(), parsedAppleMov.weatherArea)
        assertEquals(39.1911, parsedAppleMov.latitude!!, 0.0001)
        assertEquals(-106.8175, parsedAppleMov.longitude!!, 0.0001)
        assertEquals("spotify:track:7xGfFoTpQ2E7fRF5lN10tr", parsedAppleMov.musicUrl)
        assertEquals(MusicProviderType.SPOTIFY, parsedAppleMov.musicProvider)
    }

    @Test
    fun quickTimeSongArtistDoesNotBecomeSenderIdentity() {
        fun itunesTextAtom(type: String, text: String): ByteArray {
            val textBytes = text.toByteArray(StandardCharsets.UTF_8)
            val body = ByteBuffer.allocate(8 + textBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(1)
                putInt(0)
                put(textBytes)
            }.array()
            return buildIsoBox(type, buildIsoBox("data", body))
        }
        val items = itunesTextAtom("\u00A9nam", "Song by Another Artist") +
            itunesTextAtom("\u00A9ART", "Actual Song Artist")
        val meta = buildIsoBox("meta", ByteArray(4) + buildIsoBox("ilst", items))
        val movie = buildIsoBox("ftyp", "qt  \u0000\u0000\u0000\u0000qt  ".toByteArray(StandardCharsets.ISO_8859_1)) +
            buildIsoBox("moov", buildIsoBox("udta", meta))

        val parsed = FlashpaperMetadataCodec.readVideoMetadata(movie)
        assertEquals("Song by Another Artist", parsed.musicTitle)
        assertEquals("Actual Song Artist", parsed.musicArtist)
        assertNull(parsed.senderName)
    }

    @Test
    fun photoMetadataRejectsQuotedNumericRepresentations() {
        val jpegFile = tempFolder.newFile("quoted_numbers.jpg")
        jpegFile.writeBytes(createMinimalJpeg())
        val rawJson = """{"author":"Valid Name","timestamp":"1797085413.25","capturedAtEpochMs":"1797085413250","weatherLatitudeCell":"37.8","weatherLongitudeCell":"-122.4","weatherArea":42}"""
        val encoded = Base64.getEncoder().encodeToString(rawJson.toByteArray(StandardCharsets.UTF_8))
        ExifInterface(jpegFile).apply {
            setAttribute(ExifInterface.TAG_USER_COMMENT, encoded)
            saveAttributes()
        }

        val parsed = FlashpaperMetadataCodec.readPhotoMetadata(jpegFile)

        assertEquals("Valid Name", parsed.senderName)
        assertNull(parsed.weatherArea)
        assertTrue(parsed.capturedAtEpochMs != 1_797_085_413_250L)
    }

    @Test
    fun videoAppEnvelopeRejectsQuotedNumericRepresentations() {
        val ftyp = buildIsoBox("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(StandardCharsets.ISO_8859_1))
        fun envelope(rawJson: String): ByteArray =
            buildIsoBox("uuid", FlashpaperMetadataCodec.FLASHPAPER_META_UUID + rawJson.toByteArray(StandardCharsets.UTF_8))
        val fallback = 123_456L
        val quotedPayloads = listOf(
            """{"senderName":"Quoted","capturedAtEpochMs":"1797085413250"}""",
            """{"senderName":"Quoted","latitude":"37.7","longitude":"-122.4"}""",
            """{"senderName":"Quoted","weatherArea":{"latitudeCell":"37.8","longitudeCell":"-122.4"}}""",
        )
        for (rawJson in quotedPayloads) {
            assertNull(rawJson, FlashpaperMetadataCodec.decodeEmbeddedJson(rawJson))
            val movie = ftyp + envelope(rawJson)
            val parsed = FlashpaperMetadataCodec.readVideoMetadata(movie, fallbackCapturedAtEpochMs = fallback)
            assertNull(rawJson, parsed.senderName)
            assertEquals(rawJson, fallback, parsed.capturedAtEpochMs)
            assertNull(rawJson, parsed.latitude)
            assertNull(rawJson, parsed.longitude)
            assertNull(rawJson, parsed.weatherArea)
            val file = tempFolder.newFile("quoted_${quotedPayloads.indexOf(rawJson)}.mp4").apply { writeBytes(movie) }
            assertNull(rawJson, FlashpaperMetadataCodec.readEmbeddedVideoMetadataOrNull(file))
        }

        val numeric = """{"senderName":"Numeric","capturedAtEpochMs":1797085413250,"latitude":37.7,"longitude":-122.4,"weatherArea":{"latitudeCell":37.8,"longitudeCell":-122.4}}"""
        val parsed = FlashpaperMetadataCodec.readVideoMetadata(ftyp + envelope(numeric), fallbackCapturedAtEpochMs = fallback)
        assertEquals("Numeric", parsed.senderName)
        assertEquals(1_797_085_413_250L, parsed.capturedAtEpochMs)
        assertEquals(37.7, parsed.latitude!!, 0.0001)
        assertEquals(-122.4, parsed.longitude!!, 0.0001)
    }

    @Test
    fun unicodePhotoCommentsWithByteOrderMarkRejectOddLengths() {
        val prefix = "UNICODE\u0000".toByteArray(StandardCharsets.US_ASCII)
        val body = """{"author":"A"}""".toByteArray(StandardCharsets.UTF_16BE)
        val bomBigEndian = prefix + byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + body + byteArrayOf(0x41)
        val bomLittleEndian = prefix + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            """{"author":"A"}""".toByteArray(StandardCharsets.UTF_16LE) + byteArrayOf(0x41)

        assertNull(FlashpaperMetadataCodec.decodeExifUserCommentBytes(bomBigEndian))
        assertNull(FlashpaperMetadataCodec.decodeExifUserCommentBytes(bomLittleEndian))
    }

    @Test
    fun movieMetadataTraversalStopsAtSharedBoxBudget() {
        val bytes = ByteArrayOutputStream()
        repeat(FlashpaperMetadataCodec.MAX_SCANNED_BOXES_PER_READ) {
            bytes.write(buildIsoBox("free", ByteArray(0)))
        }
        bytes.write(
            FlashpaperMetadataCodec.buildFlashpaperUuidBox(
                PlaybackMetadata(senderName = "Beyond budget", capturedAtEpochMs = 1_700_000_000_000L),
            ),
        )

        val parsed = FlashpaperMetadataCodec.readVideoMetadata(
            bytes.toByteArray(),
            fallbackCapturedAtEpochMs = 123_456L,
        )

        assertNull(parsed.senderName)
        assertEquals(123_456L, parsed.capturedAtEpochMs)
    }

    @Test
    fun appEnvelopeAndQuickTimeContainerHaveDeterministicPrecedence() {
        val udta = buildQuickTimeTextAtom("©nam", "Container Song") +
            buildQuickTimeTextAtom("©ART", "Container Author") +
            buildQuickTimeTextAtom("©alb", "Container Group") +
            buildQuickTimeTextAtom("©day", "2026-12-12T14:23:33.000Z") +
            buildQuickTimeTextAtom("©xyz", "+37.77490-122.41940+010.00/")
        val movie = buildIsoBox("moov", buildIsoBox("udta", udta))
        val mergedBytes = FlashpaperMetadataCodec.writeVideoMetadataToBytes(
            movie,
            PlaybackMetadata(capturedAtEpochMs = 0L),
        )

        val parsed = FlashpaperMetadataCodec.readVideoMetadata(mergedBytes, fallbackCapturedAtEpochMs = 42L)
        assertEquals("Container Song", parsed.musicTitle)
        assertEquals("Container Author", parsed.senderName)
        assertEquals("Container Group", parsed.groupName)
        assertTrue(parsed.capturedAtEpochMs > 1_700_000_000_000L)
        assertNull(parsed.latitude)
        assertNull(parsed.longitude)

        // When both carry a value, the app envelope wins for every text field and the date.
        val envelopeCapturedAt = 1_600_000_000_000L
        val conflicting = FlashpaperMetadataCodec.writeVideoMetadataToBytes(
            movie,
            PlaybackMetadata(
                senderName = "App Author",
                groupName = "App Group",
                musicTitle = "App Song",
                musicArtist = "App Artist",
                capturedAtEpochMs = envelopeCapturedAt,
            ),
        )
        val appWins = FlashpaperMetadataCodec.readVideoMetadata(conflicting, fallbackCapturedAtEpochMs = 42L)
        assertEquals("App Author", appWins.senderName)
        assertEquals("App Group", appWins.groupName)
        assertEquals("App Song", appWins.musicTitle)
        assertEquals("App Artist", appWins.musicArtist)
        assertEquals(envelopeCapturedAt, appWins.capturedAtEpochMs)
        assertNull(appWins.latitude)
    }

    @Test
    fun oversizedQuickTimeKeyEntriesAreRejectedWithoutLosingAppMetadata() {
        // 0x7FFFFFF0 is positive as an Int, so `pos + keySize` used to overflow past the
        // bounds check and String(...) threw, discarding the app envelope. 0xFFFFFFFF covers
        // the unsigned case where a signed read goes negative.
        for ((index, rawKeySize) in listOf(0x7FFFFFF0, 0x7FFFFFFF, -1).withIndex()) {
            val keysBody = ByteArray(4) +
                ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(1).array() +
                ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(rawKeySize).array() +
                "mdta".toByteArray(StandardCharsets.US_ASCII)
            val malformedMeta = buildIsoBox(
                "meta",
                ByteArray(4) + buildIsoBox("keys", keysBody) + buildIsoBox("ilst", ByteArray(0)),
            )
            val movie = buildIsoBox("moov", malformedMeta) +
                FlashpaperMetadataCodec.buildFlashpaperUuidBox(
                    PlaybackMetadata(senderName = "Safe", capturedAtEpochMs = 1_797_085_413_000L),
                )

            assertEquals("Safe", FlashpaperMetadataCodec.readVideoMetadata(movie).senderName)
            val file = tempFolder.newFile("oversized_key_$index.mov").apply { writeBytes(movie) }
            assertEquals("Safe", FlashpaperMetadataCodec.readVideoMetadata(file).senderName)
        }
    }

    @Test
    fun nestedMediaScansShareOneTotalWorkBudget() {
        val data = (1..8).fold(ByteArray(0)) { bytes, _ -> bytes + buildIsoBox("free", ByteArray(0)) }
        val budget = FlashpaperMetadataCodec.MediaBoxScanBudget(maxBoxes = 3)

        val firstContainer = FlashpaperMetadataCodec.scanBoxesInArray(data, 0, data.size, budget)
        val nestedContainer = FlashpaperMetadataCodec.scanBoxesInArray(data, 0, data.size, budget)

        assertEquals(3, firstContainer.size)
        assertTrue(nestedContainer.isEmpty())
        assertEquals(3, budget.scannedBoxes)
    }

    // =========================================================================
    // 6. GroupIcon PNG tEXt Codec, CRC-32, All 10 Symbols, All 7 Tints & Emoji
    // =========================================================================

    @Test
    fun allTenCuratedSymbolsAndApplePawprintAcrossAllSevenTintsRoundTripWithValidCrc() {
        val basePng = GroupIconCodec.createMinimalSolidPng(width = 16, height = 16, argb = 0xFF0D7DFF.toInt())
        assertTrue(GroupIconCodec.validatePngChunks(basePng))
        assertNull(GroupIconCodec.readGroupIconSpec(basePng))

        val allSymbols = listOf(
            "person.2.fill", "heart.fill", "house.fill", "star.fill", "flame.fill",
            "bolt.fill", "pawprint.fill", "gamecontroller.fill", "music.note", "airplane",
        )
        assertEquals(allSymbols.toSet(), GroupIconSpec.CURATED_SYMBOLS.toSet())
        assertEquals(allSymbols.toSet(), GroupIconCodec.ALLOWED_SYMBOLS)
        assertFalse(GroupIconCodec.isValidSpec(GroupIconSpec(GroupIconMark.Symbol("cup.and.saucer.fill"))))
        assertEquals(10, GroupIconSpec.CURATED_SYMBOLS.size)
        assertEquals(7, GroupIconTint.entries.size)

        for (symbol in allSymbols) {
            for (tint in GroupIconTint.entries) {
                val spec = GroupIconSpec(mark = GroupIconMark.Symbol(symbol), tint = tint)

                // Pure-JVM injection/extraction round-trip
                val injectedPng = GroupIconCodec.encodeGroupIconMetadataIntoPng(basePng, spec)
                assertTrue("CRC validation failed for $symbol / $tint", GroupIconCodec.validatePngChunks(injectedPng))
                val description = GroupIconCodec.extractPngTextChunk(injectedPng, GroupIconCodec.PNG_DESCRIPTION_KEYWORD)
                assertNotNull(description)
                assertTrue(description!!.startsWith(Constants.GROUP_ICON_METADATA_PREFIX))
                assertEquals(spec, GroupIconCodec.readGroupIconSpec(injectedPng))

                // Verify Apple Swift Codable JSON structure on the wire (including PINK -> "rose")
                val decodedJsonText = String(
                    Base64.getDecoder().decode(description.removePrefix(Constants.GROUP_ICON_METADATA_PREFIX)),
                    StandardCharsets.UTF_8,
                )
                val expectedWireTint = if (tint == GroupIconTint.PINK) "rose" else tint.rawValue
                assertTrue("Wire JSON should contain tint '$expectedWireTint': $decodedJsonText", decodedJsonText.contains("\"$expectedWireTint\""))
                assertTrue("Wire JSON should contain Swift _0 symbol key: $decodedJsonText", decodedJsonText.contains("\"_0\":\"$symbol\""))
            }
        }
    }

    @Test
    fun renderGroupIconPngProducesValidPngAndRoundTripsMembersAndSymbols() {
        val membersSpec = GroupIconSpec(mark = GroupIconMark.Members, tint = GroupIconTint.BLUE)
        val membersPng = GroupIconCodec.renderGroupIconPng(membersSpec, sizePx = 64)
        assertTrue(GroupIconCodec.validatePngChunks(membersPng))
        assertEquals(membersSpec, GroupIconCodec.readGroupIconSpec(membersPng))

        val symbolSpec = GroupIconSpec(mark = GroupIconMark.Symbol("flame.fill"), tint = GroupIconTint.ORANGE)
        val symbolPng = GroupIconCodec.renderGroupIconPng(symbolSpec, sizePx = 64)
        assertTrue(GroupIconCodec.validatePngChunks(symbolPng))
        assertEquals(symbolSpec, GroupIconCodec.readGroupIconSpec(symbolPng))

        // CustomPhoto must NOT carry FlashpaperIcon/1 metadata
        val photoSpec = GroupIconSpec(mark = GroupIconMark.CustomPhoto, tint = GroupIconTint.GREEN)
        val photoPng = GroupIconCodec.renderGroupIconPng(photoSpec, sizePx = 64)
        assertTrue(GroupIconCodec.validatePngChunks(photoPng))
        assertNull(GroupIconCodec.readGroupIconSpec(photoPng))
    }

    @Test
    fun complexKeyboardEmojisRoundTripAndInvalidStringsAreRejected() {
        val basePng = GroupIconCodec.createMinimalSolidPng(width = 8, height = 8, argb = 0xFF000000.toInt())

        // Exact Apple GroupIconTests emoji suite: skin tone, flag, rainbow ZWJ, astronaut ZWJ, keycap, heart, Unicode 14 mirror ball
        val validEmojis = listOf("👍🏽", "🇮🇹", "🇮", "🏳️‍🌈", "👩🏾‍🚀", "👨‍👩‍👧‍👦", "1️⃣", "❤️", "🪩")
        validEmojis.forEach { emoji ->
            assertTrue("Expected valid emoji: '$emoji'", GroupIconCodec.isValidEmoji(emoji))
        }
        for ((emoji, tint) in validEmojis.zip(GroupIconTint.entries)) {
            val spec = GroupIconSpec(mark = GroupIconMark.Emoji(emoji), tint = tint)
            val png = GroupIconCodec.encodeGroupIconMetadataIntoPng(basePng, spec)
            assertTrue(GroupIconCodec.validatePngChunks(png))
            assertEquals(spec, GroupIconCodec.readGroupIconSpec(png))
        }

        val invalidChars = listOf("w", "o", "r", "d", " ", "#", "1", "*", "字", "", "abc", "🌵🌵", "👍🏽👍🏽", "🇮🇹🇺🇸", "❤\uFE0E")
        for (invalid in invalidChars) {
            assertFalse("Expected invalid emoji: '$invalid'", GroupIconCodec.isValidEmoji(invalid))
        }

        // Unsupported symbols and invalid emojis embedded into PNG must decode to null
        val invalidSpecs = listOf(
            GroupIconSpec(GroupIconMark.Symbol("unknown"), GroupIconTint.BLUE),
            GroupIconSpec(GroupIconMark.Emoji("abc"), GroupIconTint.BLUE),
            GroupIconSpec(GroupIconMark.Emoji("🌵🌵"), GroupIconTint.BLUE),
        )
        for (bad in invalidSpecs) {
            val png = GroupIconCodec.encodeGroupIconMetadataIntoPng(basePng, bad)
            assertTrue(GroupIconCodec.validatePngChunks(png))
            assertNull("Unsupported spec $bad should decode to null", GroupIconCodec.readGroupIconSpec(png))
        }
    }

    @Test
    fun pngTextChunkRejectsCorruptedCrcAndReplacesDuplicateKeyword() {
        val basePng = GroupIconCodec.createMinimalSolidPng(width = 8, height = 8, argb = 0xFF123456.toInt())
        val withOther = GroupIconCodec.injectPngTextChunk(basePng, "Software", "Flashpaper")
        val firstSpec = GroupIconSpec(GroupIconMark.Symbol("star.fill"), GroupIconTint.INDIGO)
        val withFirst = GroupIconCodec.encodeGroupIconMetadataIntoPng(withOther, firstSpec)
        val secondSpec = GroupIconSpec(GroupIconMark.Symbol("heart.fill"), GroupIconTint.PINK)
        val withSecond = GroupIconCodec.encodeGroupIconMetadataIntoPng(withFirst, secondSpec)

        assertTrue(GroupIconCodec.validatePngChunks(withSecond))
        assertEquals("Flashpaper", GroupIconCodec.extractPngTextChunk(withSecond, "Software"))
        assertEquals(secondSpec, GroupIconCodec.readGroupIconSpec(withSecond))

        // Corrupt a byte inside the tEXt chunk CRC (right before the 12-byte IEND chunk)
        val corrupted = withSecond.copyOf()
        val crcByteIndex = corrupted.size - 12 - 1
        corrupted[crcByteIndex] = (corrupted[crcByteIndex].toInt() xor 0xFF).toByte()

        assertFalse(GroupIconCodec.validatePngChunks(corrupted))
        assertNull(GroupIconCodec.extractPngTextChunk(corrupted, GroupIconCodec.PNG_DESCRIPTION_KEYWORD))
        assertNull(GroupIconCodec.readGroupIconSpec(corrupted))
    }

    @Test
    fun pngChunkLengthsAreCheckedBeforeAnyOffsetAdvance() {
        val base = GroupIconCodec.createMinimalSolidPng(2, 2, 0xFF000000.toInt())
        val malformed = base.copyOfRange(0, 8) +
            byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()) +
            "tEXt".toByteArray(StandardCharsets.US_ASCII) + ByteArray(4)

        assertFalse(GroupIconCodec.validatePngChunks(malformed))
        assertNull(GroupIconCodec.extractPngTextChunk(malformed, "Description"))
        assertArrayEquals(malformed, GroupIconCodec.removePngTextChunk(malformed, "Description"))
        assertTrue(runCatching { GroupIconCodec.injectPngTextChunk(malformed, "Description", "value") }.isFailure)
    }

    @Test
    fun groupMemberGridLayoutMatchesAppleColumnsRosterAndInitials() {
        val expectedColumns = listOf(
            0 to 1, 1 to 1, 2 to 2, 3 to 2, 4 to 2, 5 to 3, 6 to 3, 9 to 3, 10 to 4, 16 to 4, 25 to 4,
        )
        for ((count, cols) in expectedColumns) {
            assertEquals("count=$count", cols, GroupMemberGridLayout.columnsForCount(count))
        }

        val members = listOf(
            GroupMember(uid = "me", displayName = "Viewer", isOwner = true, isAccepted = true),
            GroupMember(uid = "pending", displayName = "Pending", isOwner = false, isAccepted = false),
            GroupMember(uid = "zoe", displayName = "Zoe", isOwner = false, isAccepted = true),
            GroupMember(uid = "owner2", displayName = "Owner Two", isOwner = true, isAccepted = true),
            GroupMember(uid = "amy", displayName = "Amy", isOwner = false, isAccepted = true),
            GroupMember(uid = "amy", displayName = "Amy Duplicate", isOwner = false, isAccepted = true),
        ) + (1..20).map { i ->
            GroupMember(uid = "m_${i.toString().padStart(2, '0')}", displayName = "Member $i", isAccepted = true)
        }

        val roster = GroupMemberGridLayout.roster(members, excludingUid = "me")
        assertEquals(GroupMemberGridLayout.CAPACITY, roster.size)
        assertEquals("owner2", roster.first().uid) // owner sorted first
        assertFalse(roster.any { it.uid == "me" })
        assertFalse(roster.any { it.uid == "pending" })
        assertEquals(roster.size, roster.map { it.uid }.toSet().size) // deduplicated

        assertEquals("JB", GroupMemberGridLayout.initials("Joe Blau"))
        assertEquals("AS", GroupMemberGridLayout.initials("  Alice Marie   Smith "))
        assertEquals("A", GroupMemberGridLayout.initials("Ada"))
        assertEquals("🌍J", GroupMemberGridLayout.initials("🌍 Joe"))
        assertEquals("ÉM", GroupMemberGridLayout.initials("Émilie 🌍 Moon"))
        // Whole grapheme clusters, matching Swift `Character` in GroupMemberGrid.swift.
        assertEquals("\uD83C\uDDFA\uD83C\uDDF8S", GroupMemberGridLayout.initials("\uD83C\uDDFA\uD83C\uDDF8 Sam"))
        assertEquals("\uD83D\uDC69\u200D\uD83D\uDCBB", GroupMemberGridLayout.initials("\uD83D\uDC69\u200D\uD83D\uDCBB"))
        assertEquals("\uD83D\uDC4D\uD83C\uDFFDA", GroupMemberGridLayout.initials("\uD83D\uDC4D\uD83C\uDFFD Ana"))
        assertEquals("E\u0301B", GroupMemberGridLayout.initials("e\u0301mile Blau"))
        assertEquals("", GroupMemberGridLayout.initials("   "))
        assertEquals("", GroupMemberGridLayout.initials(null))
    }

    // =========================================================================
    // Test Fixture Builders (Pure JVM Minimal JPEG & MP4 Containers)
    // =========================================================================

    private fun createMinimalJpeg(): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // APP0 JFIF 1.1
        out.write(
            byteArrayOf(
                0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
                0x4A, 0x46, 0x49, 0x46, 0x00,
                0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            ),
        )
        // DQT (quantization table 0, 64 ones)
        out.write(byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43, 0x00))
        out.write(ByteArray(64) { 1 })
        // SOF0 (1x1 grayscale 8-bit)
        out.write(
            byteArrayOf(
                0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B,
                0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00,
            ),
        )
        // DHT DC table 0
        out.write(
            byteArrayOf(
                0xFF.toByte(), 0xC4.toByte(), 0x00, 0x14, 0x00,
                0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00,
            ),
        )
        // DHT AC table 0
        out.write(
            byteArrayOf(
                0xFF.toByte(), 0xC4.toByte(), 0x00, 0x14, 0x10,
                0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00,
            ),
        )
        // SOS + 1-byte entropy scan + EOI
        out.write(
            byteArrayOf(
                0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08,
                0x01, 0x01, 0x00, 0x00, 0x3F, 0x00,
                0x3F,
                0xFF.toByte(), 0xD9.toByte(),
            ),
        )
        return out.toByteArray()
    }

    private fun extractJpegScanSection(jpeg: ByteArray): ByteArray {
        for (i in 0 until jpeg.size - 1) {
            if (jpeg[i] == 0xFF.toByte() && jpeg[i + 1] == 0xDA.toByte()) {
                return jpeg.copyOfRange(i, jpeg.size)
            }
        }
        error("SOS marker not found in JPEG")
    }

    private val HEIC_IMAGE_DATA = "HEVC-IMAGE-DATA-UNCHANGED".toByteArray(StandardCharsets.US_ASCII)

    /** Minimal HEIC: ftyp + meta(hdlr, iinf, iloc) + mdat holding a big-endian EXIF item. */
    private fun buildMinimalHeic(make: String, model: String, lensModel: String, userComment: ByteArray): ByteArray {
        fun ascii(value: String) = (value + "\u0000").toByteArray(StandardCharsets.UTF_8)
        val dateTime = ascii("2026:12:01 10:00:00")
        val makeBytes = ascii(make)
        val modelBytes = ascii(model)
        val lensBytes = ascii(lensModel)
        val ifd0 = 8
        val exifIfd = ifd0 + 2 + 3 * 12 + 4
        var dataPos = exifIfd + 2 + 3 * 12 + 4
        val tiff = ByteBuffer.allocate(dataPos + makeBytes.size + modelBytes.size + dateTime.size + userComment.size + lensBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        tiff.put("MM".toByteArray()).putShort(42).putInt(ifd0)
        fun entry(at: Int, tag: Int, type: Int, count: Int, value: Int) {
            tiff.putShort(at, tag.toShort()).putShort(at + 2, type.toShort()).putInt(at + 4, count).putInt(at + 8, value)
        }
        fun data(bytes: ByteArray): Int {
            val offset = dataPos
            bytes.forEachIndexed { i, b -> tiff.put(offset + i, b) }
            dataPos += bytes.size
            return offset
        }
        tiff.putShort(ifd0, 3)
        entry(ifd0 + 2, 0x010F, 2, makeBytes.size, data(makeBytes))
        entry(ifd0 + 14, 0x0110, 2, modelBytes.size, data(modelBytes))
        entry(ifd0 + 26, 0x8769, 4, 1, exifIfd)
        tiff.putInt(ifd0 + 38, 0)
        tiff.putShort(exifIfd, 3)
        entry(exifIfd + 2, 0x9003, 2, dateTime.size, data(dateTime))
        entry(exifIfd + 14, 0x9286, 7, userComment.size, data(userComment))
        entry(exifIfd + 26, 0xA434, 2, lensBytes.size, data(lensBytes))
        tiff.putInt(exifIfd + 38, 0)
        val exifItem = ByteBuffer.allocate(4).putInt(6).array() + "Exif\u0000\u0000".toByteArray() + tiff.array()

        fun u16(v: Int) = ByteBuffer.allocate(2).putShort(v.toShort()).array()
        fun u32(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
        fun infe(id: Int, type: String) = buildIsoBox("infe", byteArrayOf(2, 0, 0, 0) + u16(id) + u16(0) + type.toByteArray() + byteArrayOf(0))
        fun meta(exifOffset: Int, imageOffset: Int): ByteArray {
            val hdlr = buildIsoBox("hdlr", ByteArray(8) + "pict".toByteArray() + ByteArray(13))
            val iinf = buildIsoBox("iinf", ByteArray(4) + u16(2) + infe(1, "hvc1") + infe(2, "Exif"))
            val iloc = buildIsoBox(
                "iloc",
                ByteArray(4) + byteArrayOf(0x44, 0x00) + u16(2) +
                    u16(1) + u16(0) + u16(1) + u32(imageOffset) + u32(HEIC_IMAGE_DATA.size) +
                    u16(2) + u16(0) + u16(1) + u32(exifOffset) + u32(exifItem.size),
            )
            return buildIsoBox("meta", ByteArray(4) + hdlr + iinf + iloc)
        }
        val ftyp = buildIsoBox("ftyp", "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray())
        val mdatStart = ftyp.size + meta(0, 0).size + 8
        return ftyp + meta(mdatStart, mdatStart + exifItem.size) + buildIsoBox("mdat", exifItem + HEIC_IMAGE_DATA)
    }

    /** Tag -> raw value (ISO-8859-1) for IFD0 and the Exif IFD of a big-endian HEIC fixture. */
    private fun heicTiffTags(heic: ByteArray): Map<Int, String> {
        val range = requireNotNull(HeifExifEditor.locateExifTiff(heic))
        val tiff = ByteBuffer.wrap(heic, range.first, range.last + 1 - range.first).slice().order(ByteOrder.BIG_ENDIAN)
        val tags = LinkedHashMap<Int, String>()
        fun readIfd(ifd: Int): Int? {
            var exif: Int? = null
            repeat(tiff.getShort(ifd).toInt()) { i ->
                val at = ifd + 2 + 12 * i
                val tag = tiff.getShort(at).toInt() and 0xffff
                val count = tiff.getInt(at + 4)
                if (tag == 0x8769) exif = tiff.getInt(at + 8)
                val offset = if (count <= 4) at + 8 else tiff.getInt(at + 8)
                tags[tag] = String(ByteArray(count) { tiff.get(offset + it) }, Charsets.ISO_8859_1)
            }
            return exif
        }
        readIfd(tiff.getInt(4))?.let { readIfd(it) }
        return tags
    }

    private fun buildIsoBox(type: String, payload: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
        require(typeBytes.size == 4)
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(8 + payload.size)
        buf.put(typeBytes)
        buf.put(payload)
        return buf.array()
    }

    private fun buildMinimalMp4(): ByteArray {
        val ftyp = buildIsoBox("ftyp", "isom\u0000\u0000\u0002\u0000isomiso2mp41".toByteArray(StandardCharsets.ISO_8859_1))
        val mvhd = buildIsoBox("mvhd", ByteArray(24))
        val moov = buildIsoBox("moov", mvhd)
        val mdat = buildIsoBox("mdat", byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07))
        return ftyp + moov + mdat
    }

    private fun buildQuickTimeTextAtom(fourCC: String, text: String): ByteArray {
        val textBytes = text.toByteArray(StandardCharsets.UTF_8)
        val body = ByteBuffer.allocate(4 + textBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(textBytes.size.toShort())
            putShort(0x55C4.toShort()) // "und" language code
            put(textBytes)
        }.array()
        return buildIsoBox(fourCC, body)
    }

    private fun buildQuickTimeMdtaMetaBox(entries: List<Pair<String, String>>): ByteArray {
        val keysBody = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // version + flags
            write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(entries.size).array())
            for ((key, _) in entries) {
                val keyBytes = key.toByteArray(StandardCharsets.UTF_8)
                write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(8 + keyBytes.size).array())
                write("mdta".toByteArray(StandardCharsets.ISO_8859_1))
                write(keyBytes)
            }
        }.toByteArray()
        val keysBox = buildIsoBox("keys", keysBody)

        val ilstBody = ByteArrayOutputStream().apply {
            for ((index, pair) in entries.withIndex()) {
                val valBytes = pair.second.toByteArray(StandardCharsets.UTF_8)
                val dataBody = ByteBuffer.allocate(8 + valBytes.size).order(ByteOrder.BIG_ENDIAN).apply {
                    putInt(1) // UTF-8 string
                    putInt(0) // locale
                    put(valBytes)
                }.array()
                val dataBox = buildIsoBox("data", dataBody)
                val itemBuf = ByteBuffer.allocate(8 + dataBox.size).order(ByteOrder.BIG_ENDIAN).apply {
                    putInt(8 + dataBox.size)
                    putInt(index + 1) // 1-based key index
                    put(dataBox)
                }.array()
                write(itemBuf)
            }
        }.toByteArray()
        val ilstBox = buildIsoBox("ilst", ilstBody)

        val hdlrBox = buildIsoBox("hdlr", ByteArray(24))
        val metaBody = ByteArray(4) + hdlrBox + keysBox + ilstBox
        return buildIsoBox("meta", metaBody)
    }
}
