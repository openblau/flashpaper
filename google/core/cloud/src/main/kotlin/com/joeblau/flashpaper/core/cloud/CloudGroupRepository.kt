package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import com.joeblau.flashpaper.core.model.ProfileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Personal Drive files, shared Firestore membership and local DataStore implementation of
 * BOTH [GroupRepository] and [PairingCloudRepository].
 *
 * Mirrors `CKContainer+Groups.swift`, `GroupInvitation.swift`, and `GroupPages.swift` 1:1:
 * - Full owned & shared group CRUD with read-write membership ACL enforcement directly against Firestore.
 * - Per-account group ordering persisted in DataStore under `"camera.groupOrder.<uid>"`
 *   (partial fetches never erase saved tile positions).
 * - Verified Android App Link invite generation & acceptance (`https://flashpaper.joeblau.com/invite/{token}`)
 *   backed by Firestore `invites/{token}` and atomic batched membership writes.
 * - Encrypted persistent [GroupInvitationInbox] queue with automatic retry.
 * - Works cleanly both with live Firebase/GCP credentials AND in offline/demo/emulator/JVM mode.
 */
class CloudGroupRepository(
    private val dataStore: DataStore<Preferences>,
    private val rootDir: File,
    private val authRepository: GoogleAuthRepository,
    private val pkiRepository: CloudPkiRepository? = null,
    private val secretKeyStore: SecretKeyStore = InMemorySecretKeyStore(),
    private val hapticsEngine: HapticsEngine? = null,
    private val context: Context? = null,
    private val peerPush: PeerPush? = null,
    private val onGroupDeleted: (suspend (String, String) -> Unit)? = null,
    private val onAuthoritativeOwnedGroups: ((String, Set<String>) -> Unit)? = null,
    private val onGroupJoinedSync: (suspend () -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : GroupRepository, PairingCloudRepository {

    constructor(
        context: Context,
        authRepository: GoogleAuthRepository,
        pkiRepository: CloudPkiRepository? = null,
        secretKeyStore: SecretKeyStore,
        hapticsEngine: HapticsEngine? = null,
        onGroupJoinedSync: (suspend () -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        rootDir = context.applicationContext.filesDir,
        authRepository = authRepository,
        pkiRepository = pkiRepository,
        secretKeyStore = secretKeyStore,
        hapticsEngine = hapticsEngine,
        context = context.applicationContext,
        onGroupJoinedSync = onGroupJoinedSync,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        scope = scope,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val groupsSerializer = ListSerializer(FlashGroup.serializer())
    private val orderSerializer = ListSerializer(String.serializer())
    private val secureRandom = SecureRandom()

    private val _groups = MutableStateFlow<List<FlashGroup>>(emptyList())
    override val groups: StateFlow<List<FlashGroup>> = _groups.asStateFlow()
    override val cameraGroups = if (peerPush == null) groups else groups.combine(peerPush.groupChanges) { native, _ ->
        native + peerPush.memberships().filter { !it.owned && it.state == com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER }
            .map {
                val roster = peerPush.phoneRoster(it)
                val group = FlashGroup(it.cameraId, it.title, "phone." + it.peer, isOwned = false, phoneRoster = roster)
                val picture = if (roster?.showMembers == true) null else peerPush.phonePicture(it)
                when {
                    roster?.showMembers == true -> group.copy(iconSpec = group.iconSpec.copy(mark = GroupIconMark.Members))
                    // The time is part of the image cache key, so a replaced picture is redrawn.
                    picture != null -> group.copy(
                        iconUrl = picture.toURI().toString(),
                        updatedAtEpochMs = picture.lastModified(),
                    )
                    else -> group
                }
            }
    }

    private val _groupOrderIds = MutableStateFlow<List<String>>(emptyList())
    override val groupOrderIds: StateFlow<List<String>> = _groupOrderIds.asStateFlow()

    override val orderedPages: Flow<List<List<FlashGroup>>> =
        combine(_groups, _groupOrderIds) { groupList, savedOrder ->
            GroupPages.paginate(groupList, savedOrder)
        }

    // Local invite registry for offline/demo/emulator & JVM tests (`token -> FlashGroup`)
    private val localInviteRegistry = ConcurrentHashMap<String, FlashGroup>()
    private val groupsMutex = Mutex()
    private val operationLocks = PerAccountGroupLocks()
    private var loadedAccountUid: String? = null

    /** Test seam: enforce Drive consent readiness even when `authRepository.driveOverride` is installed (F057). */
    @Volatile
    internal var enforceDriveConsentForOverriddenDrive: Boolean = false

    private fun isDriveConsentReadyForInvites(uid: String?): Boolean {
        if (!useFirebase()) return true
        if (authRepository.driveOverride != null && !enforceDriveConsentForOverriddenDrive) return true
        return authRepository.driveAccessOrNull?.isConsentReady(uid) ?: true
    }

    val invitationInbox: GroupInvitationInbox = GroupInvitationInbox(
        storageFile = MediaStoragePaths.pendingInvitesFile(rootDir),
        secretKeyStore = secretKeyStore,
        isSignedIn = { authRepository.currentUidOrNull() != null && !authRepository.isDemoSession() },
        currentAccountUid = { if (authRepository.isDemoSession()) null else authRepository.currentUidOrNull() },
        canProcess = { isDriveConsentReadyForInvites(authRepository.currentUidOrNull()) },
        acceptInvite = { canonicalUrl -> acceptInvitationWithOutcome(canonicalUrl) },
        hapticsEngine = hapticsEngine,
        clockMs = clockMs,
        ioDispatcher = ioDispatcher,
        scope = scope,
    )

    init {
        scope.launch {
            authRepository.authState.collect { state ->
                val user = (state as? AuthState.SignedIn)?.user
                invitationInbox.refreshAccountScope()
                if (user == null) {
                    authRepository.driveAccessOrNull?.setConsentReady(null, false)
                    groupsMutex.withLock {
                        loadedAccountUid = null
                        _groups.value = emptyList()
                        _groupOrderIds.value = emptyList()
                    }
                } else {
                    groupsMutex.withLock {
                        if (loadedAccountUid != user.uid) {
                            loadedAccountUid = user.uid
                            loadSavedOrderForAccount(user.uid)
                            loadCachedGroupsForAccount(user.uid)
                        }
                    }
                    if (isDriveConsentReadyForInvites(user.uid)) {
                        invitationInbox.processPending()
                    }
                }
            }
        }
        authRepository.driveAccessOrNull?.let { access ->
            scope.launch {
                access.consentedUid.collect { readyUid ->
                    if (readyUid != null &&
                        readyUid == authRepository.currentUidOrNull() &&
                        !authRepository.isDemoSession()
                    ) {
                        invitationInbox.processPending()
                    }
                }
            }
        }
    }

    private fun useFirebase(): Boolean =
        authRepository.isFirebaseAvailable && !authRepository.isDemoSession()

    /** Replaces the Firestore shared-membership query; tests use it to fail or delay the fetch. */
    @Volatile
    internal var sharedGroupsFetcherOverride: (suspend (uid: String) -> List<FlashGroup>)? = null

    /**
     * Reads the server-confirmed owner and invite epoch of a shared group owned by the caller, or
     * `null` when the caller has no server document for [groupId]. Uses an owner-filtered query so
     * a missing or already-deleted document returns an empty snapshot instead of `PERMISSION_DENIED`.
     */
    @Volatile
    internal var serverGroupOwnerLookup: suspend (groupId: String) -> ServerGroupOwner? = { groupId ->
        val uid = authRepository.currentUidOrNull()
            ?: throw CloudSyncError.AccountUnavailable()
        val snap = FirebaseFirestore.getInstance()
            .collection(CloudSchema.COLLECTION_GROUPS)
            .whereEqualTo("ownerUid", uid)
            .whereEqualTo(FieldPath.documentId(), groupId)
            .limit(1)
            .get(Source.SERVER)
            .await()
        val snapshot = snap.documents.firstOrNull()
        if (snapshot != null && snapshot.exists()) {
            ServerGroupOwner(
                ownerUid = snapshot.getString("ownerUid") ?: snapshot.getString(CloudSchema.GroupKey.CREATOR.rawValue),
                inviteEpoch = snapshot.getLong("inviteEpoch") ?: 0L,
            )
        } else {
            null
        }
    }

    /**
     * Checks whether [uid] still has an accepted membership document in [groupId] via the
     * caller-scoped `collectionGroup("members")` query (returns `false` when the group was deleted
     * or the member was already removed). Replaceable in tests.
     */
    @Volatile
    internal var acceptedMembershipExistsLookup: suspend (uid: String, groupId: String) -> Boolean = { uid, groupId ->
        FirebaseFirestore.getInstance()
            .collectionGroup("members")
            .whereEqualTo("uid", uid)
            .whereEqualTo("isAccepted", true)
            .get(Source.SERVER)
            .await()
            .documents
            .any { it.id == uid && it.getString("uid") == uid && it.reference.parent.parent?.id == groupId }
    }

    /**
     * Removes a member from a shared Firestore group inside a transaction. Replaceable in tests.
     */
    @Volatile
    internal var sharedMembershipRemover: suspend (
        groupId: String,
        actorUid: String,
        memberUid: String,
        inviteToken: String?,
    ) -> List<GroupMember> = { groupId, actorUid, memberUid, inviteToken ->
        removeSharedMembershipInFirestore(groupId, actorUid, memberUid, inviteToken)
    }

    /**
     * Commits one Firestore batch of group writes. Replaceable so tests can record the exact batch each
     * repository call site sends.
     */
    @Volatile
    internal var groupBatchCommitter: suspend (writes: List<GroupWrite>) -> Unit = { writes ->
        GroupFirestoreWrites.apply(FirebaseFirestore.getInstance(), writes).commit().await()
    }

    /** Resolves the owner's Drive delivery address for the shared group document. Replaceable in tests. */
    @Volatile
    internal var ownerDriveEmailLookup: (ownerUid: String) -> String? = { authRepository.driveAccess.readerEmail(it) }

    /**
     * Reads `invites/{token}` from the server, or `null` when it is gone (for example after another
     * owner device rotated or removed it). Replaceable so tests can model missing or foreign invites.
     */
    @Volatile
    internal var serverInviteLookup: suspend (token: String) -> ServerInvite? = { token ->
        val invite = FirebaseFirestore.getInstance()
            .collection(CloudSchema.COLLECTION_INVITES)
            .document(token)
            .get(Source.SERVER)
            .await()
        if (invite.exists()) {
            ServerInvite(
                revoked = invite.get("revoked") as? Boolean,
                groupId = invite.get("groupId") as? String,
                groupName = invite.get("groupName") as? String,
                ownerUid = invite.get("ownerUid") as? String,
                expiresAtEpochMs = (invite.get("expiresAtEpochMs") as? Number)?.toLong(),
                createdAtEpochMs = invite.getTimestamp("createdAt")?.toDate()?.time,
                lifetimeMs = invite.getLong("lifetimeMs"),
                legacyExpiresAtTimestampMs = invite.getTimestamp("expiresAt")?.toDate()?.time,
                inviteEpoch = (invite.get("inviteEpoch") as? Number)?.toLong(),
            )
        } else {
            null
        }
    }

    /** Commits a new invitation batch. Replaceable so tests can check which superseded tokens it deletes. */
    @Volatile
    internal var inviteIssuer: suspend (group: FlashGroup, inviteToken: String, invalidateTokens: List<String>) -> Unit =
        { group, inviteToken, invalidateTokens -> issueInviteInFirestore(group, inviteToken, invalidateTokens) }

    /**
     * Superseded tokens that can be tombstoned in the invite batch. The update rule requires the
     * invite to exist, belong to this owner, and not already be revoked; otherwise the batch fails.
     */
    private suspend fun deletableSupersededInvites(
        uid: String,
        previousToken: String?,
        newToken: String,
        knownPrevious: ServerInvite? = null,
        previousKnown: Boolean = false,
    ): List<String> {
        val token = previousToken?.takeIf { it != newToken } ?: return emptyList()
        val invite = if (previousKnown) knownPrevious else serverInviteLookup(token)
        return if (invite != null && invite.ownerUid == uid && invite.revoked != true) listOf(token) else emptyList()
    }

    /** Looks up a displayable group name for an incoming invite confirmation dialog. */
    suspend fun previewInviteGroupName(inviteUrl: String): String? = withContext(ioDispatcher) {
        val token = InviteLinkParser.parseInviteToken(inviteUrl) ?: return@withContext null
        if (!useFirebase()) {
            return@withContext localInviteRegistry[token]?.name?.trim()?.takeIf { it.isNotEmpty() }
        }
        runCatching {
            val invite = serverInviteLookup(token) ?: return@runCatching null
            if (invite.revoked == true) return@runCatching null
            invite.groupName?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Synchronously hydrates persisted groups for [uid] from DataStore if the in-memory cache has
     * not yet loaded (for example during a cold-start FCM push wakeup).
     */
    suspend fun ensureCachedGroupsLoaded(uid: String): List<FlashGroup> = withContext(ioDispatcher) {
        // Never hydrate or hand out another account's cache to a late caller.
        if (authRepository.currentUidOrNull() != uid) return@withContext emptyList()
        groupsMutex.withLock {
            if (loadedAccountUid != uid) {
                loadedAccountUid = uid
                loadSavedOrderForAccount(uid)
                loadCachedGroupsForAccount(uid)
            }
            _groups.value
        }
    }

    private suspend fun <T> serializeAccount(uid: String, block: suspend () -> T): T =
        operationLocks.withLock(uid) {
            if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
            block()
        }

    private suspend fun currentGroups(uid: String): List<FlashGroup> = ensureCachedGroupsLoaded(uid)

    override suspend fun fetchAllGroups(): Result<List<FlashGroup>> =
        fetchAllGroups(requireAuthoritative = false)

    suspend fun fetchAllGroups(requireAuthoritative: Boolean): Result<List<FlashGroup>> = withContext(ioDispatcher) {
        runCatching {
            authRepository.awaitSessionRestored()
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                loadSavedOrderForAccount(uid)

                val fetched: List<FlashGroup> = if (useFirebase()) {
                    fetchPersonalGroups(uid, requireAuthoritative = requireAuthoritative)
                } else {
                    readPersistedGroups(uid)
                }

                val deduplicated = deduplicatedSortedGroups(fetched)
                persistLocalGroups(uid, deduplicated)
                deduplicated
            }
        }
    }

    override suspend fun createGroup(
        name: String,
        iconSpec: GroupIconSpec,
        iconPngBytes: ByteArray?,
    ): Result<FlashGroup> = withContext(ioDispatcher) {
        runCatching {
            val user = authRepository.currentUserOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(user.uid) {
                val title = GroupName.usable(name)
                    ?: throw CloudSyncError.ValidationError("Group name must contain 1 to 120 characters.")
                if (iconPngBytes != null && iconPngBytes.size > PrivateGroupFile.MAX_ICON_BYTES) {
                    throw CloudSyncError.ValidationError("Group image must be no larger than 512 KB.")
                }

                val now = clockMs()
                val groupId = newOwnedGroupId()
                val renderedPng = iconPngBytes ?: GroupIconCodec.renderGroupIconPng(iconSpec)
                val iconUrl = saveGroupIcon(groupId = groupId, pngBytes = renderedPng)

                val ownerMember = GroupMember(
                    uid = user.uid,
                    displayName = normalizedMemberDisplayName(user.displayName),
                    avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(user.avatarUrl),
                    isOwner = true,
                    isAccepted = true,
                )

                val created = FlashGroup(
                    id = groupId,
                    name = title,
                    ownerUid = user.uid,
                    isOwned = true,
                    isReadOnly = false,
                    iconUrl = iconUrl,
                    iconSpec = iconSpec,
                    members = listOf(ownerMember),
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now,
                )

                if (useFirebase()) savePersonalGroup(created)
                val updatedList = deduplicatedSortedGroups(currentGroups(user.uid) + created)
                persistLocalGroups(user.uid, updatedList)
                created
            }
        }
    }

    override suspend fun updateGroup(
        groupId: String,
        name: String,
        iconSpec: GroupIconSpec,
        iconPngBytes: ByteArray?,
    ): Result<FlashGroup> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                val title = GroupName.usable(name)
                    ?: throw CloudSyncError.ValidationError("Group name must contain 1 to 120 characters.")
                if (iconPngBytes != null && iconPngBytes.size > PrivateGroupFile.MAX_ICON_BYTES) {
                    throw CloudSyncError.ValidationError("Group image must be no larger than 512 KB.")
                }

                val currentList = currentGroups(uid)
                val existing = currentList.firstOrNull { it.id == groupId }
                    ?: throw CloudSyncError.NotFound("Group $groupId not found.")
                if (!existing.isOwned && existing.ownerUid != uid) {
                    throw CloudSyncError.PermissionDenied("Only the group owner can edit this group.")
                }

                // Preserve existing icon asset when iconPngBytes is null and spec hasn't changed.
                val newPngBytes: ByteArray? = when {
                    iconPngBytes != null -> iconPngBytes
                    iconSpec != existing.iconSpec && iconSpec.mark !is GroupIconMark.CustomPhoto ->
                        GroupIconCodec.renderGroupIconPng(iconSpec)
                    else -> null
                }
                val updatedIconUrl = if (newPngBytes != null) {
                    saveGroupIcon(groupId = groupId, pngBytes = newPngBytes)
                } else {
                    existing.iconUrl
                }

                val now = clockMs()
                val nextUpdatedAt = if (newPngBytes != null) {
                    maxOf(now, existing.updatedAtEpochMs + 1L)
                } else {
                    maxOf(now, existing.updatedAtEpochMs)
                }
                var updated = existing.copy(
                    name = title,
                    iconSpec = iconSpec,
                    iconUrl = updatedIconUrl,
                    isReadOnly = false,
                    updatedAtEpochMs = nextUpdatedAt,
                )

                if (useFirebase()) {
                    // A rename or icon edit must never rewrite (and so revive or re-date) the invitation.
                    val locallyShared = updated.hasCloudDocument ||
                        updated.shareUrl != null ||
                        updated.members.any { it.uid != updated.ownerUid }
                    val serverOwner = lookupOwnedServerGroup(groupId = updated.id, uid = uid, locallyShared = locallyShared)
                    if (serverOwner != null) {
                        if (serverOwner.ownerUid != uid) {
                            throw CloudSyncError.PermissionDenied("Only the current cloud group owner can edit this group.")
                        }
                        updated = updated.copy(hasCloudDocument = true)
                        saveGroupMetadataToFirestore(updated)
                    } else if (updated.hasCloudDocument) {
                        updated = updated.copy(hasCloudDocument = false)
                    }
                    savePersonalGroup(updated)
                }
                registerLocalInvite(updated)

                val merged = deduplicatedSortedGroups(
                    currentList.filterNot { it.id == groupId } + updated,
                )
                persistLocalGroups(uid, merged)
                updated
            }
        }
    }

    override suspend fun deleteGroup(groupId: String): Result<Unit> = withContext(ioDispatcher + NonCancellable) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                val currentList = currentGroups(uid)
                val existing = currentList.firstOrNull { it.id == groupId }
                    ?: throw CloudSyncError.NotFound("Group $groupId not found.")
                if (!existing.isOwned && existing.ownerUid != uid) {
                    throw CloudSyncError.PermissionDenied("Only the group owner can delete this group.")
                }

                if (useFirebase()) {
                    // Always ask the server: removing the last joined member clears the share link
                    // but leaves groups/{id}, and only deleting it fires the onGroupDeleted cleanup.
                    val locallyShared = existing.hasCloudDocument ||
                        existing.shareUrl != null ||
                        existing.members.any { it.uid != existing.ownerUid }
                    val serverOwner = lookupOwnedServerGroup(groupId = groupId, uid = uid, locallyShared = locallyShared)
                    if (serverOwner != null && serverOwner.ownerUid != uid) {
                        throw CloudSyncError.PermissionDenied("Only the current cloud group owner can delete this group.")
                    }
                    val serverRecordExists = serverOwner != null
                    // Tombstone only a live, unrevoked invite this owner holds; revoking a missing,
                    // foreign, or already-revoked token would fail the batch.
                    val liveInvite = InviteLinkParser.parseInviteToken(existing.shareUrl)?.takeIf { token ->
                        val invite = serverInviteLookup(token)
                        invite != null && invite.ownerUid == uid && invite.revoked != true
                    }
                    // One atomic batch: revoke live invite + create deletedGroups/{groupId} tombstone +
                    // delete groups/{groupId}. Member rows, proofs, messages, envelopes and receipts are
                    // removed by the retried onGroupDeleted trigger.
                    val writes = GroupFirestoreWrites.ownedGroupDeletion(
                        groupId = groupId,
                        ownerUid = uid,
                        liveInviteToken = liveInvite,
                        groupExists = serverRecordExists,
                        nowEpochMs = clockMs(),
                    )
                    if (writes.isNotEmpty()) groupBatchCommitter(writes)
                }

                if (useFirebase()) authRepository.drive.remove(uid, "group-$groupId")
                var localIconError: Throwable? = null
                val iconFile = File(MediaStoragePaths.groupIconsDirectory(rootDir), "$groupId.png")
                if (iconFile.exists() && !iconFile.delete()) {
                    localIconError = IOException("Unable to delete the local group icon.")
                }
                InviteLinkParser.parseInviteToken(existing.shareUrl)?.let { localInviteRegistry.remove(it) }
                val remaining = currentList.filterNot { it.id == groupId }
                persistLocalGroups(uid, remaining)
                // Always close cross-platform phone memberships and revoke links once remote deletion commits (F046).
                onGroupDeleted?.invoke(uid, groupId)
                localIconError?.let { throw it }
                Unit
            }
        }
    }

    override suspend fun leaveGroup(groupId: String): Result<Unit> = withContext(ioDispatcher + NonCancellable) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                val currentList = currentGroups(uid)
                val existing = currentList.firstOrNull { it.id == groupId }
                    ?: throw CloudSyncError.NotFound("Group $groupId not found.")
                if (existing.isOwned || existing.ownerUid == uid) {
                    throw CloudSyncError.PermissionDenied("Group owners must delete the group instead of leaving.")
                }

                var markerFailure: Throwable? = null
                if (useFirebase()) {
                    try {
                        sharedMembershipRemover(groupId, uid, uid, null)
                    } catch (error: FirebaseFirestoreException) {
                        // When the owner already deleted the group or removed this member, tx.get(group)
                        // fails with PERMISSION_DENIED. Confirm absence via our own collectionGroup query
                        // and finish cleaning up the Drive marker and local cache idempotently.
                        if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                            !acceptedMembershipExistsLookup(uid, groupId)
                        ) {
                            Unit
                        } else {
                            throw error
                        }
                    }
                    markerFailure = runCatching {
                        authRepository.drive.remove(uid, "joined-$groupId")
                    }.exceptionOrNull()
                }

                val remaining = currentList.filterNot { it.id == groupId }
                persistLocalGroups(uid, remaining)
                markerFailure?.let { throw it }
                Unit
            }
        }
    }

    override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = withContext(ioDispatcher + NonCancellable) {
        runCatching {
            val uid = authRepository.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                val current = currentGroups(uid)
                val group = current.firstOrNull { it.id == groupId }
                    ?: throw CloudSyncError.NotFound("Group not found.")
                if (!group.isOwned || group.ownerUid != uid || memberUid == uid) {
                    throw CloudSyncError.PermissionDenied("Only the owner can remove other members.")
                }
                if (group.members.none { it.uid == memberUid && !it.isOwner }) {
                    throw CloudSyncError.NotFound("This person is no longer in the group.")
                }
                val shared = useFirebase()
                val oldToken = InviteLinkParser.parseInviteToken(group.shareUrl)
                val remaining = if (shared) {
                    sharedMembershipRemover(groupId, uid, memberUid, oldToken)
                } else {
                    group.members.filterNot { it.uid == memberUid }
                }
                oldToken?.let(localInviteRegistry::remove)

                if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
                val latest = currentGroups(uid).firstOrNull { it.id == groupId && it.ownerUid == uid }
                    ?: throw CloudSyncError.NotFound("Group not found.")
                val updated = latest.copy(
                    members = remaining,
                    shareUrl = null,
                    hasCloudDocument = if (shared) true else latest.hasCloudDocument,
                    hasActiveInvite = if (shared) false else latest.hasActiveInvite,
                    updatedAtEpochMs = clockMs(),
                )
                if (shared) savePersonalGroup(updated)
                persistLocalGroups(uid, current.map { if (it.id == groupId) updated else it })
            }
        }
    }

    // Leaving and owner removal both update the membership document and the live roster
    // in one transaction, preserving untouched raw server maps for remaining members, verifying
    // candidate invites via tx.get before one-way revocation, and advancing inviteEpoch on eviction.
    private suspend fun removeSharedMembershipInFirestore(
        groupId: String,
        actorUid: String,
        memberUid: String,
        inviteToken: String? = null,
    ): List<GroupMember> {
        require(CloudSchema.isUsableMemberUid(memberUid))
        val db = FirebaseFirestore.getInstance()
        val ref = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
        val membership = ref.collection("members").document(memberUid)
        val proofRef = membership.collection("inviteProof").document("current")
        val invitesCollection = db.collection(CloudSchema.COLLECTION_INVITES)
        return db.runTransaction { tx ->
            // 1. All reads MUST occur before any transaction writes.
            val snapshot = tx.get(ref)
            val owner = snapshot.getString("ownerUid") ?: throw CloudSyncError.NotFound("Group not found.")
            if (memberUid == owner || (actorUid != memberUid && actorUid != owner)) {
                throw CloudSyncError.PermissionDenied("You can't remove this member.")
            }
            val isOwnerRemoval = actorUid == owner
            val fresh = parseGroupSnapshot(snapshot, actorUid)
                ?: throw CloudSyncError.NotFound("Group not found.")
            val membershipSnap = tx.get(membership)
            val proofSnap = if (membershipSnap.exists()) tx.get(proofRef) else null

            val proofToken = proofSnap?.takeIf { it.exists() }?.getString("inviteToken")?.takeIf { it.isNotBlank() }
            val candidateTokens = if (isOwnerRemoval) {
                listOfNotNull(inviteToken?.takeIf { it.isNotBlank() }, proofToken).distinct()
            } else {
                emptyList()
            }
            val revocableInviteRefs = candidateTokens.mapNotNull { token ->
                val inviteRef = invitesCollection.document(token)
                val inviteSnap = tx.get(inviteRef)
                if (inviteSnap.exists() &&
                    inviteSnap.getString("ownerUid") == actorUid &&
                    inviteSnap.getBoolean("revoked") != true
                ) {
                    inviteRef
                } else {
                    null
                }
            }

            // 2. Preserve raw server member maps verbatim so removedOneRosterEntry deep-equality holds.
            val rawMembers = (snapshot.get("members") as? List<*>).orEmpty()
            val retainedRawMembers = filterRetainedRawMemberMaps(rawMembers, memberUid)
            val remaining = fresh.members.filterNot { it.uid == memberUid }
            val now = clockMs()
            val existingInviteEpoch = snapshot.getLong("inviteEpoch") ?: 0L

            // 3. Perform all transaction writes atomically.
            if (membershipSnap.exists()) {
                tx.delete(proofRef)
                tx.delete(membership)
            }
            for (inviteRef in revocableInviteRefs) {
                tx.update(inviteRef, GroupFirestoreWrites.inviteRevocationPayload(now))
            }
            tx.update(
                ref,
                buildRemoveMembershipUpdate(
                    memberUid = memberUid,
                    retainedRawMembers = retainedRawMembers,
                    isOwnerRemoval = isOwnerRemoval,
                    existingInviteEpoch = existingInviteEpoch,
                    nowEpochMs = now,
                ),
            )
            remaining
        }.await()
    }

    override suspend fun saveGroupOrder(orderIds: List<String>) {
        withContext(ioDispatcher) {
            val uid = authRepository.currentUidOrNull() ?: return@withContext
            serializeAccount(uid) {
                groupsMutex.withLock {
                    val deduplicated = orderIds.distinct()
                    dataStore.edit { prefs ->
                        prefs[groupOrderKey(uid)] = json.encodeToString(orderSerializer, deduplicated)
                    }
                    loadedAccountUid = uid
                    _groupOrderIds.value = deduplicated
                }
            }
        }
    }

    /**
     * Renames camera tile ids in [uid]'s saved group order (#85 C0123). An id already saved under
     * its new name keeps its place and the old entry is dropped; running it again changes nothing.
     */
    internal suspend fun renameGroupOrderIds(uid: String, renames: Map<String, String>) {
        if (renames.isEmpty()) return
        withContext(ioDispatcher) {
            serializeAccount(uid) {
                groupsMutex.withLock {
                    var renamed: List<String>? = null
                    dataStore.edit { prefs ->
                        val raw = prefs[groupOrderKey(uid)] ?: return@edit
                        val saved = runCatching { json.decodeFromString(orderSerializer, raw) }.getOrNull() ?: return@edit
                        val updated = renameGroupOrder(saved, renames)
                        if (updated != saved) prefs[groupOrderKey(uid)] = json.encodeToString(orderSerializer, updated)
                        renamed = updated
                    }
                    if (loadedAccountUid == uid) renamed?.let { _groupOrderIds.value = it }
                }
            }
        }
    }

    /**
     * Strictly non-mutating share-sheet URL lookup mirroring Apple's `CKContainer.invitationURL(for:)`.
     * Preparing a share sheet must never modify who can access a group.
     */
    fun invitationUrl(groupId: String): Result<String> {
        val group = _groups.value.firstOrNull { it.id == groupId }
            ?: return Result.failure(CloudSyncError.MissingShareReference())
        if (!group.isOwned) {
            return Result.failure(CloudSyncError.MissingShareReference())
        }
        if (group.isReadOnly) {
            return Result.failure(CloudSyncError.MissingShareUrl())
        }
        if (group.hasActiveInvite == false) return Result.failure(CloudSyncError.MissingShareUrl())
        val valid = InviteLinkParser.canonicalizeInviteUrl(group.shareUrl)
            ?: return Result.failure(CloudSyncError.MissingShareUrl())
        return Result.success(valid)
    }

    /**
     * Creates (or rotates when [rotate] is true) a verified App Link invitation for an owned group
     * directly in Firestore `invites/{token}` (with local fallback when offline/unconfigured).
     */
    suspend fun createInvite(groupId: String, rotate: Boolean = false): Result<String> {
        if (!rotate) return ensureShareUrl(groupId)
        return withContext(ioDispatcher) {
            runCatching {
                val uid = authRepository.currentUidOrNull()
                    ?: throw CloudSyncError.AccountUnavailable()
                serializeAccount(uid) {
                    val currentList = currentGroups(uid)
                    val existing = currentList.firstOrNull { it.id == groupId }
                        ?: throw CloudSyncError.MissingShareReference()
                    if (!existing.isOwned && existing.ownerUid != uid) {
                        throw CloudSyncError.PermissionDenied("Only the group owner can rotate group invites.")
                    }

                    val previousToken = InviteLinkParser.parseInviteToken(existing.shareUrl)
                    val newToken = generateSecureInviteToken()
                    val newUrl = InviteLinkParser.buildInviteUrl(newToken)
                    val rotated = existing.copy(
                        isReadOnly = false,
                        shareUrl = newUrl,
                        hasCloudDocument = if (useFirebase()) true else existing.hasCloudDocument,
                        hasActiveInvite = true,
                        updatedAtEpochMs = clockMs(),
                    )

                    if (useFirebase()) {
                        inviteIssuer(rotated, newToken, deletableSupersededInvites(uid, previousToken, newToken))
                        savePersonalGroup(rotated)
                    }
                    previousToken?.let(localInviteRegistry::remove)
                    registerLocalInvite(rotated)

                    val merged = deduplicatedSortedGroups(
                        currentList.filterNot { it.id == groupId } + rotated,
                    )
                    persistLocalGroups(uid, merged)
                    newUrl
                }
            }
        }
    }

    /**
     * Resolves (and for owners, upgrades to read-write / generates if missing) the verified
     * App Link share URL for Tap-to-Pair and group sharing (`CKContainer.ensureShareURL`).
     * Persists directly to Firestore `groups/{groupId}` and `invites/{token}` when Firebase
     * is configured, with local fallback when offline or unconfigured.
     */
    override suspend fun ensureShareUrl(groupId: String): Result<String> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                val currentList = currentGroups(uid)
                val existing = currentList.firstOrNull { it.id == groupId }
                    ?: throw CloudSyncError.MissingShareReference()
                val firebase = useFirebase()
                val existingCanonical = InviteLinkParser.canonicalizeInviteUrl(existing.shareUrl)
                val previousToken = InviteLinkParser.parseInviteToken(existingCanonical)
                var previousInvite: ServerInvite? = null
                var previousInviteRead = false

                if (existingCanonical != null && previousToken != null && existing.hasActiveInvite != false &&
                    (!existing.isOwned || !existing.isReadOnly)
                ) {
                    val fresh = if (!firebase) {
                        true
                    } else {
                        val invite = serverInviteLookup(previousToken)
                        previousInvite = invite
                        previousInviteRead = true
                        InviteFreshness.isUsable(
                            exists = invite != null,
                            revoked = invite?.revoked,
                            groupId = invite?.groupId,
                            ownerUid = invite?.ownerUid,
                            expiresAtEpochMs = invite?.expiresAtEpochMs,
                            expectedGroupId = existing.id,
                            expectedOwnerUid = existing.ownerUid,
                            nowEpochMs = clockMs(),
                            createdAtEpochMs = invite?.createdAtEpochMs,
                            lifetimeMs = invite?.lifetimeMs,
                            legacyExpiresAtTimestampMs = invite?.legacyExpiresAtTimestampMs,
                        )
                    }
                    if (fresh) {
                        registerLocalInvite(existing.copy(shareUrl = existingCanonical))
                        return@serializeAccount existingCanonical
                    }
                    localInviteRegistry.remove(previousToken)
                }

                if (!existing.isOwned && existing.ownerUid != uid) {
                    throw CloudSyncError.MissingShareUrl()
                }

                // Firestore invitations cannot be rewritten (rules allow only one-way revocation), so a
                // read-only upgrade issues a new server-clock invite there and supersedes the old one.
                val finalToken = if (!firebase && existingCanonical != null && previousToken != null && existing.isReadOnly) {
                    previousToken
                } else {
                    generateSecureInviteToken()
                }
                val finalUrl = InviteLinkParser.buildInviteUrl(finalToken)
                val upgraded = existing.copy(
                    isReadOnly = false,
                    shareUrl = finalUrl,
                    hasCloudDocument = if (firebase) true else existing.hasCloudDocument,
                    hasActiveInvite = true,
                    updatedAtEpochMs = clockMs(),
                )

                if (firebase) {
                    inviteIssuer(
                        upgraded,
                        finalToken,
                        deletableSupersededInvites(uid, previousToken, finalToken, previousInvite, previousInviteRead),
                    )
                    savePersonalGroup(upgraded)
                }
                previousToken?.takeIf { it != finalToken }?.let(localInviteRegistry::remove)
                registerLocalInvite(upgraded)

                val merged = deduplicatedSortedGroups(
                    currentList.filterNot { it.id == groupId } + upgraded,
                )
                persistLocalGroups(uid, merged)
                finalUrl
            }
        }
    }

    override suspend fun generateInviteUrl(groupId: String): Result<String> =
        ensureShareUrl(groupId)

    override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> {
        if (authRepository.currentUidOrNull() != null && authRepository.isDemoSession()) {
            return Result.failure(CloudSyncError.PermissionDenied("Demo accounts can’t join groups."))
        }
        return acceptInvitationWithOutcome(inviteUrl).map { it.group }
    }

    override suspend fun acceptTapToPairInvite(inviteUrl: String): Result<FlashGroup> =
        acceptInvitation(inviteUrl)

    override suspend fun enqueuePendingInvite(inviteUrl: String) {
        invitationInbox.enqueue(inviteUrl)
        if (authRepository.currentUidOrNull() != null) {
            invitationInbox.processPending()
        }
    }

    override suspend fun processPendingInvites(): Int = invitationInbox.processPending()

    /**
     * Registers a group in the local/offline invite registry so Tap-to-Pair and App Link
     * acceptance tests & demos work cleanly without a live Firestore project.
     */
    fun registerLocalInvite(group: FlashGroup) {
        val token = InviteLinkParser.parseInviteToken(group.shareUrl) ?: return
        localInviteRegistry[token] = group
    }

    /**
     * Adds or updates a member in a locally stored group (for demo/offline & multi-user tests).
     */
    suspend fun addLocalMemberForTesting(groupId: String, member: GroupMember): FlashGroup? =
        withContext(ioDispatcher) {
            val uid = authRepository.currentUidOrNull() ?: return@withContext null
            serializeAccount(uid) {
                val currentList = currentGroups(uid)
                val target = currentList.firstOrNull { it.id == groupId } ?: return@serializeAccount null
                require(CloudSchema.isUsableMemberUid(member.uid))
                val members = target.members.filterNot { it.uid == member.uid } + member
                val updated = target.copy(members = members, updatedAtEpochMs = clockMs())
                val merged = deduplicatedSortedGroups(currentList.filterNot { it.id == groupId } + updated)
                persistLocalGroups(uid, merged)
                registerLocalInvite(updated)
                updated
            }
        }

    internal suspend fun acceptInvitationWithOutcome(inviteUrl: String): Result<GroupInvitationOutcome> =
        withContext(ioDispatcher) {
            runCatching {
                val user = authRepository.currentUserOrNull()
                    ?: throw CloudSyncError.AccountUnavailable()
                serializeAccount(user.uid) {
                    val token = InviteLinkParser.parseInviteToken(inviteUrl)
                        ?: throw CloudSyncError.InviteInvalid()
                    val canonicalUrl = InviteLinkParser.buildInviteUrl(token)

                    val currentList = currentGroups(user.uid)
                    val firebase = useFirebase()
                    val existingLocal = currentList.firstOrNull {
                        InviteLinkParser.parseInviteToken(it.shareUrl) == token
                    }
                    if (!firebase && existingLocal != null &&
                        existingLocal.members.any { it.uid == user.uid && (it.isAccepted || it.isOwner) }
                    ) {
                        return@serializeAccount GroupInvitationOutcome.AlreadyMember(existingLocal)
                    }

                    val outcome: GroupInvitationOutcome = if (firebase) {
                        acceptInviteViaCloud(token = token, canonicalUrl = canonicalUrl, user = user)
                    } else {
                        acceptInviteLocally(token = token, canonicalUrl = canonicalUrl, user = user)
                    }

                    val updatedGroups = deduplicatedSortedGroups(
                        currentList.filterNot { it.id == outcome.group.id } + outcome.group,
                    )
                    persistLocalGroups(user.uid, updatedGroups)

                    if (outcome is GroupInvitationOutcome.Joined) {
                        runCatching { pkiRepository?.ensureKeysBootstrapped() }
                        runCatching { onGroupJoinedSync?.invoke() }
                    }
                    outcome
                }
            }
        }

    private suspend fun acceptInviteViaCloud(
        token: String,
        canonicalUrl: String,
        user: com.joeblau.flashpaper.core.model.FlashUser,
    ): GroupInvitationOutcome {
        val db = FirebaseFirestore.getInstance()
        val inviteRef = db.collection(CloudSchema.COLLECTION_INVITES).document(token)
        val now = clockMs()

        val invite = inviteRef.get(Source.SERVER).await()
        if (!invite.exists() || invite.getBoolean("revoked") == true) throw CloudSyncError.InviteInvalid()
        // Expiry is evaluated by Firestore against the server clock. Device time is not authoritative.
        val id = invite.getString("groupId")?.takeIf(CloudSchema::isValidGroupId)
            ?: throw CloudSyncError.InviteInvalid()
        val allowedRoles = allowedInviteRoles(invite.getString("permission"))
        val ref = db.collection(CloudSchema.COLLECTION_GROUPS).document(id)
        val member = GroupMember(
            uid = user.uid,
            displayName = normalizedMemberDisplayName(user.displayName),
            avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(user.avatarUrl),
            isOwner = false,
            isAccepted = true,
        )
        var previous = try {
            ref.get(Source.SERVER).await().takeIf { it.exists() }
        } catch (error: FirebaseFirestoreException) {
            if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw error
            null
        }
        if (previous != null) {
            val ownerUid = previous.getString("ownerUid") ?: previous.getString(CloudSchema.GroupKey.CREATOR.rawValue)
            val membership = if (ownerUid == user.uid) {
                null
            } else {
                ref.collection("members").document(user.uid).get(Source.SERVER).await()
            }
            when (
                ExistingMembership.decide(
                    uid = user.uid,
                    ownerUid = ownerUid,
                    memberDocExists = membership?.exists() == true,
                    memberDocUid = membership?.getString("uid"),
                    memberDocAccepted = membership?.getBoolean("isAccepted"),
                )
            ) {
                ExistingMembership.Decision.CONFIRMED -> Unit
                ExistingMembership.Decision.JOIN -> previous = null
                ExistingMembership.Decision.INVALID -> throw CloudSyncError.InviteInvalid()
            }
        }
        if (previous == null) {
            val fields = memberToMap(member)
            val driveEmail = authRepository.driveAccess.readerEmail(user.uid)
            for ((index, role) in allowedRoles.withIndex()) {
                try {
                    // The bearer token lives only in the private inviteProof/current document.
                    val writes = GroupFirestoreWrites.join(id, user.uid, fields, role, driveEmail, token, now)
                    GroupFirestoreWrites.apply(db, writes).commit().await()
                    break
                } catch (error: FirebaseFirestoreException) {
                    if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                        index == allowedRoles.lastIndex
                    ) {
                        throw error
                    }
                }
            }
        }
        val group = parseGroupSnapshot(previous ?: ref.get(Source.SERVER).await(), user.uid)
            ?: throw CloudSyncError.InviteInvalid()
        if (previous != null && !ExistingMembership.rosterConfirms(group, user.uid)) {
            throw CloudSyncError.InviteInvalid()
        }
        if (!group.isOwned) {
            try {
                authRepository.drive.put(user.uid, "joined-$id", id.encodeToByteArray())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // Firestore membership already committed; fetchPersonalGroups reconciliation recreates missing markers (F057).
                FirebaseRuntime.safeLogWarn(
                    "CloudGroupRepository",
                    "Deferred Drive joined marker write after invite acceptance: ${error.javaClass.simpleName}",
                )
            }
        }
        if (previous != null) return GroupInvitationOutcome.AlreadyMember(group)
        return GroupInvitationOutcome.Joined(group.copy(shareUrl = group.shareUrl ?: canonicalUrl))
    }

    private fun acceptInviteLocally(
        token: String,
        canonicalUrl: String,
        user: com.joeblau.flashpaper.core.model.FlashUser,
    ): GroupInvitationOutcome {
        val registered = localInviteRegistry[token]
            ?: throw CloudSyncError.InviteInvalid()
        val alreadyMember = registered.ownerUid == user.uid ||
            registered.members.any { it.uid == user.uid && (it.isAccepted || it.isOwner) }
        if (alreadyMember) {
            val normalized = registered.copy(isOwned = registered.ownerUid == user.uid)
            return GroupInvitationOutcome.AlreadyMember(normalized)
        }

        val newMember = GroupMember(
            uid = user.uid,
            displayName = normalizedMemberDisplayName(user.displayName),
            avatarUrl = user.avatarUrl?.trim()?.takeIf { it.isNotEmpty() },
            isOwner = false,
            isAccepted = true,
        )
        val joined = registered.copy(
            isOwned = false,
            isReadOnly = false,
            shareUrl = registered.shareUrl ?: canonicalUrl,
            members = registered.members.filterNot { it.uid == user.uid } + newMember,
            updatedAtEpochMs = clockMs(),
        )
        localInviteRegistry[token] = joined
        return GroupInvitationOutcome.Joined(joined)
    }

    private suspend fun saveGroupIcon(groupId: String, pngBytes: ByteArray): String {
        val iconsDir = MediaStoragePaths.groupIconsDirectory(rootDir).apply { mkdirs() }
        val localFile = File(iconsDir, "$groupId.png")
        MediaStoragePaths.writeAtomically(localFile, pngBytes)

        return localFile.toURI().toString()
    }

    private suspend fun savePersonalGroup(group: FlashGroup) {
        check(group.isOwned && group.ownerUid == authRepository.currentUidOrNull())
        val icon = File(MediaStoragePaths.groupIconsDirectory(rootDir), "${group.id}.png")
        val data = PrivateGroupFile.encode(group, icon.takeIf(File::isFile)?.readBytes())
        authRepository.drive.put(group.ownerUid, "group-${group.id}", data)
    }

    internal suspend fun loadGroupsForAccountDeletion(uid: String): List<FlashGroup> = withContext(ioDispatcher) {
        // Same per-account lock as fetchAllGroups and every write, so a concurrent create or
        // join is never overwritten by this snapshot.
        serializeAccount(uid) {
            val fetched = if (useFirebase()) {
                fetchPersonalGroups(uid, requireAuthoritative = true)
            } else {
                readPersistedGroups(uid)
            }
            groupsMutex.withLock {
                if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
                loadedAccountUid = uid
                _groups.value = deduplicatedSortedGroups(fetched)
            }
            fetched
        }
    }

    private suspend fun fetchPersonalGroups(
        uid: String,
        requireAuthoritative: Boolean = false,
    ): List<FlashGroup> = coroutineScope {
        val drive = authRepository.drive
        val index = drive.groupIndex(uid)
        val personalEntries = index.filter { it.name.startsWith("$uid-group-") }
        val joinedMarkers = index.mapNotNull { entry ->
            entry.name.takeIf { it.startsWith("$uid-joined-") }?.removePrefix("$uid-joined-")
        }.toSet()
        val cached = readPersistedGroups(uid)
        val cachedById = cached.associateBy { it.id }

        val personalDeferred = async {
            personalEntries.map { entry ->
                async {
                    try {
                        val archive = PrivateGroupFile.decode(
                            uid,
                            drive.download(uid, entry.id, PrivateGroupFile.MAX_ARCHIVE_BYTES.toLong()),
                        )
                        val group = archive.group
                        require(entry.name == "$uid-group-${group.id}")
                        val decodedIcon = archive.icon?.let { Base64.getDecoder().decode(it) }
                        val iconFile = File(MediaStoragePaths.groupIconsDirectory(rootDir), "${group.id}.png")
                        val iconBytesChanged = decodedIcon != null && (
                            !iconFile.isFile || !runCatching { iconFile.readBytes().contentEquals(decodedIcon) }.getOrDefault(false)
                            )
                        val uri = decodedIcon?.let { saveGroupIcon(group.id, it) }
                        val previousUpdatedAt = cachedById[group.id]?.updatedAtEpochMs ?: 0L
                        val effectiveUpdatedAt = if (iconBytesChanged) {
                            maxOf(group.updatedAtEpochMs, previousUpdatedAt + 1L)
                        } else {
                            group.updatedAtEpochMs
                        }
                        PersonalEntryLoad.Loaded(group.copy(iconUrl = uri, updatedAtEpochMs = effectiveUpdatedAt))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: DriveFileNotFoundException) {
                        // File was concurrently deleted on another device; skip cleanly (F150).
                        PersonalEntryLoad.Deleted
                    } catch (error: SerializationException) {
                        FirebaseRuntime.safeLogWarn(
                            "CloudGroupRepository",
                            "Skipping unreadable personal group archive: ${error.javaClass.simpleName}",
                        )
                        PersonalEntryLoad.Corrupt
                    } catch (error: IllegalArgumentException) {
                        FirebaseRuntime.safeLogWarn(
                            "CloudGroupRepository",
                            "Skipping malformed personal group archive: ${error.javaClass.simpleName}",
                        )
                        PersonalEntryLoad.Corrupt
                    }
                }
            }.awaitAll()
        }
        val sharedDeferred = async {
            try {
                true to (sharedGroupsFetcherOverride?.invoke(uid) ?: fetchGroupsFromFirestore(uid))
            } catch (error: FirebaseFirestoreException) {
                if (requireAuthoritative || error.code != FirebaseFirestoreException.Code.UNAVAILABLE) throw error
                false to cached.filter {
                    !it.isOwned || it.hasCloudDocument || !it.shareUrl.isNullOrBlank() || it.members.any { m -> m.uid != it.ownerUid }
                }
            }
        }

        val personalResults = personalDeferred.await()
        val personal = personalResults.mapNotNull { (it as? PersonalEntryLoad.Loaded)?.group }
        val personalInventoryComplete = personalResults.none { it is PersonalEntryLoad.Corrupt }
        val (authoritative, shared) = sharedDeferred.await()
        check(uid == authRepository.currentUidOrNull())
        val reconciliation = reconcilePersonalGroups(
            personalGroups = personal,
            cloudGroups = shared,
            joinedMarkerIds = joinedMarkers,
            currentUid = uid,
            authoritativeCloudMembership = authoritative,
        )
        if (authoritative) {
            reconciliation.personalGroupsToSave.forEach { savePersonalGroup(it) }
            reconciliation.joinedMarkersToRemove.forEach { drive.remove(uid, "joined-$it") }
            reconciliation.joinedMarkersToAdd.forEach { drive.put(uid, "joined-$it", it.encodeToByteArray()) }
            if (personalInventoryComplete && uid == authRepository.currentUidOrNull()) {
                // Reconcile orphaned cross-platform phone memberships/links against authoritative owned groups (F046).
                val presentOwnedIds = reconciliation.groups
                    .filter { it.isOwned && it.ownerUid == uid }
                    .mapTo(HashSet()) { it.id }
                onAuthoritativeOwnedGroups?.invoke(uid, presentOwnedIds)
            }
        }
        refreshDenormalizedGroupMembers(reconciliation.groups)
    }

    private suspend fun fetchGroupsFromFirestore(uid: String): List<FlashGroup> = coroutineScope {
        val db = FirebaseFirestore.getInstance()
        val groups = db.collection(CloudSchema.COLLECTION_GROUPS)
        val ownedDeferred = async {
            groups.whereEqualTo("ownerUid", uid).get(Source.SERVER).await().documents
                .mapNotNull { parseGroupSnapshot(it, uid) }
        }
        val membershipDeferred = async {
            db.collectionGroup("members")
                .whereEqualTo("uid", uid)
                .whereEqualTo("isAccepted", true)
                .get(Source.SERVER)
                .await()
                .documents
                .filter { it.id == uid && it.getString("uid") == uid }
        }
        val owned = ownedDeferred.await()
        val ownedIds = owned.mapTo(HashSet()) { it.id }
        val joinedDeferreds = membershipDeferred.await().mapNotNull { membership ->
            membership.reference.parent.parent?.takeIf { it.id !in ownedIds }
        }.distinctBy { it.id }.map { groupRef ->
            async {
                try {
                    val snapshot = groupRef.get(Source.SERVER).await()
                    if (snapshot.exists()) parseGroupSnapshot(snapshot, uid) else null
                } catch (error: FirebaseFirestoreException) {
                    if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw error
                    null
                }
            }
        }
        owned + joinedDeferreds.awaitAll().filterNotNull()
    }

    private suspend fun refreshDenormalizedGroupMembers(groups: List<FlashGroup>): List<FlashGroup> {
        // Firestore is opened only when there are members to look up.
        return refreshDenormalizedGroupMembers(groups) { chunk ->
            val users = FirebaseFirestore.getInstance().collection(CloudSchema.COLLECTION_USERS)
            users.whereIn(FieldPath.documentId(), chunk).get(Source.SERVER).await().documents.associate { doc ->
                doc.id to GroupMemberProfile(
                    displayName = doc.getString(CloudSchema.UserAliasKey.NAME.rawValue),
                    avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(
                        doc.getString(CloudSchema.UserAliasKey.AVATAR.rawValue)
                            ?: doc.getString("avatarUrl"),
                    ),
                )
            }
        }
    }

    private suspend fun lookupOwnedServerGroup(
        groupId: String,
        uid: String,
        locallyShared: Boolean,
    ): ServerGroupOwner? = try {
        serverGroupOwnerLookup(groupId)
    } catch (error: FirebaseFirestoreException) {
        // When a custom/legacy lookup returns PERMISSION_DENIED for an unshared local group, treat as absent.
        if (!locallyShared && error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) null
        else throw error
    }

    /** Owner metadata edits update only the 8 rule-allowlisted keys on `groups/{id}`, never `invites/{token}`. */
    private suspend fun saveGroupMetadataToFirestore(group: FlashGroup) {
        groupBatchCommitter(
            GroupFirestoreWrites.metadataEdit(
                group = group,
                groupPayload = groupMetadataUpdatePayload(group),
                groupExists = true,
            ),
        )
    }

    /**
     * Issues a fresh server-clock invitation and tombstones superseded tokens in the same batch.
     * Queries explicit server group existence instead of guessing from local cached state so
     * emptied previously-shared groups use an allowlisted metadata Update and preserve `inviteEpoch`.
     */
    private suspend fun issueInviteInFirestore(group: FlashGroup, inviteToken: String, invalidateTokens: List<String>) {
        val locallyShared = group.hasCloudDocument || group.members.any { it.uid != group.ownerUid }
        val serverOwner = lookupOwnedServerGroup(groupId = group.id, uid = group.ownerUid, locallyShared = locallyShared)
        if (serverOwner != null && serverOwner.ownerUid != group.ownerUid) {
            throw CloudSyncError.PermissionDenied("Only the current cloud group owner can share this group.")
        }
        val groupExists = serverOwner != null
        val payload = if (groupExists) groupMetadataUpdatePayload(group) else groupCreatePayload(group)
        val inviteEpoch = serverOwner?.inviteEpoch ?: 0L
        groupBatchCommitter(
            GroupFirestoreWrites.issueInvite(
                group = group,
                groupPayload = payload,
                inviteToken = inviteToken,
                invalidateTokens = invalidateTokens,
                nowEpochMs = clockMs(),
                groupExists = groupExists,
                inviteEpoch = inviteEpoch,
            ),
        )
    }

    /** Full canonical creation payload matching `firestore.rules` `groups/{groupId}` `allow create`. */
    internal fun groupCreatePayload(group: FlashGroup): Map<String, Any?> {
        require(CloudSchema.isValidGroupId(group.id) && CloudSchema.isUsableMemberUid(group.ownerUid))
        val existingOwner = group.members.firstOrNull { it.uid == group.ownerUid }
        val ownerMember = GroupMember(
            uid = group.ownerUid,
            displayName = normalizedMemberDisplayName(
                existingOwner?.displayName ?: authRepository.currentUserOrNull()?.displayName,
            ),
            avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(
                existingOwner?.avatarUrl ?: authRepository.currentUserOrNull()?.avatarUrl,
            ),
            isOwner = true,
            isAccepted = true,
        )
        return linkedMapOf<String, Any?>(
            "id" to group.id,
            CloudSchema.GroupKey.NAME.rawValue to group.name,
            CloudSchema.GroupKey.CREATOR.rawValue to group.ownerUid,
            "ownerUid" to group.ownerUid,
            CloudSchema.GroupKey.USER_COUNT.rawValue to 1,
            CloudSchema.GroupKey.AVATAR.rawValue to AvatarUrlSecurity.sanitizeRemoteAvatarUrl(group.iconUrl),
            "iconSpecJson" to json.encodeToString(GroupIconSpec.serializer(), group.iconSpec),
            "isReadOnly" to group.isReadOnly,
            "publicPermission" to if (group.isReadOnly) "readOnly" else "readWrite",
            "hasActiveInvite" to (group.hasActiveInvite != false && group.shareUrl != null),
            "inviteEpoch" to 0L,
            // Never expose activeInviteToken or shareUrl inside member-readable group docs.
            "memberUids" to listOf(group.ownerUid),
            "members" to listOf(memberToMap(ownerMember)),
            "createdAtEpochMs" to group.createdAtEpochMs,
            "updatedAtEpochMs" to group.updatedAtEpochMs,
            // Keep the owner's delivery address in this shared group, out of the profile directory.
            "ownerDriveEmail" to ownerDriveEmailLookup(group.ownerUid),
        )
    }

    /**
     * Strict metadata-only update payload containing ONLY the 8 keys allowlisted by `firestore.rules`
     * `groups/{groupId}` metadata `allow update` (never `id`, `creator`, `ownerUid`, `createdAtEpochMs`,
     * `memberUids`, `members`, `userCount`, or `inviteEpoch`).
     */
    internal fun groupMetadataUpdatePayload(group: FlashGroup): Map<String, Any?> {
        require(CloudSchema.isValidGroupId(group.id) && CloudSchema.isUsableMemberUid(group.ownerUid))
        return linkedMapOf<String, Any?>(
            CloudSchema.GroupKey.NAME.rawValue to group.name,
            CloudSchema.GroupKey.AVATAR.rawValue to AvatarUrlSecurity.sanitizeRemoteAvatarUrl(group.iconUrl),
            "iconSpecJson" to json.encodeToString(GroupIconSpec.serializer(), group.iconSpec),
            "isReadOnly" to group.isReadOnly,
            "publicPermission" to if (group.isReadOnly) "readOnly" else "readWrite",
            "ownerDriveEmail" to ownerDriveEmailLookup(group.ownerUid),
            "updatedAtEpochMs" to group.updatedAtEpochMs,
            "hasActiveInvite" to (group.hasActiveInvite != false && group.shareUrl != null),
        )
    }

    private fun parseGroupSnapshot(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        currentUid: String,
    ): FlashGroup? = GroupSnapshotDecoder.decode(doc.id, doc.data.orEmpty(), currentUid)

    internal fun memberToMap(member: GroupMember): Map<String, Any?> = linkedMapOf(
        "uid" to member.uid,
        "displayName" to normalizedMemberDisplayName(member.displayName),
        "avatarUrl" to AvatarUrlSecurity.sanitizeRemoteAvatarUrl(member.avatarUrl),
        "isOwner" to member.isOwner,
        "isAccepted" to member.isAccepted,
    )

    private fun normalizedMemberDisplayName(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.take(Constants.MAX_CLOUD_NAME_LENGTH) ?: "Flashpaper Member"

    private suspend fun loadSavedOrderForAccount(uid: String) {
        val prefs = safeReadPreferences()
        val raw = prefs[groupOrderKey(uid)]
        val parsed = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString(orderSerializer, raw) }.getOrDefault(emptyList())
        }
        _groupOrderIds.value = parsed
    }

    private suspend fun loadCachedGroupsForAccount(uid: String) {
        _groups.value = deduplicatedSortedGroups(readPersistedGroups(uid))
    }

    private suspend fun readPersistedGroups(uid: String): List<FlashGroup> {
        val prefs = safeReadPreferences()
        val raw = prefs[cachedGroupsKey(uid)] ?: return emptyList()
        return decodePersistedGroups(raw, uid)
    }

    private suspend fun persistLocalGroups(uid: String, groups: List<FlashGroup>) {
        groupsMutex.withLock {
            if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
            dataStore.edit { prefs ->
                prefs[cachedGroupsKey(uid)] = json.encodeToString(groupsSerializer, groups)
            }
            if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
            loadedAccountUid = uid
            val changed = _groups.value != groups
            _groups.value = groups
            if (changed) peerPush?.ownedGroupsChanged()
        }
    }

    private suspend fun safeReadPreferences(): Preferences = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .first()

    private fun generateSecureInviteToken(): String {
        val bytes = ByteArray(18)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val GROUP_ORDER_KEY_PREFIX: String = "camera.groupOrder."
        internal val METADATA_UPDATE_ALLOWLIST_KEYS: Set<String> = setOf(
            CloudSchema.GroupKey.NAME.rawValue,
            CloudSchema.GroupKey.AVATAR.rawValue,
            "iconSpecJson",
            "isReadOnly",
            "publicPermission",
            "ownerDriveEmail",
            "updatedAtEpochMs",
            "hasActiveInvite",
        )
        private val persistedGroupsJson = Json { ignoreUnknownKeys = true }
        private val persistedGroupsSerializer = ListSerializer(FlashGroup.serializer())

        /**
         * Filters raw Firestore `members` map entries verbatim, dropping only entries whose `uid`
         * matches [removedUid] so remaining maps preserve exact deep equality for `removedOneRosterEntry`.
         */
        internal fun filterRetainedRawMemberMaps(
            rawMembers: List<*>,
            removedUid: String,
        ): List<Any?> = rawMembers.filterNot { entry ->
            (entry as? Map<*, *>)?.get("uid") == removedUid
        }

        /**
         * Builds the `groups/{groupId}` transaction update map for member leave or owner eviction,
         * matching `firestore.rules` affectedKeys allowlists and atomically incrementing `inviteEpoch`
         * while setting `hasActiveInvite = false` on every owner removal.
         */
        internal fun buildRemoveMembershipUpdate(
            memberUid: String,
            retainedRawMembers: List<Any?>,
            isOwnerRemoval: Boolean,
            existingInviteEpoch: Long,
            nowEpochMs: Long,
        ): Map<String, Any?> = buildMap {
            put("memberUids", FieldValue.arrayRemove(memberUid))
            put("members", retainedRawMembers)
            put(CloudSchema.GroupKey.USER_COUNT.rawValue, retainedRawMembers.size)
            put("rosterChangeUid", memberUid)
            put("updatedAtEpochMs", nowEpochMs)
            if (isOwnerRemoval) {
                put("hasActiveInvite", false)
                put("inviteEpoch", existingInviteEpoch + 1L)
            }
        }

        internal fun decodePersistedGroups(raw: String, currentUid: String): List<FlashGroup> =
            runCatching {
                persistedGroupsJson.decodeFromString(persistedGroupsSerializer, raw)
            }.getOrDefault(emptyList()).mapNotNull {
                GroupSnapshotDecoder.validatedForStorage(it, currentUid, rejectInvalidMembers = false)
            }

        fun groupOrderKeyName(uid: String): String = "$GROUP_ORDER_KEY_PREFIX$uid"

        private fun groupOrderKey(uid: String): Preferences.Key<String> =
            stringPreferencesKey(groupOrderKeyName(uid))

        private fun cachedGroupsKey(uid: String): Preferences.Key<String> =
            stringPreferencesKey("cached_groups.$uid")

        /**
         * 1:1 mirror of Apple's `CKContainer.deduplicatedSortedGroups(_:)`:
         * deduplicates by group ID preferring the newest `updatedAtEpochMs` (`>=`), then sorts
         * by `createdAtEpochMs` ascending with `id` ascending tie-breaker.
         */
        fun deduplicatedSortedGroups(groups: List<FlashGroup>): List<FlashGroup> {
            val unique = LinkedHashMap<String, FlashGroup>(groups.size)
            for (group in groups) {
                val existing = unique[group.id]
                if (existing == null || group.updatedAtEpochMs >= existing.updatedAtEpochMs) {
                    unique[group.id] = group
                }
            }
            return unique.values.sortedWith(
                compareBy<FlashGroup> { it.createdAtEpochMs }.thenBy { it.id },
            )
        }
    }
}

