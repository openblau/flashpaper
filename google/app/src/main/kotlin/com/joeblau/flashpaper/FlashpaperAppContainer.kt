package com.joeblau.flashpaper

import android.app.Activity
import android.content.Context
import com.joeblau.flashpaper.core.cloud.CloudPushBridge
import com.joeblau.flashpaper.core.cloud.FlashpaperCloudContainer
import com.joeblau.flashpaper.core.crypto.AndroidKeyStoreSecretKeyStore
import com.joeblau.flashpaper.core.haptics.AndroidHapticsEngine
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.music.AppPreferencesMusicPreferenceStore
import com.joeblau.flashpaper.core.music.KeystoreSpotifyTokenStore
import com.joeblau.flashpaper.core.music.LocalMediaControllerSpotifyBridge
import com.joeblau.flashpaper.core.music.MusicProviderCoordinator
import com.joeblau.flashpaper.core.music.SpotifyAuthAndApiClient
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import com.joeblau.flashpaper.core.sensors.CaptureSensorCoordinator
import com.joeblau.flashpaper.core.sensors.GoogleWeatherClient
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import com.joeblau.flashpaper.core.sensors.LocationSensor
import com.joeblau.flashpaper.core.sensors.MotionSensor
import com.joeblau.flashpaper.feature.auth.LoggedInBootstrapCoordinator
import com.joeblau.flashpaper.feature.playback.MediaStoreExporter
import com.joeblau.flashpaper.feature.saved.SavedTapStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Manual dependency injection container for Flashpaper Android wiring every core and feature
 * subsystem with clean lifecycle management and zero external DI framework overhead.
 */
class FlashpaperAppContainer(context: Context) {

    internal val appContext: Context = context.applicationContext ?: context
    private val containerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val playbackPersistenceScope: CoroutineScope
        get() = containerScope
    internal val savedTapExportScope: CoroutineScope
        get() = containerScope
    internal val profileSaveScope: CoroutineScope
        get() = containerScope
    private val foregroundState = AtomicBoolean(false)
    private val savedTapStores = ConcurrentHashMap<String, SavedTapStore>()
    private val sensorAccountLock = Any()
    private var sensorAccountUid: String? = null
    private val hostActivityLock = Any()
    private var hostActivityRef: WeakReference<Activity>? = null
    private val deleteAccountLock = Any()
    private var activeDeleteAccountOp: Pair<String, Deferred<Result<Unit>>>? = null
    private val _isDeletingAccount = MutableStateFlow(false)
    val isDeletingAccount: StateFlow<Boolean> = _isDeletingAccount.asStateFlow()
    private val driveReadyUid = AtomicReference<String?>(null)

    val sharedHttpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val musicHttpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        sharedHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    val haptics: AndroidHapticsEngine = AndroidHapticsEngine(
        context = appContext,
        initiallyForegroundActive = foregroundState.get(),
    )

    val secretKeyStore: AndroidKeyStoreSecretKeyStore = AndroidKeyStoreSecretKeyStore(context = appContext)

    val sensorPreferencesStore: GroupCapturePreferencesStore = GroupCapturePreferencesStore.create(appContext)

