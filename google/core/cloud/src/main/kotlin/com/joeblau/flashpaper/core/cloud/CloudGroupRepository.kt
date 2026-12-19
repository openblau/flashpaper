package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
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
import java.util.UUID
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
        if (authRepository.currentUidOrNull() != uid) return@withContext _groups.value
        groupsMutex.withLock {
            if (loadedAccountUid != uid) {
                loadedAccountUid = uid
                loadSavedOrderForAccount(uid)
                loadCachedGroupsForAccount(uid)
            }
            _groups.value
        }
    }

    override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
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

    override suspend fun createGroup(
        name: String,
        iconSpec: GroupIconSpec,
        iconPngBytes: ByteArray?,
    ): Result<FlashGroup> = withContext(ioDispatcher) {
        runCatching {
            val user = authRepository.currentUserOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val title = name.trim()
            if (title.isEmpty()) {
                throw CloudSyncError.ValidationError("Group name must not be empty.")
            }

            val now = clockMs()
            val groupId = UUID.randomUUID().toString()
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
            val updatedList = deduplicatedSortedGroups(_groups.value + created)
            persistLocalGroups(user.uid, updatedList)
            created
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
            val title = name.trim()
            if (title.isEmpty()) {
                throw CloudSyncError.ValidationError("Group name must not be empty.")
            }

            val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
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
                    saveGroupToFirestore(updated, inviteToken = token)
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

    override suspend fun deleteGroup(groupId: String): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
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
                if (serverSnapshot.exists()) {
                    for (sub in listOf(
                        CloudSchema.SUBCOLLECTION_MESSAGES,
                        CloudSchema.SUBCOLLECTION_VIDEO_ENVELOPES,
                        CloudSchema.SUBCOLLECTION_VIDEO_RECEIPTS,
                    )) {
                        val docs = ref.collection(sub).get(Source.SERVER).await().documents
                        for (chunk in docs.chunked(400)) {
                            val subBatch = db.batch()
                            chunk.forEach { subBatch.delete(it.reference) }
                            subBatch.commit().await()
                        }
                    }
                    val members = ref.collection("members").get(Source.SERVER).await()
                    val batch = db.batch()
                    members.documents.filterNot { it.id == uid }.forEach { batch.delete(it.reference) }
                    batch.delete(ref)
                    batch.commit().await()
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

    override suspend fun leaveGroup(groupId: String): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
            val existing = currentList.firstOrNull { it.id == groupId }
                ?: throw CloudSyncError.NotFound("Group $groupId not found.")
            if (existing.isOwned || existing.ownerUid == uid) {
                throw CloudSyncError.PermissionDenied("Group owners must delete the group instead of leaving.")
            }

            if (useFirebase()) {
                removeSharedMembership(groupId, uid, uid)
                authRepository.drive.remove(uid, "joined-$groupId")
            }

            val remaining = currentList.filterNot { it.id == groupId }
            persistLocalGroups(uid, remaining)
        }
    }

    override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val uid = authRepository.currentUidOrNull() ?: throw CloudSyncError.AccountUnavailable()
            val group = groups.value.firstOrNull { it.id == groupId }
                ?: throw CloudSyncError.NotFound("Group not found.")
            if (!group.isOwned || group.ownerUid != uid || memberUid == uid) {
                throw CloudSyncError.PermissionDenied("Only the owner can remove other members.")
            }
            if (group.members.none { it.uid == memberUid && !it.isOwner }) {
                throw CloudSyncError.NotFound("This person is no longer in the group.")
            }
            val shared = useFirebase()
            val remaining = if (shared) removeSharedMembership(groupId, uid, memberUid)
                else group.members.filterNot { it.uid == memberUid }

            // Revoke the existing Firestore invite token so the removed member cannot rejoin using it.
            val oldToken = InviteLinkParser.parseInviteToken(group.shareUrl)
            if (oldToken != null) {
                localInviteRegistry.remove(oldToken)
                if (shared) {
                    runCatching {
                        FirebaseFirestore.getInstance()
                            .collection(CloudSchema.COLLECTION_INVITES)
                            .document(oldToken)
                            .update(mapOf("revoked" to true, "updatedAtEpochMs" to clockMs()))
                            .await()
                    }
                }
            }

            if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
            val current = groups.value
            val latest = current.firstOrNull { it.id == groupId && it.ownerUid == uid }
                ?: throw CloudSyncError.NotFound("Group not found.")
            val updated = latest.copy(
                members = remaining,
                shareUrl = null,
                updatedAtEpochMs = clockMs(),
            )
            persistLocalGroups(uid, current.map { if (it.id == groupId) updated else it })
            if (shared) savePersonalGroup(updated)
        }
    }

    // Leaving and owner removal both update the membership document and the live roster
    // in one transaction, preserving anyone who joined since the sheet opened.
    private suspend fun removeSharedMembership(
        groupId: String,
        actorUid: String,
        memberUid: String,
    ): List<GroupMember> {
        require(memberUid.isNotBlank() && '/' !in memberUid)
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
            val remaining = fresh.members.filterNot { it.uid == memberUid }
            if (tx.get(membership).exists()) tx.delete(membership)
            tx.update(ref, mapOf(
                "memberUids" to FieldValue.arrayRemove(memberUid),
                "members" to remaining.map(::memberToMap),
                CloudSchema.GroupKey.USER_COUNT.rawValue to remaining.size,
                "updatedAtEpochMs" to clockMs(),
            ))
            remaining
        }.await()
    }

    override suspend fun saveGroupOrder(orderIds: List<String>) {
        withContext(ioDispatcher) {
            val uid = authRepository.currentUidOrNull() ?: return@withContext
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
                val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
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
                    updatedAtEpochMs = clockMs(),
                )

                if (useFirebase()) {
                    saveGroupToFirestore(rotated, inviteToken = newToken)
                    savePersonalGroup(rotated)
                    if (!previousToken.isNullOrBlank() && previousToken != newToken) {
                        runCatching {
                            FirebaseFirestore.getInstance()
                                .collection(CloudSchema.COLLECTION_INVITES)
                                .document(previousToken)
                                .delete()
                                .await()
                        }
                    }
                }
                if (!previousToken.isNullOrBlank()) {
                    localInviteRegistry.remove(previousToken)
                }
                registerLocalInvite(rotated)

                val merged = deduplicatedSortedGroups(
                    currentList.filterNot { it.id == groupId } + rotated,
                )
                persistLocalGroups(uid, merged)
                    newUrl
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
            val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
            val existing = currentList.firstOrNull { it.id == groupId }
                ?: throw CloudSyncError.MissingShareReference()

            val existingCanonical = InviteLinkParser.canonicalizeInviteUrl(existing.shareUrl)
            if (existingCanonical != null && (!existing.isOwned || !existing.isReadOnly)) {
                registerLocalInvite(existing.copy(shareUrl = existingCanonical))
                return@runCatching existingCanonical
            }

            if (!existing.isOwned && existing.ownerUid != uid) {
                throw CloudSyncError.MissingShareUrl()
            }

            // Owner upgrade to read-write + create invite URL directly in Firestore if absent.
            val finalToken = InviteLinkParser.parseInviteToken(existingCanonical) ?: generateSecureInviteToken()
            val finalUrl = InviteLinkParser.buildInviteUrl(finalToken)
            val upgraded = existing.copy(
                isReadOnly = false,
                shareUrl = finalUrl,
                updatedAtEpochMs = clockMs(),
            )

            if (useFirebase()) {
                saveGroupToFirestore(upgraded, inviteToken = finalToken)
                savePersonalGroup(upgraded)
            }
            registerLocalInvite(upgraded)

            val merged = deduplicatedSortedGroups(
                currentList.filterNot { it.id == groupId } + upgraded,
            )
            persistLocalGroups(uid, merged)
            finalUrl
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
            val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(uid)
            val target = currentList.firstOrNull { it.id == groupId } ?: return@withContext null
            val members = target.members.filterNot { it.uid == member.uid } + member
            val updated = target.copy(members = members, updatedAtEpochMs = clockMs())
            val merged = deduplicatedSortedGroups(currentList.filterNot { it.id == groupId } + updated)
            persistLocalGroups(uid, merged)
            registerLocalInvite(updated)
            updated
        }

    internal suspend fun acceptInvitationWithOutcome(inviteUrl: String): Result<GroupInvitationOutcome> =
        withContext(ioDispatcher) {
            runCatching {
                val user = authRepository.currentUserOrNull()
                    ?: throw CloudSyncError.AccountUnavailable()
                val token = InviteLinkParser.parseInviteToken(inviteUrl)
                    ?: throw CloudSyncError.InviteInvalid()
                val canonicalUrl = InviteLinkParser.buildInviteUrl(token)

                val currentList = if (_groups.value.isNotEmpty()) _groups.value else readPersistedGroups(user.uid)
                val existingLocal = currentList.firstOrNull {
                    InviteLinkParser.parseInviteToken(it.shareUrl) == token
                }
                if (existingLocal != null && existingLocal.members.any { it.uid == user.uid && (it.isAccepted || it.isOwner) }) {
                    return@runCatching GroupInvitationOutcome.AlreadyMember(existingLocal)
                }

                val outcome: GroupInvitationOutcome = if (useFirebase()) {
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

    private suspend fun acceptInviteViaCloud(
        token: String,
        canonicalUrl: String,
        user: com.joeblau.flashpaper.core.model.FlashUser,
    ): GroupInvitationOutcome {
        val db = FirebaseFirestore.getInstance()
        val inviteRef = db.collection(CloudSchema.COLLECTION_INVITES).document(token)
        val now = clockMs()

        val invite = inviteRef.get(Source.SERVER).await()
        val expiresAt = invite.getLong("expiresAtEpochMs")
        if (!invite.exists() || invite.getBoolean("revoked") == true ||
            (expiresAt != null && expiresAt > 0L && expiresAt <= now)) throw CloudSyncError.InviteInvalid()
        val id = invite.getString("groupId")?.takeIf { Regex("[A-Za-z0-9_-]{1,128}").matches(it) }
            ?: throw CloudSyncError.InviteInvalid()
        val ref = db.collection(CloudSchema.COLLECTION_GROUPS).document(id)
        val member = GroupMember(uid = user.uid, displayName = user.displayName, avatarUrl = user.avatarUrl,
            isOwner = false, isAccepted = true)
        // The membership rule validates the invite and permits the matching roster update in one batch.
        val previous = try {
            ref.get(Source.SERVER).await().takeIf { it.exists() }
        } catch (error: FirebaseFirestoreException) {
            if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw error
            null
        }
        if (previous == null) {
            val batch = db.batch()
            val fields = memberToMap(member)
            batch.set(ref.collection("members").document(user.uid), fields + mapOf(
                "inviteToken" to token, "permission" to "readWrite",
                "driveEmail" to authRepository.driveAccess.readerEmail(user.uid),
            ))
            batch.update(ref, mapOf(
                "memberUids" to FieldValue.arrayUnion(user.uid),
                "members" to FieldValue.arrayUnion(fields),
                CloudSchema.GroupKey.USER_COUNT.rawValue to FieldValue.increment(1L),
                "updatedAtEpochMs" to now,
            ))
            batch.commit().await()
        }
        val group = parseGroupSnapshot(previous ?: ref.get(Source.SERVER).await(), user.uid)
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
        if (authRepository.currentUidOrNull() != uid) throw CloudSyncError.AccountUnavailable()
        val fetched = if (useFirebase()) {
            fetchPersonalGroups(uid, requireAuthoritative = true)
        } else {
            readPersistedGroups(uid)
        }
        groupsMutex.withLock {
            loadedAccountUid = uid
            _groups.value = deduplicatedSortedGroups(fetched)
        }
        fetched
    }

    private suspend fun fetchPersonalGroups(
        uid: String,
        requireAuthoritative: Boolean = false,
    ): List<FlashGroup> = coroutineScope {
        val drive = authRepository.drive
        val index = drive.groupIndex(uid)
        val personalEntries = index.filter { it.name.startsWith("$uid-group-") }
        val joined = index.mapNotNull { entry ->
            entry.name.takeIf { it.startsWith("$uid-joined-") }?.removePrefix("$uid-joined-")
        }
        val cached = readPersistedGroups(uid)

        val personalDeferred = async {
            personalEntries.map { entry ->
                async {
                    val archive = PrivateGroupFile.decode(uid, drive.download(uid, entry.id, 2_097_152))
                    val group = archive.group
                    require(entry.name == "$uid-group-${group.id}")
                    val uri = archive.icon?.let { saveGroupIcon(group.id, Base64.getDecoder().decode(it)) }
                    group.copy(iconUrl = uri)
                }
            }.awaitAll()
        }
        val sharedDeferred = async {
            try {
                fetchGroupsFromFirestore(
                    uid = uid,
                    joinedIds = joined + cached.filterNot { it.isOwned }.map { it.id },
                    requireAuthoritative = requireAuthoritative,
                )
            } catch (error: FirebaseFirestoreException) {
                if (requireAuthoritative || error.code != FirebaseFirestoreException.Code.UNAVAILABLE) throw error
                cached.filter { !it.isOwned || !it.shareUrl.isNullOrBlank() || it.members.any { m -> m.uid != it.ownerUid } }
            }
        }

        val personal = personalDeferred.await()
        val shared = sharedDeferred.await()
        check(uid == authRepository.currentUidOrNull())
        val merged = shared.associateBy { it.id }.toMutableMap()
        for (group in personal) {
            val live = merged[group.id]
            merged[group.id] = if (live != null && live.ownerUid == uid) {
                group.copy(members = live.members, shareUrl = live.shareUrl ?: group.shareUrl)
            } else group
        }
        merged.values.toList()
    }

    private suspend fun fetchGroupsFromFirestore(
        uid: String,
        joinedIds: List<String>,
        requireAuthoritative: Boolean = false,
    ): List<FlashGroup> = coroutineScope {
            val groups = FirebaseFirestore.getInstance().collection(CloudSchema.COLLECTION_GROUPS)
            val ownedDeferred = async {
                val query = groups.whereEqualTo("ownerUid", uid)
                val snapshot = if (requireAuthoritative) query.get(Source.SERVER).await() else query.get().await()
                snapshot.documents.map { parseGroupSnapshot(it, uid) }
            }
            val memberDeferred = async {
                if (!requireAuthoritative) return@async emptyList<FlashGroup>()
                val snapshot = groups.whereArrayContains("memberUids", uid).get(Source.SERVER).await()
                snapshot.documents.map { parseGroupSnapshot(it, uid) }
            }
            val joinedDeferreds = joinedIds.distinct()
                .filter { GROUP_ID_PATTERN.matches(it) }
                .map { id ->
                    async {
                        try {
                            val reference = groups.document(id)
                            val snapshot = if (requireAuthoritative) {
                                reference.get(Source.SERVER).await()
                            } else {
                                reference.get().await()
                            }
                            if (snapshot.exists()) parseGroupSnapshot(snapshot, uid) else null
                        } catch (error: FirebaseFirestoreException) {
                            if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw error
                            null
                        }
                    }
                }
            val result = ArrayList<FlashGroup>()
            result.addAll(ownedDeferred.await())
            result.addAll(memberDeferred.await())
            result.addAll(joinedDeferreds.awaitAll().filterNotNull())
            deduplicatedSortedGroups(result)
        }

    private suspend fun saveGroupToFirestore(group: FlashGroup, inviteToken: String?) {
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
            val now = clockMs()
            val invitePayload = hashMapOf<String, Any?>(
                "token" to inviteToken,
                "groupId" to group.id,
                "groupName" to group.name,
                "ownerUid" to group.ownerUid,
                "shareUrl" to group.shareUrl,
                "revoked" to false,
                "createdAtEpochMs" to now,
                "updatedAtEpochMs" to now,
                "expiresAtEpochMs" to (now + 86_400_000L),
            )
            val inviteRef = db.collection(CloudSchema.COLLECTION_INVITES).document(inviteToken)
            batch.set(inviteRef, invitePayload, SetOptions.merge())
        }
        batch.commit().await()
    }

    private fun parseGroupSnapshot(
        doc: com.google.firebase.firestore.DocumentSnapshot,
        currentUid: String,
    ): FlashGroup {
        val id = doc.id
        val name = doc.getString(CloudSchema.GroupKey.NAME.rawValue)?.takeIf { it.isNotBlank() } ?: "Group"
        val ownerUid = doc.getString("ownerUid")
            ?: doc.getString(CloudSchema.GroupKey.CREATOR.rawValue)
            ?: currentUid
        val iconUrl = doc.getString(CloudSchema.GroupKey.AVATAR.rawValue)
        val iconSpec = doc.getString("iconSpecJson")?.let { raw ->
            runCatching { json.decodeFromString(GroupIconSpec.serializer(), raw) }.getOrNull()
        } ?: GroupIconSpec()
        val isReadOnly = doc.getBoolean("isReadOnly") ?: false
        val shareUrl = doc.getString("shareUrl")
        val createdAt = doc.getLong("createdAtEpochMs") ?: 0L
        val updatedAt = doc.getLong("updatedAtEpochMs") ?: createdAt

        @Suppress("UNCHECKED_CAST")
        val rawMembers = (doc.get("members") as? List<Map<String, Any?>>).orEmpty()
        val members = rawMembers.mapNotNull { entry ->
            val memberUid = entry["uid"] as? String ?: return@mapNotNull null
            GroupMember(
                uid = memberUid,
                displayName = (entry["displayName"] as? String)?.takeIf { it.isNotBlank() } ?: "Flashpaper Member",
                avatarUrl = entry["avatarUrl"] as? String,
                isOwner = (entry["isOwner"] as? Boolean) ?: (memberUid == ownerUid),
                isAccepted = (entry["isAccepted"] as? Boolean) ?: true,
            )
        }

        return FlashGroup(
            id = id,
            name = name,
            ownerUid = ownerUid,
            isOwned = ownerUid == currentUid,
            isReadOnly = isReadOnly,
            iconUrl = iconUrl,
            iconSpec = iconSpec,
            members = members,
            shareUrl = shareUrl,
            createdAtEpochMs = createdAt,
            updatedAtEpochMs = updatedAt,
        )
    }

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
        return runCatching { json.decodeFromString(groupsSerializer, raw) }.getOrDefault(emptyList())
    }

    private suspend fun persistLocalGroups(uid: String, groups: List<FlashGroup>) {
        groupsMutex.withLock {
            dataStore.edit { prefs ->
                prefs[cachedGroupsKey(uid)] = json.encodeToString(groupsSerializer, groups)
            }
            if (authRepository.currentUidOrNull() == uid) {
                loadedAccountUid = uid
                _groups.value = groups
            }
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
        private val GROUP_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")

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

@Serializable
internal data class PrivateGroupFile(val group: FlashGroup, val icon: String? = null) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun encode(group: FlashGroup, png: ByteArray?): ByteArray {
            require(group.isOwned && (png == null || png.size <= 512 * 1024))
            val archive = PrivateGroupFile(group.copy(iconUrl = null), png?.let { Base64.getEncoder().encodeToString(it) })
            return json.encodeToString(serializer(), archive).encodeToByteArray()
        }

        fun decode(uid: String, bytes: ByteArray): PrivateGroupFile {
            val file = json.decodeFromString(serializer(), bytes.decodeToString())
            require(file.group.ownerUid == uid && file.group.isOwned)
            require(Regex("[A-Za-z0-9_-]{1,128}").matches(file.group.id))
            return file
        }
    }
}