internal data class ServerGroupOwner(
    val ownerUid: String?,
    val inviteEpoch: Long = 0L,
)

/** The fields of a server `invites/{token}` document that freshness and invalidation read. */
internal data class ServerInvite(
    val revoked: Boolean? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val ownerUid: String? = null,
    val expiresAtEpochMs: Long? = null,
    val createdAtEpochMs: Long? = null,
    val lifetimeMs: Long? = null,
    val legacyExpiresAtTimestampMs: Long? = null,
    val inviteEpoch: Long? = null,
)

internal class PerAccountGroupLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withLock(accountUid: String, block: suspend () -> T): T =
        locks.computeIfAbsent(accountUid) { Mutex() }.withLock { block() }
}

internal data class GroupMemberProfile(
    val displayName: String?,
    val avatarUrl: String?,
)

/**
 * Refreshes denormalized member profiles in batches of at most 30 valid, distinct account identifiers.
 * Invalid identifiers are never sent, so one malformed member uid cannot fail the batch for valid members.
 */
internal suspend fun refreshDenormalizedGroupMembers(
    groups: List<FlashGroup>,
    fetchProfiles: suspend (chunk: List<String>) -> Map<String, GroupMemberProfile>,
): List<FlashGroup> {
    val uids = AccountIdentifier.validDistinct(groups.flatMap { group -> group.members.map { it.uid } })
    if (uids.isEmpty()) return groups
    val profiles = mutableMapOf<String, GroupMemberProfile>()
    for (chunk in uids.chunked(30)) {
        runCatching { fetchProfiles(chunk) }.onSuccess { fetched ->
            fetched.forEach { (uid, profile) -> if (uid in chunk) profiles[uid] = profile }
        }
    }
    return groups.map { group ->
        group.copy(members = mergeDenormalizedGroupMembers(group.members, profiles))
    }
}

