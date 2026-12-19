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
        val avatar = authRepository.drive.read(uid, "avatar")
        applyRestoredPrivateAvatar(user, avatar)
    }

    /**
     * Stores the private Drive avatar for [user]. New bytes always land at the same
     * `avatars/<uid>.jpg` path, so the profile revision is bumped whenever they change: image
     * caches keyed by path alone would otherwise keep showing the replaced photo.
     */
    internal suspend fun applyRestoredPrivateAvatar(user: FlashUser, avatar: ByteArray?) = withContext(ioDispatcher) {
        if (authRepository.currentUserOrNull() != user) return@withContext
        val file = File(MediaStoragePaths.avatarsDirectory(rootDir), "${user.uid}.jpg")
        if (avatar == null) {
            if (user.avatarUrl == null && user.localAvatarPath != null) {
                if (file.exists() && !file.delete()) return@withContext
                authRepository.updateCachedUser(
                    user.copy(localAvatarPath = null),
                    markProfileSetupComplete = false,
                )
            }
            return@withContext
        }
        if (avatar.size > 32 * 1024) return@withContext
        val bytesUnchanged = file.isFile && runCatching { file.readBytes().contentEquals(avatar) }.getOrDefault(false)
        if (!bytesUnchanged) {
            MediaStoragePaths.writeAtomically(file, avatar)
        }
        val updated = user.copy(
            localAvatarPath = file.absolutePath,
            avatarUrl = null,
            updatedAtEpochMs = if (bytesUnchanged) {
                user.updatedAtEpochMs
            } else {
                maxOf(clockMs(), user.updatedAtEpochMs + 1)
            },
        )
        if (user != updated) {
            authRepository.updateCachedUser(updated, markProfileSetupComplete = false)
        }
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
            val useFirebase = FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()
            val targetAvatarFile = processedAvatarBytes?.let {
                File(MediaStoragePaths.avatarsDirectory(rootDir), "${activeUser.uid}.jpg")
            }
            var remoteAvatarUrl = activeUser.avatarUrl
            var previousDriveAvatar: ByteArray? = null
            var driveAvatarChanged = false
            var firestoreProfileChanged = false

            try {
                if (useFirebase) {
                    if (processedAvatarBytes != null) {
                        previousDriveAvatar = authRepository.drive.read(activeUser.uid, "avatar")
                        if (authRepository.currentUidOrNull() != activeUser.uid) {
                            throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                        }
                        authRepository.drive.put(activeUser.uid, "avatar", processedAvatarBytes)
                        driveAvatarChanged = true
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
                    if (authRepository.currentUidOrNull() != activeUser.uid) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                    }
                    FirebaseFirestore.getInstance()
                        .collection(CloudSchema.COLLECTION_USERS)
                        .document(activeUser.uid)
                        .set(updates, SetOptions.merge())
                        .await()
                    firestoreProfileChanged = true
                } else if (targetAvatarFile != null && remoteAvatarUrl == null) {
                    remoteAvatarUrl = targetAvatarFile.toURI().toString()
                }

                if (authRepository.currentUidOrNull() != activeUser.uid) {
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                }
                if (processedAvatarBytes != null && targetAvatarFile != null) {
                    MediaStoragePaths.writeAtomically(targetAvatarFile, processedAvatarBytes)
                }

                val updatedUser = activeUser.copy(
                    displayName = cleanName,
                    avatarUrl = remoteAvatarUrl,
                    localAvatarPath = targetAvatarFile?.absolutePath ?: activeUser.localAvatarPath,
                    updatedAtEpochMs = now,
                )
                if (!authRepository.updateCachedUser(updatedUser, markProfileSetupComplete = true)) {
                    throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                }
                localAliasCache[updatedUser.uid] = updatedUser
                _currentUser.value = updatedUser
                updatedUser
            } catch (error: Throwable) {
                if (firestoreProfileChanged) {
                    val rollback = runCatching {
                        val restored = hashMapOf<String, Any?>(
                            "uid" to activeUser.uid,
                            CloudSchema.UserAliasKey.NAME.rawValue to activeUser.displayName,
                            CloudSchema.UserAliasKey.CREATOR.rawValue to activeUser.uid,
                            CloudSchema.UserAliasKey.AVATAR.rawValue to (
                                activeUser.avatarUrl ?: com.google.firebase.firestore.FieldValue.delete()
                                ),
                            "updatedAtEpochMs" to activeUser.updatedAtEpochMs,
                        )
                        FirebaseFirestore.getInstance()
                            .collection(CloudSchema.COLLECTION_USERS)
                            .document(activeUser.uid)
                            .set(restored, SetOptions.merge())
                            .await()
                    }
                    rollback.exceptionOrNull()?.let(error::addSuppressed)
                }
                if (driveAvatarChanged) {
                    val rollback = runCatching {
                        if (previousDriveAvatar == null) {
                            authRepository.drive.remove(activeUser.uid, "avatar")
                        } else {
                            authRepository.drive.put(activeUser.uid, "avatar", requireNotNull(previousDriveAvatar))
                        }
                    }
                    rollback.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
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
