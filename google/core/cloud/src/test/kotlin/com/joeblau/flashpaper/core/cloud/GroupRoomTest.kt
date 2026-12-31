package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.PhoneMembership
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** The same vector runs on iOS and against the relay. */
class GroupRoomTest {
    private val vector: JsonObject = run {
        var directory: File? = File("").absoluteFile
        while (directory != null && !File(directory, "fixtures/group-room.json").isFile) directory = directory.parentFile
        Json.parseToJsonElement(File(requireNotNull(directory), "fixtures/group-room.json").readText()).jsonObject
    }

    private fun text(name: String) = vector.getValue(name).jsonPrimitive.content
    private fun number(name: String) = text(name).toLong()
    private fun bytes(name: String) = text(name).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val group = text("group")
    private val epoch = number("epoch").toInt()

    // The vector's public keys are plain test bytes that do not belong to its private keys.
    private val ownerPublic = bytes("ownerPublic")
    private val memberPublic = bytes("memberPublic")
    private val owner = pair(bytes("ownerPrivate"))
    private val member = pair(bytes("memberPrivate"))
    private val scope = RoomScope(group, ownerPublic)

    private fun pair(secret: ByteArray) = AgreementKeyPair(secret, PublicKeyCryptography.deriveAgreementPublicKey(secret))

    @Test
    fun derivedValuesMatchTheSharedVector() {
        assertEquals(text("room"), scope.room(owner))
        assertEquals(text("admin"), scope.admin(owner))
        assertArrayEquals(bytes("roomKey"), scope.key(owner, epoch))
        assertArrayEquals(bytes("standing"), scope.standing(owner, epoch))
        assertArrayEquals(bytes("selfKey"), scope.selfKey(owner))
        assertEquals(text("card"), scope.card(member))
        assertEquals(text("cardOwner"), scope.cardCredential(member))
        assertEquals(text("inbox"), scope.inbox(member, epoch))
        assertEquals(text("inboxOwner"), scope.inboxCredential(member, epoch))
        val invitation = RoomInvitation(bytes("standing"))
        assertEquals(text("invite"), invitation.id)
        assertArrayEquals(bytes("grantKey"), invitation.grantKey)
        assertArrayEquals(bytes("iCloudTag"), RoomFormat.cloudTag(RoomFormat.decodeKey(text("room")), text("userRecordName")))
    }

    @Test
    fun sealedGrantMatchesTheSharedVector() {
        for (box in listOf(text("grantBox"), RoomGrant(text("room"), epoch, bytes("roomKey")).seal(bytes("grantKey")))) {
            val grant = RoomGrant.open(box, bytes("grantKey"))
            assertEquals(text("room"), grant.room)
            assertEquals(epoch, grant.epoch)
            assertArrayEquals(bytes("roomKey"), grant.key)
        }
    }

    @Test
    fun sealedCardMatchesTheSharedVector() {
        val known = RoomCard.open(text("cardBox"), text("card"), bytes("roomKey"))
        for (card in listOf(known, RoomCard.open(known.seal(text("card"), bytes("roomKey")), text("card"), bytes("roomKey")))) {
            assertEquals(epoch, card.epoch)
            assertEquals(number("cardFlags").toInt(), card.flags)
            assertArrayEquals(memberPublic, card.peer)
            assertEquals(text("inbox"), card.inbox)
            assertEquals(number("cardGeneration"), card.generation)
            assertEquals(text("cardName"), card.name)
            assertArrayEquals(bytes("iCloudTag"), card.cloudTag)
        }
        // A card cannot be moved to another place in the room.
        assertTrue(runCatching { RoomCard.open(text("cardBox"), text("room"), bytes("roomKey")) }.isFailure)
    }

    @Test
    fun envelopeAndPacketsMatchTheSharedVector() {
        val box = bytes("packet").web64()
        val key = bytes("roomKey")
        val inbox = text("inbox")
        // The vector's envelope may come from either phone. Its sender is one of the two test keys.
        val envelope = RoomEnvelope.open(text("envelope"), inbox, key)
        assertEquals(box, envelope.box)
        assertTrue(envelope.sender.contentEquals(ownerPublic) || envelope.sender.contentEquals(memberPublic))
        val copy = RoomEnvelope.open(envelope.seal(inbox, key), inbox, key)
        assertArrayEquals(envelope.sender, copy.sender)
        assertEquals(box, copy.box)

        val id = UUID.fromString(text("packetID"))
        val sent = number("sent")
        val offer = RoomOffer(group, number("cardGeneration"), bytes("standing"), sent, id)
        assertArrayEquals(bytes("offer"), offer.encode())
        assertArrayEquals(bytes("offer"), RoomOffer.decode(bytes("offer"), sent).encode())
        assertArrayEquals(bytes("hello"), RoomHello(RoomHello.JOINED, group, sent, id).encode())
        assertArrayEquals(bytes("hello"), RoomHello.decode(bytes("hello"), sent).encode())
    }

    @Test
    fun theLargestPacketAndTheLongestNameFitInOnePush() {
        val phone = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        val pointer = PeerDriveMedia(
            type = 4, group = UUID.randomUUID().toString(), generation = PhoneMembership.CO_MEMBER_GENERATION, toOwner = false,
            id = UUID.randomUUID(), sent = System.currentTimeMillis(), size = PeerDriveMedia.MAX_SIZE, contentKey = ByteArray(32) { 7 },
            fileId = "cks_" + "a".repeat(124), senderName = "n".repeat(64),
        )
        val box = PeerChannel(phone, peer.publicKey).sealBytes(pointer.encode())
        val envelope = RoomEnvelope(phone.publicKey, box).seal(ByteArray(32) { 2 }.web64(), ByteArray(32) { 1 })
        assertTrue("${envelope.length}", envelope.length in 64..512)

        val card = RoomCard(
            Int.MAX_VALUE, RoomCard.OWNER, peer.publicKey, ByteArray(32) { 2 }.web64(), PhoneMembership.MAX_GENERATION, "👋".repeat(40),
        )
        val id = ByteArray(32) { 3 }.web64()
        val sealed = card.seal(id, ByteArray(32) { 1 })
        assertTrue("${sealed.length}", sealed.length <= 512)
        assertEquals("👋".repeat(16), RoomCard.open(sealed, id, ByteArray(32) { 1 }).name)
    }
}