internal fun mergeDenormalizedGroupMembers(
    members: List<GroupMember>,
    profiles: Map<String, GroupMemberProfile>,
): List<GroupMember> = members.map { member ->
    val profile = profiles[member.uid] ?: return@map member
    member.copy(
        displayName = ProfileName.usable(profile.displayName) ?: member.displayName,
        avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(profile.avatarUrl),
    )
}

internal object InviteFreshness {
    /** Reuse a link only with this much server lifetime left, so modest device clock skew can't hand out a dead link. */
    const val REUSE_MARGIN_MS: Long = 60 * 60 * 1000L

    /**
     * Mirrors `isInviteActiveForGroup` in `firestore.rules`. Server-issued invites expire at the server's
     * `createdAt` plus `lifetimeMs`; the device clock never decides when one was issued. Legacy invites
     * without `createdAt` use their stored expiry. An invite with no expiry at all is not active.
     */
    fun expiryEpochMs(
        serverCreatedAtEpochMs: Long?,
        lifetimeMs: Long?,
        expiresAtEpochMs: Long?,
        legacyExpiresAtTimestampMs: Long?,
    ): Long? = when {
        serverCreatedAtEpochMs != null ->
            if (lifetimeMs == Constants.INVITE_LIFETIME_MS) serverCreatedAtEpochMs + lifetimeMs else null
        expiresAtEpochMs != null && expiresAtEpochMs > 0L -> expiresAtEpochMs
        legacyExpiresAtTimestampMs != null && legacyExpiresAtTimestampMs > 0L -> legacyExpiresAtTimestampMs
        else -> null
    }

