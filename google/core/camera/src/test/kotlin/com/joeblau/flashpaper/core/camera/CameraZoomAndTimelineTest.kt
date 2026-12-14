package com.joeblau.flashpaper.core.camera

import com.joeblau.flashpaper.core.model.Constants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class CameraZoomAndTimelineTest {

    @Test
    fun tripleDualWideAndSingleWideZoomProfilesMatchAppleParity() {
        // Triple camera: 0.5x Ultra Wide, 1x Wide, 5x Telephoto.
        val triple = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 120.0f,
            formatMaxZoomFactor = 120.0f,
            displayMultiplier = 0.5f,
            switchOverFactors = listOf(2.0f, 10.0f),
            hasUltraWideConstituent = true,
        )
        assertTrue(triple.supportsZoom)
        assertEquals(1.0f, triple.minZoomFactor, 1e-5f)
        assertEquals(2.0f, triple.defaultZoomFactor, 1e-5f)
        assertEquals(0.5f, triple.displayZoom(1.0f), 1e-5f)
        assertEquals(1.0f, triple.displayZoom(2.0f), 1e-5f)
        assertEquals(5.0f, triple.displayZoom(10.0f), 1e-5f)
        assertEquals(30.0f, triple.maxZoomFactor, 1e-5f) // 15x display ceiling = 3x beyond 5x tele
        assertEquals(listOf(1.0f, 2.0f, 4.0f, 10.0f), triple.opticalPresetFactors)
        assertEquals(2.0f, triple.nextOpticalPreset(after = 1.0f), 1e-5f)
        assertEquals(4.0f, triple.nextOpticalPreset(after = 2.0f), 1e-5f)
        assertEquals(10.0f, triple.nextOpticalPreset(after = 4.0f), 1e-5f)
        assertEquals(1.0f, triple.nextOpticalPreset(after = 10.0f), 1e-5f) // wraps to 0.5x

        // Dual Wide camera: 0.5x Ultra Wide + 1x Wide -> default must be 2.0 (1x Wide), not 1.0.
        val dualWide = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 20.0f,
            formatMaxZoomFactor = 20.0f,
            displayMultiplier = 0.5f,
            switchOverFactors = listOf(2.0f),
            hasUltraWideConstituent = true,
        )
        assertEquals(2.0f, dualWide.defaultZoomFactor, 1e-5f)
        assertEquals(listOf(1.0f, 2.0f, 4.0f), dualWide.opticalPresetFactors)

        // Single Wide camera: 1x Wide -> 2x optical crop -> 10x max.
        val singleWide = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 10.0f,
            formatMaxZoomFactor = 10.0f,
            displayMultiplier = 1.0f,
            switchOverFactors = emptyList(),
            hasUltraWideConstituent = false,
        )
        assertEquals(1.0f, singleWide.defaultZoomFactor, 1e-5f)
        assertEquals(10.0f, singleWide.maxZoomFactor, 1e-5f)
        assertEquals(listOf(1.0f, 2.0f), singleWide.opticalPresetFactors)

        // High telephoto (10x optical) caps cleanly at 24x maxAllowedDisplayZoom (raw 48.0).
        val periscope = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 200.0f,
            formatMaxZoomFactor = 200.0f,
            displayMultiplier = 0.5f,
            switchOverFactors = listOf(2.0f, 20.0f),
            hasUltraWideConstituent = true,
        )
        assertEquals(48.0f, periscope.maxZoomFactor, 1e-5f)
        assertEquals(24.0f, periscope.displayZoom(periscope.maxZoomFactor), 1e-5f)
    }

    @Test
    fun fromCameraXMapsAndroidMultiLensZoomRatiosAndFocalLengths() {
        val pixelPro = CameraZoomProfile.fromCameraX(
            minZoomRatio = 0.5f,
            maxZoomRatio = 30.0f,
            physicalFocalLengthsMm = listOf(2.2f, 4.4f, 22.0f),
        )
        assertEquals(0.5f, pixelPro.displayMultiplier, 1e-5f)
        assertEquals(1.0f, pixelPro.minZoomFactor, 1e-5f)
        assertEquals(2.0f, pixelPro.defaultZoomFactor, 1e-5f)
        assertEquals(30.0f, pixelPro.maxZoomFactor, 1e-5f)
        assertEquals(listOf(1.0f, 2.0f, 4.0f, 10.0f), pixelPro.opticalPresetFactors)
        assertEquals(listOf(2.0f, 10.0f), pixelPro.switchOverFactors)
        assertEquals(0.5f, pixelPro.cameraXZoomRatio(1.0f), 1e-5f)
        assertEquals(1.0f, pixelPro.cameraXZoomRatio(2.0f), 1e-5f)
        assertEquals(5.0f, pixelPro.cameraXZoomRatio(10.0f), 1e-5f)
        assertEquals(4.0f, pixelPro.rawFactor(2.0f), 1e-5f)
        assertEquals("0.5x", pixelPro.formatDisplayZoom(1.0f))
        assertEquals("1x", pixelPro.formatDisplayZoom(2.0f))
        assertEquals("5x", pixelPro.formatDisplayZoom(10.0f))

        val singleCamera = CameraZoomProfile.fromCameraX(
            minZoomRatio = 1.0f,
            maxZoomRatio = 8.0f,
        )
        assertEquals(1.0f, singleCamera.defaultZoomFactor, 1e-5f)
        assertEquals(8.0f, singleCamera.maxZoomFactor, 1e-5f)
        assertEquals(listOf(1.0f, 2.0f), singleCamera.opticalPresetFactors)
    }

    @Test
    fun logarithmicVerticalDragAndPinchZoomContinuityAcrossSwitchOvers() {
        val triple = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 120.0f,
            formatMaxZoomFactor = 120.0f,
            displayMultiplier = 0.5f,
            switchOverFactors = listOf(2.0f, 8.0f),
            hasUltraWideConstituent = true,
        )

        var zoom = triple.minZoomFactor
        val expectedStepRatio = 2.0.pow(1.0 / CameraZoomProfile.DEFAULT_POINTS_PER_DOUBLING.toDouble())
        var switchOversCrossed = 0

        repeat(800) {
            val next = triple.zoomFactor(from = zoom, verticalDeltaDp = -1.0f)
            if (next < triple.maxZoomFactor) {
                val ratio = next.toDouble() / zoom.toDouble()
                assertTrue("Expected constant log ratio, got $ratio", abs(ratio - expectedStepRatio) < 1e-5)
            }
            if (triple.didCrossSwitchOver(from = zoom, to = next)) {
                switchOversCrossed += 1
            }
            zoom = next
        }

        // Crosses 0.5x -> 1x (raw 2.0) and 1x -> 4x (raw 8.0) exactly once each.
        assertEquals(2, switchOversCrossed)
        assertTrue(zoom > 16.0f)

        // Reversing direction at floor has zero dead zone.
        val atFloor = triple.zoomFactor(from = triple.minZoomFactor, verticalDeltaDp = 400f)
        assertEquals(triple.minZoomFactor, atFloor, 1e-5f)
        val nudgedUp = triple.zoomFactor(from = atFloor, verticalDeltaDp = -5f)
        assertTrue(nudgedUp > triple.minZoomFactor)

        // Round-trip drag up 180dp and back down 180dp returns exactly to start.
        val doubled = triple.zoomFactor(from = 2.0f, verticalDeltaDp = -180f)
        assertEquals(4.0f, doubled, 1e-5f)
        val returned = triple.zoomFactor(from = doubled, verticalDeltaDp = 180f)
        assertEquals(2.0f, returned, 1e-5f)

        // Pinch scaling & clamping & non-finite safety.
        val pinched = triple.zoomFactor(from = 2.0f, pinchScaleDelta = 1.5f)
        assertEquals(3.0f, pinched, 1e-5f)
        assertEquals(2.0f, triple.zoomFactor(from = pinched, pinchScaleDelta = 2.0f / 3.0f), 1e-5f)
        assertEquals(triple.maxZoomFactor, triple.zoomFactor(from = triple.maxZoomFactor, pinchScaleDelta = 1.1f), 1e-5f)
        assertEquals(2.0f, triple.zoomFactor(from = 2.0f, pinchScaleDelta = -1.0f), 1e-5f)
        assertEquals(2.0f, triple.zoomFactor(from = 2.0f, verticalDeltaDp = Float.NaN), 1e-5f)
    }

    @Test
    fun zoomDeltaCoalescerAndExponentialRampBehavior() {
        val coalescer = ZoomDeltaCoalescer()
        assertTrue(coalescer.enqueueVerticalDrag(-20f))
        assertFalse(coalescer.enqueueVerticalDrag(-15f))
        assertFalse(coalescer.enqueuePinch(1.2f))
        assertFalse(coalescer.enqueuePinch(1.5f))

        val drained = coalescer.drain()
        assertFalse(drained.isEmpty)
        assertEquals(-35f, drained.verticalDeltaDp, 1e-5f)
        assertEquals(1.8f, drained.pinchScale, 1e-5f)
        assertTrue(coalescer.drain().isEmpty)

        // Exponential ramp at 8 doublings/sec: 1x -> 2x takes 125ms; 4x -> 1x takes 250ms.
        assertEquals(125L, ExponentialZoomRamp.durationMs(1.0f, 2.0f))
        assertEquals(1.0f, ExponentialZoomRamp.valueAt(1.0f, 2.0f, elapsedMs = 0L), 1e-5f)
        assertEquals(
            2.0.pow(8.0 * 0.062).toFloat(),
            ExponentialZoomRamp.valueAt(1.0f, 2.0f, elapsedMs = 62L),
            1e-4f,
        )
        assertEquals(2.0f, ExponentialZoomRamp.valueAt(1.0f, 2.0f, elapsedMs = 125L), 1e-5f)
        assertEquals(2.0f, ExponentialZoomRamp.valueAt(1.0f, 2.0f, elapsedMs = 500L), 1e-5f)

        assertEquals(250L, ExponentialZoomRamp.durationMs(4.0f, 1.0f))
        assertEquals(2.0f, ExponentialZoomRamp.valueAt(4.0f, 1.0f, elapsedMs = 125L), 1e-4f)
        assertEquals(1.0f, ExponentialZoomRamp.valueAt(4.0f, 1.0f, elapsedMs = 250L), 1e-5f)
    }

    @Test
    fun orientationPolicyPortraitDeliveryBudgetAndAudioSettings() {
        assertEquals(0, CameraOrientationPolicy.normalizedAngle(0f))
        assertEquals(90, CameraOrientationPolicy.normalizedAngle(90f))
        assertEquals(180, CameraOrientationPolicy.normalizedAngle(180f))
        assertEquals(270, CameraOrientationPolicy.normalizedAngle(270f))
        assertEquals(0, CameraOrientationPolicy.normalizedAngle(360f))
        assertEquals(270, CameraOrientationPolicy.normalizedAngle(-90f))
        assertEquals(90, CameraOrientationPolicy.normalizedAngle(450f))
        assertEquals(0, CameraOrientationPolicy.normalizedAngle(Float.NaN))

        val allRatios = SensorAspectRatio.entries
        assertEquals(SensorAspectRatio.RATIO_16_9, CameraOrientationPolicy.preferredSensorAspectRatio(allRatios, 90f))
        assertEquals(SensorAspectRatio.RATIO_16_9, CameraOrientationPolicy.preferredSensorAspectRatio(allRatios, 270f))
        assertEquals(SensorAspectRatio.RATIO_9_16, CameraOrientationPolicy.preferredSensorAspectRatio(allRatios, 0f))
        assertEquals(SensorAspectRatio.RATIO_9_16, CameraOrientationPolicy.preferredSensorAspectRatio(allRatios, 180f))
        assertNull(CameraOrientationPolicy.preferredSensorAspectRatio(emptyList(), 90f))

        // 1920x1080, 1440x1920, and 1920x1920 all normalize to 1080x1920 with 5 Mbps HEVC 30fps delivery cap.
        val hevcCapped = CameraOrientationPolicy.portraitVideoConfig(
            sourceWidth = 1920,
            sourceHeight = 1080,
            codec = VideoCodec.HEVC,
            averageBitRateBps = 7_651_584,
            frameRateFps = 30,
            maxKeyFrameIntervalFrames = 60,
        )
        assertEquals(1080, hevcCapped.width)
        assertEquals(1920, hevcCapped.height)
        assertEquals(5_000_000, hevcCapped.averageBitRateBps)
        assertEquals(30, hevcCapped.maxKeyFrameIntervalFrames)
        assertFalse(hevcCapped.allowBFrames)
        assertTrue(hevcCapped.scalingModeAspectFill)

        for (w in listOf(1920, 1440)) {
            val cropped = CameraOrientationPolicy.portraitVideoConfig(w, 1920)
            assertEquals(1080, cropped.width)
            assertEquals(1920, cropped.height)
        }
        val small = CameraOrientationPolicy.portraitVideoConfig(320, 180)
        assertEquals(180, small.width)
        assertEquals(320, small.height)

        // Lower bitrates, 60fps, and H.264 preserve bitrate unchanged.
        assertEquals(3_000_000, CameraOrientationPolicy.portraitVideoConfig(1920, 1080, VideoCodec.HEVC, 3_000_000, 30).averageBitRateBps)
        assertEquals(7_651_584, CameraOrientationPolicy.portraitVideoConfig(1920, 1080, VideoCodec.HEVC, 7_651_584, 60).averageBitRateBps)
        assertEquals(7_651_584, CameraOrientationPolicy.portraitVideoConfig(1920, 1080, VideoCodec.H264, 7_651_584, 30).averageBitRateBps)

        assertEquals(0, CameraOrientationPolicy.residualRotationAngle(90f, 90f))
        assertEquals(90, CameraOrientationPolicy.residualRotationAngle(90f, 0f))
        assertEquals(270, CameraOrientationPolicy.residualRotationAngle(0f, 90f))
        assertTrue(CameraOrientationPolicy.isPortraitFrame(1080, 1920, 0f))
        assertFalse(CameraOrientationPolicy.isPortraitFrame(1920, 1080, 0f))
        assertTrue(CameraOrientationPolicy.isPortraitFrame(1920, 1080, 90f))

        // AAC high-fidelity upgrades & single bitrate key preservation.
        val mono = CameraOrientationPolicy.highFidelityAudioConfig(
            RecordingAudioConfig(codec = AudioCodec.AAC, channels = 1, totalBitRateBps = 64_000),
        )
        assertEquals(128_000, mono.totalBitRateBps)

        val stereo = CameraOrientationPolicy.highFidelityAudioConfig(
            RecordingAudioConfig(codec = AudioCodec.AAC, channels = 2, totalBitRateBps = 96_000),
        )
        assertEquals(256_000, stereo.totalBitRateBps)

        val vbr = CameraOrientationPolicy.highFidelityAudioConfig(
            RecordingAudioConfig(
                codec = AudioCodec.AAC,
                channels = 1,
                totalBitRateBps = 64_000,
                bitRatePerChannelBps = 96_000,
                isVariableBitRate = true,
            ),
        )
        assertNull(vbr.totalBitRateBps)
        assertEquals(128_000, vbr.bitRatePerChannelBps)

        val pcm = CameraOrientationPolicy.highFidelityAudioConfig(
            RecordingAudioConfig(codec = AudioCodec.PCM, totalBitRateBps = null),
        )
        assertNull(pcm.totalBitRateBps)
    }

    @Test
    fun prerollRingBufferEvictsByRollingWindowCapsAndMusicSyncOverride() {
        val t0 = 10_000_000L
        val evicted = mutableListOf<Int>()
        val buffer = PrerollRingBuffer<Int>(
            pressedAtUs = t0,
            onEvict = { evicted.add(it.payload) },
        )

        // Samples before touch-down are rejected.
        assertFalse(buffer.append(PrerollFrame(t0 - 1_000L, 33_333L, isVideo = true, payload = -1)))
        assertTrue(buffer.isEmpty())

        // Append 70 video frames spanning 2.3s (33.3ms each) -> rolling 1.25s window keeps only latest ~38 frames.
        for (i in 0 until 70) {
            assertTrue(
                buffer.append(
                    PrerollFrame(
                        presentationTimeUs = t0 + i * 33_333L,
                        durationUs = 33_333L,
                        isVideo = true,
                        payload = i,
                    ),
                ),
            )
        }
        assertTrue(buffer.videoFrameCount <= PrerollRingBuffer.MAX_VIDEO_FRAMES)
        assertTrue(evicted.isNotEmpty())
        val drained = buffer.drain()
        assertTrue(buffer.isEmpty())
        assertTrue(drained.last().presentationTimeUs - drained.first().presentationTimeUs <= PrerollRingBuffer.MAX_WINDOW_US)

        // Music Sync overrideStartUs discards pre-music preroll frames cleanly.
        val musicBuffer = PrerollRingBuffer<Int>(pressedAtUs = t0)
        for (i in 0..12) {
            musicBuffer.append(PrerollFrame(t0 + i * 33_333L, 33_333L, isVideo = true, payload = i))
        }
        val musicStart = t0 + 11 * 33_333L
        val postMusic = musicBuffer.drain(overrideStartUs = musicStart)
        assertEquals(listOf(11, 12), postMusic.map { it.payload })

        // Video frame cap (60) triggers even within a short window (< 1.25s).
        val cappedBuffer = PrerollRingBuffer<Int>(pressedAtUs = t0)
        for (i in 0 until 80) {
            cappedBuffer.append(PrerollFrame(t0 + i * 10_000L, 10_000L, isVideo = true, payload = i))
        }
        assertEquals(PrerollRingBuffer.MAX_VIDEO_FRAMES, cappedBuffer.videoFrameCount)
        cappedBuffer.discard()
        assertTrue(cappedBuffer.isEmpty())
    }

    @Test
    fun flipGapTimelineAlignerCutsFlipGapsTracksSegmentsAndSyncsAudio() {
        val aligner = FlipGapTimelineAligner()
        val frameStepUs = 33_333L
        val t0 = 1_000_000L
        aligner.begin(t0)

        var acceptedVideos = 0
        val flushedAudioOutputs = mutableListOf<FlushedAudioSample>()

        // Frames 0..7, then a 7-frame (233ms > 80ms) camera-flip hole (8..14), then frames 15..23.
        for (index in 0 until 24) {
            val ts = t0 + index * frameStepUs
            if (index !in 8 until 15) {
                val decision = aligner.onVideoSample(ts, frameStepUs)
                assertTrue(decision is AlignedVideoDecision.Accepted)
                val accepted = decision as AlignedVideoDecision.Accepted
                acceptedVideos += 1
                flushedAudioOutputs.addAll(accepted.flushedAudio)

                if (index == 15) {
                    // Gap between frame 7 end (8 * step) and frame 15 start (15 * step) = 7 * step = 233_331us.
                    assertEquals(7 * frameStepUs, accepted.cutGapUs)
                    // Output timestamp shifts earlier to seamlessly meet frame 7 end.
                    assertEquals(t0 + 8 * frameStepUs, accepted.outputPresentationTimeUs)
                }
            }
            flushedAudioOutputs.addAll(aligner.onAudioSample(ts, payloadId = index.toLong()))
        }

        assertEquals(17, acceptedVideos)
        val validation = aligner.validateForFinish(hasAudioTrack = true)
        assertEquals(FinishValidationStatus.VALID, validation.status)
        assertEquals(17 * frameStepUs, validation.outputDurationUs)
        assertEquals(2, validation.segments.size)

        // Segment 0: 0..8 frames
        assertEquals(0L, validation.segments[0].outputStartUs)
        assertEquals(0L, validation.segments[0].sourceOffsetUs)
        assertEquals(8 * frameStepUs, validation.segments[0].durationUs)

        // Segment 1: continues immediately in output time, jumps +7 frames in source/song clock!
        assertEquals(8 * frameStepUs, validation.segments[1].outputStartUs)
        assertEquals(15 * frameStepUs, validation.segments[1].sourceOffsetUs)
        assertEquals(9 * frameStepUs, validation.segments[1].durationUs)

        // Audio inside the camera-flip gap (8..14) must have been discarded, never causing A/V drift.
        val flushedIds = flushedAudioOutputs.map { it.payloadId }
        for (gapId in 8L..14L) {
            assertFalse("Audio sample $gapId inside flip gap should be cut", gapId in flushedIds)
        }
        assertTrue(0L in flushedIds)
        assertTrue(15L in flushedIds)
        // Output audio timestamps remain strictly monotonic.
        for (i in 1 until flushedAudioOutputs.size) {
            assertTrue(flushedAudioOutputs[i].outputPresentationTimeUs > flushedAudioOutputs[i - 1].outputPresentationTimeUs)
        }
    }

    @Test
    fun flipGapAlignerValidationRejectsEmptyAndMissingAudioAndRespectsReleaseDuringGap() {
        val emptyAligner = FlipGapTimelineAligner()
        assertEquals(FinishValidationStatus.NO_FRAMES, emptyAligner.validateForFinish(hasAudioTrack = false).status)

        val noAudioAligner = FlipGapTimelineAligner()
        noAudioAligner.begin(0L)
        noAudioAligner.onVideoSample(0L, 33_333L)
        assertEquals(FinishValidationStatus.NO_AUDIO, noAudioAligner.validateForFinish(hasAudioTrack = true).status)
        assertEquals(FinishValidationStatus.VALID, noAudioAligner.validateForFinish(hasAudioTrack = false).status)

        // Releasing during a flip gap trims cleanly at pre-gap video end (8 frames).
        val releaseInGap = FlipGapTimelineAligner()
        val step = 33_333L
        releaseInGap.begin(0L)
        for (i in 0 until 12) {
            val ts = i * step
            if (i < 8) releaseInGap.onVideoSample(ts, step)
            releaseInGap.onAudioSample(ts, i.toLong())
        }
        releaseInGap.release(11 * step)
        val result = releaseInGap.validateForFinish(hasAudioTrack = true)
        assertEquals(FinishValidationStatus.VALID, result.status)
        assertEquals(8 * step, result.outputDurationUs)
        assertEquals(1, result.segments.size)
    }

    @Test
    fun movieTimelineAlignmentTrimsOverhangsAndComputesSeamlessRepeats() {
        val video = TimeRangeUs(startUs = 0L, durationUs = 2_950_000L)
        val audio = TimeRangeUs(startUs = 20_000L, durationUs = 3_080_000L)
        val aligned = MovieTimelineAlignment.alignedTimeRange(
            videoRange = video,
            audioRange = audio,
            containerDurationUs = 3_100_000L,
        )
        assertEquals(20_000L, aligned?.startUs)
        assertEquals(2_930_000L, aligned?.durationUs)

        // Short audio trims silent video tail.
        val shortAudio = TimeRangeUs(startUs = 0L, durationUs = 2_800_000L)
        val trimmed = MovieTimelineAlignment.alignedTimeRange(
            videoRange = video,
            audioRange = shortAudio,
            containerDurationUs = video.durationUs,
        )
        assertEquals(0L, trimmed?.startUs)
        assertEquals(2_800_000L, trimmed?.durationUs)

        assertEquals(20, MovieTimelineAlignment.seamlessRepeatCount(3_000_000L))
        assertEquals(6, MovieTimelineAlignment.seamlessRepeatCount(10_000_000L))
        assertEquals(32, MovieTimelineAlignment.seamlessRepeatCount(500_000L))
        assertEquals(1, MovieTimelineAlignment.seamlessRepeatCount(10_000L))
    }

    @Test
    fun recordingCountdownEnforces10SecondCapAnd7s8s9sWarningTicks() {
        val start = 50_000L
        val tracker = RecordingCountdownTracker(startedAtMs = start)
        assertEquals(Constants.MAX_VIDEO_DURATION_MS, tracker.maxDurationMs)
        assertEquals(listOf(7_000L, 8_000L, 9_000L), RecordingCountdownTracker.DEFAULT_WARNING_THRESHOLDS_MS)

        assertEquals(0f, tracker.progressFraction(start), 1e-5f)
        assertEquals(10_000L, tracker.remainingMs(start))
        assertEquals(7_000L, tracker.nextTickDelayMs(0L))
        assertTrue(tracker.consumeWarningTicks(6_999L).isEmpty())

        // Exact warning ticks at 7s, 8s, 9s emitted once each.
        assertEquals(listOf(7_000L), tracker.consumeWarningTicks(7_000L))
        assertTrue(tracker.consumeWarningTicks(7_500L).isEmpty())
        assertEquals(500L, tracker.nextTickDelayMs(7_500L))

        assertEquals(listOf(8_000L), tracker.consumeWarningTicks(8_000L))
        assertEquals(1_000L, tracker.nextTickDelayMs(8_000L))

        assertEquals(listOf(9_000L), tracker.consumeWarningTicks(9_000L))
        assertEquals(1_000L, tracker.nextTickDelayMs(9_000L))

        assertFalse(tracker.isExpired(start + 9_999L))
        assertTrue(tracker.isExpired(start + 10_000L))
        assertEquals(1f, tracker.progressFraction(start + 10_000L), 1e-5f)
        assertEquals(1f, tracker.progressFraction(start + 12_000L), 1e-5f)
        assertNull(tracker.nextTickDelayMs(10_000L))

        // Catch-up jump from 0ms to 8_500ms emits both 7s and 8s once, then 9_200ms emits 9s.
        val jumpTracker = RecordingCountdownTracker(startedAtMs = 0L)
        assertEquals(listOf(7_000L, 8_000L), jumpTracker.consumeWarningTicks(8_500L))
        assertEquals(listOf(9_000L), jumpTracker.consumeWarningTicks(9_200L))
    }

    @Test
    fun videoTrackLayoutOverlayGeometryAndRecordingMeterMath() {
        val portraitRotated = VideoTrackLayout.computeUprightLayout(1920, 1080, 90)
        assertEquals(1080, portraitRotated.renderWidth)
        assertEquals(1920, portraitRotated.renderHeight)
        assertEquals(90, portraitRotated.rotationDegrees)
        assertTrue(portraitRotated.isPortrait9By16)

        val landscapeUnrotated = VideoTrackLayout.computeUprightLayout(1920, 1080, 0)
        assertEquals(1920, landscapeUnrotated.renderWidth)
        assertEquals(1080, landscapeUnrotated.renderHeight)
        assertFalse(landscapeUnrotated.isPortrait9By16)

        val photoRect = VideoTrackLayout.computeCenteredOverlayRect(
            canvasWidth = 1080,
            canvasHeight = 1920,
            overlayWidth = 540,
            overlayHeight = 480,
            fitMode = OverlayFitMode.FIT_WIDTH_CENTER_VERTICAL,
        )
        assertEquals(0f, photoRect.left, 1e-4f)
        assertEquals(480f, photoRect.top, 1e-4f)
        assertEquals(1080f, photoRect.width, 1e-4f)
        assertEquals(960f, photoRect.height, 1e-4f)

        val videoRect = VideoTrackLayout.computeCenteredOverlayRect(
            canvasWidth = 1080,
            canvasHeight = 1920,
            overlayWidth = 1080,
            overlayHeight = 1080,
            fitMode = OverlayFitMode.FIT_INSIDE_CENTER,
        )
        assertEquals(0f, videoRect.left, 1e-4f)
        assertEquals(420f, videoRect.top, 1e-4f)
        assertEquals(1080f, videoRect.width, 1e-4f)
        assertEquals(1080f, videoRect.height, 1e-4f)

        assertEquals(0f, RecordingMeterMath.fraction(-1f), 1e-5f)
        assertEquals(0.5f, RecordingMeterMath.fraction(5_000f), 1e-5f)
        assertEquals(1f, RecordingMeterMath.fraction(10_500f), 1e-5f)
    }

    @Test
    fun meterAdvancesLinearlyAtEachRefreshRate() {
        for (hz in listOf(60, 90, 120)) {
            val frames = hz * 10
            for (frame in 0..frames) {
                val elapsedMs = frame * 1_000f / hz
                assertEquals(frame.toFloat() / frames, RecordingMeterMath.fraction(elapsedMs), 1e-6f)
            }
        }
    }
}
