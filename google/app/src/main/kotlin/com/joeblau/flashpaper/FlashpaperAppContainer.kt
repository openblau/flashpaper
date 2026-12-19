package com.joeblau.flashpaper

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manual dependency injection container for Flashpaper Android wiring every core and feature
 * subsystem with clean lifecycle management and zero external DI framework overhead.
 */
class FlashpaperAppContainer(context: Context) {

    internal val appContext: Context = context.applicationContext ?: context
    private val containerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val foregroundState = AtomicBoolean(false)
    private val savedTapStores = ConcurrentHashMap<String, SavedTapStore>()
    private val sensorAccountLock = Any()
    private var sensorAccountUid: String? = null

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
        containerScope.launch {
            cloud.authRepository.authState.collect { state ->
                val accountUid = (state as? AuthState.SignedIn)?.user?.uid
                val changed = synchronized(sensorAccountLock) {
                    if (sensorAccountUid == accountUid) {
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
        )
    }
    val spotifyClient: SpotifyAuthAndApiClient by spotifyClientLazy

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

    val bootstrapCoordinator: LoggedInBootstrapCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LoggedInBootstrapCoordinator(
            pkiRepository = cloud.pkiRepository,
            groupRepository = cloud.groupRepository,
            messageRepository = cloud.messageRepository,
        )
    }

    init {
        containerScope.launch {
            var initialized = false
            var previousUid: String? = null
            cloud.authRepository.authState.collect { state ->
                val accountUid = (state as? AuthState.SignedIn)?.user?.uid
                if (initialized && accountUid != previousUid) {
                    if (musicCoordinatorLazy.isInitialized()) {
                        musicCoordinator.resetForAccountTransition()
                    } else {
                        if (spotifyClientLazy.isInitialized()) spotifyClient.disconnect()
                        if (youtubeMusicControllerLazy.isInitialized()) {
                            youtubeMusicController.resetForAccountTransition()
                        }
                    }
                }
                previousUid = accountUid
                initialized = true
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
    ): Result<Unit> {
        return cloud.deleteAccount(
            reauthenticate = reauthenticate,
            onLocalCleanup = { uid ->
                savedTapStores.remove(uid)
                val savedDirectory = SavedTapStore.directoryForAccount(appContext.noBackupFilesDir, uid)
                if (savedDirectory.exists() && !savedDirectory.deleteRecursively()) {
                    throw java.io.IOException("Unable to delete saved taps for this account.")
                }
                spotifyClient.disconnect()
                // #101 (G1_104): drop in-flight readings and cached place names for the deleted account.
                resetSensorsForAccountChange()
                sensorPreferencesStore.clearAccount(uid)
                // #95 (G1_113): per-account app settings and auto-flush policy are removed too.
                cloud.preferencesRepository.clearAccount(uid)
                cloud.messageRepository.clearAutoFlushPolicy(uid)
            },
        ).onSuccess {
            bootstrapCoordinator.reset()
        }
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
                runCatching { cloud.peerPush.refresh() }
                if (uid != null && isAppInForeground()) {
                    runCatching { bootstrapCoordinator.bootstrapForUser(uid, forceRefresh = true) }
                    CloudPushBridge.fetchCurrentTokenIfConfigured(appContext)?.let { token ->
                        runCatching { cloud.registerFcmDeviceToken(token) }
                    }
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