    fun isUsable(
        exists: Boolean,
        revoked: Boolean?,
        groupId: String?,
        ownerUid: String?,
        expiresAtEpochMs: Long?,
        expectedGroupId: String,
        expectedOwnerUid: String,
        nowEpochMs: Long,
        createdAtEpochMs: Long? = null,
        lifetimeMs: Long? = null,
        legacyExpiresAtTimestampMs: Long? = null,
    ): Boolean {
        if (!exists || revoked == true || groupId != expectedGroupId || ownerUid != expectedOwnerUid) return false
        val expiry = expiryEpochMs(createdAtEpochMs, lifetimeMs, expiresAtEpochMs, legacyExpiresAtTimestampMs)
            ?: return false
        return expiry - nowEpochMs > REUSE_MARGIN_MS
    }
}

/**
 * Decides whether a readable group means the joiner is already a member. Only an accepted member document
 * for the same uid (or ownership) confirms membership; a missing row means a fresh join, and any other
 * row (unaccepted, or for another uid) invalidates the invitation instead of reporting `AlreadyMember`.
 */
internal object ExistingMembership {
    enum class Decision { CONFIRMED, JOIN, INVALID }

    fun decide(
        uid: String,
        ownerUid: String?,
        memberDocExists: Boolean,
        memberDocUid: String?,
        memberDocAccepted: Boolean?,
    ): Decision = when {
        ownerUid == uid -> Decision.CONFIRMED
        !memberDocExists -> Decision.JOIN
        memberDocUid == uid && memberDocAccepted == true -> Decision.CONFIRMED
        else -> Decision.INVALID
    }

