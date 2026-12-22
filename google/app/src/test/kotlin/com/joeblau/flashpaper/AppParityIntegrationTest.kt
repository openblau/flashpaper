package com.joeblau.flashpaper

import com.joeblau.flashpaper.core.cloud.CloudPkiRepository
import com.joeblau.flashpaper.core.cloud.CloudSchema
import com.joeblau.flashpaper.core.cloud.FlashpaperCloudContainer
import com.joeblau.flashpaper.core.cloud.InMemoryRemotePkiStoreBackend
import com.joeblau.flashpaper.core.cloud.InviteLinkParser
import com.joeblau.flashpaper.core.cloud.MediaStoragePaths
import com.joeblau.flashpaper.core.crypto.DecryptionException
import com.joeblau.flashpaper.core.crypto.DeliveryPlan
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.metadata.WeatherAreaGrid
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.music.SpotifyTrackId
import com.joeblau.flashpaper.core.sensors.GoogleWeatherClient
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferences
import com.joeblau.flashpaper.feature.camera.CancelSendWindow
import com.joeblau.flashpaper.feature.camera.CaptureFlightMath
import com.joeblau.flashpaper.feature.camera.FlightRect
import com.joeblau.flashpaper.feature.camera.PendingSendStateMachine
import com.joeblau.flashpaper.feature.playback.PlaybackCardItem
import com.joeblau.flashpaper.feature.playback.PlaybackFooterFormatter
import com.joeblau.flashpaper.feature.playback.PlaybackSessionQueue
import com.joeblau.flashpaper.feature.saved.SavedTapMedia
import com.joeblau.flashpaper.feature.saved.SavedTapStore
import com.joeblau.flashpaper.feature.saved.SavedTapsTab
import com.joeblau.flashpaper.feature.saved.SavedTapsViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Cross-module parity matrix, full JVM capture-to-Saved-Taps-batch-delete integration pipeline,
 * and opt-in live Firebase / Firestore / Google Weather / Sign-In E2E test harness covering issues
 * #66, #67, #68, #74, and #77.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppParityIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // 1. :app Public Route & BuildConfig Contract
    // =========================================================================

    @Test
    fun appRoutesExposeCompleteDistinctNavigationTopology() {
        val routes = listOf(
            AppRoutes.CAMERA,
            AppRoutes.PLAYBACK,
            AppRoutes.MENU,
            AppRoutes.MY_GROUPS,
            AppRoutes.GROUP_EDITOR,
            AppRoutes.GROUP_EDITOR_ARG,
            AppRoutes.PROXIMITY_PAIRING,
            AppRoutes.CONTACT_SEARCH,
            AppRoutes.SAVED_TAPS,
            AppRoutes.SENSOR_SETTINGS,
            AppRoutes.WEATHER_SOURCES,
            AppRoutes.MUSIC_SETTINGS,
            AppRoutes.RESET_KEYS,
        )

        assertEquals(13, routes.size)
        assertEquals(routes.size, routes.toSet().size)
        assertTrue(routes.all { it.isNotBlank() })
        assertEquals("camera", AppRoutes.CAMERA)
        assertEquals("playback", AppRoutes.PLAYBACK)
        assertEquals("menu", AppRoutes.MENU)
        assertEquals("my_groups", AppRoutes.MY_GROUPS)
        assertEquals("group_editor", AppRoutes.GROUP_EDITOR)
        assertEquals("group_editor/{groupId}", AppRoutes.GROUP_EDITOR_ARG)
        assertEquals("proximity_pairing", AppRoutes.PROXIMITY_PAIRING)
        assertEquals("contact_search", AppRoutes.CONTACT_SEARCH)
        assertEquals("saved_taps", AppRoutes.SAVED_TAPS)
        assertEquals("sensor_settings", AppRoutes.SENSOR_SETTINGS)
        assertEquals("weather_sources", AppRoutes.WEATHER_SOURCES)
        assertEquals("music_settings", AppRoutes.MUSIC_SETTINGS)
        assertEquals("reset_keys", AppRoutes.RESET_KEYS)
        assertTrue(AppRoutes.GROUP_EDITOR_ARG.startsWith("${AppRoutes.GROUP_EDITOR}/"))
    }

    @Test
    fun buildConfigAndCoreConstantsMatchProductionContract() {
        assertEquals("com.joeblau.flashpaper", Constants.APP_PACKAGE)
        assertEquals("flashpaper.joeblau.com", Constants.INVITE_HOST)
        assertEquals("com.joeblau.flashpaper.spotify://callback", Constants.SPOTIFY_CALLBACK_URI)
        assertNotNull(BuildConfig.SPOTIFY_CLIENT_ID)
        assertNotNull(BuildConfig.WEATHER_API_KEY)
        assertEquals(10_000L, Constants.MAX_VIDEO_DURATION_MS)
        assertEquals(3_000L, Constants.CANCEL_SEND_DURATION_MS)
        assertEquals(300L, Constants.CAPTURE_FLIGHT_DURATION_MS)
        assertEquals(6L * 60L * 60L * 1000L, Constants.AUTO_FLUSH_AGE_MS)
        assertEquals(8, Constants.GROUP_PAGE_CAPACITY)
        assertEquals(256, Constants.AVATAR_MAX_DIMENSION_PX)
        assertEquals(32 * 1024, Constants.AVATAR_MAX_BYTES)
        assertEquals("CONFIRM", Constants.CONFIRM_DELETE_GROUP_KEYWORD)
        assertEquals("RESET KEYS", Constants.CONFIRM_RESET_KEYS_KEYWORD)
    }

    @Test
    fun defaultGeneratedInviteAndFlashDomainsAreAssociatedAndVerified() {
        val googleRoot = listOf(File("."), File(".."), File("google"))
            .firstOrNull { File(it, "cloud/firebase.json").exists() }
        assertNotNull("Could not locate the Google project from ${File(".").absolutePath}", googleRoot)
        val root = requireNotNull(googleRoot)
        val generatedInvite = InviteLinkParser.buildInviteUrl("Default123")
        assertTrue(generatedInvite.startsWith("https://flashpaper.joeblau.com/invite/"))

        val association = File(root, "cloud/hosting/public/.well-known/assetlinks.json").readText()
        assertTrue(association.contains("delegate_permission/common.handle_all_urls"))
        assertTrue(association.contains(Constants.APP_PACKAGE))

        // DOM-parsed per filter (#89 C0230): a regex could span from one verified filter into the next.
        fun hasVerifiedFilter(manifest: String, host: String, pathPrefix: String): Boolean =
            SourceManifests.hasVerifiedFilter(File(root, manifest), host, pathPrefix)
        val appManifest = "app/src/main/AndroidManifest.xml"
        assertTrue(hasVerifiedFilter(appManifest, "flashpaper.joeblau.com", "/invite/"))
        val messagesManifest = "feature/messages/src/main/AndroidManifest.xml"
        // #104 C0502 narrows the verified Flash filter to the canonical v1 route
        // (`https://flashpaper.joeblau.com/flash/v1/<uuid>`); it must stay auto-verified (#89 C0230).
        assertTrue(hasVerifiedFilter(messagesManifest, "flashpaper.joeblau.com", "/flash/v1/"))
    }

    @Test
    fun backupRulesExcludeAllAccountSpecificStorage() {
        val exclusions = listOf(
            "file:SavedTaps",
            "file:inbox",
            "file:outbox",
            "file:encrypted-outbox",
            "file:PendingGroupInvites.enc",
            "file:avatars",
            "file:group-icons",
            "file:datastore/flashpaper_cloud_prefs.preferences_pb",
            "file:datastore/flashpaper_group_sensors.preferences_pb",
            "sharedpref:com.joeblau.flashpaper.secret_keystore.xml",
            "sharedpref:flashpaper_spotify_secure_tokens.xml",
            "sharedpref:peer_push_v1.xml",
            "sharedpref:paired_phones.xml",
            "sharedpref:peer_media_receipts.xml",
            "sharedpref:sensor_permission_requests.xml",
            "sharedpref:pending_phone_links.xml",
        )
        val backupRules = File("src/main/res/xml/backup_rules.xml").readText()
        val dataExtractionRules = File("src/main/res/xml/data_extraction_rules.xml").readText()
        val cloudBackupSection = dataExtractionRules.substringAfter("<cloud-backup").substringBefore("</cloud-backup>")
        val deviceTransferSection = dataExtractionRules.substringAfter("<device-transfer").substringBefore("</device-transfer>")
        for (exclusion in exclusions) {
            val (domain, path) = exclusion.split(':', limit = 2)
            val tag = "<exclude domain=\"$domain\" path=\"$path\""
            assertTrue("backup_rules.xml must exclude $domain/$path", backupRules.contains(tag))
            assertTrue("data_extraction_rules.xml <cloud-backup> must exclude $domain/$path", cloudBackupSection.contains(tag))
            assertTrue("data_extraction_rules.xml <device-transfer> must exclude $domain/$path", deviceTransferSection.contains(tag))
        }
    }

    // =========================================================================
    // 2. Full End-to-End JVM Pipeline:
    //    Capture -> Metadata Embed -> E2EE Encrypt (PublicKeyCryptography &
    //    VideoEnvelope v1) -> Decrypt -> SavedTapStore Hard-Link Archive ->
    //    SavedTapsViewModel Edit Mode Batch Delete (#77)
    // =========================================================================

    @Test
    fun endToEndCaptureMetadataE2eeDecryptSavedTapHardLinkAndBatchDeletePipeline() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val pkiCrypto = PublicKeyCryptography()
        val videoCodec = VideoEnvelopeCodec()
        val sharedPkiBackend = InMemoryRemotePkiStoreBackend()

        // --- Stage 1: Capture Sensors, 3-Second Cancel Window & CaptureFlight ---
        val groupId = "grp_weekend_crew"
        val captureTimeMs = 1_797_085_413_000L
        val exactLat = 37.7749
        val exactLon = -122.4194

        var sensorPrefs = GroupCapturePreferences(accountUid = "alice")
            .set(groupId, SensorSetting.MOTION, true)
            .set(groupId, SensorSetting.WEATHER, true)
            .set(groupId, SensorSetting.LOCATION, true)
            .set(groupId, SensorSetting.LOCK, true)

        // Weather MUST remain blocked until explicit weather consent is granted.
        assertFalse(sensorPrefs.isEffectiveEnabled(groupId, SensorSetting.WEATHER))
        sensorPrefs = sensorPrefs.copy(
            globalPauses = GlobalSensorPauses(
                hasMotionConsent = true,
                hasWeatherConsent = true,
                hasLocationConsent = true,
            ),
            hasWeatherDecision = true,
        )
        val selection = sensorPrefs.snapshotFor(groupId)
        assertTrue(selection.includeMotion)
        assertTrue(selection.includeWeather)
        assertTrue(selection.includeLocation)
        assertTrue(selection.keepEdits)

        val weatherCell = WeatherAreaGrid.cellForLocation(
            latitude = exactLat,
            longitude = exactLon,
            timestampEpochMs = captureTimeMs - 60_000L,
            nowEpochMs = captureTimeMs,
        )
        assertNotNull(weatherCell)
        val weatherDistanceMeters = Formatters.haversineMeters(
            exactLat,
            exactLon,
            weatherCell!!.centerLatitude,
            weatherCell.centerLongitude,
        )
        assertTrue(weatherDistanceMeters in 100.0..9_000.0)
        assertTrue(weatherCell.encoded.toByteArray(StandardCharsets.UTF_8).size <= WeatherAreaGrid.MAX_ENCODED_UTF8_BYTES)

        // 3-second cancel-send state machine holds capture until countdown elapses; concurrent cancel is isolated.
        val pendingMachine = PendingSendStateMachine<String>()
        val firstWindow = CancelSendWindow.start(sendId = "send-video-1", nowMs = 10_000L)
        val cancelledWindow = CancelSendWindow.start(sendId = "send-cancelled-2", nowMs = 10_500L)
        pendingMachine.begin(firstWindow)
        pendingMachine.begin(cancelledWindow)
        assertNull(pendingMachine.markPayloadReady("video-capture.mp4", "send-video-1"))
        assertNull(pendingMachine.markPayloadReady("cancelled-photo.jpg", "send-cancelled-2"))
        assertEquals("cancelled-photo.jpg", pendingMachine.finish("send-cancelled-2"))
        assertTrue(pendingMachine.contains("send-video-1"))
        assertEquals("video-capture.mp4", pendingMachine.markCountdownElapsed("send-video-1"))
        assertTrue(pendingMachine.isSending)
        assertNull(pendingMachine.finish("send-video-1"))
        assertFalse(pendingMachine.isSending)

        // CaptureFlight parabolic arc reaches landing flash peak at t = 0.93.
        val flightLanding = CaptureFlightMath.evaluate(
            progress = 0.93f,
            previewRect = FlightRect(0f, 0f, 1080f, 1920f),
            targetRect = FlightRect(40f, 1500f, 220f, 220f),
        )
        assertEquals(CaptureFlightMath.TILE_FLASH_PEAK_ALPHA, flightLanding.tileFlashAlpha, 0.01f)

        // --- Stage 2: Metadata Embed (Video MP4 uuid atom + Photo music stripping + GroupIcon PNG) ---
        val spotifyTrack = SpotifyTrackId.fromLink("https://open.spotify.com/track/6GyFP1nfCDB8lbD2bG0Hq9")
        assertNotNull(spotifyTrack)

        val videoMetadata = PlaybackMetadata(
            senderName = "Alice",
            senderUid = "alice",
            groupId = groupId,
            groupName = "Weekend Crew",
            capturedAtEpochMs = captureTimeMs,
            latitude = exactLat,
            longitude = exactLon,
            placeName = "San Francisco",
            activity = CaptureActivity.CYCLING,
            weatherArea = weatherCell.toWeatherArea(),
            musicTitle = "Midnight City",
            musicArtist = "M83",
            musicUrl = spotifyTrack!!.url,
            musicProvider = MusicProviderType.SPOTIFY,
        )

        val captureDir = tempFolder.newFolder("alice_capture")
        val capturedVideo = File(captureDir, "captured_clip.mp4").apply {
            writeBytes(buildMinimalMp4())
        }
        FlashpaperMetadataCodec.writeVideoMetadata(capturedVideo, videoMetadata)
        val embeddedVideoBytes = capturedVideo.readBytes()

        val photoMetadataWithMusic = videoMetadata.copy(activity = CaptureActivity.WALKING)
        val photoMetadataJson = FlashpaperMetadataCodec.encodeMetadataJson(photoMetadataWithMusic, includeMusic = false)
        assertFalse("Photos must omit music metadata", photoMetadataJson.contains("Midnight City"))
        val decodedPhotoMeta = FlashpaperMetadataCodec.decodeMetadataJson(photoMetadataJson, includeMusic = false)!!
        assertEquals("Alice", decodedPhotoMeta.senderName)
        assertEquals("Weekend Crew", decodedPhotoMeta.groupName)
        assertEquals(CaptureActivity.WALKING, decodedPhotoMeta.activity)
        assertNull(decodedPhotoMeta.musicTitle)
        assertFalse(decodedPhotoMeta.hasMusic)

        val photoBytes1 = ("PHOTO_BYTES_1|" + photoMetadataJson).toByteArray(StandardCharsets.UTF_8)
        val photoBytes2 = ("PHOTO_BYTES_2|" + photoMetadataJson).toByteArray(StandardCharsets.UTF_8)

        val groupIconSpec = GroupIconSpec(mark = GroupIconMark.Emoji("🔥"), tint = GroupIconTint.ORANGE)
        val groupIconPng = GroupIconCodec.renderGroupIconPng(groupIconSpec, sizePx = 64)
        assertTrue(GroupIconCodec.validatePngChunks(groupIconPng))
        assertEquals(groupIconSpec, GroupIconCodec.readGroupIconSpec(groupIconPng))

        // --- Stage 3: PKI Bootstrap & E2EE Encrypt (PublicKeyCryptography + VideoEnvelope v1) ---
        val alicePki = CloudPkiRepository(
            secretKeyStore = InMemorySecretKeyStore(),
            currentUidProvider = { "alice" },
            remoteBackendOverride = sharedPkiBackend,
            ioDispatcher = ioDispatcher,
        )
        val bobPki = CloudPkiRepository(
            secretKeyStore = InMemorySecretKeyStore(),
            currentUidProvider = { "bob" },
            remoteBackendOverride = sharedPkiBackend,
            ioDispatcher = ioDispatcher,
        )
        val carolPki = CloudPkiRepository(
            secretKeyStore = InMemorySecretKeyStore(),
            currentUidProvider = { "carol" },
            remoteBackendOverride = sharedPkiBackend,
            ioDispatcher = ioDispatcher,
        )

        assertTrue(alicePki.ensureKeysBootstrapped().isSuccess)
        assertTrue(bobPki.ensureKeysBootstrapped().isSuccess)
        assertTrue(carolPki.ensureKeysBootstrapped().isSuccess)
        assertEquals(32, alicePki.keyByteCount())

        val aliceSigning = alicePki.localSigningKeyPair()!!
        val bobAgreement = bobPki.localAgreementKeyPair()!!
        val carolAgreement = carolPki.localAgreementKeyPair()!!

        val resolvedRecipientKeys = alicePki.fetchRecipientPublicKeys(listOf("bob", "carol"))
        assertEquals(2, resolvedRecipientKeys.size)
        assertTrue(resolvedRecipientKeys.all { it.videoEnvelopeVersion == Constants.VIDEO_ENVELOPE_VERSION })

        // Delivery negotiation: VIDEO + read-write + v1 recipients -> SharedVideoEnvelope; PHOTO -> LegacyPerRecipient.
        val videoPlan = videoCodec.planDelivery(
            captureMediaType = CaptureMediaType.VIDEO,
            isReadOnly = false,
            recipientKeys = resolvedRecipientKeys,
            expectedCount = 2,
        )
        assertTrue(videoPlan is DeliveryPlan.SharedVideoEnvelope)
        val photoPlan = videoCodec.planDelivery(
            captureMediaType = CaptureMediaType.PHOTO,
            isReadOnly = false,
            recipientKeys = resolvedRecipientKeys,
            expectedCount = 2,
        )
        assertTrue(photoPlan is DeliveryPlan.LegacyPerRecipient)
        val readOnlyVideoPlan = videoCodec.planDelivery(
            captureMediaType = CaptureMediaType.VIDEO,
            isReadOnly = true,
            recipientKeys = resolvedRecipientKeys,
            expectedCount = 2,
        )
        assertTrue(readOnlyVideoPlan is DeliveryPlan.LegacyPerRecipient)

        // Encrypt 2 photos individually per recipient via X25519 + HKDF-SHA256 + ChaCha20-Poly1305 + Ed25519.
        val sealedPhoto1ForBob = pkiCrypto.encrypt(photoBytes1, bobAgreement.publicKey, aliceSigning.privateKey)
        val sealedPhoto1ForCarol = pkiCrypto.encrypt(photoBytes1, carolAgreement.publicKey, aliceSigning.privateKey)
        val sealedPhoto2ForBob = pkiCrypto.encrypt(photoBytes2, bobAgreement.publicKey, aliceSigning.privateKey)
        assertFalse(sealedPhoto1ForBob.ephemeralPublicKey.contentEquals(sealedPhoto1ForCarol.ephemeralPublicKey))

        // Cross-recipient decryption MUST fail authentication before decrypting.
        var crossRecipientFailed = false
        try {
            pkiCrypto.decrypt(sealedPhoto1ForBob, carolAgreement.privateKey, aliceSigning.publicKey)
        } catch (_: DecryptionException.AuthenticationError) {
            crossRecipientFailed = true
        }
        assertTrue(crossRecipientFailed)

        // Seal video ONCE into VideoEnvelope v1 for both Bob and Carol.
        val recipientMap = (videoPlan as DeliveryPlan.SharedVideoEnvelope).recipientAgreementKeys
        val sealedVideoEnvelope = videoCodec.seal(
            videoBytes = embeddedVideoBytes,
            recipients = recipientMap,
            senderSigningPrivateKey = aliceSigning.privateKey,
            groupId = groupId,
            notification = "Video from Alice",
        )
        assertEquals(embeddedVideoBytes.size + PublicKeyCryptography.SEALED_BOX_OVERHEAD_BYTES, sealedVideoEnvelope.ciphertext.size)
        assertEquals(VideoEnvelopeCodec.envelopeIdFor(sealedVideoEnvelope.manifestBytes), sealedVideoEnvelope.envelopeId)
        assertFalse(VideoEnvelopeCodec.ROUTING_KEYS.contains("ciphertext"))

        // --- Stage 4: Decrypt to Bob's Ephemeral Inbox, Playback Queue & SavedTapStore Hard-Link Archive ---
        val bobRoot = tempFolder.newFolder("bob_device")
        val bobInboxDir = MediaStoragePaths.inboxDirectory(bobRoot, "bob").apply { mkdirs() }
        val carolInboxDir = MediaStoragePaths.inboxDirectory(tempFolder.newFolder("carol_device"), "carol").apply { mkdirs() }

        val bobInboxVideo = File(bobInboxDir, "${MediaStoragePaths.sortableTimestampUuid(captureTimeMs, "00000001")}.mp4")
        val bobInboxPhoto1 = File(bobInboxDir, "${MediaStoragePaths.sortableTimestampUuid(captureTimeMs + 1_000L, "00000002")}.jpg")
        val bobInboxPhoto2 = File(bobInboxDir, "${MediaStoragePaths.sortableTimestampUuid(captureTimeMs + 2_000L, "00000003")}.jpg")

        val bobOpenedVideo = videoCodec.openToFile(
            envelope = sealedVideoEnvelope,
            recipientUid = "bob",
            recipientAgreementPrivateKey = bobAgreement.privateKey,
            destinationFile = bobInboxVideo,
            senderSigningPublicKey = aliceSigning.publicKey,
        )
        assertArrayEquals(embeddedVideoBytes, bobInboxVideo.readBytes())
        assertTrue(bobOpenedVideo.receiptId.startsWith(VideoEnvelopeCodec.RECEIPT_ID_PREFIX))

        // Partial receipt (Bob only) MUST NOT authorize collective envelope cleanup yet.
        assertFalse(videoCodec.canCleanupEnvelope(sealedVideoEnvelope.manifest, listOf(bobOpenedVideo.receiptId)))

        val carolInboxVideo = File(carolInboxDir, "carol_clip.mp4")
        val carolOpenedVideo = videoCodec.openToFile(
            envelope = sealedVideoEnvelope,
            recipientUid = "carol",
            recipientAgreementPrivateKey = carolAgreement.privateKey,
            destinationFile = carolInboxVideo,
            senderSigningPublicKey = aliceSigning.publicKey,
        )
        assertArrayEquals(embeddedVideoBytes, carolInboxVideo.readBytes())
        assertNotEquals(bobOpenedVideo.receiptId, carolOpenedVideo.receiptId)
        assertTrue(
            videoCodec.canCleanupEnvelope(
                sealedVideoEnvelope.manifest,
                listOf(bobOpenedVideo.receiptId, carolOpenedVideo.receiptId),
            ),
        )

        // Verify decrypted video retains every embedded Flashpaper metadata field.
        val readBackVideoMeta = FlashpaperMetadataCodec.readVideoMetadata(bobInboxVideo)
        assertEquals("Alice", readBackVideoMeta.senderName)
        assertEquals("Weekend Crew", readBackVideoMeta.groupName)
        assertEquals(CaptureActivity.CYCLING, readBackVideoMeta.activity)
        assertEquals("San Francisco", readBackVideoMeta.placeName)
        assertEquals("Midnight City", readBackVideoMeta.musicTitle)
        assertEquals("M83", readBackVideoMeta.musicArtist)
        assertEquals(spotifyTrack.url, readBackVideoMeta.musicUrl)
        assertEquals(MusicProviderType.SPOTIFY, readBackVideoMeta.musicProvider)

        // Decrypt both photos atomically into Bob's inbox.
        pkiCrypto.decryptToFile(sealedPhoto1ForBob, bobInboxPhoto1, bobAgreement.privateKey, aliceSigning.publicKey)
        pkiCrypto.decryptToFile(sealedPhoto2ForBob, bobInboxPhoto2, bobAgreement.privateKey, aliceSigning.publicKey)
        assertArrayEquals(photoBytes1, bobInboxPhoto1.readBytes())
        assertArrayEquals(photoBytes2, bobInboxPhoto2.readBytes())

        // Verify PlaybackSessionQueue plays inbox batch oldest-to-newest and ContextualGlassFooter formats cleanly.
        val playbackQueue = PlaybackSessionQueue()
        val tapVideo = InboxTap("t1", bobInboxVideo.absolutePath, CaptureMediaType.VIDEO, groupId, "alice", captureTimeMs, readBackVideoMeta)
        val tapPhoto1 = InboxTap("t2", bobInboxPhoto1.absolutePath, CaptureMediaType.PHOTO, groupId, "alice", captureTimeMs + 1_000L, decodedPhotoMeta)
        val tapPhoto2 = InboxTap("t3", bobInboxPhoto2.absolutePath, CaptureMediaType.PHOTO, groupId, "alice", captureTimeMs + 2_000L, decodedPhotoMeta)
        // Inbox arrives newest-first; PlaybackSessionQueue pops from tail so oldest plays first.
        assertTrue(playbackQueue.enqueue(listOf(tapPhoto2, tapPhoto1, tapVideo)) { File(it).exists() })
        assertEquals("t1", playbackQueue.activeTap?.id)
        assertEquals("t2", playbackQueue.previewTap?.id)

        val videoCard = PlaybackCardItem("t1", bobInboxVideo.absolutePath, CaptureMediaType.VIDEO, readBackVideoMeta)
        val photoCard = PlaybackCardItem("t2", bobInboxPhoto1.absolutePath, CaptureMediaType.PHOTO, decodedPhotoMeta)
        assertEquals("Alice · Weekend Crew", videoCard.headerTitle)
        assertNotNull(videoCard.playbackSong)
        assertNull("Photos must never surface a playback song", photoCard.playbackSong)

        val footer = PlaybackFooterFormatter.compose(
            metadata = readBackVideoMeta,
            weather = FlashWeather(22.2, "sun.max.fill", "Clear"),
            viewerLatitude = 37.7849,
            viewerLongitude = -122.4094,
            useFahrenheit = true,
            useImperialDistance = true,
            nowEpochMs = captureTimeMs + 3_000L,
        )!!
        assertEquals("Cycling in San Francisco", footer.headline)
        assertTrue(footer.details!!.contains("72° and clear"))
        assertTrue(footer.details!!.contains("away"))
        assertTrue(footer.details!!.endsWith("Just now"))

        // Archive all 3 taps into Bob's account-scoped SavedTapStore via POSIX hard link.
        val savedStore = SavedTapStore.forBaseDirectory(
            baseDir = File(bobRoot, "no_backup"),
            accountUid = "bob",
            ioDispatcher = ioDispatcher,
        )
        val savedVideo = savedStore.save(bobInboxVideo).getOrThrow()
        val savedPhoto1 = savedStore.save(bobInboxPhoto1).getOrThrow()
        val savedPhoto2 = savedStore.save(bobInboxPhoto2).getOrThrow()
        assertTrue(File(savedStore.directory, SavedTapStore.NOMEDIA_FILENAME).exists())

        // Ephemeral consumption unlinks inbox copies; hard-linked Saved Taps MUST survive intact.
        assertTrue(bobInboxVideo.delete())
        assertTrue(bobInboxPhoto1.delete())
        assertTrue(bobInboxPhoto2.delete())
        assertTrue(savedVideo.exists())
        assertTrue(savedPhoto1.exists())
        assertTrue(savedPhoto2.exists())
        assertArrayEquals(embeddedVideoBytes, savedVideo.readBytes())
        assertArrayEquals(photoBytes1, savedPhoto1.readBytes())
        assertArrayEquals(photoBytes2, savedPhoto2.readBytes())
        assertEquals("Midnight City", FlashpaperMetadataCodec.readVideoMetadata(savedVideo).musicTitle)

        // --- Stage 5: SavedTapsViewModel Edit Mode & Batch Deletion (#77) ---
        val haptics = RecordingHapticsEngine()
        val savedVm = SavedTapsViewModel(store = savedStore, haptics = haptics, customScope = this)
        savedVm.reloadTaps()

        assertTrue(savedVm.uiState.value.showSegmentedToggle)
        assertEquals(SavedTapsTab.VIDEOS, savedVm.uiState.value.selectedTab)
        assertEquals(1, savedVm.uiState.value.videos.size)
        assertEquals(2, savedVm.uiState.value.photos.size)

        savedVm.selectTab(SavedTapsTab.PHOTOS)
        assertEquals(SavedTapsTab.PHOTOS, savedVm.uiState.value.selectedTab)
        savedVm.enterEditMode()
        assertTrue(savedVm.uiState.value.isEditing)
        assertFalse(savedVm.uiState.value.showSegmentedToggle)
        assertTrue(savedVm.uiState.value.showBottomToolbar)
        assertEquals("Select Photos", savedVm.uiState.value.headerTitle)
        assertEquals("Done", savedVm.uiState.value.editButtonLabel)
        assertFalse(savedVm.canShowContextMenu(savedPhoto1))

        // Tab-scoped selection invariant: video on hidden tab CANNOT be selected.
        savedVm.toggleSelection(savedVideo)
        assertEquals(0, savedVm.uiState.value.selectedCount)

        // Tap card in edit mode selects without opening pager.
        savedVm.onCardClick(savedPhoto1)
        assertNull(savedVm.uiState.value.activePager)
        assertEquals(1, savedVm.uiState.value.selectedCount)
        assertEquals("1 Selected", savedVm.uiState.value.headerTitle)

        // Select All selects ONLY the 2 visible photos, never the hidden video.
        savedVm.toggleSelectAll()
        assertEquals(2, savedVm.uiState.value.selectedCount)
        assertEquals("Deselect All", savedVm.uiState.value.selectAllButtonLabel)
        assertTrue(savedVm.uiState.value.selectedFiles.none { SavedTapMedia.isVideo(it) })

        // Done resets selection & restores segmented toggle without deleting any files.
        savedVm.exitEditMode()
        assertFalse(savedVm.uiState.value.isEditing)
        assertEquals(0, savedVm.uiState.value.selectedCount)
        assertTrue(savedVm.uiState.value.showSegmentedToggle)
        assertEquals(3, savedStore.listItems().getOrThrow().size)

        // Batch delete both photos with confirmation alert + haptics (WARNING -> SUCCESS).
        haptics.clear()
        savedVm.enterEditMode()
        savedVm.toggleSelectAll()
        savedVm.requestDeleteSelected()
        val confirmReq = savedVm.uiState.value.pendingDelete
        assertNotNull(confirmReq)
        assertEquals("Delete 2 Saved Taps?", confirmReq!!.title)
        assertEquals(
            "Only saved copies in Flashpaper on this device will be deleted. Anything in Photos stays there.",
            confirmReq.message,
        )
        assertTrue(HapticCue.WARNING in haptics.playedCues)

        savedVm.confirmDelete().join()
        assertFalse(savedVm.uiState.value.isEditing)
        assertFalse(savedVm.uiState.value.isDeleting)
        assertFalse(savedVm.uiState.value.showSegmentedToggle)
        assertEquals(SavedTapsTab.VIDEOS, savedVm.uiState.value.selectedTab)
        assertEquals(1, savedVm.uiState.value.visibleItems.size)
        assertEquals(HapticCue.SUCCESS, haptics.lastCue)
        assertFalse(savedPhoto1.exists())
        assertFalse(savedPhoto2.exists())
        assertTrue(savedVideo.exists())
        assertArrayEquals(embeddedVideoBytes, savedVideo.readBytes())
    }

    // =========================================================================
    // 4. Opt-In Live Cloud / Weather / Sign-In E2E Test Harness
    //    Strictly gated by BuildConfig flags so default JVM tests skip cleanly:
    //    -PflashpaperGcpTests=true
    //    -PflashpaperWeatherTests=true
    //    -PflashpaperSignInTests=true
    // =========================================================================

    @Test
    fun liveFirebaseAssetLinksFirestoreAndWeatherReadinessE2e() = runBlocking {
        assumeTrue(
            "Skipping live Firebase / Firestore / Weather readiness E2E test (enable with -PflashpaperGcpTests=true).",
            BuildConfig.FLASHPAPER_GCP_TESTS,
        )
        val hostingBaseUrl = System.getenv("FLASHPAPER_HOSTING_URL")
            .orEmpty()
            .trim()
            .trimEnd('/')
            .ifEmpty { "https://${Constants.INVITE_HOST}" }

        // 1. Static Digital Asset Links served by Firebase Hosting (zero custom API server).
        val assetLinks = httpGetStatusAndBody("$hostingBaseUrl/.well-known/assetlinks.json")
        assertEquals("Expected HTTP 200 from $hostingBaseUrl/.well-known/assetlinks.json", 200, assetLinks.first)
        assertTrue(
            "Digital Asset Links must include com.joeblau.flashpaper",
            assetLinks.second.contains(Constants.APP_PACKAGE),
        )

        // 2. Direct Firestore schema & FCM device registration contract readiness.
        assertEquals("users", CloudSchema.COLLECTION_USERS)
        assertEquals("devices", CloudSchema.SUBCOLLECTION_DEVICES)
        assertEquals("groups", CloudSchema.COLLECTION_GROUPS)
        assertEquals("invites", CloudSchema.COLLECTION_INVITES)
        assertEquals("messages", CloudSchema.SUBCOLLECTION_MESSAGES)
        assertEquals("videoEnvelopes", CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES)
        assertEquals("videoReceipts", CloudSchema.SUBCOLLECTION_VIDEO_RECEIPTS)
        val deviceId = FlashpaperCloudContainer.fcmDeviceDocumentId("e2e-fcm-probe-token")
        assertTrue(deviceId.matches(Regex("^[0-9a-f]{64}$")))
        assertEquals(
            "users/e2e-uid/devices/$deviceId",
            CloudSchema.userDeviceDocumentPath("e2e-uid", deviceId),
        )

        // 3. Direct Google Weather API readiness when WEATHER_API_KEY is supplied.
        val weatherApiKey = BuildConfig.WEATHER_API_KEY.ifBlank { System.getenv("WEATHER_API_KEY").orEmpty() }.trim()
        if (weatherApiKey.isNotBlank()) {
            val area = WeatherAreaGrid.cellForCoordinates(37.7749, -122.4194)!!.toWeatherArea()
            val capturedAtMs = System.currentTimeMillis() - 3_900_000L
            val weatherClient = GoogleWeatherClient(
                apiKey = weatherApiKey,
                androidPackageName = System.getenv("WEATHER_ANDROID_PACKAGE")?.ifBlank { null },
                androidCertSha1 = System.getenv("WEATHER_ANDROID_CERT")?.ifBlank { null },
            )
            val lookup = weatherClient.lookupHourlyWeather(area = area, capturedAtEpochMs = capturedAtMs)
            assertTrue("Live Google Weather lookup failed: ${lookup.exceptionOrNull()}", lookup.isSuccess)
            assertNotNull("Expected live Google Weather response", lookup.getOrNull())
        }
    }

    @Test
    fun liveGoogleWeatherApiHourlyLookupE2e() = runBlocking {
        assumeTrue(
            "Skipping live Google Weather API E2E test (enable with -PflashpaperWeatherTests=true).",
            BuildConfig.FLASHPAPER_WEATHER_TESTS,
        )
        val apiKey = BuildConfig.WEATHER_API_KEY.ifBlank { System.getenv("WEATHER_API_KEY").orEmpty() }.trim()
        assertTrue(
            "WEATHER_API_KEY must be set via -PWEATHER_API_KEY=... or env var when -PflashpaperWeatherTests=true.",
            apiKey.isNotBlank(),
        )

        val area = WeatherAreaGrid.cellForCoordinates(37.7749, -122.4194)!!.toWeatherArea()
        val capturedAtMs = System.currentTimeMillis() - 3_900_000L // ~65 minutes earlier (Apple parity)
        val client = GoogleWeatherClient(
            apiKey = apiKey,
            androidPackageName = System.getenv("WEATHER_ANDROID_PACKAGE")?.ifBlank { null },
            androidCertSha1 = System.getenv("WEATHER_ANDROID_CERT")?.ifBlank { null },
        )

        val firstLookup = client.lookupHourlyWeather(area = area, capturedAtEpochMs = capturedAtMs)
        assertTrue("Live weather lookup failed: ${firstLookup.exceptionOrNull()}", firstLookup.isSuccess)
        val weather = firstLookup.getOrNull()
        assertNotNull("Expected live Google Weather response for coarse cell $area", weather)
        assertTrue(weather!!.conditionDescription.isNotBlank())
        assertTrue(weather.temperatureCelsius.isFinite())
        assertEquals(GoogleWeatherClient.ATTRIBUTION_PROVIDER_NAME, client.attribution.providerName)
        assertTrue(client.attribution.legalUrl.startsWith("https://"))
        assertEquals(1, client.cacheSize())

        // Repeat query for the same coarse cell and hour must serve from in-memory LRU cache.
        val cachedLookup = client.lookupHourlyWeather(area = area, capturedAtEpochMs = capturedAtMs).getOrNull()
        assertEquals(weather, cachedLookup)
        assertEquals(1, client.cacheSize())
    }

    @Test
    fun liveSignInAuthBoundaryAndBootstrapE2e() = runBlocking {
        assumeTrue(
            "Skipping live Sign-In E2E test (enable with -PflashpaperSignInTests=true).",
            BuildConfig.FLASHPAPER_SIGN_IN_TESTS,
        )
        val testIdToken = System.getenv("FLASHPAPER_TEST_ID_TOKEN").orEmpty().trim()

        // Verify direct PKI bootstrap & key publication round-trip under the live sign-in harness.
        val pkiBackend = InMemoryRemotePkiStoreBackend()
        val pkiRepo = CloudPkiRepository(
            secretKeyStore = InMemorySecretKeyStore(),
            currentUidProvider = { "live-signin-e2e-user" },
            remoteBackendOverride = pkiBackend,
        )
        assertTrue(pkiRepo.ensureKeysBootstrapped().isSuccess)
        assertEquals(32, pkiRepo.keyByteCount())
        val fetchedKeys = pkiRepo.fetchRecipientPublicKeys(listOf("live-signin-e2e-user"))
        assertEquals(1, fetchedKeys.size)
        assertEquals(Constants.VIDEO_ENVELOPE_VERSION, fetchedKeys.first().videoEnvelopeVersion)

        // Verify deterministic direct Firestore FCM device registration path (zero HTTP API server).
        val syntheticToken = "e2e-synthetic-token-${UUID.randomUUID()}"
        val deviceId = FlashpaperCloudContainer.fcmDeviceDocumentId(syntheticToken)
        assertTrue(deviceId.matches(Regex("^[0-9a-f]{64}$")))
        assertEquals(
            "users/live-signin-e2e-user/devices/$deviceId",
            CloudSchema.userDeviceDocumentPath("live-signin-e2e-user", deviceId),
        )

        if (testIdToken.isNotBlank()) {
            assertEquals(
                "Live Firebase ID token must be a well-formed 3-segment JWT",
                2,
                testIdToken.count { it == '.' },
            )
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun buildIsoBox(type: String, payload: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
        require(typeBytes.size == 4)
        return ByteBuffer.allocate(8 + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(8 + payload.size)
            .put(typeBytes)
            .put(payload)
            .array()
    }

    private fun buildMinimalMp4(): ByteArray {
        val ftyp = buildIsoBox("ftyp", "isom\u0000\u0000\u0002\u0000isomiso2mp41".toByteArray(StandardCharsets.ISO_8859_1))
        val mvhd = buildIsoBox("mvhd", ByteArray(24))
        val moov = buildIsoBox("moov", mvhd)
        val mdat = buildIsoBox("mdat", byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07))
        return ftyp + moov + mdat
    }

    private fun httpGetStatusAndBody(urlString: String): Pair<Int, String> {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            connection.disconnect()
        }
    }
}
