package com.joeblau.flashpaper.core.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.joeblau.flashpaper.core.model.FlashGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 1:1 mirror of Apple's `MessageFlushWindow` (`CKContainer+Messages.swift:57-94`).
 */
enum class MessageFlushWindow(
    val rawValue: String,
    val title: String,
    val shortDescription: String,
) {
    ONE_WEEK(
        rawValue = "oneWeek",
        title = "Older than 1 Week",
        shortDescription = "older than 1 week",
    ),
    ONE_MONTH(
        rawValue = "oneMonth",
        title = "Older than 1 Month",
        shortDescription = "older than 1 month",
    ),
    ONE_YEAR(
        rawValue = "oneYear",
        title = "Older than 1 Year",
        shortDescription = "older than 1 year",
    ),
    ALL(
        rawValue = "all",
        title = "All Eligible Messages",
        shortDescription = "undownloaded",
    ),
    ;

    /**
     * Exact Gregorian calendar cutoff matching Apple's `Calendar(identifier: .gregorian)`
     * `.date(byAdding:)` semantics. Returns `null` for [ALL].
     */
    fun cutoffEpochMs(
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneOffset.UTC,
    ): Long? {
        val now = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
        return when (this) {
            ONE_WEEK -> now.minusDays(7).toInstant().toEpochMilli()
            ONE_MONTH -> now.minusMonths(1).toInstant().toEpochMilli()
            ONE_YEAR -> now.minusYears(1).toInstant().toEpochMilli()
            ALL -> null
        }
    }

    companion object {
        fun fromRaw(raw: String?): MessageFlushWindow? =
            entries.firstOrNull { it.rawValue == raw }
    }
}

/**
 * 1:1 mirror of Apple's `AutoFlushPolicy` (`CKContainer+Messages.swift:96-140`).
 * Intentionally excludes `ALL` so automatic retention never wipes brand-new undownloaded taps.
 */
enum class AutoFlushPolicy(
    val rawValue: String,
    val title: String,
    val subtitle: String,
    val flushWindow: MessageFlushWindow?,
) {
    OFF(
        rawValue = "off",
        title = "Off",
        subtitle = "Off \u2014 keep undownloaded messages until opened",
        flushWindow = null,
    ),
    ONE_WEEK(
        rawValue = "oneWeek",
        title = "1 Week",
        subtitle = "Automatically flush messages older than 1 week",
        flushWindow = MessageFlushWindow.ONE_WEEK,
    ),
    ONE_MONTH(
        rawValue = "oneMonth",
        title = "1 Month",
        subtitle = "Automatically flush messages older than 1 month",
        flushWindow = MessageFlushWindow.ONE_MONTH,
    ),
    ONE_YEAR(
        rawValue = "oneYear",
        title = "1 Year",
        subtitle = "Automatically flush messages older than 1 year",
        flushWindow = MessageFlushWindow.ONE_YEAR,
    ),
    ;

    companion object {
        fun fromRaw(raw: String?): AutoFlushPolicy =
            entries.firstOrNull { it.rawValue == raw } ?: OFF
    }
}

/**
 * 1:1 mirror of Apple's `MessageFlushReport`.
 */
data class MessageFlushReport(
    val scannedCount: Int,
    val matchedCount: Int,
    val deletedCount: Int,
    val failedCount: Int,
)

/**
 * Lightweight metadata-only server record header scanned during manual and automatic flush passes.
 */
data class FlushableServerRecord(
    val recordId: String,
    val recordType: String,
    val scope: CloudDatabaseScope,
    val groupId: String?,
    val createdAtEpochMs: Long?,
    val recipientUid: String?,
    val creatorUid: String?,
)

/**
 * Pure, testable routing & flush-eligibility engine mirroring Apple's `MessageRoutingHelper`
 * (`CKContainer+Messages.swift:187-310`).
 */
object MessageRoutingHelper {
    /**
     * Legacy individually addressed movie messages carry this prefix and MUST NEVER be flushed
     * so older clients can download them reliably.
     */
    const val LEGACY_MOVIE_PREFIX: String = "movie-"

    /**
     * Extracts unique recipient UIDs from [group], keeping only owners and accepted participants,
     * excluding [currentUserUid], preserving order.
     */
    fun recipientUids(group: FlashGroup, currentUserUid: String): List<String> {
        val seen = LinkedHashSet<String>(group.members.size)
        for (member in group.members) {
            if (!member.isOwner && !member.isAccepted) continue
            val uid = member.uid.trim()
            if (uid.isEmpty() || uid == currentUserUid) continue
            seen.add(uid)
        }
        return seen.toList()
    }

    fun isAuthorizedSender(
        scope: CloudDatabaseScope,
        groupId: String?,
        senderUid: String,
        acceptedMembersByGroup: Map<String, Set<String>>,
    ): Boolean {
        val allowed = if (groupId != null) {
            acceptedMembersByGroup[groupId] ?: return false
        } else if (scope == CloudDatabaseScope.PUBLIC) {
            acceptedMembersByGroup.values.flatten().toSet()
        } else {
            return false
        }
        return senderUid in allowed
    }

