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
import com.google.firebase.firestore.SetOptions
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PairingCloudRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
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
 * - Verified Android App Link invite generation & acceptance (`https://flashpaper.app/invite/{token}`)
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
    private val onGroupDeleted: ((String, String) -> Unit)? = null,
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
                if (roster?.showMembers == true) group.copy(iconSpec = group.iconSpec.copy(mark = GroupIconMark.Members))
                else group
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

    val invitationInbox: GroupInvitationInbox = GroupInvitationInbox(
        storageFile = MediaStoragePaths.pendingInvitesFile(rootDir),
        secretKeyStore = secretKeyStore,
        isSignedIn = { authRepository.currentUidOrNull() != null && !authRepository.isDemoSession() },
        currentAccountUid = { authRepository.currentUidOrNull() },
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
                    invitationInbox.processPending()
                }
            }
        }
    }

    private fun useFirebase(): Boolean =
        FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()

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

    override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = withContext(ioDispatcher) {
        runCatching {
            authRepository.awaitSessionRestored()
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            serializeAccount(uid) {
                loadSavedOrderForAccount(uid)

                val fetched: List<FlashGroup> = if (useFirebase()) {
                    fetchPersonalGroups(uid)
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
                    displayName = user.displayName,
                    avatarUrl = user.avatarUrl,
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

                val updated = existing.copy(
                    name = title,
                    iconSpec = iconSpec,
                    iconUrl = updatedIconUrl,
                    isReadOnly = false,
                    updatedAtEpochMs = clockMs(),
                )

                if (useFirebase()) {
                    val token = InviteLinkParser.parseInviteToken(updated.shareUrl)
                    if (token != null || updated.members.any { it.uid != updated.ownerUid }) {
                        // Invites are immutable apart from revocation, so metadata edits only touch the group.
                        saveGroupToFirestore(updated, inviteToken = null)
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

    override suspend fun deleteGroup(groupId: String): Result<Unit> = withContext(ioDispatcher) {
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

                if (useFirebase() && (existing.shareUrl != null || existing.members.any { it.uid != existing.ownerUid })) {
                    val db = FirebaseFirestore.getInstance()
                    val ref = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
                    val serverSnapshot = ref.get(Source.SERVER).await()
                    if (serverSnapshot.exists()) {
                        val serverOwner = serverSnapshot.getString("ownerUid")
                            ?: serverSnapshot.getString(CloudSchema.GroupKey.CREATOR.rawValue)
                        if (serverOwner != uid) {
                            throw CloudSyncError.PermissionDenied("Only the current cloud group owner can delete this group.")
                        }
                    }
                    InviteLinkParser.parseInviteToken(existing.shareUrl)?.let { token ->
                        db.collection(CloudSchema.COLLECTION_INVITES).document(token).delete().await()
                    }
                    if (serverSnapshot.exists()) for (sub in GroupCleanup.CLIENT_DELETED_SUBCOLLECTIONS) {
                        runCatching {
                            val docs = ref.collection(sub).get(Source.SERVER).await().documents.filter {
                                GroupCleanup.shouldDelete(sub, it.id, it.getString("recipientRecordName"), uid)
                            }
                            for (chunk in GroupCleanup.deletionBatches(docs)) {
                                val subBatch = db.batch()
                                chunk.forEach { subBatch.delete(it.reference) }
                                subBatch.commit().await()
                            }
                        }
                    }
                    if (serverSnapshot.exists()) {
                        // Members, proofs, envelopes and receipts of any size are removed server-side by
                        // onGroupDeleted (recursiveDelete). Rules deny client member deletes without a roster change.
                        ref.delete().await()
                        check(!ref.get(Source.SERVER).await().exists()) { "Cloud group deletion could not be verified." }
                    }
                }

                if (useFirebase()) authRepository.drive.remove(uid, "group-$groupId")
                val iconFile = File(MediaStoragePaths.groupIconsDirectory(rootDir), "$groupId.png")
                if (iconFile.exists() && !iconFile.delete()) {
                    throw java.io.IOException("Unable to delete the local group icon.")
                }
                InviteLinkParser.parseInviteToken(existing.shareUrl)?.let { localInviteRegistry.remove(it) }
                val remaining = currentList.filterNot { it.id == groupId }
                persistLocalGroups(uid, remaining)
                onGroupDeleted?.invoke(uid, groupId)
                Unit
            }
        }
    }

    override suspend fun leaveGroup(groupId: String): Result<Unit> = withContext(ioDispatcher) {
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
                    removeSharedMembership(groupId, uid, uid)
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

    override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = withContext(ioDispatcher) {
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
                    removeSharedMembership(groupId, uid, memberUid, oldToken)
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
                    hasActiveInvite = if (shared) false else latest.hasActiveInvite,
                    updatedAtEpochMs = clockMs(),
                )
                if (shared) savePersonalGroup(updated)
                persistLocalGroups(uid, current.map { if (it.id == groupId) updated else it })
            }
        }
    }

    // Leaving and owner removal both update the membership document and the live roster
    // in one transaction, preserving anyone who joined since the sheet opened.
    private suspend fun removeSharedMembership(
        groupId: String,
        actorUid: String,
        memberUid: String,
        inviteToken: String? = null,
    ): List<GroupMember> {
        require(CloudSchema.isUsableMemberUid(memberUid))
        val db = FirebaseFirestore.getInstance()
        val ref = db.collection(CloudSchema.COLLECTION_GROUPS).document(groupId)
        val membership = ref.collection("members").document(memberUid)
        return db.runTransaction { tx ->
            val snapshot = tx.get(ref)
            val owner = snapshot.getString("ownerUid") ?: throw CloudSyncError.NotFound("Group not found.")
            if (memberUid == owner || (actorUid != memberUid && actorUid != owner)) {
                throw CloudSyncError.PermissionDenied("You can't remove this member.")
            }
            val fresh = parseGroupSnapshot(snapshot, actorUid)
                ?: throw CloudSyncError.NotFound("Group not found.")
            val remaining = fresh.members.filterNot { it.uid == memberUid }
            if (tx.get(membership).exists()) {
                tx.delete(membership.collection("inviteProof").document("current"))
                tx.delete(membership)
            }
            if (inviteToken != null) {
                tx.delete(db.collection(CloudSchema.COLLECTION_INVITES).document(inviteToken))
            }
            tx.update(ref, buildMap {
                put("memberUids", FieldValue.arrayRemove(memberUid))
                put("members", remaining.map(::memberToMap))
                put(CloudSchema.GroupKey.USER_COUNT.rawValue, remaining.size)
                put("rosterChangeUid", memberUid)
                put("updatedAtEpochMs", clockMs())
                if (inviteToken != null) put("hasActiveInvite", false)
            })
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
                        hasActiveInvite = true,
                        updatedAtEpochMs = clockMs(),
                    )

                    if (useFirebase()) {
                        saveGroupToFirestore(
                            rotated,
                            inviteToken = newToken,
                            invalidateTokens = listOfNotNull(previousToken).filter { it != newToken },
                        )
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

                if (existingCanonical != null && previousToken != null && existing.hasActiveInvite != false &&
                    (!existing.isOwned || !existing.isReadOnly)
                ) {
                    val fresh = if (!firebase) {
                        true
                    } else {
                        val invite = FirebaseFirestore.getInstance()
                            .collection(CloudSchema.COLLECTION_INVITES)
                            .document(previousToken)
                            .get(Source.SERVER)
                            .await()
                        InviteFreshness.isUsable(
                            exists = invite.exists(),
                            revoked = invite.get("revoked") as? Boolean,
                            groupId = invite.get("groupId") as? String,
                            ownerUid = invite.get("ownerUid") as? String,
                            createdAtEpochMs = (invite.get("createdAt") as? com.google.firebase.Timestamp)
                                ?.toDate()?.time,
                            lifetimeMs = (invite.get("lifetimeMs") as? Number)?.toLong(),
                            expiresAtEpochMs = (invite.get("expiresAtEpochMs") as? Number)?.toLong()
                                ?: (invite.get("expiresAt") as? com.google.firebase.Timestamp)?.toDate()?.time,
                            expectedGroupId = existing.id,
                            expectedOwnerUid = existing.ownerUid,
                            nowEpochMs = clockMs(),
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

                // Firestore invites can't be rewritten, so only the local registry may reuse a token.
                val finalToken = if (!firebase && existingCanonical != null && previousToken != null && existing.isReadOnly) {
                    previousToken
                } else {
                    generateSecureInviteToken()
                }
                val finalUrl = InviteLinkParser.buildInviteUrl(finalToken)
                val upgraded = existing.copy(
                    isReadOnly = false,
                    shareUrl = finalUrl,
                    hasActiveInvite = true,
                    updatedAtEpochMs = clockMs(),
                )

                if (firebase) {
                    saveGroupToFirestore(
                        upgraded,
                        inviteToken = finalToken,
                        invalidateTokens = listOfNotNull(previousToken).filter { it != finalToken },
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
        val member = GroupMember(uid = user.uid, displayName = user.displayName, avatarUrl = user.avatarUrl,
            isOwner = false, isAccepted = true)
        var previous = try {
            ref.get(Source.SERVER).await().takeIf { it.exists() }
        } catch (error: FirebaseFirestoreException) {
            if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw error
            null
        }
        if (previous != null) {
            val ownerUid = previous.getString("ownerUid") ?: previous.getString(CloudSchema.GroupKey.CREATOR.rawValue)
            if (ownerUid != user.uid) {
                val membership = ref.collection("members").document(user.uid).get(Source.SERVER).await()
                when (ServerMembership.revalidate(
                    currentUid = user.uid,
                    exists = membership.exists(),
                    memberUid = membership.get("uid") as? String,
                    isAccepted = membership.get("isAccepted") as? Boolean,
                )) {
                    ServerMembership.State.MEMBER -> Unit
                    ServerMembership.State.MISSING -> previous = null
                    ServerMembership.State.INVALID -> throw CloudSyncError.InviteInvalid()
                }
            }
        }
        if (previous == null) {
            val fields = memberToMap(member)
            val driveEmail = authRepository.driveAccess.readerEmail(user.uid)
            for ((index, role) in allowedRoles.withIndex()) {
                try {
                    val batch = db.batch()
                    val membership = ref.collection("members").document(user.uid)
                    batch.set(membership, GroupFirestorePayloads.membership(fields, role, driveEmail))
                    batch.set(membership.collection("inviteProof").document("current"), mapOf("inviteToken" to token))
                    batch.update(ref, mapOf(
                        "memberUids" to FieldValue.arrayUnion(user.uid),
                        "members" to FieldValue.arrayUnion(fields),
                        CloudSchema.GroupKey.USER_COUNT.rawValue to FieldValue.increment(1L),
                        "rosterChangeUid" to user.uid,
                        "updatedAtEpochMs" to now,
                    ))
                    batch.commit().await()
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
        if (previous != null && !group.isOwned && group.members.none {
            it.uid == user.uid && (it.isAccepted || it.isOwner)
        }) {
            throw CloudSyncError.InviteInvalid()
        }
        if (!group.isOwned) authRepository.drive.put(user.uid, "joined-$id", id.encodeToByteArray())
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
            displayName = user.displayName,
            avatarUrl = user.avatarUrl,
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

        val personalDeferred = async {
            personalEntries.map { entry ->
                async {
                    val archive = PrivateGroupFile.decode(uid, drive.download(uid, entry.id, PrivateGroupFile.MAX_ARCHIVE_BYTES.toLong()))
                    val group = archive.group
                    require(entry.name == "$uid-group-${group.id}")
                    val uri = archive.icon?.let { saveGroupIcon(group.id, Base64.getDecoder().decode(it)) }
                    group.copy(iconUrl = uri)
                }
            }.awaitAll()
        }
        val sharedDeferred = async {
            try {
                true to fetchGroupsFromFirestore(uid)
            } catch (error: FirebaseFirestoreException) {
                if (requireAuthoritative || error.code != FirebaseFirestoreException.Code.UNAVAILABLE) throw error
                false to cached.filter {
                    !it.isOwned || !it.shareUrl.isNullOrBlank() || it.members.any { m -> m.uid != it.ownerUid }
                }
            }
        }

        val personal = personalDeferred.await()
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
        val uids = groups.flatMapTo(mutableSetOf()) { group -> group.members.map { it.uid } }
        if (uids.isEmpty()) return groups
        val profiles = mutableMapOf<String, GroupMemberProfile>()
        val users = FirebaseFirestore.getInstance().collection(CloudSchema.COLLECTION_USERS)
        for (chunk in uids.chunked(30)) {
            runCatching {
                val snapshot = users.whereIn(FieldPath.documentId(), chunk).get(Source.SERVER).await()
                for (doc in snapshot.documents) {
                    profiles[doc.id] = GroupMemberProfile(
                        displayName = doc.getString(CloudSchema.UserAliasKey.NAME.rawValue),
                        avatarUrl = doc.getString(CloudSchema.UserAliasKey.AVATAR.rawValue)
                            ?: doc.getString("avatarUrl"),
                    )
                }
            }
        }
        return groups.map { group ->
            group.copy(members = mergeDenormalizedGroupMembers(group.members, profiles))
        }
    }

    private suspend fun saveGroupToFirestore(
        group: FlashGroup,
        inviteToken: String?,
        previousInviteToken: String? = null,
        invalidateTokens: List<String> = emptyList(),
    ) {
        require(CloudSchema.isValidGroupId(group.id) && CloudSchema.isUsableMemberUid(group.ownerUid))
        require(group.members.all { CloudSchema.isUsableMemberUid(it.uid) })
        val db = FirebaseFirestore.getInstance()
        val memberUids = (group.members.map { it.uid } + group.ownerUid).distinct()
        val payload = hashMapOf<String, Any?>(
            "id" to group.id,
            CloudSchema.GroupKey.NAME.rawValue to group.name,
            CloudSchema.GroupKey.CREATOR.rawValue to group.ownerUid,
            "ownerUid" to group.ownerUid,
            CloudSchema.GroupKey.USER_COUNT.rawValue to group.members.size.coerceAtLeast(1),
            CloudSchema.GroupKey.AVATAR.rawValue to group.iconUrl?.takeIf { it.startsWith("https://") },
            "iconSpecJson" to json.encodeToString(GroupIconSpec.serializer(), group.iconSpec),
            "isReadOnly" to group.isReadOnly,
            "publicPermission" to if (group.isReadOnly) "readOnly" else "readWrite",
            "hasActiveInvite" to (group.hasActiveInvite != false && group.shareUrl != null),
            // Never expose activeInviteToken or shareUrl inside member-readable group docs.
            "memberUids" to memberUids,
            "members" to group.members.map(::memberToMap),
            "createdAtEpochMs" to group.createdAtEpochMs,
            "updatedAtEpochMs" to group.updatedAtEpochMs,
        )
        val batch = db.batch()
        val groupRef = db.collection(CloudSchema.COLLECTION_GROUPS).document(group.id)
        if (readPersistedGroups(group.ownerUid).any {
                it.id == group.id && (it.shareUrl != null || it.members.any { m -> m.uid != group.ownerUid })
            }
        ) {
            // Owner edits and invite rotation must not overwrite freshly joined members.
            payload.keys.removeAll(setOf("memberUids", "members", CloudSchema.GroupKey.USER_COUNT.rawValue))
        }
        // Keep the owner's delivery address in this shared group, out of the profile directory.
        payload["ownerDriveEmail"] = authRepository.driveAccess.readerEmail(group.ownerUid)
        batch.set(groupRef, payload, SetOptions.merge())
        if (!inviteToken.isNullOrBlank()) {
            val invitePayload = GroupFirestorePayloads.invite(group, inviteToken, clockMs())
            val inviteRef = db.collection(CloudSchema.COLLECTION_INVITES).document(inviteToken)
            batch.set(inviteRef, invitePayload)
            if (!previousInviteToken.isNullOrBlank() && previousInviteToken != inviteToken) {
                batch.delete(db.collection(CloudSchema.COLLECTION_INVITES).document(previousInviteToken))
            }
        }
        invalidateTokens.filter { it != inviteToken }.distinct().forEach { token ->
            batch.delete(db.collection(CloudSchema.COLLECTION_INVITES).document(token))
        }
        batch.commit().await()
    }

    private fun parseGroupSnapshot(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        currentUid: String,
    ): FlashGroup? = GroupSnapshotDecoder.decode(doc.id, doc.data.orEmpty(), currentUid)

    private fun memberToMap(member: GroupMember): Map<String, Any?> = hashMapOf(
        "uid" to member.uid,
        "displayName" to member.displayName,
        "avatarUrl" to member.avatarUrl,
        "isOwner" to member.isOwner,
        "isAccepted" to member.isAccepted,
    )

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
            _groups.value = groups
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
        private val persistedGroupsJson = Json { ignoreUnknownKeys = true }
        private val persistedGroupsSerializer = ListSerializer(FlashGroup.serializer())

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

internal class PerAccountGroupLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withLock(accountUid: String, block: suspend () -> T): T =
        locks.computeIfAbsent(accountUid) { Mutex() }.withLock { block() }
}

internal data class GroupMemberProfile(
    val displayName: String?,
    val avatarUrl: String?,
)

internal fun mergeDenormalizedGroupMembers(
    members: List<GroupMember>,
    profiles: Map<String, GroupMemberProfile>,
): List<GroupMember> = members.map { member ->
    val profile = profiles[member.uid] ?: return@map member
    member.copy(
        displayName = ProfileName.usable(profile.displayName) ?: member.displayName,
        avatarUrl = profile.avatarUrl?.takeIf { it.isNotBlank() },
    )
}

internal object InviteFreshness {
    fun isUsable(
        exists: Boolean,
        revoked: Boolean?,
        groupId: String?,
        ownerUid: String?,
        createdAtEpochMs: Long?,
        lifetimeMs: Long?,
        expiresAtEpochMs: Long?,
        expectedGroupId: String,
        expectedOwnerUid: String,
        nowEpochMs: Long,
    ): Boolean = exists && revoked != true && groupId == expectedGroupId && ownerUid == expectedOwnerUid &&
        expiryEpochMs(createdAtEpochMs, lifetimeMs, expiresAtEpochMs)?.let { it > nowEpochMs } == true

    /** Mirrors the rules: `createdAt + lifetimeMs` wins, legacy invites use `expiresAtEpochMs`, else unusable. */
    fun expiryEpochMs(createdAtEpochMs: Long?, lifetimeMs: Long?, expiresAtEpochMs: Long?): Long? = when {
        createdAtEpochMs != null -> lifetimeMs?.takeIf { it > 0L }?.let { createdAtEpochMs + it }
        else -> expiresAtEpochMs?.takeIf { it > 0L }
    }
}

/** Firestore document payloads whose shapes are pinned by `firestore.rules`. */
internal object GroupFirestorePayloads {
    /** `members/{uid}` on join. The bearer token lives only in `inviteProof/current`. */
    fun membership(memberFields: Map<String, Any?>, role: String, driveEmail: String?): Map<String, Any?> =
        memberFields + mapOf(
            "permission" to role,
            "driveEmail" to driveEmail,
        )

    /** `invites/{token}`: server-timed `createdAt` + `lifetimeMs`, never mixed with legacy `expiresAtEpochMs`. */
    fun invite(group: FlashGroup, token: String, nowEpochMs: Long): Map<String, Any?> = hashMapOf(
        "token" to token,
        "groupId" to group.id,
        "groupName" to group.name,
        "ownerUid" to group.ownerUid,
        "shareUrl" to group.shareUrl,
        "revoked" to false,
        "createdAt" to FieldValue.serverTimestamp(),
        "lifetimeMs" to com.joeblau.flashpaper.core.model.Constants.INVITE_LIFETIME_MS,
        "createdAtEpochMs" to nowEpochMs,
        "permission" to if (group.isReadOnly) "readOnly" else "readWrite",
        "updatedAtEpochMs" to nowEpochMs,
    )
}

/** Decides a cached group's membership from the server `members/{uid}` row, never from local state. */
internal object ServerMembership {
    enum class State { MEMBER, MISSING, INVALID }

    fun revalidate(currentUid: String, exists: Boolean, memberUid: String?, isAccepted: Boolean?): State = when {
        !exists -> State.MISSING
        memberUid == currentUid && isAccepted == true -> State.MEMBER
        else -> State.INVALID
    }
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

internal object GroupCleanup {
    const val DELETE_BATCH_SIZE: Int = 400

    /**
     * Subcollections the owner deletes before removing the group document. Everything else
     * (members, invite proofs, video envelopes and receipts) is denied to clients by the rules
     * and is removed by the onGroupDeleted function's recursiveDelete.
     */
    val CLIENT_DELETED_SUBCOLLECTIONS: List<String> = listOf(CloudSchema.SUBCOLLECTION_MESSAGES)

    fun shouldDelete(
        subcollection: String,
        documentId: String,
        recipientUid: String?,
        currentUid: String,
    ): Boolean = subcollection != CloudSchema.SUBCOLLECTION_MESSAGES ||
        !documentId.startsWith(MessageRoutingHelper.LEGACY_MOVIE_PREFIX) || recipientUid == currentUid

    fun <T> deletionBatches(documents: List<T>): List<List<T>> = documents.chunked(DELETE_BATCH_SIZE)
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
                cloud.copy(isOwned = true)
            } else {
                cloud.copy(
                    isOwned = true,
                    iconUrl = personal.iconUrl ?: cloud.iconUrl,
                    shareUrl = if (cloud.hasActiveInvite == false) null else personal.shareUrl,
                    hasActiveInvite = cloud.hasActiveInvite,
                    createdAtEpochMs = cloud.createdAtEpochMs.takeIf { it > 0L } ?: personal.createdAtEpochMs,
                )
            }
        } else {
            merged[cloud.id] = cloud.copy(isOwned = false)
        }
    }

    for (personal in personalGroups) {
        if (personal.id in cloudById) continue
        if (!authoritativeCloudMembership || (personal.shareUrl == null && personal.members.none { it.uid != currentUid })) {
            merged[personal.id] = personal
        } else {
            val privateCopy = personal.copy(
                isOwned = true,
                isReadOnly = false,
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
                iconUrl = fields[CloudSchema.GroupKey.AVATAR.rawValue] as? String,
                iconSpec = iconSpec,
                members = members.values.toList(),
                shareUrl = fields["shareUrl"] as? String,
                createdAtEpochMs = createdAt,
                updatedAtEpochMs = updatedAt,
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
            avatarUrl = (entry["avatarUrl"] as? String)?.takeIf { it.isNotBlank() },
            isOwner = uid == ownerUid,
            isAccepted = if (uid == ownerUid) true else entry["isAccepted"] as? Boolean ?: true,
        )
    }
}

@Serializable
internal data class PrivateGroupFile(val group: FlashGroup, val icon: String? = null) {
    companion object {
        const val MAX_ICON_BYTES: Int = 512 * 1024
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
            val file = json.decodeFromString(serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
            require(file.group.ownerUid == uid && file.group.isOwned && file.group.iconUrl == null)
            val group = requireNotNull(
                GroupSnapshotDecoder.validatedForStorage(file.group, uid, rejectInvalidMembers = true),
            )
            file.icon?.let { encoded ->
                require(encoded.length <= MAX_ICON_BASE64_CHARS)
                require(Base64.getDecoder().decode(encoded).size in 1..MAX_ICON_BYTES)
            }
            return file.copy(group = group)
        }
    }
}
