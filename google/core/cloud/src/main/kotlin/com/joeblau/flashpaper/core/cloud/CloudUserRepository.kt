package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.ProfileName
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** Test seam for the fresh server alias read; `null` uses Firestore with [Source.SERVER]. */
    private val serverAliasFetcher: (suspend (uids: List<String>) -> List<FlashUser>)? = null,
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
    private val profileMutex = Mutex()

    /** Writes the private local avatar copy; replaceable so tests can interleave account changes. */
    internal var avatarFileWriter: suspend (File, ByteArray) -> Unit = { file, bytes ->
        MediaStoragePaths.writeAtomically(file, bytes)
    }

    init {
        scope.launch {
            var previousAccountUid: String? = null
            authRepository.authState.collect { state ->
                if (state is AuthState.Loading) return@collect
                val user = (state as? AuthState.SignedIn)?.user
                val nextUid = user?.uid
                if (nextUid != previousAccountUid) {
                    _friends.value = emptyList()
                    previousAccountUid = nextUid
                }
                _currentUser.value = user
                if (user != null) {
                    localAliasCache[user.uid] = user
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
     * Stores the private Drive avatar for [user] under a revisioned, content-addressed path under
     * `avatars/<uid>/` so path-keyed image caches across every UI surface always invalidate cleanly.
     * Serialized with [profileMutex] and committed via compare-and-swap against [updateProfile].
     */
    internal suspend fun applyRestoredPrivateAvatar(user: FlashUser, avatar: ByteArray?) = withContext(ioDispatcher) {
        profileMutex.withLock {
            if (authRepository.currentUserOrNull() != user) return@withLock
            if (avatar == null) {
                val existingLocalPath = user.localAvatarPath
                if (user.avatarUrl == null && existingLocalPath != null) {
                    val existingFile = File(existingLocalPath)
                    if (existingFile.exists() && !existingFile.delete()) return@withLock
                    val updated = authRepository.updateCachedUser(
                        user = user.copy(localAvatarPath = null),
                        markProfileSetupComplete = false,
                        expectedPreviousUser = user,
                    )
                    if (updated) {
                        MediaStoragePaths.deleteSupersededAvatars(rootDir, user.uid, keepFile = null)
                    }
                }
                return@withLock
            }
            if (avatar.size > Constants.AVATAR_MAX_BYTES) return@withLock
            val existingFile = user.localAvatarPath?.takeIf { it.isNotBlank() }?.let(::File)
            val bytesUnchanged = existingFile != null &&
                existingFile.isFile &&
                runCatching { existingFile.readBytes().contentEquals(avatar) }.getOrDefault(false)
            val targetFile = if (bytesUnchanged) {
                existingFile!!
            } else {
                val nextRevision = maxOf(clockMs(), user.updatedAtEpochMs + 1L)
                MediaStoragePaths.avatarFile(rootDir, user.uid, nextRevision, avatar).also { file ->
                    MediaStoragePaths.writeAtomically(file, avatar)
                }
            }
            val updated = user.copy(
                localAvatarPath = targetFile.absolutePath,
                avatarUrl = null,
                updatedAtEpochMs = if (bytesUnchanged) {
                    user.updatedAtEpochMs
                } else {
                    maxOf(clockMs(), user.updatedAtEpochMs + 1L)
                },
            )
            if (user != updated) {
                val committed = authRepository.updateCachedUser(
                    user = updated,
                    markProfileSetupComplete = false,
                    expectedPreviousUser = user,
                )
                if (committed) {
                    if (!bytesUnchanged) {
                        MediaStoragePaths.deleteSupersededAvatars(rootDir, user.uid, keepFile = targetFile)
                    }
                } else if (!bytesUnchanged) {
                    runCatching { targetFile.delete() }
                }
            }
        }
    }

    /**
     * Atomically updates display name and optional avatar bytes (EXIF-upright, <= 256×256, <= 32,000 B JPEG).
     * Mirrors Apple's `CKContainer.updateUser`: outgoing tap metadata and local cache update ONLY
     * after cloud persistence succeeds, serialized with [profileMutex] against background restores.
     */
    override suspend fun updateProfile(
        displayName: String,
        avatarBytes: ByteArray?,
    ): Result<FlashUser> = withContext(ioDispatcher) {
        profileMutex.withLock {
            try {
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

                val now = if (processedAvatarBytes != null) {
                    maxOf(clockMs(), activeUser.updatedAtEpochMs + 1L)
                } else {
                    clockMs()
                }
                val useFirebase = authRepository.isFirebaseAvailable && !authRepository.isDemoSession()
                val targetAvatarFile = processedAvatarBytes?.let { bytes ->
                    MediaStoragePaths.avatarFile(rootDir, activeUser.uid, now, bytes)
                }
                var remoteAvatarUrl = activeUser.avatarUrl
                var previousDriveAvatar: ByteArray? = null
                var driveAvatarChanged = false
                var firestoreProfileChanged = false
                var localAvatarChanged = false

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
                        authRepository.mergeUserProfile(activeUser.uid, updates)
                        firestoreProfileChanged = true
                    } else if (targetAvatarFile != null && (remoteAvatarUrl == null || remoteAvatarUrl.startsWith("file:"))) {
                        remoteAvatarUrl = targetAvatarFile.toURI().toString()
                    }

                    if (authRepository.currentUidOrNull() != activeUser.uid) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                    }
                    if (processedAvatarBytes != null && targetAvatarFile != null) {
                        localAvatarChanged = true
                        avatarFileWriter(targetAvatarFile, processedAvatarBytes)
                    }

                    val updatedUser = activeUser.copy(
                        displayName = cleanName,
                        avatarUrl = remoteAvatarUrl,
                        localAvatarPath = targetAvatarFile?.absolutePath ?: activeUser.localAvatarPath,
                        updatedAtEpochMs = now,
                    )
                    if (!authRepository.updateCachedUser(
                            user = updatedUser,
                            markProfileSetupComplete = true,
                            expectedPreviousUser = activeUser,
                        )
                    ) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during profile save.")
                    }
                    if (targetAvatarFile != null) {
                        MediaStoragePaths.deleteSupersededAvatars(rootDir, activeUser.uid, keepFile = targetAvatarFile)
                    }
                    localAliasCache[updatedUser.uid] = updatedUser
                    _currentUser.value = updatedUser
                    Result.success(updatedUser)
                } catch (error: Throwable) {
                    // Run compensating Firestore, Drive, and local avatar rollbacks inside NonCancellable
                    // so coroutine cancellation mid-save cannot leave split cloud/local profile state (F202).
                    withContext(NonCancellable) {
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
                                authRepository.mergeUserProfile(activeUser.uid, restored)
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
                        if (localAvatarChanged && targetAvatarFile != null) {
                            // Because new revisions write to a distinct filename, rollback simply removes
                            // the unsaved revision file while leaving the previous avatar untouched.
                            val rollback = runCatching {
                                if (targetAvatarFile.exists() && !targetAvatarFile.delete()) {
                                    throw java.io.IOException("Unable to remove the unsaved profile photo.")
                                }
                            }
                            rollback.exceptionOrNull()?.let(error::addSuppressed)
                        }
                    }
                    throw error
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
        }
    }

    /**
     * Populates [friends] from accepted participants across all of the signed-in user's groups
     * (excluding self), enriching names/avatars from Firestore `users/{uid}` in batches when online.
     */
    override suspend fun refreshFriends(): Result<List<FlashUser>> = withContext(ioDispatcher) {
        val currentUid = authRepository.currentUidOrNull()
            ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())
        try {
            val groups = groupsProvider()

            val fallbackByUid = LinkedHashMap<String, Pair<String, String?>>()
            for (group in groups) {
                for (member in group.members) {
                    if (!member.isAccepted && !member.isOwner) continue
                    if (member.uid.isBlank() || member.uid == currentUid) continue
                    if (!fallbackByUid.containsKey(member.uid)) {
                        fallbackByUid[member.uid] = member.displayName to AvatarUrlSecurity.sanitizeRemoteAvatarUrl(member.avatarUrl)
                    }
                }
            }

            if (fallbackByUid.isEmpty()) {
                if (authRepository.currentUidOrNull() != currentUid) {
                    return@withContext Result.failure(CloudSyncError.AccountUnavailable())
                }
                _friends.value = emptyList()
                return@withContext Result.success(emptyList())
            }

            val remoteAliases = fetchUserAliases(fallbackByUid.keys)
            if (authRepository.currentUidOrNull() != currentUid) {
                return@withContext Result.failure(CloudSyncError.AccountUnavailable())
            }
            val discovered = fallbackByUid.entries.map { (uid, fallback) ->
                val alias = remoteAliases[uid]
                val resolvedName = ProfileName.usable(alias?.displayName)
                    ?: ProfileName.usable(fallback.first)
                    ?: FALLBACK_MEMBER_NAME
                FlashUser(
                    uid = uid,
                    displayName = resolvedName,
                    email = alias?.email,
                    avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(alias?.avatarUrl) ?: fallback.second,
                    localAvatarPath = alias?.localAvatarPath,
                    updatedAtEpochMs = alias?.updatedAtEpochMs ?: 0L,
                )
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })

            if (authRepository.currentUidOrNull() != currentUid) {
                return@withContext Result.failure(CloudSyncError.AccountUnavailable())
            }
            _friends.value = discovered
            Result.success(discovered)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (authRepository.currentUidOrNull() == currentUid) {
                _friends.value = emptyList()
            }
            Result.failure(error)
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

        // Identity is always read fresh from the server. A failed read keeps the explicit local cache
        // instead of letting the Firestore SDK silently answer from its own stale offline cache.
        val fetchFromServer: suspend (List<String>) -> List<FlashUser> = serverAliasFetcher
            ?: if (FirebaseRuntime.isConfigured(context) && !authRepository.isDemoSession()) {
                { chunk -> fetchServerAliases(chunk) }
            } else {
                return@withContext result
            }
        for (chunk in validUids.chunked(FIRESTORE_WHERE_IN_LIMIT)) {
            runCatching { fetchFromServer(chunk) }.onSuccess { users ->
                for (user in users) {
                    if (user.uid !in chunk) continue
                    localAliasCache[user.uid] = user
                    result[user.uid] = user
                }
            }.onFailure { error ->
                FirebaseRuntime.safeLogWarn(TAG, "Batch user alias lookup chunk failed: ${error.message}")
            }
        }
        result
    }

    private suspend fun fetchServerAliases(chunk: List<String>): List<FlashUser> =
        FirebaseFirestore.getInstance().collection(CloudSchema.COLLECTION_USERS)
            .whereIn(FieldPath.documentId(), chunk)
            .get(Source.SERVER)
            .await()
            .documents
            .map { doc ->
                FlashUser(
                    uid = doc.id,
                    displayName = ProfileName.usable(doc.getString(CloudSchema.UserAliasKey.NAME.rawValue))
                        ?: ProfileName.PLACEHOLDER,
                    email = doc.getString("email"),
                    avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(
                        doc.getString(CloudSchema.UserAliasKey.AVATAR.rawValue)
                            ?: doc.getString("avatarUrl"),
                    ),
                    updatedAtEpochMs = doc.getLong("updatedAtEpochMs") ?: 0L,
                )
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
