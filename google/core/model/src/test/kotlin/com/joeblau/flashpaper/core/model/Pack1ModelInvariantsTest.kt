package com.joeblau.flashpaper.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class Pack1ModelInvariantsTest {

    // F153: canonical ProfileName enforces MAX_CLOUD_NAME_LENGTH (120) and Locale.US case folding.
    @Test
    fun profileNameEnforcesMaxLengthAndLocaleIndependentDisallowedChecks() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertNull(ProfileName.usable("IPHONE"))
            assertNull(ProfileName.usable("IPAD"))
            assertNull(ProfileName.usable("ANDROID"))
            assertNull(ProfileName.usable("FLASHPAPER USER"))
            assertNull(DisplayName.parse("IPHONE"))
            assertNotNull(ProfileName.validationHint("IPHONE"))

            val exact120 = "A".repeat(Constants.MAX_CLOUD_NAME_LENGTH)
            assertEquals(exact120, ProfileName.usable(exact120))
            assertEquals(exact120, DisplayName.parse(exact120)?.value)
            assertNull(ProfileName.validationHint(exact120))

            val tooLong121 = "A".repeat(Constants.MAX_CLOUD_NAME_LENGTH + 1)
            assertNull(ProfileName.usable(tooLong121))
            assertNull(DisplayName.parse(tooLong121))
            val hint = ProfileName.validationHint(tooLong121)
            assertNotNull(hint)
            assertTrue(hint!!.contains("120"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    // F206: every distinct WeatherArea grid cell maps bijectively and locale-independently to cacheKey.
    @Test
    fun weatherAreaCacheKeyHasZeroLatitudeRowCollisionsAndIsLocaleIndependent() {
        val originalLocale = Locale.getDefault()
        try {
            val hour = 1_700_000_000L
            // Specifically verify Bay Area adjacent rows 1274 and 1275 that previously collided under "%.1f".
            val baySouth = requireNotNull(WeatherArea.fromCoordinates(37.44, -122.22))
            val bayNorth = requireNotNull(WeatherArea.fromCoordinates(37.56, -122.22))
            assertTrue(baySouth.cacheKey(hour) != bayNorth.cacheKey(hour))

            // Verify ALL 1,800 latitude rows produce 1,800 distinct keys at the same longitude.
            val rowKeys = (0 until 1800).map { row ->
                val lat = (row + 0.5) / 10.0 - 90.0
                WeatherArea(latitudeCell = lat, longitudeCell = -122.2261).cacheKey(hour)
            }.toSet()
            assertEquals(1800, rowKeys.size)

            // Verify German/French comma-decimal locales emit identical '.'-decimal keys.
            Locale.setDefault(Locale.US)
            val usKey = baySouth.cacheKey(hour)
            Locale.setDefault(Locale.GERMANY)
            val deKey = baySouth.cacheKey(hour)
            Locale.setDefault(Locale.FRANCE)
            val frKey = baySouth.cacheKey(hour)
            assertEquals(usKey, deKey)
            assertEquals(usKey, frKey)
            assertTrue("Cache key must use ASCII decimal dot: $usKey", usKey.startsWith("37.4500,-122."))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    // F071: shared ProfileAvatarProcessor uses unified EXIF-safe 32,000-byte budget and no upscaling.
    @Test
    fun profileAvatarProcessorUsesUnifiedBudgetAndNoUpscaling() {
        assertEquals(Constants.AVATAR_EXIF_SAFE_MAX_BYTES, ProfileAvatarProcessor.MAX_BYTES)
        assertEquals(32_000, ProfileAvatarProcessor.MAX_BYTES)
        assertEquals(SquareCropRect(20, 0, 80, 80), ProfileAvatarProcessor.computeCenterSquareCrop(120, 80))
        assertEquals(SquareCropRect(160, 0, 320, 256), ProfileAvatarProcessor.computeCenterSquareCrop(640, 320))
    }
}
