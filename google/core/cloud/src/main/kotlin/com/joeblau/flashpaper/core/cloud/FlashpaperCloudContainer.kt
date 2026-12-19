package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import coil3.imageLoader
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.SetOptions
import com.joeblau.flashpaper.core.crypto.AndroidKeyStoreSecretKeyStore
import com.joeblau.flashpaper.core.crypto.SecretKeyStore
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Pluggable persistence hook for registering FCM device tokens under
 * `users/{uid}/devices/{sha256(token)}` (defaults to direct Cloud Firestore writes
 * when Firebase is configured, and injectable in unit tests).
 */
fun interface FcmDeviceTokenRegistrar {
    suspend fun registerDeviceToken(
        uid: String,
        deviceId: String,
        fcmToken: String,
        updatedAtEpochMs: Long,
    )

    suspend fun unregisterDeviceToken(uid: String, deviceId: String) = Unit
}

/**
 * Single wiring entrypoint for `:app` assembling every `:core:cloud` repository,
 * reactive lifecycle observer, direct Firestore FCM device token registration,
 * and offline alerts.
 * Works out of the box BOTH with full Firebase/GCP credentials (`google-services.json`) AND
 * in local/demo/emulator mode when Firebase is absent.
 */
class FlashpaperCloudContainer(
    context: Context,
    hapticsEngine: HapticsEngine? = null,
    sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    secretKeyStore: SecretKeyStore = AndroidKeyStoreSecretKeyStore(context),
    isAppInForeground: () -> Boolean = { true },
    private val fcmTokenRegistrar: FcmDeviceTokenRegistrar? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    sharedHttpClient: OkHttpClient? = null,
    sharedHttpClientProvider: (() -> OkHttpClient)? = null,
    firebaseIdentityBackend: FirebaseIdentityBackend? = null,
) {
    private val appContext: Context = context.applicationContext
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pushIdentityMutex = Mutex()
    private val dataStore: DataStore<Preferences> = FlashpaperCloudDataStore.get(appContext)
    private val rootDir: File = appContext.filesDir
    private val cloudHttpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        sharedHttpClient ?: sharedHttpClientProvider?.invoke() ?: OkHttpClient()
    }

    val notificationHelper: NotificationHelper = NotificationHelper(
        context = appContext,
        scope = scope,
        isAppInForeground = isAppInForeground,
    )

    val authRepository: GoogleAuthRepository = GoogleAuthRepository(
        dataStore = dataStore,
        context = appContext,
        scope = scope,
        httpClientProvider = { cloudHttpClient },
        firebaseIdentityBackend = firebaseIdentityBackend,
    )

    val preferencesRepository: DataStoreAppPreferencesRepository = DataStoreAppPreferencesRepository(
        dataStore = dataStore,
        sensorPreferencesStore = sensorPreferencesStore,
        scope = scope,
        authState = authRepository.authState,
    )

    private var peerPushRef: PeerPush? = null

    val pkiRepository: CloudPkiRepository = CloudPkiRepository(
        secretKeyStore = secretKeyStore,
        currentUidProvider = { authRepository.currentUidOrNull() },
        isDemoSessionProvider = { authRepository.isDemoSession() },
        context = appContext,
        onBeforeKeysReset = { peerPushRef?.revokeAllForKeyReset() },
        hasLegacyPeerRoutes = { peerPushRef?.hasLegacyPeers() == true },
        onGraceRotationCompleted = { peerPushRef?.refresh() },
        onLegacyGraceExpired = { peerPushRef?.revokeLegacyRoutes() },
    )

    val peerPush = PeerPush(
        authState = authRepository.authState,
        context = appContext,
        keyStore = secretKeyStore,
        notifications = notificationHelper,
        scope = scope,
        ownedGroup = { id -> findOwnedGroup(groupRepository.groups.value, id) },
        onInbox = { uid -> messageRepositoryRef?.loadLocalInbox(uid) },
        httpClientProvider = { cloudHttpClient },
        onNotificationsChanged = { uid, alertNewArrival ->
            messageRepositoryRef?.reconcileInboxNotifications(alertNewArrival = alertNewArrival, uid = uid)
        },
        uid = {
            if (FirebaseRuntime.isConfigured(appContext) && !authRepository.isDemoSession()) {
                com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
            } else null
        },
    ).also {
        peerPushRef = it
    }

    // Wire circular callback safely via lambda indirection.
    private var messageRepositoryRef: CloudMessageRepository? = null

    val groupRepository: CloudGroupRepository = CloudGroupRepository(
        dataStore = dataStore,
        rootDir = rootDir,
        authRepository = authRepository,
        pkiRepository = pkiRepository,
        secretKeyStore = secretKeyStore,
        hapticsEngine = hapticsEngine,
        context = appContext,
        peerPush = peerPush,
        onGroupDeleted = { uid, groupId ->
            peerPush.deleted(uid, groupId)
            scope.launch { messageRepositoryRef?.collectDeliveredFiles(uid, deletedGroupId = groupId) }
        },
        onGroupJoinedSync = {
            messageRepositoryRef?.syncInbox(silent = true, triggeredByPush = false)
        },
        scope = scope,
    ).also {
        wireCameraTileRenames(peerPush, sensorPreferencesStore, it)
    }

    val userRepository: CloudUserRepository = CloudUserRepository(
        authRepository = authRepository,
        rootDir = rootDir,
        groupsProvider = { groupRepository.groups.value },
        context = appContext,
        scope = scope,
    )

    val messageRepository: CloudMessageRepository = CloudMessageRepository(
        dataStore = dataStore,
        rootDir = rootDir,
        authRepository = authRepository,
        pkiRepository = pkiRepository,
        groupsProvider = { groupRepository.groups.value },
        hapticsEngine = hapticsEngine,
        notificationHelper = notificationHelper,
        peerPush = peerPush,
        isAppInForeground = isAppInForeground,
        context = appContext,
        scope = scope,
    ).also {
        messageRepositoryRef = it
    }

    val reachabilityMonitor: NetworkReachabilityMonitor = NetworkReachabilityMonitor(
        context = appContext,
        onStatusTransition = { _, current ->
            if (current == ReachabilityStatus.OFFLINE) {
                notificationHelper.scheduleNoConnectivityAlert()
            } else if (current.isOnline) {
                notificationHelper.cancelNoConnectivityAlert()
                scope.launch {
                    groupRepository.processPendingInvites()
                }
            }
        },
    )

    private val peerPushProcessor = PeerPushProcessor(
        awaitSessionRestored = { authRepository.awaitSessionRestored() },
        receive = { payload -> peerPush.receive(payload) },
        followUps = PeerPushFollowUpRunner(scope),
    )

    private val pushDelegate = object : CloudPushSyncDelegate {
        override fun isAppInForeground(): Boolean = isAppInForeground.invoke()

        override suspend fun awaitPeerPushReady() = peerPushProcessor.awaitReady()

        override suspend fun onPeerPushReceived(payload: Map<String, String>): PeerPushReceiveResult =
            peerPushProcessor.onPeerPushReceived(payload)

        override suspend fun awaitPeerPushFollowUps(timeoutMs: Long): Boolean =
            peerPushProcessor.awaitFollowUps(timeoutMs)

        override suspend fun onPeerMediaBackgroundSyncRequested(
            peerId: String?,
            expectedMediaId: String?,
            timeoutMs: Long,
        ): Boolean {
            authRepository.awaitSessionRestored()
            return peerPush.syncMediaInBackground(
                peerId = peerId,
                expectedMediaId = expectedMediaId,
                timeoutMs = timeoutMs,
            )
        }

        override suspend fun onFcmTokenRefreshed(token: String) {
            val state = authRepository.awaitSessionRestored()
            if (state is AuthState.SignedIn) {
                registerFcmDeviceToken(token)
                peerPush.refresh()
            }
        }

        override suspend fun onSilentInboxSyncRequested(payload: Map<String, String>): Boolean {
            val result = FlashpaperMessagingService.runConcurrentPushSync(
                authRepository = authRepository,
                groupRepository = groupRepository,
                messageRepository = messageRepository,
                targetGroupId = payload[FlashpaperMessagingService.KEY_GROUP_ID],
                targetAccountUid = payload[FlashpaperMessagingService.KEY_RECIPIENT_UID],
            )
            // A push for another account is handled by dropping it: no retry worker, no placeholder.
            return result.isSuccess || result.exceptionOrNull() is PushRecipientMismatch
        }

        override suspend fun onInvitePushReceived(groupName: String, inviteUrl: String) {
            authRepository.awaitSessionRestored()
            groupRepository.enqueuePendingInvite(inviteUrl)
            if (!isAppInForeground()) {
                notificationHelper.showInviteNotification(groupName = groupName, inviteUrl = inviteUrl)
            }
        }

        override fun onSyncFallbackPlaceholderRequested(recordType: String?) {
            notificationHelper.showPendingSyncPlaceholder(recordType)
        }

        override fun onSyncFallbackExhausted() {
            notificationHelper.clearPendingSyncPlaceholder()
        }
    }

    init {
        authRepository.accountDeletionHandler = { deleteAccount() }
        authRepository.accountIdentityChangeHandler = { retirePushRoutesForIdentityChange() }
        CloudPushBridge.register(pushDelegate)

        scope.launch(Dispatchers.IO) {
            MediaStoragePaths.ensureDirectories(rootDir)
            FirebaseRuntime.installAppCheckIfConfigured(appContext)
        }

        scope.launch {
            groupRepository.groups.collect { groups ->
                peerPush.syncGroupTitles(groups)
                if (groups.any { it.isOwned }) peerPush.retryLinkRequests()
            }
        }

        // Mirror AppDelegate.configureStreams(): bootstrap keys, sync groups/inbox, auto-flush, and register FCM token.
        scope.launch {
            authRepository.authState.collect { state ->
                if (state is AuthState.SignedIn) {
                    MediaStoragePaths.ensureDirectories(rootDir, state.user.uid)
                    // Google Drive consent precedes the signed-in bootstrap in FlashpaperAppRoot.
                    if (authRepository.isDemoSession()) {
                        pkiRepository.ensureKeysBootstrapped()
                        groupRepository.processPendingInvites()
                        messageRepository.autoFlushExpiredMessagesIfEnabled()
                    }
                    CloudPushBridge.fetchCurrentTokenIfConfigured(appContext)?.let { token ->
                        registerFcmDeviceToken(token)
                        peerPush.refresh()
                    }
                }
            }
        }
    }

    /**
     * Registers the device's FCM token directly into Cloud Firestore at
     * `users/{uid}/devices/{sha256(token)}` when Firebase is configured and the user is signed in.
     * No intermediate HTTP server is involved.
     */
    suspend fun registerFcmDeviceToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) {
            return@withContext Result.failure(CloudSyncError.ValidationError("FCM token must not be blank."))
        }
        pushIdentityMutex.withLock {
            val uid = authRepository.currentUidOrNull()
                ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())
            val deviceId = fcmDeviceDocumentId(trimmedToken)
            val now = clockMs()
            runCatching {
                writeFcmDeviceToken(uid, deviceId, trimmedToken, now)
                if (authRepository.currentUidOrNull() != uid) {
                    runCatching { deleteFcmDeviceToken(uid, deviceId) }
                    throw CloudSyncError.AccountUnavailable()
                }
                deviceId
            }
        }
    }

    private suspend fun writeFcmDeviceToken(uid: String, deviceId: String, token: String, now: Long) {
        val overrideRegistrar = fcmTokenRegistrar
        if (overrideRegistrar != null) {
            overrideRegistrar.registerDeviceToken(uid, deviceId, token, now)
        } else if (FirebaseRuntime.isConfigured(appContext) && !authRepository.isDemoSession()) {
            val payload = hashMapOf<String, Any>(
                "deviceId" to deviceId,
                "uid" to uid,
                "fcmToken" to token,
                "platform" to "android",
                "updatedAtEpochMs" to now,
            )
            FirebaseFirestore.getInstance()
                .collection(CloudSchema.COLLECTION_USERS)
                .document(uid)
                .collection(CloudSchema.SUBCOLLECTION_DEVICES)
                .document(deviceId)
                .set(payload, SetOptions.merge())
                .await()
        }
    }

    private suspend fun deleteFcmDeviceToken(uid: String, deviceId: String) {
        val overrideRegistrar = fcmTokenRegistrar
        if (overrideRegistrar != null) {
            overrideRegistrar.unregisterDeviceToken(uid, deviceId)
        } else if (FirebaseRuntime.isConfigured(appContext) && !authRepository.isDemoSession()) {
            FirebaseFirestore.getInstance()
                .collection(CloudSchema.COLLECTION_USERS)
                .document(uid)
                .collection(CloudSchema.SUBCOLLECTION_DEVICES)
                .document(deviceId)
                .delete()
                .await()
        }
    }

    private suspend fun retirePushRoutesForIdentityChange() = pushIdentityMutex.withLock {
        val uid = authRepository.currentUidOrNull() ?: return@withLock
        runCatching { peerPush.revokeAllForIdentityChange() }
        val token = CloudPushBridge.latestFcmToken
            ?: CloudPushBridge.fetchCurrentTokenIfConfigured(appContext)
        if (!token.isNullOrBlank()) {
            runCatching { deleteFcmDeviceToken(uid, fcmDeviceDocumentId(token)) }
        }
    }

    /**
     * Permanently deletes the signed-in Flashpaper account, cloud records, personal Drive
     * app data, paired notification routes, cryptographic keys, and local device state.
     */
    suspend fun deleteAccount(
        reauthenticate: (suspend () -> Result<Unit>)? = null,
        onLocalCleanup: (suspend (uid: String) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        authRepository.deleteAccountInternal(
            beforeAuthDelete = { uid, useFirebase ->
                // 1. Resolve and reconcile the complete authoritative group inventory.
                val groups = groupRepository.loadGroupsForAccountDeletion(uid)
                for (group in groups) {
                    val result = if (group.isOwned || group.ownerUid == uid) {
                        groupRepository.deleteGroup(group.id)
                    } else {
                        groupRepository.leaveGroup(group.id)
                    }
                    result.getOrThrow()
                }
                check(groupRepository.loadGroupsForAccountDeletion(uid).isEmpty()) {
                    "Some cloud groups could not be removed. Account deletion was stopped."
                }

                // 2. Delete eligible undownloaded messages and all local peer transfer state.
                val flush = messageRepository.flushUndownloadedMessages(
                    window = MessageFlushWindow.ALL,
                ).getOrThrow()
                if (flush.failedCount != 0) {
                    throw IOException("Some cloud messages could not be deleted. Account deletion was stopped.")
                }
                peerPush.deleteLocalTransferDataForAccount(uid)
                for (peerId in peerPush.contacts().names.keys.toList()) {
                    peerPush.unpair(peerId)
                }
                peerPush.revokeAllForKeyReset()

                // 3. Delete cloud and local PKI keys.
                pkiRepository.deleteKeysForAccount(uid)

                // 4. Delete Firestore user records, device registrations, and Drive app data.
                if (useFirebase) {
                    val db = FirebaseFirestore.getInstance()
                    val userRef = db.collection(CloudSchema.COLLECTION_USERS).document(uid)
                    val devicesRef = userRef.collection(CloudSchema.SUBCOLLECTION_DEVICES)
                    val devices = devicesRef.get(Source.SERVER).await()
                    for (doc in devices.documents) doc.reference.delete().await()
                    check(devicesRef.get(Source.SERVER).await().isEmpty) {
                        "Device registrations could not be removed."
                    }

                    val publicMessages = db.collection(CloudSchema.COLLECTION_PUBLIC_MESSAGES)
                    val sentPublic = publicMessages.whereEqualTo("creatorUid", uid).get(Source.SERVER).await()
                    for (doc in sentPublic.documents) {
                        if (!doc.id.startsWith("movie-")) doc.reference.delete().await()
                    }
                    val receivedByRecordName = publicMessages
                        .whereEqualTo(CloudSchema.MessageKey.RECIPIENT_RECORD_NAME.rawValue, uid)
                        .get(Source.SERVER)
                        .await()
                    for (doc in receivedByRecordName.documents) doc.reference.delete().await()
                    val receivedPublic = publicMessages.whereEqualTo("recipientUid", uid).get(Source.SERVER).await()
                    for (doc in receivedPublic.documents) doc.reference.delete().await()

                    userRef.delete().await()
                    check(!userRef.get(Source.SERVER).await().exists()) {
                        "The cloud profile could not be removed."
                    }
                    for (entry in authRepository.drive.groupIndex(uid)) {
                        authRepository.drive.delete(uid, entry.id)
                    }
                    for (entry in authRepository.drive.deliveries(uid)) {
                        authRepository.drive.delete(uid, entry.id)
                    }
                    check(authRepository.drive.groupIndex(uid).isEmpty()) {
                        "Some private Drive files could not be removed."
                    }
                    check(authRepository.drive.deliveries(uid).isEmpty()) {
                        "Some Drive deliveries could not be removed."
                    }
                }

                // 5. Verify local account media, icons, invitations, and image caches are gone.
                deleteRequired(MediaStoragePaths.inboxDirectory(rootDir, uid))
                deleteRequired(MediaStoragePaths.outboxDirectory(rootDir, uid))
                deleteRequired(MediaStoragePaths.encryptedOutboxDirectory(rootDir, uid))
                deleteRequired(File(MediaStoragePaths.avatarsDirectory(rootDir), "$uid.jpg"))
                for (group in groups) {
                    deleteRequired(File(MediaStoragePaths.groupIconsDirectory(rootDir), "${group.id}.png"))
                }
                groupRepository.invitationInbox.clearForAccount(uid)
                appContext.imageLoader.memoryCache?.clear()
                appContext.imageLoader.diskCache?.clear()
                deleteRequired(File(appContext.cacheDir, "FlashpaperDrafts"))
                onLocalCleanup?.invoke(uid)
            },
            reauthenticate = reauthenticate,
        )
    }

    fun close() {
        CloudPushBridge.unregister(pushDelegate)
        authRepository.accountDeletionHandler = null
        authRepository.accountIdentityChangeHandler = null
        authRepository.close()
        reachabilityMonitor.stop()
        scope.cancel()
    }

    companion object {
        private const val HEX_CHARS = "0123456789abcdef"

        internal fun deleteRequired(file: File) {
            if (file.exists() && !file.deleteRecursively()) {
                throw IOException("Unable to delete local account data at ${file.name}.")
            }
            if (file.exists()) throw IOException("Local account data remains at ${file.name}.")
        }

        /**
         * Computes the deterministic Firestore document ID (`sha256(token)` lowercase hex)
         * for `users/{uid}/devices/{deviceId}`.
         */
        fun fcmDeviceDocumentId(token: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(token.trim().toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (byte in digest) {
                    val value = byte.toInt() and 0xFF
                    append(HEX_CHARS[value ushr 4])
                    append(HEX_CHARS[value and 0x0F])
                }
            }
        }
    }
}
