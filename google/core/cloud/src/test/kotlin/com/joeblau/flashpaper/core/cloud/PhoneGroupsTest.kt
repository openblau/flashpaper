package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.cloud.GroupSignal.Action
import org.junit.Assert.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File
import java.util.UUID

class PhoneGroupsTest {
    private val now = 1700000000123L
    private val id = "12345678-abcd-4000-8000-000000000002"
    private val invite = PhoneMembership(id, "Friends 🌎", "android", true, now, State.INVITED)

    @Test fun ownedGroupIdsUseCanonicalAppleUppercase() {
        assertEquals("12345678-ABCD-4000-8000-000000000002", canonicalOwnedGroupId(id))
        val created = newOwnedGroupId()
        assertEquals(created.uppercase(), created)
        assertEquals(created, canonicalOwnedGroupId(created.lowercase()))
    }

    @Test fun swiftWireFormatAndRelayLimit() {
        val bytes = "4650473101000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b467269656e647320f09f8c8e"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val signal = invite.signal(Action.INVITE).copy(sentAt = now / 1000,
            id = UUID.fromString("cafebabe-0000-4000-8000-000000000001"))
        assertArrayEquals(bytes, signal.encode())
        assertEquals(signal, GroupSignal.decode(bytes, now / 1000))
        fun key(start: Int): AgreementKeyPair {
            val raw = ByteArray(32) { (it + start).toByte() }
            return AgreementKeyPair(raw, PublicKeyCryptography.deriveAgreementPublicKey(raw))
        }
        val a = key(0)
        val b = key(32)
        val sender = PeerChannel(a, b.publicKey)
        val receiver = PeerChannel(b, a.publicKey)
        for (action in Action.entries) {
            val frame = signal.copy(
                action = action,
                title = if (action == Action.INVITE || action == Action.UPDATE) "a".repeat(MAX_NORMALIZED_GROUP_TITLE_BYTES) else "",
            )
            val box = sender.sealBytes(frame.encode())
            assertTrue(box.length <= 256)
            assertEquals(frame, GroupSignal.decode(receiver.decrypt(box), now / 1000))
        }
        // Rolling-upgrade compatibility: legacy 110-byte frames still decode and normalize to 109 bytes (F082).
        val legacy110 = signal.copy(action = Action.INVITE, title = "a".repeat(110))
        val legacyBox = sender.sealBytes(legacy110.encode())
        assertTrue(legacyBox.length <= 256)
        assertEquals(
            legacy110.copy(title = "a".repeat(MAX_NORMALIZED_GROUP_TITLE_BYTES)),
            GroupSignal.decode(receiver.decrypt(legacyBox), now / 1000),
        )
        assertTrue(runCatching { signal.copy(title = "x".repeat(111)).encode() }.isFailure)
        assertTrue(runCatching { GroupSignal.decode(bytes, now / 1000 + 86401) }.isFailure)
        assertTrue(runCatching { GroupSignal.decode(bytes.copyOf(50), now / 1000) }.isFailure)
        assertTrue(runCatching { GroupSignal.decode(bytes + 0xff.toByte(), now / 1000) }.isFailure)
    }

