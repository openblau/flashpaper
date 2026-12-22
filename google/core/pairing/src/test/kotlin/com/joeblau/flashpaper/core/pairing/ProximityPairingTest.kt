package com.joeblau.flashpaper.core.pairing

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ProximityPairingTest {
    @Test
    fun directPairingUsesTheNearbyIosVerificationCode() {
        val token = "nearby authentication test token".encodeToByteArray()
        assertEquals("BMVHC", PhonePairingWire.verificationCode(token))
        val webSafe = byteArrayOf(-5, -1, -2, 119) + ByteArray(28)
        assertEquals("-__-D", PhonePairingWire.verificationCode(webSafe))
        assertNull(PhonePairingWire.verificationCode(null))
        assertNull(PhonePairingWire.verificationCode(token.copyOf(31)))
        assertNull(PhonePairingWire.verificationCode(token.copyOf(33)))
    }

    @Test
    fun directPairingMatchesIosAndRejectsInvalidPublicKeys() {
        val own = ByteArray(32) { 1 }
        val peer = ByteArray(32) { it.toByte() }
        val frame = "FPD1".encodeToByteArray() + peer
        assertEquals("com.joeblau.flashpaper.device.v1", PhonePairingWire.SERVICE)
        assertTrue(PhonePairingWire.supports(PhonePairingWire.IOS))
        assertTrue(PhonePairingWire.supports(PhonePairingWire.ANDROID))
        assertFalse(PhonePairingWire.supports("other"))
        assertArrayEquals(frame, PhonePairingWire.identity(peer))
        assertArrayEquals(peer, PhonePairingWire.readIdentity(frame, own))
        assertNull(PhonePairingWire.readIdentity(frame, peer))
        assertNull(PhonePairingWire.readIdentity(frame.copyOf(35), own))
        assertNull(PhonePairingWire.readIdentity("FPD1".encodeToByteArray() + ByteArray(32), own))
        assertArrayEquals("FPA1".encodeToByteArray() + peer, PhonePairingWire.receipt(peer))
        assertNull(PhonePairingWire.readIdentity(PhonePairingWire.receipt(peer), own))
    }


    @After
    fun tearDown() {
        FlashpaperNfcHceRegistry.clearActiveOffer()
    }

    // MARK: - ProximityTapDetector & Proximity Bloom Curve

    @Test
    fun proximityDetectorInvalidReadingsDoNotMutateState() {
        val detector = ProximityTapDetector()
        val invalidSamples = listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -0.5f)
        for (sample in invalidSamples) {
            val reading = detector.record(distanceMeters = sample, timestampMs = 1_000L)
            assertEquals(0f, reading.distanceMeters, 1e-6f)
            assertEquals(0f, reading.closeness, 1e-6f)
            assertEquals(PairingZone.FAR, reading.zone)
            assertFalse(reading.didTriggerTap)
            assertFalse(reading.didStepUpHapticZone)
            assertFalse(detector.hasTriggered)
        }
    }

    @Test
    fun proximityDetectorBloomCurveAndMultiZoneTransitions() {
        val detector = ProximityTapDetector()
        var now = 1_800_000_000_000L

        // Beyond 65cm -> closeness 0, FAR
        val far = detector.record(0.90f, now)
        assertEquals(0f, far.closeness, 1e-5f)
        assertEquals(PairingZone.FAR, far.zone)
        assertFalse(far.didTriggerTap)
        assertFalse(far.didStepUpHapticZone)

        // Exact 65cm outer boundary -> closeness 0, FAR
        now += 100L
        val boundary = detector.record(0.65f, now)
        assertEquals(0f, boundary.closeness, 1e-5f)
        assertEquals(PairingZone.FAR, boundary.zone)

        // 40cm -> closeness = (0.65 - 0.40) / 0.47 = ~0.5319 -> APPROACHING (>= 0.45), triggers zone step-up
        now += 100L
        val approaching1 = detector.record(0.40f, now)
        assertEquals((0.65f - 0.40f) / 0.47f, approaching1.closeness, 1e-4f)
        assertEquals(PairingZone.APPROACHING, approaching1.zone)
        assertTrue(approaching1.didStepUpHapticZone)
        assertFalse(approaching1.didTriggerTap)

        // Staying inside APPROACHING does not re-trigger haptic pulse
        now += 100L
        val approaching2 = detector.record(0.36f, now)
        assertEquals(PairingZone.APPROACHING, approaching2.zone)
        assertFalse(approaching2.didStepUpHapticZone)

        // 25cm -> closeness = (0.65 - 0.25) / 0.47 = ~0.8511 -> CLOSE (>= 0.78), triggers zone step-up
        now += 100L
        val close = detector.record(0.25f, now)
        assertEquals((0.65f - 0.25f) / 0.47f, close.closeness, 1e-4f)
        assertEquals(PairingZone.CLOSE, close.zone)
        assertTrue(close.didStepUpHapticZone)
        assertFalse(close.didTriggerTap)

        // Verify PairingUiSnapshot bloom curves match Apple's TopProximityGlowView math 1:1
        val snapshot = PairingUiSnapshot(
            mode = PairingMode.SHARE,
            state = PairingState.NEARBY,
            zone = close.zone,
            distanceMeters = close.distanceMeters,
            proximityBloom = close.closeness,
            uwbAvailable = true,
            isPeerConnected = true,
        )
        assertEquals(0.20f + 0.80f * close.closeness, snapshot.topGlowAlpha, 1e-5f)
        assertEquals(1.0f + 0.35f * close.closeness, snapshot.topGlowScale, 1e-5f)
        assertEquals(1.0f + 0.14f * close.closeness, snapshot.iconBadgeScale, 1e-5f)
        assertEquals("25 cm — bring tops together", snapshot.distancePillText)

        // Backing out to FAR and re-approaching re-arms haptic zone step-ups
        now += 100L
        val retreat = detector.record(0.55f, now)
        assertEquals(PairingZone.FAR, retreat.zone)
        assertFalse(retreat.didStepUpHapticZone)

        now += 100L
        val reApproach = detector.record(0.38f, now)
        assertEquals(PairingZone.APPROACHING, reApproach.zone)
        assertTrue(reApproach.didStepUpHapticZone)
    }

    @Test
    fun proximityDetectorDebouncedTapRequiresTwoConsecutiveReadingsWithinGap() {
        val detector = ProximityTapDetector()
        val t0 = 1_800_000_000_000L

        // First reading inside 18cm waits for confirmation
        val first = detector.record(0.16f, t0)
        assertFalse(first.didTriggerTap)
        assertFalse(detector.hasTriggered)
        assertEquals(PairingZone.CLOSE, first.zone)

        // Second reading after gap (> 1200ms) restarts confirmation counter
        val late = detector.record(0.16f, t0 + 1_500L)
        assertFalse(late.didTriggerTap)
        assertFalse(detector.hasTriggered)

        // Stepping outside 18cm resets consecutive counter
        val steppedBack = detector.record(0.22f, t0 + 1_700L)
        assertFalse(steppedBack.didTriggerTap)

        val fresh1 = detector.record(0.17f, t0 + 1_900L)
        assertFalse(fresh1.didTriggerTap)

        // Second consecutive reading within 1200ms triggers tap!
        val fresh2 = detector.record(0.15f, t0 + 2_200L)
        assertTrue(fresh2.didTriggerTap)
        assertTrue(detector.hasTriggered)
        assertEquals(1.0f, fresh2.closeness, 1e-6f)
        assertEquals(PairingZone.TAP_THRESHOLD, fresh2.zone)
    }

    @Test
    fun proximityDetectorInstantTapTriggersImmediatelyAt12cmAnd13cm() {
        for (distance in listOf(0.10f, 0.12f, 0.13f)) {
            val detector = ProximityTapDetector()
            val reading = detector.record(distance, timestampMs = 5_000L)
            assertTrue("Expected instant tap at ${distance}m", reading.didTriggerTap)
            assertTrue(detector.hasTriggered)
            assertEquals(1.0f, reading.closeness, 1e-6f)
            assertEquals(PairingZone.TAP_THRESHOLD, reading.zone)
        }
    }

    @Test
    fun proximityDetectorHysteresisLatchPreventsDoubleTriggerAndRearmsBeyondReleaseThreshold() {
        val detector = ProximityTapDetector()
        var now = 10_000L

        val tap = detector.record(0.11f, now)
        assertTrue(tap.didTriggerTap)
        assertTrue(detector.hasTriggered)

        // Readings inside the hysteresis band (<= 0.35m) NEVER double-trigger
        for (jitter in listOf(0.08f, 0.12f, 0.18f, 0.28f, 0.35f)) {
            now += 150L
            val latched = detector.record(jitter, now)
            assertFalse("Must stay latched at ${jitter}m", latched.didTriggerTap)
            assertTrue(detector.hasTriggered)
        }

        // Pulling apart beyond releaseHysteresisMeters (0.35m) re-arms the detector
        now += 200L
        val released = detector.record(0.42f, now)
        assertFalse(released.didTriggerTap)
        assertFalse(detector.hasTriggered)

        // Next physical touch triggers cleanly
        now += 200L
        val secondTap = detector.record(0.12f, now)
        assertTrue(secondTap.didTriggerTap)
        assertTrue(detector.hasTriggered)

        // Explicit reset clears latch immediately
        detector.reset()
        assertFalse(detector.hasTriggered)
        assertEquals(PairingZone.FAR, detector.currentZone)
    }

    // MARK: - PairingWireMessage & EndpointMetadataCodec

    @Test
    fun pairingWireMessageJsonRoundTripsAllSubclasses() {
        val inviteUrl = "https://flashpaper.joeblau.com/invite/crew-token-0123456789"
        val messages: List<PairingWireMessage> = listOf(
            PairingWireMessage.Hello(
                displayName = "Joe",
                mode = PairingMode.SHARE,
                uwbSupported = true,
                groupName = "Weekend Crew",
            ),
            PairingWireMessage.UwbAddress(
                addressBytes = byteArrayOf(0x12, 0x34),
                displayName = "Joe",
                channel = 9,
                preambleIndex = 10,
                sessionId = 987654,
                sessionKeyInfo = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
                isController = true,
                uwbUnavailable = false,
            ),
            PairingWireMessage.UwbAddress(
                addressBytes = ByteArray(0),
                displayName = "Pixel 6a",
                isController = false,
                uwbUnavailable = true,
            ),
            PairingWireMessage.TapDetected(distanceMeters = 0.11f),
            PairingWireMessage.GroupOffer(
                inviteUrl = inviteUrl,
                groupName = "Weekend Crew",
                hostName = "Joe",
                groupId = "grp_42",
                appNamespace = Constants.APP_PACKAGE,
            ),
            PairingWireMessage.AcceptAck(
                displayName = "Maya",
                outcome = PairingJoinResult.Joined,
                groupName = "Weekend Crew",
            ),
            PairingWireMessage.AcceptAck(
                displayName = "Maya",
                outcome = PairingJoinResult.AlreadyMember,
                groupName = "Weekend Crew",
            ),
            PairingWireMessage.AcceptAck(
                displayName = "Maya",
                outcome = PairingJoinResult.Failed("Invite expired"),
                groupName = "Weekend Crew",
            ),
            PairingWireMessage.Cancel(reason = "User closed sheet"),
        )

        for (message in messages) {
            val bytes = PairingWireCodec.encode(message)
            val decoded = PairingWireCodec.decode(bytes)
            assertEquals("Round-trip mismatch for $message", message, decoded)
            assertEquals("hashCode mismatch for $message", message.hashCode(), decoded.hashCode())
        }

        // Forward compatibility: unknown fields are ignored cleanly
        val forwardCompatJson = """{"type":"cancel","reason":"done","futureField":123}"""
        val decoded = PairingWireCodec.decodeFromString(forwardCompatJson)
        assertEquals(PairingWireMessage.Cancel("done"), decoded)
    }

    @Test
    fun endpointMetadataCodecEncodesDecodesAndSanitizes() {
        val encoded = EndpointMetadataCodec.encode(
            ephemeralId = "TS-ABCDEF12",
            hostName = "Joe | Android\nPhone",
            groupName = "Weekend | Crew",
        )
        val decoded = EndpointMetadataCodec.decode(encoded)
        assertEquals("TS-ABCDEF12", decoded.ephemeralId)
        assertEquals("Joe   Android Phone", decoded.hostName)
        assertEquals("Weekend   Crew", decoded.groupName)

        // Plain legacy endpoint name falls back cleanly
        val fallback = EndpointMetadataCodec.decode("FriendPhone")
        assertEquals("FriendPhone", fallback.ephemeralId)
        assertEquals("FriendPhone", fallback.hostName)
        assertNull(fallback.groupName)
    }

    // MARK: - NFC ISO-DEP HCE Protocol & Reader

    @Test
    fun nfcProtocolSelectAndReadBinaryRoundTripAndErrorStatusWords() {
        assertEquals("F0464C4153485041504552", FlashpaperNfcProtocol.AID_HEX)
        assertEquals(11, FlashpaperNfcProtocol.AID_BYTES.size)

        val selectApdu = FlashpaperNfcProtocol.buildSelectAidApdu()
        assertEquals(0x00.toByte(), selectApdu[0])
        assertEquals(0xA4.toByte(), selectApdu[1])
        assertEquals(0x04.toByte(), selectApdu[2])
        assertEquals(0x00.toByte(), selectApdu[3])
        assertEquals(11.toByte(), selectApdu[4])
        assertArrayEquals(FlashpaperNfcProtocol.AID_BYTES, selectApdu.copyOfRange(5, 16))

        val offer = NfcInvitePayload(
            inviteUrl = "https://flashpaper.joeblau.com/invite/nfcToken_ABC123456789",
            groupName = "Surf Squad",
            hostName = "Joe",
        )

        // 1. SELECT when no active offer -> 69 85 (conditions not satisfied)
        val inactiveSelect = FlashpaperNfcProtocol.processApdu(
            commandApdu = selectApdu,
            currentlySelected = false,
            activePayload = null,
        )
        assertArrayEquals(FlashpaperNfcProtocol.SW_CONDITIONS_NOT_SATISFIED, inactiveSelect.response)
        assertFalse(inactiveSelect.isAidSelected)

        // 2. SELECT with foreign AID -> 6A 82 (file not found)
        val wrongAidSelect = FlashpaperNfcProtocol.processApdu(
            commandApdu = FlashpaperNfcProtocol.buildSelectAidApdu(FlashpaperNfcProtocol.hexToBytes("F00102030405")),
            currentlySelected = false,
            activePayload = offer,
        )
        assertArrayEquals(FlashpaperNfcProtocol.SW_FILE_NOT_FOUND, wrongAidSelect.response)
        assertFalse(wrongAidSelect.isAidSelected)

        // 3. READ BINARY before SELECT -> 69 85
        val readBeforeSelect = FlashpaperNfcProtocol.processApdu(
            commandApdu = FlashpaperNfcProtocol.buildReadBinaryApdu(offset = 0, maxLength = 64),
            currentlySelected = false,
            activePayload = offer,
        )
        assertArrayEquals(FlashpaperNfcProtocol.SW_CONDITIONS_NOT_SATISFIED, readBeforeSelect.response)

        // 4. Malformed short APDU -> 67 00; unsupported INS -> 6D 00
        assertArrayEquals(
            FlashpaperNfcProtocol.SW_WRONG_LENGTH,
            FlashpaperNfcProtocol.processApdu(byteArrayOf(0x00, 0xA4.toByte()), false, offer).response,
        )
        assertArrayEquals(
            FlashpaperNfcProtocol.SW_INS_NOT_SUPPORTED,
            FlashpaperNfcProtocol.processApdu(byteArrayOf(0x00, 0xFF.toByte(), 0x00, 0x00), true, offer).response,
        )

        // 5. Full single-chunk round-trip via NfcPairingReader.readFromTransceiver
        var selected = false
        var servedCount = 0
        val singleChunkResult = NfcPairingReader.readFromTransceiver(maxChunkBytes = 220) { cmd ->
            val res = FlashpaperNfcProtocol.processApdu(cmd, selected, offer, maxChunkBytes = 220)
            selected = res.isAidSelected
            if (res.completedFullRead) servedCount += 1
            res.response
        }
        assertTrue(singleChunkResult.isSuccess)
        assertEquals(offer, singleChunkResult.getOrThrow())
        assertEquals(1, servedCount)

        // 6. Multi-chunk round-trip (forcing small 24-byte chunks + exact payload divisor test)
        val encodedLength = FlashpaperNfcProtocol.encodePayload(offer).size
        for (chunkSize in listOf(24, encodedLength)) {
            selected = false
            var completed = 0
            val multiResult = NfcPairingReader.readFromTransceiver(maxChunkBytes = chunkSize) { cmd ->
                val res = FlashpaperNfcProtocol.processApdu(cmd, selected, offer, maxChunkBytes = chunkSize)
                selected = res.isAidSelected
                if (res.completedFullRead) completed += 1
                res.response
            }
            assertTrue("Failed multi-chunk NFC read with chunkSize=$chunkSize", multiResult.isSuccess)
            assertEquals(offer, multiResult.getOrThrow())
            assertEquals(1, completed)
        }
    }

    @Test
    fun nfcReadSessionKeepsSelectedPayloadStableAcrossChunks() {
        val first = NfcInvitePayload(
            inviteUrl = "https://flashpaper.joeblau.com/invite/first_synthetic_offer",
            groupName = "First Group",
            hostName = "First Host",
        )
        val second = NfcInvitePayload(
            inviteUrl = "https://flashpaper.joeblau.com/invite/second_synthetic_offer",
            groupName = "Second Group",
            hostName = "Second Host",
        )
        val session = FlashpaperNfcReadSession()
        var active = first
        var reads = 0

        val result = NfcPairingReader.readFromTransceiver(maxChunkBytes = 24) { command ->
            val response = session.process(command, active)
            if (command.getOrNull(1) == FlashpaperNfcProtocol.INS_READ_BINARY) {
                reads += 1
                if (reads == 1) active = second
            }
            response.response
        }

        assertTrue(reads > 1)
        assertEquals(first, result.getOrThrow())
        session.reset()
        val reselected = session.process(FlashpaperNfcProtocol.buildSelectAidApdu(), second)
        assertTrue(reselected.isAidSelected)
        val withdrawn = session.process(FlashpaperNfcProtocol.buildReadBinaryApdu(), null)
        assertArrayEquals(FlashpaperNfcProtocol.SW_CONDITIONS_NOT_SATISFIED, withdrawn.response)
        assertFalse(withdrawn.isAidSelected)
    }

    // MARK: - ZXing QR Codec & Invite URL Validation

    @Test
    fun qrCodecValidatesInviteUrlsStrictly() {
        val validUrls = listOf(
            "https://flashpaper.joeblau.com/invite/abc123XYZ",
            "https://flashpaper.joeblau.com/invite/tok_0123-45_67",
            "https://FLASHPAPER.APP/invite/CaseToken99",
            "https://flashpaper.joeblau.com/invite/legacyHost99",
            "https://flashpaper.joeblau.com/invite/trailingSlashToken/",
        )
        for (url in validUrls) {
            assertTrue("Expected valid invite URL: $url", PairingQrCodec.isValidInviteUrl(url))
            assertNotNull(PairingQrCodec.extractInviteToken(url))
        }
        assertEquals("abc123XYZ", PairingQrCodec.extractInviteToken("https://flashpaper.joeblau.com/invite/abc123XYZ"))
        assertEquals("https://flashpaper.joeblau.com/invite/myToken_1", PairingQrCodec.buildInviteUrl("myToken_1"))

        val invalidUrls = listOf(
            "",
            "http://flashpaper.app/invite/abc123",
            "https://evil.com/invite/abc123",
            "https://flashpaper.joeblau.com.evil.com/invite/abc123",
            "https://flashpaper.joeblau.com@evil.com/invite/abc123",
            "https://flashpaper.joeblau.com:8443/invite/abc123",
            "https://flashpaper.joeblau.com:443/invite/port443token",
            "https://flashpaper.joeblau.com/invite/tok_01.23-45~67",
            "https://flashpaper.joeblau.com/invite/short",
            "https://flashpaper.joeblau.com/flash/abc123",
            "https://flashpaper.joeblau.com/invite/",
            "https://flashpaper.joeblau.com/invite/..",
            "https://flashpaper.joeblau.com/invite/a..b",
            "https://flashpaper.joeblau.com/invite/a/b",
            "https://flashpaper.joeblau.com/invite/abc%2F..%2Fadmin",
            "https://flashpaper.joeblau.com/invite/abc 123",
            "javascript:alert(1)",
        )
        for (url in invalidUrls) {
            assertFalse("Expected invalid invite URL: $url", PairingQrCodec.isValidInviteUrl(url))
            assertNull(PairingQrCodec.extractInviteToken(url))
        }
    }

    @Test
    fun qrCodecEncodesBitMatrixAndRoundTripsViaZxingDecoder() {
        val inviteUrl = PairingQrCodec.buildInviteUrl("group_invite_9f8e7d6c5b4a")
        val matrix = PairingQrCodec.encodeMatrix(inviteUrl = inviteUrl, sizePx = 256, marginModules = 2)

        assertEquals(256, matrix.width)
        assertEquals(256, matrix.height)

        var darkModules = 0
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix.get(x, y)) darkModules += 1
            }
        }
        assertTrue("QR BitMatrix should contain both dark and light modules", darkModules in 100..(256 * 256 - 100))

        val pixels = PairingQrCodec.matrixToArgbPixels(matrix)
        val decoded = PairingQrCodec.decodePixels(pixels = pixels, width = matrix.width, height = matrix.height)
        assertEquals(inviteUrl, decoded)
    }

    @Test
    fun uwbRangingCredentialsAreValidatedBeforeSessionUse() {
        val controller = UwbLocalCredentials(
            addressBytes = byteArrayOf(1, 2),
            channel = 9,
            preambleIndex = 10,
            sessionId = 42,
            sessionKeyInfo = ByteArray(8) { 3 },
            isController = true,
        )
        val controlee = UwbRemoteCredentials(addressBytes = byteArrayOf(3, 4))
        assertNull(validateUwbRangingCredentials(controller, controlee))
        assertNotNull(validateUwbRangingCredentials(controller, controlee.copy(addressBytes = byteArrayOf(3))))
        assertNotNull(validateUwbRangingCredentials(controller, controlee.copy(addressBytes = byteArrayOf(1, 2))))
        assertNotNull(validateUwbRangingCredentials(controller.copy(sessionKeyInfo = ByteArray(7)), controlee))
        assertNotNull(validateUwbRangingCredentials(controller.copy(sessionId = 0), controlee))

        val localControlee = UwbLocalCredentials(addressBytes = byteArrayOf(1, 2), isController = false)
        val remoteController = UwbRemoteCredentials(
            addressBytes = byteArrayOf(3, 4),
            channel = 9,
            preambleIndex = 10,
            sessionId = 42,
            sessionKeyInfo = ByteArray(8) { 3 },
        )
        assertNull(validateUwbRangingCredentials(localControlee, remoteController))
        assertNotNull(validateUwbRangingCredentials(localControlee, remoteController.copy(channel = null)))
        assertNotNull(validateUwbRangingCredentials(localControlee, remoteController.copy(sessionKeyInfo = null)))
    }

    @Test
    fun qrCodecRoundTripsCanonicalPhoneInviteWithProvidedNormalizer() {
        val raw = "https://flashpaper-app.web.app/join/invite?group=Weekend#synthetic-token"
        val canonical = "https://flashpaper-app.web.app/join/#synthetic-token"
        val normalize: (String) -> String? = { candidate ->
            canonical.takeIf { candidate == raw || candidate == canonical }
        }
        val matrix = PairingQrCodec.encodeMatrix(
            inviteUrl = raw,
            sizePx = 256,
            normalizePayload = normalize,
        )
        val pixels = PairingQrCodec.matrixToArgbPixels(matrix)
        assertEquals(
            canonical,
            PairingQrCodec.decodePixels(
                pixels = pixels,
                width = matrix.width,
                height = matrix.height,
                normalizePayload = normalize,
            ),
        )
        assertNull(PairingQrCodec.decodePixels(pixels, matrix.width, matrix.height))
    }

    // MARK: - ProximityPairingCoordinator End-to-End State Machine Tests

    @Test
    fun coordinatorHostAndJoinerFullUwbTapToPairFlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val hostUwb = FakeUwbRangingEngine(hardwareSupported = true, localAddr = byteArrayOf(0x01, 0x02))
        val joinerUwb = FakeUwbRangingEngine(hardwareSupported = true, localAddr = byteArrayOf(0x03, 0x04))
        val hostHaptics = FakeHapticsEngine()
        val joinerHaptics = FakeHapticsEngine()
        val hostPki = FakePkiRepository()
        val joinerPki = FakePkiRepository()
        val hostGroups = FakeGroupRepository()
        val joinerGroups = FakeGroupRepository()
        val hostUsers = FakeUserRepository("Joe")
        val joinerUsers = FakeUserRepository("Maya")
        val joinerMessages = FakeMessageRepository()

        val targetGroup = FlashGroup(
            id = "grp-crew",
            name = "Weekend Crew",
            ownerUid = "uid-joe",
            isOwned = true,
        )
        val inviteUrl = "https://flashpaper.joeblau.com/invite/uwb_token_777"
        val cloudRepo = FakePairingCloudRepository(
            generatedUrl = inviteUrl,
            acceptedGroup = targetGroup,
        )

        var clock = 1_000_000L
        val host = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createHostTransport(it) },
            uwbEngine = hostUwb,
            haptics = hostHaptics,
            pkiRepository = hostPki,
            groupRepository = hostGroups,
            userRepository = hostUsers,
            localDisplayNameProvider = { "Joe" },
            dispatcher = dispatcher,
            elapsedMs = { clock },
        )
        val joiner = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createJoinerTransport(it) },
            uwbEngine = joinerUwb,
            haptics = joinerHaptics,
            pkiRepository = joinerPki,
            groupRepository = joinerGroups,
            userRepository = joinerUsers,
            messageRepository = joinerMessages,
            localDisplayNameProvider = { "Maya" },
            dispatcher = dispatcher,
            elapsedMs = { clock },
        )

        try {
            host.startHosting(targetGroup)
            advanceUntilIdle()

            assertEquals(1, hostPki.bootstrapCount)
            assertEquals(PairingState.SEARCHING, host.uiState.value.state)
            assertEquals("Weekend Crew", host.uiState.value.groupName)
            assertEquals(inviteUrl, host.uiState.value.shareUrl)
            assertEquals(inviteUrl, FlashpaperNfcHceRegistry.currentOffer()?.inviteUrl)

            joiner.startJoining()
            advanceUntilIdle()
            assertEquals(PairingState.SEARCHING, joiner.uiState.value.state)

            // Simulate Nearby Connections discovery + connection establishment
            fabric.connectPeers(peerKeyOnHost = "ep-joiner", peerKeyOnJoiner = "ep-host")
            advanceUntilIdle()

            assertEquals(PairingState.NEARBY, host.uiState.value.state)
            assertEquals("Maya", host.uiState.value.peerName)
            assertTrue(host.uiState.value.uwbAvailable)

            assertEquals(PairingState.NEARBY, joiner.uiState.value.state)
            assertEquals("Joe", joiner.uiState.value.peerName)
            assertEquals("Weekend Crew", joiner.uiState.value.groupName)
            assertTrue(joiner.uiState.value.uwbAvailable)

            // Emit progressive UWB distance updates approaching tap threshold
            clock += 200L
            hostUwb.emitEvent(UwbRangingEvent.Distance(0.38f)) // APPROACHING -> pulse #1
            advanceUntilIdle()
            assertEquals(PairingZone.APPROACHING, host.uiState.value.zone)
            assertEquals(1, hostHaptics.playedCues.count { it == HapticCue.PAIRING_PROXIMITY_PULSE })

            clock += 200L
            hostUwb.emitEvent(UwbRangingEvent.Distance(0.24f)) // CLOSE -> pulse #2
            advanceUntilIdle()
            assertEquals(PairingZone.CLOSE, host.uiState.value.zone)
            assertEquals("24 cm — bring tops together", host.uiState.value.distancePillText)
            assertEquals(2, hostHaptics.playedCues.count { it == HapticCue.PAIRING_PROXIMITY_PULSE })

            // Physical tap at 11cm triggers instant offer -> Joiner accepts -> Host logs member & returns to SEARCHING
            clock += 200L
            hostUwb.emitEvent(UwbRangingEvent.Distance(0.11f))
            advanceUntilIdle()

            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
            assertEquals("Weekend Crew", joiner.uiState.value.groupName)
            assertEquals("Joe", joiner.uiState.value.peerName)
            assertFalse(joiner.uiState.value.alreadyMember)
            assertTrue(HapticCue.SUCCESS in joinerHaptics.playedCues)
            assertEquals(1, joinerPki.bootstrapCount)
            assertEquals(1, joinerGroups.fetchCount)
            assertEquals(1, joinerUsers.refreshCount)
            assertEquals(1, joinerMessages.syncCount)

            // Host records joined event, refreshes groups/friends, plays success, and stays ready for next friend
            assertEquals(PairingState.SEARCHING, host.uiState.value.state)
            assertEquals(1, host.pairedMembers.value.size)
            assertEquals("Maya", host.pairedMembers.value.first().displayName)
            assertEquals(PairingJoinResult.Joined, host.pairedMembers.value.first().outcome)
            assertTrue(HapticCue.SUCCESS in hostHaptics.playedCues)
            assertEquals(1, hostGroups.fetchCount)
            assertEquals(1, hostUsers.refreshCount)

            host.startHosting(targetGroup.copy(id = "grp-other", name = "Other Group"))
            advanceUntilIdle()
            assertTrue(host.pairedMembers.value.isEmpty())
            assertTrue(host.uiState.value.pairedMembers.isEmpty())
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorNonUwbManualSendFallbackWorksEndToEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val noUwb = FakeUwbRangingEngine(hardwareSupported = false)
        val targetGroup = FlashGroup(id = "grp-1", name = "Family", ownerUid = "u1", isOwned = true)
        val cloudRepo = FakePairingCloudRepository(
            generatedUrl = "https://flashpaper.joeblau.com/invite/manual_fallback_001",
            acceptedGroup = targetGroup,
        )

        val host = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createHostTransport(it) },
            uwbEngine = noUwb,
            localDisplayNameProvider = { "Joe" },
            dispatcher = dispatcher,
        )
        val joiner = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createJoinerTransport(it) },
            uwbEngine = noUwb,
            localDisplayNameProvider = { "Sam" },
            dispatcher = dispatcher,
        )

        try {
            host.startHosting(targetGroup)
            joiner.startJoining()
            advanceUntilIdle()

            fabric.connectPeers(peerKeyOnHost = "ep-j", peerKeyOnJoiner = "ep-h")
            advanceUntilIdle()

            assertFalse(host.uiState.value.uwbAvailable)
            assertEquals("Connected nearby", host.uiState.value.distancePillText)
            assertFalse(joiner.uiState.value.uwbAvailable)
            assertEquals("Connected nearby", joiner.uiState.value.distancePillText)

            // Manual button tap delivers invite and joins seamlessly
            host.sendInviteManually()
            advanceUntilIdle()

            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
            assertEquals("Family", joiner.uiState.value.groupName)
            assertEquals(1, host.pairedMembers.value.size)
            assertEquals(PairingJoinResult.Joined, host.pairedMembers.value.first().outcome)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorHostVerifiesJoinerTapWithin35cmAndRejectsFarTap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val hostUwb = FakeUwbRangingEngine(hardwareSupported = true, localAddr = byteArrayOf(0x0A, 0x0B))
        val joinerUwb = FakeUwbRangingEngine(hardwareSupported = true, localAddr = byteArrayOf(0x0C, 0x0D))
        val targetGroup = FlashGroup(id = "grp-2", name = "Designers", ownerUid = "u1", isOwned = true)
        val cloudRepo = FakePairingCloudRepository(
            generatedUrl = "https://flashpaper.joeblau.com/invite/joiner_tap_confirm_42",
            acceptedGroup = targetGroup,
        )

        val host = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createHostTransport(it) },
            uwbEngine = hostUwb,
            localDisplayNameProvider = { "Joe" },
            dispatcher = dispatcher,
        )
        val joiner = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { fabric.createJoinerTransport(it) },
            uwbEngine = joinerUwb,
            localDisplayNameProvider = { "Alex" },
            dispatcher = dispatcher,
        )

        try {
            host.startHosting(targetGroup)
            joiner.startJoining()
            advanceUntilIdle()

            fabric.connectPeers(peerKeyOnHost = "ep-j", peerKeyOnJoiner = "ep-h")
            advanceUntilIdle()

            // Host sees Joiner far away (0.60m > 0.35m) -> spurious Joiner tap is ignored
            hostUwb.emitEvent(UwbRangingEvent.Distance(0.60f))
            advanceUntilIdle()
            joinerUwb.emitEvent(UwbRangingEvent.Distance(0.11f))
            advanceUntilIdle()
            assertEquals(PairingState.NEARBY, host.uiState.value.state)
            assertEquals(0, host.pairedMembers.value.size)

            // Once Host UWB confirms close proximity (0.28m <= 0.35m), Joiner tap triggers delivery
            hostUwb.emitEvent(UwbRangingEvent.Distance(0.28f))
            joinerUwb.emitEvent(UwbRangingEvent.Distance(0.50f)) // hysteresis release on joiner
            advanceUntilIdle()
            joinerUwb.emitEvent(UwbRangingEvent.Distance(0.10f))
            advanceUntilIdle()

            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
            assertEquals(1, host.pairedMembers.value.size)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorDuplicateOffersCommitOnlyOneJoin() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val gate = CompletableDeferred<Unit>()
        val targetGroup = FlashGroup(id = "grp-once", name = "One Join", ownerUid = "u1", isOwned = true)
        val inviteUrl = "https://flashpaper.joeblau.com/invite/one_join_only"
        val cloudRepo = FakePairingCloudRepository(inviteUrl, targetGroup, acceptGate = gate)
        val noUwb = FakeUwbRangingEngine(hardwareSupported = false)
        val host = ProximityPairingCoordinator(cloudRepo, { fabric.createHostTransport(it) }, noUwb, dispatcher = dispatcher)
        val joiner = ProximityPairingCoordinator(cloudRepo, { fabric.createJoinerTransport(it) }, noUwb, dispatcher = dispatcher)

        try {
            host.startHosting(targetGroup)
            joiner.startJoining()
            advanceUntilIdle()
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()
            val offer = PairingWireMessage.GroupOffer(inviteUrl, targetGroup.name, "Host", targetGroup.id)

            fabric.sendToJoiner(offer)
            fabric.sendToJoiner(offer)
            advanceUntilIdle()
            assertEquals(1, cloudRepo.acceptCount)
            assertEquals(PairingState.EXCHANGING, joiner.uiState.value.state)

            gate.complete(Unit)
            advanceUntilIdle()
            fabric.sendToJoiner(offer)
            advanceUntilIdle()
            assertEquals(1, cloudRepo.acceptCount)
            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorFailedAcceptanceRearmsHostForRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val targetGroup = FlashGroup(id = "grp-retry", name = "Retry Group", ownerUid = "u1", isOwned = true)
        val cloudRepo = FakePairingCloudRepository(
            "https://flashpaper.joeblau.com/invite/retry_after_failure",
            targetGroup,
            failuresBeforeSuccess = 1,
        )
        val noUwb = FakeUwbRangingEngine(hardwareSupported = false)
        val host = ProximityPairingCoordinator(cloudRepo, { fabric.createHostTransport(it) }, noUwb, dispatcher = dispatcher)
        val joiner = ProximityPairingCoordinator(cloudRepo, { fabric.createJoinerTransport(it) }, noUwb, dispatcher = dispatcher)

        try {
            host.startHosting(targetGroup)
            joiner.startJoining()
            advanceUntilIdle()
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()

            host.sendInviteManually()
            advanceUntilIdle()
            assertEquals(1, cloudRepo.acceptCount)
            assertEquals(PairingState.FAILED, joiner.uiState.value.state)
            assertEquals(PairingState.NEARBY, host.uiState.value.state)
            assertTrue(host.pairedMembers.value.single().outcome is PairingJoinResult.Failed)

            host.sendInviteManually()
            advanceUntilIdle()
            assertEquals(2, cloudRepo.acceptCount)
            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
            assertEquals(PairingState.SEARCHING, host.uiState.value.state)
            assertEquals(PairingJoinResult.Joined, host.pairedMembers.value.first().outcome)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorDeliveryFailureClearsPendingHostOffer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val targetGroup = FlashGroup(id = "grp-delivery", name = "Delivery Group", ownerUid = "u1", isOwned = true)
        val cloudRepo = FakePairingCloudRepository("https://flashpaper.joeblau.com/invite/delivery_retry", targetGroup)
        val noUwb = FakeUwbRangingEngine(hardwareSupported = false)
        val host = ProximityPairingCoordinator(cloudRepo, { fabric.createHostTransport(it) }, noUwb, dispatcher = dispatcher)
        val joiner = ProximityPairingCoordinator(cloudRepo, { fabric.createJoinerTransport(it) }, noUwb, dispatcher = dispatcher)

        try {
            host.startHosting(targetGroup)
            joiner.startJoining()
            advanceUntilIdle()
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()
            fabric.forwardHostMessages = false

            host.sendInviteManually()
            advanceUntilIdle()
            assertEquals(PairingState.EXCHANGING, host.uiState.value.state)
            assertEquals(0, cloudRepo.acceptCount)

            fabric.failHostDelivery()
            advanceUntilIdle()
            assertEquals(PairingState.SEARCHING, host.uiState.value.state)
            assertNull(host.currentConnectedPeerKey)

            fabric.forwardHostMessages = true
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()
            host.sendInviteManually()
            advanceUntilIdle()
            assertEquals(1, cloudRepo.acceptCount)
            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorIgnoresStalePeersAndRequiresFreshProximityEvidence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fabric = InMemoryTransportFabric()
        val hostUwb = FakeUwbRangingEngine(true, byteArrayOf(0x0A, 0x0B))
        val joinerUwb = FakeUwbRangingEngine(true, byteArrayOf(0x0C, 0x0D))
        val targetGroup = FlashGroup(id = "grp-fresh", name = "Fresh Group", ownerUid = "u1", isOwned = true)
        val cloudRepo = FakePairingCloudRepository("https://flashpaper.joeblau.com/invite/fresh_distance", targetGroup)
        var clock = 10_000L
        val host = ProximityPairingCoordinator(
            cloudRepo,
            { fabric.createHostTransport(it) },
            hostUwb,
            dispatcher = dispatcher,
            elapsedMs = { clock },
        )
        val joiner = ProximityPairingCoordinator(
            cloudRepo,
            { fabric.createJoinerTransport(it) },
            joinerUwb,
            dispatcher = dispatcher,
            elapsedMs = { clock },
        )

        try {
            host.startHosting(targetGroup)
            advanceUntilIdle()
            val staleTransport = fabric.currentHostListener()
            host.startHosting(targetGroup)
            advanceUntilIdle()
            staleTransport?.onPeerConnected("stale-endpoint")
            advanceUntilIdle()
            assertNull(host.currentConnectedPeerKey)

            joiner.startJoining()
            advanceUntilIdle()
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()
            assertEquals(1, hostUwb.sessionCount)
            fabric.disconnectPeers()
            advanceUntilIdle()
            fabric.connectPeers("ep-j", "ep-h")
            advanceUntilIdle()
            assertEquals(2, hostUwb.sessionCount)

            hostUwb.emitEvent(UwbRangingEvent.Distance(0.10f), sessionIndex = 0)
            host.submitProximitySample(0.10f, peerKey = "unassociated-peer")
            advanceUntilIdle()
            assertEquals(0, cloudRepo.acceptCount)

            hostUwb.emitEvent(UwbRangingEvent.Distance(0.28f), sessionIndex = 1)
            advanceUntilIdle()
            clock += ProximityPairingCoordinator.HOST_TAP_CONFIRM_MAX_AGE_MS + 1L
            fabric.sendToHost(PairingWireMessage.TapDetected(0.10f))
            advanceUntilIdle()
            assertEquals(0, cloudRepo.acceptCount)

            hostUwb.emitEvent(UwbRangingEvent.Distance(0.27f), sessionIndex = 1)
            advanceUntilIdle()
            fabric.sendToHost(PairingWireMessage.TapDetected(0.10f))
            advanceUntilIdle()
            assertEquals(1, cloudRepo.acceptCount)
            assertEquals(PairingState.JOINED, joiner.uiState.value.state)
        } finally {
            host.close()
            joiner.close()
        }
    }

    @Test
    fun coordinatorExternalNfcQrAcceptanceAlreadyMemberAndStopCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val haptics = FakeHapticsEngine()
        val existingGroup = FlashGroup(id = "grp-existing", name = "Hiking", ownerUid = "u1", isOwned = false)
        val groupRepo = FakeGroupRepository(initialGroups = listOf(existingGroup))
        val cloudRepo = FakePairingCloudRepository(
            generatedUrl = "https://flashpaper.joeblau.com/invite/hiking_999",
            acceptedGroup = existingGroup,
        )

        val coordinator = ProximityPairingCoordinator(
            pairingCloudRepository = cloudRepo,
            transportFactory = { NoopTransport() },
            uwbEngine = FakeUwbRangingEngine(hardwareSupported = false),
            haptics = haptics,
            groupRepository = groupRepo,
            dispatcher = dispatcher,
        )

        try {
            // Invalid external QR URL fails gracefully with error haptic
            coordinator.acceptExternalInvite("https://evil.example.com/invite/nope")
            advanceUntilIdle()
            assertEquals(PairingState.FAILED, coordinator.uiState.value.state)
            assertEquals(HapticCue.ERROR, haptics.playedCues.last())

            // Valid NFC payload for a group the user already belongs to -> JOINED(alreadyMember = true)
            coordinator.acceptNfcPayload(
                NfcInvitePayload(
                    inviteUrl = "https://flashpaper.joeblau.com/invite/hiking_999",
                    groupName = "Hiking",
                    hostName = "Joe",
                ),
            )
            advanceUntilIdle()

            assertEquals(PairingState.JOINED, coordinator.uiState.value.state)
            assertTrue(coordinator.uiState.value.alreadyMember)
            assertEquals("Hiking", coordinator.uiState.value.groupName)
            assertTrue(HapticCue.TAP in haptics.playedCues)
            assertEquals(HapticCue.SUCCESS, haptics.playedCues.last())

            // Hosting publishes NFC HCE offer and stop() clears it cleanly
            coordinator.startHosting(existingGroup)
            advanceUntilIdle()
            assertNotNull(FlashpaperNfcHceRegistry.currentOffer())

            coordinator.stop()
            advanceUntilIdle()
            assertNull(FlashpaperNfcHceRegistry.currentOffer())
            assertEquals(PairingState.IDLE, coordinator.uiState.value.state)
        } finally {
            coordinator.close()
        }
    }

    // MARK: - Test Doubles

    private class InMemoryTransportFabric {
        private var hostListener: PairingTransportListener? = null
        private var joinerListener: PairingTransportListener? = null
        var forwardHostMessages = true
        var forwardJoinerMessages = true
        private var advertisedHostName: String? = null
        private var advertisedGroupName: String? = null
        private var peerKeyOnHost: String = "ep-joiner"
        private var peerKeyOnJoiner: String = "ep-host"

        fun createHostTransport(listener: PairingTransportListener): PairingTransport {
            hostListener = listener
            return object : PairingTransport {
                override fun startAdvertising(hostName: String, groupName: String) {
                    advertisedHostName = hostName
                    advertisedGroupName = groupName
                }

                override fun startBrowsing(joinerName: String) = Unit

                override fun send(message: PairingWireMessage, peerKey: String) {
                    // Round-trip through JSON codec to verify wire fidelity in integration tests!
                    val roundTripped = PairingWireCodec.decode(PairingWireCodec.encode(message))
                    if (forwardHostMessages) joinerListener?.onReceiveMessage(roundTripped, peerKeyOnJoiner)
                }

                override fun stop() = Unit
            }
        }

        fun createJoinerTransport(listener: PairingTransportListener): PairingTransport {
            joinerListener = listener
            return object : PairingTransport {
                override fun startAdvertising(hostName: String, groupName: String) = Unit
                override fun startBrowsing(joinerName: String) = Unit

                override fun send(message: PairingWireMessage, peerKey: String) {
                    val roundTripped = PairingWireCodec.decode(PairingWireCodec.encode(message))
                    if (forwardJoinerMessages) hostListener?.onReceiveMessage(roundTripped, peerKeyOnHost)
                }

                override fun stop() = Unit
            }
        }

        fun connectPeers(peerKeyOnHost: String, peerKeyOnJoiner: String) {
            this.peerKeyOnHost = peerKeyOnHost
            this.peerKeyOnJoiner = peerKeyOnJoiner
            joinerListener?.onFoundHost(peerKeyOnJoiner, advertisedHostName, advertisedGroupName)
            hostListener?.onPeerConnected(peerKeyOnHost)
            joinerListener?.onPeerConnected(peerKeyOnJoiner)
        }

        fun currentHostListener(): PairingTransportListener? = hostListener

        fun sendToJoiner(message: PairingWireMessage) {
            joinerListener?.onReceiveMessage(message, peerKeyOnJoiner)
        }

        fun sendToHost(message: PairingWireMessage) {
            hostListener?.onReceiveMessage(message, peerKeyOnHost)
        }

        fun failHostDelivery() {
            hostListener?.onDeliveryFailed(peerKeyOnHost)
        }

        fun disconnectPeers() {
            hostListener?.onPeerDisconnected(peerKeyOnHost)
            joinerListener?.onPeerDisconnected(peerKeyOnJoiner)
        }
    }

    private class NoopTransport : PairingTransport {
        override fun startAdvertising(hostName: String, groupName: String) = Unit
        override fun startBrowsing(joinerName: String) = Unit
        override fun send(message: PairingWireMessage, peerKey: String) = Unit
        override fun stop() = Unit
    }

    private class FakeUwbRangingEngine(
        private val hardwareSupported: Boolean,
        private val localAddr: ByteArray = byteArrayOf(0x01, 0x02),
    ) : UwbRangingEngine {
        private val eventStreams = mutableListOf<MutableSharedFlow<UwbRangingEvent>>()
        val sessionCount: Int
            get() = eventStreams.size

        override fun isHardwareSupported(): Boolean = hardwareSupported

        override suspend fun openSession(isController: Boolean): UwbRangingSessionHandle? {
            if (!hardwareSupported) return null
            val events = MutableSharedFlow<UwbRangingEvent>(extraBufferCapacity = 32)
            eventStreams.add(events)
            val creds = if (isController) {
                UwbLocalCredentials(
                    addressBytes = localAddr,
                    channel = 9,
                    preambleIndex = 10,
                    sessionId = 4242,
                    sessionKeyInfo = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
                    isController = true,
                )
            } else {
                UwbLocalCredentials(
                    addressBytes = localAddr,
                    isController = false,
                )
            }
            return object : UwbRangingSessionHandle {
                override val localCredentials: UwbLocalCredentials = creds
                override fun startRanging(remote: UwbRemoteCredentials): Flow<UwbRangingEvent> = events
                override fun close() = Unit
            }
        }

        fun emitEvent(event: UwbRangingEvent, sessionIndex: Int = eventStreams.lastIndex) {
            eventStreams.getOrNull(sessionIndex)?.tryEmit(event)
        }
    }

    private class FakePairingCloudRepository(
        private val generatedUrl: String,
        private val acceptedGroup: FlashGroup,
        private val acceptGate: CompletableDeferred<Unit>? = null,
        failuresBeforeSuccess: Int = 0,
    ) : PairingCloudRepository {
        private var remainingFailures = failuresBeforeSuccess
        var acceptCount = 0
            private set

        override suspend fun generateInviteUrl(groupId: String): Result<String> = Result.success(generatedUrl)

        override suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup> {
            acceptCount += 1
            acceptGate?.await()
            if (remainingFailures > 0) {
                remainingFailures -= 1
                return Result.failure(IllegalStateException("Synthetic acceptance failure"))
            }
            return Result.success(acceptedGroup)
        }
    }

    private class FakeHapticsEngine : HapticsEngine {
        private val _enabled = MutableStateFlow(true)
        override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
        val playedCues = mutableListOf<HapticCue>()

        override fun setEnabled(enabled: Boolean) {
            _enabled.value = enabled
        }

        override fun play(cue: HapticCue) {
            playedCues.add(cue)
        }

        override fun playBurnSequence(durationMs: Long) = Unit
        override fun cancelBurnSequence() = Unit
    }

    private class FakePkiRepository : PkiRepository {
        var bootstrapCount: Int = 0
        override suspend fun ensureKeysBootstrapped(): Result<Unit> {
            bootstrapCount += 1
            return Result.success(Unit)
        }

        override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun keyByteCount(): Int = 64
    }

    private class FakeGroupRepository(
        initialGroups: List<FlashGroup> = emptyList(),
    ) : GroupRepository {
        private val _groups = MutableStateFlow(initialGroups)
        override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()
        override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())
        var fetchCount: Int = 0

        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
            fetchCount += 1
            return Result.success(_groups.value)
        }

        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())

        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.failure(UnsupportedOperationException())
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = Result.failure(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }

    private class FakeUserRepository(displayName: String) : UserRepository {
        override val currentUser: StateFlow<FlashUser?> = MutableStateFlow(FlashUser(uid = "uid-1", displayName = displayName))
        override val friends: StateFlow<List<FlashUser>> = MutableStateFlow(emptyList())
        var refreshCount: Int = 0

        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.failure(UnsupportedOperationException())

        override suspend fun refreshFriends(): Result<List<FlashUser>> {
            refreshCount += 1
            return Result.success(emptyList())
        }
    }

    private class FakeMessageRepository : MessageRepository {
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        var syncCount: Int = 0

        override suspend fun syncInbox(): Result<List<InboxTap>> {
            syncCount += 1
            return Result.success(emptyList())
        }

        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: PlaybackMetadata,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }
}
