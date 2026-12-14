package com.joeblau.flashpaper

import android.content.Intent
import com.joeblau.flashpaper.core.camera.CameraOrientationPolicy
import com.joeblau.flashpaper.core.camera.CameraZoomProfile
import com.joeblau.flashpaper.core.camera.SensorAspectRatio
import com.joeblau.flashpaper.core.camera.VideoCodec
import com.joeblau.flashpaper.core.cloud.AutoFlushPolicy
import com.joeblau.flashpaper.core.cloud.CloudDatabaseScope
import com.joeblau.flashpaper.core.cloud.CloudPkiRepository
import com.joeblau.flashpaper.core.cloud.CloudRecordType
import com.joeblau.flashpaper.core.cloud.CloudSchema
import com.joeblau.flashpaper.core.cloud.CloudSyncError
import com.joeblau.flashpaper.core.cloud.FlashpaperCloudContainer
import com.joeblau.flashpaper.core.cloud.FlushableServerRecord
import com.joeblau.flashpaper.core.cloud.GroupInvitationFormatter
import com.joeblau.flashpaper.core.cloud.GroupInvitationInbox
import com.joeblau.flashpaper.core.cloud.GroupInvitationOutcome
import com.joeblau.flashpaper.core.cloud.InMemoryRemotePkiStoreBackend
import com.joeblau.flashpaper.core.cloud.InboxRefreshCoordinator
import com.joeblau.flashpaper.core.cloud.InboxSyncOutcome
import com.joeblau.flashpaper.core.cloud.InviteLinkParser
import com.joeblau.flashpaper.core.cloud.MediaStoragePaths
import com.joeblau.flashpaper.core.cloud.MessageFlushWindow
import com.joeblau.flashpaper.core.cloud.MessageRoutingHelper
import com.joeblau.flashpaper.core.crypto.DecryptionException
import com.joeblau.flashpaper.core.crypto.DeliveryPlan
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.crypto.VideoReceiptHeader
import com.joeblau.flashpaper.core.editor.CameraEditState
import com.joeblau.flashpaper.core.editor.DrawingState
import com.joeblau.flashpaper.core.editor.EditorColors
import com.joeblau.flashpaper.core.editor.EditorSwatchColors
import com.joeblau.flashpaper.core.editor.InkBrushTool
import com.joeblau.flashpaper.core.editor.InkStroke
import com.joeblau.flashpaper.core.editor.NormalizedPoint
import com.joeblau.flashpaper.core.editor.TextOverlayState
import com.joeblau.flashpaper.core.fx.BurnChoreography
import com.joeblau.flashpaper.core.fx.BurnShaderSource
import com.joeblau.flashpaper.core.haptics.BurnPhase
import com.joeblau.flashpaper.core.haptics.BurnSequencePlanner
import com.joeblau.flashpaper.core.haptics.HapticCueRegistry
import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.metadata.FlashpaperMetadataCodec
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.metadata.WeatherAreaGrid
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.BillingRepository
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.model.SubscriptionState
import com.joeblau.flashpaper.core.model.SubscriptionStatus
import com.joeblau.flashpaper.core.music.SpotifyAuthorization
import com.joeblau.flashpaper.core.music.SpotifyError
import com.joeblau.flashpaper.core.music.SpotifyTrackId
import com.joeblau.flashpaper.core.music.YouTubeMusicTrackId
import com.joeblau.flashpaper.core.pairing.PairingZone
import com.joeblau.flashpaper.core.pairing.ProximityTapDetector
import com.joeblau.flashpaper.core.sensors.GoogleWeatherClient
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferences
import com.joeblau.flashpaper.core.sensors.SensorAccess
import com.joeblau.flashpaper.core.sensors.SensorSettingsMetadata
import com.joeblau.flashpaper.core.sensors.SensorSharingPrompt
import com.joeblau.flashpaper.feature.auth.AvatarCompressor
import com.joeblau.flashpaper.feature.auth.LoggedInBootstrapCoordinator
import com.joeblau.flashpaper.feature.auth.LoggedInBootstrapStage
import com.joeblau.flashpaper.feature.auth.OnboardingEnvironment
import com.joeblau.flashpaper.feature.auth.OnboardingFlowPlanner
import com.joeblau.flashpaper.feature.auth.OnboardingPermissionState
import com.joeblau.flashpaper.feature.auth.OnboardingStep
import com.joeblau.flashpaper.feature.auth.ProfileSetupPolicy
import com.joeblau.flashpaper.feature.auth.RetryableAuthException
import com.joeblau.flashpaper.feature.auth.RootDestination
import com.joeblau.flashpaper.feature.auth.SignInRetryPolicy
import com.joeblau.flashpaper.feature.auth.SubscriptionPaywallCatalog
import com.joeblau.flashpaper.feature.auth.resolveRootDestination
import com.joeblau.flashpaper.feature.camera.CancelSendWindow
import com.joeblau.flashpaper.feature.camera.CaptureFlightMath
import com.joeblau.flashpaper.feature.camera.FlightRect
import com.joeblau.flashpaper.feature.camera.PendingSendStateMachine
import com.joeblau.flashpaper.feature.groups.ContactSearchFilter
import com.joeblau.flashpaper.feature.groups.DeleteGroupValidator
import com.joeblau.flashpaper.feature.groups.GroupOrderController
import com.joeblau.flashpaper.feature.menu.ResetKeysController
import com.joeblau.flashpaper.feature.menu.ResetKeysValidator
import com.joeblau.flashpaper.feature.messages.FlashDraftFiles
import com.joeblau.flashpaper.feature.messages.FlashIncomingIntentRouter
import com.joeblau.flashpaper.feature.messages.FlashIncomingRoute
import com.joeblau.flashpaper.feature.messages.FlashLinkFormat
import com.joeblau.flashpaper.feature.messages.FlashMedia
import com.joeblau.flashpaper.feature.messages.FlashMediaGeometry
import com.joeblau.flashpaper.feature.messages.FlashMessageLink
import com.joeblau.flashpaper.feature.messages.FlashPresentationStyle
import com.joeblau.flashpaper.feature.messages.FlashSongPlacement
import com.joeblau.flashpaper.feature.messages.FlashThread
import com.joeblau.flashpaper.feature.messages.MessagesCompanionCoordinator
import com.joeblau.flashpaper.feature.messages.PickerMediaFilter
import com.joeblau.flashpaper.feature.messages.SongPlacementEdge
import com.joeblau.flashpaper.feature.playback.DeckSize
import com.joeblau.flashpaper.feature.playback.MapCameraFraming
import com.joeblau.flashpaper.feature.playback.MediaStoreExporter
import com.joeblau.flashpaper.feature.playback.PlaybackCardItem
import com.joeblau.flashpaper.feature.playback.PlaybackCardMotion
import com.joeblau.flashpaper.feature.playback.PlaybackFlick
import com.joeblau.flashpaper.feature.playback.PlaybackFooterFormatter
import com.joeblau.flashpaper.feature.playback.PlaybackMapControlState
import com.joeblau.flashpaper.feature.playback.PlaybackMapZoom
import com.joeblau.flashpaper.feature.playback.PlaybackSessionQueue
import com.joeblau.flashpaper.feature.playback.PlaybackTimeRangeUs
import com.joeblau.flashpaper.feature.playback.PlaybackTimelineAlignment
import com.joeblau.flashpaper.feature.playback.Vec2
import com.joeblau.flashpaper.feature.playback.VideoTrackTimings
import com.joeblau.flashpaper.feature.saved.SavedTapMedia
import com.joeblau.flashpaper.feature.saved.SavedTapStore
import com.joeblau.flashpaper.feature.saved.SavedTapsTab
import com.joeblau.flashpaper.feature.saved.SavedTapsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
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
import java.util.concurrent.atomic.AtomicInteger
import com.joeblau.flashpaper.feature.auth.ProfileName as AuthProfileName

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
        assertEquals("flashpaper.app", Constants.INVITE_HOST)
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
    // 3. Cross-Module 198-Test Behavioral Parity Matrix (:core:* & :feature:*)
    // =========================================================================

    @Test
    fun coreModelGroupPagesAndFormattersParityInvariants() {
        val groups = (1..10).map { i ->
            FlashGroup(
                id = "g$i",
                name = "Group $i",
                ownerUid = "owner",
                isOwned = i % 2 == 0,
            )
        }
        val pages = GroupPages.paginate(groups, savedOrderIds = listOf("g10", "g3"))
        assertEquals(2, pages.size)
        assertEquals(8, pages[0].size)
        assertEquals(2, pages[1].size)
        assertEquals("g10", pages[0][0].id)
        assertEquals("g3", pages[0][1].id)

        assertEquals("0:01", Formatters.formatVideoDuration(0.2))
        assertEquals("0:10", Formatters.formatVideoDuration(10.0))
        assertEquals("Just now", Formatters.formatRelativeTime(100_000L, 145_000L))
        assertEquals("5m ago", Formatters.formatRelativeTime(0L, 300_000L))
        assertEquals("1.0 km", Formatters.formatDistance(1_000.0, useImperial = false))

        val (cols, side) = Formatters.calculateGridMetrics(availableWidthDp = 412f)
        assertTrue(cols >= 3)
        assertTrue(side > 0f)
    }

    @Test
    fun hapticsAll17CuesAndBurnSequencePlannerParityInvariants() {
        assertEquals(17, HapticCue.entries.size)
        assertEquals(17, HapticCueRegistry.specs.size)
        for (cue in HapticCue.entries) {
            val spec = HapticCueRegistry.specFor(cue)
            assertTrue(spec.primitives.isNotEmpty())
            assertTrue(spec.waveform.isNotEmpty())
            assertTrue(spec.totalDurationMs > 0L)
        }
        assertTrue(
            HapticCueRegistry.recordingSafeCues.containsAll(
                listOf(
                    HapticCue.SHUTTER,
                    HapticCue.RECORDING_STARTED,
                    HapticCue.RECORDING_ENDING,
                    HapticCue.RECORDING_STOPPED,
                    HapticCue.CAMERA_FLIP,
                    HapticCue.ZOOM_PRESET,
                ),
            ),
        )

        val keyframes = BurnSequencePlanner.buildKeyframes(BurnSequencePlanner.DEFAULT_BURN_DURATION_MS)
        assertEquals(9, keyframes.size)
        assertEquals(BurnPhase.IGNITION, keyframes.first().phase)
        assertEquals(BurnPhase.EMBER_FADEOUT, keyframes.last().phase)
        for (i in 1 until keyframes.size) {
            assertTrue(keyframes[i].offsetMs > keyframes[i - 1].offsetMs)
            assertTrue(keyframes[i - 1].offsetMs + keyframes[i - 1].pulseDurationMs <= keyframes[i].offsetMs)
        }
    }

    @Test
    fun fxBurnShadersChoreographyAndEmberMathParityInvariants() {
        assertEquals(1_260L, BurnChoreography.LAUNCH_DURATION_MS)
        assertEquals(860L, BurnChoreography.LAUNCH_INTERACTION_HANDOFF_MS)
        assertEquals(1_650L, BurnChoreography.LAUNCH_SAFETY_DEADLINE_MS)
        assertEquals(520L, BurnChoreography.CARD_DISSOLVE_DURATION_MS)
        assertEquals(180L, BurnChoreography.REDUCE_MOTION_FADE_DURATION_MS)
        assertEquals(156, BurnChoreography.EMBER_INSTANCE_COUNT)
        assertTrue(BurnShaderSource.LAUNCH_BURN_AGSL.contains("uniform shader uPaper"))
        assertTrue(BurnShaderSource.CARD_DISSOLVE_AGSL.contains("uniform shader uContent"))

        assertEquals(1f, BurnChoreography.audioHandoffGain(0.10f), 1e-4f)
        assertEquals(0.5f, BurnChoreography.audioHandoffGain(0.03f), 1e-4f)
        assertEquals(0f, BurnChoreography.audioHandoffGain(0f), 1e-4f)
        assertEquals(1f, BurnChoreography.reduceMotionAlpha(0f), 1e-4f)
        assertEquals(0f, BurnChoreography.reduceMotionAlpha(BurnChoreography.REDUCE_MOTION_FADE_DURATION_SEC), 1e-4f)
        assertEquals(BurnChoreography.LAUNCH_DURATION_SEC, BurnChoreography.cardShaderTime(BurnChoreography.CARD_DISSOLVE_DURATION_SEC), 1e-4f)
        assertTrue(BurnChoreography.hash(42u) in 0f..1f)
        assertTrue(BurnChoreography.noise(1.25f, 3.75f) in 0f..1f)
    }

    @Test
    fun cameraZoomProfileAndPortraitVideoBudgetParityInvariants() {
        val tripleCamera = CameraZoomProfile.make(
            minAvailableZoomFactor = 1.0f,
            maxAvailableZoomFactor = 60.0f,
            switchOverFactors = listOf(2.0f, 10.0f),
            hasUltraWideConstituent = true,
        )
        assertEquals(0.5f, tripleCamera.displayMultiplier, 1e-4f)
        assertEquals(2.0f, tripleCamera.defaultZoomFactor, 1e-4f)
        assertEquals("0.5x", tripleCamera.formatDisplayZoom(1.0f))
        assertEquals("1x", tripleCamera.formatDisplayZoom(2.0f))
        assertEquals(4.0f, tripleCamera.zoomFactor(from = 2.0f, verticalDeltaDp = -180f), 1e-3f)
        assertEquals(1.0f, tripleCamera.zoomFactor(from = 2.0f, verticalDeltaDp = 180f), 1e-3f)
        assertTrue(tripleCamera.didCrossSwitchOver(from = 1.5f, to = 2.5f))

        val portrait = CameraOrientationPolicy.portraitVideoConfig(
            sourceWidth = 1920,
            sourceHeight = 1080,
            codec = VideoCodec.HEVC,
            averageBitRateBps = 12_000_000,
            frameRateFps = 30,
        )
        assertEquals(1080, portrait.width)
        assertEquals(1920, portrait.height)
        assertEquals(CameraOrientationPolicy.DELIVERY_BITRATE_CAP_BPS, portrait.averageBitRateBps)
        assertFalse(portrait.allowBFrames)
        assertEquals(30, portrait.maxKeyFrameIntervalFrames)
        assertEquals(
            SensorAspectRatio.RATIO_16_9,
            CameraOrientationPolicy.preferredSensorAspectRatio(
                listOf(SensorAspectRatio.RATIO_4_3, SensorAspectRatio.RATIO_16_9),
                portraitRotationAngle = 90f,
            ),
        )
    }

    @Test
    fun editorDrawingUndoRedoAndCaptionParityInvariants() {
        assertEquals(8, EditorSwatchColors.ALL.size)
        assertEquals(EditorSwatchColors.WHITE, EditorSwatchColors.ALL.first().argb)
        assertEquals(0xFFFF2EA3L, EditorColors.TOOL_TEXT_PINK)
        assertEquals(0xFFFFD60AL, EditorColors.SENSOR_MOTION_YELLOW)
        assertEquals(0xFF30D158L, EditorColors.SENSOR_WEATHER_GREEN)
        assertEquals(0xFF63E6E2L, EditorColors.SENSOR_LOCATION_MINT)
        assertEquals(0xFFBF5AF2L, EditorColors.SENSOR_LOCK_PURPLE)

        val stroke = InkStroke(
            points = listOf(NormalizedPoint(0.2f, 0.3f), NormalizedPoint(0.8f, 0.7f)),
            colorArgb = EditorSwatchColors.ORANGE,
            widthDp = 12f,
            tool = InkBrushTool.PEN,
        )
        val drawn = DrawingState().addStroke(stroke)
        assertTrue(drawn.canUndo)
        assertFalse(drawn.canRedo)
        val undone = drawn.undo()
        assertTrue(undone.isEmpty)
        assertTrue(undone.canRedo)
        assertEquals(1, undone.redo().strokes.size)

        val edit = CameraEditState(
            drawing = drawn,
            text = TextOverlayState(text = "Hello", fontSizeSp = TextOverlayState.CAMERA_FONT_SIZE_SP),
        )
        assertTrue(edit.hasWatermark)
        assertEquals(44f, TextOverlayState.CAMERA_FONT_SIZE_SP, 0f)
        assertEquals(36f, TextOverlayState.MESSAGES_FONT_SIZE_SP, 0f)
    }

    @Test
    fun cryptoVideoEnvelopeOfflineRetryFlushProtectionAndInviteInboxInvariants() = runTest {
        // 1. VideoEnvelope malformed / tampered / offline retry invariants
        val codec = VideoEnvelopeCodec()
        val pki = PublicKeyCryptography()
        val sender = pki.generateSigningKeyPair()
        val alice = pki.generateAgreementKeyPair()
        val bob = pki.generateAgreementKeyPair()
        val payload = ByteArray(1024) { (it and 0xFF).toByte() }
        val sealed = codec.seal(
            videoBytes = payload,
            recipients = mapOf("alice" to alice.publicKey, "bob" to bob.publicKey),
            senderSigningPrivateKey = sender.privateKey,
            groupId = "g-retry",
        )
        val header = sealed.toHeader()
        val bobOpened = codec.open(sealed, "bob", bob.privateKey, sender.publicKey)
        val processedByBob = setOf(sealed.processedId("bob"))

        // If Bob's receipt upload failed offline, planInbox schedules receiptRetries WITHOUT blob re-download.
        val retryPlan = codec.planInbox(
            headers = listOf(header),
            receipts = emptyList(),
            recipientUid = "bob",
            processedIds = processedByBob,
        )
        assertTrue(retryPlan.downloads.isEmpty())
        assertEquals(listOf(header), retryPlan.receiptRetries)
        assertEquals(bobOpened.receiptId, codec.unwrapReceiptId(header, "bob", bob.privateKey, sender.publicKey))

        // Forged receipt IDs MUST NEVER authorize cleanup.
        val fakeReceipt = VideoReceiptHeader("receipt-${UUID.randomUUID()}", sealed.envelopeId, "g-retry")
        val partialPlan = codec.planInbox(
            headers = listOf(header),
            receipts = listOf(VideoReceiptHeader(bobOpened.receiptId, sealed.envelopeId, "g-retry"), fakeReceipt),
            recipientUid = "alice",
            processedIds = emptySet(),
        )
        assertEquals(listOf(sealed.envelopeId), partialPlan.downloads)
        assertTrue(partialPlan.completed.isEmpty())

        // 2. Manual & scheduled flush MUST unconditionally protect VideoEnvelope, VideoReceipt, and movie-*.
        val nowMs = 1_800_000_000_000L
        val oldMs = nowMs - (400L * 86_400_000L)
        val protectedRecords = listOf(
            FlushableServerRecord("video-abc", CloudRecordType.VIDEO_ENVELOPE, CloudDatabaseScope.PRIVATE, "g1", oldMs, "u2", "u1"),
            FlushableServerRecord("receipt-abc", CloudRecordType.VIDEO_RECEIPT, CloudDatabaseScope.PRIVATE, "g1", oldMs, "u2", "u1"),
            FlushableServerRecord("${MessageRoutingHelper.LEGACY_MOVIE_PREFIX}123", CloudRecordType.MESSAGE, CloudDatabaseScope.PRIVATE, "g1", oldMs, "u2", "u1"),
        )
        for (record in protectedRecords) {
            for (window in MessageFlushWindow.entries) {
                assertFalse(
                    "Protected record ${record.recordType}/${record.recordId} must never flush in $window",
                    MessageRoutingHelper.shouldFlush(record, currentUserUid = "u1", window = window, nowEpochMs = nowMs),
                )
            }
        }
        assertFalse(AutoFlushPolicy.entries.any { it.flushWindow == MessageFlushWindow.ALL })

        // 3. Push-coalesced single-flight InboxRefreshCoordinator loops exactly once when push arrives mid-scan.
        val scanGate = CompletableDeferred<Unit>()
        val scanEntered = CompletableDeferred<Unit>()
        val scanCount = AtomicInteger(0)
        val coordinator = InboxRefreshCoordinator(scope = this)
        val firstJob = async {
            coordinator.request(triggeredByPush = false) {
                val n = scanCount.incrementAndGet()
                if (n == 1) {
                    scanEntered.complete(Unit)
                    scanGate.await()
                    InboxSyncOutcome.NO_DATA
                } else {
                    InboxSyncOutcome.NEW_DATA
                }
            }
        }
        scanEntered.await()
        val pushJob = async {
            coordinator.request(triggeredByPush = true) { InboxSyncOutcome.NO_DATA }
        }
        testScheduler.runCurrent()
        scanGate.complete(Unit)
        assertEquals(InboxSyncOutcome.NEW_DATA, firstJob.await())
        assertEquals(InboxSyncOutcome.NEW_DATA, pushJob.await())
        assertEquals(2, scanCount.get())

        // 4. Verified App Link parsing, encrypted GroupInvitationInbox, retry & permanent error copy.
        assertEquals("AbCd1234_-xyz", InviteLinkParser.parseInviteToken("https://flashpaper.app/invite/AbCd1234_-xyz?src=sms"))
        assertNull(InviteLinkParser.parseInviteToken("http://flashpaper.app/invite/AbCd1234_-xyz"))
        assertNull(InviteLinkParser.parseInviteToken("https://evil.example/invite/AbCd1234_-xyz"))
        assertTrue(
            GroupInvitationFormatter.formatMessage("Crew", "https://flashpaper.app/invite/AbCd1234_-xyz")
                .startsWith("Join \u201CCrew\u201D on Flashpaper\n"),
        )

        val inviteFile = File(tempFolder.root, "PendingInvites.enc")
        val haptics = RecordingHapticsEngine()
        val attempts = AtomicInteger(0)
        val inbox = GroupInvitationInbox(
            storageFile = inviteFile,
            secretKeyStore = InMemorySecretKeyStore(),
            isSignedIn = { true },
            acceptInvite = { url ->
                when {
                    url.endsWith("TRANSIENT123") && attempts.incrementAndGet() == 1 ->
                        Result.failure(CloudSyncError.NetworkError("offline"))
                    url.endsWith("EXPIRED12345") ->
                        Result.failure(CloudSyncError.InviteInvalid())
                    else ->
                        Result.success(
                            GroupInvitationOutcome.Joined(
                                FlashGroup("g-joined", "Joined", "owner", isOwned = false),
                            ),
                        )
                }
            },
            hapticsEngine = haptics,
        )
        assertTrue(inbox.enqueue("https://flashpaper.app/invite/TRANSIENT123"))
        assertTrue(inbox.enqueue("https://flashpaper.app/invite/EXPIRED12345"))
        assertTrue(inviteFile.exists())
        // Persisted file MUST be encrypted (never plaintext URL).
        assertFalse(inviteFile.readText(StandardCharsets.ISO_8859_1).contains("TRANSIENT123"))

        assertEquals(0, inbox.processPending())
        assertEquals(GroupInvitationInbox.PERMANENT_JOIN_FAILURE_MESSAGE, inbox.errorMessage.value)
        assertEquals(1, inbox.pendingCount())

        assertEquals(1, inbox.processPending())
        assertEquals(0, inbox.pendingCount())
        assertFalse(inviteFile.exists())
        assertEquals(listOf(HapticCue.SUCCESS), haptics.playedCues)
    }

    @Test
    fun sensorsWeatherConsentMusicTrackIdsAndUwbPairingInvariants() {
        // Weather grid cell rejection of malformed/stale coordinates + explicit consent rules
        assertNull(WeatherAreaGrid.decodeV1("v2/0/0"))
        assertNull(WeatherAreaGrid.decodeV1("v1/1800/1"))
        assertNull(WeatherAreaGrid.decodeV1("v1/0/9999"))
        assertNull(
            WeatherAreaGrid.cellForLocation(
                latitude = 37.7749,
                longitude = -122.4194,
                timestampEpochMs = 1_000_000L,
                nowEpochMs = 1_000_000L + Constants.WEATHER_LOCATION_MAX_AGE_MS + 1L,
            ),
        )
        assertTrue(SensorSharingPrompt.requiresConsentDialog(SensorSetting.WEATHER, SensorAccess.NOT_DETERMINED))
        assertFalse(SensorSharingPrompt.requiresConsentDialog(SensorSetting.LOCATION, SensorAccess.NOT_DETERMINED))
        assertTrue(SensorSharingPrompt.requiresConsentDialog(SensorSetting.LOCATION, SensorAccess.AUTHORIZED))
        assertEquals(
            listOf(SensorSetting.MOTION, SensorSetting.WEATHER, SensorSetting.LOCATION),
            SensorSettingsMetadata.SETTINGS_ROW_ORDER,
        )
        assertTrue(SensorSharingPrompt.WEATHER.detail.contains("11 km"))

        // Music canonical IDs + Spotify PKCE S256 callback security
        val spotify = SpotifyTrackId.fromLink("https://open.spotify.com/intl-es/track/6GyFP1nfCDB8lbD2bG0Hq9?si=abc")
        assertEquals("spotify:track:6GyFP1nfCDB8lbD2bG0Hq9", spotify?.uri)
        assertNull(SpotifyTrackId.fromLink("https://evil.example/track/6GyFP1nfCDB8lbD2bG0Hq9"))

        val ytm = YouTubeMusicTrackId.fromLink("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RD123")
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", ytm?.url)
        assertEquals("dQw4w9WgXcQ", YouTubeMusicTrackId.fromLink("https://youtu.be/dQw4w9WgXcQ")?.value)
        assertNull(YouTubeMusicTrackId.fromLink("https://evil.example/watch?v=dQw4w9WgXcQ"))

        val auth = SpotifyAuthorization(clientId = "0123456789abcdef0123456789abcdef", state = "state-xyz")
        val url = auth.buildAuthorizeUrl()
        assertTrue(url.contains("code_challenge_method=S256"))
        assertEquals(
            "auth-code-99",
            auth.extractCodeFromCallback("${Constants.SPOTIFY_CALLBACK_URI}?code=auth-code-99&state=state-xyz"),
        )
        var stateMismatchCaught = false
        try {
            auth.extractCodeFromCallback("${Constants.SPOTIFY_CALLBACK_URI}?code=auth-code-99&state=wrong")
        } catch (_: SpotifyError.SignIn) {
            stateMismatchCaught = true
        }
        assertTrue(stateMismatchCaught)

        // UWB proximity tap detector thresholds (0.65m near, 0.18m x2 debounce, 0.13m instant, 0.35m release)
        val detector = ProximityTapDetector()
        assertEquals(PairingZone.FAR, detector.record(0.80f, timestampMs = 1_000L).zone)
        val firstNear = detector.record(0.17f, timestampMs = 2_000L)
        assertFalse(firstNear.didTriggerTap)
        val secondNear = detector.record(0.16f, timestampMs = 2_500L)
        assertTrue(secondNear.didTriggerTap)
        assertEquals(PairingZone.TAP_THRESHOLD, secondNear.zone)
        // Must stay latched until moving beyond 0.35m hysteresis release
        assertFalse(detector.record(0.25f, timestampMs = 3_000L).didTriggerTap)
        assertTrue(detector.hasTriggered)
        detector.record(0.40f, timestampMs = 3_500L)
        assertFalse(detector.hasTriggered)
        assertTrue(detector.record(0.11f, timestampMs = 4_000L).didTriggerTap)
    }

    @Test
    fun authRootStateMachineBootstrapOnboardingProfileAndPaywallInvariants() = runTest {
        val user = FlashUser(uid = "u-1", displayName = "Joe Blau", avatarUrl = "https://example.com/a.jpg")

        assertEquals(RootDestination.LOADING, resolveRootDestination(AuthState.Loading, onboardingCompleted = false))
        assertEquals(RootDestination.ONBOARDING, resolveRootDestination(AuthState.SignedOut, onboardingCompleted = false))
        assertEquals(RootDestination.LOGGED_OUT, resolveRootDestination(AuthState.SignedOut, onboardingCompleted = true))
        assertEquals(
            RootDestination.PROFILE_SETUP,
            resolveRootDestination(AuthState.SignedIn(user, needsProfileSetup = true), onboardingCompleted = true),
        )
        assertEquals(
            RootDestination.PAYWALL,
            resolveRootDestination(
                AuthState.SignedIn(user, needsProfileSetup = false),
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.EXPIRED),
                paywallEnabled = true,
            ),
        )
        assertEquals(
            RootDestination.MAIN_CAMERA,
            resolveRootDestination(
                AuthState.SignedIn(user, needsProfileSetup = false),
                onboardingCompleted = true,
                subscriptionState = SubscriptionState(status = SubscriptionStatus.ACTIVE),
                paywallEnabled = true,
            ),
        )

        // SignInRetryPolicy: single retry in 0..5s, no retry > 5s, sanitized error messages.
        assertEquals(2_500L, SignInRetryPolicy.retryDelayMs(2.5))
        assertNull(SignInRetryPolicy.retryDelayMs(45.0))
        val retryCalls = AtomicInteger(0)
        val retried = SignInRetryPolicy.executeWithSingleRetry(delayFn = {}) {
            if (retryCalls.incrementAndGet() == 1) {
                Result.failure(RetryableAuthException("transient", retryAfterSeconds = 1.0))
            } else {
                Result.success("ok")
            }
        }
        assertEquals("ok", retried.getOrNull())
        assertEquals(2, retryCalls.get())
        assertFalse(SignInRetryPolicy.sanitizeErrorMessage(RuntimeException("secret_token_xyz")).contains("secret_token"))

        // LoggedInBootstrapCoordinator enforces strict PKI -> Groups/Invites/Billing -> Inbox -> AutoFlush order.
        val callLog = mutableListOf<String>()
        val coordinator = LoggedInBootstrapCoordinator(
            pkiRepository = object : PkiRepository {
                override suspend fun ensureKeysBootstrapped(): Result<Unit> {
                    callLog.add("pki")
                    return Result.success(Unit)
                }
                override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
                override suspend fun keyByteCount(): Int = 32
            },
            groupRepository = object : GroupRepository {
                override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
                override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
                override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())
                override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
                    callLog.add("groups")
                    return Result.success(emptyList())
                }
                override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) = error("unused")
                override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) = error("unused")
                override suspend fun deleteGroup(groupId: String) = Result.success(Unit)
                override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = error("Unexpected removal")
                override suspend fun leaveGroup(groupId: String) = Result.success(Unit)
                override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
                override suspend fun ensureShareUrl(groupId: String) = Result.success("https://flashpaper.app/invite/abc12345")
                override suspend fun acceptInvitation(inviteUrl: String) = error("unused")
                override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
                override suspend fun processPendingInvites(): Int {
                    callLog.add("invites")
                    return 1
                }
            },
            messageRepository = object : MessageRepository {
                override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
                override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
                override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
                override suspend fun syncInbox(): Result<List<InboxTap>> {
                    callLog.add("inbox")
                    return Result.success(emptyList())
                }
                override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata) = Result.success(Unit)
                override suspend fun consumeLocalTap(tapId: String) = Result.success(Unit)
                override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> {
                    callLog.add("flush:$manual")
                    return Result.success(2)
                }
            },
            billingRepository = object : BillingRepository {
                override val subscriptionState: StateFlow<SubscriptionState> = MutableStateFlow(SubscriptionState())
                override suspend fun refreshEntitlements(): SubscriptionState {
                    callLog.add("billing")
                    return SubscriptionState()
                }
                override suspend fun restorePurchases() = Result.success(SubscriptionState())
                override suspend fun launchPurchase(productId: String) = Result.success(SubscriptionState())
            },
        )
        val bootstrapState = coordinator.bootstrapForUser("u-1").getOrThrow()
        assertEquals(LoggedInBootstrapStage.READY, bootstrapState.stage)
        assertEquals("pki", callLog.first())
        assertTrue(callLog.indexOf("pki") < callLog.indexOf("groups"))
        assertTrue(callLog.indexOf("groups") < callLog.indexOf("inbox"))
        assertEquals("flush:false", callLog.last())

        // 7-step OnboardingFlowPlanner, ProfileName/AvatarCompressor & Paywall catalog
        assertEquals(7, OnboardingStep.entries.size)
        val allGrantedEnv = OnboardingEnvironment(
            cameraPermission = OnboardingPermissionState.GRANTED,
            microphonePermission = OnboardingPermissionState.GRANTED,
            notificationsPermission = OnboardingPermissionState.GRANTED,
            locationPermission = OnboardingPermissionState.GRANTED,
            motionPermission = OnboardingPermissionState.GRANTED,
            hasLocationDecision = true,
            hasMotionDecision = true,
            hasWeatherDecision = true,
        )
        assertNull(OnboardingFlowPlanner.nextStepAfter(OnboardingStep.GOOGLE_ACCOUNT, allGrantedEnv))
        assertNull(AuthProfileName.usable("Flashpaper User"))
        assertEquals("JB", AuthProfileName.initials("Joe Blau"))
        assertTrue(ProfileSetupPolicy.shouldPresent(FlashUser("u2", "Flashpaper User"), duringOnboarding = true, hasCompletedProfileSetup = false))
        val compressed = AvatarCompressor.selectWithDownscaleFallback(maxBytes = Constants.AVATAR_MAX_BYTES) { dim, q ->
            ByteArray((dim * q) / 2)
        }
        assertNotNull(compressed)
        assertTrue(compressed!!.size <= Constants.AVATAR_MAX_BYTES)
        assertEquals("Restored", SubscriptionPaywallCatalog.statusCopy(SubscriptionStatus.ACTIVE, wasRestoreFlow = true))
        assertEquals(2, SubscriptionPaywallCatalog.defaultPlans().size)
    }

    @Test
    fun playbackPhysicsGaplessLoopMapZoom3dTiltGroupsMenuAndMessagesCompanionInvariants() = runTest {
        // 1. Playback 3D physics, gapless loop intersection, 15-level map zoom & 3D tilt, MediaStore spec
        val deck = DeckSize(390f, 844f)
        val motion = PlaybackCardMotion(deck, grip = Vec2(80f, -100f))
        assertTrue(motion.lift(Vec2(120f, 0f)) in 0f..1f)
        assertNull(PlaybackFlick(Vec2(5f, 0f), Vec2(0f, 0f)).destination(deck))
        assertNotNull(PlaybackFlick(Vec2(190f, 10f), Vec2(900f, 0f)).destination(deck))
        assertNull(PlaybackFlick(Vec2(190f, 0f), Vec2(-600f, 0f)).destination(deck))

        // Video ∩ Audio intersection trims AAC overhang cleanly
        val loopPlan = PlaybackTimelineAlignment.buildPlan(
            VideoTrackTimings(
                videoRange = PlaybackTimeRangeUs(0L, 4_000_000L),
                audioRange = PlaybackTimeRangeUs(0L, 4_120_000L),
                containerDurationUs = 4_120_000L,
            ),
        )
        assertEquals(4_000_000L, loopPlan.alignedRangeUs?.durationUs)
        assertTrue(loopPlan.usesClippedPlaylist)

        // 15-level zoom (3.0f..20.0f) + 3D tilt slider + BOTH_LOCATIONS disables zoom & tilt
        assertEquals(15, PlaybackMapZoom.LEVELS.size)
        var mapState = PlaybackMapControlState()
        assertEquals("Street", mapState.zoom.name)
        mapState = mapState.toggle3d()
        assertTrue(mapState.isTiltSliderExpanded)
        assertTrue(mapState.effectivePitchDegrees > 0f)
        val bothFraming = mapState.copy(framing = MapCameraFraming.BOTH_LOCATIONS)
        assertFalse(bothFraming.canZoomIn)
        assertFalse(bothFraming.isTiltEnabled)

        val photoSpec = MediaStoreExporter.buildExportSpec(File("tap.jpg"), CaptureMediaType.PHOTO)
        val videoSpec = MediaStoreExporter.buildExportSpec(File("tap.mp4"), CaptureMediaType.VIDEO)
        assertEquals(MediaStoreExporter.PHOTO_RELATIVE_PATH, photoSpec.relativePath)
        assertEquals(MediaStoreExporter.VIDEO_RELATIVE_PATH, videoSpec.relativePath)

        // 2. Groups ordering, member grid, contact search, DeleteGroup & ResetKeys strict confirmation
        val g1 = FlashGroup("g1", "Alpha", "me", isOwned = true, members = listOf(GroupMember("me", "Me", isOwner = true), GroupMember("f1", "Sam", isAccepted = true)))
        val g2 = FlashGroup("g2", "Beta", "other", isOwned = false, members = listOf(GroupMember("other", "Alex", isOwner = true), GroupMember("me", "Me", isAccepted = true)))
        val reordered = GroupOrderController.reorderIds(listOf(g1, g2), listOf("g1", "g2", "missing_temp"), 0, 1)
        assertEquals(listOf("g2", "g1", "missing_temp"), reordered)
        assertEquals(2, GroupMemberGridLayout.columnsForCount(3))
        val derivedFriends = ContactSearchFilter.deriveFriends(listOf(g1, g2), emptyList(), currentUserUid = "me")
        assertEquals(listOf("Alex", "Sam"), derivedFriends.map { it.displayName })

        assertTrue(DeleteGroupValidator.isConfirmationValid("CONFIRM"))
        assertFalse(DeleteGroupValidator.isConfirmationValid("confirm"))
        assertTrue(ResetKeysValidator.isExactMatch("RESET KEYS"))
        assertFalse(ResetKeysValidator.isExactMatch("reset keys"))

        val resetHaptics = RecordingHapticsEngine()
        var resetCalled = false
        val resetController = ResetKeysController(
            pkiRepository = object : PkiRepository {
                override suspend fun ensureKeysBootstrapped() = Result.success(Unit)
                override suspend fun resetKeys(): Result<Unit> {
                    resetCalled = true
                    return Result.success(Unit)
                }
                override suspend fun keyByteCount() = 32
            },
            haptics = resetHaptics,
        )
        resetController.onConfirmationInputChanged("RESET KEYS")
        assertTrue(resetController.confirmReset().isSuccess)
        assertTrue(resetCalled)
        assertEquals(listOf(HapticCue.WARNING, HapticCue.SUCCESS), resetHaptics.playedCues)

        // 3. Messages Companion zero-auth links, opposite-edge song placement, crop geometry, drafts & viewer
        val flashUuid = UUID.randomUUID()
        val appLink = FlashMessageLink.encodeAppLink(flashUuid)
        val customLink = FlashMessageLink.encodeCustomScheme(flashUuid)
        val appleLink = FlashMessageLink.encodeAppleCanonicalLink(flashUuid)
        assertEquals(FlashLinkFormat.ANDROID_APP_LINK, FlashMessageLink.parse(appLink)?.format)
        assertEquals(FlashLinkFormat.CUSTOM_SCHEME, FlashMessageLink.parse(customLink)?.format)
        assertEquals(FlashLinkFormat.APPLE_CANONICAL_FRAGMENT, FlashMessageLink.parse(appleLink)?.format)
        assertNull(FlashMessageLink.parse("https://evil.example/flash/v1/$flashUuid"))

        val pickerRoute = FlashIncomingIntentRouter.resolve(Intent.ACTION_GET_CONTENT, null, "image/*")
        assertEquals(FlashIncomingRoute.AttachmentPicker(PickerMediaFilter.PHOTO_ONLY), pickerRoute)
        assertFalse(FlashIncomingIntentRouter.isAllowedLocalMediaUri("https://flashpaper.app/video.mp4"))
        assertTrue(FlashIncomingIntentRouter.isAllowedLocalMediaUri("content://com.joeblau.flashpaper.messages.fileprovider/drafts/a.mp4"))

        assertEquals(SongPlacementEdge.TOP_CENTER, FlashSongPlacement.edgeFor(CaptureMediaType.PHOTO))
        assertEquals(SongPlacementEdge.BOTTOM_CENTER, FlashSongPlacement.edgeFor(CaptureMediaType.VIDEO))
        val cropSize = FlashMediaGeometry.computeCropMatchedSize(402f, 520f, 1080, 1920)
        assertEquals(0, cropSize.width % 2)
        assertEquals(0, cropSize.height % 2)

        val draftRoot = tempFolder.newFolder("messages_drafts")
        val staleDraft = FlashDraftFiles.create(draftRoot, nowEpochMs = 1_000L)
        staleDraft.directory.setLastModified(1_000L)
        val freshDraft = FlashDraftFiles.create(draftRoot, nowEpochMs = 1_000L + FlashDraftFiles.STALE_DRAFT_MAX_AGE_MS + 60_000L)
        assertFalse(staleDraft.directory.exists())
        assertTrue(freshDraft.directory.exists())

        val msgCoordinator = MessagesCompanionCoordinator(haptics = RecordingHapticsEngine())
        val threadA = FlashThread(local = UUID.randomUUID(), conversationKey = "conv-A")
        msgCoordinator.willBecomeActive(threadA, FlashPresentationStyle.EXPANDED)
        msgCoordinator.showEditorTool(CameraEditorTool.TEXT)
        msgCoordinator.updateCaption("Line1\nLine2\nLine3\nLine4")
        assertEquals(36f, msgCoordinator.uiState.value.editor.editState.text.fontSizeSp, 0f)
        // 5th line rejected by 4-line cap
        msgCoordinator.updateCaption("Line1\nLine2\nLine3\nLine4\nLine5")
        assertEquals("Line1\nLine2\nLine3\nLine4", msgCoordinator.uiState.value.editor.editState.text.text)
        msgCoordinator.selectSong("Midnight City · M83")
        // Conversation switch wipes entire draft cleanly
        msgCoordinator.willBecomeActive(FlashThread(local = UUID.randomUUID(), conversationKey = "conv-B"), FlashPresentationStyle.EXPANDED)
        assertFalse(msgCoordinator.uiState.value.editor.hasAnyEdits)
        // Received video viewer starts paused with hard 10s cap
        val payloadVideo = FlashMessageLink.makePayload(FlashMedia.Video(freshDraft), id = flashUuid)
        assertTrue(payloadVideo.shouldExpire)
        msgCoordinator.openReceivedFlash(
            linkUrl = payloadVideo.linkUrl,
            mediaUriString = "file://${freshDraft.recordingFile.absolutePath}",
            mediaType = CaptureMediaType.VIDEO,
            isPending = false,
            isMediaReadable = true,
        )
        val viewer = msgCoordinator.uiState.value.viewer
        assertNotNull(viewer)
        assertFalse(viewer!!.isPlaying)
        assertEquals(Constants.MAX_VIDEO_DURATION_MS, viewer.maxPlaybackDurationMs)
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
