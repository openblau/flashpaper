package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Jetpack DataStore Preferences implementation of [AppPreferencesRepository].
 * Personal settings are isolated by authenticated account; onboarding completion remains device-level.
 *
 * Account source, in order of precedence:
 * - [authState] (production, #95): every personal setting is scoped to the signed-in account; while
 *   signed out the defaults are shown and nothing personal is written.
 * - [accountUidFlow]/[currentAccountUid] (#101): only sensor pauses and consent follow the supplied
 *   account; other personal settings use the device-wide keys.
 * - neither: device-wide keys for everything.
 */
class DataStoreAppPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val authState: StateFlow<AuthState>? = null,
    private val accountUidFlow: Flow<String>? = null,
    currentAccountUid: (() -> String)? = null,
) : AppPreferencesRepository {

    constructor(
        context: Context,
        sensorPreferencesStore: GroupCapturePreferencesStore? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        authState: StateFlow<AuthState>? = null,
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        sensorPreferencesStore = sensorPreferencesStore,
        scope = scope,
        authState = authState,
    )

    private val _isHydrated = MutableStateFlow(false)
    val isHydrated: StateFlow<Boolean> = _isHydrated.asStateFlow()

    private var dataStoreLoaded = false
    private var sensorStoreLoaded = sensorPreferencesStore == null && authState == null

    @Synchronized
    private fun markDataStoreLoaded() {
        dataStoreLoaded = true
        publishHydrationLocked()
    }

    @Synchronized
    private fun markSensorStoreLoaded() {
        sensorStoreLoaded = true
        publishHydrationLocked()
    }

    private fun publishHydrationLocked() {
        if (dataStoreLoaded && sensorStoreLoaded) _isHydrated.value = true
    }

    private val sensorAccountUid: (() -> String)? = currentAccountUid

    @Volatile
    private var activeAccountUid: String? = (authState?.value as? AuthState.SignedIn)?.user?.uid

    // #101 (C0573): updates run one at a time, so the sensor store, its mirror in this DataStore
    // and the published state all end on the last committed value; a slow update cannot
    // overwrite a newer one.
    private val sensorUpdateMutex = Mutex()

    private val safeData: Flow<Preferences> = dataStore.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }

    private val _autoSaveEnabled = MutableStateFlow(false)
    override val autoSaveEnabled: StateFlow<Boolean> = _autoSaveEnabled.asStateFlow()

    private val _visualizerEnabled = MutableStateFlow(false)
    override val visualizerEnabled: StateFlow<Boolean> = _visualizerEnabled.asStateFlow()

    private val _onboardingCompleted = MutableStateFlow(false)
    override val onboardingCompleted: StateFlow<Boolean> = _onboardingCompleted.asStateFlow()

    private val _musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
    override val musicProvider: StateFlow<MusicProviderType> = _musicProvider.asStateFlow()

    private val _globalSensorPauses = MutableStateFlow(GlobalSensorPauses())
    override val globalSensorPauses: StateFlow<GlobalSensorPauses> = _globalSensorPauses.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { error ->
                    if (error is IOException) emit(emptyPreferences()) else throw error
                }
                .collect { prefs ->
                    render(prefs)
                    markDataStoreLoaded()
                }
        }

        if (authState == null && accountUidFlow != null) {
            scope.launch {
                accountUidFlow.collectLatest { accountUid ->
                    val pausesFlow = sensorPreferencesStore?.observeGlobalPauses(accountUid)
                        ?: safeData.map { prefs -> prefs.toGlobalSensorPauses(accountUid) }
                    pausesFlow.collect { pauses ->
                        if (sensorAccountUid?.invoke() == accountUid) {
                            _globalSensorPauses.value = pauses
                        }
                        markSensorStoreLoaded()
                    }
                }
            }
        } else if (authState == null) {
            if (sensorPreferencesStore != null) {
                scope.launch {
                    sensorPreferencesStore.observeGlobalPauses().collect { pauses ->
                        _globalSensorPauses.value = pauses
                        markSensorStoreLoaded()
                    }
                }
            }
        } else {
            scope.launch {
                var sensorObservation: Job? = null
                var observedNonLoading = false
                var previousUid: String? = null
                authState.collect { state ->
                    when (state) {
                        AuthState.Loading -> {
                            // Never mark hydration complete or wipe preferences while session restore is pending.
                            return@collect
                        }

                        AuthState.SignedOut -> {
                            if (observedNonLoading && previousUid == null) return@collect
                            observedNonLoading = true
                            previousUid = null
                            activeAccountUid = null
                            sensorObservation?.cancel()
                            sensorObservation = null
                            resetPersonalState()
                            markSensorStoreLoaded()
                        }

                        is AuthState.SignedIn -> {
                            val uid = state.user.uid
                            if (observedNonLoading && previousUid == uid) {
                                // Same-UID profile/session refreshes must not reset personal settings
                                // or restart sensor observation.
                                return@collect
                            }
                            observedNonLoading = true
                            previousUid = uid
                            activeAccountUid = uid
                            sensorObservation?.cancel()
                            sensorObservation = null
                            resetPersonalState()
                            runCatching {
                                migrateLegacyPersonalSettingsIfNeeded(uid)
                            }.onFailure { error ->
                                if (error is CancellationException) throw error
                            }
                            render(safeData.first())
                            if (sensorPreferencesStore != null) {
                                sensorObservation = scope.launch {
                                    sensorPreferencesStore.observeGlobalPauses(uid).collect { pauses ->
                                        if (activeAccountUid == uid) {
                                            _globalSensorPauses.value = pauses
                                        }
                                        markSensorStoreLoaded()
                                    }
                                }
                            } else {
                                markSensorStoreLoaded()
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun setAutoSave(enabled: Boolean) {
        if (!canWritePersonalSettings()) return
        val uid = activeAccountUid
        dataStore.edit { prefs -> prefs[autoSaveKey(uid)] = enabled }
        if (activeAccountUid == uid) _autoSaveEnabled.value = enabled
    }

    override suspend fun setVisualizerEnabled(enabled: Boolean) {
        if (!canWritePersonalSettings()) return
        val uid = activeAccountUid
        dataStore.edit { prefs -> prefs[visualizerKey(uid)] = enabled }
        if (activeAccountUid == uid) _visualizerEnabled.value = enabled
    }

    override suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_ONBOARDING_COMPLETE] = completed }
        _onboardingCompleted.value = completed
    }

    override suspend fun setMusicProvider(provider: MusicProviderType) {
        if (!canWritePersonalSettings()) return
        val uid = activeAccountUid
        dataStore.edit { prefs -> prefs[musicProviderKey(uid)] = provider.rawValue }
        if (activeAccountUid == uid) _musicProvider.value = provider
    }

    override suspend fun updateGlobalSensorPauses(
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ) {
        if (!canWritePersonalSettings()) return
        val uid = sensorAccountForWrite()
        sensorUpdateMutex.withLock { applyGlobalSensorPausesUpdate(uid, transform) }
    }

    override suspend fun readGlobalSensorPausesForAccount(accountUid: String?): GlobalSensorPauses {
        if (authState != null && accountUid == null) {
            return GlobalSensorPauses()
        }
        val scopedUid = when {
            authState != null -> accountUid
            accountUidFlow != null -> accountUid
            else -> null
        }
        if (authState != null && scopedUid != null) {
            runCatching {
                migrateLegacyPersonalSettingsIfNeeded(scopedUid)
            }.onFailure { error ->
                if (error is CancellationException) throw error
            }
        }
        val pauses = if (sensorPreferencesStore != null) {
            sensorPreferencesStore.readGlobalPauses(scopedUid)
        } else {
            safeData.first().toGlobalSensorPauses(scopedUid)
        }
        val liveUid = when {
            authState != null -> (authState.value as? AuthState.SignedIn)?.user?.uid
            sensorAccountUid != null -> sensorAccountUid.invoke()
            else -> null
        }
        if (liveUid == scopedUid) {
            _globalSensorPauses.value = pauses
        }
        return pauses
    }

    private suspend fun applyGlobalSensorPausesUpdate(
        uid: String?,
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ) {
        val updated = if (sensorPreferencesStore != null) {
            sensorPreferencesStore.updateGlobalPauses(uid, transform).also { result ->
                dataStore.edit { prefs -> writeGlobalPauses(prefs, result, uid) }
            }
        } else {
            var result = GlobalSensorPauses()
            dataStore.edit { prefs ->
                val current = prefs.toGlobalSensorPauses(uid)
                result = transform(current)
                writeGlobalPauses(prefs, result, uid)
            }
            result
        }
        if (sensorAccountForWrite() == uid) _globalSensorPauses.value = updated
    }

    private fun sensorAccountForWrite(): String? =
        if (authState == null && sensorAccountUid != null) sensorAccountUid.invoke() else activeAccountUid

    suspend fun clearAccount(accountUid: String) {
        sensorPreferencesStore?.clearAccount(accountUid)
        dataStore.edit { prefs ->
            prefs.remove(autoSaveKey(accountUid))
            prefs.remove(visualizerKey(accountUid))
            prefs.remove(musicProviderKey(accountUid))
            for (key in listOf(
                KEY_MOTION_PAUSED,
                KEY_WEATHER_PAUSED,
                KEY_LOCATION_PAUSED,
                KEY_HAS_MOTION_CONSENT,
                KEY_HAS_WEATHER_CONSENT,
                KEY_HAS_LOCATION_CONSENT,
            )) {
                prefs.remove(sensorKey(key, accountUid))
            }
            prefs.remove(personalMigrationKey(accountUid))
        }
        if (activeAccountUid == accountUid) resetPersonalState()
    }

    private fun canWritePersonalSettings(): Boolean {
        if (authState == null) return true
        val uid = (authState.value as? AuthState.SignedIn)?.user?.uid
        activeAccountUid = uid
        return uid != null
    }

    private fun resetPersonalState() {
        _autoSaveEnabled.value = false
        _visualizerEnabled.value = false
        _musicProvider.value = MusicProviderType.AUTOMATIC
        _globalSensorPauses.value = GlobalSensorPauses()
    }

    private fun render(prefs: Preferences) {
        _onboardingCompleted.value = prefs[KEY_ONBOARDING_COMPLETE] ?: false
        val uid = activeAccountUid
        if (authState != null && uid == null) {
            resetPersonalState()
            return
        }
        _autoSaveEnabled.value = prefs[autoSaveKey(uid)] ?: false
        _visualizerEnabled.value = prefs[visualizerKey(uid)] ?: false
        _musicProvider.value = MusicProviderType.fromRaw(prefs[musicProviderKey(uid)])
        if (sensorPreferencesStore == null && !(authState == null && accountUidFlow != null)) {
            _globalSensorPauses.value = prefs.toGlobalSensorPauses(uid)
        }
    }

    private suspend fun migrateLegacyPersonalSettingsIfNeeded(accountUid: String) {
        if (accountUid.isBlank() || accountUid == DEFAULT_ACCOUNT_UID) return
        dataStore.edit { prefs ->
            val migrationKey = personalMigrationKey(accountUid)
            if (prefs[migrationKey] == true) return@edit
            if (prefs[KEY_LEGACY_PERSONAL_OWNER] == null) {
                prefs[autoSaveKey(accountUid)] = prefs[KEY_AUTO_SAVE] ?: false
                prefs[visualizerKey(accountUid)] = prefs[KEY_SHOW_VISUALIZER] ?: false
                prefs[musicProviderKey(accountUid)] = prefs[KEY_MUSIC_PROVIDER]
                    ?: MusicProviderType.AUTOMATIC.rawValue
                if (sensorPreferencesStore == null) {
                    writeGlobalPauses(prefs, prefs.toGlobalSensorPauses(), accountUid)
                }
                prefs[KEY_LEGACY_PERSONAL_OWNER] = accountUid
            }
            prefs[migrationKey] = true
        }
    }

    private fun Preferences.toGlobalSensorPauses(accountUid: String? = null): GlobalSensorPauses = GlobalSensorPauses(
        motionPaused = this[sensorKey(KEY_MOTION_PAUSED, accountUid)] ?: false,
        weatherPaused = this[sensorKey(KEY_WEATHER_PAUSED, accountUid)] ?: false,
        locationPaused = this[sensorKey(KEY_LOCATION_PAUSED, accountUid)] ?: false,
        hasMotionConsent = this[sensorKey(KEY_HAS_MOTION_CONSENT, accountUid)] ?: false,
        hasWeatherConsent = this[sensorKey(KEY_HAS_WEATHER_CONSENT, accountUid)] ?: false,
        hasLocationConsent = this[sensorKey(KEY_HAS_LOCATION_CONSENT, accountUid)] ?: false,
    )

    private fun writeGlobalPauses(
        prefs: MutablePreferences,
        pauses: GlobalSensorPauses,
        accountUid: String?,
    ) {
        prefs[sensorKey(KEY_MOTION_PAUSED, accountUid)] = pauses.motionPaused
        prefs[sensorKey(KEY_WEATHER_PAUSED, accountUid)] = pauses.weatherPaused
        prefs[sensorKey(KEY_LOCATION_PAUSED, accountUid)] = pauses.locationPaused
        prefs[sensorKey(KEY_HAS_MOTION_CONSENT, accountUid)] = pauses.hasMotionConsent
        prefs[sensorKey(KEY_HAS_WEATHER_CONSENT, accountUid)] = pauses.hasWeatherConsent
        prefs[sensorKey(KEY_HAS_LOCATION_CONSENT, accountUid)] = pauses.hasLocationConsent
    }

    companion object {
        /** Account used by #101 callers when nobody is signed in. */
        const val DEFAULT_ACCOUNT_UID = "local"

        val KEY_AUTO_SAVE: Preferences.Key<Boolean> =
            booleanPreferencesKey("automatically_save_sent_taps_to_camera_roll")
        val KEY_SHOW_VISUALIZER: Preferences.Key<Boolean> =
            booleanPreferencesKey("show_touch_visuzlier_during_gestures")
        val KEY_ONBOARDING_COMPLETE: Preferences.Key<Boolean> =
            booleanPreferencesKey("onboarding_complete")
        val KEY_MUSIC_PROVIDER: Preferences.Key<String> =
            stringPreferencesKey("music_provider_preference")

        private val KEY_MOTION_PAUSED = booleanPreferencesKey("camera.sharing.motionPaused")
        private val KEY_WEATHER_PAUSED = booleanPreferencesKey("camera.sharing.weatherPaused")
        private val KEY_LOCATION_PAUSED = booleanPreferencesKey("camera.sharing.locationPaused")
        private val KEY_HAS_MOTION_CONSENT = booleanPreferencesKey("camera.sharing.hasMotionConsent")
        private val KEY_HAS_WEATHER_CONSENT = booleanPreferencesKey("camera.sharing.hasWeatherConsent")
        private val KEY_HAS_LOCATION_CONSENT = booleanPreferencesKey("camera.sharing.hasLocationConsent")
        private val KEY_LEGACY_PERSONAL_OWNER = stringPreferencesKey("personal.settings.legacyAccountUid")

        private fun autoSaveKey(accountUid: String?): Preferences.Key<Boolean> =
            scopedKey(KEY_AUTO_SAVE, accountUid)

        private fun visualizerKey(accountUid: String?): Preferences.Key<Boolean> =
            scopedKey(KEY_SHOW_VISUALIZER, accountUid)

        private fun musicProviderKey(accountUid: String?): Preferences.Key<String> = if (accountUid == null) {
            KEY_MUSIC_PROVIDER
        } else {
            stringPreferencesKey("${KEY_MUSIC_PROVIDER.name}.$accountUid")
        }

        private fun sensorKey(
            legacyKey: Preferences.Key<Boolean>,
            accountUid: String?,
        ): Preferences.Key<Boolean> = scopedKey(legacyKey, accountUid)

        private fun scopedKey(
            legacyKey: Preferences.Key<Boolean>,
            accountUid: String?,
        ): Preferences.Key<Boolean> = if (accountUid == null) {
            legacyKey
        } else {
            booleanPreferencesKey("${legacyKey.name}.$accountUid")
        }

        private fun personalMigrationKey(accountUid: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("personal.settings.migrated.$accountUid")
    }
}
