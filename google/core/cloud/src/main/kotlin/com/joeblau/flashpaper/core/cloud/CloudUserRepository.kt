package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Cloud Firestore + Cloud Storage + local fallback implementation of [UserRepository],
 * mirroring `apple/Flashpaper/Types/World/CloudKit/CKContainer+User.swift` 1:1.
 *
 * - Atomically commits display name + 256×256/<=32KB JPEG avatar upload before mutating local cache.
 * - Derives friend contacts exclusively from accepted participants across the user's groups
 *   (privacy-preserving replacement for contact-book harvesting).
 */
class CloudUserRepository(
    private val authRepository: GoogleAuthRepository,
    private val rootDir: File,
    private val groupsProvider: () -> List<FlashGroup> = { emptyList() },
    private val context: Context? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : UserRepository {

    constructor(
        context: Context,
        authRepository: GoogleAuthRepository,
        groupsProvider: () -> List<FlashGroup> = { emptyList() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : this(
        authRepository = authRepository,
        rootDir = context.applicationContext.filesDir,
        groupsProvider = groupsProvider,
        context = context.applicationContext,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        scope = scope,
    )

    private val _currentUser = MutableStateFlow(authRepository.currentUserOrNull())
    override val currentUser: StateFlow<FlashUser?> = _currentUser.asStateFlow()

    private val _friends = MutableStateFlow<List<FlashUser>>(emptyList())
    override val friends: StateFlow<List<FlashUser>> = _friends.asStateFlow()

    private val localAliasCache = ConcurrentHashMap<String, FlashUser>()

    init {
        scope.launch {
            authRepository.authState.collect { state ->
                val user = (state as? AuthState.SignedIn)?.user
                _currentUser.value = user
                if (user != null) {
                    localAliasCache[user.uid] = user
                } else {
                    _friends.value = emptyList()
                }
            }
        }
    }

    suspend fun restorePrivateAvatar(uid: String) = withContext(ioDispatcher) {
        val user = authRepository.currentUserOrNull()?.takeIf { it.uid == uid } ?: return@withContext
        if (authRepository.isDemoSession()) return@withContext
        val avatar = authRepository.drive.read(uid, "avatar") ?: return@withContext
        if (avatar.size > 32 * 1024 || authRepository.currentUserOrNull() != user) return@withContext
        val file = File(MediaStoragePaths.avatarsDirectory(rootDir).apply { mkdirs() }, "$uid.jpg")
        MediaStoragePaths.writeAtomically(file, avatar)
        val updated = user.copy(localAvatarPath = file.absolutePath, avatarUrl = null)
        if (user != updated) authRepository.updateCachedUser(updated, markProfileSetupComplete = false)
    }

    /**
     * Atomically updates display name and optional avatar bytes (compressed to 256×256 <= 32KB JPEG).
     * Mirrors Apple's `CKContainer.updateUser`: outgoing tap metadata and local cache update ONLY
     * after cloud persistence succeeds.
     */
    override suspend fun updateProfile(
        displayName: String,
        avatarBytes: ByteArray?,
    ): Result<FlashUser> = withContext(ioDispatcher) {
        runCatching {
            val activeUser = authRepository.currentUserOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val cleanName = ProfileName.usable(displayName)
                ?: throw CloudSyncError.ValidationError("Please enter a valid display name.")

            val processedAvatarBytes: ByteArray? = if (avatarBytes != null) {
                AvatarImageProcessor.compressProfileAvatar(avatarBytes)
                    ?: throw CloudSyncError.ValidationError(
                        "Avatar image exceeds the 32 KB profile photo limit.",
                    )
            } else {
                null
            }

            val now = clockMs()
            var remoteAvatarUrl = activeUser.avatarUrl
            var localAvatarPath = activeUser.localAvatarPath

            // Stage local avatar file atomically when new bytes are provided.
            val stagedAvatarFile: File? = if (processedAvatarBytes != null) {
                val avatarsDir = MediaStoragePaths.avatarsDirectory(rootDir).apply { mkdirs() }
                val targetFile = File(avatarsDir, "${activeUser.uid}.jpg")
                MediaStoragePaths.writeAtomically(targetFile, processedAvatarBytes)
                localAvatarPath = targetFile.absolutePath
                targetFile
            } else {
                null
            }

            val useFirebase = FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()
            if (useFirebase) {
                if (processedAvatarBytes != null) {
                    authRepository.drive.put(activeUser.uid, "avatar", processedAvatarBytes)
                    // Personal images never become public Firebase download links.
                    remoteAvatarUrl = null
                }

                val updates = hashMapOf<String, Any?>(
                    "uid" to activeUser.uid,
                    CloudSchema.UserAliasKey.NAME.rawValue to cleanName,
                    CloudSchema.UserAliasKey.CREATOR.rawValue to activeUser.uid,
                    "updatedAtEpochMs" to now,
                )
                if (processedAvatarBytes != null) {
                    updates[CloudSchema.UserAliasKey.AVATAR.rawValue] = com.google.firebase.firestore.FieldValue.delete()
                    updates["avatarUrl"] = com.google.firebase.firestore.FieldValue.delete()
                }
                FirebaseFirestore.getInstance()
                    .collection(CloudSchema.COLLECTION_USERS)
                    .document(activeUser.uid)
                    .set(updates, SetOptions.merge())
                    .await()
            } else if (stagedAvatarFile != null && remoteAvatarUrl == null) {
                remoteAvatarUrl = stagedAvatarFile.toURI().toString()
            }

            // Guard against account switch mid-save (1:1 parity with CKContainer+User.swift:157).
            if (authRepository.currentUidOrNull() != activeUser.uid) {
                throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
            }

            val updatedUser = activeUser.copy(
                displayName = cleanName,
                avatarUrl = remoteAvatarUrl,
                localAvatarPath = localAvatarPath,
                updatedAtEpochMs = now,
            )
            localAliasCache[updatedUser.uid] = updatedUser
            authRepository.updateCachedUser(updatedUser, markProfileSetupComplete = true)
            _currentUser.value = updatedUser
            updatedUser
        }
    }

    /**
     * Populates [friends] from accepted participants across all of the signed-in user's groups
     * (excluding self), enriching names/avatars from Firestore `users/{uid}` in batches when online.
     */
    override suspend fun refreshFriends(): Result<List<FlashUser>> = withContext(ioDispatcher) {
        runCatching {
            val currentUid = authRepository.currentUidOrNull()
                ?: throw CloudSyncError.AccountUnavailable()
            val groups = groupsProvider()

            val fallbackByUid = LinkedHashMap<String, Pair<String, String?>>()
            for (group in groups) {
                for (member in group.members) {
                    if (!member.isAccepted && !member.isOwner) continue
                    if (member.uid.isBlank() || member.uid == currentUid) continue
                    if (!fallbackByUid.containsKey(member.uid)) {
                        fallbackByUid[member.uid] = member.displayName to member.avatarUrl
                    }
                }
            }

            if (fallbackByUid.isEmpty()) {
                _friends.value = emptyList()
                return@runCatching emptyList()
            }

            val remoteAliases = fetchUserAliases(fallbackByUid.keys)
            val discovered = fallbackByUid.entries.map { (uid, fallback) ->
                val alias = remoteAliases[uid]
                val resolvedName = ProfileName.usable(alias?.displayName)
                    ?: ProfileName.usable(fallback.first)
                    ?: FALLBACK_MEMBER_NAME
                FlashUser(
                    uid = uid,
                    displayName = resolvedName,
                    email = alias?.email,
                    avatarUrl = alias?.avatarUrl ?: fallback.second,
                    localAvatarPath = alias?.localAvatarPath,
                    updatedAtEpochMs = alias?.updatedAtEpochMs ?: 0L,
                )
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })

            _friends.value = discovered
            discovered
        }.onFailure {
            _friends.value = emptyList()
        }
    }

    /**
     * Batch user-alias lookup shared by member grids and friend lists, chunked cleanly for
     * Firestore `whereIn` limits (chunks of 30) with local cache fallback.
     */
    suspend fun fetchUserAliases(uids: Set<String>): Map<String, FlashUser> = withContext(ioDispatcher) {
        val validUids = AccountIdentifier.validDistinct(uids)
        if (validUids.isEmpty()) return@withContext emptyMap()
        val result = LinkedHashMap<String, FlashUser>(validUids.size)
        for (uid in validUids) {
            localAliasCache[uid]?.let { result[uid] = it }
        }

        val useFirebase = FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()
        if (!useFirebase) {
            return@withContext result
        }

        val db = FirebaseFirestore.getInstance()
        for (chunk in validUids.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            runCatching {
                val querySnapshot = db.collection(CloudSchema.COLLECTION_USERS)
                    .whereIn(FieldPath.documentId(), chunk)
                    .get(Source.SERVER)
                    .await()
                for (doc in querySnapshot.documents) {
                    val uid = doc.id
                    val name = ProfileName.usable(doc.getString(CloudSchema.UserAliasKey.NAME.rawValue))
                        ?: ProfileName.PLACEHOLDER
                    val user = FlashUser(
                        uid = uid,
                        displayName = name,
                        email = doc.getString("email"),
                        avatarUrl = doc.getString(CloudSchema.UserAliasKey.AVATAR.rawValue)
                            ?: doc.getString("avatarUrl"),
                        updatedAtEpochMs = doc.getLong("updatedAtEpochMs") ?: 0L,
                    )
                    localAliasCache[uid] = user
                    result[uid] = user
                }
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Batch user alias lookup chunk failed: ${error.message}")
            }
        }
        result
    }

    /**
     * Seeds an alias in the local cache (useful for offline/demo mode and JVM tests).
     */
    fun cacheLocalAlias(user: FlashUser) {
        localAliasCache[user.uid] = user
    }

    companion object {
        private const val TAG = "CloudUserRepository"
        private const val FALLBACK_MEMBER_NAME = "Flashpaper Member"
        private const val FIRESTORE_WHERE_IN_LIMIT = 30
    }
}
