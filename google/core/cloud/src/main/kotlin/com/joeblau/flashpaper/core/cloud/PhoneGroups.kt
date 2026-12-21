package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID

internal fun newOwnedGroupId(): String = UUID.randomUUID().toString().uppercase(Locale.US)

internal fun canonicalOwnedGroupId(id: String): String = UUID.fromString(id).toString().uppercase(Locale.US)

/**
 * Group id used by peer membership rows. [GroupSignal] carries the UUID as 16 bytes and decodes it
 * as lowercase text, while a [com.joeblau.flashpaper.core.model.FlashGroup] id is Apple uppercase
 * (new groups) or lowercase (legacy groups). Rows always use this lowercase form, and every
 * FlashGroup id is mapped through it before it is compared with a row or a signal.
 */
internal fun membershipGroupId(id: String): String =
    runCatching { UUID.fromString(id).toString() }.getOrElse { id.lowercase(Locale.US) }

/** Finds the owned group for a row or signal id regardless of the stored id's letter case. */
internal fun findOwnedGroup(
    groups: List<com.joeblau.flashpaper.core.model.FlashGroup>,
    id: String,
): com.joeblau.flashpaper.core.model.FlashGroup? {
    val wanted = membershipGroupId(id)
    return groups.singleOrNull { it.isOwned && membershipGroupId(it.id) == wanted }
}

/** Encrypted media hint. One byte for photo/video leaves 109 UTF-8 bytes for the original sender. */
internal data class FlashPreview(val sender: String, val video: Boolean) {
    fun encode(): String = (if (video) "V" else "P") + sender

    companion object {
        /** Default profile and device labels never name a sender, in any letter case. */
        private val DEFAULT_NAMES = setOf("-", "flashpaper", "flashpaper user", "flashpaper member", "iphone", "ipad", "android")

        /**
         * Matches FlashPreview.init in PhoneGroups.swift; both run fixtures/sender-names.json.
         * Drop every Cc and Cf code point except the ZWNJ/ZWJ joiners (#85 G1_089), trim, keep at most 109 UTF-8 bytes, trim again, then
         * reject default names. Long names are shortened, never discarded.
         */
        fun from(name: String?, type: Int): FlashPreview {
            val source = name.orEmpty()
            val clean = StringBuilder(source.length)
            var index = 0
            while (index < source.length) {
                val point = source.codePointAt(index)
                val category = Character.getType(point)
                val joiner = point == 0x200C || point == 0x200D
                if (category != Character.CONTROL.toInt() && (category != Character.FORMAT.toInt() || joiner)) {
                    clean.appendCodePoint(point)
                }
                index += Character.charCount(point)
            }
            val bytes = clean.toString().trim().encodeToByteArray()
            var end = minOf(109, bytes.size)
            while (end < bytes.size && end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
            val short = bytes.decodeToString(endIndex = end).trim()
            return FlashPreview(if (short.lowercase(Locale.ROOT) in DEFAULT_NAMES) "" else short, type == 3 || type == 4)
        }
    }
}

internal const val CLOCK_SKEW_SECONDS = 86_400L

/**
 * Shared wall-clock skew tolerance across every cross-platform peer protocol packet
 * (`FPG1`, `FPK1`, `FPK2`, `PeerNotice`, `FPD0`, `FPD1`, `FPD2`, `FPD3`) matching iOS `PeerPacketClock` (F174).
 */
internal object PeerPacketClock {
    const val WINDOW_SECONDS: Long = CLOCK_SKEW_SECONDS
    const val WINDOW_MS: Long = WINDOW_SECONDS * 1_000L

    fun isValidSeconds(sentAtSec: Long, nowSec: Long): Boolean {
        val low = if (nowSec > Long.MIN_VALUE + WINDOW_SECONDS) nowSec - WINDOW_SECONDS else Long.MIN_VALUE
        val high = if (nowSec < Long.MAX_VALUE - WINDOW_SECONDS) nowSec + WINDOW_SECONDS else Long.MAX_VALUE
        return sentAtSec in low..high
    }

