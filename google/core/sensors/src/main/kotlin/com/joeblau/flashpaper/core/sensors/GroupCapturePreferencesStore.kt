package com.joeblau.flashpaper.core.sensors

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.SensorSetting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * Effective per-group sensor policy resolved against [GlobalSensorPauses].
 *
 * Turning off a global sensor pause hides sharing for every group while preserving
 * each group's underlying bitmask selection so turning the sensor back on restores them.
 */
data class GroupCaptureSelection(
    val groupId: String,
    val includeMotion: Boolean,
    val includeWeather: Boolean,
    val includeLocation: Boolean,
    val keepEdits: Boolean,
) {
    fun isEffectivelyEnabled(setting: SensorSetting): Boolean = when (setting) {
        SensorSetting.MOTION -> includeMotion
        SensorSetting.WEATHER -> includeWeather
        SensorSetting.LOCATION -> includeLocation
        SensorSetting.LOCK -> keepEdits
    }
}

/**
 * Pure, immutable in-memory per-account/per-group capture sensor preferences state,
 * mirroring `GroupCapturePreferences` from `apple/Flashpaper/Types/World/Models/CaptureSensors.swift`.
 *
 * These are strictly local choices of the sender and are never written to shared cloud records.
 */
data class GroupCapturePreferences(
    val accountUid: String = "",
    val groupBitmasks: Map<String, Int> = emptyMap(),
    val globalPauses: GlobalSensorPauses = GlobalSensorPauses(),
    val hasWeatherDecision: Boolean = globalPauses.hasWeatherConsent || globalPauses.weatherPaused,
) {
    /** Raw bitmask stored for [groupId], or `0` if no settings are enabled. */
    fun bitmaskFor(groupId: String): Int = groupBitmasks[groupId] ?: 0

    /** Returns whether the per-group bit for [setting] is enabled on [groupId]. */
    fun isEnabled(groupId: String, setting: SensorSetting): Boolean =
        (bitmaskFor(groupId) and setting.bitMask) != 0

    /** Returns whether global sharing is currently permitted for [setting] under [pauses]. */
    fun isSharingAllowed(
        setting: SensorSetting,
        pauses: GlobalSensorPauses = globalPauses,
    ): Boolean = isGloballyAllowed(setting, pauses)

    /** Returns whether [setting] is effectively active for [groupId] (both per-group and global). */
    fun isEffectiveEnabled(
        groupId: String,
        setting: SensorSetting,
        pauses: GlobalSensorPauses = globalPauses,
    ): Boolean = isEnabled(groupId, setting) && isGloballyAllowed(setting, pauses)

    /** Returns a copy with [setting] explicitly set to [enabled] for [groupId]. */
    fun set(groupId: String, setting: SensorSetting, enabled: Boolean): GroupCapturePreferences {
        if (groupId.isEmpty()) return this
        val currentMask = bitmaskFor(groupId)
        val nextMask = if (enabled) {
            currentMask or setting.bitMask
        } else {
            currentMask and setting.bitMask.inv()
        }
        if (nextMask == currentMask) return this
        val updated = groupBitmasks.toMutableMap()
        if (nextMask == 0) {
            updated.remove(groupId)
        } else {
            updated[groupId] = nextMask
        }
        return copy(groupBitmasks = updated.toMap())
    }

    /** Returns a copy with [setting] flipped for [groupId]. */
    fun toggle(groupId: String, setting: SensorSetting): GroupCapturePreferences =
        set(groupId, setting, !isEnabled(groupId, setting))

    /**
     * Returns all group IDs that have [setting] enabled in their local per-group bitmask.
     */
    fun activeGroupsFor(setting: SensorSetting): Set<String> =
        groupBitmasks
            .filterValues { mask -> (mask and setting.bitMask) != 0 }
            .keys

    /**
     * Returns all group IDs where [setting] is both enabled per-group AND allowed globally.
     */
    fun effectiveActiveGroupsFor(
        setting: SensorSetting,
        pauses: GlobalSensorPauses = globalPauses,
    ): Set<String> = if (isGloballyAllowed(setting, pauses)) activeGroupsFor(setting) else emptySet()

    /** Returns whether edits should remain locked between sends for [groupId]. */
    fun keepsEdits(groupId: String): Boolean = isEnabled(groupId, SensorSetting.LOCK)

    /**
     * Resolves the effective capture-time sensor selection for [groupId] under [globalPauses].
     * Global pauses override per-group toggles without mutating or clearing saved group choices.
     */
    fun snapshotFor(
        groupId: String,
        globalPauses: GlobalSensorPauses = this.globalPauses,
    ): GroupCaptureSelection = GroupCaptureSelection(
        groupId = groupId,
        includeMotion = isEffectiveEnabled(groupId, SensorSetting.MOTION, globalPauses),
        includeWeather = isEffectiveEnabled(groupId, SensorSetting.WEATHER, globalPauses),
        includeLocation = isEffectiveEnabled(groupId, SensorSetting.LOCATION, globalPauses),
        keepEdits = isEnabled(groupId, SensorSetting.LOCK),
    )

    /**
     * Legacy migration rule (1:1 Apple `GroupSensorControls.swift:108`):
     * before app-wide weather consent existed, each enabled weather group had its own confirmation.
     * If no app-wide weather decision has been made yet (`!hasWeatherDecision && !hasWeatherConsent`)
     * and any target group has [SensorSetting.WEATHER] enabled, automatically grant weather consent.
     */
    fun applyLegacyWeatherMigration(groupIds: Collection<String>? = null): GroupCapturePreferences {
        if (hasWeatherDecision || globalPauses.hasWeatherConsent) return this
        val weatherGroups = activeGroupsFor(SensorSetting.WEATHER)
        val hasLegacyWeatherGroup = if (groupIds == null) {
            weatherGroups.isNotEmpty()
        } else {
            groupIds.any { it in weatherGroups }
        }
        if (!hasLegacyWeatherGroup) return this
        return copy(
            globalPauses = globalPauses.copy(
                hasWeatherConsent = true,
                weatherPaused = false,
            ),
            hasWeatherDecision = true,
        )
    }

    companion object {
        /**
         * Matches Apple `GroupCapturePreferences[sharing:]`:
         * - [SensorSetting.LOCK] is always allowed (cannot be globally paused).
         * - [SensorSetting.MOTION] and [SensorSetting.LOCATION] default to allowed unless paused.
         * - [SensorSetting.WEATHER] requires explicit consent (`hasWeatherConsent`) AND `!weatherPaused`.
         */
        fun isGloballyAllowed(
            setting: SensorSetting,
            globalPauses: GlobalSensorPauses,
        ): Boolean = when (setting) {
            SensorSetting.LOCK -> true
            SensorSetting.MOTION -> !globalPauses.motionPaused
            SensorSetting.LOCATION -> !globalPauses.locationPaused
            SensorSetting.WEATHER -> globalPauses.hasWeatherConsent && !globalPauses.weatherPaused
        }
    }
}