    /** The live roster must also list the user as accepted before an existing membership is reported. */
    fun rosterConfirms(group: FlashGroup, uid: String): Boolean =
        group.isOwned || group.members.any { it.uid == uid && (it.isAccepted || it.isOwner) }
}

internal fun allowedInviteRole(rawRole: String?): String = when (rawRole) {
    null, "readWrite" -> "readWrite"
    "readOnly" -> "readOnly"
    else -> throw CloudSyncError.InviteInvalid()
}

internal fun allowedInviteRoles(rawRole: String?): List<String> = when (rawRole) {
    null -> listOf("readWrite", "readOnly")
    else -> listOf(allowedInviteRole(rawRole))
}

internal data class GroupRefreshReconciliation(
    val groups: List<FlashGroup>,
    val personalGroupsToSave: List<FlashGroup>,
    val joinedMarkersToAdd: Set<String>,
    val joinedMarkersToRemove: Set<String>,
)

internal fun reconcilePersonalGroups(
    personalGroups: List<FlashGroup>,
    cloudGroups: List<FlashGroup>,
    joinedMarkerIds: Set<String>,
    currentUid: String,
    authoritativeCloudMembership: Boolean,
): GroupRefreshReconciliation {
    val personalById = personalGroups.associateBy { it.id }
    val cloudById = cloudGroups.associateBy { it.id }
    val merged = LinkedHashMap<String, FlashGroup>()
    val personalGroupsToSave = mutableListOf<FlashGroup>()

    for (cloud in cloudGroups) {
        if (cloud.ownerUid == currentUid) {
            val personal = personalById[cloud.id]
            merged[cloud.id] = if (personal == null) {
                cloud.copy(isOwned = true, hasCloudDocument = true)
            } else {
                cloud.copy(
                    isOwned = true,
                    hasCloudDocument = true,
                    iconUrl = personal.iconUrl ?: cloud.iconUrl,
                    shareUrl = if (cloud.hasActiveInvite == false) null else personal.shareUrl,
                    hasActiveInvite = cloud.hasActiveInvite,
                    createdAtEpochMs = cloud.createdAtEpochMs.takeIf { it > 0L } ?: personal.createdAtEpochMs,
                    updatedAtEpochMs = maxOf(cloud.updatedAtEpochMs, personal.updatedAtEpochMs),
                )
            }
        } else {
            merged[cloud.id] = cloud.copy(isOwned = false, hasCloudDocument = true)
        }
    }

    for (personal in personalGroups) {
        if (personal.id in cloudById) continue
        if (!authoritativeCloudMembership ||
            (!personal.hasCloudDocument && personal.shareUrl == null && personal.members.none { it.uid != currentUid })
        ) {
            merged[personal.id] = personal
        } else {
            val privateCopy = personal.copy(
                isOwned = true,
                isReadOnly = false,
                hasCloudDocument = false,
                members = personal.members.filter { it.uid == currentUid },
                shareUrl = null,
            )
            merged[personal.id] = privateCopy
            personalGroupsToSave += privateCopy
        }
    }

    val requiredMarkers = if (authoritativeCloudMembership) {
        cloudGroups.filter { it.ownerUid != currentUid }.mapTo(mutableSetOf()) { it.id }
    } else {
        emptySet()
    }
    return GroupRefreshReconciliation(
        groups = merged.values.toList(),
        personalGroupsToSave = personalGroupsToSave,
        joinedMarkersToAdd = requiredMarkers - joinedMarkerIds,
        joinedMarkersToRemove = if (authoritativeCloudMembership) joinedMarkerIds - requiredMarkers else emptySet(),
    )
}

