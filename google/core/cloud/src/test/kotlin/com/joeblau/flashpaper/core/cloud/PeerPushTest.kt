package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import org.junit.Assert.*
import org.junit.Test

class PeerPushTest {
    private fun makePair(start: Int): AgreementKeyPair {
        val key = ByteArray(32) { (start + it).toByte() }
        return AgreementKeyPair(key, PublicKeyCryptography.deriveAgreementPublicKey(key))
    }
    private val a = makePair(0)
    private val b = makePair(32)

    @Test fun phoneLinkMatchesSwiftAndBindsJoinToOneGroup() {
        val now = 1_800_000_000_123L
        val token = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9GUEcxAQAAAABrSdIAEAAAAAAAQACAAAAAAAAAASAAAAAAAEAAgAAAAAAAAAIAAAGjGFxQe1dlZWtlbmQg8J-agA"
        val sample = PhoneGroupLink.parse(PhoneGroupLink.APP + token, now)
        assertEquals(PhoneGroupLink.WEB + token, sample.url)
        assertEquals("Weekend 🚀", sample.offer.title)
        assertEquals("CNZdKRK25qF4-yh_PQN4140H92FtquLdoPtq58iYNKo", sample.route)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url, now + 86_400_000) }.isFailure)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url + "=", now) }.isFailure)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url.replace("web.app", "example.com"), now) }.isFailure)
        val link = PhoneGroupLink(a.publicKey, sample.offer)
        // Captured from the Swift implementation using the same synthetic keys.
        val iosBox = "NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlS7ciP3sda85wfa3TvxS6qsgVCPLKLC2UvC45gb6lSchN1LV_zS9RBeT46jD4WUJzObbdf7lwrkUKHTdCzJvTkX9qo9K-wIj2iXHFJDuood7qs"
        assertArrayEquals(b.publicKey, link.claimant(iosBox, a, now))
        val box = link.request(b)
        assertArrayEquals(b.publicKey, link.claimant(box, a, now))
        assertTrue(runCatching { link.request(a) }.isFailure)
        val different = PhoneGroupLink(a.publicKey, sample.offer.copy(id = java.util.UUID.randomUUID()))
        assertTrue(runCatching { different.claimant(box, a, now) }.isFailure)
        val invited = link.membership(b.publicKey, owned = true)
        val waiting = link.membership(a.publicKey, owned = false)
        val accepted = applyGroupSignal(listOf(invited), invited.peer, waiting.signal(GroupSignal.Action.JOIN), now)!!
        val confirmed = applyGroupSignal(listOf(waiting), waiting.peer, accepted.entry.signal(GroupSignal.Action.CONFIRM), now)!!
        assertTrue(confirmed.entry.viaLink)
        assertEquals(com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER, confirmed.entry.state)
    }

    @Test fun confirmedPhoneRespondsWithOnlyItsProfileAndReceivesSwiftRoster() {
        val now = 1700000000123L
        val decode = java.util.Base64.getUrlDecoder()
        val request = MediaFrame.decode(decode.decode("BRI0VnirzUAAgAAAAAAAAAIAAAGLz-VoewBGUFAxAAAAAAAAAAAAAAAAAAABi8_laHsAAAABAAAAAA"), now)
        val membership = PhoneMembership(request.group, "Content", "owner", false, now, State.MEMBER, viaLink = true)
        assertTrue(request.isProfileRequest && request.matches(membership, true))
        assertFalse(request.matches(membership.copy(generation = now - 1), true))
        assertFalse(request.matches(membership.copy(state = State.JOINING), true))
        assertFalse(request.matches(membership.copy(owned = true), true))
        assertFalse(request.copy(id = java.util.UUID.randomUUID()).isProfileRequest)
        val refresh = MediaFrame.rosterRequest(membership, now)
        assertArrayEquals(decode.decode("BRI0VnirzUAAgAAAAAAAAAIAAAGLz-VoewFGUFAxAAAAAAAAAAAAAAAAAAABi8_laHsAAAACAAAAAA"), refresh.encode())
        assertFalse(refresh.isProfileRequest)
        assertTrue(refresh.matches(membership, false))
        assertFalse(refresh.matches(membership.copy(generation = now - 1), false))
        assertTrue(runCatching { MediaFrame.rosterRequest(membership.copy(state = State.CLOSED), now) }.isFailure)
        assertTrue(runCatching { MediaFrame.rosterRequest(membership.copy(owned = true), now) }.isFailure)
        val expected = decode.decode("BhI0VnirzUAAgAAAAAAAAAIAAAGLz-VoewFGUFAxAAAAAAAAAAAAAAAAAAABi8_laHsAAAAHAAAAAAZEb29kbGU")
        assertArrayEquals(expected, request.profileResponse("  Doodle\n", null, now))
        val photo = byteArrayOf(1, 2, 3)
        assertArrayEquals(photo, request.profileResponse("Doodle", photo, now).takeLast(3).toByteArray())
        assertArrayEquals(expected, request.profileResponse("Doodle", ByteArray(32769), now))
        assertEquals(0, request.profileResponse("Flashpaper User", null, now).last().toInt())

        val bytes = decode.decode("BxI0VnirzUAAgAAAAAAAAAIAAAGLz-VoewBGUFAxAAAAAAAAAAAAAAAAAAABi8_laHsAAAAmAAAAAAEABANKb2UAAAZKb24gQy4AAAhQcmFzYW50aAAABkVsbGlucwAA")
        val frame = MediaFrame.decode(bytes, now)
        assertTrue(frame.isRoster && frame.matches(membership, true))
        assertFalse(frame.matches(membership.copy(state = State.CLOSED), true))
        assertFalse(frame.matches(membership.copy(group = "wrong"), true))
        val body = bytes.copyOfRange(MediaFrame.HEADER, bytes.size)
        val roster = decodePhoneRoster(body)
        assertTrue(roster.showMembers)
        assertEquals(listOf("Joe", "Jon C.", "Prasanth", "Ellins"), roster.people.map { it.displayName })
        assertEquals("Joe", roster.people.single { it.isOwner }.displayName)
        val group = FlashGroup(membership.cameraId, "Content", "owner", false, phoneRoster = roster)
        assertTrue(MessageRoutingHelper.recipientUids(group, "viewer").isEmpty())
        assertTrue(runCatching { decodePhoneRoster(body.copyOf(body.size - 1)) }.isFailure)
        assertTrue(runCatching { decodePhoneRoster(body + byteArrayOf(0)) }.isFailure)
        assertTrue(runCatching { MediaFrame.decode(frame.copy(toOwner = true).encode(body), now) }.isFailure)
    }

    @Test fun mediaChunkMatchesAppleAndRequiresMembershipAndExactLength() {
        val channel = PeerChannel(b, a.publicKey)
        val box = java.util.Base64.getUrlDecoder().decode("AQIDBAUGBwgJCgsMWtRjSsh9d-jWRCUqVkcP5LNz1XGYJc0h92NmXlzLh_VnI1ME4XnQB3OvPwXEmgnACEdV_-Ij87Lb_AM6i-7P-xtPCcOiamt10ak1JZg")
        val bytes = PublicKeyCryptography.openSymmetric(box, channel.mediaReceive)
        val now = 1700000000123L
        val f = MediaFrame.decode(bytes, now)
        assertEquals(3, f.type)
        assertEquals(3, f.size)
        assertEquals("12345678-abcd-4000-8000-000000000002", f.group)
        assertTrue(f.toOwner)
        assertArrayEquals(bytes, f.encode(byteArrayOf(1, 2, 3)))
        assertEquals(f.ack, MediaFrame.decode(f.ack.encode(), now))
        val member = com.joeblau.flashpaper.core.model.PhoneMembership(f.group, "Media", "peer", true, now,
            com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER)
        val other = member.copy(peer = "other", generation = now - 1)
        val rows = listOf(member, other, other.copy(peer = "new", generation = now + 1),
            other.copy(group = java.util.UUID.randomUUID().toString()),
            other.copy(state = com.joeblau.flashpaper.core.model.PhoneMembership.State.INVITED))
        assertEquals(listOf(other), f.forwardingTargets(member, rows))
        assertTrue(f.forwardingTargets(member.copy(owned = false), rows).isEmpty())
        assertTrue(f.matches(member, true))
        assertFalse(f.matches(member, false))
        assertFalse(f.matches(member.copy(generation = now + 1), true))
        assertFalse(f.matches(member.copy(state = com.joeblau.flashpaper.core.model.PhoneMembership.State.CLOSED), true))
        assertTrue(runCatching { MediaFrame.decode(bytes.dropLast(1).toByteArray(), now) }.isFailure)
        assertTrue(runCatching { MediaFrame.decode(bytes, now + MediaFrame.DAY + 1) }.isFailure)
        assertTrue(runCatching { MediaFrame.decode(f.copy(offset = 1).encode(byteArrayOf(2, 3)), now) }.isFailure)
        box[10] = (box[10].toInt() xor 1).toByte()
        assertTrue(runCatching { PublicKeyCryptography.openSymmetric(box, channel.mediaReceive) }.isFailure)
    }

    @Test fun compatibleWithAppleAndIndependentCryptoFixture() {
        val sender = PeerChannel(a, b.publicKey)
        val receiver = PeerChannel(b, a.publicKey)
        assertEquals("jYNwSTIGyC1jpdUTf6vVOhRrz8M3QkvElFvS875jQxE", sender.destination)
        assertEquals(sender.destination, receiver.incoming)
        assertEquals(sender.incoming, receiver.destination)
        assertNotEquals(receiver.incoming, receiver.destination)
        assertNotEquals(receiver.incoming, receiver.owner)
        val fixture = "AQIDBAUGBwgJCgsM87JA7JSugIpXxhNCbbBURLejwxfvT8ghf1n7kUJdPiVET1xrmdmSlCKctY-gZm0Lr9Zke2uVpqD-aqIgYFmeuSHsPxebxnghJkdJ9b4hr4pG1Biwv6yDssD2wcvSfrZYDcJRGA"
        val notice = receiver.open(fixture, 1700000000)
        assertEquals("CAFEBABE-0000-4000-8000-000000000001", notice.id)
        assertEquals(notice, receiver.open(sender.seal(notice), 1700000000))
        assertTrue(runCatching { sender.open(fixture, 1700000000) }.isFailure)
        assertTrue(runCatching { receiver.open(fixture, 1700086401) }.isFailure)
        assertTrue(runCatching { receiver.open("B" + fixture.drop(1), 1700000000) }.isFailure)
        assertTrue(runCatching { PeerChannel(makePair(64), a.publicKey).open(fixture, 1700000000) }.isFailure)
        assertTrue(runCatching { PeerChannel(a, a.publicKey) }.isFailure)
        assertTrue(runCatching { PeerChannel(a, ByteArray(32)) }.isFailure)
    }
}
