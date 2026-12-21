package com.joeblau.flashpaper.core.sensors

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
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
import java.util.concurrent.ConcurrentHashMap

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
         * - [SensorSetting.MOTION], [SensorSetting.WEATHER], and [SensorSetting.LOCATION]
         *   require their explicit consent flag and must not be globally paused.
         */
        fun isGloballyAllowed(
            setting: SensorSetting,
            globalPauses: GlobalSensorPauses,
        ): Boolean = when (setting) {
            SensorSetting.LOCK -> true
            SensorSetting.MOTION -> globalPauses.hasMotionConsent && !globalPauses.motionPaused
            SensorSetting.LOCATION -> globalPauses.hasLocationConsent && !globalPauses.locationPaused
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

    /**
     * Observes global sensor pause and consent flags for [accountUid] (#101 C0480).
     * A null [accountUid] reads the legacy device-wide keys; the first account to read them
     * inherits them once (#95 G1_113).
     */
    fun observeGlobalPauses(accountUid: String? = null): Flow<GlobalSensorPauses> {
        if (accountUid == null) return safeData.map { prefs -> prefs.toGlobalSensorPauses(null) }
        return flow {
            migrateLegacyGlobalPausesIfNeeded(accountUid)
            emitAll(safeData.map { prefs -> prefs.toGlobalSensorPauses(accountUid) })
        }
    }

    /** Reads the current [GlobalSensorPauses] snapshot for [accountUid]. */
    suspend fun readGlobalPauses(accountUid: String? = null): GlobalSensorPauses =
        observeGlobalPauses(accountUid).first()

    /** Reads whether [accountUid] has explicitly decided on weather sharing. */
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
        var result = GroupCapturePreferences(accountUid = accountUid)
        dataStore.edit { prefs ->
            applyLegacyGlobalPausesMigration(prefs, accountUid)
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
        var result = GroupCapturePreferences(accountUid = accountUid)
        dataStore.edit { prefs ->
            applyLegacyGlobalPausesMigration(prefs, accountUid)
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
        accountUid: String?,
        setting: SensorSetting,
        enabled: Boolean,
    ): GlobalSensorPauses {
        if (setting == SensorSetting.LOCK) return readGlobalPauses(accountUid)
        var updated = GlobalSensorPauses()
        dataStore.edit { prefs ->
            if (accountUid != null) applyLegacyGlobalPausesMigration(prefs, accountUid)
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
            writeGlobalPauses(prefs, accountUid, updated)
            if (setting == SensorSetting.WEATHER) {
                prefs[weatherDecisionKey(accountUid)] = true
            }
        }
        return updated
    }

    /** Same as the account-first overload; kept for #95 call sites (`accountUid` last). */
    suspend fun setGlobalSharing(
        setting: SensorSetting,
        enabled: Boolean,
        accountUid: String? = null,
    ): GlobalSensorPauses = setGlobalSharing(accountUid, setting, enabled)

    /** Applies an arbitrary atomic update to [accountUid]'s [GlobalSensorPauses]. */
    suspend fun updateGlobalPauses(
        accountUid: String? = null,
        transform: (GlobalSensorPauses) -> GlobalSensorPauses,
    ): GlobalSensorPauses {
        var updated = GlobalSensorPauses()
        dataStore.edit { prefs ->
            if (accountUid != null) applyLegacyGlobalPausesMigration(prefs, accountUid)
            val current = prefs.toGlobalSensorPauses(accountUid)
            updated = transform(current)
            writeGlobalPauses(prefs, accountUid, updated)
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
        var migrated = false
        dataStore.edit { prefs ->
            applyLegacyGlobalPausesMigration(prefs, accountUid)
            val current = prefs.toGroupCapturePreferences(accountUid)
            val next = current.applyLegacyWeatherMigration(groupIds)
            if (next.globalPauses.hasWeatherConsent && !current.globalPauses.hasWeatherConsent) {
                writeGlobalPauses(prefs, accountUid, next.globalPauses)
                prefs[weatherDecisionKey(accountUid)] = true
                migrated = true
            }
        }
        return migrated
    }

    /**
     * Moves per-group bitmasks from old group ids to new ones for [accountUid] (#85 C0123), e.g.
     * when a remote peer's key rotation renames a phone tile. A bitmask already saved under the
     * new id wins; the old id is always removed. Running it again changes nothing.
     */
    suspend fun renameGroups(accountUid: String, renames: Map<String, String>) {
        if (renames.isEmpty()) return
        dataStore.edit { prefs ->
            val current = prefs.toGroupCapturePreferences(accountUid).groupBitmasks
            val updated = renameGroupBitmasks(current, renames)
            if (updated != current) writeGroupBitmasks(prefs, accountUid, updated)
        }
    }

    /** Removes all stored group choices, pauses, and consent for [accountUid]. */
    suspend fun clearAccount(accountUid: String) {
        dataStore.edit { prefs ->
            prefs.remove(accountPreferencesKey(accountUid))
            globalSensorKeys(accountUid).forEach(prefs::remove)
            prefs.remove(weatherDecisionKey(accountUid))
            prefs.remove(accountMigrationKey(accountUid))
        }
    }

    private fun Preferences.toGlobalSensorPauses(accountUid: String?): GlobalSensorPauses = GlobalSensorPauses(
        motionPaused = this[motionPausedKey(accountUid)] ?: false,
        weatherPaused = this[weatherPausedKey(accountUid)] ?: false,
        locationPaused = this[locationPausedKey(accountUid)] ?: false,
        hasMotionConsent = this[motionConsentKey(accountUid)] ?: false,
        hasWeatherConsent = this[weatherConsentKey(accountUid)] ?: false,
        hasLocationConsent = this[locationConsentKey(accountUid)] ?: false,
    )

    private fun Preferences.readHasWeatherDecision(accountUid: String?): Boolean {
        val explicit = this[weatherDecisionKey(accountUid)] ?: false
        val consent = this[weatherConsentKey(accountUid)] ?: false
        val paused = this[weatherPausedKey(accountUid)] ?: false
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
        accountUid: String?,
        pauses: GlobalSensorPauses,
    ) {
        prefs[motionPausedKey(accountUid)] = pauses.motionPaused
        prefs[weatherPausedKey(accountUid)] = pauses.weatherPaused
        prefs[locationPausedKey(accountUid)] = pauses.locationPaused
        prefs[motionConsentKey(accountUid)] = pauses.hasMotionConsent
        prefs[weatherConsentKey(accountUid)] = pauses.hasWeatherConsent
        prefs[locationConsentKey(accountUid)] = pauses.hasLocationConsent
    }

    private fun Preferences.hasAnyGlobalSensorPreference(accountUid: String?): Boolean =
        globalSensorKeys(accountUid).any { this[it] != null } || this[weatherDecisionKey(accountUid)] != null

    private fun applyLegacyGlobalPausesMigration(prefs: MutablePreferences, accountUid: String) {
        if (!isEligibleLegacyOwnerUid(accountUid)) return
        val migrationKey = accountMigrationKey(accountUid)
        if (prefs[migrationKey] == true) return
        val currentOwner = prefs[KEY_LEGACY_GLOBAL_OWNER]
        if (currentOwner == null || !isEligibleLegacyOwnerUid(currentOwner)) {
            // Repair installs where a prior build let the synthetic "local" placeholder claim
            // legacy ownership: reclaim saved legacy/local global pauses for this real account.
            val sourceUid = if (currentOwner == SYNTHETIC_LOCAL_ACCOUNT_UID &&
                prefs.hasAnyGlobalSensorPreference(SYNTHETIC_LOCAL_ACCOUNT_UID)
            ) {
                SYNTHETIC_LOCAL_ACCOUNT_UID
            } else {
                null
            }
            writeGlobalPauses(prefs, accountUid, prefs.toGlobalSensorPauses(sourceUid))
            prefs[weatherDecisionKey(accountUid)] = prefs.readHasWeatherDecision(sourceUid)
            prefs[KEY_LEGACY_GLOBAL_OWNER] = accountUid
        }
        prefs[migrationKey] = true
    }

    private suspend fun migrateLegacyGlobalPausesIfNeeded(accountUid: String) {
        if (!isEligibleLegacyOwnerUid(accountUid)) return
        dataStore.edit { prefs ->
            applyLegacyGlobalPausesMigration(prefs, accountUid)
        }
    }

    companion object {
        const val DATASTORE_FILE_NAME = "flashpaper_group_sensors"
        const val ACCOUNT_KEY_PREFIX = "camera.groupSensors."
        internal const val SYNTHETIC_LOCAL_ACCOUNT_UID = "local"
        private const val GLOBAL_KEY_PREFIX = "camera.sharing."

        /** Rejects blank and synthetic placeholder UIDs (`"local"`, `"."`, `".."`) from claiming legacy global settings. */
        fun isEligibleLegacyOwnerUid(accountUid: String?): Boolean {
            val trimmed = accountUid?.trim() ?: return false
            return trimmed.isNotEmpty() &&
                !trimmed.equals(SYNTHETIC_LOCAL_ACCOUNT_UID, ignoreCase = true) &&
                trimmed != "." &&
                trimmed != ".."
        }

        private val sharedStores = ConcurrentHashMap<String, GroupCapturePreferencesStore>()

        private val KEY_LEGACY_GLOBAL_OWNER = stringPreferencesKey("camera.sharing.legacyAccountUid")

        /** Null selects the legacy device-wide key (`camera.sharing.<suffix>`). */
        private fun globalKey(accountUid: String?, suffix: String): Preferences.Key<Boolean> =
            if (accountUid == null) {
                booleanPreferencesKey("$GLOBAL_KEY_PREFIX$suffix")
            } else {
                booleanPreferencesKey("$GLOBAL_KEY_PREFIX$accountUid.$suffix")
            }

        private fun accountMigrationKey(accountUid: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("camera.sharing.migrated.$accountUid")

        private fun motionPausedKey(accountUid: String?) = globalKey(accountUid, "motionPaused")
        private fun weatherPausedKey(accountUid: String?) = globalKey(accountUid, "weatherPaused")
        private fun locationPausedKey(accountUid: String?) = globalKey(accountUid, "locationPaused")
        private fun motionConsentKey(accountUid: String?) = globalKey(accountUid, "hasMotionConsent")
        private fun weatherConsentKey(accountUid: String?) = globalKey(accountUid, "hasWeatherConsent")
        private fun locationConsentKey(accountUid: String?) = globalKey(accountUid, "hasLocationConsent")
        private fun weatherDecisionKey(accountUid: String?) = globalKey(accountUid, "hasWeatherDecision")

        private fun globalSensorKeys(accountUid: String?): Set<Preferences.Key<Boolean>> = setOf(
            motionPausedKey(accountUid),
            weatherPausedKey(accountUid),
            locationPausedKey(accountUid),
            motionConsentKey(accountUid),
            weatherConsentKey(accountUid),
            locationConsentKey(accountUid),
        )

        /** Pure rename behind [renameGroups]: keeps existing new-id bitmasks and drops every old id. */
        fun renameGroupBitmasks(bitmasks: Map<String, Int>, renames: Map<String, String>): Map<String, Int> {
            val updated = bitmasks.toMutableMap()
            for ((old, new) in renames) {
                if (old == new) continue
                val mask = updated.remove(old) ?: continue
                if (bitmasks[new] == null && updated[new] == null) updated[new] = mask
            }
            return updated.toMap()
        }

        /** Exact DataStore key name for [accountUid]: `"camera.groupSensors.<uid>"`. */
        fun accountPreferencesKeyName(accountUid: String): String =
            "$ACCOUNT_KEY_PREFIX$accountUid"

        internal fun accountPreferencesKey(accountUid: String): Preferences.Key<String> =
            stringPreferencesKey(accountPreferencesKeyName(accountUid))

        /** Creates or returns the single store for the resolved sensor preferences file. */
        fun create(
            context: Context,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            fileName: String = DATASTORE_FILE_NAME,
        ): GroupCapturePreferencesStore {
            val appContext = context.applicationContext
            val file = appContext.preferencesDataStoreFile(fileName)
            return sharedStores.computeIfAbsent(file.absolutePath) {
                val dataStore = PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = { file },
                )
                GroupCapturePreferencesStore(dataStore)
            }
        }
    }
}
