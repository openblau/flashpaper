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
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Jetpack DataStore implementation of [AppPreferencesRepository] with per-account
 * sensor pause and consent state mirrored through [GroupCapturePreferencesStore] when supplied.
 */
class DataStoreAppPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val accountUidFlow: Flow<String> = flowOf(DEFAULT_ACCOUNT_UID),
    private val currentAccountUid: () -> String = { DEFAULT_ACCOUNT_UID },
) : AppPreferencesRepository {

    constructor(
        context: Context,
        sensorPreferencesStore: GroupCapturePreferencesStore? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        sensorPreferencesStore = sensorPreferencesStore,
        scope = scope,
    )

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
    private val sensorUpdateLock = Any()
    private var sensorUpdateRevision = 0L

    private val safeData: Flow<Preferences> = dataStore.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }

    init {
        scope.launch {
            safeData.collect { prefs ->
                _autoSaveEnabled.value = prefs[KEY_AUTO_SAVE] ?: false
                _visualizerEnabled.value = prefs[KEY_SHOW_VISUALIZER] ?: false
                _onboardingCompleted.value = prefs[KEY_ONBOARDING_COMPLETE] ?: false
                _musicProvider.value = MusicProviderType.fromRaw(prefs[KEY_MUSIC_PROVIDER])
            }
        }

        scope.launch {
            accountUidFlow.collectLatest { accountUid ->
                val pausesFlow = sensorPreferencesStore?.observeGlobalPauses(accountUid)
                    ?: safeData.map { prefs -> prefs.toGlobalSensorPauses(accountUid) }
                pausesFlow.collect { pauses ->
                    if (currentAccountUid() == accountUid) {
                        _globalSensorPauses.value = pauses
                    }
                }
            }
        }
    }

    override suspend fun setAutoSave(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_AUTO_SAVE] = enabled
        }
        _autoSaveEnabled.value = enabled
    }

    override suspend fun setVisualizerEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_SHOW_VISUALIZER] = enabled
        }
        _visualizerEnabled.value = enabled
    }

    override suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_ONBOARDING_COMPLETE] = completed
        }
        _onboardingCompleted.value = completed
    }

    override suspend fun setMusicProvider(provider: MusicProviderType) {
        dataStore.edit { prefs ->
            prefs[KEY_MUSIC_PROVIDER] = provider.rawValue
        }
        _musicProvider.value = provider
    }

    override suspend fun updateGlobalSensorPauses(
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ) {
        val accountUid = currentAccountUid()
        val revision = synchronized(sensorUpdateLock) {
            sensorUpdateRevision++
            sensorUpdateRevision
        }
        val store = sensorPreferencesStore
        val updated = if (store != null) {
            store.updateGlobalPauses(accountUid, transform)
        } else {
            var result = GlobalSensorPauses()
            dataStore.edit { prefs ->
                val current = prefs.toGlobalSensorPauses(accountUid)
                result = transform(current)
                writeGlobalPauses(prefs, accountUid, result)
            }
            result
        }
        if (currentAccountUid() == accountUid && synchronized(sensorUpdateLock) { sensorUpdateRevision == revision }) {
            _globalSensorPauses.value = updated
        }
    }

    private fun Preferences.toGlobalSensorPauses(accountUid: String): GlobalSensorPauses = GlobalSensorPauses(
        motionPaused = this[globalKey(accountUid, "motionPaused")] ?: false,
        weatherPaused = this[globalKey(accountUid, "weatherPaused")] ?: false,
        locationPaused = this[globalKey(accountUid, "locationPaused")] ?: false,
        hasMotionConsent = this[globalKey(accountUid, "hasMotionConsent")] ?: false,
        hasWeatherConsent = this[globalKey(accountUid, "hasWeatherConsent")] ?: false,
        hasLocationConsent = this[globalKey(accountUid, "hasLocationConsent")] ?: false,
    )

    private fun writeGlobalPauses(
        prefs: MutablePreferences,
        accountUid: String,
        pauses: GlobalSensorPauses,
    ) {
        prefs[globalKey(accountUid, "motionPaused")] = pauses.motionPaused
        prefs[globalKey(accountUid, "weatherPaused")] = pauses.weatherPaused
        prefs[globalKey(accountUid, "locationPaused")] = pauses.locationPaused
        prefs[globalKey(accountUid, "hasMotionConsent")] = pauses.hasMotionConsent
        prefs[globalKey(accountUid, "hasWeatherConsent")] = pauses.hasWeatherConsent
        prefs[globalKey(accountUid, "hasLocationConsent")] = pauses.hasLocationConsent
    }

    companion object {
        const val DEFAULT_ACCOUNT_UID = "local"

        val KEY_AUTO_SAVE: Preferences.Key<Boolean> =
            booleanPreferencesKey("automatically_save_sent_taps_to_camera_roll")
        val KEY_SHOW_VISUALIZER: Preferences.Key<Boolean> =
            booleanPreferencesKey("show_touch_visuzlier_during_gestures")
        val KEY_ONBOARDING_COMPLETE: Preferences.Key<Boolean> =
            booleanPreferencesKey("onboarding_complete")
        val KEY_MUSIC_PROVIDER: Preferences.Key<String> =
            stringPreferencesKey("music_provider_preference")

        private fun globalKey(accountUid: String, suffix: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("camera.sharing.$accountUid.$suffix")
    }
}