internal object GroupSnapshotDecoder {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(id: String, fields: Map<String, Any?>, currentUid: String): FlashGroup? {
        if (!CloudSchema.isValidGroupId(id)) return null
        val ownerUid = (fields["ownerUid"] as? String)
            ?: (fields[CloudSchema.GroupKey.CREATOR.rawValue] as? String)
            ?: return null
        if (!CloudSchema.isUsableMemberUid(ownerUid)) return null
        val name = (fields[CloudSchema.GroupKey.NAME.rawValue] as? String)
            ?.takeIf { it.isNotBlank() && it.length <= 120 } ?: "Group"
        val rawMembers = (fields["members"] as? List<*>).orEmpty()
        val members = LinkedHashMap<String, GroupMember>()
        for (raw in rawMembers) {
            val entry = raw as? Map<*, *> ?: continue
            val member = decodeMember(entry, ownerUid) ?: continue
            members[member.uid] = member
        }
        val createdAt = (fields["createdAtEpochMs"] as? Number)?.toLong() ?: 0L
        val updatedAt = (fields["updatedAtEpochMs"] as? Number)?.toLong() ?: createdAt
        val iconSpec = (fields["iconSpecJson"] as? String)?.let { raw ->
            runCatching { json.decodeFromString(GroupIconSpec.serializer(), raw) }.getOrNull()
        } ?: GroupIconSpec()
        return validatedForStorage(
            FlashGroup(
                id = id,
                name = name,
                ownerUid = ownerUid,
                isOwned = ownerUid == currentUid,
                isReadOnly = fields["isReadOnly"] as? Boolean ?: false,
                iconUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(fields[CloudSchema.GroupKey.AVATAR.rawValue] as? String),
                iconSpec = iconSpec,
                members = members.values.toList(),
                shareUrl = fields["shareUrl"] as? String,
                createdAtEpochMs = createdAt,
                updatedAtEpochMs = updatedAt,
                hasCloudDocument = true,
                hasActiveInvite = fields["hasActiveInvite"] as? Boolean,
            ),
            currentUid,
            rejectInvalidMembers = false,
        )
    }

