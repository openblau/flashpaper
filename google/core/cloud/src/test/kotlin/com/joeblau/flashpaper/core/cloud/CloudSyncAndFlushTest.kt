package com.joeblau.flashpaper.core.cloud

import android.graphics.Bitmap
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.KeyStoreException
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.crypto.RecipientPublicKey
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.crypto.SigningKeyPair
import com.joeblau.flashpaper.core.crypto.VideoEnvelopeCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.ProfileName
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudSyncAndFlushTest {

    @Test fun independentPhoneLinksCanBeClaimedOutOfOrderOnlyOnce() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val first = PublicKeyCryptography.generateAgreementKeyPair()
        val second = PublicKeyCryptography.generateAgreementKeyPair()
        val third = PublicKeyCryptography.generateAgreementKeyPair()
        val group = FlashGroup(UUID.randomUUID().toString(), "Weekend", "owner", isOwned = true)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner", owner.publicKey)
        }
        var ready = false
        var push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, // No outbound push or media tasks.
            ownedGroup = { group.takeIf { ready } }, onInbox = {}, uid = { "owner" },
        )
        val now = System.currentTimeMillis()
        fun issue(time: Long): PhoneGroupLink {
            val offer = GroupSignal(GroupSignal.Action.INVITE, group.id, time, group.name, time / 1000)
            return PhoneGroupLink(owner.publicKey, offer).also { push.saveLink(it, offer.id.toString(), time) }
        }
        fun claim(link: PhoneGroupLink, box: String) = push.receive(mapOf("route" to link.route, "box" to box))

        val a = issue(now)
        val b = issue(now)
        assertNotEquals(a.url, b.url)
        val secondBox = b.request(second)
        claim(a, secondBox) // A request for B cannot burn A.
        claim(b, secondBox)
        assertTrue(push.memberships().isEmpty())
        ready = true
        push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() },
            ownedGroup = { group.takeIf { ready } }, onInbox = {}, uid = { "owner" },
        )
        push.retryLinkRequests()
        claim(b, secondBox)
        claim(b, b.request(third))
        claim(a, a.request(second)) // An existing member cannot use up a new invitation.
        assertEquals(listOf(second.publicKey.web64()), push.memberships().map { it.peer })
        val c = issue(now + 1)
        claim(a, a.request(first))
        claim(c, c.request(third))
        val members = push.memberships()
        assertEquals(3, members.size)
        assertTrue(members.all { it.viaLink && it.owned && it.state == PhoneMembership.State.MEMBER })
        assertEquals(setOf(first.publicKey.web64(), second.publicKey.web64(), third.publicKey.web64()), members.map { it.peer }.toSet())

        val race = issue(now + 2)
        val competing = List(2) { PublicKeyCryptography.generateAgreementKeyPair() }
        competing.map { async(Dispatchers.Default) { claim(race, race.request(it)) } }.forEach { it.await() }
        assertEquals(4, push.memberships().size)

        val expired = issue(now - 86_400_000)
        val fresh = issue(now + 3)
        val late = PublicKeyCryptography.generateAgreementKeyPair()
        claim(expired, expired.request(late))
        assertEquals(4, push.memberships().size)
        claim(fresh, fresh.request(late))
        assertEquals(5, push.memberships().size)
    }

    @Test fun remoteIdentityMigrationPreservesContactLabelsAndLists() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val oldPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val newPeer = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(current)
            storeKey("pairing.owner", current.publicKey)
        }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, ownedGroup = { null }, onInbox = {}, uid = { "owner" },
        )
        val ownerId = current.publicKey.web64()
        val oldId = oldPeer.publicKey.web64()
        val newId = newPeer.publicKey.web64()
        val pairSlot = java.util.Base64.getEncoder().encodeToString(current.publicKey) + "." +
            java.util.Base64.getEncoder().encodeToString(oldPeer.publicKey)
        app.getSharedPreferences("paired_phones", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(pairSlot, true).commit()
        val prefs = app.getSharedPreferences("peer_push_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("name.$ownerId.$oldId", "Kitchen phone")
            .putStringSet("list.$ownerId.Family", setOf(oldId)).commit()

        push.migrateRemotePeer(oldPeer.publicKey, newPeer.publicKey, current)
        val contacts = push.contacts()
        assertEquals("Kitchen phone", contacts.names[newId])
        assertEquals(setOf(newId), contacts.lists["Family"])
        assertFalse(contacts.names.containsKey(oldId))
    }

    @Test fun invitationGenerationTransitionWindowAndRouteRetentionStayBounded() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val current = PublicKeyCryptography.generateAgreementKeyPair()
        val legacy = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val now = 1_800_000_000_123L
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(current)
            storeKey("pairing.owner", current.publicKey)
            storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, legacy.privateKey)
            storeKey("legacyPairing.owner", legacy.publicKey)
            storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${now - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS + 1_000}")
        }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, ownedGroup = { null }, onInbox = {}, uid = { "owner" }, clockMs = { now },
        )
        val group = UUID.randomUUID().toString()
        val first = push.nextInvitationGeneration(current, group, now)
        val second = push.nextInvitationGeneration(current, group, now - 100_000_000L)
        assertTrue(second > first)

        val pairSlot = java.util.Base64.getEncoder().encodeToString(legacy.publicKey) + "." +
            java.util.Base64.getEncoder().encodeToString(peer.publicKey)
        app.getSharedPreferences("paired_phones", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(pairSlot, true).commit()
        assertTrue(push.hasLegacyPeers())
        keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${now - CloudPkiRepository.LEGACY_KEY_MAX_GRACE_MS - 1}")
        assertFalse(push.hasLegacyPeers())

        val prefs = app.getSharedPreferences("peer_push_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("received.expired", "id:1")
            .putLong("registered.expired", now - 32L * 86_400_000L)
            .putLong("rotate.sent.expired", now - 31L * 86_400_000L).commit()
        push.pruneRouteMetadata(now)
        assertFalse(prefs.contains("received.expired"))
        assertFalse(prefs.contains("registered.expired"))
        assertFalse(prefs.contains("rotate.sent.expired"))

        keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:$now")
        val ownerId = current.publicKey.web64()
        val peerId = peer.publicKey.web64()
        prefs.edit().putString("name.$ownerId.$peerId", "Phone")
            .putStringSet("list.$ownerId.Family", setOf(peerId)).commit()
        push.revokeAllForKeyReset()
        assertFalse(prefs.contains("name.$ownerId.$peerId"))
        assertFalse(prefs.contains("list.$ownerId.Family"))
        assertFalse(app.getSharedPreferences("paired_phones", android.content.Context.MODE_PRIVATE).contains(pairSlot))
    }

    @Test fun nearbyOfferEnrollmentRejectsInvalidPeersAndWithdrawsExactInvitation() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val group = FlashGroup(UUID.randomUUID().toString(), "Synthetic", "owner", isOwned = true)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner", owner.publicKey)
        }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() },
            ownedGroup = { group }, onInbox = {}, uid = { "owner" },
        )
        val preferences = app.getSharedPreferences("paired_phones", android.content.Context.MODE_PRIVATE)
        val encoder = java.util.Base64.getEncoder()
        val prefix = encoder.encodeToString(owner.publicKey) + "."
        preferences.edit().clear()
            .putBoolean(prefix + encoder.encodeToString(peer.publicKey), true)
            .putBoolean(prefix + encoder.encodeToString(ByteArray(32)), true)
            .putBoolean(prefix + encoder.encodeToString(owner.publicKey), true)
            .commit()

        try {
            assertTrue(runCatching { push.nearbyOffer(group, ByteArray(32)) }.isFailure)
            assertTrue(runCatching { push.nearbyOffer(group, owner.publicKey) }.isFailure)
            val offer = push.nearbyOffer(group, peer.publicKey)
            assertEquals(PhoneMembership.State.INVITED, offer.membership.state)
            assertEquals(1, push.memberships().size)

            push.withdrawNearbyOffer(offer.membership)
            assertTrue(push.memberships().isEmpty())

            val retained = push.nearbyOffer(group, peer.publicKey)
            push.withdrawNearbyOffer(retained.membership.copy(generation = retained.membership.generation - 1))
            push.withdrawNearbyOffer(retained.membership.copy(state = PhoneMembership.State.MEMBER))
            assertEquals(1, push.memberships().size)
            push.withdrawNearbyOffer(retained.membership)
            assertTrue(push.memberships().isEmpty())
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun phoneRosterDecodesInlineAvatarAndKeepsNamesWhenPhotosAreMissing() {
        val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val output = java.io.ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 75, output))
        val photo = output.toByteArray()
        val owner = byteArrayOf(3) + "Joe".encodeToByteArray() +
            byteArrayOf((photo.size shr 8).toByte(), photo.size.toByte()) + photo
        val member = byteArrayOf(6) + "Doodle".encodeToByteArray() + byteArrayOf(0, 0)
        val roster = decodePhoneRoster(byteArrayOf(1, 0, 2) + owner + member)
        assertTrue(roster.showMembers)
        assertEquals("data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(photo),
            roster.people.first().avatarUrl)
        assertEquals("Doodle", roster.people.last().displayName)
        assertNull(roster.people.last().avatarUrl)
    }


    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    @Config(sdk = [32])
    fun inboxAlertsOnlyAppearInBackground() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        var foreground = true
        val helper = NotificationHelper(
            app, ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            isAppInForeground = { foreground },
        )
        helper.showInboxNotification(listOf("Weekend Crew"), body = "Joe Blau sent a photo.")
        assertTrue(manager.activeNotifications.isEmpty())
        foreground = false
        helper.showInboxNotification(listOf("Weekend Crew"), body = "Joe Blau sent a photo.")
        val extras = manager.activeNotifications.single().notification.extras
        assertEquals("Weekend Crew", extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("Joe Blau sent a photo.", extras.getString(android.app.Notification.EXTRA_TEXT))
    }

    private data class RecordedFcmDevice(
        val uid: String,
        val deviceId: String,
        val fcmToken: String,
        val updatedAtEpochMs: Long,
    )

    private class TestHapticsEngine : HapticsEngine {
        private val _enabled = MutableStateFlow(true)
        override val enabled: StateFlow<Boolean> = _enabled
        val playedCues = mutableListOf<HapticCue>()

        override fun setEnabled(enabled: Boolean) {
            _enabled.value = enabled
        }

        override fun play(cue: HapticCue) {
            if (_enabled.value) playedCues.add(cue)
        }

        override fun playBurnSequence(durationMs: Long) = Unit
        override fun cancelBurnSequence() = Unit
    }

    private fun createDataStore(
        scope: CoroutineScope,
        name: String = "prefs_${UUID.randomUUID()}.preferences_pb",
    ): DataStore<Preferences> {
        val file = File(tempFolder.root, name)
        return PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        )
    }

    // =========================================================================
    // 1. Verified App Links & GroupInvitationInbox Encryption / Retry / Haptics
    // =========================================================================

    @Test
    fun inviteLinkParserValidatesAndCanonicalizesAppLinks() {
        assertEquals(
            "AbCd1234_-xyz",
            InviteLinkParser.parseInviteToken("https://flashpaper.joeblau.com/invite/AbCd1234_-xyz?utm=1#frag"),
        )
        assertEquals(
            "https://flashpaper.joeblau.com/invite/AbCd1234_-xyz",
            InviteLinkParser.canonicalizeInviteUrl("  https://FLASHPAPER.APP/invite/AbCd1234_-xyz/  "),
        )
        assertEquals(
            "https://flashpaper.joeblau.com/invite/AbCd1234_-xyz",
            InviteLinkParser.canonicalizeInviteUrl("https://flashpaper.joeblau.com/invite/AbCd1234_-xyz"),
        )
        assertNull(InviteLinkParser.parseInviteToken("https://flashpaper-app.web.app/invite/AbCd1234_-xyz"))

        // Reject untrusted hosts, http scheme, short tokens, nested paths, userinfo
        assertNull(InviteLinkParser.parseInviteToken("http://flashpaper.app/invite/AbCd123456"))
        assertNull(InviteLinkParser.parseInviteToken("https://evil-flashpaper.app/invite/AbCd123456"))
        assertNull(InviteLinkParser.parseInviteToken("https://flashpaper.joeblau.com/invite/short"))
        assertNull(InviteLinkParser.parseInviteToken("https://flashpaper.joeblau.com/invite/abc12345/extra"))
        assertNull(InviteLinkParser.parseInviteToken("https://user@flashpaper.app/invite/AbCd123456"))
        assertNull(InviteLinkParser.parseInviteToken("https://flashpaper.joeblau.com/other/AbCd123456"))

        // Single-message formatter parity
        val formatted = GroupInvitationFormatter.formatMessage(
            groupName = "Weekend Crew",
            inviteUrl = "https://flashpaper.joeblau.com/invite/AbCd123456",
            installLink = "https://play.google.com/store/apps/details?id=com.joeblau.flashpaper",
        )
        assertTrue(formatted.startsWith("Join \u201CWeekend Crew\u201D on Flashpaper\nhttps://flashpaper.joeblau.com/invite/AbCd123456"))
        assertTrue(formatted.contains("https://play.google.com/store/apps/details?id=com.joeblau.flashpaper"))
    }

    @Test
    fun cloudNameLimitsAndLegacySenderMembershipMatchServerPolicy() {
        val longest = "a".repeat(Constants.MAX_CLOUD_NAME_LENGTH)
        assertEquals(longest, ProfileName.usable(longest))
        assertEquals(longest, GroupName.usable(longest))
        assertNull(ProfileName.usable(longest + "x"))
        assertNull(GroupName.usable(longest + "x"))
        assertEquals("🌎".repeat(60), ProfileName.usable("🌎".repeat(60)))
        assertNull(GroupName.usable("🌎".repeat(61)))
        assertNull(GroupName.usable(" \n"))

        val accepted = mapOf(
            "group-a" to setOf("owner-a", "alice"),
            "group-b" to setOf("owner-b", "bob"),
        )
        assertTrue(MessageRoutingHelper.isAuthorizedSender(CloudDatabaseScope.PUBLIC, null, "alice", accepted))
        assertFalse(MessageRoutingHelper.isAuthorizedSender(CloudDatabaseScope.PUBLIC, null, "mallory", accepted))
        assertTrue(MessageRoutingHelper.isAuthorizedSender(CloudDatabaseScope.SHARED, "group-a", "alice", accepted))
        assertFalse(MessageRoutingHelper.isAuthorizedSender(CloudDatabaseScope.SHARED, "group-a", "bob", accepted))
        assertFalse(MessageRoutingHelper.isAuthorizedSender(CloudDatabaseScope.PRIVATE, null, "alice", accepted))
    }

    @Test
    fun deliveredDriveFilesAreReclaimedOnlyAfterTheirMessageDisappears() {
        val now = 1_800_000_000_000L
        val pastGrace = now - (DeliveredMediaCleanup.ORPHAN_DELIVERY_GRACE_MS + 60_000L)
        fun file(id: String, created: Long, sender: String = "alice") = PersonalDrive.Entry(
            id = id,
            name = "Flashpaper encrypted message",
            properties = mapOf("created" to created.toString(), "sender" to sender),
            createdTimeEpochMs = created,
        )
        val files = listOf(
            file("orphaned", pastGrace),
            file("still-live", pastGrace),
            file("within-grace", now - 120_000),
            file("too-new", now - 1_000),
            file("other-sender", pastGrace, sender = "mallory"),
        )
        assertEquals(
            listOf("orphaned"),
            DeliveredMediaCleanup.orphanedDeliveryIds(
                files = files,
                senderUid = "alice",
                liveStoragePaths = setOf("drive:still-live"),
                nowEpochMs = now,
            ),
        )
    }

    @Test
    fun groupInvitationInboxEncryptsAtRestRetriesTransientAndPlaysSuccessOnlyOnJoin() = runBlocking {
        val queueFile = File(tempFolder.root, "PendingGroupInvites.enc")
        val keyStore = InMemorySecretKeyStore()
        val haptics = TestHapticsEngine()
        var signedIn = false
        var failTransiently = true

        val dummyGroup = FlashGroup(
            id = "g-1",
            name = "Friends",
            ownerUid = "owner-1",
            isOwned = false,
            shareUrl = "https://flashpaper.joeblau.com/invite/TokenOne12345",
        )
        val alreadyGroup = dummyGroup.copy(
            id = "g-2",
            shareUrl = "https://flashpaper.joeblau.com/invite/TokenTwo12345",
        )

        val inbox1 = GroupInvitationInbox(
            storageFile = queueFile,
            secretKeyStore = keyStore,
            isSignedIn = { signedIn },
            acceptInvite = { url ->
                when {
                    url.endsWith("TokenBad12345") -> Result.failure(CloudSyncError.InviteInvalid())
                    failTransiently -> Result.failure(CloudSyncError.NetworkError("Offline"))
                    url.endsWith("TokenTwo12345") -> Result.success(GroupInvitationOutcome.AlreadyMember(alreadyGroup))
                    else -> Result.success(GroupInvitationOutcome.Joined(dummyGroup))
                }
            },
            hapticsEngine = haptics,
        )

        // Enqueue while signed out (with duplicate + invalid URL ignored)
        assertTrue(inbox1.enqueue("https://flashpaper.joeblau.com/invite/TokenOne12345"))
        assertFalse(inbox1.hasOpenedInvite.value)
        assertTrue(inbox1.enqueue("https://flashpaper.joeblau.com/invite/TokenOne12345?dup=true", opened = true))
        assertTrue(inbox1.hasOpenedInvite.value)
        assertTrue(inbox1.enqueue("https://flashpaper.joeblau.com/invite/TokenTwo12345"))
        assertTrue(inbox1.enqueue("https://flashpaper.joeblau.com/invite/TokenBad12345"))
        assertFalse(inbox1.enqueue("https://evil.example/invite/TokenEvil1234"))
        assertEquals(3, inbox1.pendingCount())

        // Verify persisted queue file is encrypted at rest (does not leak raw tokens in plaintext).
        assertTrue(queueFile.exists())
        val rawOnDisk = queueFile.readText(Charsets.ISO_8859_1)
        assertFalse(rawOnDisk.contains("TokenOne12345"))
        assertFalse(rawOnDisk.contains("TokenTwo12345"))

        // Simulate app relaunch before sign-in completes
        val inbox2 = GroupInvitationInbox(
            storageFile = queueFile,
            secretKeyStore = keyStore,
            isSignedIn = { signedIn },
            acceptInvite = { url ->
                when {
                    url.endsWith("TokenBad12345") -> Result.failure(CloudSyncError.InviteInvalid())
                    failTransiently -> Result.failure(CloudSyncError.NetworkError("Offline"))
                    url.endsWith("TokenTwo12345") -> Result.success(GroupInvitationOutcome.AlreadyMember(alreadyGroup))
                    else -> Result.success(GroupInvitationOutcome.Joined(dummyGroup))
                }
            },
            hapticsEngine = haptics,
        )
        assertEquals(3, inbox2.pendingCount())
        assertTrue(inbox2.hasOpenedInvite.value)
        assertEquals(0, inbox2.processPending()) // Still signed out

        // Sign in while offline: permanent invalid invite is discarded with exact Apple message;
        // transient failures remain queued for reconnect!
        signedIn = true
        assertEquals(0, inbox2.processPending())
        assertEquals(2, inbox2.pendingCount())
        assertEquals(GroupInvitationInbox.PERMANENT_JOIN_FAILURE_MESSAGE, inbox2.errorMessage.value)
        assertTrue(haptics.playedCues.isEmpty())

        // Network returns: both remaining invites succeed; SUCCESS haptic fires ONLY once (for Joined, not AlreadyMember)
        failTransiently = false
        assertEquals(2, inbox2.processPending())
        assertEquals(0, inbox2.pendingCount())
        assertFalse(inbox2.hasOpenedInvite.value)
        assertFalse(queueFile.exists()) // Cleaned up completely when queue empties
        assertEquals(listOf(HapticCue.SUCCESS), haptics.playedCues)
    }

    // =========================================================================
    // 2. PKI Bootstrap, Multi-Device Sync, Anti-Spoofing & Destructive Reset
    // =========================================================================

    @Test
    fun pkiBootstrapMultiDeviceRestoreAndResetKeys() = runBlocking {
        val remoteBackend = InMemoryRemotePkiStoreBackend()
        val device1KeyStore = InMemorySecretKeyStore()
        val resetCallbackCount = AtomicInteger(0)
        var nowMs = 1_800_000_000_000L

        val pkiDevice1 = CloudPkiRepository(
            secretKeyStore = device1KeyStore,
            currentUidProvider = { "uid-alice" },
            remoteBackendOverride = remoteBackend,
            onKeysReset = { resetCallbackCount.incrementAndGet() },
            clockMs = { nowMs },
        )

        assertEquals(0, pkiDevice1.keyByteCount())
        assertTrue(pkiDevice1.ensureKeysBootstrapped().isSuccess)
        assertEquals(32, pkiDevice1.keyByteCount())

        val initialAgreement = pkiDevice1.localAgreementKeyPair()!!
        val initialSigning = pkiDevice1.localSigningKeyPair()!!

        // Private keys MUST NEVER be uploaded to remote cloud storage.
        assertNull(remoteBackend.fetchPrivateKey("uid-alice"))

        val published = remoteBackend.fetchPublicKey("uid-alice")
        assertNotNull(published)
        assertEquals(Constants.VIDEO_ENVELOPE_VERSION, published!!.videoEnvelopeVersion)
        assertEquals(CloudPkiRepository.CURRENT_CRYPTO_VERSION, published.cryptoVersion)
        assertArrayEquals(initialAgreement.publicKey, published.agreementPublicKey)
        assertArrayEquals(initialSigning.publicKey, published.signingPublicKey)
        assertNull(published.previousSigningPublicKey)

        // Device 2 with an empty local keystore generates its own device-local keys (never downloads private keys).
        val device2KeyStore = InMemorySecretKeyStore()
        val pkiDevice2 = CloudPkiRepository(
            secretKeyStore = device2KeyStore,
            currentUidProvider = { "uid-alice" },
            remoteBackendOverride = remoteBackend,
            clockMs = { nowMs },
        )
        assertTrue(pkiDevice2.ensureKeysBootstrapped().isSuccess)
        assertNotEquals(initialAgreement, pkiDevice2.localAgreementKeyPair())
        assertNotEquals(initialSigning, pkiDevice2.localSigningKeyPair())

        // Graceful automatic rotation for an upgrading v1 device: rotates once, publishes previousSigning,
        // retains legacy encryption key locally during grace window, and retires it cleanly after 14 days.
        val legacyKeyStore = InMemorySecretKeyStore()
        val legacyAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val legacySigning = PublicKeyCryptography.generateSigningKeyPair()
        legacyKeyStore.storeAgreementKeyPair(legacyAgreement)
        legacyKeyStore.storeSigningKeyPair(legacySigning)
        legacyKeyStore.storeKey("pairing.uid-legacy", legacyAgreement.publicKey)
        val graceBackend = InMemoryRemotePkiStoreBackend()
        val upgradingPki = CloudPkiRepository(
            secretKeyStore = legacyKeyStore,
            currentUidProvider = { "uid-legacy" },
            remoteBackendOverride = graceBackend,
            clockMs = { nowMs },
        )
        assertTrue(upgradingPki.ensureKeysBootstrapped().isSuccess)
        val newAgreement = upgradingPki.localAgreementKeyPair()!!
        val newSigning = upgradingPki.localSigningKeyPair()!!
        assertNotEquals(legacyAgreement, newAgreement)
        assertNotEquals(legacySigning, newSigning)
        val rotatedPub = graceBackend.fetchPublicKey("uid-legacy")!!
        assertArrayEquals(newSigning.publicKey, rotatedPub.signingPublicKey)
        assertArrayEquals(legacySigning.publicKey, rotatedPub.previousSigningPublicKey)
        assertEquals(2, upgradingPki.localDecryptionKeyPairs().size)
        assertEquals(legacyAgreement, upgradingPki.localDecryptionKeyPairs()[1])

        // Re-running bootstrap immediately does NOT rotate again (idempotent v2).
        assertTrue(upgradingPki.ensureKeysBootstrapped().isSuccess)
        assertEquals(newAgreement, upgradingPki.localAgreementKeyPair())

        // After the 14-day grace period with no legacy peers remaining, grace key and previousSigning retire.
        nowMs += CloudPkiRepository.LEGACY_KEY_MIN_GRACE_MS + 1_000L
        assertTrue(upgradingPki.ensureKeysBootstrapped().isSuccess)
        assertEquals(1, upgradingPki.localDecryptionKeyPairs().size)
        assertNull(graceBackend.fetchPublicKey("uid-legacy")!!.previousSigningPublicKey)

        // Destructive key reset replaces local + remote keys, clears grace keys immediately, and invokes callback
        assertTrue(pkiDevice1.resetKeys().isSuccess)
        assertEquals(1, resetCallbackCount.get())
        val rotatedAgreement = pkiDevice1.localAgreementKeyPair()!!
        val rotatedSigning = pkiDevice1.localSigningKeyPair()!!
        assertNotEquals(initialAgreement, rotatedAgreement)
        assertNotEquals(initialSigning, rotatedSigning)
        assertArrayEquals(rotatedAgreement.publicKey, remoteBackend.fetchPublicKey("uid-alice")!!.agreementPublicKey)
        assertNull(remoteBackend.fetchPublicKey("uid-alice")!!.previousSigningPublicKey)
    }

    @Test
    fun pkiRecipientLookupRejectsSpoofedRecordsAndSelectsLatest() = runBlocking {
        val remoteBackend = InMemoryRemotePkiStoreBackend()
        val bobOld = PublicKeyCryptography.generateAgreementKeyPair()
        val bobNew = PublicKeyCryptography.generateAgreementKeyPair()
        val attacker = PublicKeyCryptography.generateAgreementKeyPair()
        val dummySig = PublicKeyCryptography.generateSigningKeyPair().publicKey

        // Legitimate older key
        remoteBackend.putRawPublicKeyForTesting(
            "uid-bob",
            RemotePublicKeyRecord(
                documentId = "legacy-bob-1",
                ownerUid = "uid-bob",
                creatorUid = "uid-bob",
                agreementPublicKey = bobOld.publicKey,
                signingPublicKey = dummySig,
                videoEnvelopeVersion = null,
                updatedAtEpochMs = 1_000L,
            ),
        )
        // Legitimate newer key with VideoEnvelope v1
        remoteBackend.putRawPublicKeyForTesting(
            "uid-bob",
            RemotePublicKeyRecord(
                documentId = CloudSchema.publicKeyDocumentId("uid-bob"),
                ownerUid = "uid-bob",
                creatorUid = "uid-bob",
                agreementPublicKey = bobNew.publicKey,
                signingPublicKey = dummySig,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 2_000L,
            ),
        )
        // Spoofed record claiming creatorUid = "uid-bob" but owned by attacker with higher timestamp
        remoteBackend.putRawPublicKeyForTesting(
            "uid-bob",
            RemotePublicKeyRecord(
                documentId = "spoofed-bob",
                ownerUid = "uid-attacker",
                creatorUid = "uid-bob",
                agreementPublicKey = attacker.publicKey,
                signingPublicKey = dummySig,
                videoEnvelopeVersion = 1,
                updatedAtEpochMs = 9_999L,
            ),
        )

        val pki = CloudPkiRepository(
            secretKeyStore = InMemorySecretKeyStore(),
            currentUidProvider = { "uid-alice" },
            remoteBackendOverride = remoteBackend,
        )

        val resolved = pki.fetchRecipientPublicKeys(listOf("uid-bob"))
        assertEquals(1, resolved.size)
        assertEquals("uid-bob", resolved[0].uid)
        assertArrayEquals(bobNew.publicKey, resolved[0].agreementPublicKey)
        assertEquals(1, resolved[0].videoEnvelopeVersion)
    }

    // =========================================================================
    // 3. Encrypted Photo, Shared VideoEnvelope v1, Atomic Inbox & Consume Tap
    // =========================================================================

    @Test
    fun loadingInboxDiscardsLegacyMetadataWithoutReadingItIntoTaps() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createDataStore(scope)
            val root = tempFolder.newFolder("legacy-inbox")
            val auth = GoogleAuthRepository(store, scope = scope)
            val uid = auth.signInDemoOffline().getOrThrow().uid
            val messages = CloudMessageRepository(
                dataStore = store,
                rootDir = root,
                authRepository = auth,
                pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { uid }),
                groupsProvider = { emptyList() },
                scope = scope,
            )
            val photo = MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO)
            val original = createJpeg(photo)
            val directory = photo.parentFile!!
            val legacy = File(directory, ".${photo.name}.meta.json")
            legacy.writeText("""{"senderUid":"stale","latitude":37.75,"longitude":-122.5,"activity":"WALKING"}""")
            val orphan = File(directory, ".gone.mp4.meta.json").apply { writeText("{}") }
            val unrelated = File(directory, ".other.meta.json").apply { writeText("{}") }

            val tap = messages.loadLocalInbox(uid).single()
            assertNull(tap.senderUid)
            assertNull(tap.metadata.latitude)
            assertNull(tap.metadata.longitude)
            assertNull(tap.metadata.activity)
            assertFalse(legacy.exists())
            assertFalse(orphan.exists())
            assertTrue(unrelated.exists())
            assertArrayEquals(original, photo.readBytes())
        } finally {
            scope.cancel()
        }
    }

    private fun createJpeg(file: File): ByteArray {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        return file.readBytes()
    }

    @Test
    fun encryptedPhotoSendReceiveConsumePreservesHardLinkedSavedTap() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val sharedMessageBackend = InMemoryMessageStoreBackend()
            val aliceDir = tempFolder.newFolder("alice")
            val bobDir = tempFolder.newFolder("bob")

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            val bobAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            aliceAuth.signInDemoOffline("Alice").getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            bobAuth.signInWithGoogle("token-bob", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!
            var refreshedRecipients = false
            val refreshingBackend = object : RemoteMessageStoreBackend by sharedMessageBackend {
                override suspend fun refreshRecipientUids(group: FlashGroup, senderUid: String): Set<String> {
                    refreshedRecipients = true
                    assertEquals(aliceUid, senderUid)
                    return setOf(bobUid)
                }
            }

            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPkiBackend)
            val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = sharedPkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            bobPki.ensureKeysBootstrapped().getOrThrow()

            val group = FlashGroup(
                id = "group-photo-1",
                name = "Close Friends",
                ownerUid = aliceUid,
                isOwned = true,
                isReadOnly = false,
                members = listOf(
                    GroupMember(uid = aliceUid, displayName = "Alice", isOwner = true, isAccepted = true),
                    GroupMember(uid = bobUid, displayName = "Bob", isOwner = false, isAccepted = true),
                    GroupMember(uid = "stale-member", displayName = "Removed", isOwner = false, isAccepted = true),
                ),
            )
            val bobGroup = group.copy(isOwned = false)

            val bobHaptics = TestHapticsEngine()
            val aliceMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(group) },
                remoteBackendOverride = refreshingBackend,
                scope = scope,
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(bobGroup) },
                hapticsEngine = bobHaptics,
                isAppInForeground = { true },
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )

            val sourcePhoto = File(aliceDir, "capture.jpg")
            val originalBytes = createJpeg(sourcePhoto)
            val sendResult = aliceMessages.sendMedia(
                file = sourcePhoto,
                mediaType = CaptureMediaType.PHOTO,
                group = group,
                metadata = PlaybackMetadata(
                    latitude = 37.75,
                    longitude = -122.5,
                    placeName = "San Francisco",
                    activity = CaptureActivity.WALKING,
                    capturedAtEpochMs = 1_700_000_000_000L,
                ),
            )
            assertTrue("Send failed: ${sendResult.exceptionOrNull()}", sendResult.isSuccess)
            assertTrue(refreshedRecipients)
            assertArrayEquals(originalBytes, sourcePhoto.readBytes())
            assertEquals(1, sharedMessageBackend.allMessageIds().size)
            assertTrue(sharedMessageBackend.allVideoEnvelopeIds().isEmpty())

            // Bob syncs inbox: decrypts photo, deletes server message, fires TAP haptic once
            val synced = bobMessages.syncInbox().getOrThrow()
            assertEquals(1, synced.size)
            val tap = synced[0]
            assertEquals(CaptureMediaType.PHOTO, tap.mediaType)
            val photo = File(tap.filePath)
            val receivedBytes = photo.readBytes()
            assertEquals(listOf(photo), photo.parentFile!!.listFiles()!!.toList())
            // Internal Firebase UIDs and group UUIDs are never embedded inside photo EXIF bytes.
            assertNull(tap.senderUid)
            assertNull(tap.groupId)
            assertEquals("Alice", tap.metadata.senderName)
            assertEquals(37.75, tap.metadata.latitude)
            assertEquals(-122.5, tap.metadata.longitude)
            assertEquals("San Francisco", tap.metadata.placeName)
            assertEquals(CaptureActivity.WALKING, tap.metadata.activity)
            assertEquals(tap.metadata, bobMessages.loadLocalInbox().single().metadata)
            assertTrue(sharedMessageBackend.allMessageIds().isEmpty())
            assertEquals(listOf(HapticCue.TAP), bobHaptics.playedCues)

            // Syncing again with empty inbox does NOT fire duplicate TAP haptic
            bobMessages.syncInbox().getOrThrow()
            assertEquals(1, bobHaptics.playedCues.size)

            // Create a hard-linked Saved Tap before consuming the local inbox tap
            val savedTapDir = File(bobDir, "saved_taps").apply { mkdirs() }
            val savedHardLink = File(savedTapDir, "saved_copy.jpg")
            Files.createLink(savedHardLink.toPath(), File(tap.filePath).toPath())

            // Consume tap: deletes inbox file immediately while hard-linked Saved Tap stays intact!
            assertTrue(bobMessages.consumeLocalTap(tap.id).isSuccess)
            assertFalse(File(tap.filePath).exists())
            assertTrue(bobMessages.inboxTaps.value.isEmpty())
            assertTrue(bobMessages.loadLocalInbox(bobUid).isEmpty())
            assertTrue(bobMessages.inboxTaps.value.isEmpty())
            assertTrue(savedHardLink.exists())
            assertArrayEquals(receivedBytes, savedHardLink.readBytes())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun consumedTapStaysHiddenBeforeDeletionRunsAndWhileItsFileStillExists() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ioGate = StandardTestDispatcher()
        try {
            val store = createDataStore(scope)
            val root = tempFolder.newFolder("consume-gate")
            val auth = GoogleAuthRepository(store, scope = scope)
            val uid = auth.signInDemoOffline().getOrThrow().uid
            val messages = CloudMessageRepository(
                dataStore = store,
                rootDir = root,
                authRepository = auth,
                pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { uid }),
                groupsProvider = { emptyList() },
                ioDispatcher = ioGate,
                scope = scope,
            )
            val photo = MediaStoragePaths.nextInboxFile(root, uid, CaptureMediaType.PHOTO)
            createJpeg(photo)
            val tap = messages.loadLocalInbox(uid).single()
            assertEquals(listOf(tap.id), messages.inboxTaps.value.map { it.id })

            // Not a runBlocking child, so a failed assertion cancels it with the scope instead of hanging.
            val consume = scope.async(start = CoroutineStart.UNDISPATCHED) { messages.consumeLocalTap(tap.id) }
            // The IO block is parked on the gate, so nothing has been deleted yet, but the tap is
            // already gone from the published inbox the next playback session collects.
            assertFalse(consume.isCompleted)
            assertTrue(photo.exists())
            assertTrue(messages.inboxTaps.value.none { it.id == tap.id })
            // Reloading from disk while the consumed file still exists keeps the tap hidden.
            assertTrue(messages.loadLocalInbox(uid).isEmpty())
            assertTrue(messages.inboxTaps.value.isEmpty())

            ioGate.scheduler.advanceUntilIdle()
            assertTrue(withTimeout(5_000) { consume.await() }.isSuccess)
            assertFalse(photo.exists())
            assertTrue(messages.loadLocalInbox(uid).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sharedVideoEnvelopeDeliversOnceAndCleansUpOnlyAfterAllRecipientReceipts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val sharedMessageBackend = InMemoryMessageStoreBackend()

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            val bobAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            val carolAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            aliceAuth.signInWithGoogle("tok-a", "Alice", "a@flashpaper.app", null).getOrThrow()
            bobAuth.signInWithGoogle("tok-b", "Bob", "b@flashpaper.app", null).getOrThrow()
            carolAuth.signInWithGoogle("tok-c", "Carol", "c@flashpaper.app", null).getOrThrow()

            val aliceUid = aliceAuth.currentUidOrNull()!!
            val bobUid = bobAuth.currentUidOrNull()!!
            val carolUid = carolAuth.currentUidOrNull()!!

            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPkiBackend)
            val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = sharedPkiBackend)
            val carolPki = CloudPkiRepository(InMemorySecretKeyStore(), { carolUid }, remoteBackendOverride = sharedPkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            bobPki.ensureKeysBootstrapped().getOrThrow()
            carolPki.ensureKeysBootstrapped().getOrThrow()

            val group = FlashGroup(
                id = "group-video-1",
                name = "Film Club",
                ownerUid = aliceUid,
                isOwned = true,
                isReadOnly = false,
                members = listOf(
                    GroupMember(aliceUid, "Alice", isOwner = true, isAccepted = true),
                    GroupMember(bobUid, "Bob", isOwner = false, isAccepted = true),
                    GroupMember(carolUid, "Carol", isOwner = false, isAccepted = true),
                ),
            )

            val aliceDir = tempFolder.newFolder("v-alice")
            val bobDir = tempFolder.newFolder("v-bob")
            val carolDir = tempFolder.newFolder("v-carol")
            val bobHaptics = TestHapticsEngine()

            val aliceMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(group) },
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                hapticsEngine = bobHaptics,
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )
            val carolMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = carolDir,
                authRepository = carolAuth,
                pkiRepository = carolPki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )

            // A complete MP4 box lets the reader find the metadata box appended during send.
            val videoBytes = byteArrayOf(0, 0, 0, 12) + "mdat".toByteArray() + byteArrayOf(1, 2, 3, 4)
            val videoFile = File(aliceDir, "clip.mp4").apply { writeBytes(videoBytes) }

            // Alice sends video to 2 v1-capable recipients -> SINGLE VideoEnvelope upload!
            assertTrue(
                aliceMessages.sendMedia(
                    file = videoFile,
                    mediaType = CaptureMediaType.VIDEO,
                    group = group,
                    metadata = PlaybackMetadata(activity = CaptureActivity.CYCLING, capturedAtEpochMs = 1_700_000_005_000L),
                ).isSuccess,
            )
            assertEquals(1, sharedMessageBackend.allVideoEnvelopeIds().size)
            assertTrue(sharedMessageBackend.allMessageIds().isEmpty())
            val envelopeId = sharedMessageBackend.allVideoEnvelopeIds().first()
            assertTrue(envelopeId.startsWith(VideoEnvelopeCodec.ENVELOPE_ID_PREFIX))
            val uploaded = sharedMessageBackend.videoEnvelopeRecordForTesting(envelopeId)!!
            assertEquals(setOf(bobUid, carolUid), uploaded.recipientUids.toSet())
            val uploadedManifest = VideoEnvelopeCodec.decodeManifest(uploaded.manifestBytes)
            assertEquals(
                uploadedManifest.packets.values.map {
                    java.util.HexFormat.of().formatHex(it.receiptHash)
                }.toSet(),
                uploaded.expectedReceiptHashes.toSet(),
            )

            // Bob receives: decrypts video (+ embedded Flashpaper MP4 metadata atom), writes Bob's receipt; envelope MUST stay alive for Carol!
            val bobTaps = bobMessages.syncInbox().getOrThrow()
            assertEquals(1, bobTaps.size)
            assertEquals(CaptureMediaType.VIDEO, bobTaps[0].mediaType)
            val bobFile = File(bobTaps[0].filePath)
            assertEquals(listOf(bobFile), bobFile.parentFile!!.listFiles()!!.toList())
            assertArrayEquals(videoBytes, bobFile.readBytes().copyOf(videoBytes.size))
            assertEquals(CaptureActivity.CYCLING, bobTaps[0].metadata.activity)
            assertEquals("Alice", bobTaps[0].metadata.senderName)
            assertEquals("Film Club", bobTaps[0].metadata.groupName)
            assertEquals(1, sharedMessageBackend.allVideoEnvelopeIds().size)
            assertEquals(1, sharedMessageBackend.allVideoReceiptIds().size)
            assertEquals(1, bobHaptics.playedCues.size)

            // Bob re-syncing before Carol reads must NOT re-download or replay haptics!
            assertEquals(1, bobMessages.syncInbox().getOrThrow().size)
            assertEquals(1, bobHaptics.playedCues.size)

            // Carol receives: decrypts identical video, writes Carol's receipt -> collective cleanup deletes envelope!
            val carolTaps = carolMessages.syncInbox().getOrThrow()
            assertEquals(1, carolTaps.size)
            assertArrayEquals(bobFile.readBytes(), File(carolTaps[0].filePath).readBytes())
            assertTrue(sharedMessageBackend.allVideoEnvelopeIds().isEmpty())
            assertFalse(sharedMessageBackend.hasVideoCiphertext(envelopeId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun legacyVideoFallbackAndAllOrNothingMissingKeyGuard() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val pkiBackend = InMemoryRemotePkiStoreBackend()
            val msgBackend = InMemoryMessageStoreBackend()
            val aliceDir = tempFolder.newFolder("legacy-alice")

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            aliceAuth.signInWithGoogle("tok-alice", "Alice", "alice@flashpaper.app", null).getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = pkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()

            // Legacy recipient without videoEnvelopeVersion == 1
            val legacyKey = PublicKeyCryptography.generateAgreementKeyPair()
            val legacySig = PublicKeyCryptography.generateSigningKeyPair()
            pkiBackend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = CloudSchema.publicKeyDocumentId("uid-legacy"),
                    ownerUid = "uid-legacy",
                    creatorUid = "uid-legacy",
                    agreementPublicKey = legacyKey.publicKey,
                    signingPublicKey = legacySig.publicKey,
                    videoEnvelopeVersion = null,
                    updatedAtEpochMs = 1_000L,
                ),
            )

            val legacyGroup = FlashGroup(
                id = "group-legacy",
                name = "Legacy Group",
                ownerUid = aliceUid,
                isOwned = true,
                members = listOf(
                    GroupMember(aliceUid, "Alice", isOwner = true, isAccepted = true),
                    GroupMember("uid-legacy", "LegacyBob", isOwner = false, isAccepted = true),
                ),
            )

            val aliceMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(legacyGroup) },
                remoteBackendOverride = msgBackend,
                scope = scope,
            )

            val videoFile = File(aliceDir, "legacy.mp4").apply { writeBytes("mp4-bytes".toByteArray()) }
            assertTrue(
                aliceMessages.sendMedia(videoFile, CaptureMediaType.VIDEO, legacyGroup, PlaybackMetadata()).isSuccess,
            )
            // Must fall back to per-recipient Message with "movie-" prefix!
            assertTrue(msgBackend.allVideoEnvelopeIds().isEmpty())
            assertEquals(1, msgBackend.allMessageIds().size)
            assertTrue(msgBackend.allMessageIds().first().startsWith(MessageRoutingHelper.LEGACY_MOVIE_PREFIX))

            // Missing key for a second member MUST abort all-or-nothing (no partial send!)
            val incompleteGroup = legacyGroup.copy(
                members = legacyGroup.members + GroupMember("uid-missing-key", "NoKey", isAccepted = true),
            )
            val failedSend = aliceMessages.sendMedia(videoFile, CaptureMediaType.PHOTO, incompleteGroup, PlaybackMetadata())
            assertTrue(failedSend.isFailure)
            assertTrue(failedSend.exceptionOrNull() is CloudSyncError.MissingRecipientKeys)
            assertEquals(1, msgBackend.allMessageIds().size) // Unchanged!
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // 4. Manual Flush vs 6-Hour Auto-Flush & Video Protection Rules
    // =========================================================================

    @Test
    fun flushUnconditionallyProtectsVideosAndEnforcesScopeBoundaries() = runBlocking {
        val now = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
        val tenDaysAgo = Instant.parse("2026-06-05T12:00:00Z").toEpochMilli()
        val twoDaysAgo = Instant.parse("2026-06-13T12:00:00Z").toEpochMilli()
        val exactWeekCutoff = MessageFlushWindow.ONE_WEEK.cutoffEpochMs(now, ZoneOffset.UTC)!!

        // 1. Hard video protection invariant — even under MessageFlushWindow.ALL
        val legacyMovie = FlushableServerRecord(
            recordId = "movie-1234",
            recordType = CloudRecordType.MESSAGE,
            scope = CloudDatabaseScope.PRIVATE,
            groupId = "g-1",
            createdAtEpochMs = tenDaysAgo,
            recipientUid = "uid-bob",
            creatorUid = "uid-me",
        )
        val videoEnvelope = FlushableServerRecord(
            recordId = "video-abcdef",
            recordType = CloudRecordType.VIDEO_ENVELOPE,
            scope = CloudDatabaseScope.PRIVATE,
            groupId = "g-1",
            createdAtEpochMs = tenDaysAgo,
            recipientUid = null,
            creatorUid = "uid-me",
        )
        val videoReceipt = FlushableServerRecord(
            recordId = "receipt-1234",
            recordType = CloudRecordType.VIDEO_RECEIPT,
            scope = CloudDatabaseScope.PRIVATE,
            groupId = "g-1",
            createdAtEpochMs = tenDaysAgo,
            recipientUid = null,
            creatorUid = null,
        )
        assertFalse(MessageRoutingHelper.shouldFlush(legacyMovie, "uid-me", MessageFlushWindow.ALL, now))
        assertFalse(MessageRoutingHelper.shouldFlush(videoEnvelope, "uid-me", MessageFlushWindow.ALL, now))
        assertFalse(MessageRoutingHelper.shouldFlush(videoReceipt, "uid-me", MessageFlushWindow.ALL, now))

        // 2. Inclusive cutoff boundary & PRIVATE owner storage eligibility
        val atCutoffPhoto = FlushableServerRecord(
            recordId = "photo-exact",
            recordType = CloudRecordType.MESSAGE,
            scope = CloudDatabaseScope.PRIVATE,
            groupId = "g-owned",
            createdAtEpochMs = exactWeekCutoff,
            recipientUid = "uid-other-a",
            creatorUid = "uid-other-b",
        )
        val newerPhoto = atCutoffPhoto.copy(recordId = "photo-new", createdAtEpochMs = twoDaysAgo)
        assertTrue(MessageRoutingHelper.shouldFlush(atCutoffPhoto, "uid-me", MessageFlushWindow.ONE_WEEK, now))
        assertFalse(MessageRoutingHelper.shouldFlush(newerPhoto, "uid-me", MessageFlushWindow.ONE_WEEK, now))
        assertTrue(MessageRoutingHelper.shouldFlush(newerPhoto, "uid-me", MessageFlushWindow.ALL, now))

        // 3. SHARED scope protects other members' messages
        val sharedOtherMembersPhoto = FlushableServerRecord(
            recordId = "photo-shared-other",
            recordType = CloudRecordType.MESSAGE,
            scope = CloudDatabaseScope.SHARED,
            groupId = "g-joined",
            createdAtEpochMs = tenDaysAgo,
            recipientUid = "uid-bob",
            creatorUid = "uid-carol",
        )
        val sharedMyOutgoingPhoto = sharedOtherMembersPhoto.copy(recordId = "photo-shared-mine", creatorUid = "uid-me")
        val sharedToMePhoto = sharedOtherMembersPhoto.copy(recordId = "photo-shared-tome", recipientUid = "uid-me")
        assertFalse(MessageRoutingHelper.shouldFlush(sharedOtherMembersPhoto, "uid-me", MessageFlushWindow.ALL, now))
        assertTrue(MessageRoutingHelper.shouldFlush(sharedMyOutgoingPhoto, "uid-me", MessageFlushWindow.ONE_WEEK, now))
        assertTrue(MessageRoutingHelper.shouldFlush(sharedToMePhoto, "uid-me", MessageFlushWindow.ONE_WEEK, now))
    }

    @Test
    fun autoFlushRespectsSixHourThrottleAndPreservesVideoRecordsInRepository() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var currentTimeMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
            val tenDaysAgo = Instant.parse("2026-06-05T12:00:00Z").toEpochMilli()

            val msgBackend = InMemoryMessageStoreBackend()
            val pkiBackend = InMemoryRemotePkiStoreBackend()
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            auth.signInDemoOffline("Owner").getOrThrow()
            val uid = auth.currentUidOrNull()!!
            val pki = CloudPkiRepository(InMemorySecretKeyStore(), { uid }, remoteBackendOverride = pkiBackend)
            pki.ensureKeysBootstrapped().getOrThrow()

            val ownedGroup = FlashGroup(id = "g-own", name = "Owned", ownerUid = uid, isOwned = true)
            val dummyKey = ByteArray(32) { 1 }
            val dummySig = ByteArray(64) { 2 }

            // Seed 1 old photo (eligible), 1 old legacy movie (protected!), and 1 old VideoEnvelope (protected!)
            msgBackend.uploadEncryptedMessages(
                listOf(
                    RemoteEncryptedMessage(
                        recordId = "photo-old-1",
                        groupId = ownedGroup.id,
                        scope = CloudDatabaseScope.PRIVATE,
                        senderUid = uid,
                        recipientUid = "uid-bob",
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "Photo from Owner",
                        senderSigningPublicKey = dummyKey,
                        ephemeralPublicKey = dummyKey,
                        ciphertext = byteArrayOf(1, 2, 3),
                        signature = dummySig,
                        createdAtEpochMs = tenDaysAgo,
                    ),
                    RemoteEncryptedMessage(
                        recordId = "movie-old-protected",
                        groupId = ownedGroup.id,
                        scope = CloudDatabaseScope.PRIVATE,
                        senderUid = uid,
                        recipientUid = "uid-bob",
                        mediaType = CaptureMediaType.VIDEO,
                        notificationTitle = "Video from Owner",
                        senderSigningPublicKey = dummyKey,
                        ephemeralPublicKey = dummyKey,
                        ciphertext = byteArrayOf(4, 5, 6),
                        signature = dummySig,
                        createdAtEpochMs = tenDaysAgo,
                    ),
                ),
            )
            msgBackend.uploadVideoEnvelope(
                RemoteVideoEnvelopeRecord(
                    envelopeId = "video-old-protected",
                    groupId = ownedGroup.id,
                    scope = CloudDatabaseScope.PRIVATE,
                    senderUid = uid,
                    manifestBytes = byteArrayOf(7, 8),
                    manifestSignature = dummySig,
                    createdAtEpochMs = tenDaysAgo,
                ),
                ciphertext = byteArrayOf(9, 10),
            )

            val repo = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = tempFolder.newFolder("flush-root"),
                authRepository = auth,
                pkiRepository = pki,
                groupsProvider = { listOf(ownedGroup) },
                remoteBackendOverride = msgBackend,
                clockMs = { currentTimeMs },
                scope = scope,
            )

            // Policy OFF -> no-op
            assertNull(repo.autoFlushExpiredMessagesIfEnabled(currentTimeMs).getOrThrow())
            assertEquals(2, msgBackend.allMessageIds().size)

            // Enable ONE_WEEK policy -> runs immediately, deletes ONLY photo-old-1, preserves both video records!
            repo.setAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK)
            val firstReport = repo.autoFlushExpiredMessagesIfEnabled(currentTimeMs).getOrThrow()
            assertNotNull(firstReport)
            assertEquals(3, firstReport!!.scannedCount)
            assertEquals(1, firstReport.matchedCount)
            assertEquals(1, firstReport.deletedCount)
            assertEquals(0, firstReport.failedCount)
            assertEquals(setOf("movie-old-protected"), msgBackend.allMessageIds())
            assertEquals(setOf("video-old-protected"), msgBackend.allVideoEnvelopeIds())

            // Seed another expired photo; 5h59m later auto-flush is STILL throttled!
            msgBackend.uploadEncryptedMessages(
                listOf(
                    RemoteEncryptedMessage(
                        recordId = "photo-old-2",
                        groupId = ownedGroup.id,
                        scope = CloudDatabaseScope.PRIVATE,
                        senderUid = uid,
                        recipientUid = "uid-bob",
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "Photo from Owner",
                        senderSigningPublicKey = dummyKey,
                        ephemeralPublicKey = dummyKey,
                        ciphertext = byteArrayOf(1),
                        signature = dummySig,
                        createdAtEpochMs = tenDaysAgo,
                    ),
                ),
            )
            val justBeforeSixHours = currentTimeMs + Constants.AUTO_FLUSH_AGE_MS - 60_000L
            assertNull(repo.autoFlushExpiredMessagesIfEnabled(justBeforeSixHours).getOrThrow())
            assertTrue("photo-old-2" in msgBackend.allMessageIds())

            // At exact 6-hour mark, auto-flush executes again and removes photo-old-2!
            currentTimeMs += Constants.AUTO_FLUSH_AGE_MS
            val secondReport = repo.autoFlushExpiredMessagesIfEnabled(currentTimeMs).getOrThrow()
            assertNotNull(secondReport)
            assertEquals(1, secondReport!!.deletedCount)
            assertEquals(setOf("movie-old-protected"), msgBackend.allMessageIds())
            assertEquals(setOf("video-old-protected"), msgBackend.allVideoEnvelopeIds())

            // Manual flush ALL STILL preserves movie-old-protected and video-old-protected!
            val manualDeleted = repo.flushUndownloadedMessages(manual = true).getOrThrow()
            assertEquals(0, manualDeleted)
            assertEquals(setOf("movie-old-protected"), msgBackend.allMessageIds())
            assertEquals(setOf("video-old-protected"), msgBackend.allVideoEnvelopeIds())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun personalPreferencesRestoreOnlyTheActiveAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val authState = MutableStateFlow<AuthState>(AuthState.SignedOut)
            val prefs = DataStoreAppPreferencesRepository(
                dataStore = createDataStore(scope),
                scope = scope,
                authState = authState,
            )
            val alice = FlashUser(uid = "alice", displayName = "Alice")
            val bob = FlashUser(uid = "bob", displayName = "Bob")

            authState.value = AuthState.SignedIn(alice, needsProfileSetup = false)
            yield()
            prefs.setAutoSave(true)
            prefs.setMusicProvider(MusicProviderType.SPOTIFY)
            prefs.updateGlobalSensorPauses {
                GlobalSensorPauses(weatherPaused = true, hasWeatherConsent = true)
            }

            authState.value = AuthState.SignedOut
            yield()
            assertFalse(prefs.autoSaveEnabled.value)
            assertEquals(MusicProviderType.AUTOMATIC, prefs.musicProvider.value)
            assertFalse(prefs.globalSensorPauses.value.weatherPaused)

            authState.value = AuthState.SignedIn(bob, needsProfileSetup = false)
            yield()
            assertFalse(prefs.autoSaveEnabled.value)
            prefs.setVisualizerEnabled(true)
            prefs.setMusicProvider(MusicProviderType.YOUTUBE_MUSIC)
            prefs.updateGlobalSensorPauses { GlobalSensorPauses(motionPaused = true) }

            authState.value = AuthState.SignedIn(alice, needsProfileSetup = false)
            yield()
            assertTrue(prefs.autoSaveEnabled.value)
            assertFalse(prefs.visualizerEnabled.value)
            assertEquals(MusicProviderType.SPOTIFY, prefs.musicProvider.value)
            assertTrue(prefs.globalSensorPauses.value.weatherPaused)
            assertFalse(prefs.globalSensorPauses.value.motionPaused)

            authState.value = AuthState.SignedIn(bob, needsProfileSetup = false)
            yield()
            assertFalse(prefs.autoSaveEnabled.value)
            assertTrue(prefs.visualizerEnabled.value)
            assertEquals(MusicProviderType.YOUTUBE_MUSIC, prefs.musicProvider.value)
            assertTrue(prefs.globalSensorPauses.value.motionPaused)
            assertFalse(prefs.globalSensorPauses.value.weatherPaused)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun autoFlushPolicyIsScopedToEachAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val auth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            val policyDataStore = createDataStore(scope)
            val repo = CloudMessageRepository(
                dataStore = policyDataStore,
                rootDir = tempFolder.newFolder("account-flush-policy"),
                authRepository = auth,
                pkiRepository = CloudPkiRepository(InMemorySecretKeyStore(), { auth.currentUidOrNull().orEmpty() }),
                groupsProvider = { emptyList() },
                remoteBackendOverride = InMemoryMessageStoreBackend(),
                scope = scope,
            )

            auth.signInWithGoogle("synthetic-a", "Alice", "alice@example.com", null).getOrThrow()
            yield()
            repo.setAutoFlushPolicy(AutoFlushPolicy.ONE_YEAR)
            assertEquals(AutoFlushPolicy.ONE_YEAR, repo.autoFlushPolicy.value)

            auth.signOut()
            yield()
            assertEquals(AutoFlushPolicy.OFF, repo.autoFlushPolicy.value)

            auth.signInWithGoogle("synthetic-b", "Bob", "bob@example.com", null).getOrThrow()
            yield()
            assertEquals(AutoFlushPolicy.OFF, repo.autoFlushPolicy.value)
            repo.setAutoFlushPolicy(AutoFlushPolicy.ONE_MONTH)

            auth.signOut()
            val restoredUser = auth.signInWithGoogle("synthetic-a", "Alice", "alice@example.com", null).getOrThrow()
            assertEquals("local-alice_example.com", restoredUser.uid)
            val storedPreferences = policyDataStore.data.first()
            assertEquals(
                storedPreferences.asMap().toString(),
                "oneYear",
                storedPreferences[
                    androidx.datastore.preferences.core.stringPreferencesKey(
                        "auto_flush_server_messages_policy.local-alice_example.com",
                    ),
                ],
            )
            val restoredPolicy = withTimeout(5_000L) {
                repo.autoFlushPolicy.first { it == AutoFlushPolicy.ONE_YEAR }
            }
            assertEquals(AutoFlushPolicy.ONE_YEAR, restoredPolicy)
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // 5. Offline Round-Trips: Auth, User, Groups, Prefs, Reachability,
    //    InboxRefreshCoordinator, ProcessedMessageStore, Direct Invites & FCM
    // =========================================================================

    @Test
    fun offlineRepositoriesRoundTripAuthUserGroupsPreferencesAndReachability() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = createDataStore(scope)
            val rootDir = tempFolder.newFolder("offline-roundtrip")

            // Auth: default demo sign-in needs profile setup; updateProfile clears it
            val auth = GoogleAuthRepository(dataStore = ds, scope = scope)
            val demoUser = auth.signInDemoOffline().getOrThrow()
            assertTrue((auth.authState.value as AuthState.SignedIn).needsProfileSetup)
            assertEquals(ProfileName.PLACEHOLDER, demoUser.displayName)

            val groupRepo = CloudGroupRepository(
                dataStore = ds,
                rootDir = rootDir,
                authRepository = auth,
                scope = scope,
            )
            val userRepo = CloudUserRepository(
                authRepository = auth,
                rootDir = rootDir,
                groupsProvider = { groupRepo.groups.value },
                scope = scope,
            )

            // Rejects placeholder name
            assertTrue(userRepo.updateProfile("Flashpaper User", null).isFailure)
            // Accepts valid name + small avatar bytes
            val updatedUser = userRepo.updateProfile("Joe Blau", byteArrayOf(1, 2, 3, 4)).getOrThrow()
            assertEquals("Joe Blau", updatedUser.displayName)
            assertNotNull(updatedUser.localAvatarPath)
            assertTrue(File(updatedUser.localAvatarPath!!).exists())
            assertFalse((auth.authState.value as AuthState.SignedIn).needsProfileSetup)

            // Create 2 groups, update icon, save reversed order, verify GroupPages pagination
            val g1 = groupRepo.createGroup("Alpha", GroupIconSpec(GroupIconMark.Symbol("flame.fill"), GroupIconTint.ORANGE), null).getOrThrow()
            val g2 = groupRepo.createGroup("Beta", GroupIconSpec(GroupIconMark.Emoji("🎉"), GroupIconTint.TEAL), null).getOrThrow()
            assertEquals(2, groupRepo.groups.value.size)

            val shareUrl = groupRepo.generateInviteUrl(g1.id).getOrThrow()
            assertNotNull(InviteLinkParser.parseInviteToken(shareUrl))

            val g1Updated = groupRepo.updateGroup(g1.id, "Alpha Renamed", g1.iconSpec, null).getOrThrow()
            assertEquals("Alpha Renamed", g1Updated.name)

            groupRepo.saveGroupOrder(listOf(g2.id, g1.id))
            val pages = groupRepo.orderedPages.first()
            assertEquals(1, pages.size)
            assertEquals(listOf(g2.id, g1.id), pages[0].map { it.id })

            // Add accepted members & discover friends excluding self sorted case-insensitively
            groupRepo.addLocalMemberForTesting(g1.id, GroupMember("uid-zoe", "zoe", isAccepted = true))
            groupRepo.addLocalMemberForTesting(g2.id, GroupMember("uid-amy", "Amy", isAccepted = true))
            groupRepo.addLocalMemberForTesting(g2.id, GroupMember("uid-pending", "Pending", isAccepted = false))
            val friends = userRepo.refreshFriends().getOrThrow()
            assertEquals(listOf("Amy", "zoe"), friends.map { it.displayName })

            // The same person can belong to two groups. Removing one membership survives a reload.
            groupRepo.addLocalMemberForTesting(g2.id, GroupMember("uid-zoe", "zoe"))
            assertTrue(groupRepo.removeMember(g1.id, demoUser.uid).isFailure)
            assertTrue(groupRepo.removeMember(g1.id, "uid-amy").isFailure)
            groupRepo.removeMember(g1.id, "uid-zoe").getOrThrow()
            val reloaded = groupRepo.fetchAllGroups().getOrThrow()
            assertEquals(listOf(demoUser.uid), reloaded.single { it.id == g1.id }.members.map { it.uid })
            assertTrue(reloaded.single { it.id == g2.id }.members.any { it.uid == "uid-zoe" })

            // Delete group
            assertTrue(groupRepo.deleteGroup(g2.id).isSuccess)
            assertEquals(listOf(g1.id), groupRepo.groups.value.map { it.id })

            // Preferences
            val prefs = DataStoreAppPreferencesRepository(dataStore = ds, scope = scope)
            prefs.setAutoSave(true)
            prefs.setVisualizerEnabled(true)
            prefs.setOnboardingCompleted(true)
            prefs.setMusicProvider(MusicProviderType.SPOTIFY)
            prefs.updateGlobalSensorPauses { GlobalSensorPauses(weatherPaused = true, hasWeatherConsent = true) }
            assertTrue(prefs.autoSaveEnabled.value)
            assertTrue(prefs.visualizerEnabled.value)
            assertTrue(prefs.onboardingCompleted.value)
            assertEquals(MusicProviderType.SPOTIFY, prefs.musicProvider.value)
            assertTrue(prefs.globalSensorPauses.value.weatherPaused)

            // Reachability transitions
            val transitions = mutableListOf<ReachabilityStatus>()
            val reachability = NetworkReachabilityMonitor(
                context = null,
                initialOnline = true,
                onStatusTransition = { _, next -> transitions.add(next) },
            )
            assertTrue(reachability.isOnline.value)
            reachability.setOnlineForTesting(false)
            assertFalse(reachability.isOnline.value)
            reachability.setStatusForTesting(ReachabilityStatus.ONLINE_CELLULAR)
            assertTrue(reachability.isOnline.value)
            assertEquals(listOf(ReachabilityStatus.OFFLINE, ReachabilityStatus.ONLINE_CELLULAR), transitions)

            // Sign out clears session
            auth.signOut()
            assertEquals(AuthState.SignedOut, auth.authState.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun appPreferenceSensorPausesFollowTheCurrentAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val accountUid = MutableStateFlow("alice")
            val prefs = DataStoreAppPreferencesRepository(
                dataStore = createDataStore(scope),
                scope = scope,
                accountUidFlow = accountUid,
                currentAccountUid = { accountUid.value },
            )
            prefs.updateGlobalSensorPauses { it.copy(hasMotionConsent = true) }
            assertTrue(prefs.globalSensorPauses.value.hasMotionConsent)

            accountUid.value = "bob"
            prefs.globalSensorPauses.first { !it.hasMotionConsent }
            prefs.updateGlobalSensorPauses { it.copy(hasWeatherConsent = true, weatherPaused = true) }
            assertTrue(prefs.globalSensorPauses.value.hasWeatherConsent)
            assertFalse(prefs.globalSensorPauses.value.hasMotionConsent)

            accountUid.value = "alice"
            val restored = prefs.globalSensorPauses.first { it.hasMotionConsent && !it.hasWeatherConsent }
            assertTrue(restored.hasMotionConsent)
            assertFalse(restored.hasWeatherConsent)
            assertFalse(restored.weatherPaused)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun overlappingGlobalSensorPauseUpdatesKeepEveryFieldWhenOneFinishesLate() = runBlocking {
        // #101 C0573: production wiring (authState + sensor store); update A's mirror write is
        // held until update B has had every chance to finish first.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cloudStore = GatedPreferencesDataStore(createDataStore(scope))
            val sensorStore = GroupCapturePreferencesStore(createDataStore(scope))
            val authState = MutableStateFlow<AuthState>(
                AuthState.SignedIn(FlashUser(uid = "alice", displayName = "Alice"), needsProfileSetup = false),
            )
            val prefs = DataStoreAppPreferencesRepository(
                dataStore = cloudStore,
                sensorPreferencesStore = sensorStore,
                scope = scope,
                authState = authState,
            )
            withTimeout(5_000L) { prefs.isHydrated.first { it } }

            cloudStore.holdNextUpdate()
            val first = async { prefs.updateGlobalSensorPauses { it.copy(hasMotionConsent = true) } }
            withTimeout(5_000L) { cloudStore.heldUpdateStarted.await() }
            val second = async { prefs.updateGlobalSensorPauses { it.copy(hasLocationConsent = true) } }
            withTimeoutOrNull(500L) { second.await() }
            cloudStore.releaseHeldUpdate()
            withTimeout(5_000L) {
                first.await()
                second.await()
            }

            val expected = GlobalSensorPauses(hasMotionConsent = true, hasLocationConsent = true)
            assertEquals(expected, sensorStore.readGlobalPauses("alice"))
            val mirrored = cloudStore.data.first()
            assertEquals(true, mirrored[booleanPreferencesKey("camera.sharing.hasMotionConsent.alice")])
            assertEquals(true, mirrored[booleanPreferencesKey("camera.sharing.hasLocationConsent.alice")])
            assertEquals(expected, prefs.globalSensorPauses.value)
        } finally {
            scope.cancel()
        }
    }

    /** Delegating DataStore that can hold one update until released. */
    private class GatedPreferencesDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        @Volatile private var hold: CompletableDeferred<Unit>? = null
        val heldUpdateStarted = CompletableDeferred<Unit>()

        override val data: Flow<Preferences> = delegate.data

        fun holdNextUpdate() {
            hold = CompletableDeferred()
        }

        fun releaseHeldUpdate() {
            hold?.complete(Unit)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val gate = synchronized(this) {
                if (heldUpdateStarted.isCompleted) null else hold
            }
            if (gate != null) {
                heldUpdateStarted.complete(Unit)
                gate.await()
            }
            return delegate.updateData(transform)
        }
    }

    @Test
    fun processedMessageStoreEnforces500IdFifoCapAndInboxCoordinatorCoalescesPushes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ProcessedMessageStore(createDataStore(scope))
            val ids = (1..520).map { "msg-$it" }
            store.markProcessed(ids)
            val saved = store.recordNames()
            assertEquals(500, saved.size)
            assertFalse("msg-1" in saved)
            assertFalse("msg-20" in saved)
            assertTrue("msg-21" in saved)
            assertTrue("msg-520" in saved)

            // InboxRefreshCoordinator single-flight + push coalescing
            val coordinator = InboxRefreshCoordinator(scope)
            val firstScanStarted = CompletableDeferred<Unit>()
            val releaseFirstScan = CompletableDeferred<Unit>()
            val scanCount = AtomicInteger(0)

            val firstCall = async {
                coordinator.request(triggeredByPush = false) {
                    val pass = scanCount.incrementAndGet()
                    if (pass == 1) {
                        firstScanStarted.complete(Unit)
                        releaseFirstScan.await()
                        InboxSyncOutcome.NO_DATA
                    } else {
                        InboxSyncOutcome.NEW_DATA
                    }
                }
            }
            firstScanStarted.await()

            // Push arrives while pass #1 is running -> coalesced into pass #2
            val pushCall = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                coordinator.request(triggeredByPush = true) {
                    scanCount.incrementAndGet()
                    InboxSyncOutcome.NO_DATA
                }
            }
            kotlinx.coroutines.yield()
            releaseFirstScan.complete(Unit)

            assertEquals(InboxSyncOutcome.NEW_DATA, firstCall.await())
            assertEquals(InboxSyncOutcome.NEW_DATA, pushCall.await())
            assertEquals(2, scanCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun inboxCoordinatorReleasesCancelledWorkerBeforeContendedRefresh() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val workerStarted = CompletableDeferred<Unit>()
            val cancelled = async {
                coordinator.request(triggeredByPush = false) {
                    workerStarted.complete(Unit)
                    currentCoroutineContext().cancel()
                    awaitCancellation()
                }
            }
            workerStarted.await()
            assertEquals(InboxSyncOutcome.FAILED, withTimeout(5_000) { cancelled.await() })

            val scanCount = AtomicInteger(0)
            val scanStarted = CompletableDeferred<Unit>()
            val releaseScan = CompletableDeferred<Unit>()
            val waiting = (1..24).map {
                async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        coordinator.request(triggeredByPush = false) {
                            if (scanCount.incrementAndGet() == 1) {
                                scanStarted.complete(Unit)
                                releaseScan.await()
                            }
                            InboxSyncOutcome.NO_DATA
                        }
                    }
                }
            }
            scanStarted.await()
            releaseScan.complete(Unit)
            assertEquals(List(24) { InboxSyncOutcome.NO_DATA }, waiting.map { it.await() })
            assertEquals(1, scanCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun inboxCoordinatorCompletesWaitersWhenWorkerIsCancelledWhileMutexIsContended() = runBlocking {
        val workerDispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val mutex = InboxRefreshCoordinator::class.java.getDeclaredField("mutex")
                .apply { isAccessible = true }
                .get(coordinator) as Mutex
            val scanCount = AtomicInteger(0)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.requestResult(accountUid = "bob", triggeredByPush = false) {
                    scanCount.incrementAndGet()
                    awaitCancellation()
                }
            }
            workerDispatcher.scheduler.runCurrent()
            assertEquals(1, scanCount.get())

            // Another coroutine holds the coordinator lock when the worker is cancelled, so every
            // cleanup lock acquisition must suspend instead of taking the uncontended fast path.
            mutex.lock()
            scope.coroutineContext[Job]!!.children.single().cancel()
            workerDispatcher.scheduler.runCurrent()
            assertFalse(waiter.isCompleted)
            mutex.unlock()
            workerDispatcher.scheduler.runCurrent()

            val result = withTimeout(5_000) { waiter.await() }
            assertEquals(InboxSyncOutcome.FAILED, result.outcome)

            val fresh = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.requestResult(accountUid = "bob", triggeredByPush = false) {
                    scanCount.incrementAndGet()
                    InboxSyncResult(InboxSyncOutcome.NO_DATA)
                }
            }
            workerDispatcher.scheduler.advanceUntilIdle()
            assertEquals(InboxSyncOutcome.NO_DATA, withTimeout(5_000) { fresh.await() }.outcome)
            assertEquals(2, scanCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledInboxWorkerStopsInsteadOfRunningCoalescedRefreshPasses() = runBlocking {
        val workerDispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val scanCount = AtomicInteger(0)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.requestResult(accountUid = "bob", triggeredByPush = false) {
                    scanCount.incrementAndGet()
                    awaitCancellation()
                }
            }
            workerDispatcher.scheduler.runCurrent()
            // A push arrives mid-scan and marks the active request for one more pass.
            val push = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.requestResult(accountUid = "bob", triggeredByPush = true) {
                    error("coalesced push must reuse the active worker")
                }
            }
            scope.coroutineContext[Job]!!.children.single().cancel()
            workerDispatcher.scheduler.advanceUntilIdle()

            assertEquals(InboxSyncOutcome.FAILED, withTimeout(5_000) { first.await() }.outcome)
            assertEquals(InboxSyncOutcome.FAILED, withTimeout(5_000) { push.await() }.outcome)
            assertEquals(1, scanCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun demoInvitesWaitForAnExplicitTapAndRemainUnusedAfterLogout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(dataStore = createDataStore(scope), scope = scope)
            val demo = auth.signInDemoOffline("Demo").getOrThrow()
            val groups = CloudGroupRepository(
                dataStore = createDataStore(scope),
                rootDir = tempFolder.newFolder(),
                authRepository = auth,
                scope = scope,
            )
            val link = InviteLinkParser.buildInviteUrl("OnlyOnce123")
            groups.registerLocalInvite(FlashGroup("test-group", "Friends", "owner", isOwned = false, shareUrl = link))

            groups.enqueuePendingInvite(link)
            val inbox = groups.invitationInbox
            assertFalse(inbox.hasOpenedInvite.value)
            assertEquals(listOf(link), inbox.pendingUrls.value)
            assertEquals(demo.uid, auth.currentUidOrNull())

            assertTrue(inbox.enqueue(link, opened = true))
            assertTrue(inbox.hasOpenedInvite.value)
            assertEquals(0, groups.processPendingInvites())
            assertTrue(groups.acceptInvitation(link).exceptionOrNull() is CloudSyncError.PermissionDenied)
            assertTrue(groups.groups.value.isEmpty())
            assertEquals(demo.uid, auth.currentUidOrNull())

            auth.signOut()
            assertFalse(auth.updateCachedUser(demo.copy(displayName = "Late profile save")))
            assertEquals(AuthState.SignedOut, auth.authState.value)
            assertEquals(AuthState.SignedOut, auth.refreshSession())
            assertEquals(0, groups.processPendingInvites())
            // F058: invites opened during a Demo session stay unassigned (accountUid == null) so
            // logging out via DemoInviteWarning preserves them for the subsequent Google sign-in.
            assertEquals(listOf(link), inbox.pendingUrls.value)
            assertEquals(0, inbox.pendingCountForAccount(demo.uid))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun directGroupInviteCreationRotationAndAcceptanceWorksWithoutHttpServer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val aliceDir = tempFolder.newFolder("invite-alice")
            val bobDir = tempFolder.newFolder("invite-bob")
            val aliceAuth = GoogleAuthRepository(dataStore = createDataStore(scope), scope = scope)
            val bobAuth = GoogleAuthRepository(dataStore = createDataStore(scope), scope = scope)
            aliceAuth.signInWithGoogle("tok-alice", "Alice", "alice@flashpaper.app", null).getOrThrow()
            bobAuth.signInWithGoogle("tok-bob", "Bob", "bob@flashpaper.app", null).getOrThrow()

            val bobJoinSyncCount = AtomicInteger(0)
            val aliceGroups = CloudGroupRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                scope = scope,
            )
            val bobGroups = CloudGroupRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                onGroupJoinedSync = { bobJoinSyncCount.incrementAndGet() },
                scope = scope,
            )

            val created = aliceGroups.createGroup(
                name = "Hiking Club",
                iconSpec = GroupIconSpec(GroupIconMark.Symbol("flame.fill"), GroupIconTint.ORANGE),
                iconPngBytes = null,
            ).getOrThrow()

            assertNull(created.shareUrl)
            val initialUrl = aliceGroups.ensureShareUrl(created.id).getOrThrow()
            assertEquals(initialUrl, aliceGroups.invitationUrl(created.id).getOrThrow())
            val initialToken = InviteLinkParser.parseInviteToken(initialUrl)
            assertNotNull(initialToken)

            // Rotate invite directly (updates local registry & would update Firestore invites/{token}).
            val rotatedUrl = aliceGroups.createInvite(created.id, rotate = true).getOrThrow()
            val rotatedToken = InviteLinkParser.parseInviteToken(rotatedUrl)
            assertNotNull(rotatedToken)
            assertNotEquals(initialToken, rotatedToken)

            val latestGroup = aliceGroups.groups.value.single { it.id == created.id }
            bobGroups.registerLocalInvite(latestGroup)

            // Old rotated-out invite fails cleanly as InviteInvalid.
            val staleResult = bobGroups.acceptInvitationWithOutcome(initialUrl)
            assertTrue(staleResult.isFailure)
            assertTrue(staleResult.exceptionOrNull() is CloudSyncError.InviteInvalid)

            // Valid invite joins Bob atomically and triggers post-join sync exactly once.
            val firstJoin = bobGroups.acceptInvitationWithOutcome(rotatedUrl).getOrThrow()
            assertTrue(firstJoin is GroupInvitationOutcome.Joined)
            assertEquals(created.id, firstJoin.group.id)
            assertTrue(firstJoin.group.members.any { it.uid == bobAuth.currentUidOrNull() && it.isAccepted && !it.isOwner })
            assertEquals(1, bobJoinSyncCount.get())

            assertTrue(bobGroups.removeMember(created.id, created.ownerUid).isFailure)
            assertTrue(bobGroups.removeMember(created.id, bobAuth.currentUidOrNull()!!).isFailure)

            // Re-accepting the same invite reports AlreadyMember without re-running join sync.
            val repeatJoin = bobGroups.acceptInvitationWithOutcome(rotatedUrl).getOrThrow()
            assertTrue(repeatJoin is GroupInvitationOutcome.AlreadyMember)
            assertEquals(1, bobJoinSyncCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun videoEnvelopeReceiptRetrySkipsBlobDownloadAndCleansUpAfterRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val delegateBackend = InMemoryMessageStoreBackend()
            val downloadCount = AtomicInteger(0)
            var failReceiptSave = true

            val flakyReceiptBackend = object : RemoteMessageStoreBackend by delegateBackend {
                override suspend fun downloadVideoEnvelopeCiphertext(
                    groupId: String,
                    envelopeId: String,
                    downloadBudget: InboxDownloadBudget?,
                ): ByteArray? {
                    downloadCount.incrementAndGet()
                    return delegateBackend.downloadVideoEnvelopeCiphertext(groupId, envelopeId, downloadBudget)
                }

                override suspend fun saveVideoReceipts(receipts: List<RemoteVideoReceiptRecord>) {
                    if (failReceiptSave) {
                        throw IOException("Transient Firestore write error")
                    }
                    delegateBackend.saveVideoReceipts(receipts)
                }
            }

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            val bobAuth = GoogleAuthRepository(createDataStore(scope), scope = scope)
            aliceAuth.signInWithGoogle("tok-a", "Alice", "a@flashpaper.app", null).getOrThrow()
            bobAuth.signInWithGoogle("tok-b", "Bob", "b@flashpaper.app", null).getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            val bobUid = bobAuth.currentUidOrNull()!!

            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPkiBackend)
            val bobPki = CloudPkiRepository(InMemorySecretKeyStore(), { bobUid }, remoteBackendOverride = sharedPkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            bobPki.ensureKeysBootstrapped().getOrThrow()

            val group = FlashGroup(
                id = "group-retry-1",
                name = "Retry Crew",
                ownerUid = aliceUid,
                isOwned = true,
                isReadOnly = false,
                members = listOf(
                    GroupMember(aliceUid, "Alice", isOwner = true, isAccepted = true),
                    GroupMember(bobUid, "Bob", isOwner = false, isAccepted = true),
                ),
            )

            val aliceDir = tempFolder.newFolder("retry-alice")
            val bobDir = tempFolder.newFolder("retry-bob")
            val bobHaptics = TestHapticsEngine()

            val aliceMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = aliceDir,
                authRepository = aliceAuth,
                pkiRepository = alicePki,
                groupsProvider = { listOf(group) },
                remoteBackendOverride = flakyReceiptBackend,
                scope = scope,
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(group.copy(isOwned = false)) },
                hapticsEngine = bobHaptics,
                remoteBackendOverride = flakyReceiptBackend,
                scope = scope,
            )

            val videoFile = File(aliceDir, "clip.mp4").apply {
                writeBytes(byteArrayOf(0, 0, 0, 12) + "mdat".toByteArray() + byteArrayOf(9, 8, 7, 6))
            }
            assertTrue(aliceMessages.sendMedia(videoFile, CaptureMediaType.VIDEO, group, PlaybackMetadata()).isSuccess)
            val envelopeId = delegateBackend.allVideoEnvelopeIds().single()

            // First sync persists the tap and processed state, reports the receipt failure, and keeps the envelope alive.
            val firstSync = bobMessages.syncInbox()
            assertTrue(firstSync.exceptionOrNull() is IOException)
            assertEquals(1, bobMessages.inboxTaps.value.size)
            assertEquals(1, downloadCount.get())
            assertEquals(1, bobHaptics.playedCues.size)
            assertTrue(delegateBackend.allVideoEnvelopeIds().contains(envelopeId))
            assertTrue(delegateBackend.allVideoReceiptIds().isEmpty())

            // Second sync after transient Firestore outage resolves: receipt retry unwraps receipt ID from
            // the header with ZERO ciphertext re-download, ZERO duplicate haptic, and cleans up the envelope!
            failReceiptSave = false
            assertEquals(1, bobMessages.syncInbox().getOrThrow().size)
            assertEquals(1, downloadCount.get())
            assertEquals(1, bobHaptics.playedCues.size)
            assertTrue(delegateBackend.allVideoEnvelopeIds().isEmpty())
            assertFalse(delegateBackend.hasVideoCiphertext(envelopeId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun directFcmDeviceTokenRegistrationHashesTokenAndFormatsNotifications() = runBlocking {
        val recorded = mutableListOf<RecordedFcmDevice>()
        val revoked = mutableListOf<String>()
        val fixedNow = 1_750_000_000_000L
        CloudPushBridge.recordToken("fcm-token-abc")
        val container = FlashpaperCloudContainer(
            context = RuntimeEnvironment.getApplication(),
            secretKeyStore = InMemorySecretKeyStore(),
            fcmTokenRegistrar = object : FcmDeviceTokenRegistrar {
                override suspend fun registerDeviceToken(uid: String, deviceId: String, fcmToken: String, updatedAtEpochMs: Long) {
                    recorded.add(RecordedFcmDevice(uid, deviceId, fcmToken, updatedAtEpochMs))
                }

                override suspend fun unregisterDeviceToken(uid: String, deviceId: String) {
                    revoked.add("$uid/$deviceId")
                }
            },
            clockMs = { fixedNow },
        )
        try {
            // Ensure deterministic signed-out baseline before testing auth guard.
            container.authRepository.signOut()
            revoked.clear()

            val expectedDeviceId = FlashpaperCloudContainer.fcmDeviceDocumentId("fcm-token-abc")
            assertEquals(expectedDeviceId, FlashpaperCloudContainer.fcmDeviceDocumentId("  fcm-token-abc  "))
            assertTrue(expectedDeviceId.matches(Regex("^[0-9a-f]{64}$")))
            assertNotEquals(expectedDeviceId, FlashpaperCloudContainer.fcmDeviceDocumentId("fcm-token-xyz"))
            assertEquals(
                "users/uid-alice/devices/$expectedDeviceId",
                CloudSchema.userDeviceDocumentPath("uid-alice", expectedDeviceId),
            )

            // Signed out -> fails cleanly with AccountUnavailable and writes nothing.
            val signedOutResult = container.registerFcmDeviceToken("fcm-token-abc")
            assertTrue(signedOutResult.isFailure)
            assertTrue(signedOutResult.exceptionOrNull() is CloudSyncError.AccountUnavailable)
            assertTrue(recorded.isEmpty())

            // Blank token -> fails with ValidationError.
            val blankResult = container.registerFcmDeviceToken("   ")
            assertTrue(blankResult.isFailure)
            assertTrue(blankResult.exceptionOrNull() is CloudSyncError.ValidationError)

            // Sign in and simulate FCM token refresh via CloudPushBridge -> writes users/{uid}/devices/{sha256(token)}.
            val user = container.authRepository.signInDemoOffline("Alice").getOrThrow()
            val delegate = CloudPushBridge.currentDelegate()
            assertNotNull(delegate)
            delegate!!.onFcmTokenRefreshed("fcm-token-abc")

            assertEquals(1, recorded.size)
            assertEquals(
                RecordedFcmDevice(
                    uid = user.uid,
                    deviceId = expectedDeviceId,
                    fcmToken = "fcm-token-abc",
                    updatedAtEpochMs = fixedNow,
                ),
                recorded.single(),
            )

            // Retry-after clamping and localized notification formatting parity.
            assertEquals(3.0, CloudSyncError.signInRetryDelaySeconds(3.0)!!, 0.0001)
            assertNull(CloudSyncError.signInRetryDelaySeconds(10.0))
            assertEquals("Photo from Alice", NotificationHelper.formatPhotoFrom("Alice"))
            assertEquals("Video from Bob", NotificationHelper.formatVideoFrom("Bob"))
            assertEquals(
                "3 New Taps",
                NotificationHelper.formatInboxSummaryTitle(listOf("Photo from A", "Video from B", "Photo from C")),
            )

            container.authRepository.signOut()
            assertEquals(listOf("${user.uid}/$expectedDeviceId"), revoked)
            assertEquals(1, recorded.size)
        } finally {
            container.authRepository.signOut()
            container.close()
        }
        assertNull(CloudPushBridge.currentDelegate())
    }

    @Test
    fun accountSwitchRestoresIndependentIdentitySnapshots() = runBlocking {
        var uid = "alice"
        val store = InMemorySecretKeyStore()
        val backend = InMemoryRemotePkiStoreBackend()
        val pki = CloudPkiRepository(store, { uid }, remoteBackendOverride = backend)

        pki.ensureKeysBootstrapped().getOrThrow()
        val aliceAgreement = pki.localAgreementKeyPair()!!
        val aliceSigning = pki.localSigningKeyPair()!!

        uid = "bob"
        pki.ensureKeysBootstrapped().getOrThrow()
        val bobAgreement = pki.localAgreementKeyPair()!!
        val bobSigning = pki.localSigningKeyPair()!!
        assertNotEquals(aliceAgreement, bobAgreement)
        assertNotEquals(aliceSigning, bobSigning)

        uid = "alice"
        pki.ensureKeysBootstrapped().getOrThrow()
        assertEquals(aliceAgreement, pki.localAgreementKeyPair())
        assertEquals(aliceSigning, pki.localSigningKeyPair())
        assertArrayEquals(
            aliceAgreement.publicKey,
            backend.fetchPublicKey("alice")!!.agreementPublicKey,
        )
        assertArrayEquals(
            bobAgreement.publicKey,
            backend.fetchPublicKey("bob")!!.agreementPublicKey,
        )
    }

    @Test
    fun failedRemoteResetRestoresExistingLocalKeyPairs() = runBlocking {
        val store = InMemorySecretKeyStore()
        val originalAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val originalSigning = PublicKeyCryptography.generateSigningKeyPair()
        store.storeAgreementKeyPair(originalAgreement)
        store.storeSigningKeyPair(originalSigning)
        val delegate = InMemoryRemotePkiStoreBackend()
        val backend = object : RemotePkiStoreBackend by delegate {
            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                throw IOException("Synthetic recoverable backend failure")
            }
        }
        val pki = CloudPkiRepository(store, { "alice" }, remoteBackendOverride = backend)

        assertTrue(pki.resetKeys().isFailure)
        assertEquals(originalAgreement, store.readAgreementKeyPair())
        assertEquals(originalSigning, store.readSigningKeyPair())
    }

    @Test
    fun failedRemoteResetKeepsGraceKeyAndPairingMarker() = runBlocking {
        val store = InMemorySecretKeyStore()
        store.storeAgreementKeyPair(PublicKeyCryptography.generateAgreementKeyPair())
        store.storeSigningKeyPair(PublicKeyCryptography.generateSigningKeyPair())
        val grace = PublicKeyCryptography.generateAgreementKeyPair()
        store.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, grace.privateKey)
        store.storeKey("legacyPairing.alice", grace.publicKey)
        var failPublish = true
        val delegate = InMemoryRemotePkiStoreBackend()
        val backend = object : RemotePkiStoreBackend by delegate {
            override suspend fun savePublicKey(record: RemotePublicKeyRecord) {
                if (failPublish) throw IOException("Synthetic recoverable backend failure")
                delegate.savePublicKey(record)
            }
        }
        val pki = CloudPkiRepository(store, { "alice" }, remoteBackendOverride = backend)

        assertTrue(pki.resetKeys().isFailure)
        assertArrayEquals(grace.privateKey, store.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertArrayEquals(grace.publicKey, store.readKey("legacyPairing.alice"))

        failPublish = false
        assertTrue(pki.resetKeys().isSuccess)
        assertNull(store.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertNull(store.readKey("legacyPairing.alice"))
    }

    @Test
    fun failedLocalSwitchDuringGraceRotationKeepsTheOriginalPrivateKey() = runBlocking {
        val delegateStore = InMemorySecretKeyStore()
        var failFinalCommit = 0
        val store = object : SecretKeyStore by delegateStore {
            override fun commitMutations(mutations: Map<String, ByteArray?>) {
                if (KeyStoreAliases.PRIVATE_SIGNING_KEY in mutations && failFinalCommit-- > 0) {
                    throw KeyStoreException("Synthetic atomic commit failure")
                }
                delegateStore.commitMutations(mutations)
            }
        }
        // A pre-hardening (generation 1) identity with verified pairing ownership triggers the one-time rotation.
        val original = PublicKeyCryptography.generateAgreementKeyPair()
        val originalSigning = PublicKeyCryptography.generateSigningKeyPair()
        delegateStore.storeAgreementKeyPair(original)
        delegateStore.storeSigningKeyPair(originalSigning)
        delegateStore.storeKey("pairing.alice", original.publicKey)
        val backend = InMemoryRemotePkiStoreBackend()
        val pki = CloudPkiRepository(store, { "alice" }, remoteBackendOverride = backend)

        failFinalCommit = 1
        assertTrue(pki.ensureKeysBootstrapped().isFailure)
        assertEquals(original, delegateStore.readAgreementKeyPair())
        assertEquals(originalSigning, delegateStore.readSigningKeyPair())
        assertNull(delegateStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertNull(delegateStore.readKey("legacyPairing.alice"))
        assertNull(delegateStore.readString(KeyStoreAliases.PKI_KEY_METADATA))
        val publishedBeforeRetry = requireNotNull(backend.fetchPublicKey("alice"))

        // F051: the retried rotation recovers the staged journal, preserves the ORIGINAL key as
        // the grace key, and matches the canonical published keypair without orphaning a second doc.
        assertTrue(pki.ensureKeysBootstrapped().isSuccess)
        assertArrayEquals(original.privateKey, delegateStore.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertArrayEquals(original.publicKey, delegateStore.readKey("legacyPairing.alice"))
        assertArrayEquals(publishedBeforeRetry.agreementPublicKey, delegateStore.readAgreementKeyPair()!!.publicKey)
        assertArrayEquals(publishedBeforeRetry.signingPublicKey, delegateStore.readSigningKeyPair()!!.publicKey)
        assertEquals(1, backend.fetchPublicKeys(listOf("alice")).size)
        assertTrue(delegateStore.readString(KeyStoreAliases.PKI_KEY_METADATA)!!.startsWith("v2:"))
    }

    @Test
    fun cloudBatchesAcceptOnlyDistinctValidAccountIdentifiersAndLibraryValidatedKeys() = runBlocking {
        val requested = mutableListOf<List<String>>()
        val delegate = InMemoryRemotePkiStoreBackend()
        val backend = object : RemotePkiStoreBackend by delegate {
            override suspend fun fetchPublicKeys(uids: List<String>): List<RemotePublicKeyRecord> {
                requested.add(uids)
                return emptyList()
            }
        }
        val pki = CloudPkiRepository(InMemorySecretKeyStore(), { "alice" }, remoteBackendOverride = backend)
        val resolved = pki.fetchRecipientPublicKeys(
            listOf("alice", "", "bad/id", " alice ", "alice", "bob.smith"),
        )
        assertTrue(resolved.isEmpty())
        assertEquals(listOf(listOf("alice", "bob.smith")), requested)
        assertEquals(
            listOf("alice", "bob.smith"),
            AccountIdentifier.validDistinct(listOf("alice", "bad/id", "alice", "bob.smith")),
        )

        val agreement = PublicKeyCryptography.generateAgreementKeyPair()
        val signing = PublicKeyCryptography.generateSigningKeyPair()
        val validRecord = RemotePublicKeyRecord(
            documentId = CloudSchema.publicKeyDocumentId("alice"),
            ownerUid = "alice",
            creatorUid = "alice",
            agreementPublicKey = agreement.publicKey,
            signingPublicKey = signing.publicKey,
            videoEnvelopeVersion = 1,
            updatedAtEpochMs = 1L,
        )
        val lowOrderRecord = validRecord.copy(
            documentId = CloudSchema.publicKeyDocumentId("low-order"),
            ownerUid = "low-order",
            creatorUid = "low-order",
            agreementPublicKey = ByteArray(32),
        )
        val filtered = CloudPkiRepository.filterAndDeduplicateRecipientKeys(
            records = listOf(validRecord, lowOrderRecord),
            expectedUids = setOf("alice", "low-order"),
        )
        assertEquals(listOf("alice"), filtered.map { it.uid })
    }

    @Test
    fun deleteAccountWipesGroupsKeysLocalMediaAndSignsOut() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val keyStore = InMemorySecretKeyStore()
        val container = FlashpaperCloudContainer(
            context = context,
            secretKeyStore = keyStore,
        )
        try {
            val user = container.authRepository.signInDemoOffline("Alice").getOrThrow()
            assertTrue(container.pkiRepository.ensureKeysBootstrapped().isSuccess)
            assertTrue(container.pkiRepository.keyByteCount() > 0)

            val createdGroup = container.groupRepository.createGroup(
                name = "Weekend Crew",
                iconSpec = com.joeblau.flashpaper.core.model.GroupIconSpec(),
                iconPngBytes = null,
            ).getOrThrow()
            assertEquals(1, container.groupRepository.groups.value.size)

            val inboxDir = MediaStoragePaths.inboxDirectory(context.filesDir, user.uid).apply { mkdirs() }
            val inboxFile = File(inboxDir, "tap-1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val avatarFile = File(MediaStoragePaths.avatarsDirectory(context.filesDir).apply { mkdirs() }, "${user.uid}.jpg")
                .apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val outboxDir = MediaStoragePaths.outboxDirectory(context.filesDir, user.uid).apply { mkdirs() }
            val outboxFile = File(outboxDir, "pending.mp4").apply { writeBytes(byteArrayOf(7, 8)) }
            val encryptedDir = MediaStoragePaths.encryptedOutboxDirectory(context.filesDir, user.uid).apply { mkdirs() }
            File(encryptedDir, "pending.dat").writeBytes(byteArrayOf(9))
            val otherOutbox = MediaStoragePaths.outboxDirectory(context.filesDir, "other-account").apply { mkdirs() }
            val otherPending = File(otherOutbox, "pending.jpg").apply { writeBytes(byteArrayOf(10)) }
            val iconFile = File(MediaStoragePaths.groupIconsDirectory(context.filesDir), "${createdGroup.id}.png")
            assertTrue(iconFile.exists())
            var cleanedUid: String? = null

            val result = container.deleteAccount(
                onLocalCleanup = { uid -> cleanedUid = uid },
            )
            assertTrue("Expected account deletion to succeed: $result", result.isSuccess)
            assertEquals(user.uid, cleanedUid)
            assertEquals(AuthState.SignedOut, container.authRepository.authState.value)
            assertTrue(container.groupRepository.groups.value.none { it.id == createdGroup.id })
            assertEquals(0, container.pkiRepository.keyByteCount())
            assertFalse(inboxFile.exists())
            assertFalse(avatarFile.exists())
            assertFalse(outboxFile.exists())
            assertFalse(encryptedDir.exists())
            assertFalse(iconFile.exists())
            assertTrue(otherPending.exists())
            otherOutbox.deleteRecursively()
            Unit
        } finally {
            container.close()
        }
    }

    @Test
    fun gracefulAutoRotationPreservesInFlightMessagesAcrossBothKeyRotations() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val sharedMessageBackend = InMemoryMessageStoreBackend()
            val aliceDir = tempFolder.newFolder("grace-alice")
            val bobDir = tempFolder.newFolder("grace-bob")

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            val bobAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            aliceAuth.signInDemoOffline("Alice").getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            bobAuth.signInWithGoogle("token-bob-grace", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!

            // Seed legacy v1 keys on BOTH Alice and Bob BEFORE upgrading to v2.
            val aliceStore = InMemorySecretKeyStore()
            val bobStore = InMemorySecretKeyStore()
            val aliceOldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
            val aliceOldSigning = PublicKeyCryptography.generateSigningKeyPair()
            val bobOldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
            val bobOldSigning = PublicKeyCryptography.generateSigningKeyPair()
            aliceStore.storeAgreementKeyPair(aliceOldAgreement)
            aliceStore.storeSigningKeyPair(aliceOldSigning)
            bobStore.storeAgreementKeyPair(bobOldAgreement)
            bobStore.storeSigningKeyPair(bobOldSigning)
            sharedPkiBackend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = CloudSchema.publicKeyDocumentId(aliceUid),
                    ownerUid = aliceUid,
                    creatorUid = aliceUid,
                    agreementPublicKey = aliceOldAgreement.publicKey,
                    signingPublicKey = aliceOldSigning.publicKey,
                    videoEnvelopeVersion = 1,
                    updatedAtEpochMs = 1_000L,
                    cryptoVersion = 1,
                ),
            )
            sharedPkiBackend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = CloudSchema.publicKeyDocumentId(bobUid),
                    ownerUid = bobUid,
                    creatorUid = bobUid,
                    agreementPublicKey = bobOldAgreement.publicKey,
                    signingPublicKey = bobOldSigning.publicKey,
                    videoEnvelopeVersion = 1,
                    updatedAtEpochMs = 1_000L,
                    cryptoVersion = 1,
                ),
            )

            // Simulate an in-flight v1 photo encrypted by old Alice to old Bob (no AAD, old keys).
            val sourcePhoto = File(aliceDir, "in_flight.jpg")
            val jpegBytes = createJpeg(sourcePhoto)
            val legacySealed = PublicKeyCryptography().encrypt(
                plaintext = jpegBytes,
                recipientAgreementPublicKey = bobOldAgreement.publicKey,
                senderSigningPrivateKey = aliceOldSigning.privateKey,
                additionalData = null,
            )
            sharedMessageBackend.uploadEncryptedMessages(
                listOf(
                    RemoteEncryptedMessage(
                        recordId = "LEGACY-INFLIGHT-1",
                        groupId = "grp-grace",
                        scope = CloudDatabaseScope.SHARED,
                        senderUid = aliceUid,
                        recipientUid = bobUid,
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "",
                        senderSigningPublicKey = aliceOldSigning.publicKey,
                        ephemeralPublicKey = legacySealed.ephemeralPublicKey,
                        ciphertext = legacySealed.ciphertext,
                        signature = legacySealed.signature,
                        createdAtEpochMs = 2_000L,
                    ),
                ),
            )

            // Now BOTH Alice and Bob upgrade and auto-rotate to v2 keys BEFORE Bob reads the in-flight message!
            val alicePki = CloudPkiRepository(aliceStore, { aliceUid }, remoteBackendOverride = sharedPkiBackend)
            val bobPki = CloudPkiRepository(bobStore, { bobUid }, remoteBackendOverride = sharedPkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            bobPki.ensureKeysBootstrapped().getOrThrow()
            assertNotEquals(aliceOldSigning, alicePki.localSigningKeyPair())
            assertNotEquals(bobOldAgreement, bobPki.localAgreementKeyPair())

            val group = FlashGroup(
                id = "grp-grace",
                name = "Grace Crew",
                ownerUid = aliceUid,
                isOwned = false,
                members = listOf(
                    GroupMember(uid = aliceUid, displayName = "Alice", isOwner = true, isAccepted = true),
                    GroupMember(uid = bobUid, displayName = "Bob", isOwner = false, isAccepted = true),
                ),
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(group) },
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )

            // Bob decrypts Alice's in-flight v1 photo seamlessly via previousSigning + archived legacy encryption key!
            val taps = bobMessages.syncInbox().getOrThrow()
            assertEquals(1, taps.size)
            assertArrayEquals(jpegBytes, File(taps[0].filePath).readBytes())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun v2SenderUnboundMessageEncryptedBeforeRecipientUpgradeDecryptsDuringRollingGrace() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sharedPkiBackend = InMemoryRemotePkiStoreBackend()
            val sharedMessageBackend = InMemoryMessageStoreBackend()
            val aliceDir = tempFolder.newFolder("v2grace-alice")
            val bobDir = tempFolder.newFolder("v2grace-bob")

            val aliceAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            val bobAuth = GoogleAuthRepository(createDataStore(scope), ioDispatcher = Dispatchers.IO, scope = scope)
            aliceAuth.signInDemoOffline("Alice").getOrThrow()
            val aliceUid = aliceAuth.currentUidOrNull()!!
            bobAuth.signInWithGoogle("token-bob-v2grace", "Bob", "bob@flashpaper.app", null).getOrThrow()
            val bobUid = bobAuth.currentUidOrNull()!!

            // Alice is already on v2 keys, while Bob is still on v1 (cryptoVersion = 1).
            val alicePki = CloudPkiRepository(InMemorySecretKeyStore(), { aliceUid }, remoteBackendOverride = sharedPkiBackend)
            alicePki.ensureKeysBootstrapped().getOrThrow()
            val aliceSigning = alicePki.localSigningKeyPair()!!

            val bobStore = InMemorySecretKeyStore()
            val bobOldAgreement = PublicKeyCryptography.generateAgreementKeyPair()
            val bobOldSigning = PublicKeyCryptography.generateSigningKeyPair()
            bobStore.storeAgreementKeyPair(bobOldAgreement)
            bobStore.storeSigningKeyPair(bobOldSigning)
            sharedPkiBackend.savePublicKey(
                RemotePublicKeyRecord(
                    documentId = CloudSchema.publicKeyDocumentId(bobUid),
                    ownerUid = bobUid,
                    creatorUid = bobUid,
                    agreementPublicKey = bobOldAgreement.publicKey,
                    signingPublicKey = bobOldSigning.publicKey,
                    videoEnvelopeVersion = 1,
                    updatedAtEpochMs = 1_000L,
                    cryptoVersion = 1,
                ),
            )

            // v2 Alice encrypts an unbound (no AAD) message to v1 Bob using Alice's current v2 signing key.
            val sourcePhoto = File(aliceDir, "v2_to_v1.jpg")
            val jpegBytes = createJpeg(sourcePhoto)
            val sealed = PublicKeyCryptography().encrypt(
                plaintext = jpegBytes,
                recipientAgreementPublicKey = bobOldAgreement.publicKey,
                senderSigningPrivateKey = aliceSigning.privateKey,
                additionalData = null,
            )
            sharedMessageBackend.uploadEncryptedMessages(
                listOf(
                    RemoteEncryptedMessage(
                        recordId = "V2-TO-V1-BEFORE-UPGRADE",
                        groupId = "grp-v2grace",
                        scope = CloudDatabaseScope.SHARED,
                        senderUid = aliceUid,
                        recipientUid = bobUid,
                        mediaType = CaptureMediaType.PHOTO,
                        notificationTitle = "",
                        senderSigningPublicKey = aliceSigning.publicKey,
                        ephemeralPublicKey = sealed.ephemeralPublicKey,
                        ciphertext = sealed.ciphertext,
                        signature = sealed.signature,
                        createdAtEpochMs = 2_000L,
                    ),
                ),
            )

            // Bob now upgrades to v2 BEFORE reading Alice's message.
            val bobPki = CloudPkiRepository(bobStore, { bobUid }, remoteBackendOverride = sharedPkiBackend)
            bobPki.ensureKeysBootstrapped().getOrThrow()
            assertTrue(bobPki.isWithinRollingUpgradeGrace())

            val group = FlashGroup(
                id = "grp-v2grace",
                name = "Rolling Grace Crew",
                ownerUid = aliceUid,
                isOwned = false,
                members = listOf(
                    GroupMember(uid = aliceUid, displayName = "Alice", isOwner = true, isAccepted = true),
                    GroupMember(uid = bobUid, displayName = "Bob", isOwner = false, isAccepted = true),
                ),
            )
            val bobMessages = CloudMessageRepository(
                dataStore = createDataStore(scope),
                rootDir = bobDir,
                authRepository = bobAuth,
                pkiRepository = bobPki,
                groupsProvider = { listOf(group) },
                remoteBackendOverride = sharedMessageBackend,
                scope = scope,
            )

            val taps = bobMessages.syncInbox().getOrThrow()
            assertEquals(1, taps.size)
            assertArrayEquals(jpegBytes, File(taps[0].filePath).readBytes())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun coalescedFollowUpFailureIsReturnedToEveryWaiter() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordinator = InboxRefreshCoordinator(scope)
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val scans = AtomicInteger(0)
            val first = async {
                coordinator.request(triggeredByPush = false) {
                    if (scans.incrementAndGet() == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        InboxSyncOutcome.NO_DATA
                    } else {
                        InboxSyncOutcome.FAILED
                    }
                }
            }
            firstStarted.await()
            val pushed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                coordinator.request(triggeredByPush = true) {
                    InboxSyncOutcome.NO_DATA
                }
            }
            kotlinx.coroutines.yield()
            releaseFirst.complete(Unit)
            assertEquals(InboxSyncOutcome.FAILED, first.await())
            assertEquals(InboxSyncOutcome.FAILED, pushed.await())
            assertEquals(2, scans.get())
        } finally {
            scope.cancel()
        }
    }
}
