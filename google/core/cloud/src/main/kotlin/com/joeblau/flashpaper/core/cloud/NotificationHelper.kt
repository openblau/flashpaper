package com.joeblau.flashpaper.core.cloud

import android.Manifest
import android.annotation.SuppressLint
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android Notification Channels, localized inbox & invite alerts, deep-link [PendingIntent]s,
 * and the 2-second delayed "No Connectivity" alert mirroring Apple's
 * `UNNotificationRequest+Extensions.swift` and `CKContainer+Messages.swift:postLocalNotification`.
 */
class NotificationHelper(
    private val context: Context,
    private val smallIconResId: Int = resolveDefaultSmallIcon(context),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isAppInForeground: () -> Boolean = { false },
) {
    private val appContext: Context = context.applicationContext
    private val notificationIdCounter = AtomicInteger(1000)
    private val channelsCreated = AtomicBoolean(false)

    @Volatile
    private var offlineAlertJob: Job? = null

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
     * - [CHANNEL_SYNC]: Connectivity alerts ("No Connectivity") & sync status.
     */
    fun createChannels() {
        if (!channelsCreated.compareAndSet(false, true)) return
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

            manager.createNotificationChannels(listOf(tapsChannel, invitesChannel, syncChannel))
            true
        }.getOrDefault(false)
        if (!created) {
            channelsCreated.set(false)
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
     * Posts a localized inbox alert matching Apple's exact copy:
     * - Single tap: `"Photo from <Sender>"` or `"Video from <Sender>"`
     * - Multiple taps: `"<N> New Taps"`
     * - Body: `"Tap to view in Flashpaper."`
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
            createChannels()
            val summaryTitle = formatInboxSummaryTitle(titlesCopy)
            val contentIntent = buildInboxDeepLinkIntent(tapId = tapId, groupId = groupId)

            val notification = NotificationCompat.Builder(appContext, CHANNEL_TAPS)
                .setSmallIcon(smallIconResId)
                .setContentTitle(summaryTitle)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setNumber(titlesCopy.size)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .apply {
                    if (contentIntent != null) setContentIntent(contentIntent)
                }
                .build()

            runCatching {
                NotificationManagerCompat.from(appContext)
                    .notify(notificationIdCounter.incrementAndGet(), notification)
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
            if (isAppInForeground() || !hasNotificationPermission()) return@runOffMainThread
            createChannels()
            val contentIntent = buildInviteDeepLinkIntent(canonicalUrl)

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
                    .notify(notificationIdCounter.incrementAndGet(), notification)
            }
        }
    }

    /**
     * Exact 1:1 mirror of Apple's `UNNotificationRequest.noConnectivity`:
     * schedules a 2-second delayed alert ("No Connectivity") when transitioning offline;
     * automatically cancelled if connectivity recovers within the 2-second grace window.
     */
    fun scheduleNoConnectivityAlert(delayMs: Long = NO_CONNECTIVITY_DELAY_MS) {
        offlineAlertJob?.cancel()
        offlineAlertJob = scope.launch(ioDispatcher) {
            if (delayMs > 0L) delay(delayMs)
            postNoConnectivityAlertNow()
        }
    }

    fun cancelNoConnectivityAlert() {
        offlineAlertJob?.cancel()
        offlineAlertJob = null
        runOffMainThread {
            runCatching {
                NotificationManagerCompat.from(appContext).cancel(NO_CONNECTIVITY_NOTIFICATION_ID)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun postNoConnectivityAlertNow() {
        if (!hasNotificationPermission()) return
        createChannels()
        val contentIntent = buildInboxDeepLinkIntent(tapId = null, groupId = null)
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

    private fun buildInboxDeepLinkIntent(tapId: String?, groupId: String?): PendingIntent? {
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
                notificationIdCounter.incrementAndGet(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
    }

    private fun buildInviteDeepLinkIntent(canonicalInviteUrl: String): PendingIntent? {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(canonicalInviteUrl)).apply {
            setPackage(appContext.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_INVITE_URL, canonicalInviteUrl)
        }
        return runCatching {
            PendingIntent.getActivity(
                appContext,
                notificationIdCounter.incrementAndGet(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
    }

    companion object {
        const val CHANNEL_TAPS: String = "flashpaper_taps"
        const val CHANNEL_INVITES: String = "flashpaper_invites"
        const val CHANNEL_SYNC: String = "flashpaper_sync"

        const val EXTRA_OPEN_INBOX: String = "com.joeblau.flashpaper.extra.OPEN_INBOX"
        const val EXTRA_TAP_ID: String = "com.joeblau.flashpaper.extra.TAP_ID"
        const val EXTRA_GROUP_ID: String = "com.joeblau.flashpaper.extra.GROUP_ID"
        const val EXTRA_INVITE_URL: String = "com.joeblau.flashpaper.extra.INVITE_URL"

        const val INBOX_BODY: String = "Tap to view in Flashpaper."
        const val NO_CONNECTIVITY_TITLE: String = "No Connectivity"
        const val NO_CONNECTIVITY_BODY: String =
            "You are currently not connected to the Internet, please connect to cellular or Wi-Fi."
        const val NO_CONNECTIVITY_DELAY_MS: Long = 2_000L

        private const val NO_CONNECTIVITY_NOTIFICATION_ID: Int = 9001

        fun formatPhotoFrom(senderName: String): String =
            "Photo from ${senderName.trim().ifEmpty { "Flashpaper" }}"

        fun formatVideoFrom(senderName: String): String =
            "Video from ${senderName.trim().ifEmpty { "Flashpaper" }}"

        fun formatInboxSummaryTitle(titles: List<String>): String = when (titles.size) {
            0 -> "New Tap"
            1 -> titles[0]
            else -> "${titles.size} New Taps"
        }

        private fun resolveDefaultSmallIcon(context: Context): Int {
            val appIcon = runCatching { context.applicationContext.applicationInfo.icon }.getOrDefault(0)
            return if (appIcon != 0) appIcon else android.R.drawable.ic_dialog_info
        }
    }
}