    fun isValidMilliseconds(sentMs: Long, nowMs: Long): Boolean {
        val low = if (nowMs > Long.MIN_VALUE + WINDOW_MS) nowMs - WINDOW_MS else Long.MIN_VALUE
        val high = if (nowMs < Long.MAX_VALUE - WINDOW_MS) nowMs + WINDOW_MS else Long.MAX_VALUE
        return sentMs in low..high
    }
}

/** Maximum normalized group title byte length: 32 (owner) + 53 (FPG1 header) + 109 = 194 bytes (<= 259 base64url chars; F082). */
internal const val MAX_NORMALIZED_GROUP_TITLE_BYTES = 109

/**
 * Explicit cross-platform edge-trim predicate matching iOS `PhoneGroups.swift` and web `open.js` (F177).
 * Trims all Unicode whitespace (`Zs`/`Zl`/`Zp` and ASCII whitespace) plus `U+200B` (ZERO WIDTH SPACE)
 * and `U+FEFF` (BOM) so leading/trailing boundaries normalize identically across platforms.
 */
internal fun isTitleTrimChar(ch: Char): Boolean =
    ch.isWhitespace() || ch == '\u200B' || ch == '\uFEFF'

internal fun trimTitleEdges(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isTitleTrimChar(value[start])) start++
    while (end > start && isTitleTrimChar(value[end - 1])) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
}

/** Filters only Cc controls and bidi overrides/isolates, keeping Cf joiners such as ZWJ; identical to iOS (#85 G1_089, F082, F177). */
internal fun normalizeGroupTitle(value: String?): String {
    val clean = trimTitleEdges(
        value.orEmpty().filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' },
    )
    val bytes = clean.encodeToByteArray()
    var end = minOf(MAX_NORMALIZED_GROUP_TITLE_BYTES, bytes.size)
    while (end < bytes.size && end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
    return trimTitleEdges(bytes.decodeToString(endIndex = end)).ifEmpty { "Group" }
}

internal fun mergeMembershipHistory(rows: List<PhoneMembership>): List<PhoneMembership> {
    // One merge rule for migrations, rejoins and multi-identity snapshots (#85 C0131, #94, F073), shared
    // with iOS: the newer generation wins; at equal generations CLOSED > MEMBER > JOINING > INVITED.
    val merged = LinkedHashMap<Triple<String, String, Boolean>, PhoneMembership>()
    for (rawRow in rows) {
        val canonicalGroup = membershipGroupId(rawRow.group)
        val row = if (canonicalGroup == rawRow.group) rawRow else rawRow.copy(group = canonicalGroup)
        merged.merge(Triple(row.group, row.peer, row.owned), row, ::mergeMigratedMembership)
    }
    return merged.values.toList()
}

/** FPG1 is inside the same authenticated box as a tap. All integers are big endian. */
internal data class GroupSignal(
    val action: Action,
    val group: String,
    val generation: Long,
    val title: String = "",
    val sentAt: Long = System.currentTimeMillis() / 1000,
    val id: UUID = UUID.randomUUID(),
    val preview: FlashPreview? = null,
) {
    enum class Action(val code: Int, val toOwner: Boolean) {
        INVITE(1, false), JOIN(2, true), CONFIRM(3, false), LEAVE(4, true),
        REMOVE(5, false), SEND_TAP(6, true), GROUP_TAP(7, false), SEND_MEDIA(8, true), GROUP_MEDIA(9, false),
        UPDATE(10, false);

        val isMedia: Boolean get() = this == SEND_MEDIA || this == GROUP_MEDIA
        val delivery: String get() = if (isMedia || this == SEND_TAP || this == GROUP_TAP) "notify" else "group"
    }

    fun encode(): ByteArray {
        require(generation in 1L..PhoneMembership.MAX_GENERATION)
        require(if (action == Action.INVITE || action == Action.UPDATE) trimTitleEdges(title).isNotEmpty() else title.isEmpty())
        require(preview == null || action.isMedia)
        val name = (preview?.encode() ?: title).encodeToByteArray()
        require(name.size <= 110)
        val uuid = UUID.fromString(group)
        return ByteBuffer.allocate(53 + name.size).putInt(MAGIC).put(action.code.toByte())
            .putLong(sentAt).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
            .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits)
            .putLong(generation).put(name).array()
    }

    companion object {
        private const val MAGIC = 0x46504731

        fun decode(bytes: ByteArray, now: Long): GroupSignal {
            require(bytes.size in 53..163)
            val data = ByteBuffer.wrap(bytes)
            require(data.int == MAGIC)
            val code = data.get().toInt()
            val action = Action.entries.single { it.code == code }
            val sent = data.long
            require(PeerPacketClock.isValidSeconds(sent, now))
            val id = UUID(data.long, data.long)
            val group = UUID(data.long, data.long).toString()
            val generation = data.long
            require(generation in 1L..PhoneMembership.MAX_GENERATION)
            val name = bytes.decodeToString(53, throwOnInvalidSequence = true)
            if (action.isMedia && name.isNotEmpty()) {
                val type = when (name.first()) {
                    'P' -> 1
                    'V' -> 3
                    else -> error("Invalid media hint")
                }
                return GroupSignal(action, group, generation, sentAt = sent, id = id, preview = FlashPreview.from(name.drop(1), type))
            }
            require(if (action == Action.INVITE || action == Action.UPDATE) trimTitleEdges(name).isNotEmpty() else name.isEmpty())
            // Pre-#85 clients sent titles without control/bidi filtering or a re-trim after the
            // 109/110-byte cut. Accept them and normalize on receive (#85 C0140); never store raw text.
            val title = if (action == Action.INVITE || action == Action.UPDATE) normalizeGroupTitle(name) else name
            return GroupSignal(action, group, generation, title, sent, id)
        }
    }
}

