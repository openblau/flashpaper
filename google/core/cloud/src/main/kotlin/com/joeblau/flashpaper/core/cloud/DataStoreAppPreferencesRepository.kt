package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Jetpack DataStore Preferences implementation of [AppPreferencesRepository] preserving
 * exact key semantics from Apple's `Constants.swift` and mirroring [GlobalSensorPauses]
 * cleanly with `:core:sensors` [GroupCapturePreferencesStore] when supplied.
 */
class DataStoreAppPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val sensorPreferencesStore: GroupCapturePreferencesStore? = null,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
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

    private val _isHydrated = MutableStateFlow(false)
    val isHydrated: StateFlow<Boolean> = _isHydrated.asStateFlow()

    private var dataStoreLoaded = false
    private var sensorStoreLoaded = sensorPreferencesStore == null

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
                    _autoSaveEnabled.value = prefs[KEY_AUTO_SAVE] ?: false
                    _visualizerEnabled.value = prefs[KEY_SHOW_VISUALIZER] ?: false
                    _onboardingCompleted.value = prefs[KEY_ONBOARDING_COMPLETE] ?: false
                    _musicProvider.value = MusicProviderType.fromRaw(prefs[KEY_MUSIC_PROVIDER])
                    if (sensorPreferencesStore == null) {
                        _globalSensorPauses.value = prefs.toGlobalSensorPauses()
                    }
                    markDataStoreLoaded()
                }
        }

        if (sensorPreferencesStore != null) {
            scope.launch {
                sensorPreferencesStore.observeGlobalPauses().collect { pauses ->
                    _globalSensorPauses.value = pauses
                    markSensorStoreLoaded()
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
        if (sensorPreferencesStore != null) {
            val updated = sensorPreferencesStore.updateGlobalPauses(transform)
            _globalSensorPauses.value = updated
            dataStore.edit { prefs ->
                writeGlobalPauses(prefs, updated)
            }
            return
        }

        var updated = _globalSensorPauses.value
        dataStore.edit { prefs ->
            val current = prefs.toGlobalSensorPauses()
            updated = transform(current)
            writeGlobalPauses(prefs, updated)
        }
        _globalSensorPauses.value = updated
    }

    private fun Preferences.toGlobalSensorPauses(): GlobalSensorPauses = GlobalSensorPauses(
        motionPaused = this[KEY_MOTION_PAUSED] ?: false,
        weatherPaused = this[KEY_WEATHER_PAUSED] ?: false,
        locationPaused = this[KEY_LOCATION_PAUSED] ?: false,
        hasMotionConsent = this[KEY_HAS_MOTION_CONSENT] ?: false,
        hasWeatherConsent = this[KEY_HAS_WEATHER_CONSENT] ?: false,
        hasLocationConsent = this[KEY_HAS_LOCATION_CONSENT] ?: false,
    )

    private fun writeGlobalPauses(
        prefs: androidx.datastore.preferences.core.MutablePreferences,
        pauses: GlobalSensorPauses,
    ) {
        prefs[KEY_MOTION_PAUSED] = pauses.motionPaused
        prefs[KEY_WEATHER_PAUSED] = pauses.weatherPaused
        prefs[KEY_LOCATION_PAUSED] = pauses.locationPaused
        prefs[KEY_HAS_MOTION_CONSENT] = pauses.hasMotionConsent
        prefs[KEY_HAS_WEATHER_CONSENT] = pauses.hasWeatherConsent
        prefs[KEY_HAS_LOCATION_CONSENT] = pauses.hasLocationConsent
    }

    companion object {
        // Exact Apple parity key names from Constants.swift & GroupCapturePreferencesStore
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
    }
}
