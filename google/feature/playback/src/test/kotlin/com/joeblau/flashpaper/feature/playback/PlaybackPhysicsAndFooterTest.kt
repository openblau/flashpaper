package com.joeblau.flashpaper.feature.playback

import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTap
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.WeatherArea
import com.joeblau.flashpaper.core.model.WeatherRepository
import com.joeblau.flashpaper.core.sensors.LocationFix
import com.google.android.gms.common.ConnectionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackPhysicsAndFooterTest {
    @Test
    fun firstMovieUsesKnownSenderWhenProfileMetadataWasMissing() {
        val tap = InboxTap("first", "first.mov", CaptureMediaType.VIDEO, senderUid = "jc",
            metadata = PlaybackMetadata(senderName = " Flashpaper User "))
        val friends = listOf(FlashUser("other", "Other Person"), FlashUser("jc", "Jo Chen"))
        val card = PlaybackViewModel.hydrateInboxTap(tap, friends) { _, _ -> null }
        assertEquals("Jo Chen", card.metadata.senderName)
        val embedded = PlaybackViewModel.hydrateInboxTap(tap, friends) { _, _ -> PlaybackMetadata(senderName = "Jo") }
        assertEquals("Jo", embedded.metadata.senderName)
        val unknown = PlaybackViewModel.hydrateInboxTap(tap.copy(senderUid = null), friends) { _, _ -> null }
        assertNull(unknown.metadata.senderName)
    }

    @Test
    fun failedMovieSnapshotCreationDeletesPartialCopyAndPreservesSource() {
        val directory = Files.createTempDirectory("movie_snapshot_test").toFile()
        val source = File(directory, "source.mov").apply { writeText("original movie") }
        val target = File(directory, "snapshot.mov")
        try {
            val result = runCatching {
                materializeMovieExportSnapshot(
                    source = source,
                    target = target,
                    link = { _, _ -> throw IOException("hard links unavailable") },
                    copy = { _, destination ->
                        destination.writeText("partial")
                        throw IOException("synthetic copy failure")
                    },
                )
            }

            assertTrue(result.isFailure)
            assertFalse(target.exists())
            assertEquals("original movie", source.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun firstMovieUpdatesWhenTheMatchingRosterArrives() = runTest(testDispatcher) {
        val tap = InboxTap("id", "first.mov", CaptureMediaType.VIDEO, groupId = "g", senderUid = "jc",
            metadata = PlaybackMetadata(senderName = "Flashpaper User", groupName = "CONTENT"))
        val groups = MutableStateFlow(emptyList<FlashGroup>())
        val vm = PlaybackViewModel(
            messageRepository = FakeMessageRepository(listOf(tap)),
            groups = groups,
            ioDispatcher = testDispatcher,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
        )
        advanceUntilIdle()
        assertEquals("CONTENT", vm.uiState.value.activeCard?.headerTitle)
        val group = FlashGroup("other", "CONTENT", "me", true, members = listOf(GroupMember("jc", "Jo Chen")))
        groups.value = listOf(group)
        advanceUntilIdle()
        assertEquals("CONTENT", vm.uiState.value.activeCard?.headerTitle)
        groups.value = listOf(group.copy(id = "g"))
        advanceUntilIdle()
        assertEquals("Jo Chen · CONTENT", vm.uiState.value.activeCard?.headerTitle)
    }

    private val testDispatcher = StandardTestDispatcher()
    private val phoneDeck = DeckSize(width = 370f, height = 660f)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // 1. 3D Card Stack Physics, Grip Tracking & Flick Geometry
    // -------------------------------------------------------------------------

    @Test
    fun `distance threshold clamps at 200dp and scales at 42 percent of short edge`() {
        assertEquals(370f * 0.42f, PlaybackFlick.distanceThreshold(phoneDeck), 0.001f)
        assertEquals(320f * 0.42f, PlaybackFlick.distanceThreshold(DeckSize(320f, 568f)), 0.001f)
        assertEquals(200f, PlaybackFlick.distanceThreshold(DeckSize(1024f, 768f)), 0.001f)
    }

    @Test
    fun `short drag, reverse pull-back, jitter, and empty size keep current card`() {
        val short = PlaybackFlick(translation = Vec2(65f, 20f), velocity = Vec2.ZERO)
        val reverse = PlaybackFlick(translation = Vec2(-190f, 20f), velocity = Vec2(500f, 0f))
        val jitter = PlaybackFlick(translation = Vec2(3f, 5f), velocity = Vec2(800f, 900f))
        val longDrag = PlaybackFlick(translation = Vec2(180f, 0f), velocity = Vec2.ZERO)

        assertNull(short.destination(phoneDeck))
        assertNull(reverse.destination(phoneDeck))
        assertNull(jitter.destination(phoneDeck))
        assertNull(longDrag.destination(DeckSize.ZERO))
    }

    @Test
    fun `directional flicks carry momentum and long drags dismiss in every axis`() {
        val quick = PlaybackFlick(translation = Vec2(31f, 0f), velocity = Vec2(950f, -500f))
        val quickDest = quick.destination(phoneDeck)
        assertNotNull(quickDest)
        assertTrue(quickDest!!.x > phoneDeck.width)
        assertTrue(quickDest.y < 0f)

        val offsets = listOf(Vec2(-180f, 0f), Vec2(0f, -180f), Vec2(0f, 180f), Vec2(180f, 0f))
        for (offset in offsets) {
            val end = PlaybackFlick(translation = offset, velocity = Vec2.ZERO).destination(phoneDeck)
            assertNotNull("Expected dismissal for offset $offset", end)
            assertTrue(abs(end!!.x) > phoneDeck.width || abs(end.y) > phoneDeck.height)
            assertTrue(end.x * offset.x + end.y * offset.y > 0f)
        }
    }

    @Test
    fun `grabbed point stays locked under finger through 3D projective tilt`() {
        val grips = listOf(Vec2.ZERO, Vec2(85f, -220f), Vec2(-96f, 192f))
        val deltas = listOf(Vec2(150f, 35f), Vec2(0f, -195f), Vec2(-60f, 130f))

        for (grip in grips) {
            val motion = PlaybackCardMotion(size = phoneDeck, grip = grip)
            assertTrue(motion.dragMatrix(Vec2.ZERO).isIdentity)

            for (delta in deltas) {
                val poseMatrix = motion.dragMatrix(delta)
                val projected = poseMatrix.project(grip)
                assertEquals(grip.x + delta.x, projected.x, 0.01f)
                assertEquals(grip.y + delta.y, projected.y, 0.01f)
                assertFalse("Expected non-affine 3D perspective transform", poseMatrix.isAffine)
            }
        }
    }

    @Test
    fun `opposite grips spin in opposite directions and fast flicks spin further`() {
        val right = Vec2(165f, 0f)
        val up = Vec2(0f, -165f)
        val top = PlaybackCardMotion(size = phoneDeck, grip = Vec2(0f, -120f))
        val bottom = PlaybackCardMotion(size = phoneDeck, grip = Vec2(0f, 120f))
        val left = PlaybackCardMotion(size = phoneDeck, grip = Vec2(-120f, 0f))
        val rightHand = PlaybackCardMotion(size = phoneDeck, grip = Vec2(120f, 0f))

        assertTrue(top.dragMatrix(right).m12 > 0.1f)
        assertTrue(bottom.dragMatrix(right).m12 < -0.1f)
        assertTrue(left.dragMatrix(up).m21 < -0.1f)
        assertTrue(rightHand.dragMatrix(up).m21 > 0.1f)

        val end = PlaybackFlick.exitPoint(along = right, inSize = phoneDeck)
        val slow = top.flightMatrix(toDestination = end, speedDpPerSec = 0f)
        val fast = top.flightMatrix(toDestination = end, speedDpPerSec = 2200f)
        assertTrue(abs(atan2(fast.m12, fast.m11)) > abs(atan2(slow.m12, slow.m11)))
    }

    @Test
    fun `flight exit point clears all four rotated card corners across phone and tablet viewports`() {
        val viewports = listOf(DeckSize(420f, 912f), DeckSize(1024f, 768f))
        for (viewport in viewports) {
            val halfX = viewport.width / 2f
            val halfY = viewport.height / 2f
            val corners = listOf(
                Vec2(halfX, halfY),
                Vec2(-halfX, halfY),
                Vec2(-halfX, -halfY),
                Vec2(halfX, -halfY),
            )
            val motion = PlaybackCardMotion(size = viewport, grip = Vec2(60f, -120f))
            for (i in 0 until 16) {
                val angle = i * (PI / 8.0)
                val direction = Vec2(cos(angle).toFloat(), sin(angle).toFloat())
                val destination = PlaybackFlick.exitPoint(along = direction, inSize = viewport)
                val matrix = motion.flightMatrix(toDestination = destination, speedDpPerSec = 2200f)
                val projected = corners.map { matrix.project(it) }
                val clearsX = projected.all { it.x > halfX } || projected.all { it.x < -halfX }
                val clearsY = projected.all { it.y > halfY } || projected.all { it.y < -halfY }
                assertTrue("Corners must clear viewport=$viewport angle=$angle", clearsX || clearsY)
            }
        }
    }

    @Test
    fun `stacked background card reveal alpha and depth scale curves progress smoothly`() {
        assertEquals(0.58f, PlaybackCardMotion.backCardRevealAlpha(0f), 0.001f)
        assertEquals(0.79f, PlaybackCardMotion.backCardRevealAlpha(0.5f), 0.001f)
        assertEquals(1.0f, PlaybackCardMotion.backCardRevealAlpha(1f), 0.001f)

        assertEquals(1.0f, PlaybackCardMotion.stackedCardDepthScale(depthIndex = 0, revealProgress = 0f), 0.001f)
        assertEquals(0.96f, PlaybackCardMotion.stackedCardDepthScale(depthIndex = 1, revealProgress = 0f), 0.001f)
        assertEquals(0.98f, PlaybackCardMotion.stackedCardDepthScale(depthIndex = 1, revealProgress = 0.5f), 0.001f)
        assertEquals(1.0f, PlaybackCardMotion.stackedCardDepthScale(depthIndex = 1, revealProgress = 1f), 0.001f)
        assertTrue(
            PlaybackCardMotion.stackedCardDepthScale(depthIndex = 2, revealProgress = 0f) <
                PlaybackCardMotion.stackedCardDepthScale(depthIndex = 1, revealProgress = 0f),
        )

        // Home landing contact detection including overshoot past origin
        assertFalse(PlaybackCardMotion.hasReachedHomeLanding(Vec2(0f, -20f), Vec2(0f, -90f)))
        assertTrue(PlaybackCardMotion.hasReachedHomeLanding(Vec2(0f, -0.5f), Vec2(0f, -90f)))
        assertTrue(PlaybackCardMotion.hasReachedHomeLanding(Vec2(0f, 3f), Vec2(0f, -90f)))
    }

    // -------------------------------------------------------------------------
    // 2. Progressive 4-Step Drag Haptics & Hysteresis
    // -------------------------------------------------------------------------

    @Test
    fun `progressive lift plucks once, steps monotonically to threshold, and applies hysteresis`() {
        val feedback = PlaybackDragFeedback()
        val threshold = PlaybackFlick.distanceThreshold(phoneDeck)
        val dragIntensities = mutableListOf<Float>()

        for (step in 0 until 4) {
            val distance = (step + 0.5f) * threshold / 4f
            val timeSec = step.toDouble()
            val event = feedback.update(distance, phoneDeck, timeSec)
            if (step == 0) {
                assertEquals(CardFeedbackEvent.Pluck, event)
            } else {
                assertTrue(event is CardFeedbackEvent.DragTick)
                dragIntensities.add((event as CardFeedbackEvent.DragTick).intensity)
            }
            // Holding steady emits nothing
            assertNull(feedback.update(distance, phoneDeck, timeSec + 0.5))
        }

        assertEquals(3, dragIntensities.size)
        assertTrue(dragIntensities[0] < dragIntensities[1])
        assertTrue(dragIntensities[1] < dragIntensities[2])

        // Threshold crossing, hysteresis guard above 0.8, re-arm below 0.8, re-cross
        val events = listOf(1.01f, 1.03f, 0.99f, 1.02f, 0.60f, 1.10f).mapNotNull { progress ->
            feedback.update(threshold * progress, phoneDeck, 5.0)
        }
        assertEquals(
            listOf(
                CardFeedbackEvent.Threshold,
                CardFeedbackEvent.RearmSelection,
                CardFeedbackEvent.Threshold,
            ),
            events,
        )
    }

    @Test
    fun `rapid drag skips intermediate ticks without delaying threshold and dispatches canonical cues`() {
        val feedback = PlaybackDragFeedback()
        val events = listOf(10f, 65f, 105f, 140f, 170f).mapNotNull { distance ->
            feedback.update(distance, phoneDeck, 0.0)
        }
        assertEquals(listOf(CardFeedbackEvent.Pluck, CardFeedbackEvent.Threshold), events)

        val haptics = RecordingHapticsEngine()
        dispatchCardFeedback(CardFeedbackEvent.Threshold, haptics)
        dispatchCardFeedback(CardFeedbackEvent.Flick, haptics)
        assertEquals(listOf(HapticCue.CARD_THRESHOLD, HapticCue.CARD_DISMISSED), haptics.playedCues)
    }

    @Test
    fun `manual snap back to home settles and rearms pickup cleanly`() {
        val feedback = PlaybackDragFeedback()
        val distances = listOf(0f, 2f, 5f, 7f, 15f, 15f, 4f, 1f, 0f, 2f, 7f, 0f)
        val events = distances.mapIndexedNotNull { idx, dist ->
            feedback.update(dist, phoneDeck, idx / 10.0)
        }
        assertEquals(
            listOf(
                CardFeedbackEvent.Pluck,
                CardFeedbackEvent.Settle,
                CardFeedbackEvent.Pluck,
                CardFeedbackEvent.Settle,
            ),
            events,
        )
        assertFalse(feedback.didMove)
    }

    // -------------------------------------------------------------------------
    // 3. Seamless Gapless Video Timeline Alignment
    // -------------------------------------------------------------------------

    @Test
    fun `timeline alignment trims overhanging audio or video and clamps repeat count to 1 to 32`() {
        // 200ms audio overhang (0.50s video vs 0.70s audio) -> trimmed cleanly to 0.50s
        val audioOverhang = PlaybackTimelineAlignment.alignedTimeRange(
            videoRange = PlaybackTimeRangeUs(0L, 500_000L),
            audioRange = PlaybackTimeRangeUs(0L, 700_000L),
            containerDurationUs = 700_000L,
        )
        assertEquals(PlaybackTimeRangeUs(0L, 500_000L), audioOverhang)

        // Video overhang (3.5s video vs 3.0s audio) -> trimmed cleanly to 3.0s
        val videoOverhang = PlaybackTimelineAlignment.alignedTimeRange(
            videoRange = PlaybackTimeRangeUs(0L, 3_500_000L),
            audioRange = PlaybackTimeRangeUs(0L, 3_000_000L),
            containerDurationUs = 3_500_000L,
        )
        assertEquals(PlaybackTimeRangeUs(0L, 3_000_000L), videoOverhang)

        // Video-only (no audio) preserves video range clamped to container
        val silentVideo = PlaybackTimelineAlignment.alignedTimeRange(
            videoRange = PlaybackTimeRangeUs(0L, 4_000_000L),
            audioRange = null,
            containerDurationUs = 4_000_000L,
        )
        assertEquals(PlaybackTimeRangeUs(0L, 4_000_000L), silentVideo)

        // Repeat counts matching Apple's 60s target window & [1, 32] clamp
        assertEquals(20, PlaybackTimelineAlignment.seamlessRepeatCount(3_000_000L, 60.0))
        assertEquals(6, PlaybackTimelineAlignment.seamlessRepeatCount(10_000_000L, 60.0))
        assertEquals(10, PlaybackTimelineAlignment.seamlessRepeatCount(500_000L, 5.0))
        assertEquals(32, PlaybackTimelineAlignment.seamlessRepeatCount(100_000L, 60.0))
        assertEquals(1, PlaybackTimelineAlignment.seamlessRepeatCount(40_000L, 60.0))
        assertEquals(1, PlaybackTimelineAlignment.seamlessRepeatCount(0L, 60.0))
    }

    // -------------------------------------------------------------------------
    // 4. 15-Level Map Zoom & 3D Glass Tilt Clamping (0°..67.5°)
    // -------------------------------------------------------------------------

    @Test
    fun `map zoom has 15 monotonic steps from Closest 20f to World 3f starting at Street`() {
        assertEquals(15, PlaybackMapZoom.LEVELS.size)
        val initial = PlaybackMapZoom()
        assertEquals(4, initial.step)
        assertEquals(1_000.0, initial.distanceMeters, 0.001)
        assertEquals("Street", initial.name)
        assertTrue(initial.canZoomIn)
        assertTrue(initial.canZoomOut)

        // Verify strict monotonicity across all 15 stops
        for (i in 0 until PlaybackMapZoom.LEVELS.lastIndex) {
            val closer = PlaybackMapZoom.LEVELS[i]
            val wider = PlaybackMapZoom.LEVELS[i + 1]
            assertTrue("distance must strictly increase", wider.distanceMeters > closer.distanceMeters)
            assertTrue("googleZoom must strictly decrease", wider.googleZoom < closer.googleZoom)
        }
        assertEquals(20.0f, PlaybackMapZoom.LEVELS.first().googleZoom, 0.001f)
        assertEquals(3.0f, PlaybackMapZoom.LEVELS.last().googleZoom, 0.001f)

        // Step inward 4 times to Closest (step 0)
        var cursor = initial
        repeat(4) { cursor = cursor.move(inward = true)!! }
        assertEquals("Closest", cursor.name)
        assertFalse(cursor.canZoomIn)
        assertNull(cursor.move(inward = true))

        // Step outward 14 times to World (step 14)
        repeat(14) { cursor = cursor.move(inward = false)!! }
        assertEquals("World", cursor.name)
        assertFalse(cursor.canZoomOut)
        assertNull(cursor.move(inward = false))
    }

    @Test
    fun `map 3D tilt clamps 0 to 67_5 degrees, restores 45 degrees from zero, and disables in Both Locations`() {
        var state = PlaybackMapControlState()
        assertFalse(state.isTiltSliderExpanded)
        assertEquals(0f, state.effectivePitchDegrees, 0.001f)
        assertEquals(0f, state.effectiveBearingDegrees, 0.001f)
        assertEquals("Show 3D map", state.tiltAccessibilityLabel)

        // Enable 3D -> defaults to 45° and 45° bearing
        state = state.toggle3d()
        assertTrue(state.isTiltSliderExpanded)
        assertEquals(45f, state.effectivePitchDegrees, 0.001f)
        assertEquals(45f, state.effectiveBearingDegrees, 0.001f)
        assertEquals("Show 2D map", state.tiltAccessibilityLabel)

        // Clamp bounds: > 67.5 -> 67.5; < 0 -> 0; NaN -> 0
        state = state.updateTiltDegrees(90f)
        assertEquals(67.5f, state.effectivePitchDegrees, 0.001f)
        assertEquals("68°", state.tiltAccessibilityValue)

        state = state.updateTiltDegrees(-15f)
        assertEquals(0f, state.effectivePitchDegrees, 0.001f)
        assertEquals("0°", state.tiltAccessibilityValue)

        state = state.updateTiltDegrees(Float.NaN)
        assertEquals(0f, state.effectivePitchDegrees, 0.001f)

        // Toggling 3D off and back on when preferred angle is 0° restores default 45°
        state = state.toggle3d() // off
        assertFalse(state.isTiltSliderExpanded)
        state = state.toggle3d() // back on -> restored to 45°
        assertEquals(45f, state.effectivePitchDegrees, 0.001f)

        // Set custom angle 30°, then switch framing to BOTH_LOCATIONS -> disables zoom & tilt
        state = state.updateTiltDegrees(30f)
        state = state.toggleFraming()
        assertEquals(MapCameraFraming.BOTH_LOCATIONS, state.framing)
        assertEquals("Zoom to sender", state.framingAccessibilityLabel)
        assertFalse(state.canZoomIn)
        assertFalse(state.canZoomOut)
        assertFalse(state.isTiltEnabled)
        assertFalse(state.isTiltSliderExpanded)
        assertNull(state.stepZoom(inward = true))

        // Returning to SENDER_ONLY re-enables zoom & 3D slider with 30° preserved
        state = state.toggleFraming()
        assertTrue(state.canZoomIn && state.canZoomOut && state.isTiltSliderExpanded)
        assertEquals(30f, state.effectivePitchDegrees, 0.001f)

        // Reset for next card returns zoom to Street while keeping satellite & 3D preferences
        state = state.toggleSatellite().stepZoom(inward = false)!!
        assertEquals("Neighborhood", state.zoom.name)
        val nextCardState = state.resetForNextCard()
        assertEquals("Street", nextCardState.zoom.name)
        assertTrue(nextCardState.isSatellite)
        assertTrue(nextCardState.is3dEnabled)
    }

    // -------------------------------------------------------------------------
    // 5. Contextual Glass Footer: All 8 Combinations & Privacy Guards
    // -------------------------------------------------------------------------

    @Test
    fun `footer cleanly collapses across all 8 combinations of motion, location, and weather`() {
        val nowMs = 1_797_085_413_000L
        val senderLat = 37.7749
        val senderLon = -122.4194
        val viewerLat = 37.7500
        val viewerLon = -122.4300
        val weather = FlashWeather(
            temperatureCelsius = 22.0, // ~72°F
            conditionSymbol = "sun.max.fill",
            conditionDescription = "Clear",
            isDaylight = true,
            fetchedAtEpochMs = nowMs,
        )

        for (motion in listOf(false, true)) {
            for (map in listOf(false, true)) {
                for (hasWeather in listOf(false, true)) {
                    val metadata = PlaybackMetadata(
                        senderName = "Alex",
                        groupName = "Friends",
                        capturedAtEpochMs = nowMs,
                        latitude = if (map) senderLat else null,
                        longitude = if (map) senderLon else null,
                        placeName = "San Francisco",
                        activity = if (motion) CaptureActivity.STATIONARY else null,
                        weatherArea = if (hasWeather) WeatherArea(37.8, -122.4) else null,
                    )
                    val footer = PlaybackFooterFormatter.compose(
                        metadata = metadata,
                        weather = if (hasWeather) weather else null,
                        viewerLatitude = viewerLat,
                        viewerLongitude = viewerLon,
                        useFahrenheit = true,
                        useImperialDistance = true,
                        nowEpochMs = nowMs,
                    )!!

                    if (motion && map) assertEquals("Stationary in San Francisco", footer.headline)
                    if (motion && !map) assertEquals("Stationary", footer.headline)
                    if (!motion && map) assertEquals("San Francisco", footer.headline)

                    assertEquals(motion, footer.accessibilityLabel.contains("Stationary"))
                    assertEquals(map, footer.accessibilityLabel.contains("San Francisco"))
                    assertEquals(map, footer.accessibilityLabel.contains("away"))
                    assertEquals(hasWeather, footer.accessibilityLabel.contains("and clear"))
                    assertTrue(footer.accessibilityLabel.endsWith("Just now"))

                    val expectSingleLine = !motion && !map && !hasWeather
                    assertEquals(expectSingleLine, footer.isSingleLine)
                    if (expectSingleLine) {
                        assertEquals("Just now", footer.headline)
                        assertNull(footer.details)
                    }

                    if (hasWeather) {
                        val expectOnHeadline = !motion && !map
                        assertEquals(expectOnHeadline, footer.weatherOnHeadline)
                        assertEquals(!expectOnHeadline, footer.weatherOnDetails)
                        val weatherLine = if (expectOnHeadline) footer.headline else footer.details!!
                        val compactLine = if (expectOnHeadline) footer.headlineCompact!! else footer.detailsCompact!!
                        assertTrue(weatherLine.contains("72° and clear"))
                        assertTrue(compactLine.contains("72°"))
                        assertFalse(compactLine.contains("and clear"))
                    }

                    val expectedSeparators = (if (map) 1 else 0) +
                        (if (hasWeather && (map || motion)) 1 else 0)
                    val actualSeparators = footer.details.orEmpty().count { it == '·' }
                    assertEquals(expectedSeparators, actualSeparators)
                }
            }
        }
    }

    @Test
    fun `footer enforces strict location privacy and automotive wording`() {
        val nowMs = 1_797_085_413_000L

        // Automotive with city -> "Riding through <city>"; without city -> "In a vehicle"
        val drivingWithCity = PlaybackFooterFormatter.compose(
            metadata = PlaybackMetadata(
                latitude = 37.7749,
                longitude = -122.4194,
                placeName = "San Francisco",
                activity = CaptureActivity.AUTOMOTIVE,
                capturedAtEpochMs = nowMs,
            ),
            nowEpochMs = nowMs,
        )!!
        assertEquals("Riding through San Francisco", drivingWithCity.headline)

        val drivingPrivate = PlaybackFooterFormatter.compose(
            metadata = PlaybackMetadata(
                latitude = null,
                longitude = null,
                placeName = "Stale address should never appear",
                activity = CaptureActivity.AUTOMOTIVE,
                weatherArea = WeatherArea(37.8, -122.4),
                capturedAtEpochMs = nowMs,
            ),
            viewerLatitude = 37.75,
            viewerLongitude = -122.43,
            nowEpochMs = nowMs,
        )!!
        assertEquals("In a vehicle", drivingPrivate.headline)
        assertEquals("Just now", drivingPrivate.details)
        assertFalse(drivingPrivate.accessibilityLabel.contains("Stale"))
        assertFalse(drivingPrivate.accessibilityLabel.contains("away"))

        // Invalid coordinates (lat = 100) and "-" sentinel address are stripped cleanly
        val invalidCoords = PlaybackFooterFormatter.compose(
            metadata = PlaybackMetadata(
                latitude = 100.0,
                longitude = 0.0,
                placeName = "San Francisco",
                capturedAtEpochMs = nowMs,
            ),
            viewerLatitude = 37.75,
            viewerLongitude = -122.43,
            nowEpochMs = nowMs,
        )!!
        assertEquals("Just now", invalidCoords.headline)
        assertTrue(invalidCoords.isSingleLine)

        val dashPlace = PlaybackFooterFormatter.compose(
            metadata = PlaybackMetadata(
                latitude = 37.7749,
                longitude = -122.4194,
                placeName = " - ",
                capturedAtEpochMs = nowMs - 300_000L,
            ),
            nowEpochMs = nowMs,
        )!!
        assertEquals("5m ago", dashPlace.headline)
        assertTrue(dashPlace.isSingleLine)
        assertNull(PlaybackFooterFormatter.compose(metadata = null))
    }

    // -------------------------------------------------------------------------
    // 6. MediaStore Export Spec
    // -------------------------------------------------------------------------

    @Test
    fun `media export spec targets Pictures and Movies Flashpaper directories with exact MIME types`() {
        val jpg = MediaStoreExporter.buildExportSpec(File("tap.jpg"), CaptureMediaType.PHOTO, 1_700_000_000_000L)
        assertEquals("Pictures/Flashpaper", jpg.relativePath)
        assertEquals("image/jpeg", jpg.mimeType)
        assertTrue(jpg.displayName.endsWith(".jpg"))

        val heic = MediaStoreExporter.buildExportSpec(File("tap.heic"), CaptureMediaType.PHOTO, 1_700_000_000_000L)
        assertEquals("Pictures/Flashpaper", heic.relativePath)
        assertEquals("image/heic", heic.mimeType)

        val mp4 = MediaStoreExporter.buildExportSpec(File("tap.mp4"), CaptureMediaType.VIDEO, 1_700_000_000_000L)
        assertEquals("Movies/Flashpaper", mp4.relativePath)
        assertEquals("video/mp4", mp4.mimeType)

        val mov = MediaStoreExporter.buildExportSpec(File("tap.mov"), CaptureMediaType.VIDEO, 1_700_000_000_000L)
        assertEquals("Movies/Flashpaper", mov.relativePath)
        assertEquals("video/quicktime", mov.mimeType)
    }

    // -------------------------------------------------------------------------
    // 7. Ephemeral Viewing Session Queue (PlaybackSessionQueue)
    // -------------------------------------------------------------------------

    @Test
    fun `session queue plays newest-first batches oldest-to-newest and appends late arrivals without disruption`() {
        val t0 = sampleTap("t0")
        val t1 = sampleTap("t1")
        val t2 = sampleTap("t2")
        val t3 = sampleTap("t3")

        val queue = PlaybackSessionQueue()
        queue.enqueue(listOf(t0))
        assertEquals("t0", queue.activeTap?.id)
        assertNull(queue.previewTap)

        // Newest-first batch [t2, t1, t0] -> t0 ignored (seen), t1 becomes preview, t2 queued behind it
        queue.enqueue(listOf(t2, t1, t0))
        assertEquals("t0", queue.activeTap?.id)
        assertEquals("t1", queue.previewTap?.id)

        // Late arrival [t3] joins AFTER t2 without changing active or preview
        queue.enqueue(listOf(t2, t3, t1, t0, t3))
        assertEquals("t0", queue.activeTap?.id)
        assertEquals("t1", queue.previewTap?.id)

        assertEquals("t1", queue.advance()?.id)
        assertEquals("t2", queue.previewTap?.id)
        assertEquals("t2", queue.advance()?.id)
        assertEquals("t3", queue.previewTap?.id)
        assertEquals("t3", queue.advance()?.id)
        assertNull(queue.previewTap)
        assertNull(queue.advance())
    }

    @Test
    fun `session queue verifies preview media before promotion and skips evicted cards`() {
        val queue = PlaybackSessionQueue()
        queue.enqueue(listOf(sampleTap("t3"), sampleTap("t2"), sampleTap("t1")))
        assertEquals("t1", queue.activeTap?.id)
        assertEquals("t2", queue.previewTap?.id)

        val promoted = queue.promotePreviewToActive { path -> !path.contains("t2") }

        assertEquals("t3", promoted?.id)
        assertEquals("t3", queue.activeTap?.id)
        assertNull(queue.previewTap)

        assertNull(queue.promotePreviewToActive { false })
        assertNull(queue.activeTap)
    }

    // -------------------------------------------------------------------------
    // 8. PlaybackViewModel End-to-End Ephemeral Consumption, Heart, Export & Weather
    // -------------------------------------------------------------------------

    @Test
    fun `swiping away consumes active tap immediately, advances deck, and exits when empty`() = runTest(testDispatcher) {
        val messageRepo = FakeMessageRepository(
            listOf(sampleTap("t2"), sampleTap("t1")), // newest-first -> plays t1 then t2
        )
        val haptics = RecordingHapticsEngine()
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = messageRepo,
            haptics = haptics,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        assertEquals("t1", vm.uiState.value.activeCard?.id)
        assertEquals("t2", vm.uiState.value.previewCard?.id)
        assertTrue(messageRepo.consumedIds.isEmpty())

        // Zoom out on first tap to verify zoom resets to Street on advance
        vm.onMapZoomOut()
        assertEquals("Neighborhood", vm.uiState.value.mapControls.zoom.name)

        // Swipe away t1 -> consumes t1 immediately, promotes t2, resets zoom to Street
        vm.onCardSwipedAway()
        advanceUntilIdle()
        assertEquals(listOf("t1"), messageRepo.consumedIds)
        assertEquals("t2", vm.uiState.value.activeCard?.id)
        assertNull(vm.uiState.value.previewCard)
        assertEquals("Street", vm.uiState.value.mapControls.zoom.name)
        assertFalse(vm.uiState.value.shouldExitSession)

        // Swipe away final tap t2 -> consumes t2 and exits back to Camera
        vm.onCardSwipedAway()
        advanceUntilIdle()
        assertEquals(listOf("t1", "t2"), messageRepo.consumedIds)
        assertTrue(vm.uiState.value.shouldExitSession)
    }

    @Test
    fun `back press in inbox triggers silent dissolve, pauses video, and consumes only active tap`() = runTest(testDispatcher) {
        val messageRepo = FakeMessageRepository(
            listOf(sampleTap("t2", CaptureMediaType.VIDEO), sampleTap("t1", CaptureMediaType.VIDEO)),
        )
        val haptics = RecordingHapticsEngine()
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = messageRepo,
            haptics = haptics,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        assertEquals("t1", vm.uiState.value.activeCard?.id)
        vm.onBackPressed()
        // Duplicate back press must be ignored
        vm.onBackPressed()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isReturningToCamera)
        assertTrue(vm.uiState.value.isVideoPaused)
        assertFalse(vm.uiState.value.shouldExitSession)
        assertEquals(listOf("t1"), messageRepo.consumedIds) // t2 remains unread!
        assertEquals(listOf(HapticCue.TAP), haptics.playedCues)
        assertTrue("Back dissolve must be silent (no burn haptics)", haptics.burnDurationsMs.isEmpty())

        vm.onDissolveCompleted()
        assertTrue(vm.uiState.value.shouldExitSession)
    }

    @Test
    fun `heart toggle, MediaStore export, and on-demand weather cancellation work with exact haptics`() = runTest(testDispatcher) {
        val area1 = WeatherArea(37.8, -122.4)
        val area2 = WeatherArea(40.7, -74.0)
        val tap1 = sampleTap("t1", CaptureMediaType.VIDEO).copy(
            metadata = PlaybackMetadata(
                senderName = "Alex",
                groupName = "Crew",
                weatherArea = area1,
                capturedAtEpochMs = 1_797_085_413_000L,
                musicTitle = "Midnight City",
                musicArtist = "M83",
                musicUrl = "https://open.spotify.com/track/1eyzqe2QqGZUmfcPZtrIyt",
                musicProvider = MusicProviderType.SPOTIFY,
            ),
        )
        val tap2 = sampleTap("t2", CaptureMediaType.PHOTO).copy(
            metadata = PlaybackMetadata(
                senderName = "Sam",
                groupName = "Crew",
                weatherArea = area2,
                capturedAtEpochMs = 1_797_085_500_000L,
                // Even if legacy music metadata exists on a photo, playback strips it!
                musicTitle = "Should Be Stripped",
            ),
        )
        val messageRepo = FakeMessageRepository(listOf(tap2, tap1))
        val savedRepo = FakeSavedTapRepository()
        val weather1Deferred = CompletableDeferred<FlashWeather?>()
        val weatherRepo = FakeWeatherRepository(
            handler = { area, _ ->
                if (area == area1) {
                    weather1Deferred.await()
                } else {
                    FlashWeather(18.0, "cloud.rain.fill", "Rain", isDaylight = true)
                }
            },
        )
        val exporter = FakeMediaExporter(ExportResult.Success("content://media/external/video/media/42"))
        val haptics = RecordingHapticsEngine()

        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = messageRepo,
            savedTapRepository = savedRepo,
            weatherRepository = weatherRepo,
            mediaExporter = exporter,
            haptics = haptics,
            viewerLocationFlow = MutableStateFlow(
                LocationFix(37.75, -122.43, timestampEpochMs = 1_797_085_413_000L),
            ),
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        // Active tap is video t1 with canonical Spotify song
        assertEquals("Alex · Crew", vm.uiState.value.activeCard?.headerTitle)
        assertEquals("Midnight City", vm.uiState.value.activeCard?.playbackSong?.title)

        // Heart saves to SavedTapRepository with HapticCue.HEART_SAVED
        vm.onToggleHeart()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isHearted)
        assertTrue(savedRepo.savedPaths.contains(tap1.filePath))
        assertTrue(haptics.playedCues.contains(HapticCue.HEART_SAVED))

        // Export succeeds -> green checkmark SAVED + HapticCue.SUCCESS
        vm.onExportTap()
        advanceUntilIdle()
        assertEquals(ExportStatus.SAVED, vm.uiState.value.exportStatus)
        assertTrue(haptics.playedCues.contains(HapticCue.SUCCESS))

        // Swipe to photo t2 BEFORE weather1 finishes -> stale weather1 must never overwrite t2's Rain reading!
        vm.onCardSwipedAway()
        advanceUntilIdle()
        weather1Deferred.complete(FlashWeather(35.0, "sun.max.fill", "Hot", isDaylight = true))
        advanceUntilIdle()

        assertEquals("t2", vm.uiState.value.activeCard?.id)
        assertNull("Photos must never surface song banners", vm.uiState.value.activeCard?.playbackSong)
        assertEquals("Rain", vm.uiState.value.activeWeather?.conditionDescription)
        assertEquals(ExportStatus.IDLE, vm.uiState.value.exportStatus)
    }

    @Test
    fun `gallery mode navigates without deleting and prompts before removing saved tap`() = runTest(testDispatcher) {
        val savedRepo = FakeSavedTapRepository()
        val s1 = SavedTap(id = "s1", filePath = "/tmp/s1.mp4", mediaType = CaptureMediaType.VIDEO, senderName = "Alex")
        val s2 = SavedTap(id = "s2", filePath = "/tmp/s2.jpg", mediaType = CaptureMediaType.PHOTO, senderName = "Sam")
        savedRepo.savedPaths.addAll(listOf(s1.filePath, s2.filePath))

        val haptics = RecordingHapticsEngine()
        val vm = PlaybackViewModel(
            source = PlaybackSource.GALLERY,
            savedTapRepository = savedRepo,
            haptics = haptics,
            initialGalleryTaps = listOf(s1, s2),
            initialGalleryIndex = 0,
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        assertEquals("s1", vm.uiState.value.activeCard?.id)
        assertTrue(vm.uiState.value.isHearted)

        // Move forward and backward without deleting anything
        vm.onGalleryPageChanged(1)
        advanceUntilIdle()
        assertEquals("s2", vm.uiState.value.activeCard?.id)
        vm.onGalleryPageChanged(0)
        advanceUntilIdle()
        assertEquals("s1", vm.uiState.value.activeCard?.id)
        assertEquals(2, savedRepo.savedPaths.size)

        // Heart opens confirmation alert with WARNING; Cancel fires CANCEL and preserves tap
        vm.onToggleHeart()
        assertTrue(vm.uiState.value.pendingAlert?.isRemoveConfirmation == true)
        assertEquals(HapticCue.WARNING, haptics.lastCue)
        vm.onDismissAlert()
        assertNull(vm.uiState.value.pendingAlert)
        assertEquals(HapticCue.CANCEL, haptics.lastCue)
        assertEquals(2, savedRepo.savedPaths.size)

        // Confirm removal deletes s1 and keeps s2
        vm.onMapZoomOut()
        assertEquals("Neighborhood", vm.uiState.value.mapControls.zoom.name)
        vm.onToggleHeart()
        vm.onConfirmRemoveFromGallery()
        advanceUntilIdle()
        assertFalse(savedRepo.savedPaths.contains(s1.filePath))
        assertEquals(1, vm.uiState.value.galleryCards.size)
        assertEquals("s2", vm.uiState.value.activeCard?.id)
        assertEquals("Street", vm.uiState.value.mapControls.zoom.name)

        // Back closes gallery with HapticCue.CANCEL without deleting s2
        vm.onBackPressed()
        assertTrue(vm.uiState.value.shouldExitSession)
        assertEquals(HapticCue.CANCEL, haptics.lastCue)
        assertTrue(savedRepo.savedPaths.contains(s2.filePath))
    }

    @Test
    fun `inbox hydration from an exited session cannot restore its card`() = runTest(testDispatcher) {
        val io = GatedDispatcher().apply { holdTasks = true }
        val repo = FakeMessageRepository(listOf(sampleTap("t1")))
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = io,
        )
        advanceUntilIdle()
        io.runNext()
        advanceUntilIdle()
        assertNull(vm.uiState.value.activeCard)

        vm.onBackPressed()
        io.releaseTasks()
        advanceUntilIdle()

        assertNull(vm.uiState.value.activeCard)
        assertTrue(vm.uiState.value.shouldExitSession)
        // F044: t1 never completed hydration / was never displayed, so pressing Back must NOT consume it.
        assertTrue(repo.consumedIds.isEmpty())
    }

    @Test
    fun `rapid swipes exhaust pending taps instead of exiting before preview hydration`() = runTest(testDispatcher) {
        val io = GatedDispatcher()
        val repo = FakeMessageRepository(listOf(sampleTap("t3"), sampleTap("t2"), sampleTap("t1")))
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = io,
        )
        advanceUntilIdle()
        assertEquals("t1", vm.uiState.value.activeCard?.id)
        assertEquals("t2", vm.uiState.value.previewCard?.id)

        io.holdTasks = true
        vm.onCardSwipedAway()
        assertEquals("t2", vm.uiState.value.activeCard?.id)
        assertNull(vm.uiState.value.previewCard)
        vm.onCardSwipedAway()
        io.releaseTasks()
        advanceUntilIdle()

        assertEquals("t3", vm.uiState.value.activeCard?.id)
        assertFalse(vm.uiState.value.shouldExitSession)
        assertEquals(listOf("t1", "t2"), repo.consumedIds)
    }

    @Test
    fun `queue advance drains pending taps when no preview was hydrated`() {
        val queue = PlaybackSessionQueue()
        queue.enqueue(listOf(sampleTap("t3"), sampleTap("t2"), sampleTap("t1")))
        assertEquals("t2", queue.promotePreviewToActive()?.id)
        assertNull(queue.previewTap)

        assertEquals("t3", queue.advance()?.id)
        assertNull(queue.previewTap)
        assertNull(queue.advance())
    }

    @Test
    fun `pending preview lookup cannot overwrite a newer queue selection`() {
        val queue = PlaybackSessionQueue()
        queue.enqueue(listOf(sampleTap("t3"), sampleTap("t2"), sampleTap("t1")))
        assertEquals("t2", queue.promotePreviewToActive()?.id)
        val lookedUp = queue.peekNextPendingCandidate()!!
        assertEquals("t3", lookedUp.id)

        queue.enqueue(listOf(sampleTap("t4")), fileExists = { path -> !path.contains("t3") })

        assertEquals("t4", queue.previewTap?.id)
        assertFalse(queue.setPreviewTapIfEmpty(lookedUp))
        assertEquals("t4", queue.previewTap?.id)
    }

    @Test
    fun `consumed inbox tap stays absent when a second session starts`() = runTest(testDispatcher) {
        val repo = FakeMessageRepository(listOf(sampleTap("t1")))
        fun newViewModel() = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        val first = newViewModel()
        advanceUntilIdle()
        assertEquals("t1", first.uiState.value.activeCard?.id)

        first.onBackPressed()
        val second = newViewModel()
        advanceUntilIdle()

        assertNull(second.uiState.value.activeCard)
        assertEquals(listOf("t1"), repo.consumedIds)
    }

    @Test
    fun `exports finish independently and retain per-card status across gallery changes`() = runTest(testDispatcher) {
        val savedRepo = FakeSavedTapRepository()
        val taps = listOf(
            SavedTap("s1", "/tmp/s1.mp4", CaptureMediaType.VIDEO, senderName = "One"),
            SavedTap("s2", "/tmp/s2.mp4", CaptureMediaType.VIDEO, senderName = "Two"),
        )
        savedRepo.savedPaths.addAll(taps.map { it.filePath })
        val exporter = DeferredMediaExporter(taps.map { it.filePath })
        val vm = PlaybackViewModel(
            source = PlaybackSource.GALLERY,
            savedTapRepository = savedRepo,
            mediaExporter = exporter,
            initialGalleryTaps = taps,
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        vm.onExportTap()
        advanceUntilIdle()
        vm.onGalleryPageChanged(1)
        advanceUntilIdle()
        vm.onExportTap()
        advanceUntilIdle()
        assertEquals(setOf("/tmp/s1.mp4", "/tmp/s2.mp4"), exporter.started.toSet())

        exporter.gates.values.forEach { it.complete(Unit) }
        advanceUntilIdle()

        assertEquals(setOf("/tmp/s1.mp4", "/tmp/s2.mp4"), exporter.completed.toSet())
        assertEquals(ExportStatus.SAVED, vm.uiState.value.exportStatus)
        vm.onGalleryPageChanged(0)
        advanceUntilIdle()
        assertEquals(ExportStatus.SAVED, vm.uiState.value.exportStatus)
    }

    @Test
    fun `favorite completion only updates the card that started it`() = runTest(testDispatcher) {
        val saveGate = CompletableDeferred<Unit>()
        val savedRepo = FakeSavedTapRepository(saveGate = saveGate)
        val repo = FakeMessageRepository(listOf(sampleTap("t2"), sampleTap("t1")))
        val vm = PlaybackViewModel(
            source = PlaybackSource.INBOX,
            messageRepository = repo,
            savedTapRepository = savedRepo,
            fileExistsChecker = { true },
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()
        vm.onToggleHeart()
        advanceUntilIdle()
        vm.onCardSwipedAway()
        advanceUntilIdle()
        assertEquals("t2", vm.uiState.value.activeCard?.id)

        saveGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(savedRepo.savedPaths.contains("/tmp/t1.jpg"))
        assertFalse(vm.uiState.value.isHearted)
    }

    @Test
    fun `removal confirmation deletes its original card after gallery navigation`() = runTest(testDispatcher) {
        val savedRepo = FakeSavedTapRepository()
        val taps = listOf(
            SavedTap("s1", "/tmp/s1.jpg", CaptureMediaType.PHOTO),
            SavedTap("s2", "/tmp/s2.jpg", CaptureMediaType.PHOTO),
        )
        savedRepo.savedPaths.addAll(taps.map { it.filePath })
        val vm = PlaybackViewModel(
            source = PlaybackSource.GALLERY,
            savedTapRepository = savedRepo,
            initialGalleryTaps = taps,
            metadataReader = { _, _ -> null },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        vm.onToggleHeart()
        assertEquals("s1", vm.uiState.value.pendingAlert?.targetCardId)
        vm.onGalleryPageChanged(1)
        advanceUntilIdle()
        vm.onConfirmRemoveFromGallery()
        advanceUntilIdle()

        assertFalse(savedRepo.savedPaths.contains("/tmp/s1.jpg"))
        assertTrue(savedRepo.savedPaths.contains("/tmp/s2.jpg"))
        assertEquals("s2", vm.uiState.value.activeCard?.id)
    }

    @Test
    fun `gallery hydrates only its neighboring window and refreshes active weather`() = runTest(testDispatcher) {
        val area = WeatherArea(37.8, -122.4)
        val taps = (0 until 6).map { index ->
            SavedTap("s$index", "/tmp/s$index.jpg", CaptureMediaType.PHOTO, senderName = "Placeholder $index")
        }
        val readIds = mutableListOf<String>()
        val vm = PlaybackViewModel(
            source = PlaybackSource.GALLERY,
            savedTapRepository = FakeSavedTapRepository(),
            weatherRepository = FakeWeatherRepository { _, _ ->
                FlashWeather(18.0, "cloud.rain.fill", "Rain", isDaylight = true)
            },
            initialGalleryTaps = taps,
            metadataReader = { file, _ ->
                val id = file.nameWithoutExtension
                readIds.add(id)
                PlaybackMetadata(
                    senderName = "Hydrated $id",
                    weatherArea = area,
                    capturedAtEpochMs = 1_797_085_413_000L,
                )
            },
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        assertEquals(setOf("s0", "s1"), readIds.toSet())
        vm.onGalleryPageChanged(2)
        advanceUntilIdle()

        assertEquals(setOf("s0", "s1", "s2", "s3"), readIds.toSet())
        assertEquals("Hydrated s2", vm.uiState.value.activeCard?.metadata?.senderName)
        assertEquals("Rain", vm.uiState.value.activeWeather?.conditionDescription)
        assertEquals("Placeholder 4", vm.uiState.value.galleryCards[4].metadata.senderName)
        assertEquals("Placeholder 5", vm.uiState.value.galleryCards[5].metadata.senderName)
    }

    @Test
    fun `avatar name fallback is unique and missing local files use remote artwork`() {
        val tap = sampleTap("t1").copy(
            senderUid = null,
            metadata = PlaybackMetadata(senderName = "Alex"),
        )
        val trustedAvatarA = "https://lh3.googleusercontent.com/a/alex"
        val trustedAvatarB = "https://lh3.googleusercontent.com/a/alex-2"
        val duplicateNames = listOf(
            FlashUser("a", "Alex", avatarUrl = trustedAvatarA),
            FlashUser("b", "alex", avatarUrl = trustedAvatarB),
        )
        val ambiguous = PlaybackViewModel.hydrateInboxTap(
            tap = tap,
            friends = duplicateNames,
            localAvatarExists = { true },
        ) { _, _ -> null }
        assertNull(ambiguous.senderAvatarUrl)

        val friend = FlashUser(
            "a",
            "Alex",
            avatarUrl = trustedAvatarA,
            localAvatarPath = "/avatars/a.jpg",
        )
        val remote = PlaybackViewModel.hydrateInboxTap(
            tap = tap,
            friends = listOf(friend),
            localAvatarExists = { false },
        ) { _, _ -> null }
        assertEquals(trustedAvatarA, remote.senderAvatarUrl)
        val local = PlaybackViewModel.hydrateInboxTap(
            tap = tap,
            friends = listOf(friend),
            localAvatarExists = { it == "/avatars/a.jpg" },
        ) { _, _ -> null }
        assertEquals("/avatars/a.jpg", local.senderAvatarUrl)

        val untrustedFriend = friend.copy(avatarUrl = "https://attacker.example/tracker.png", localAvatarPath = null)
        val sanitized = PlaybackViewModel.hydrateInboxTap(
            tap = tap,
            friends = listOf(untrustedFriend),
            localAvatarExists = { false },
        ) { _, _ -> null }
        assertNull(sanitized.senderAvatarUrl)
    }

    @Test
    fun `map layout play services and settled camera limits are validated`() {
        assertFalse(hasSufficientMapLayoutForBounds(0, 300, 72))
        assertFalse(hasSufficientMapLayoutForBounds(144, 300, 72))
        assertFalse(hasSufficientMapLayoutForBounds(300, 144, 72))
        assertTrue(hasSufficientMapLayoutForBounds(145, 145, 72))
        assertFalse(hasSufficientMapLayoutForBounds(300, 300, -1))
        assertTrue(isGooglePlayServicesStatusUsable(ConnectionResult.SUCCESS))
        assertFalse(isGooglePlayServicesStatusUsable(ConnectionResult.SERVICE_MISSING))
        assertFalse(isGooglePlayServicesStatusUsable(ConnectionResult.SERVICE_DISABLED))

        val limited = PlaybackMapControlState(is3dEnabled = true, preferredTiltDegrees = 60f)
        assertEquals(limited, limited.reflectCameraLimit(observedZoom = 3f, actualPitchDegrees = 10f))
        val settled = limited.reflectCameraLimit(
            observedZoom = limited.zoom.googleZoom,
            actualPitchDegrees = 30f,
        )
        assertEquals(30f, settled.maxAllowedTiltDegrees, 0.001f)
        assertEquals(60f, settled.preferredTiltDegrees, 0.001f)
    }

    @Test
    fun `bounds fitting waits until the map fits both paddings`() {
        // 3x density: 64dp bottom content padding is 192px.
        val contentPaddingPx = 192
        val bothLocations = PlaybackMapControlState(framing = MapCameraFraming.BOTH_LOCATIONS)
        fun plan(widthPx: Int, heightPx: Int) = planPlaybackCamera(
            senderLat = 37.7749,
            senderLon = -122.4194,
            viewerLat = 37.8044,
            viewerLon = -122.2712,
            controlState = bothLocations,
            committedDragTilt = null,
            camera = ObservedPlaybackCamera(37.7749, -122.4194, 15f, 0f),
            mapWidthPx = widthPx,
            mapHeightPx = heightPx,
            contentPaddingHorizontalPx = 0,
            contentPaddingVerticalPx = contentPaddingPx,
        )

        // Not laid out yet, and a 34%-height split-screen pane: the raw height clears 2 * 72px but
        // the viewport left after the content padding does not.
        assertEquals(PlaybackCameraPlan.AwaitLayout, plan(widthPx = 0, heightPx = 0))
        assertEquals(PlaybackCameraPlan.AwaitLayout, plan(widthPx = 1080, heightPx = 300))
        assertEquals(PlaybackCameraPlan.AwaitLayout, plan(widthPx = 1080, heightPx = 336))
        assertEquals(
            PlaybackCameraPlan.FitBounds(37.7749, -122.4194, 37.8044, -122.2712, PLAYBACK_MAP_BOUNDS_PADDING_PX),
            plan(widthPx = 1080, heightPx = 337),
        )
        assertFalse(hasSufficientMapLayoutForBounds(1080, 300, 72, contentPaddingVerticalPx = 192))
        assertFalse(hasSufficientMapLayoutForBounds(300, 1080, 72, contentPaddingHorizontalPx = 157))
        assertTrue(hasSufficientMapLayoutForBounds(300, 1080, 72, contentPaddingHorizontalPx = 155))
    }

    @Test
    fun `changed sender coordinates retarget the camera even after a committed tilt drag`() {
        val tilted = PlaybackMapControlState(is3dEnabled = true, preferredTiltDegrees = 45f)
        val cameraOnOldSender = ObservedPlaybackCamera(
            lat = 37.7749,
            lon = -122.4194,
            zoom = tilted.zoom.googleZoom,
            bearing = tilted.effectiveBearingDegrees,
        )
        fun plan(senderLat: Double, senderLon: Double, committedDragTilt: Float?) = planPlaybackCamera(
            senderLat = senderLat,
            senderLon = senderLon,
            viewerLat = null,
            viewerLon = null,
            controlState = tilted,
            committedDragTilt = committedDragTilt,
            camera = cameraOnOldSender,
            mapWidthPx = 1080,
            mapHeightPx = 1920,
            contentPaddingHorizontalPx = 0,
            contentPaddingVerticalPx = 192,
        )

        // Same sender, camera already at the dragged pose: skip the redundant animation.
        assertEquals(PlaybackCameraPlan.AlreadyPositioned, plan(37.7749, -122.4194, committedDragTilt = 45f))
        val retargeted = PlaybackCameraPlan.FocusSender(
            lat = 40.7128,
            lon = -74.0060,
            zoom = tilted.zoom.googleZoom,
            tilt = 45f,
            bearing = tilted.effectiveBearingDegrees,
        )
        // The sender moved while the slider was dragged: the committed tilt must not pin the old target.
        assertEquals(retargeted, plan(40.7128, -74.0060, committedDragTilt = 45f))
        assertEquals(retargeted, plan(40.7128, -74.0060, committedDragTilt = null))
    }

    @Test
    fun `live maps consult play services on every check`() {
        var status = ConnectionResult.SERVICE_UPDATING
        var statusChecks = 0
        val readStatus = { statusChecks += 1; status }

        assertFalse(isGoogleMapsRuntimeReady(hasValidApiKey = { true }, playServicesStatus = readStatus))
        status = ConnectionResult.SUCCESS
        assertTrue(isGoogleMapsRuntimeReady(hasValidApiKey = { true }, playServicesStatus = readStatus))
        status = ConnectionResult.SERVICE_DISABLED
        assertFalse(isGoogleMapsRuntimeReady(hasValidApiKey = { true }, playServicesStatus = readStatus))
        assertEquals(3, statusChecks)

        status = ConnectionResult.SUCCESS
        assertFalse(isGoogleMapsRuntimeReady(hasValidApiKey = { false }, playServicesStatus = readStatus))
        assertEquals(3, statusChecks)
        assertFalse(
            isGoogleMapsRuntimeReady(
                hasValidApiKey = { true },
                playServicesStatus = { throw SecurityException("no package visibility") },
            ),
        )
    }

    @Test
    fun `loop gate requires active unpaused media and a resumed host`() {
        assertTrue(shouldPlayLoop(isActive = true, isPaused = false, isHostResumed = true))
        assertFalse(shouldPlayLoop(isActive = false, isPaused = false, isHostResumed = true))
        assertFalse(shouldPlayLoop(isActive = true, isPaused = true, isHostResumed = true))
        assertFalse(shouldPlayLoop(isActive = true, isPaused = false, isHostResumed = false))
    }

    @Test
    fun `timeline uses nonzero track offsets and actual container duration`() {
        val aligned = PlaybackTimelineAlignment.alignedTimeRange(
            videoRange = PlaybackTimeRangeUs(100_000L, 1_000_000L),
            audioRange = PlaybackTimeRangeUs(200_000L, 1_200_000L),
            containerDurationUs = 950_000L,
        )
        assertEquals(PlaybackTimeRangeUs(200_000L, 750_000L), aligned)
    }

    @Test
    fun `media export requires one confirmed published row`() {
        assertFalse(MediaStoreExporter.isPublicationConfirmed(0))
        assertFalse(MediaStoreExporter.isPublicationConfirmed(-1))
        assertFalse(MediaStoreExporter.isPublicationConfirmed(2))
        assertTrue(MediaStoreExporter.isPublicationConfirmed(1))
    }

    // -------------------------------------------------------------------------
    // Test Doubles
    // -------------------------------------------------------------------------

    private fun sampleTap(
        id: String,
        mediaType: CaptureMediaType = CaptureMediaType.PHOTO,
    ): InboxTap = InboxTap(
        id = id,
        filePath = "/tmp/$id.${if (mediaType == CaptureMediaType.VIDEO) "mp4" else "jpg"}",
        mediaType = mediaType,
        metadata = PlaybackMetadata(
            senderName = "Sender $id",
            groupName = "Friends",
            capturedAtEpochMs = 1_797_085_413_000L,
        ),
    )

    private class GatedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        var holdTasks: Boolean = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holdTasks) tasks.addLast(block) else block.run()
        }

        fun runNext() {
            check(tasks.isNotEmpty()) { "Expected a queued task" }
            tasks.removeFirst().run()
        }

        fun releaseTasks() {
            holdTasks = false
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private class DeferredMediaExporter(paths: List<String>) : PlaybackMediaExporter {
        val gates = paths.associateWith { CompletableDeferred<Unit>() }
        val started = mutableListOf<String>()
        val completed = mutableListOf<String>()

        override suspend fun export(file: File, mediaType: CaptureMediaType): ExportResult {
            started.add(file.path)
            gates.getValue(file.path).await()
            completed.add(file.path)
            return ExportResult.Success("content://media/test/${file.name}")
        }
    }

    private class FakeMessageRepository(initial: List<InboxTap>) : MessageRepository {
        private val _inboxTaps = MutableStateFlow(initial)
        override val inboxTaps: StateFlow<List<InboxTap>> = _inboxTaps.asStateFlow()
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        val consumedIds = mutableListOf<String>()

        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(_inboxTaps.value)

        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> {
            consumedIds.add(tapId)
            _inboxTaps.value = _inboxTaps.value.filterNot { it.id == tapId }
            return Result.success(Unit)
        }

        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }

    private class FakeSavedTapRepository(
        private val saveGate: CompletableDeferred<Unit>? = null,
        private val removeGate: CompletableDeferred<Unit>? = null,
    ) : SavedTapRepository {
        val savedPaths = linkedSetOf<String>()

        override suspend fun save(source: File): Result<File> {
            saveGate?.await()
            savedPaths.add(source.path)
            return Result.success(source)
        }

        override suspend fun contains(source: File): Boolean = savedPaths.contains(source.path)

        override suspend fun remove(source: File): Result<Unit> {
            removeGate?.await()
            savedPaths.remove(source.path)
            return Result.success(Unit)
        }

        override suspend fun removeAll(sources: List<File>): Result<Unit> {
            sources.forEach { savedPaths.remove(it.path) }
            return Result.success(Unit)
        }

        override suspend fun listItems(): Result<List<File>> =
            Result.success(savedPaths.map { File(it) })
    }

    private class FakeWeatherRepository(
        private val handler: suspend (WeatherArea, Long) -> FlashWeather?,
    ) : WeatherRepository {
        override suspend fun lookupHourlyWeather(
            area: WeatherArea,
            capturedAtEpochMs: Long,
        ): Result<FlashWeather?> = Result.success(handler(area, capturedAtEpochMs))
    }

    private class FakeMediaExporter(
        private val result: ExportResult,
    ) : PlaybackMediaExporter {
        override suspend fun export(file: File, mediaType: CaptureMediaType): ExportResult = result
    }
}
