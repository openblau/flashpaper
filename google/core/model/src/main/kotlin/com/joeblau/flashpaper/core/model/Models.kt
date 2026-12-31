package com.joeblau.flashpaper.core.model

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A membership is scoped to one local identity and one verified counterpart. */
@Serializable
data class PhoneMembership(
    val group: String,
    val title: String,
    val peer: String,
    val owned: Boolean,
    val generation: Long,
    val state: State,
    val viaLink: Boolean = false,
    /**
     * Local bookkeeping, never sent (#83 C0088): the local time this phone first stored this
     * generation, capped by the generation itself so an honest invite keeps the sender's window.
     * [generation] stays the row's identity and ordering stamp; expiry runs from here, so a
     * future-stamped generation still lapses one window after this phone first saw it. Rows saved
     * before this field existed decode as null and read as `min(generation, now)`.
     */
    val firstSeen: Long? = null,
    /** Latched once a pending row is seen expired, so a later backwards clock jump cannot revive it. */
    val lapsed: Boolean = false,
    /** Another member of a group this phone joined. Read from the group's room and never stored or shown as a group. */
    @kotlinx.serialization.Transient val coMember: Boolean = false,
) {
    enum class State { INVITED, JOINING, MEMBER, CLOSED }

    /**
     * The persisted first-seen time pulled back to [now], the clamp-to-now rule the other #83
     * timers use: a stamp written while the clock ran ahead counts from the correction instead.
     */
    fun seen(now: Long): Long = minOf(firstSeen ?: generation, now)

    /**
     * Local elapsed time since [seen], never negative. Once latched, a pending row stays expired.
     * Closed tombstones keep expiring by generation using overflow-safe subtraction (F204).
     */
    fun expired(now: Long): Boolean {
        return when (state) {
            State.MEMBER -> false
            State.CLOSED -> now >= PENDING_WINDOW_MS && generation < now - PENDING_WINDOW_MS
            State.INVITED, State.JOINING -> {
                if (lapsed) return true
                val first = seen(now)
                if (first < 0L && now > Long.MAX_VALUE + first) return true
                (now - first) > PENDING_WINDOW_MS
            }
        }
    }

    /**
     * The row as storage persists it at [now]: group normalized to canonical lowercase UUID (F073),
     * first-seen filled in and clamped, and expiry latched.
     */
    fun settled(now: Long): PhoneMembership = copy(
        group = canonicalGroupId(group),
        firstSeen = seen(now),
        lapsed = lapsed || expired(now),
    )

    fun sameClock(other: PhoneMembership) = firstSeen == other.firstSeen && lapsed == other.lapsed

    /**
     * Rows compare by what the two phones share. The local expiry bookkeeping is left out, so a
     * row captured before storage clamped or latched it still matches the stored copy.
     */
    override fun equals(other: Any?): Boolean = other is PhoneMembership &&
        group == other.group && title == other.title && peer == other.peer && owned == other.owned &&
        generation == other.generation && state == other.state && viaLink == other.viaLink && coMember == other.coMember

    override fun hashCode(): Int = listOf(group, title, peer, owned, generation, state, viaLink, coMember).hashCode()

    companion object {
        /** Packets between two members who are not the owner carry this generation. */
        const val CO_MEMBER_GENERATION = 1L
        const val PENDING_WINDOW_MS = 86_400_000L

        /** Strict upper bound so `generation + PENDING_WINDOW_MS` and `generation + 1` never overflow Long (F204). */
        const val MAX_GENERATION: Long = Long.MAX_VALUE - PENDING_WINDOW_MS - 1L

        /** Canonical lowercase UUID string matching `GroupSignal.decode` (F073). */
        fun canonicalGroupId(id: String): String =
            runCatching { java.util.UUID.fromString(id).toString() }.getOrElse { id.lowercase(Locale.US) }
    }
}

/** Never show a default profile or device label as a sender's name. */
fun String?.senderDisplayName(): String? = this?.trim()?.takeUnless {
    it.isEmpty() || it.lowercase(Locale.US) in setOf("-", "flashpaper", "flashpaper user", "flashpaper member", "ipad", "iphone", "android")
}

