package com.joeblau.flashpaper.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import java.io.File

private val FALSE_STATE_FLOW: StateFlow<Boolean> = MutableStateFlow(false)

/**
 * Shared Clean Architecture repository contracts consumed by all :feature:* modules
 * and implemented by :core:cloud, :core:haptics, :core:sensors, :core:music, :feature:saved.
 */
interface HapticsEngine {
    val enabled: StateFlow<Boolean>
    fun setEnabled(enabled: Boolean)
    fun play(cue: HapticCue)
    fun playBurnSequence(durationMs: Long)
    fun cancelBurnSequence()
}

interface ReachabilityMonitor {
    val isOnline: StateFlow<Boolean>
}

interface AuthRepository {
    val authState: StateFlow<AuthState>
    val isSigningOut: StateFlow<Boolean> get() = FALSE_STATE_FLOW
    suspend fun signInWithGoogle(idToken: String, displayName: String?, email: String?, photoUrl: String?): Result<FlashUser>
    suspend fun signInDemoOffline(displayName: String = "Flashpaper User"): Result<FlashUser>
    suspend fun hasCompletedProfileSetup(uid: String): Boolean = false
    suspend fun refreshSession(): AuthState
    suspend fun signOut()
    suspend fun deleteAccount(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Account deletion is not available."))
}

interface UserRepository {
    val currentUser: StateFlow<FlashUser?>
    val friends: StateFlow<List<FlashUser>>
    suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser>
    suspend fun refreshFriends(): Result<List<FlashUser>>
}

interface GroupRepository {
    val cameraGroups: Flow<List<FlashGroup>> get() = groups
    val groups: StateFlow<List<FlashGroup>>
    val groupOrderIds: StateFlow<List<String>>
    val orderedPages: Flow<List<List<FlashGroup>>>
    suspend fun fetchAllGroups(): Result<List<FlashGroup>>
    suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup>
    suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup>
    suspend fun deleteGroup(groupId: String): Result<Unit>
    suspend fun leaveGroup(groupId: String): Result<Unit>
    suspend fun removeMember(groupId: String, memberUid: String): Result<Unit>
    suspend fun saveGroupOrder(orderIds: List<String>)
    suspend fun ensureShareUrl(groupId: String): Result<String>
    suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup>
    suspend fun enqueuePendingInvite(inviteUrl: String)
    suspend fun processPendingInvites(): Int
}

sealed interface SendMediaOutcome {
    data object Sent : SendMediaOutcome
    data class Partial(val failure: Throwable) : SendMediaOutcome
    data class Failed(val failure: Throwable) : SendMediaOutcome
}

interface MessageRepository {
    val inboxTaps: StateFlow<List<InboxTap>>
    val isUploading: StateFlow<Boolean>
    val isSyncing: StateFlow<Boolean>
    /** Active incoming transfers, excluding routine checks for new messages. */
    val isDownloadingMedia: Flow<Boolean> get() = flowOf(false)
    /**
     * Whether [consumeLocalTap] defers unlinking the local tap file while a token returned by
     * [retainLocalTapFile] is held.
     */
    val supportsFileRetention: Boolean get() = false
    /**
     * Synchronously acquires a retention token preventing [consumeLocalTap] from unlinking
     * [tapId]'s local file until the returned release callback is invoked.
     */
    fun retainLocalTapFile(tapId: String): () -> Unit = {}
    suspend fun syncInbox(): Result<List<InboxTap>>
    suspend fun sendMedia(
        file: File,
        mediaType: CaptureMediaType,
        group: FlashGroup,
        metadata: PlaybackMetadata,
    ): Result<Unit>
    suspend fun sendMediaWithOutcome(
        file: File,
        mediaType: CaptureMediaType,
        group: FlashGroup,
        metadata: PlaybackMetadata,
        transferId: String? = null,
    ): SendMediaOutcome = sendMedia(file, mediaType, group, metadata).fold(
        onSuccess = { SendMediaOutcome.Sent },
        onFailure = { SendMediaOutcome.Failed(it) },
    )
    suspend fun consumeLocalTap(tapId: String): Result<Unit>
    suspend fun flushUndownloadedMessages(manual: Boolean = true): Result<Int>
}

class ApplePushUnavailable : Exception("iPhone notifications are temporarily unavailable.")

data class PairedContacts(
    val names: Map<String, String> = emptyMap(),
    val lists: Map<String, Set<String>> = emptyMap(),
)

object PhonePairingIdentity {
    const val PUBLIC_KEY_BYTES: Int = 32

