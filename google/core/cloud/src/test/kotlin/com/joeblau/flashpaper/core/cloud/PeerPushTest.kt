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
        val profile = MediaFrame.decode(expected, now)
        assertTrue(profile.isProfile)
        assertEquals("Doodle", decodePeerProfile(expected.copyOfRange(MediaFrame.HEADER, expected.size), now)?.name)
        assertTrue(refresh.isRosterRequest)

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
        assertArrayEquals(body, encodePhoneRoster(roster))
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
        // #94 (C0342): a member whose generation is ahead of the sender's clock is still forwarded.
        // #85 (C0134): only a generation beyond the accepted one-day skew window is excluded.
        val rows = listOf(member, other, other.copy(peer = "new", generation = now + 1),
            other.copy(peer = "late", generation = now + MediaFrame.DAY + 1),
            other.copy(group = java.util.UUID.randomUUID().toString()),
            other.copy(state = com.joeblau.flashpaper.core.model.PhoneMembership.State.INVITED))
        assertEquals(listOf(other, other.copy(peer = "new", generation = now + 1)), f.forwardingTargets(member, rows))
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

    @Test fun queuedMediaMigrationReencryptsChunksAndPreservesDeliveryIdentity() {
        val root = java.nio.file.Files.createTempDirectory("peer-media-migration").toFile()
        try {
            val c = makePair(64)
            val old = PeerChannel(a, b.publicKey)
            val new = PeerChannel(a, c.publicKey)
            val id = java.util.UUID.randomUUID()
            val now = System.currentTimeMillis()
            val frame = MediaFrame(3, "12345678-abcd-4000-8000-000000000002", now, false, id, now + 600_000, 3)
            val source = File(root, "old").resolve(id.toString()).apply { mkdirs() }
            val plain = frame.encode(byteArrayOf(1, 2, 3))
            File(source, "0").writeBytes(PublicKeyCryptography.sealSymmetric(plain, old.mediaSend))

            assertEquals(1, migrateQueuedMedia(File(root, "old"), File(root, "new"), old, new))
            val migrated = File(root, "new").resolve(id.toString()).resolve("0").readBytes()
            val decoded = PublicKeyCryptography.openSymmetric(migrated, new.mediaSend)
            assertArrayEquals(plain, decoded)
            assertEquals(frame, MediaFrame.decode(decoded, now))
            assertTrue(runCatching { PublicKeyCryptography.openSymmetric(migrated, old.mediaSend) }.isFailure)
            assertFalse(File(root, "old").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun maximumSizeFileStagingKeepsHeapGrowthBounded() {
        val root = java.nio.file.Files.createTempDirectory("peer-media-large").toFile()
        try {
            val source = File(root, "source.mov")
            source.outputStream().use { output ->
                val buffer = ByteArray(MediaFrame.CHUNK)
                repeat(MediaFrame.MAX / MediaFrame.CHUNK) { output.write(buffer) }
            }
            val channel = PeerChannel(a, b.publicKey)
            val row = PhoneMembership("12345678-abcd-4000-8000-000000000002", "Media", b.publicKey.web64(),
                true, 1, State.MEMBER)
            val id = java.util.UUID.randomUUID()
            val sent = System.currentTimeMillis() + 600_000
            val runtime = Runtime.getRuntime()
            fun usedMemory(): Long {
                repeat(3) { System.gc(); Thread.sleep(20) }
                return runtime.totalMemory() - runtime.freeMemory()
            }
            val before = usedMemory()
            stageMediaFile(source, File(root, "queue"), 3, listOf(row), listOf(channel), id, sent)
            val growth = usedMemory() - before
            assertTrue("Staging retained $growth bytes", growth < 32L * 1024L * 1024L)
            val chunks = File(root, "queue").resolve(channel.incoming).resolve(id.toString()).listFiles().orEmpty()
            assertEquals(MediaFrame.MAX / MediaFrame.CHUNK, chunks.size)
            val lastOffset = (chunks.size - 1) * MediaFrame.CHUNK
            val sealed = chunks.single { it.name == lastOffset.toString() }.readBytes()
            val frame = MediaFrame.decode(PublicKeyCryptography.openSymmetric(sealed, channel.mediaSend))
            assertEquals(id, frame.id)
            assertEquals(sent, frame.sent)
            assertEquals(MediaFrame.MAX, frame.size)
            assertEquals(lastOffset, frame.offset)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun migrationMergesConfirmedMembersAndToleratesFutureMembershipFields() {
        val now = 1_700_000_000_000L
        val member = PhoneMembership(
            java.util.UUID.randomUUID().toString(), "Crew", b.publicKey.web64(), true, now, State.MEMBER,
        )
        val invited = member.copy(generation = now + 10_000L, state = State.INVITED)
        assertEquals(member, mergeMigratedMembership(member, invited))
        assertEquals(member, mergeMigratedMembership(invited, member))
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
}