    @Test fun mediaHintIsAuthenticatedAndNamesOriginalSenderInTheMatchingGroup() {
        val row = invite.copy(state = State.MEMBER, owned = false)
        val signal = row.signal(Action.GROUP_MEDIA).copy(
            sentAt = now / 1000, id = UUID.fromString("cafebabe-0000-4000-8000-000000000001"),
            preview = FlashPreview.from("Joe Blau", 1),
        )
        val hex = "4650473109000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b504a6f6520426c6175"
        assertArrayEquals(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), signal.encode())
        val parsed = GroupSignal.decode(signal.encode(), now / 1000)
        val effect = applyGroupSignal(listOf(row), row.peer, parsed, now)!!
        assertEquals("Friends 🌎", effect.entry.title)
        assertEquals("Joe Blau sent a photo.", effect.notificationBody("Owner"))
        assertEquals("notify", parsed.action.delivery)
        assertEquals("group", Action.INVITE.delivery)
        assertNull(applyGroupSignal(listOf(row), "someone else", parsed, now))
        assertNull(applyGroupSignal(listOf(invite.copy(owned = false)), row.peer, parsed, now))
        assertTrue(runCatching { parsed.copy(action = Action.JOIN).encode() }.isFailure)
        val video = row.signal(Action.GROUP_MEDIA).copy(preview = FlashPreview.from("Joe Blau", 4))
        assertEquals("Joe Blau sent a video.", applyGroupSignal(listOf(row), row.peer, video, now)!!.notificationBody("Owner"))
        val longName = signal.copy(preview = FlashPreview.from("🌎".repeat(70), 3))
        assertTrue(longName.encode().size <= 163)
        assertEquals(longName, GroupSignal.decode(longName.encode(), now / 1000))
        val legacy = signal.copy(preview = null)
        assertEquals(legacy, GroupSignal.decode(legacy.encode(), now / 1000))
    }

    /** The same vector runs in the iOS PairedReliabilityTests, so both platforms name senders identically. */
    @Test fun senderNamesMatchTheSharedCrossPlatformVector() {
        var directory: File? = File("").absoluteFile
        while (directory != null && !File(directory, "fixtures/sender-names.json").isFile) directory = directory.parentFile
        val fixture = File(requireNotNull(directory) { "fixtures/sender-names.json not found" }, "fixtures/sender-names.json")
        val cases = Json.parseToJsonElement(fixture.readText()).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.size > 20)
        for (case in cases) {
            val input = case.jsonObject.getValue("input").let { if (it is JsonNull) null else it.jsonPrimitive.content }
            val expected = case.jsonObject.getValue("expected").jsonPrimitive.content
            assertEquals("input: $input", expected, FlashPreview.from(input, 1).sender)
        }
    }

    @Test fun ownerMustInviteAndMemberMustAccept() {
        val incoming = applyGroupSignal(emptyList(), "ios", invite.signal(Action.INVITE), now)!!.entry
        assertEquals(State.INVITED, incoming.state)
        assertFalse(incoming.owned)
        val cancelled = applyGroupSignal(emptyList(), "ios", invite.signal(Action.REMOVE), now)!!.entry
        assertNull(applyGroupSignal(listOf(cancelled), "ios", invite.signal(Action.INVITE), now))
        assertNull(applyGroupSignal(listOf(incoming), "ios", invite.signal(Action.CONFIRM), now))
        val request = incoming.signal(Action.JOIN)
        assertNull(applyGroupSignal(emptyList(), "android", request, now))
        assertNull(applyGroupSignal(listOf(invite), "other", request, now))
        assertNull(applyGroupSignal(listOf(invite), "android", request, now + 86_400_001))
        assertNull(applyGroupSignal(listOf(invite), "android", request.copy(generation = now - 1), now))
        val accepted = applyGroupSignal(listOf(invite), "android", request, now)!!
        assertEquals(State.MEMBER, accepted.entry.state)
        assertEquals(Action.CONFIRM, accepted.replies.single().second)
        val retry = applyGroupSignal(listOf(accepted.entry), "android", request, now)!!
        assertNull(retry.message)
        assertEquals(accepted.replies, retry.replies)
        val waiting = incoming.copy(state = State.JOINING)
        val joined = applyGroupSignal(listOf(waiting), "ios", invite.signal(Action.CONFIRM), now)!!.entry
        assertEquals(State.MEMBER, joined.state)
        assertNull(applyGroupSignal(listOf(joined), "ios", invite.signal(Action.INVITE), now))
        val closed = applyGroupSignal(listOf(joined), "ios", invite.signal(Action.REMOVE), now)!!.entry
        assertNull(applyGroupSignal(listOf(closed), "ios", invite.signal(Action.CONFIRM), now))
        assertNull(applyGroupSignal(listOf(closed), "ios", invite.signal(Action.INVITE), now))
        assertNotNull(applyGroupSignal(listOf(closed), "ios", invite.signal(Action.INVITE).copy(generation = now + 2), now))
    }

    @Test fun tapsAndLeaveOnlyAffectConfirmedMembersOfThisGroup() {
        val one = invite.copy(state = State.MEMBER)
        val two = one.copy(peer = "second")
        val other = one.copy(group = UUID.randomUUID().toString())
        val roster = listOf(one, two, other, invite.copy(peer = "pending"))
        val tap = one.signal(Action.SEND_TAP)
        assertNull(applyGroupSignal(roster, "pending", tap, now))
        val effect = applyGroupSignal(roster, "android", tap, now)!!
        assertEquals(listOf(two to Action.GROUP_TAP), effect.replies)
        val closed = applyGroupSignal(roster, "android", one.signal(Action.LEAVE), now)!!.entry
        val remaining = roster - one + closed
        assertNull(applyGroupSignal(remaining, "android", tap, now))
        assertNotNull(applyGroupSignal(remaining, "android", other.signal(Action.SEND_TAP), now))
    }

    @Test fun titleUpdatesClockSkewAndRepeatedHistoryRemainCompatible() {
        val title = normalizeGroupTitle("  " + "🌎".repeat(40))
        assertTrue(title.encodeToByteArray().size <= 110)
        assertFalse(title.contains('\uFFFD'))
        assertEquals("Flashpaper", normalizeGroupTitle(" Flashpaper "))
        val row = invite.copy(owned = false, state = State.MEMBER)
        val update = row.signal(Action.UPDATE).copy(title = title, sentAt = now / 1000 + 600)
        val decoded = GroupSignal.decode(update.encode(), now / 1000)
        assertEquals(title, applyGroupSignal(listOf(row), row.peer, decoded, now)!!.entry.title)
        assertTrue(runCatching { GroupSignal.decode(update.encode(), now / 1000 + 90_000) }.isFailure)
        val rollback = update.copy(generation = now + 200_000_000L, sentAt = now / 1000)
        assertEquals(rollback, GroupSignal.decode(rollback.encode(), now / 1000))

        val old = row.copy(generation = now - 2, state = State.MEMBER)
        val closed = row.copy(generation = now - 1, state = State.CLOSED)
        val current = row.copy(state = State.MEMBER)
        assertEquals(listOf(current), mergeMembershipHistory(listOf(closed, old, current)))
        assertEquals(State.CLOSED, mergeMembershipHistory(listOf(current, current.copy(state = State.CLOSED))).single().state)
        val rejoined = current.signal(Action.INVITE).copy(generation = now + 1, title = title)
        assertNotNull(applyGroupSignal(listOf(closed), row.peer, rejoined, now))
    }
}
