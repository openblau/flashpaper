package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PeerPushTest {
    private fun makePair(start: Int): AgreementKeyPair {
        val key = ByteArray(32) { (start + it).toByte() }
        return AgreementKeyPair(key, PublicKeyCryptography.deriveAgreementPublicKey(key))
    }
    private val a = makePair(0)
    private val b = makePair(32)

    @Test fun driveEmailAndFileIdValidationRejectsMalformedInput() {
        assertEquals("alice@example.com", normalizeDriveEmail("  ALICE@Example.COM \n"))
        assertNull(normalizeDriveEmail("no-at-sign"))
        assertNull(normalizeDriveEmail("bad email@example.com"))
        assertNull(normalizeDriveEmail("a@"))
        assertTrue(isValidDriveFileId("1AbC_dEf-0123456789"))
        assertFalse(isValidDriveFileId(""))
        assertFalse(isValidDriveFileId("../secret"))
        assertFalse(isValidDriveFileId("a".repeat(129)))
    }

    @Test fun phoneLinkMatchesSwiftAndBindsJoinToOneGroup() {
        val now = 1_800_000_000_123L
        val token = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9GUEcxAQAAAABrSdIAEAAAAAAAQACAAAAAAAAAASAAAAAAAEAAgAAAAAAAAAIAAAGjGFxQe1dlZWtlbmQg8J-agA"
        val sample = PhoneGroupLink.parse(PhoneGroupLink.APP + token, now)
        assertEquals(PhoneGroupLink.WEB + token, sample.url)
        assertEquals("Weekend 🚀", sample.offer.title)
        val shared = sample.sharingUrl("Jo + Zoë & #1")
        val base = "https://flashpaper-app.web.app/join/invite?group=Weekend%20%F0%9F%9A%80"
        assertEquals(base + "&admin=Jo%20%2B%20Zo%C3%AB%20%26%20%231#" + token, shared)
        assertEquals(base + "#" + token, sample.sharingUrl("Flashpaper User"))
        assertEquals(sample.url, PhoneGroupLink.canonicalUrl(shared.replace("Weekend", "Other")))
        assertEquals(sample.route, PhoneGroupLink.parse(shared.replace("invite?", "?"), now).route)
        assertNull(PhoneGroupLink.canonicalUrl(shared.replace("web.app", "web.app.invalid")))
        val longLink = sample.sharingUrl("🚀".repeat(27))
        assertTrue(longLink.length > 320)
        assertEquals(sample.url, PhoneGroupLink.parse(longLink, now).url)
        assertEquals("CNZdKRK25qF4-yh_PQN4140H92FtquLdoPtq58iYNKo", sample.route)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url, now + 86_400_000) }.isFailure)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url + "=", now) }.isFailure)
        assertTrue(runCatching { PhoneGroupLink.parse(sample.url.replace("web.app", "example.com"), now) }.isFailure)
        val link = PhoneGroupLink(a.publicKey, sample.offer)
        // Legacy 151-char v1 box from un-updated Swift client still accepted during rolling migration.
        val iosBoxV1 = "NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlS7ciP3sda85wfa3TvxS6qsgVCPLKLC2UvC45gb6lSchN1LV_zS9RBeT46jD4WUJzObbdf7lwrkUKHTdCzJvTkX9qo9K-wIj2iXHFJDuood7qs"
        assertArrayEquals(b.publicKey, link.claimant(iosBoxV1, a, now))
        // Hardened 215-char v2 ephemeral + HMAC possession-proof box captured from Swift (hides joiner's static pubkey).
        val iosBoxV2 = "Z13VdO13iTELPS52gfN5C0ZsdzsVIf7PNld5WDcepS8BAgMEBQYHCAkKCwyfUhQHTv8lsrv7JFuIJNd7mqVZZu6qOd0piDm26uZ6dyzAmw94oJTr0CAjbY9eEwUiNcgkZcS2H6dH6eb0Le5NQEvMniZfBuY4C8UnywZwa_7c3mLQvCpbEgI5nA-Hm3Pt3yFCDfYS4prGBkHcRZRzDEHBGzQ"
        assertArrayEquals(b.publicKey, link.claimant(iosBoxV2, a, now))
        assertFalse(iosBoxV2.contains(b.publicKey.web64().take(16)))
        val box = link.request(b)
        assertEquals(215, box.length)
        assertFalse(box.contains(b.publicKey.web64().take(16)))
        assertArrayEquals(b.publicKey, link.claimant(box, a, now))
        assertTrue(runCatching { link.request(a) }.isFailure)
        val different = PhoneGroupLink(a.publicKey, sample.offer.copy(id = java.util.UUID.randomUUID()))
        assertTrue(runCatching { different.claimant(box, a, now) }.isFailure)

        // Cross-platform FPK1 / FPK2 graceful peer key rotation vectors (must match Swift GroupInvitationTests).
        val c = makePair(64)
        val rotId = java.util.UUID.fromString("CAFEBABE-0000-4000-8000-000000000042")
        val fpk1 = PeerKeyRotate.create(oldKey = a, newKey = c, peer = b.publicKey, sentAt = now / 1000, id = rotId)
        assertEquals("RlBLMQAAAABrSdIAyv66vgAAQACAAAAAAAAAQnmmMe7eG_nJjxIDLN6t0OegeTmPx4a4jMhG7ImvhaUa5SwoMOngyTOeZHf4ovumgQ", fpk1.web64())
        val decodedRotate = PeerKeyRotate.decodeAndVerify(fpk1, localKey = b, oldPeerPublicKey = a.publicKey, now = now / 1000)
        assertEquals(rotId, decodedRotate.id)
        assertArrayEquals(c.publicKey, decodedRotate.newPublicKey)
        val tampered = fpk1.copyOf().also { it[75] = (it[75].toInt() xor 1).toByte() }
        assertTrue(runCatching { PeerKeyRotate.decodeAndVerify(tampered, localKey = b, oldPeerPublicKey = a.publicKey, now = now / 1000) }.isFailure)
        val fpk2 = PeerKeyRotate.encodeAck(oldPublicKey = a.publicKey, id = rotId, sentAt = now / 1000)
        assertEquals("RlBLMgAAAABrSdIAyv66vgAAQACAAAAAAAAAQo9Axa22jyViSuWyFOp2em7JTYKdPXteGtG6bz4hOChf", fpk2.web64())
        assertEquals(rotId, PeerKeyRotate.decodeAck(fpk2, expectedOldPublicKey = a.publicKey, now = now / 1000))
        assertTrue(runCatching { PeerKeyRotate.decodeAck(fpk2, expectedOldPublicKey = c.publicKey, now = now / 1000) }.isFailure)
        val invited = link.membership(b.publicKey, owned = true)
        val waiting = link.membership(a.publicKey, owned = false)
        val accepted = applyGroupSignal(listOf(invited), invited.peer, waiting.signal(GroupSignal.Action.JOIN), now)!!
        val confirmed = applyGroupSignal(listOf(waiting), waiting.peer, accepted.entry.signal(GroupSignal.Action.CONFIRM), now)!!
        assertTrue(confirmed.entry.viaLink)
        assertEquals(com.joeblau.flashpaper.core.model.PhoneMembership.State.MEMBER, confirmed.entry.state)
    }

    @Test fun driveProtocolSnapshotsAcksAndRostersMatchSwiftVectors() {
        val now = 1700000000123L
        val nowSec = 1700000000L
        val group = "12345678-abcd-4000-8000-000000000002"
        val tid = java.util.UUID.fromString("cafebabe-0000-4000-8000-000000000009")
        val key = ByteArray(32) { it.toByte() }
        val owner = PhoneMembership(group, "Content", "member", true, now, State.MEMBER, viaLink = true)
        val joined = PhoneMembership(group, "Content", "owner", false, now, State.MEMBER, viaLink = true)

        // FPD0 matches Swift golden vector byte-for-byte
        val info = PeerDriveInfo(email = "  ALICE@Example.COM ", displayName = "Alice 🌞", sentAt = nowSec, id = tid)
        val encodedInfo = info.encode()
        assertEquals("RlBEMAAAAABlU_EAyv66vgAAQACAAAAAAAAACRFhbGljZUBleGFtcGxlLmNvbQpBbGljZSDwn4ye", encodedInfo.web64())
        val decodedInfo = PeerDriveInfo.decode(encodedInfo, nowSec)
        assertEquals("alice@example.com", decodedInfo.email)
        assertEquals("Alice 🌞", decodedInfo.displayName)
        assertEquals(tid, decodedInfo.id)
        assertTrue(runCatching { PeerDriveInfo.decode(encodedInfo, nowSec + 86_401) }.isFailure)

        // FPD2 matches Swift golden vector byte-for-byte
        val ack = PeerDriveAck(PeerDriveAck.Kind.MEDIA, group, now, toOwner = false, id = tid, sent = now)
        assertEquals("RlBEMgESNFZ4q81AAIAAAAAAAAACAAABi8_laHsAyv66vgAAQACAAAAAAAAACQAAAYvP5Wh7", ack.encode().web64())
        assertEquals(ack, PeerDriveAck.decode(ack.encode(), now))
        val req = PeerDriveAck(PeerDriveAck.Kind.ROSTER_REQUEST, group, now, toOwner = true, id = tid, sent = now)
        assertEquals("RlBEMgQSNFZ4q81AAIAAAAAAAAACAAABi8_laHsByv66vgAAQACAAAAAAAAACQAAAYvP5Wh7", req.encode().web64())
        assertTrue(req.matches(owner, inbound = true) && !req.matches(owner, inbound = false))
        assertTrue(req.matches(joined, inbound = false))

        // FPD3 roster snapshot matches Swift golden vector byte-for-byte
        val joeBody = byteArrayOf(1, 0, 4) +
            byteArrayOf(3) + "Joe".encodeToByteArray() + byteArrayOf(0, 0) +
            byteArrayOf(6) + "Jon C.".encodeToByteArray() + byteArrayOf(0, 0) +
            byteArrayOf(8) + "Prasanth".encodeToByteArray() + byteArrayOf(0, 0) +
            byteArrayOf(6) + "Ellins".encodeToByteArray() + byteArrayOf(0, 0)
        assertEquals(38, joeBody.size)
        val snap = PeerDriveSnapshot(
            kind = PeerDriveSnapshot.ROSTER_KIND, group = group, generation = now, toOwner = false,
            id = tid, sent = now, size = joeBody.size, contentKey = key, fileId = "snapFile_99",
        )
        assertEquals(
            "RlBEMwcSNFZ4q81AAIAAAAAAAAACAAABi8_laHsAyv66vgAAQACAAAAAAAAACQAAAYvP5Wh7AAAAJgABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fC3NuYXBGaWxlXzk5",
            snap.encode().web64(),
        )
        assertEquals(
            "Rmxhc2hwYXBlci9kcml2ZS1tZXRhL3YxABI0VnirzUAAgAAAAAAAAAIHyv66vgAAQACAAAAAAAAACQAAACY",
            snap.blobAAD.web64(),
        )
        assertEquals(snap, PeerDriveSnapshot.decode(snap.encode(), now))
        assertTrue(snap.matches(joined, inbound = true) && !snap.matches(owner, inbound = true))
        assertTrue(runCatching { snap.copy(toOwner = true).encode() }.isFailure)

        // Roster body decoding still validates exact framing
        val roster = decodePhoneRoster(joeBody)
        assertTrue(roster.showMembers)
        assertEquals(listOf("Joe", "Jon C.", "Prasanth", "Ellins"), roster.people.map { it.displayName })
        assertEquals("Joe", roster.people.single { it.isOwner }.displayName)
        assertArrayEquals(joeBody, encodePhoneRoster(roster))
        val groupModel = FlashGroup(joined.cameraId, "Content", "owner", false, phoneRoster = roster)
        assertTrue(MessageRoutingHelper.recipientUids(groupModel, "viewer").isEmpty())
        assertTrue(runCatching { decodePhoneRoster(joeBody.copyOf(joeBody.size - 1)) }.isFailure)
        assertTrue(runCatching { decodePhoneRoster(joeBody + byteArrayOf(0)) }.isFailure)
    }

    @Test fun driveMediaPointerMatchesSwiftAndAuthenticatesEncryptedBlobWithAad() {
        val sender = PeerChannel(a, b.publicKey)
        val receiver = PeerChannel(b, a.publicKey)
        val now = 1700000000123L
        val group = "12345678-abcd-4000-8000-000000000002"
        val tid = java.util.UUID.fromString("cafebabe-0000-4000-8000-000000000009")
        val key = ByteArray(32) { it.toByte() }

        // FPD1 matches Swift golden vector byte-for-byte
        val pointer = PeerDriveMedia(
            type = 3, group = group, generation = now, toOwner = true, id = tid,
            sent = now, size = 3, contentKey = key, fileId = "1AbC_dEf-0123456789", senderName = "Doodle",
        )
        val wire = pointer.encode()
        assertEquals(
            "RlBEMQMSNFZ4q81AAIAAAAAAAAACAAABi8_laHsByv66vgAAQACAAAAAAAAACQAAAYvP5Wh7AAAAAwABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fEzFBYkNfZEVmLTAxMjM0NTY3ODkGRG9vZGxl",
            wire.web64(),
        )
        assertEquals(
            "Rmxhc2hwYXBlci9kcml2ZS1tZWRpYS92MQASNFZ4q81AAIAAAAAAAAACA8r-ur4AAEAAgAAAAAAAAAkAAAAD",
            pointer.blobAAD.web64(),
        )

        // Round-trip through 512-char PeerChannel box (including max 128B fileId + 64B sender)
        val sealedBox = sender.sealBytes(wire)
        val decoded = PeerDriveMedia.decode(receiver.decrypt(sealedBox), now)
        assertEquals(pointer, decoded)
        val maxPointer = pointer.copy(
            toOwner = false, size = 1024,
            fileId = "a".repeat(128), senderName = "z".repeat(64),
        )
        val maxBox = sender.sealBytes(maxPointer.encode())
        assertTrue(maxBox.length <= 512)
        assertEquals(maxPointer, PeerDriveMedia.decode(receiver.decrypt(maxBox), now))

        // Single Drive upload serves multiple recipients with distinct join generations
        val plain = byteArrayOf(1, 2, 3)
        val (ciphertext, contentKey) = PeerDriveMedia.seal(plain, group, type = 3, id = tid)
        val forMemberA = pointer.copy(generation = now, toOwner = false, contentKey = contentKey)
        val forMemberB = pointer.copy(generation = now - 5000, toOwner = false, contentKey = contentKey)
        assertArrayEquals(plain, forMemberA.open(ciphertext))
        assertArrayEquals(plain, forMemberB.open(ciphertext))
        // Tampered ciphertext or mismatched AAD group fails decryption
        val tamperedCiphertext = ciphertext.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertTrue(runCatching { forMemberA.open(tamperedCiphertext) }.isFailure)
        assertTrue(runCatching { forMemberA.copy(group = java.util.UUID.randomUUID().toString()).open(ciphertext) }.isFailure)

        val member = PhoneMembership(decoded.group, "Media", "peer", true, now, State.MEMBER)
        val other = member.copy(peer = "other", generation = now - 1)
        // #94 (C0342): a member whose generation is ahead of the sender's clock is still forwarded.
        // #85 (C0134): only a generation beyond the accepted one-day skew window is excluded.
        val rows = listOf(
            member, other,
            other.copy(peer = "new", generation = now + 1),
            other.copy(peer = "late", generation = now + PeerDriveMedia.DAY_MS + 1),
            other.copy(group = java.util.UUID.randomUUID().toString()),
            other.copy(state = State.INVITED),
        )
        assertEquals(listOf(other, other.copy(peer = "new", generation = now + 1)), decoded.forwardingTargets(member, rows))
        assertTrue(decoded.forwardingTargets(member.copy(owned = false), rows).isEmpty())
        assertTrue(decoded.matches(member, true))
        assertFalse(decoded.matches(member, false))
        assertFalse(decoded.matches(member.copy(generation = now + 1), true))
        assertFalse(decoded.matches(member.copy(state = State.CLOSED), true))
        assertTrue(runCatching { PeerDriveMedia.decode(wire.dropLast(1).toByteArray(), now) }.isFailure)
        assertTrue(runCatching { PeerDriveMedia.decode(wire, now + PeerDriveMedia.DAY_MS + 1) }.isFailure)
    }

    @Test fun handoffAcknowledgesBeforeRevocationAndStopsAfterFailure() = runBlocking {
        val events = mutableListOf<String>()
        runPeerHandoff(
            registerRoute = { events += "register" },
            sendAcknowledgement = { events += "acknowledge" },
            revokeOldRoute = { events += "revoke" },
        )
        assertEquals(listOf("register", "acknowledge", "revoke"), events)

        for (failedStep in 1..2) {
            events.clear()
            val result = runCatching {
                runPeerHandoff(
                    registerRoute = {
                        events += "register"
                        if (failedStep == 1) throw java.io.IOException("synthetic registration failure")
                    },
                    sendAcknowledgement = {
                        events += "acknowledge"
                        if (failedStep == 2) throw java.io.IOException("synthetic acknowledgement failure")
                    },
                    revokeOldRoute = { events += "revoke" },
                )
            }
            assertTrue(result.isFailure)
            assertEquals(if (failedStep == 1) listOf("register") else listOf("register", "acknowledge"), events)
        }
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

    @Test fun migrationMergesByGenerationAndToleratesFutureMembershipFields() {
        val now = 1_700_000_000_000L
        val member = PhoneMembership(
            java.util.UUID.randomUUID().toString(), "Crew", b.publicKey.web64(), true, now, State.MEMBER,
        )
        val invited = member.copy(generation = now + 10_000L, state = State.INVITED)
        // Generation-first, the same rule as iOS (#85 C0131): a newer re-invitation supersedes a stale member.
        assertEquals(invited, mergeMigratedMembership(member, invited))
        assertEquals(invited, mergeMigratedMembership(invited, member))
        assertEquals(member, mergeMigratedMembership(member, member.copy(state = State.INVITED)))
        assertEquals(
            member.copy(state = State.CLOSED, generation = invited.generation),
            mergeMigratedMembership(member, invited.copy(state = State.CLOSED)),
        )
        val deduplicated = deduplicatePeerDeliveryTargets(listOf(a to member, b to member, a to member.copy(peer = "other")))
        assertEquals(2, deduplicated.size)
        assertEquals(a, deduplicated.first().first)

        val encoded = phoneMembershipJson.encodeToString(listOf(member))
        val withFutureFields = encoded.substringBeforeLast("}") + ",\"futureField\":{\"enabled\":true}}]"
        assertEquals(listOf(member), phoneMembershipJson.decodeFromString<List<PhoneMembership>>(withFutureFields))
    }

    @Test fun pendingDepartureRefreshesTimestampSoDelayedGroupDeletionRemovesMember() {
        val group = java.util.UUID.randomUUID().toString()
        val oldNowSec = 1_700_000_000L
        val retryNowSec = oldNowSec + 3L * 86_400L
        val ownerRow = PhoneMembership(group, "Crew", b.publicKey.web64(), true, oldNowSec * 1000L, State.CLOSED)
        val memberRow = PhoneMembership(group, "Crew", a.publicKey.web64(), false, oldNowSec * 1000L, State.MEMBER)
        val departure = PendingDepartureRecord(
            row = ownerRow,
            action = GroupSignal.Action.REMOVE.name,
            signalId = java.util.UUID.randomUUID().toString(),
            sentAt = oldNowSec,
        )
        // Original 3-day-old sentAt would be rejected as stale, whereas refreshed retry timestamp is accepted.
        assertTrue(runCatching { GroupSignal.decode(departure.toSignal().encode(), retryNowSec) }.isFailure)
        val refreshed = GroupSignal.decode(departure.toSignal(retryNowSec).encode(), retryNowSec)
        assertEquals(GroupSignal.Action.REMOVE, refreshed.action)
        val effect = applyGroupSignal(listOf(memberRow), a.publicKey.web64(), refreshed, retryNowSec * 1000L)
        assertNotNull(effect)
        assertEquals(State.CLOSED, effect!!.entry.state)
    }
}
