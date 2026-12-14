package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.google.firebase.firestore.FirebaseFirestore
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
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
}

/**
 * Single wiring entrypoint for `:app` assembling every `:core:cloud` repository,
 * reactive lifecycle observer, direct Firestore FCM device token registration,
 * reachability offline alert, and on-device Play Billing client.
 *
 * Talks directly to Google Drive, Firebase Auth, Firestore, FCM, and Google Play
 * Billing with zero intermediate API server (matching Apple CloudKit's architecture).
 * Works out of the box BOTH with full Firebase/GCP credentials (`google-services.json`) AND
 * in local/demo/emulator mode when Firebase is absent.
 */
class FlashpaperCloudContainer(
    context: Context,
    hapticsEngine: HapticsEngine? = null,
    sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    secretKeyStore: SecretKeyStore = AndroidKeyStoreSecretKeyStore(context),
    isAppInForeground: () -> Boolean = { true },
    enableBillingLocalFallback: Boolean = true,
    private val fcmTokenRegistrar: FcmDeviceTokenRegistrar? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    sharedHttpClient: OkHttpClient? = null,
    sharedHttpClientProvider: (() -> OkHttpClient)? = null,
) {
    private val appContext: Context = context.applicationContext
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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

    val preferencesRepository: DataStoreAppPreferencesRepository = DataStoreAppPreferencesRepository(
        dataStore = dataStore,
        sensorPreferencesStore = sensorPreferencesStore,
        scope = scope,
    )

    val authRepository: GoogleAuthRepository = GoogleAuthRepository(
        dataStore = dataStore,
        context = appContext,
        scope = scope,
        httpClientProvider = { cloudHttpClient },
    )

    val pkiRepository: CloudPkiRepository = CloudPkiRepository(
        secretKeyStore = secretKeyStore,
        currentUidProvider = { authRepository.currentUidOrNull() },
        isDemoSessionProvider = { authRepository.isDemoSession() },
        context = appContext,
    )

    val peerPush = PeerPush(
        context = appContext,
        keyStore = secretKeyStore,
        notifications = notificationHelper,
        scope = scope,
        ownedGroup = { id ->
            groupRepository.groups.value.singleOrNull { it.id == id && it.isOwned }
        },
        onInbox = { uid -> messageRepositoryRef?.loadLocalInbox(uid) },
        httpClientProvider = { cloudHttpClient },
    ) {
        if (FirebaseRuntime.isConfigured(appContext) && !authRepository.isDemoSession()) {
            com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
        } else null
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
        onGroupDeleted = peerPush::deleted,
        onGroupJoinedSync = {
            messageRepositoryRef?.syncInbox(silent = true, triggeredByPush = false)
        },
        scope = scope,
    )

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

    val billingRepository: PlayBillingRepository = PlayBillingRepository(
        dataStore = dataStore,
        context = appContext,
        enableLocalFallback = enableBillingLocalFallback,
        scope = scope,
    )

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

    private val pushDelegate = object : CloudPushSyncDelegate {
        override fun onPeerPushReceived(payload: Map<String, String>) = peerPush.receive(payload)

        override suspend fun onFcmTokenRefreshed(token: String) {
            if (authRepository.currentUidOrNull() != null) {
                registerFcmDeviceToken(token)
                peerPush.refresh()
            }
        }

        override suspend fun onSilentInboxSyncRequested(payload: Map<String, String>) {
            FlashpaperMessagingService.runConcurrentPushSync(
                groupRepository = groupRepository,
                messageRepository = messageRepository,
            )
        }

        override suspend fun onInvitePushReceived(groupName: String, inviteUrl: String) {
            groupRepository.enqueuePendingInvite(inviteUrl)
            if (!isAppInForeground()) {
                notificationHelper.showInviteNotification(groupName = groupName, inviteUrl = inviteUrl)
            }
        }
    }

    init {
        CloudPushBridge.register(pushDelegate)

        scope.launch(Dispatchers.IO) {
            MediaStoragePaths.ensureDirectories(rootDir)
            FirebaseRuntime.installAppCheckIfConfigured(appContext)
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
        val uid = authRepository.currentUidOrNull()
            ?: return@withContext Result.failure(CloudSyncError.AccountUnavailable())
        val deviceId = fcmDeviceDocumentId(trimmedToken)
        val now = clockMs()
        runCatching {
            val overrideRegistrar = fcmTokenRegistrar
            if (overrideRegistrar != null) {
                overrideRegistrar.registerDeviceToken(
                    uid = uid,
                    deviceId = deviceId,
                    fcmToken = trimmedToken,
                    updatedAtEpochMs = now,
                )
            } else if (FirebaseRuntime.isConfigured(appContext) && !authRepository.isDemoSession()) {
                val payload = hashMapOf<String, Any>(
                    "deviceId" to deviceId,
                    "uid" to uid,
                    "fcmToken" to trimmedToken,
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
            deviceId
        }
    }

    fun close() {
        CloudPushBridge.unregister(pushDelegate)
        reachabilityMonitor.stop()
        billingRepository.release()
        scope.cancel()
    }

    companion object {
        private const val HEX_CHARS = "0123456789abcdef"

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