    // All RFC 7748 Curve25519 low-order u-coordinates with bit 255 masked to 0 (F205):
    // 0, 1, order-8 points, p - 1, p (0 mod p), and p + 1 (1 mod p).
    private val LOW_ORDER_CURVE25519_POINTS: List<ByteArray> = listOf(
        // 0
        ByteArray(32),
        // 1
        ByteArray(32).apply { this[0] = 0x01 },
        // 325606250916557431795983626356110631294008115727848805560023387167927233504
        byteArrayOf(
            0xe0.toByte(), 0xeb.toByte(), 0x7a.toByte(), 0x7c.toByte(), 0x3b.toByte(), 0x41.toByte(), 0xb8.toByte(), 0xae.toByte(),
            0x16.toByte(), 0x56.toByte(), 0xe3.toByte(), 0xfa.toByte(), 0xf1.toByte(), 0x9f.toByte(), 0xc4.toByte(), 0x6a.toByte(),
            0xda.toByte(), 0x09.toByte(), 0x8d.toByte(), 0xeb.toByte(), 0x9c.toByte(), 0x32.toByte(), 0xb1.toByte(), 0xfd.toByte(),
            0x86.toByte(), 0x62.toByte(), 0x05.toByte(), 0x16.toByte(), 0x5f.toByte(), 0x49.toByte(), 0xb8.toByte(), 0x00.toByte(),
        ),
        // 39382357235489614581723060781553021112529911719440698176882885853963445705823
        byteArrayOf(
            0x5f.toByte(), 0x9c.toByte(), 0x95.toByte(), 0xbc.toByte(), 0xa3.toByte(), 0x50.toByte(), 0x8c.toByte(), 0x24.toByte(),
            0xb1.toByte(), 0xd0.toByte(), 0xb1.toByte(), 0x55.toByte(), 0x9c.toByte(), 0x83.toByte(), 0xef.toByte(), 0x5b.toByte(),
            0x04.toByte(), 0x44.toByte(), 0x5c.toByte(), 0xc4.toByte(), 0x58.toByte(), 0x1c.toByte(), 0x8e.toByte(), 0x86.toByte(),
            0xd8.toByte(), 0x22.toByte(), 0x4e.toByte(), 0xdd.toByte(), 0xd0.toByte(), 0x9f.toByte(), 0x11.toByte(), 0x57.toByte(),
        ),
        // p - 1 = 2^255 - 20
        ByteArray(32) { 0xff.toByte() }.apply {
            this[0] = 0xec.toByte()
            this[31] = 0x7f.toByte()
        },
        // p = 2^255 - 19
        ByteArray(32) { 0xff.toByte() }.apply {
            this[0] = 0xed.toByte()
            this[31] = 0x7f.toByte()
        },
        // p + 1 = 2^255 - 18
        ByteArray(32) { 0xff.toByte() }.apply {
            this[0] = 0xee.toByte()
            this[31] = 0x7f.toByte()
        },
    )