internal fun PhoneMembership.signal(action: GroupSignal.Action) = GroupSignal(
    action, group, generation, if (action == GroupSignal.Action.INVITE || action == GroupSignal.Action.UPDATE) title else "",
)

internal data class GroupEffect(
    val entry: PhoneMembership,
    val replies: List<Pair<PhoneMembership, GroupSignal.Action>> = emptyList(),
    val message: String? = null,
    val preview: FlashPreview? = null,
) {
    fun notificationBody(peerLabel: String): String? {
        val text = message ?: return null
        val sender = preview?.sender?.ifBlank { "Someone" } ?: peerLabel
        return "$sender $text"
    }
}

/** Resolve only against the authenticated peer, group UUID, role and invitation generation.
 * A retry gets a fresh packet ID and repeats the confirmation without adding a second member.
 */
internal fun applyGroupSignal(
    rows: List<PhoneMembership>,
    peer: String,
    signal: GroupSignal,
    now: Long,
    allowPreemptiveRemove: Boolean = true,
): GroupEffect? {
    val action = signal.action
    val signalGroup = membershipGroupId(signal.group)
    val row = rows.singleOrNull { membershipGroupId(it.group) == signalGroup && it.owned == action.toOwner && it.peer == peer }
        ?.let { if (it.group == signalGroup) it else it.copy(group = signalGroup) }
    // A cancellation that arrives before its invitation must block that delayed offer.
    if (action == GroupSignal.Action.REMOVE && allowPreemptiveRemove &&
        signal.generation >= now - 86_400_000L &&
        (row == null || row.generation < signal.generation)) {
        return GroupEffect(PhoneMembership(signalGroup, "", peer, false, signal.generation, State.CLOSED))
    }
    if (action == GroupSignal.Action.INVITE) {
        if (signal.generation < now - 86_400_000L) return null
        if (row != null && (row.state == State.MEMBER || row.generation >= signal.generation)) return null
        return GroupEffect(PhoneMembership(signalGroup, signal.title, peer, false, signal.generation, State.INVITED),
            message = "invited you to join.")
    }
    if (row == null || row.generation != signal.generation || row.state == State.CLOSED) return null
    return when (action) {
        GroupSignal.Action.JOIN -> {
            if (row.expired(now) || row.state !in setOf(State.INVITED, State.MEMBER)) return null
            val member = row.copy(state = State.MEMBER)
            GroupEffect(member, listOf(member to GroupSignal.Action.CONFIRM),
                if (row.state == State.INVITED) "joined your group." else null)
        }
        GroupSignal.Action.CONFIRM -> if (row.state == State.JOINING) {
            GroupEffect(row.copy(state = State.MEMBER), message = "confirmed your membership.")
        } else null
        GroupSignal.Action.LEAVE, GroupSignal.Action.REMOVE -> GroupEffect(row.copy(state = State.CLOSED))
        // A pending invitation also follows renames so a later CONFIRM never restores a stale title (#85 C0125).
        GroupSignal.Action.UPDATE -> if (row.state in setOf(State.MEMBER, State.INVITED, State.JOINING)) {
            GroupEffect(row.copy(title = signal.title))
        } else null
        GroupSignal.Action.SEND_MEDIA, GroupSignal.Action.GROUP_MEDIA ->
            if (row.state == State.MEMBER) {
                val message = when (signal.preview?.video) {
                    true -> "sent a video."
                    false -> "sent a photo."
                    null -> "sent a flash."
                }
                GroupEffect(row, message = message, preview = signal.preview)
            } else null
        GroupSignal.Action.SEND_TAP, GroupSignal.Action.GROUP_TAP -> {
            if (row.state != State.MEMBER) return null
            val others = if (row.owned) rows.filter {
                it.owned && membershipGroupId(it.group) == signalGroup && it.peer != peer && it.state == State.MEMBER
            } else emptyList()
            GroupEffect(row, others.map { it to GroupSignal.Action.GROUP_TAP }, "sent a tap.")
        }
        GroupSignal.Action.INVITE -> null
    }
}
