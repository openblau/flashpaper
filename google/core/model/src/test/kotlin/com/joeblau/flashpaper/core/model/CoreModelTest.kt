package com.joeblau.flashpaper.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreModelTest {

    @Test
    fun groupPagesPaginatesEightPerPageAndPreservesOrder() {
        val groups = (1..10).map { i ->
            FlashGroup(id = "g$i", name = "Group $i", ownerUid = "u1", isOwned = true)
        }
        val customOrder = listOf("g10", "g3", "g1")
        val pages = GroupPages.paginate(groups, customOrder)
        assertEquals(2, pages.size)
        assertEquals(8, pages[0].size)
        assertEquals(2, pages[1].size)
        assertEquals(listOf("g10", "g3", "g1", "g2"), pages[0].take(4).map { it.id })
    }

    @Test
    fun groupPagesMoveAcrossPagesReordersCleanly() {
        val ids = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), GroupPages.move(ids, 0, 2))
        assertEquals(ids, GroupPages.move(ids, 0, 99))
    }

    @Test
    fun weatherAreaUsesLatitudeCompensatedCellCentersAndRejectsInvalidCoordinates() {
        val sf = WeatherArea.fromCoordinates(37.7749, -122.4194)
        assertEquals(37.75, sf!!.latitudeCell, 1e-12)
        assertEquals(-122.38229093464511, sf.longitudeCell, 1e-12)

        val southwest = WeatherArea.fromCoordinates(-90.0, -180.0)!!
        assertEquals(-89.95, southwest.latitudeCell, 1e-12)
        assertEquals(-120.0, southwest.longitudeCell, 1e-12)
        assertNull(WeatherArea.fromCoordinates(91.0, 0.0))
        assertNull(WeatherArea.fromCoordinates(Double.NaN, -122.0))
    }

    @Test
    fun formattersFormatDurationDistanceAndPlaybackFooter() {
        assertEquals("0:01", Formatters.formatVideoDuration(0.2))
        assertEquals("0:10", Formatters.formatVideoDuration(9.1))
        assertEquals("1:05", Formatters.formatVideoDuration(65.0))

        val (top, bottom) = Formatters.formatPlaybackFooterLines(
            activity = CaptureActivity.CYCLING,
            placeName = "San Francisco",
            weather = FlashWeather(20.0, "sun.max", "Clear"),
            distanceMeters = 3218.688,
            capturedAtEpochMs = 1_000_000L,
            useFahrenheit = true,
            useImperialDistance = true,
            nowEpochMs = 1_300_000L,
        )
        assertEquals("Cycling in San Francisco", top)
        assertTrue(bottom.contains("68° Clear"))
        assertTrue(bottom.contains("2.0 mi"))
        assertTrue(bottom.contains("5m ago"))
    }

    @Test
    fun gridMetricsEnforceMinimumThreeColumns() {
        val (colsNarrow, sideNarrow) = Formatters.calculateGridMetrics(360f)
        assertEquals(3, colsNarrow)
        assertEquals(108f, sideNarrow)

        val (colsWide, _) = Formatters.calculateGridMetrics(640f)
        assertEquals(4, colsWide)
    }

    @Test
    fun hapticsEnumCoversAllSeventeenCues() {
        assertEquals(17, HapticCue.entries.size)
    }
}
