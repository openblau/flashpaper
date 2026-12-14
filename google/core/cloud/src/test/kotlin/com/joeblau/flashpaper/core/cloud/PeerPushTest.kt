package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import org.junit.Assert.*
import org.junit.Test

class PeerPushTest {
    private fun makePair(start: Int): AgreementKeyPair {
        val key = ByteArray(32) { (start + it).toByte() }
        return AgreementKeyPair(key, PublicKeyCryptography.deriveAgreementPublicKey(key))
    }
    private val a = makePair(0)
    private val b = makePair(32)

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