    /**
     * Enforces Apple's exact undownloaded-message flush eligibility & video protection rules:
     *
     * 1. **Protected Video Exclusion (Hard Invariant)**:
     *    `VideoEnvelope`, `VideoReceipt`, and legacy `"movie-*"` `Message` records are NEVER flushed,
     *    even under [MessageFlushWindow.ALL].
     * 2. **Inclusive Age Cutoff**:
     *    When [window] has a cutoff, requires `createdAtEpochMs != null && createdAtEpochMs <= cutoff`.
     * 3. **Scope Ownership Boundaries**:
     *    - [CloudDatabaseScope.PRIVATE] (groups owned by the current user): eligible regardless of
     *      sender or recipient because it consumes the owner's storage quota.
     *    - [CloudDatabaseScope.SHARED] / [CloudDatabaseScope.PUBLIC]: ONLY records sent by OR
     *      addressed to [currentUserUid] so other members' messages are never deleted.
     */
    fun shouldFlush(
        record: FlushableServerRecord,
        currentUserUid: String,
        window: MessageFlushWindow,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneOffset.UTC,
    ): Boolean {
        if (record.recordType != CloudRecordType.MESSAGE) return false
        if (record.recordId.startsWith(LEGACY_MOVIE_PREFIX)) return false

        return shouldFlush(
            createdAtEpochMs = record.createdAtEpochMs,
            recipientUid = record.recipientUid,
            creatorUid = record.creatorUid,
            scope = record.scope,
            currentUserUid = currentUserUid,
            window = window,
            nowEpochMs = nowEpochMs,
            zoneId = zoneId,
        )
    }

    fun shouldFlush(
        createdAtEpochMs: Long?,
        recipientUid: String?,
        creatorUid: String?,
        scope: CloudDatabaseScope,
        currentUserUid: String,
        window: MessageFlushWindow,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneOffset.UTC,
    ): Boolean {
        val cutoff = window.cutoffEpochMs(nowEpochMs = nowEpochMs, zoneId = zoneId)
        if (cutoff != null) {
            if (createdAtEpochMs == null || createdAtEpochMs > cutoff) {
                return false
            }
        }

        return when (scope) {
            CloudDatabaseScope.PRIVATE -> true
            CloudDatabaseScope.SHARED, CloudDatabaseScope.PUBLIC ->
                recipientUid == currentUserUid || creatorUid == currentUserUid
        }
    }
}

/**
 * 1:1 mirror of Apple's `ProcessedMessageStore` (`CKContainer+Messages.swift:151-184`):
 * tracks up to 500 already-downloaded message / video-envelope IDs in FIFO order inside DataStore
 * so taps are never duplicated even when server cleanup fails due to offline transitions.
 */
class ProcessedMessageStore(
    private val dataStore: DataStore<Preferences>,
    private val keyName: String = DEFAULT_KEY_NAME,
) {
    private val prefKey = stringPreferencesKey(keyName)
    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(String.serializer())
    private val mutex = Mutex()

    suspend fun recordNames(): Set<String> = readOrderedList().toSet()

    suspend fun contains(recordName: String): Boolean = recordName in readOrderedList()

    suspend fun markProcessed(recordNames: Collection<String>) {
        if (recordNames.isEmpty()) return
        mutex.withLock {
            dataStore.edit { prefs ->
                val existing = decodeList(prefs[prefKey]).toMutableList()
                val seen = existing.toHashSet()
                for (name in recordNames) {
                    if (name.isNotBlank() && seen.add(name)) {
                        existing.add(name)
                    }
                }
                val trimmed = if (existing.size > MAX_STORED_IDS) {
                    existing.subList(existing.size - MAX_STORED_IDS, existing.size)
                } else {
                    existing
                }
                prefs[prefKey] = json.encodeToString(listSerializer, trimmed)
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            dataStore.edit { prefs -> prefs.remove(prefKey) }
        }
    }

    private suspend fun readOrderedList(): List<String> {
        val prefs = dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()
        return decodeList(prefs[prefKey])
    }

    private fun decodeList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(listSerializer, raw) }.getOrDefault(emptyList())
    }

    companion object {
        const val MAX_STORED_IDS: Int = 500
        const val DEFAULT_KEY_NAME: String = "processed_message_record_names"
    }
}

/**
 * Sync result mirror of iOS `UIBackgroundFetchResult`.
 */
enum class InboxSyncOutcome {
    NEW_DATA,
    NO_DATA,
    FAILED,
}

/**
 * Single-flight + push-coalescing inbox scan coordinator mirroring Apple's
 * `InboxRefreshCoordinator` (`CKContainer+Messages.swift:315-337`).
 *
 * When a silent push arrives while an active foreground poll is already scanning,
 * marks `needsRefresh = true` and loops exactly once more on completion so no tap is missed
 * without ever running overlapping inbox scans.
 */
class InboxRefreshCoordinator(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val mutex = Mutex()
    private var active: CompletableDeferred<InboxSyncOutcome>? = null
    private var needsRefresh: Boolean = false

    suspend fun request(
        triggeredByPush: Boolean,
        scan: suspend () -> InboxSyncOutcome,
    ): InboxSyncOutcome {
        val deferredToAwait: CompletableDeferred<InboxSyncOutcome> = mutex.withLock {
            val existing = active
            if (existing != null) {
                if (triggeredByPush) {
                    needsRefresh = true
                }
                return@withLock existing
            }

            val created = CompletableDeferred<InboxSyncOutcome>()
            active = created
            scope.launch {
                var result = InboxSyncOutcome.NO_DATA
                try {
                    while (true) {
                        mutex.withLock { needsRefresh = false }
                        val next = scan()
                        if (result != InboxSyncOutcome.NEW_DATA) {
                            result = next
                        }
                        val repeatAgain = mutex.withLock {
                            if (needsRefresh) {
                                true
                            } else {
                                active = null
                                false
                            }
                        }
                        if (!repeatAgain) break
                    }
                    created.complete(result)
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            active = null
                            needsRefresh = false
                        }
                        created.complete(InboxSyncOutcome.FAILED)
                    }
                }
            }
            created
        }
        return deferredToAwait.await()
    }
}