@Serializable
data class FlashUser(
    val uid: String,
    val displayName: String,
    val email: String? = null,
    val avatarUrl: String? = null,
    val localAvatarPath: String? = null,
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
enum class GroupIconTint(val rawValue: String, val argbHex: Long) {
    BLUE("blue", 0xFF007AFF),
    GREEN("green", 0xFF34C759),
    INDIGO("indigo", 0xFF5856D6),
    ORANGE("orange", 0xFFFF9500),
    PINK("pink", 0xFFFF2D55),
    PURPLE("purple", 0xFFAF52DE),
    TEAL("teal", 0xFF30B0C7),
    ;

    companion object {
        fun fromRaw(raw: String): GroupIconTint =
            entries.firstOrNull { it.rawValue == raw } ?: BLUE
    }
}

@Serializable
sealed interface GroupIconMark {
    @Serializable
    data class Symbol(val symbolId: String) : GroupIconMark

    @Serializable
    data class Emoji(val emoji: String) : GroupIconMark

    @Serializable
    data object Members : GroupIconMark

    @Serializable
    data object CustomPhoto : GroupIconMark
}

@Serializable
data class GroupIconSpec(
    val mark: GroupIconMark = GroupIconMark.Symbol("person.2.fill"),
    val tint: GroupIconTint = GroupIconTint.BLUE,
) {
    companion object {
        val CURATED_SYMBOLS: List<String> = listOf(
            "person.2.fill",
            "heart.fill",
            "star.fill",
            "flame.fill",
            "bolt.fill",
            "house.fill",
            "airplane",
            "music.note",
            "gamecontroller.fill",
            "pawprint.fill",
        )
    }
}

@Serializable
data class GroupMember(
    val uid: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val isOwner: Boolean = false,
    val isAccepted: Boolean = true,
)

// Display-only information shared by the owner over an encrypted phone channel.
data class PhoneRoster(val showMembers: Boolean, val people: List<GroupMember>)

@Serializable
data class FlashGroup(
    val id: String,
    val name: String,
    val ownerUid: String,
    val isOwned: Boolean,
    val isReadOnly: Boolean = false,
    val iconUrl: String? = null,
    val iconSpec: GroupIconSpec = GroupIconSpec(),
    val members: List<GroupMember> = emptyList(),
    val shareUrl: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val hasCloudDocument: Boolean = false,
    @kotlinx.serialization.Transient val hasActiveInvite: Boolean? = null,
    @kotlinx.serialization.Transient val phoneRoster: PhoneRoster? = null,
) {
    val otherMembers: List<GroupMember>
        get() = members.filter { it.isAccepted }
}

/**
 * 1:1 mirror of apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Camera/Models/GroupPages.swift.
 * Organizes groups into 8-slot pages (4 columns x 2 rows) preserving per-account ordering.
 */
object GroupPages {
    const val COLUMNS = Constants.GROUP_GRID_COLUMNS
    const val ROWS = Constants.GROUP_GRID_ROWS
    const val CAPACITY = Constants.GROUP_PAGE_CAPACITY

    fun orderGroups(groups: List<FlashGroup>, savedOrderIds: List<String>): List<FlashGroup> {
        if (savedOrderIds.isEmpty()) return groups
        val byId = groups.associateBy { it.id }
        val ordered = mutableListOf<FlashGroup>()
        val seen = HashSet<String>(groups.size)
        for (id in savedOrderIds) {
            byId[id]?.let {
                if (seen.add(id)) ordered.add(it)
            }
        }
        for (group in groups) {
            if (seen.add(group.id)) ordered.add(group)
        }
        return ordered
    }

    fun paginate(groups: List<FlashGroup>, savedOrderIds: List<String> = emptyList()): List<List<FlashGroup>> {
        val ordered = orderGroups(groups, savedOrderIds)
        if (ordered.isEmpty()) return emptyList()
        return ordered.chunked(CAPACITY)
    }

    fun move(orderIds: List<String>, fromIndex: Int, toIndex: Int): List<String> {
        if (fromIndex == toIndex) return orderIds
        if (fromIndex !in orderIds.indices || toIndex !in orderIds.indices) return orderIds
        val mutable = orderIds.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return mutable
    }
}

@Serializable
enum class CaptureMediaType {
    PHOTO,
    VIDEO,
}

@Serializable
enum class CaptureActivity(val label: String) {
    WALKING("Walking"),
    RUNNING("Running"),
    CYCLING("Cycling"),
    AUTOMOTIVE("Driving"),
    STATIONARY("Stationary"),
    ;

    companion object {
        fun fromLabel(label: String?): CaptureActivity? =
            entries.firstOrNull { it.label.equals(label, ignoreCase = true) }
    }
}

@Serializable
enum class SensorSetting(val bitMask: Int) {
    MOTION(1 shl 0),
    WEATHER(1 shl 1),
    LOCATION(1 shl 2),
    LOCK(1 shl 3),
}

/**
 * Coarse ~11km (0.1 degree) grid cell mirroring Apple's WeatherArea.
 * Ensures weather lookup never leaks exact GPS coordinates.
 */
@Serializable
data class WeatherArea(
    val latitudeCell: Double,
    val longitudeCell: Double,
) {
    fun cacheKey(hourEpochSeconds: Long): String {
        val roundedHour = Math.floorDiv(hourEpochSeconds, 3600L) * 3600L
        return String.format(Locale.US, "%.4f,%.4f@%d", latitudeCell, longitudeCell, roundedHour)
    }

    companion object {
        const val GRID_STEP_DEGREES = 0.1

        fun fromCoordinates(latitude: Double, longitude: Double): WeatherArea? {
            if (!latitude.isFinite() || !longitude.isFinite()) return null
            if (latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) return null
            val row = ((latitude + 90.0) * 10.0).toInt().coerceIn(0, 1799)
            val centerLatitude = (row.toDouble() + 0.5) / 10.0 - 90.0
            val columnCount = maxOf(1, (3600.0 * cos(centerLatitude * Math.PI / 180.0)).toInt())
            val column = (((longitude + 180.0) * columnCount.toDouble()) / 360.0)
                .toInt().coerceIn(0, columnCount - 1)
            val centerLongitude = (column.toDouble() + 0.5) * 360.0 / columnCount.toDouble() - 180.0
            return WeatherArea(
                latitudeCell = centerLatitude,
                longitudeCell = centerLongitude,
            )
        }
    }
}

@Serializable
data class FlashWeather(
    val temperatureCelsius: Double,
    val conditionSymbol: String,
    val conditionDescription: String,
    val isDaylight: Boolean = true,
    val fetchedAtEpochMs: Long = 0L,
) {
    fun formattedTemperature(useFahrenheit: Boolean): String {
        val value = if (useFahrenheit) (temperatureCelsius * 9.0 / 5.0) + 32.0 else temperatureCelsius
        return "${value.roundToInt()}°"
    }
}

@Serializable
enum class MusicProviderType(val rawValue: String) {
    AUTOMATIC("automatic"),
    YOUTUBE_MUSIC("youtube_music"),
    SPOTIFY("spotify"),
    ;

    companion object {
        fun fromRaw(raw: String?): MusicProviderType =
            entries.firstOrNull { it.rawValue == raw } ?: AUTOMATIC
    }
}

@Serializable
data class MusicTrack(
    val title: String,
    val artist: String = "",
    val album: String? = null,
    val artworkUrl: String? = null,
    val externalUrl: String? = null,
    val provider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
) {
    val displaySubtitle: String
        get() = artist.ifBlank { album.orEmpty() }
}

@Serializable
data class MusicPlaybackState(
    val activeProvider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC,
    val track: MusicTrack? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val canSeek: Boolean = true,
    val syncEnabled: Boolean = false,
    val spotifyConnected: Boolean = false,
    val spotifyInstalled: Boolean = false,
    val youtubeMusicInstalled: Boolean = false,
    val previewStartedByFlashpaper: Boolean = false,
)

@Serializable
data class CaptureSensorSnapshot(
    val activity: CaptureActivity? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val placeName: String? = null,
    val weatherArea: WeatherArea? = null,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
)

@Serializable
data class PlaybackMetadata(
    val senderName: String? = null,
    val senderUid: String? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
    val latitude: Double? = null,
    val longitude: Double? = null,
    val placeName: String? = null,
    val activity: CaptureActivity? = null,
    val weatherArea: WeatherArea? = null,
    val musicTitle: String? = null,
    val musicArtist: String? = null,
    val musicUrl: String? = null,
    val musicArtworkUrl: String? = null,
    val musicProvider: MusicProviderType? = null,
    // Read from the media itself. Do not copy portrait bytes into persisted tap indexes.
    @kotlinx.serialization.Transient val avatarData: String? = null,
) {
    val hasExactLocation: Boolean
        get() = latitude != null && longitude != null

    val hasMusic: Boolean
        get() = !musicTitle.isNullOrBlank()
}

@Serializable
data class InboxTap(
    val id: String,
    val filePath: String,
    val mediaType: CaptureMediaType,
    val groupId: String? = null,
    val senderUid: String? = null,
    val receivedAtEpochMs: Long = System.currentTimeMillis(),
    val metadata: PlaybackMetadata = PlaybackMetadata(),
)

@Serializable
data class SavedTap(
    val id: String,
    val filePath: String,
    val mediaType: CaptureMediaType,
    val senderName: String? = null,
    val durationSeconds: Double? = null,
    val savedAtEpochMs: Long = 0L,
)

@Serializable
sealed interface AuthState {
    @Serializable data object Loading : AuthState
    @Serializable data object SignedOut : AuthState
    @Serializable data class SignedIn(val user: FlashUser, val needsProfileSetup: Boolean) : AuthState
}

@Serializable
enum class CameraEditorTool {
    NONE,
    TEXT,
    MUSIC,
    DRAW,
}

@Serializable
data class PendingSend(
    val id: String,
    val group: FlashGroup,
    val mediaType: CaptureMediaType,
    val localFilePath: String,
    val remainingMs: Long,
    val totalMs: Long = Constants.CANCEL_SEND_DURATION_MS,
)

@Serializable
data class GlobalSensorPauses(
    val motionPaused: Boolean = false,
    val weatherPaused: Boolean = false,
    val locationPaused: Boolean = false,
    val hasMotionConsent: Boolean = false,
    val hasWeatherConsent: Boolean = false,
    val hasLocationConsent: Boolean = false,
)

object Formatters {
    fun formatVideoDuration(seconds: Double): String {
        val totalSeconds = ceil(seconds.coerceAtLeast(0.0)).toLong()
        val mins = totalSeconds / 60L
        val secs = totalSeconds % 60L
        return "$mins:${secs.toString().padStart(2, '0')}"
    }

    fun formatRelativeTime(capturedAtEpochMs: Long, nowEpochMs: Long = System.currentTimeMillis()): String {
        val diffSec = ((nowEpochMs - capturedAtEpochMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "Just now"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86400L -> "${diffSec / 3600L}h ago"
            else -> "${diffSec / 86400L}d ago"
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    fun formatDistance(meters: Double, useImperial: Boolean = true): String {
        if (!meters.isFinite() || meters < 0.0) return ""
        return if (useImperial) {
            val feet = meters * 3.28084
            val miles = meters / 1609.344
            when {
                feet < 500.0 -> "${(feet / 10.0).roundToInt() * 10} ft"
                miles < 10.0 -> "${"%.1f".format(miles)} mi"
                else -> "${miles.roundToInt()} mi"
            }
        } else {
            when {
                meters < 1000.0 -> "${(meters / 10.0).roundToInt() * 10} m"
                meters < 10_000.0 -> "${"%.1f".format(meters / 1000.0)} km"
                else -> "${(meters / 1000.0).roundToInt()} km"
            }
        }
    }

    fun formatPlaybackFooterLines(
        activity: CaptureActivity?,
        placeName: String?,
        weather: FlashWeather?,
        distanceMeters: Double?,
        capturedAtEpochMs: Long,
        useFahrenheit: Boolean = true,
        useImperialDistance: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Pair<String?, String> {
        val cleanPlace = placeName?.trim()?.takeIf { it.isNotEmpty() }
        val topLine = when {
            activity != null && cleanPlace != null -> "${activity.label} in $cleanPlace"
            activity != null -> activity.label
            cleanPlace != null -> cleanPlace
            else -> null
        }

        val bottomParts = buildList {
            if (weather != null) {
                add("${weather.formattedTemperature(useFahrenheit)} ${weather.conditionDescription}".trim())
            }
            if (distanceMeters != null && distanceMeters.isFinite() && distanceMeters >= 0.0) {
                val dist = formatDistance(distanceMeters, useImperialDistance)
                if (dist.isNotEmpty()) add(dist)
            }
            add(formatRelativeTime(capturedAtEpochMs, nowEpochMs))
        }
        return topLine to bottomParts.joinToString(" · ")
    }

    fun clampZoom(value: Float, minZoom: Float, maxZoom: Float): Float =
        value.coerceIn(minZoom, maxZoom)

    fun calculateGridMetrics(availableWidthDp: Float, outerPaddingDp: Float = 12f, spacingDp: Float = 6f, minColumns: Int = 3, idealCellWidthDp: Float = 150f): Pair<Int, Float> {
        val columns = maxOf(minColumns, floor((availableWidthDp / idealCellWidthDp).toDouble()).toInt())
        val usable = (availableWidthDp - (outerPaddingDp * 2f) - (columns - 1) * spacingDp).coerceAtLeast(1f)
        val side = floor((usable / columns).toDouble()).toFloat()
        return columns to side
    }

    fun isRoughlyEqual(a: Double, b: Double, eps: Double = 1e-6): Boolean = abs(a - b) <= eps
}