/**
 * Jetpack DataStore Preferences store keyed per signed-in user (`camera.groupSensors.<uid>`)
 * persisting per-group sensor bitmasks, global pause switches, explicit consent flags, and
 * legacy weather consent migration.
 */
class GroupCapturePreferencesStore(
    private val dataStore: DataStore<Preferences>,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val bitmaskMapSerializer = MapSerializer(String.serializer(), Int.serializer())

    private val safeData: Flow<Preferences> = dataStore.data.catch { error ->
        if (error is IOException) {
            emit(emptyPreferences())
        } else {
            throw error
        }
    }

    /** Observes the live [GroupCapturePreferences] for [accountUid]. */
    fun observe(accountUid: String): Flow<GroupCapturePreferences> = flow {
        migrateLegacyGlobalPausesIfNeeded(accountUid)
        emitAll(safeData.map { prefs -> prefs.toGroupCapturePreferences(accountUid) })
    }

    /** Reads the current [GroupCapturePreferences] snapshot for [accountUid]. */
    suspend fun read(accountUid: String): GroupCapturePreferences =
        observe(accountUid).first()

    /** Observes global sensor pause and consent flags for one account. */
    fun observeGlobalPauses(accountUid: String? = null): Flow<GlobalSensorPauses> {
        if (accountUid == null) return safeData.map { prefs -> prefs.toGlobalSensorPauses() }
        return flow {
            migrateLegacyGlobalPausesIfNeeded(accountUid)
            emitAll(safeData.map { prefs -> prefs.toGlobalSensorPauses(accountUid) })
        }
    }

    /** Reads the current [GlobalSensorPauses] snapshot for one account. */
    suspend fun readGlobalPauses(accountUid: String? = null): GlobalSensorPauses =
        observeGlobalPauses(accountUid).first()

    /** Reads whether this account has explicitly decided on weather sharing. */
    suspend fun hasWeatherDecision(accountUid: String? = null): Boolean {
        if (accountUid != null) migrateLegacyGlobalPausesIfNeeded(accountUid)
        return safeData.first().readHasWeatherDecision(accountUid)
    }

    /** Explicitly sets [setting] to [enabled] for [groupId] under [accountUid]. */
    suspend fun setEnabled(
        accountUid: String,
        groupId: String,
        setting: SensorSetting,
        enabled: Boolean,
    ): GroupCapturePreferences {
        migrateLegacyGlobalPausesIfNeeded(accountUid)
        var result = GroupCapturePreferences(accountUid = accountUid)
        dataStore.edit { prefs ->
            val current = prefs.toGroupCapturePreferences(accountUid)
            val updated = current.set(groupId, setting, enabled)
            writeGroupBitmasks(prefs, accountUid, updated.groupBitmasks)
            result = updated
        }
        return result
    }

    /** Flips [setting] for [groupId] under [accountUid] and returns the updated preferences. */
    suspend fun toggle(
        accountUid: String,
        groupId: String,
        setting: SensorSetting,
    ): GroupCapturePreferences {
        migrateLegacyGlobalPausesIfNeeded(accountUid)
        var result = GroupCapturePreferences(accountUid = accountUid)
        dataStore.edit { prefs ->
            val current = prefs.toGroupCapturePreferences(accountUid)
            val updated = current.toggle(groupId, setting)
            writeGroupBitmasks(prefs, accountUid, updated.groupBitmasks)
            result = updated
        }
        return result
    }

    /**
     * Toggles global sharing for [setting] without clearing per-group choices.
     * - [SensorSetting.LOCK] is ignored (always allowed).
     * - Turning [SensorSetting.WEATHER] on grants explicit weather consent and marks a decision.
     * - Turning [SensorSetting.WEATHER] off pauses weather globally and marks a decision so
     *   legacy migration will never re-enable it.
     */
    suspend fun setGlobalSharing(
        setting: SensorSetting,
        enabled: Boolean,
        accountUid: String? = null,
    ): GlobalSensorPauses {
        if (setting == SensorSetting.LOCK) return readGlobalPauses(accountUid)
        if (accountUid != null) migrateLegacyGlobalPausesIfNeeded(accountUid)
        var updated = GlobalSensorPauses()
        dataStore.edit { prefs ->
            val current = prefs.toGlobalSensorPauses(accountUid)
            updated = when (setting) {
                SensorSetting.MOTION -> current.copy(
                    motionPaused = !enabled,
                    hasMotionConsent = if (enabled) true else current.hasMotionConsent,
                )

                SensorSetting.LOCATION -> current.copy(
                    locationPaused = !enabled,
                    hasLocationConsent = if (enabled) true else current.hasLocationConsent,
                )

                SensorSetting.WEATHER -> current.copy(
                    weatherPaused = !enabled,
                    hasWeatherConsent = if (enabled) true else current.hasWeatherConsent,
                )

                SensorSetting.LOCK -> current
            }
            writeGlobalPauses(prefs, updated, accountUid)
            if (setting == SensorSetting.WEATHER) {
                prefs[weatherDecisionKey(accountUid)] = true
            }
        }
        return updated
    }

    /** Applies an arbitrary atomic update to [GlobalSensorPauses]. */
    suspend fun updateGlobalPauses(
        accountUid: String? = null,
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ): GlobalSensorPauses {
        if (accountUid != null) migrateLegacyGlobalPausesIfNeeded(accountUid)
        var updated = GlobalSensorPauses()
        dataStore.edit { prefs ->
            val current = prefs.toGlobalSensorPauses(accountUid)
            updated = transform(current)
            writeGlobalPauses(prefs, updated, accountUid)
            if (updated.hasWeatherConsent || updated.weatherPaused) {
                prefs[weatherDecisionKey(accountUid)] = true
            }
        }
        return updated
    }

    /**
     * Runs the legacy weather consent migration atomically for [accountUid].
     * If no app-wide weather decision exists (`!hasWeatherDecision && !hasWeatherConsent`) and
     * any stored group (optionally restricted to [groupIds]) has [SensorSetting.WEATHER] enabled,
     * grants weather consent automatically and returns `true`.
     */
    suspend fun migrateLegacyWeatherConsentIfNeeded(
        accountUid: String,
        groupIds: Collection<String>? = null,
    ): Boolean {
        migrateLegacyGlobalPausesIfNeeded(accountUid)
        var migrated = false
        dataStore.edit { prefs ->
            val current = prefs.toGroupCapturePreferences(accountUid)
            val next = current.applyLegacyWeatherMigration(groupIds)
            if (next.globalPauses.hasWeatherConsent && !current.globalPauses.hasWeatherConsent) {
                writeGlobalPauses(prefs, next.globalPauses, accountUid)
                prefs[weatherDecisionKey(accountUid)] = true
                migrated = true
            }
        }
        return migrated
    }

    /** Removes all stored per-group sensor bitmasks for [accountUid]. */
    suspend fun clearAccount(accountUid: String) {
        dataStore.edit { prefs ->
            prefs.remove(accountPreferencesKey(accountUid))
            for (key in listOf(
                KEY_MOTION_PAUSED,
                KEY_WEATHER_PAUSED,
                KEY_LOCATION_PAUSED,
                KEY_HAS_MOTION_CONSENT,
                KEY_HAS_WEATHER_CONSENT,
                KEY_HAS_LOCATION_CONSENT,
            )) {
                prefs.remove(accountGlobalKey(key, accountUid))
            }
            prefs.remove(weatherDecisionKey(accountUid))
            prefs.remove(accountMigrationKey(accountUid))
        }
    }

    private fun Preferences.toGlobalSensorPauses(accountUid: String? = null): GlobalSensorPauses = GlobalSensorPauses(
        motionPaused = this[accountGlobalKey(KEY_MOTION_PAUSED, accountUid)] ?: false,
        weatherPaused = this[accountGlobalKey(KEY_WEATHER_PAUSED, accountUid)] ?: false,
        locationPaused = this[accountGlobalKey(KEY_LOCATION_PAUSED, accountUid)] ?: false,
        hasMotionConsent = this[accountGlobalKey(KEY_HAS_MOTION_CONSENT, accountUid)] ?: false,
        hasWeatherConsent = this[accountGlobalKey(KEY_HAS_WEATHER_CONSENT, accountUid)] ?: false,
        hasLocationConsent = this[accountGlobalKey(KEY_HAS_LOCATION_CONSENT, accountUid)] ?: false,
    )

    private fun Preferences.readHasWeatherDecision(accountUid: String? = null): Boolean {
        val explicit = this[weatherDecisionKey(accountUid)] ?: false
        val consent = this[accountGlobalKey(KEY_HAS_WEATHER_CONSENT, accountUid)] ?: false
        val paused = this[accountGlobalKey(KEY_WEATHER_PAUSED, accountUid)] ?: false
        return explicit || consent || paused
    }

    private fun Preferences.toGroupCapturePreferences(accountUid: String): GroupCapturePreferences {
        val rawMap = this[accountPreferencesKey(accountUid)]
        val parsed: Map<String, Int> = if (rawMap.isNullOrBlank()) {
            emptyMap()
        } else {
            runCatching { json.decodeFromString(bitmaskMapSerializer, rawMap) }
                .getOrDefault(emptyMap())
                .filterValues { it != 0 }
        }
        return GroupCapturePreferences(
            accountUid = accountUid,
            groupBitmasks = parsed,
            globalPauses = toGlobalSensorPauses(accountUid),
            hasWeatherDecision = readHasWeatherDecision(accountUid),
        )
    }

    private fun writeGroupBitmasks(
        prefs: MutablePreferences,
        accountUid: String,
        bitmasks: Map<String, Int>,
    ) {
        val key = accountPreferencesKey(accountUid)
        val nonZero = bitmasks.filterValues { it != 0 }
        if (nonZero.isEmpty()) {
            prefs.remove(key)
        } else {
            prefs[key] = json.encodeToString(bitmaskMapSerializer, nonZero)
        }
    }

    private fun writeGlobalPauses(
        prefs: MutablePreferences,
        pauses: GlobalSensorPauses,
        accountUid: String? = null,
    ) {
        prefs[accountGlobalKey(KEY_MOTION_PAUSED, accountUid)] = pauses.motionPaused
        prefs[accountGlobalKey(KEY_WEATHER_PAUSED, accountUid)] = pauses.weatherPaused
        prefs[accountGlobalKey(KEY_LOCATION_PAUSED, accountUid)] = pauses.locationPaused
        prefs[accountGlobalKey(KEY_HAS_MOTION_CONSENT, accountUid)] = pauses.hasMotionConsent
        prefs[accountGlobalKey(KEY_HAS_WEATHER_CONSENT, accountUid)] = pauses.hasWeatherConsent
        prefs[accountGlobalKey(KEY_HAS_LOCATION_CONSENT, accountUid)] = pauses.hasLocationConsent
    }

    private suspend fun migrateLegacyGlobalPausesIfNeeded(accountUid: String) {
        dataStore.edit { prefs ->
            val migrationKey = accountMigrationKey(accountUid)
            if (prefs[migrationKey] == true) return@edit
            if (prefs[KEY_LEGACY_GLOBAL_OWNER] == null) {
                writeGlobalPauses(prefs, prefs.toGlobalSensorPauses(), accountUid)
                prefs[weatherDecisionKey(accountUid)] = prefs.readHasWeatherDecision()
                prefs[KEY_LEGACY_GLOBAL_OWNER] = accountUid
            }
            prefs[migrationKey] = true
        }
    }

    companion object {
        const val DATASTORE_FILE_NAME = "flashpaper_group_sensors"
        const val ACCOUNT_KEY_PREFIX = "camera.groupSensors."

        private val KEY_MOTION_PAUSED = booleanPreferencesKey("camera.sharing.motionPaused")
        private val KEY_WEATHER_PAUSED = booleanPreferencesKey("camera.sharing.weatherPaused")
        private val KEY_LOCATION_PAUSED = booleanPreferencesKey("camera.sharing.locationPaused")
        private val KEY_HAS_MOTION_CONSENT = booleanPreferencesKey("camera.sharing.hasMotionConsent")
        private val KEY_HAS_WEATHER_CONSENT = booleanPreferencesKey("camera.sharing.hasWeatherConsent")
        private val KEY_HAS_LOCATION_CONSENT = booleanPreferencesKey("camera.sharing.hasLocationConsent")
        private val KEY_HAS_WEATHER_DECISION = booleanPreferencesKey("camera.sharing.hasWeatherDecision")
        private val KEY_LEGACY_GLOBAL_OWNER = stringPreferencesKey("camera.sharing.legacyAccountUid")

        private fun accountGlobalKey(
            legacyKey: Preferences.Key<Boolean>,
            accountUid: String?,
        ): Preferences.Key<Boolean> = if (accountUid == null) {
            legacyKey
        } else {
            booleanPreferencesKey("${legacyKey.name}.$accountUid")
        }

        private fun weatherDecisionKey(accountUid: String?): Preferences.Key<Boolean> =
            accountGlobalKey(KEY_HAS_WEATHER_DECISION, accountUid)

        private fun accountMigrationKey(accountUid: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("camera.sharing.migrated.$accountUid")

        /** Exact DataStore key name for [accountUid]: `"camera.groupSensors.<uid>"`. */
        fun accountPreferencesKeyName(accountUid: String): String =
            "$ACCOUNT_KEY_PREFIX$accountUid"

        internal fun accountPreferencesKey(accountUid: String): Preferences.Key<String> =
            stringPreferencesKey(accountPreferencesKeyName(accountUid))

        /** Creates a production [GroupCapturePreferencesStore] backed by Jetpack DataStore. */
        fun create(
            context: Context,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            fileName: String = DATASTORE_FILE_NAME,
        ): GroupCapturePreferencesStore {
            val appContext = context.applicationContext
            val dataStore = PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { appContext.preferencesDataStoreFile(fileName) },
            )
            return GroupCapturePreferencesStore(dataStore)
        }
    }
}