    fun isValidPublicKey(key: ByteArray): Boolean {
        if (key.size != PUBLIC_KEY_BYTES) return false
        val masked = key.copyOf()
        masked[31] = (masked[31].toInt() and 0x7F).toByte()
        return LOW_ORDER_CURVE25519_POINTS.none { masked.contentEquals(it) }
    }
}

class NearbyPairingOffer(
    val payload: ByteArray,
    val membership: PhoneMembership,
    val newlyCreated: Boolean = true,
)

data class ReceivedPairingOffer(
    val membership: PhoneMembership,
    val newlyCreated: Boolean,
)

interface PeerNotifications {
    val groupChanges: StateFlow<Long>
    suspend fun hasPairingIdentity(): Boolean = true
    suspend fun memberships(): List<PhoneMembership>
    suspend fun phoneRoster(row: PhoneMembership): PhoneRoster? = null
    fun requestPhoneRoster(row: PhoneMembership) {}
    suspend fun createPhoneLink(group: FlashGroup): String = error("Link sharing unavailable")
    fun canonicalPhoneLink(text: String): String? = null
    suspend fun joinPhoneLink(text: String): PhoneMembership = error("Link joining unavailable")
    suspend fun invitePhone(group: FlashGroup, peer: String)
    suspend fun nearbyOffer(group: FlashGroup, peer: ByteArray): NearbyPairingOffer
    suspend fun receiveOffer(bytes: ByteArray, peer: ByteArray): PhoneMembership
    suspend fun receiveNearbyOffer(bytes: ByteArray, peer: ByteArray): ReceivedPairingOffer =
        ReceivedPairingOffer(receiveOffer(bytes, peer), newlyCreated = true)
    suspend fun withdrawNearbyOffer(offer: PhoneMembership) = Unit
    suspend fun discardProvisionalOffer(offer: PhoneMembership) = Unit
    suspend fun joinGroup(membership: PhoneMembership)
    suspend fun endMembership(membership: PhoneMembership)
    suspend fun tapGroup(membership: PhoneMembership)
    suspend fun contacts(): PairedContacts
    suspend fun saveList(name: String, selection: Set<String>)
    suspend fun renamePhone(id: String, name: String)
    suspend fun unpair(id: String)
    suspend fun refresh()
    suspend fun sendTap(peer: ByteArray)
}

interface PkiRepository {
    val isResettingKeys: StateFlow<Boolean> get() = FALSE_STATE_FLOW
    /** Raw X25519 public key for a user-confirmed device exchange. */
    suspend fun pairingPublicKey(): ByteArray? = null
    suspend fun ensureKeysBootstrapped(): Result<Unit>
    suspend fun resetKeys(): Result<Unit>
    suspend fun keyByteCount(): Int
}

interface SavedTapRepository {
    suspend fun save(source: File): Result<File>
    suspend fun contains(source: File): Boolean
    suspend fun remove(source: File): Result<Unit>
    suspend fun removeAll(sources: List<File>): Result<Unit>
    suspend fun listItems(): Result<List<File>>
}

interface WeatherRepository {
    suspend fun lookupHourlyWeather(area: WeatherArea, capturedAtEpochMs: Long): Result<FlashWeather?>
}

interface AppPreferencesRepository {
    val autoSaveEnabled: StateFlow<Boolean>
    val visualizerEnabled: StateFlow<Boolean>
    val onboardingCompleted: StateFlow<Boolean>
    val musicProvider: StateFlow<MusicProviderType>
    val globalSensorPauses: StateFlow<GlobalSensorPauses>
    suspend fun setAutoSave(enabled: Boolean)
    suspend fun setVisualizerEnabled(enabled: Boolean)
    suspend fun setOnboardingCompleted(completed: Boolean)
    suspend fun setMusicProvider(provider: MusicProviderType)
    suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses)
    /**
     * Suspends until [accountUid]'s persisted [GlobalSensorPauses] (including any one-time legacy
     * migration) have been loaded and returns that account's snapshot.
     */
    suspend fun readGlobalSensorPausesForAccount(accountUid: String?): GlobalSensorPauses =
        globalSensorPauses.value
}

interface PairingCloudRepository {
    suspend fun generateInviteUrl(groupId: String): Result<String>
    suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup>
}
