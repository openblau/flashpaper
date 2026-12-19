package com.joeblau.flashpaper.core.cloud

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.joeblau.flashpaper.core.model.Constants
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Immutable representation of an unread tap or pending peer media notification item used to
 * reconcile Android's grouped notification stack and launcher badge count from authoritative state.
 */
data class InboxNotificationItem(
    val id: String,
    val title: String,
    val body: String = NotificationHelper.INBOX_BODY,
    val groupId: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Android Notification Channels, state-derived grouped inbox stacking & badge reconciliation,
 * invite/group alerts, deep-link [PendingIntent]s, and the 2-second delayed "No Connectivity" alert.
 */
class NotificationHelper(
    private val context: Context,
    private val smallIconResId: Int = resolveDefaultSmallIcon(context),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isAppInForeground: () -> Boolean = { false },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val appContext: Context = context.applicationContext
    private val notificationIdCounter = AtomicInteger(1000)
    private val groupEventNotificationIdCounter = AtomicInteger(GROUP_EVENT_NOTIFICATION_ID_BASE)
    private val inviteNotificationIdCounter = AtomicInteger(INVITE_NOTIFICATION_ID_BASE)
    private val channelsCreated = AtomicBoolean(false)
    private val channelCreationLock = Any()
    private val reconcileLock = Any()
    private val offlineAlertGeneration = AtomicInteger(0)

    @Volatile
    private var offlineAlertJob: Job? = null

    @Volatile
    private var lastPlaceholderAlertMs: Long = 0L

    /**
     * Ensures all 3 Flashpaper notification channels exist asynchronously on [ioDispatcher]
     * without blocking the Main Thread.
     */
    fun ensureChannelsCreatedAsync() {
        if (channelsCreated.get()) return
        scope.launch(ioDispatcher) {
            createChannels()
        }
    }

    /**
     * Creates all 3 Flashpaper notification channels idempotently (`minSdk = 29` always supports channels):
     * - [CHANNEL_TAPS]: Incoming encrypted photos & videos (heads-up banner, sound, vibration, badge).
     * - [CHANNEL_INVITES]: Group share invitations & Tap-to-Pair invites.
     * - [CHANNEL_SYNC]: Connectivity alerts ("No Connectivity") & background sync status.
     */
    fun createChannels() {
        if (channelsCreated.get()) return
        synchronized(channelCreationLock) {
            if (channelsCreated.get()) return
            val created = runCatching {
                val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return@runCatching false
                val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val tapsChannel = NotificationChannel(
                    CHANNEL_TAPS,
                    "New Taps",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Incoming Flashpaper photos and videos"
                    enableVibration(true)
                    setShowBadge(true)
                    setSound(defaultSoundUri, audioAttrs)
                }

                val invitesChannel = NotificationChannel(
                    CHANNEL_INVITES,
                    "Group Invites",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Invitations to join Flashpaper groups"
                    enableVibration(true)
                    setShowBadge(true)
                    setSound(defaultSoundUri, audioAttrs)
                }

                val syncChannel = NotificationChannel(
                    CHANNEL_SYNC,
                    "Connectivity & Sync",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Offline connectivity alerts and background sync status"
                    enableVibration(false)
                    setShowBadge(false)
                    setSound(defaultSoundUri, audioAttrs)
                }

                val channels = listOf(tapsChannel, invitesChannel, syncChannel)
                manager.createNotificationChannels(channels)
                channels.all { manager.getNotificationChannel(it.id) != null }
            }.getOrDefault(false)
            channelsCreated.set(created)
        }
    }

    private fun isMainThread(): Boolean = runCatching {
        val mainLooper = Looper.getMainLooper()
        mainLooper != null && Looper.myLooper() === mainLooper
    }.getOrDefault(false)

    private fun runOffMainThread(block: () -> Unit) {
        if (isMainThread()) {
            scope.launch(ioDispatcher) { block() }
        } else {
            block()
        }
    }

    fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return runCatching {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * Reconciles Android's grouped tap notification stack ([GROUP_KEY_TAPS]) and launcher badge
     * count directly from the authoritative unread [items] list:
     * - 0 items: cancels all active tap cards, placeholders, and the group summary (badge -> 0).
     * - 1 item: posts a single card under [GROUP_KEY_TAPS] with `number = 1` and cancels any stale summary.
     * - 2+ items: posts silent child cards (`GROUP_ALERT_SUMMARY`, `number = 1` each, overflow folded
     *   into the newest child when exceeding [MAX_VISIBLE_CHILD_NOTIFICATIONS]) plus a single `InboxStyle`
     *   summary (`setGroupSummary(true)`, `number = totalCount`) so OEM launchers summing children and
     *   summary-based launchers both display the exact count (e.g., `10` for 10 unread taps) with a
     *   single sound/heads-up per arrival and zero chime on silent consumption updates.
     */
    @SuppressLint("MissingPermission")
    fun reconcileInboxNotifications(
        items: List<InboxNotificationItem>,
        alertNewArrival: Boolean,
    ) {
        val snapshot = items.toList()
        runOffMainThread {
            reconcileInboxNotificationsSync(snapshot, alertNewArrival)
        }
    }

    @SuppressLint("MissingPermission")
    internal fun reconcileInboxNotificationsSync(
        items: List<InboxNotificationItem>,
        alertNewArrival: Boolean,
    ) {
        synchronized(reconcileLock) {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val compat = NotificationManagerCompat.from(appContext)
            val ordered = deduplicateAndSort(items)
            val active = runCatching { manager?.activeNotifications.orEmpty().toList() }.getOrDefault(emptyList())
                .filter { it.notification.channelId == CHANNEL_TAPS }

            if (ordered.isEmpty()) {
                for (sbn in active) {
                    runCatching { compat.cancel(sbn.tag, sbn.id) }
                }
                lastPlaceholderAlertMs = 0L
                return
            }

            if (alertNewArrival && isAppInForeground()) {
                clearPendingSyncPlaceholderLocked(compat)
                return
            }

            if (!hasNotificationPermission()) return
            createChannels()

            // Build 29 used untagged, sequential IDs. Replace these with the remaining unread taps.
            val legacy = active.filter { it.tag == null && it.id != SUMMARY_NOTIFICATION_ID }
            for (sbn in legacy) runCatching { compat.cancel(sbn.id) }
            val activeTapChildren = active.filter { it.tag == TAP_NOTIFICATION_TAG }
            val hasActiveSummary = active.any { it.tag == null && it.id == SUMMARY_NOTIFICATION_ID }
            val hadActivePlaceholder = active.any { it.tag == PENDING_SYNC_TAG && it.id == PENDING_SYNC_NOTIFICATION_ID }

            if (hadActivePlaceholder) {
                runCatching { compat.cancel(PENDING_SYNC_TAG, PENDING_SYNC_NOTIFICATION_ID) }
            }

            // On silent consumption reconciliation, never resurrect notifications the user already swiped away.
            if (!alertNewArrival && activeTapChildren.isEmpty() && legacy.isEmpty() && !hasActiveSummary && !hadActivePlaceholder) {
                return
            }

            val now = clockMs()
            val recentlyAlertedPlaceholder = hadActivePlaceholder &&
                lastPlaceholderAlertMs > 0L &&
                (now - lastPlaceholderAlertMs) < PLACEHOLDER_DEDUPE_WINDOW_MS
            if (hadActivePlaceholder) {
                lastPlaceholderAlertMs = 0L
            }
            val shouldAlert = alertNewArrival && !isAppInForeground() && !recentlyAlertedPlaceholder

            val visible = ordered.take(MAX_VISIBLE_CHILD_NOTIFICATIONS)
            val desiredIds = visible.map { stableTapNotificationId(it.id) }.toSet()
            for (sbn in activeTapChildren) {
                if (sbn.id !in desiredIds) {
                    runCatching { compat.cancel(TAP_NOTIFICATION_TAG, sbn.id) }
                }
            }

            if (ordered.size == 1) {
                if (hasActiveSummary) {
                    runCatching { compat.cancel(SUMMARY_NOTIFICATION_ID) }
                }
                val item = visible[0]
                val notificationId = stableTapNotificationId(item.id)
                val contentIntent = buildInboxDeepLinkIntent(
                    tapId = item.id,
                    groupId = item.groupId,
                    requestCode = notificationId,
                )
                val notification = NotificationCompat.Builder(appContext, CHANNEL_TAPS)
                    .setSmallIcon(smallIconResId)
                    .setContentTitle(item.title)
                    .setContentText(item.body)
                    .setGroup(GROUP_KEY_TAPS)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setAutoCancel(true)
                    .setWhen(item.timestampMs)
                    .setShowWhen(true)
                    .setNumber(1)
                    .addExtras(
                        Bundle().apply {
                            putString(EXTRA_INTERNAL_TAP_KEY, item.id)
                            if (!item.groupId.isNullOrBlank()) putString(EXTRA_GROUP_ID, item.groupId)
                        },
                    )
                    .apply {
                        if (shouldAlert) {
                            setDefaults(NotificationCompat.DEFAULT_ALL)
                            setOnlyAlertOnce(false)
                            setSilent(false)
                        } else {
                            setOnlyAlertOnce(true)
                            setSilent(true)
                        }
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()
                runCatching { compat.notify(TAP_NOTIFICATION_TAG, notificationId, notification) }
                return
            }

            val totalCount = ordered.size
            val overflowExtra = (totalCount - visible.size).coerceAtLeast(0)
            for ((index, item) in visible.withIndex()) {
                val notificationId = stableTapNotificationId(item.id)
                val badgeWeight = if (index == 0) 1 + overflowExtra else 1
                val sortKey = String.format(Locale.US, "%04d", index)
                val contentIntent = buildInboxDeepLinkIntent(
                    tapId = item.id,
                    groupId = item.groupId,
                    requestCode = notificationId,
                )
                val child = NotificationCompat.Builder(appContext, CHANNEL_TAPS)
                    .setSmallIcon(smallIconResId)
                    .setContentTitle(item.title)
                    .setContentText(item.body)
                    .setGroup(GROUP_KEY_TAPS)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setAutoCancel(true)
                    .setWhen(item.timestampMs)
                    .setShowWhen(true)
                    .setSortKey(sortKey)
                    .setNumber(badgeWeight)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .addExtras(
                        Bundle().apply {
                            putString(EXTRA_INTERNAL_TAP_KEY, item.id)
                            if (!item.groupId.isNullOrBlank()) putString(EXTRA_GROUP_ID, item.groupId)
                        },
                    )
                    .apply {
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()
                runCatching { compat.notify(TAP_NOTIFICATION_TAG, notificationId, child) }
            }

            val newest = ordered.first()
            val summaryTitle = "$totalCount New Taps"
            val inboxStyle = NotificationCompat.InboxStyle().setBigContentTitle(summaryTitle)
            for (item in ordered.take(MAX_SUMMARY_LINES)) {
                inboxStyle.addLine(formatSummaryLine(item))
            }
            val summaryFooter = if (totalCount > MAX_SUMMARY_LINES) {
                "+${totalCount - MAX_SUMMARY_LINES} more"
            } else {
                "$totalCount unread"
            }
            inboxStyle.setSummaryText(summaryFooter)

            val summaryIntent = buildInboxDeepLinkIntent(
                tapId = null,
                groupId = null,
                requestCode = SUMMARY_NOTIFICATION_ID,
            )
            val summary = NotificationCompat.Builder(appContext, CHANNEL_TAPS)
                .setSmallIcon(smallIconResId)
                .setContentTitle(summaryTitle)
                .setContentText(newest.title)
                .setStyle(inboxStyle)
                .setGroup(GROUP_KEY_TAPS)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setWhen(newest.timestampMs)
                .setShowWhen(true)
                .setNumber(totalCount)
                .apply {
                    if (shouldAlert) {
                        setDefaults(NotificationCompat.DEFAULT_ALL)
                        setOnlyAlertOnce(false)
                        setSilent(false)
                    } else {
                        setOnlyAlertOnce(true)
                        setSilent(true)
                    }
                    if (summaryIntent != null) setContentIntent(summaryIntent)
                }
                .build()
            runCatching { compat.notify(SUMMARY_NOTIFICATION_ID, summary) }
        }
    }

    /**
     * Posts a localized inbox alert matching Apple's exact copy while preserving grouped stacking
     * with any existing active tap notifications in the shade.
     */
    @SuppressLint("MissingPermission")
    fun showInboxNotification(
        titles: List<String>,
        tapId: String? = null,
        groupId: String? = null,
        body: String = INBOX_BODY,
    ) {
        if (titles.isEmpty() || isAppInForeground()) return
        val titlesCopy = titles.toList()
        runOffMainThread {
            if (isAppInForeground() || !hasNotificationPermission()) return@runOffMainThread
            synchronized(reconcileLock) {
                val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                val existingItems = runCatching {
                    manager?.activeNotifications.orEmpty()
                        .filter { it.tag == TAP_NOTIFICATION_TAG }
                        .map { sbn ->
                            val extras = sbn.notification.extras
                            InboxNotificationItem(
                                id = extras?.getString(EXTRA_INTERNAL_TAP_KEY) ?: "active-${sbn.id}",
                                title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                                    .ifBlank { "New Tap" },
                                body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                                    .ifBlank { INBOX_BODY },
                                groupId = extras?.getString(EXTRA_GROUP_ID),
                                timestampMs = sbn.notification.`when`.takeIf { it > 0L } ?: sbn.postTime,
                            )
                        }
                }.getOrDefault(emptyList())

                val baseNow = clockMs()
                val newItems = titlesCopy.mapIndexed { idx, title ->
                    val stableId = if (titlesCopy.size == 1 && !tapId.isNullOrBlank()) {
                        tapId
                    } else {
                        "tap-${baseNow}-${notificationIdCounter.incrementAndGet()}-$idx"
                    }
                    InboxNotificationItem(
                        id = stableId,
                        title = title,
                        body = body,
                        groupId = groupId,
                        timestampMs = baseNow + idx,
                    )
                }
                reconcileInboxNotificationsSync(existingItems + newItems, alertNewArrival = true)
            }
        }
    }

    /**
     * Posts a privacy-safe placeholder notification in [GROUP_KEY_TAPS] when a high-priority FCM
     * `inbox_sync` push times out (e.g., slow cellular or large `VideoEnvelope`) and hands off to
     * expedited WorkManager, preventing FCM from deprioritizing future high-priority pushes.
     * Replaced silently in place once decryption completes.
     */
    @SuppressLint("MissingPermission")
    fun showPendingSyncPlaceholder(recordType: String? = null) {
        if (isAppInForeground()) return
        runOffMainThread {
            synchronized(reconcileLock) {
                if (isAppInForeground() || !hasNotificationPermission()) return@synchronized
                createChannels()
                val title = if (recordType.equals("VideoEnvelope", ignoreCase = true)) {
                    "New Video"
                } else {
                    "New Tap"
                }
                val contentIntent = buildInboxDeepLinkIntent(
                    tapId = null,
                    groupId = null,
                    requestCode = PENDING_SYNC_NOTIFICATION_ID,
                )
                val now = clockMs()
                val notification = NotificationCompat.Builder(appContext, CHANNEL_TAPS)
                    .setSmallIcon(smallIconResId)
                    .setContentTitle(title)
                    .setContentText(INBOX_BODY)
                    .setGroup(GROUP_KEY_TAPS)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setAutoCancel(true)
                    .setWhen(now)
                    .setShowWhen(true)
                    .setNumber(1)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .apply {
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()
                val posted = runCatching {
                    NotificationManagerCompat.from(appContext)
                        .notify(PENDING_SYNC_TAG, PENDING_SYNC_NOTIFICATION_ID, notification)
                    true
                }.getOrDefault(false)
                if (posted) {
                    lastPlaceholderAlertMs = now
                }
            }
        }
    }

    fun clearPendingSyncPlaceholder() {
        runOffMainThread {
            synchronized(reconcileLock) {
                clearPendingSyncPlaceholderLocked(NotificationManagerCompat.from(appContext))
            }
        }
    }

    private fun clearPendingSyncPlaceholderLocked(compat: NotificationManagerCompat) {
        runCatching { compat.cancel(PENDING_SYNC_TAG, PENDING_SYNC_NOTIFICATION_ID) }
        lastPlaceholderAlertMs = 0L
    }

    /**
     * Builds a quiet foreground notification for expedited WorkManager runs on API 29-30.
     */
    fun buildSyncForegroundNotification(): Notification {
        createChannels()
        return NotificationCompat.Builder(appContext, CHANNEL_SYNC)
            .setSmallIcon(smallIconResId)
            .setContentTitle("Flashpaper")
            .setContentText("Receiving new taps")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    /**
     * Posts a group membership update (e.g., member joined, membership confirmed) on [CHANNEL_INVITES]
     * so non-media group events do not pollute the unread tap stack or badge count.
     */
    @SuppressLint("MissingPermission")
    fun showGroupEventNotification(
        title: String,
        body: String,
        groupId: String? = null,
    ) {
        if (isAppInForeground()) return
        val cleanTitle = title.trim().ifEmpty { "Flashpaper" }
        val cleanBody = body.trim().ifEmpty { return }
        runOffMainThread {
            synchronized(reconcileLock) {
                if (isAppInForeground() || !hasNotificationPermission()) return@synchronized
                createChannels()
                val notificationId = groupEventNotificationIdCounter.incrementAndGet()
                val contentIntent = buildInboxDeepLinkIntent(
                    tapId = null,
                    groupId = groupId,
                    requestCode = notificationId,
                )
                val notification = NotificationCompat.Builder(appContext, CHANNEL_INVITES)
                    .setSmallIcon(smallIconResId)
                    .setContentTitle(cleanTitle)
                    .setContentText(cleanBody)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_SOCIAL)
                    .setAutoCancel(true)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .apply {
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()

                runCatching {
                    NotificationManagerCompat.from(appContext)
                        .notify(GROUP_EVENT_NOTIFICATION_TAG, notificationId, notification)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun showInviteNotification(
        groupName: String,
        inviteUrl: String,
    ) {
        val canonicalUrl = InviteLinkParser.canonicalizeInviteUrl(inviteUrl) ?: return
        val cleanName = groupName.trim().ifEmpty { "Flashpaper group" }
        runOffMainThread {
            synchronized(reconcileLock) {
                if (isAppInForeground() || !hasNotificationPermission()) return@synchronized
                createChannels()
                val notificationId = inviteNotificationIdCounter.incrementAndGet()
                val contentIntent = buildInviteDeepLinkIntent(canonicalUrl, notificationId)

                val notification = NotificationCompat.Builder(appContext, CHANNEL_INVITES)
                    .setSmallIcon(smallIconResId)
                    .setContentTitle("Join Flashpaper group")
                    .setContentText("You’re invited to join “$cleanName”.")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_SOCIAL)
                    .setAutoCancel(true)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .apply {
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()

                runCatching {
                    NotificationManagerCompat.from(appContext)
                        .notify(INVITE_NOTIFICATION_TAG, notificationId, notification)
                }
            }
        }
    }

    /**
     * Exact 1:1 mirror of Apple's `UNNotificationRequest.noConnectivity`:
     * schedules a 2-second delayed alert ("No Connectivity") when transitioning offline;
     * automatically cancelled if connectivity recovers within the 2-second grace window.
     */
    fun scheduleNoConnectivityAlert(delayMs: Long = NO_CONNECTIVITY_DELAY_MS) {
        val generation = offlineAlertGeneration.incrementAndGet()
        offlineAlertJob?.cancel()
        offlineAlertJob = scope.launch(ioDispatcher) {
            if (delayMs > 0L) delay(delayMs)
            synchronized(reconcileLock) {
                if (generation == offlineAlertGeneration.get()) postNoConnectivityAlertNow()
            }
        }
    }

    fun cancelNoConnectivityAlert() {
        offlineAlertGeneration.incrementAndGet()
        offlineAlertJob?.cancel()
        offlineAlertJob = null
        runOffMainThread {
            synchronized(reconcileLock) {
                runCatching {
                    NotificationManagerCompat.from(appContext).cancel(NO_CONNECTIVITY_NOTIFICATION_ID)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun postNoConnectivityAlertNow() {
        if (!hasNotificationPermission()) return
        createChannels()
        val contentIntent = buildInboxDeepLinkIntent(
            tapId = null,
            groupId = null,
            requestCode = NO_CONNECTIVITY_NOTIFICATION_ID,
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_SYNC)
            .setSmallIcon(smallIconResId)
            .setContentTitle(NO_CONNECTIVITY_TITLE)
            .setContentText(NO_CONNECTIVITY_BODY)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setDefaults(NotificationCompat.DEFAULT_SOUND)
            .apply {
                if (contentIntent != null) setContentIntent(contentIntent)
            }
            .build()

        runCatching {
            NotificationManagerCompat.from(appContext)
                .notify(NO_CONNECTIVITY_NOTIFICATION_ID, notification)
        }
    }

    private fun buildInboxDeepLinkIntent(
        tapId: String?,
        groupId: String?,
        requestCode: Int = notificationIdCounter.incrementAndGet(),
    ): PendingIntent? {
        val intent = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
            ?: Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://${Constants.INVITE_HOST}${Constants.FLASH_LINK_PATH_PREFIX}inbox"),
            ).setPackage(appContext.packageName)

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        intent.putExtra(EXTRA_OPEN_INBOX, true)
        if (!tapId.isNullOrBlank()) intent.putExtra(EXTRA_TAP_ID, tapId)
        if (!groupId.isNullOrBlank()) intent.putExtra(EXTRA_GROUP_ID, groupId)

        return runCatching {
            PendingIntent.getActivity(
                appContext,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
    }

    private fun buildInviteDeepLinkIntent(canonicalInviteUrl: String, requestCode: Int): PendingIntent? {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(canonicalInviteUrl)).apply {
            setPackage(appContext.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_INVITE_URL, canonicalInviteUrl)
        }
        return runCatching {
            PendingIntent.getActivity(
                appContext,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
    }

    companion object {
        const val CHANNEL_TAPS: String = "flashpaper_taps"
        const val CHANNEL_INVITES: String = "flashpaper_invites"
        const val CHANNEL_SYNC: String = "flashpaper_sync"

        const val GROUP_KEY_TAPS: String = "com.joeblau.flashpaper.group.TAPS"
        const val TAP_NOTIFICATION_TAG: String = "flashpaper_tap"
        const val PENDING_SYNC_TAG: String = "flashpaper_pending_sync"
        const val GROUP_EVENT_NOTIFICATION_TAG: String = "flashpaper_group_event"
        const val INVITE_NOTIFICATION_TAG: String = "flashpaper_group_invite"
        const val SUMMARY_NOTIFICATION_ID: Int = 2000
        const val PENDING_SYNC_NOTIFICATION_ID: Int = 2001
        const val SYNC_FOREGROUND_NOTIFICATION_ID: Int = 2002

        const val MAX_VISIBLE_CHILD_NOTIFICATIONS: Int = 20
        private const val MAX_SUMMARY_LINES: Int = 5
        private const val PLACEHOLDER_DEDUPE_WINDOW_MS: Long = 20_000L

        const val EXTRA_OPEN_INBOX: String = "com.joeblau.flashpaper.extra.OPEN_INBOX"
        const val EXTRA_TAP_ID: String = "com.joeblau.flashpaper.extra.TAP_ID"
        const val EXTRA_GROUP_ID: String = "com.joeblau.flashpaper.extra.GROUP_ID"
        const val EXTRA_INVITE_URL: String = "com.joeblau.flashpaper.extra.INVITE_URL"
        private const val EXTRA_INTERNAL_TAP_KEY: String = "com.joeblau.flashpaper.extra.INTERNAL_TAP_KEY"

        const val INBOX_BODY: String = "Tap to view in Flashpaper."
        const val NO_CONNECTIVITY_TITLE: String = "No Connectivity"
        const val NO_CONNECTIVITY_BODY: String =
            "You are currently not connected to the Internet, please connect to cellular or Wi-Fi."
        const val NO_CONNECTIVITY_DELAY_MS: Long = 2_000L

        private const val NO_CONNECTIVITY_NOTIFICATION_ID: Int = 9001
        private const val GROUP_EVENT_NOTIFICATION_ID_BASE: Int = 110_000_000
        private const val INVITE_NOTIFICATION_ID_BASE: Int = 200_000_000

        fun stableTapNotificationId(tapId: String): Int {
            val hash = (tapId.hashCode() and 0x7FFFFFFF) % 100_000_000
            return 10_000 + hash
        }

        fun formatPhotoFrom(senderName: String): String =
            "Photo from ${senderName.trim().ifEmpty { "Flashpaper" }}"

        fun formatVideoFrom(senderName: String): String =
            "Video from ${senderName.trim().ifEmpty { "Flashpaper" }}"

        fun formatInboxSummaryTitle(titles: List<String>): String = when (titles.size) {
            0 -> "New Tap"
            1 -> titles[0]
            else -> "${titles.size} New Taps"
        }

        private fun deduplicateAndSort(items: List<InboxNotificationItem>): List<InboxNotificationItem> {
            if (items.isEmpty()) return emptyList()
            val byId = LinkedHashMap<String, InboxNotificationItem>(items.size)
            for (item in items) {
                val existing = byId[item.id]
                if (existing == null || item.timestampMs >= existing.timestampMs) {
                    byId[item.id] = item
                }
            }
            return byId.values.sortedWith(
                compareByDescending<InboxNotificationItem> { it.timestampMs }
                    .thenByDescending { it.id },
            )
        }

        private fun formatSummaryLine(item: InboxNotificationItem): String {
            val cleanBody = item.body.trim()
            return if (cleanBody.isNotEmpty() && cleanBody != INBOX_BODY) {
                "${item.title} \u2022 $cleanBody"
            } else {
                item.title
            }
        }

        private fun resolveDefaultSmallIcon(context: Context): Int {
            val appIcon = runCatching { context.applicationContext.applicationInfo.icon }.getOrDefault(0)
            return if (appIcon != 0) appIcon else android.R.drawable.ic_dialog_info
        }
    }
}