    fun validatedForStorage(
        group: FlashGroup,
        currentUid: String,
        rejectInvalidMembers: Boolean,
    ): FlashGroup? {
        if (!CloudSchema.isValidGroupId(group.id) || !CloudSchema.isUsableMemberUid(group.ownerUid)) return null
        if (group.name.isBlank() || group.name.length > 120) return null
        if (rejectInvalidMembers &&
            (group.members.any { !CloudSchema.isUsableMemberUid(it.uid) } ||
                group.members.distinctBy { it.uid }.size != group.members.size)
        ) {
            return null
        }
        val canonicalShareUrl = InviteLinkParser.canonicalizeInviteUrl(group.shareUrl)
        if (rejectInvalidMembers && group.shareUrl != null && canonicalShareUrl != group.shareUrl) return null
        val members = LinkedHashMap<String, GroupMember>()
        for (member in group.members) {
            if (!CloudSchema.isUsableMemberUid(member.uid)) continue
            members[member.uid] = member.copy(
                displayName = member.displayName.takeIf { it.isNotBlank() } ?: "Flashpaper Member",
                isOwner = member.uid == group.ownerUid,
                isAccepted = if (member.uid == group.ownerUid) true else member.isAccepted,
            )
        }
        return group.copy(
            isOwned = group.ownerUid == currentUid,
            members = members.values.toList(),
            shareUrl = canonicalShareUrl,
        )
    }

