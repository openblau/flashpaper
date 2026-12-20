package com.joeblau.flashpaper.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import java.io.File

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

interface MessageRepository {
    val inboxTaps: StateFlow<List<InboxTap>>
    val isUploading: StateFlow<Boolean>
    val isSyncing: StateFlow<Boolean>
    /** Active incoming transfers, excluding routine checks for new messages. */
    val isDownloadingMedia: Flow<Boolean> get() = flowOf(false)
    suspend fun syncInbox(): Result<List<InboxTap>>
    suspend fun sendMedia(
        file: File,
        mediaType: CaptureMediaType,
        group: FlashGroup,
        metadata: PlaybackMetadata,
    ): Result<Unit>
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

    fun isValidPublicKey(key: ByteArray): Boolean =
        key.size == PUBLIC_KEY_BYTES && key.any { it != 0.toByte() }
}

class NearbyPairingOffer(
    val payload: ByteArray,
    val membership: PhoneMembership,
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
    suspend fun withdrawNearbyOffer(offer: PhoneMembership) = Unit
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
}

interface PairingCloudRepository {
    suspend fun generateInviteUrl(groupId: String): Result<String>
    suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup>
}