    private val motionSensorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MotionSensor(appContext)
    }
    val motionSensor: MotionSensor by motionSensorLazy

    private val locationSensorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LocationSensor(appContext)
    }
    val locationSensor: LocationSensor by locationSensorLazy

    private val sensorCoordinatorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CaptureSensorCoordinator(
            preferencesStore = sensorPreferencesStore,
            motionSensor = motionSensor,
            locationSensor = locationSensor,
        )
    }
    val sensorCoordinator: CaptureSensorCoordinator by sensorCoordinatorLazy

    val cloud: FlashpaperCloudContainer = FlashpaperCloudContainer(
        context = appContext,
        hapticsEngine = haptics,
        sensorPreferencesStore = sensorPreferencesStore,
        secretKeyStore = secretKeyStore,
        isAppInForeground = ::isAppInForeground,
        sharedHttpClientProvider = { sharedHttpClient },
    )

    init {
        cloud.authRepository.addIdentityChangeListener { outgoingUid ->
            purgeSpotifyForAccount(outgoingUid)
        }
        containerScope.launch {
            var sensorsInitialized = false
            cloud.authRepository.authState.collect { state ->
                if (state is AuthState.Loading) return@collect
                val accountUid = (state as? AuthState.SignedIn)?.user?.uid
                val changed = synchronized(sensorAccountLock) {
                    if (!sensorsInitialized) {
                        sensorsInitialized = true
                        sensorAccountUid = accountUid
                        false
                    } else if (sensorAccountUid == accountUid) {
                        false
                    } else {
                        sensorAccountUid = accountUid
                        true
                    }
                }
                if (changed) resetSensorsForAccountChange()
            }
        }
    }

    val weatherClient: GoogleWeatherClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GoogleWeatherClient(
            apiKey = BuildConfig.WEATHER_API_KEY,
            okHttpClient = sharedHttpClient,
            isOnline = { cloud.reachabilityMonitor.isOnline.value },
            androidPackageName = appContext.packageName,
            androidCertSha1Provider = { GoogleWeatherClient.resolveAndroidSigningCertSha1(appContext) },
        )
    }

    private val youtubeMusicControllerLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        YouTubeMusicController(context = appContext)
    }
    val youtubeMusicController: YouTubeMusicController by youtubeMusicControllerLazy

    private val spotifyClientLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SpotifyAuthAndApiClient(
            clientId = BuildConfig.SPOTIFY_CLIENT_ID,
            tokenStore = KeystoreSpotifyTokenStore(appContext),
            httpClient = musicHttpClient,
            appRemoteFactory = { _, _ -> LocalMediaControllerSpotifyBridge(appContext) },
            onAttachmentInvalidated = {
                if (musicCoordinatorLazy.isInitialized()) {
                    musicCoordinator.clearAttachment()
                }
            },
            scope = containerScope,
            accountUidProvider = { cloud.authRepository.currentUidOrNull() },
        )
    }
    val spotifyClient: SpotifyAuthAndApiClient by spotifyClientLazy

    val isSpotifyClientInitialized: Boolean
        get() = spotifyClientLazy.isInitialized()

    private val musicCoordinatorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MusicProviderCoordinator(
            youtubeMusicController = youtubeMusicController,
            spotifyClient = spotifyClient,
            preferenceStore = AppPreferencesMusicPreferenceStore(cloud.preferencesRepository),
            haptics = haptics,
            spotifyInstalledProvider = { SpotifyAuthAndApiClient.isSpotifyInstalled(appContext) },
            scope = containerScope,
        )
    }
    val musicCoordinator: MusicProviderCoordinator by musicCoordinatorLazy

    val mediaStoreExporter: MediaStoreExporter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MediaStoreExporter(context = appContext)
    }

    private val bootstrapCoordinatorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LoggedInBootstrapCoordinator(
            pkiRepository = cloud.pkiRepository,
            groupRepository = cloud.groupRepository,
            messageRepository = cloud.messageRepository,
            activeUidProvider = { cloud.authRepository.currentUidOrNull() },
        )
    }
    val bootstrapCoordinator: LoggedInBootstrapCoordinator by bootstrapCoordinatorLazy

    init {
        containerScope.launch {
            var initialized = false
            var previousUid: String? = null
            cloud.authRepository.authState.collect { state ->
                if (state is AuthState.Loading) return@collect
                val accountUid = (state as? AuthState.SignedIn)?.user?.uid
                if (initialized && accountUid != previousUid) {
                    driveReadyUid.set(null)
                    if (bootstrapCoordinatorLazy.isInitialized()) {
                        bootstrapCoordinator.reset()
                    }
                    if (musicCoordinatorLazy.isInitialized()) {
                        musicCoordinator.resetForAccountTransition(disconnectSpotify = false)
                    } else if (youtubeMusicControllerLazy.isInitialized()) {
                        youtubeMusicController.resetForAccountTransition()
                    }
                    purgeSpotifyForAccount(previousUid)
                    if (spotifyClientLazy.isInitialized()) {
                        spotifyClient.syncAccount(accountUid, purgeOutgoingToken = false)
                    }
                } else if (!initialized) {
                    if (accountUid == null) {
                        purgeSpotifyForAccount(null)
                    } else if (spotifyClientLazy.isInitialized()) {
                        spotifyClient.syncAccount(accountUid, purgeOutgoingToken = false)
                    }
                }
                previousUid = accountUid
                initialized = true
            }
        }
    }

    fun attachHostActivity(activity: Activity) {
        synchronized(hostActivityLock) {
            hostActivityRef = WeakReference(activity)
        }
    }

    fun detachHostActivity(activity: Activity) {
        synchronized(hostActivityLock) {
            if (hostActivityRef?.get() === activity) {
                hostActivityRef = null
            }
        }
    }

    fun currentForegroundActivity(): Activity? = synchronized(hostActivityLock) {
        hostActivityRef?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
    }

    fun setDriveConsentReady(uid: String?, ready: Boolean) {
        if (uid != null && ready) {
            driveReadyUid.set(uid)
        } else if (uid == null || driveReadyUid.get() == uid) {
            driveReadyUid.set(null)
        }
        // Synchronize shared DriveAccess readiness so GroupInvitationInbox defers until Drive consent completes (F057).
        cloud.authRepository.driveAccess.setConsentReady(uid, ready)
        if (uid != null && ready && cloud.authRepository.currentUidOrNull() == uid) {
            containerScope.launch {
                runCatching { cloud.groupRepository.processPendingInvites() }
            }
        }
    }

    private fun isDriveReadyForBootstrap(uid: String): Boolean =
        cloud.authRepository.isDemoSession() || driveReadyUid.get() == uid

    private suspend fun purgeSpotifyForAccount(outgoingUid: String?) {
        if (spotifyClientLazy.isInitialized()) {
            runCatching { spotifyClient.disconnectAndFlush(targetAccountUid = outgoingUid) }
        } else {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching {
                    KeystoreSpotifyTokenStore.purgeRefreshToken(
                        context = appContext,
                        clientId = BuildConfig.SPOTIFY_CLIENT_ID,
                        accountUid = outgoingUid,
                    )
                }
            }
        }
    }

    fun savedTapStoreForCurrentUser(): SavedTapStore {
        val uid = cloud.authRepository.currentUidOrNull() ?: SavedTapStore.DEFAULT_ACCOUNT_KEY
        return savedTapStores.computeIfAbsent(uid) { accountUid ->
            SavedTapStore.forAccount(context = appContext, accountUid = accountUid)
        }
    }

    private fun resetSensorsForAccountChange() {
        if (sensorCoordinatorLazy.isInitialized()) {
            sensorCoordinator.resetForAccountChange()
        } else {
            if (motionSensorLazy.isInitialized()) motionSensor.stop()
            if (locationSensorLazy.isInitialized()) locationSensor.clear()
        }
    }

    suspend fun deleteAccount(
        reauthenticate: (suspend () -> Result<Unit>)? = null,
        googleWebClientId: String? = null,
    ): Result<Unit> {
        val targetUid = cloud.authRepository.currentUidOrNull() ?: "__none__"
        val effectiveReauth: (suspend () -> Result<Unit>)? = reauthenticate
            ?: googleWebClientId?.takeIf { it.isNotBlank() }?.let { clientId ->
                {
                    val activity = currentForegroundActivity()
                    if (activity != null) {
                        cloud.authRepository.reauthenticateWithCredentialManager(
                            activityContext = activity,
                            serverClientId = clientId,
                        )
                    } else {
                        Result.failure(
                            IllegalStateException("Reopen Flashpaper to confirm your Google account before deleting."),
                        )
                    }
                }
            }
        val deferred = synchronized(deleteAccountLock) {
            val existing = activeDeleteAccountOp
            if (existing != null && existing.first == targetUid && existing.second.isActive) {
                existing.second
            } else {
                _isDeletingAccount.value = true
                containerScope.async {
                    try {
                        cloud.deleteAccount(
                            reauthenticate = effectiveReauth,
                            onLocalCleanup = { uid ->
                                savedTapStores.remove(uid)
                                val savedDirectory = SavedTapStore.directoryForAccount(appContext.noBackupFilesDir, uid)
                                if (savedDirectory.exists() && !savedDirectory.deleteRecursively()) {
                                    throw java.io.IOException("Unable to delete saved taps for this account.")
                                }
                                purgeSpotifyForAccount(uid)
                                // #101 (G1_104): drop in-flight readings and cached place names for the deleted account.
                                resetSensorsForAccountChange()
                                sensorPreferencesStore.clearAccount(uid)
                                // #95 (G1_113): per-account app settings and auto-flush policy are removed too.
                                cloud.preferencesRepository.clearAccount(uid)
                                cloud.messageRepository.clearAutoFlushPolicy(uid)
                            },
                        ).onSuccess {
                            if (bootstrapCoordinatorLazy.isInitialized()) {
                                bootstrapCoordinator.reset()
                            }
                        }
                    } finally {
                        synchronized(deleteAccountLock) {
                            if (activeDeleteAccountOp?.first == targetUid) {
                                activeDeleteAccountOp = null
                            }
                            _isDeletingAccount.value = activeDeleteAccountOp?.second?.isActive == true
                        }
                    }
                }.also { op ->
                    activeDeleteAccountOp = targetUid to op
                }
            }
        }
        return deferred.await()
    }

    fun isAppInForeground(): Boolean = foregroundState.get()

    fun onAppForegroundChanged(foreground: Boolean) {
        val wasForeground = foregroundState.getAndSet(foreground)
        if (locationSensorLazy.isInitialized()) locationSensor.onPermissionStateChanged()
        haptics.setForegroundActive(foreground)
        if (!foreground) {
            if (sensorCoordinatorLazy.isInitialized()) {
                sensorCoordinator.onCameraBackgrounded()
            }
            return
        }
        if (!wasForeground) {
            if (musicCoordinatorLazy.isInitialized()) {
                musicCoordinator.refresh()
            }
            containerScope.launch {
                // Android can retain cards across process death and app upgrades.
                cloud.authRepository.awaitSessionRestored()
                val refreshedState = runCatching { cloud.authRepository.refreshSession() }
                val uid = (refreshedState.getOrNull() as? AuthState.SignedIn)?.user?.uid
                if (isAppInForeground()) {
                    cloud.messageRepository.reconcileInboxNotifications(alertNewArrival = false)
                }
                if (uid != null &&
                    isAppInForeground() &&
                    cloud.authRepository.currentUidOrNull() == uid
                ) {
                    CloudPushBridge.fetchCurrentTokenIfConfigured(appContext)?.let { token ->
                        runCatching { cloud.registerFcmDeviceToken(token) }
                    }
                }
                runCatching { cloud.peerPush.refresh() }
                if (uid != null &&
                    isAppInForeground() &&
                    cloud.authRepository.currentUidOrNull() == uid &&
                    isDriveReadyForBootstrap(uid)
                ) {
                    runCatching { bootstrapCoordinator.bootstrapForUser(uid, forceRefresh = true) }
                }
            }
            containerScope.launch {
                if (cloud.authRepository.currentUidOrNull() == null) return@launch
                runCatching { cloud.groupRepository.processPendingInvites() }
                runCatching { cloud.messageRepository.autoFlushExpiredMessagesIfEnabled() }
                if (cloud.reachabilityMonitor.isOnline.value) {
                    runCatching { cloud.messageRepository.syncInbox(silent = true, triggeredByPush = false) }
                    cloud.authRepository.currentUidOrNull()?.let { uid ->
                        runCatching { cloud.messageRepository.collectDeliveredFiles(uid) }
                    }
                }
            }
        }
    }

    fun close() {
        foregroundState.set(false)
        if (sensorCoordinatorLazy.isInitialized()) {
            sensorCoordinator.onCameraBackgrounded()
        }
        if (youtubeMusicControllerLazy.isInitialized()) {
            youtubeMusicController.stopObserving()
        }
        cloud.close()
        haptics.close()
        containerScope.cancel()
    }

}