    private fun decodeMember(entry: Map<*, *>, ownerUid: String): GroupMember? {
        val uid = (entry["uid"] as? String)?.takeIf(CloudSchema::isUsableMemberUid) ?: return null
        return GroupMember(
            uid = uid,
            displayName = (entry["displayName"] as? String)?.takeIf { it.isNotBlank() } ?: "Flashpaper Member",
            avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(entry["avatarUrl"] as? String),
            isOwner = uid == ownerUid,
            isAccepted = if (uid == ownerUid) true else entry["isAccepted"] as? Boolean ?: true,
        )
    }
}

@Serializable
internal data class PrivateGroupFile(val group: FlashGroup, val icon: String? = null) {
    companion object {
        const val MAX_ICON_BYTES: Int = Constants.GROUP_ICON_MAX_BYTES
        const val MAX_ARCHIVE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_ICON_BASE64_CHARS: Int = 4 * ((MAX_ICON_BYTES + 2) / 3)
        private val json = Json { ignoreUnknownKeys = true }

        fun encode(group: FlashGroup, png: ByteArray?): ByteArray {
            require(group.isOwned)
            requireNotNull(GroupSnapshotDecoder.validatedForStorage(group, group.ownerUid, rejectInvalidMembers = true))
            require(png == null || png.size in 1..MAX_ICON_BYTES)
            val archive = PrivateGroupFile(
                group.copy(iconUrl = null),
                png?.let { Base64.getEncoder().encodeToString(it) },
            )
            return json.encodeToString(serializer(), archive).encodeToByteArray().also {
                require(it.size <= MAX_ARCHIVE_BYTES)
            }
        }

        fun decode(uid: String, bytes: ByteArray): PrivateGroupFile {
            require(bytes.size in 1..MAX_ARCHIVE_BYTES)
            val root = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            val rawGroup = root["group"]?.jsonObject ?: throw IllegalArgumentException("Missing group object in archive.")
            val rawIcon = root["icon"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
            val sanitizedGroup = buildJsonObject {
                for ((k, v) in rawGroup) {
                    when (k) {
                        "iconSpec" -> {
                            // Tolerate unknown future GroupIconMark subtypes or GroupIconTint values (F150).
                            val decodedSpec = runCatching {
                                json.decodeFromJsonElement(GroupIconSpec.serializer(), v)
                            }.getOrNull()
                            if (decodedSpec != null) {
                                put(k, v)
                            } else {
                                put(k, json.encodeToJsonElement(GroupIconSpec.serializer(), GroupIconSpec()))
                            }
                        }
                        "name" -> {
                            // Clamp legacy build-20 names exceeding 120 chars rather than failing all group loads (F150).
                            val rawName = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                            if (rawName != null && rawName.isNotBlank() && rawName.length > 120) {
                                put(k, JsonPrimitive(rawName.trim().take(120)))
                            } else {
                                put(k, v)
                            }
                        }
                        else -> put(k, v)
                    }
                }
            }
            val decodedGroup = json.decodeFromJsonElement(FlashGroup.serializer(), sanitizedGroup)
            require(decodedGroup.ownerUid == uid && decodedGroup.isOwned && decodedGroup.iconUrl == null)
            val group = requireNotNull(
                GroupSnapshotDecoder.validatedForStorage(decodedGroup, uid, rejectInvalidMembers = true),
            )
            // Treat empty 0-byte icon strings as null; non-empty icons still enforce size caps (F150).
            val normalizedIcon = rawIcon?.takeIf { it.isNotEmpty() }
            normalizedIcon?.let { encoded ->
                require(encoded.length <= MAX_ICON_BASE64_CHARS)
                require(Base64.getDecoder().decode(encoded).size in 1..MAX_ICON_BYTES)
            }
            return PrivateGroupFile(group = group, icon = normalizedIcon)
        }
    }
}

private sealed interface PersonalEntryLoad {
    data class Loaded(val group: FlashGroup) : PersonalEntryLoad
    data object Deleted : PersonalEntryLoad
    data object Corrupt : PersonalEntryLoad
}
