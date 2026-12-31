package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.PhoneMembership
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/** Derived values and sealed formats of a group room, shared with iOS: see google/docs/group-rooms.md. */
internal object RoomFormat {
    const val KEY_BYTES = 32
    private const val DOMAIN = "Flashpaper/room/v1/"

    fun label(name: String): ByteArray = (DOMAIN + name).encodeToByteArray()

    fun derive(secret: ByteArray, salt: ByteArray, info: String): ByteArray =
        PublicKeyCryptography.hkdfSha256(secret, salt, label(info))

    fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text).also { require(it.web64() == text) }

    fun decodeKey(text: String): ByteArray = decode(text).also { require(it.size == KEY_BYTES) }

    /** Ties a card to one iCloud account without telling anyone outside the room which one. */
    fun cloudTag(room: ByteArray, userRecordName: String): ByteArray =
        derive(userRecordName.encodeToByteArray(), room, "icloud").copyOf(RoomCard.TAG_BYTES)
}

internal fun ByteBuffer.putUuid(id: UUID): ByteBuffer = putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
private fun ByteBuffer.uuid() = UUID(long, long)
private fun ByteBuffer.bytes(count: Int) = ByteArray(count).also { get(it) }

/** One group of one owner. Everything a phone derives for a room is salted with this. */
internal class RoomScope(group: String, owner: ByteArray) {
    private val bytes = ByteBuffer.allocate(16 + owner.size).putUuid(UUID.fromString(group)).put(owner).array()

    private fun at(epoch: Int) = ByteBuffer.allocate(bytes.size + 4).put(bytes).putInt(epoch).array()

    fun room(owner: AgreementKeyPair) = RoomFormat.derive(owner.privateKey, bytes, "room").web64()
    fun admin(owner: AgreementKeyPair) = RoomFormat.derive(owner.privateKey, bytes, "admin").web64()
    fun selfKey(owner: AgreementKeyPair) = RoomFormat.derive(owner.privateKey, bytes, "self")
    fun key(owner: AgreementKeyPair, epoch: Int) = RoomFormat.derive(owner.privateKey, at(epoch), "key")
    fun standing(owner: AgreementKeyPair, epoch: Int) = RoomFormat.derive(owner.privateKey, at(epoch), "standing")
    fun card(phone: AgreementKeyPair) = RoomFormat.derive(phone.privateKey, bytes, "card").web64()
    fun cardCredential(phone: AgreementKeyPair) = RoomFormat.derive(phone.privateKey, bytes, "card owner").web64()
    fun inbox(phone: AgreementKeyPair, epoch: Int) = RoomFormat.derive(phone.privateKey, at(epoch), "inbox").web64()
    fun inboxCredential(phone: AgreementKeyPair, epoch: Int) =
        RoomFormat.derive(phone.privateKey, at(epoch), "inbox owner").web64()
}

/** The bytes of a link, or the standing secret that phones already in the group receive. */
internal class RoomInvitation(secret: ByteArray) {
    val id: String = RoomFormat.derive(secret, ByteArray(0), "invite").web64()
    val grantKey: ByteArray = RoomFormat.derive(secret, ByteArray(0), "grant")
}

internal class RoomGrant(val room: String, val epoch: Int, val key: ByteArray) {
    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).put(MAGIC).put(RoomFormat.decodeKey(room)).putInt(epoch).put(key).array()

    fun seal(with: ByteArray): String =
        PublicKeyCryptography.sealSymmetric(encode(), with, additionalData = RoomFormat.label("grant")).web64()

    companion object {
        private val MAGIC = "FPR1".encodeToByteArray()
        private const val SIZE = 72

        fun decode(bytes: ByteArray): RoomGrant {
            require(bytes.size == SIZE)
            val data = ByteBuffer.wrap(bytes)
            require(data.bytes(4).contentEquals(MAGIC))
            val room = data.bytes(RoomFormat.KEY_BYTES).web64()
            val epoch = data.int
            require(epoch >= 0)
            return RoomGrant(room, epoch, data.bytes(RoomFormat.KEY_BYTES))
        }

        fun open(box: String, with: ByteArray): RoomGrant = decode(
            PublicKeyCryptography.openSymmetric(RoomFormat.decode(box), with, additionalData = RoomFormat.label("grant")),
        )
    }
}

internal class RoomCard(
    val epoch: Int,
    val flags: Int,
    val peer: ByteArray,
    val inbox: String,
    val generation: Long,
    val name: String = "",
    val cloudTag: ByteArray = ByteArray(TAG_BYTES),
) {
    fun encode(): ByteArray {
        val text = clampUtf8(name, MAX_NAME_BYTES).encodeToByteArray()
        require(peer.size == RoomFormat.KEY_BYTES && cloudTag.size == TAG_BYTES)
        return ByteBuffer.allocate(FIXED_BYTES + text.size).put(MAGIC).putInt(epoch).put(flags.toByte()).put(peer)
            .put(RoomFormat.decodeKey(inbox)).putLong(generation).put(cloudTag).put(text.size.toByte()).put(text).array()
    }

    fun seal(card: String, key: ByteArray): String =
        PublicKeyCryptography.sealSymmetric(encode(), key, additionalData = aad(card)).web64()

    companion object {
        const val OWNER = 1
        const val CLOUD = 2
        const val TAG_BYTES = 16
        const val MAX_NAME_BYTES = 64
        private const val FIXED_BYTES = 98
        private val MAGIC = "FPC1".encodeToByteArray()

        /** The inbox of a card in a join request. Nothing is ever sent there. */
        val NO_INBOX: String = ByteArray(RoomFormat.KEY_BYTES).web64()

        private fun aad(card: String) = RoomFormat.label("card") + RoomFormat.decodeKey(card)

        fun open(box: String, card: String, key: ByteArray): RoomCard {
            val bytes = PublicKeyCryptography.openSymmetric(RoomFormat.decode(box), key, additionalData = aad(card))
            require(bytes.size in FIXED_BYTES..FIXED_BYTES + MAX_NAME_BYTES)
            val data = ByteBuffer.wrap(bytes)
            require(data.bytes(4).contentEquals(MAGIC))
            val epoch = data.int
            val flags = data.get().toInt()
            val peer = data.bytes(RoomFormat.KEY_BYTES)
            val inbox = data.bytes(RoomFormat.KEY_BYTES).web64()
            val generation = data.long
            val tag = data.bytes(TAG_BYTES)
            require(epoch >= 0 && PublicKeyCryptography.isValidAgreementPublicKey(peer))
            require(generation in 1L..PhoneMembership.MAX_GENERATION && flags in 0..(OWNER or CLOUD))
            require(data.get().toInt() == data.remaining())
            val name = bytes.decodeToString(FIXED_BYTES, throwOnInvalidSequence = true)
            return RoomCard(epoch, flags, peer, inbox, generation, name, tag)
        }
    }
}

/** Hides the sender from the relay. The pairwise box inside still proves who sent it. */
internal class RoomEnvelope(val sender: ByteArray, val box: String) {
    fun seal(inbox: String, key: ByteArray): String =
        PublicKeyCryptography.sealSymmetric(sender + RoomFormat.decode(box), key, additionalData = aad(inbox))
            .web64().also { require(it.length <= 512) }

    companion object {
        private fun aad(inbox: String) = RoomFormat.label("envelope") + RoomFormat.decodeKey(inbox)

        fun open(text: String, inbox: String, key: ByteArray): RoomEnvelope {
            require(text.length in 64..512)
            val plain = PublicKeyCryptography.openSymmetric(RoomFormat.decode(text), key, additionalData = aad(inbox))
            require(plain.size > RoomFormat.KEY_BYTES)
            return RoomEnvelope(
                plain.copyOf(RoomFormat.KEY_BYTES),
                plain.copyOfRange(RoomFormat.KEY_BYTES, plain.size).web64(),
            )
        }
    }
}

/** `FPO1`: the owner tells a member whose phone has no card yet how to enter the room. */
internal class RoomOffer(
    val group: String,
    val generation: Long,
    val standing: ByteArray,
    val sent: Long,
    val id: UUID = UUID.randomUUID(),
) {
    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).put(MAGIC).putUuid(UUID.fromString(group)).putLong(generation)
        .put(standing).putUuid(id).putLong(sent).array()

    companion object {
        private val MAGIC = "FPO1".encodeToByteArray()
        private const val SIZE = 84

        fun isPacket(bytes: ByteArray) = bytes.size >= 4 && bytes.copyOf(4).contentEquals(MAGIC)

        fun decode(bytes: ByteArray, now: Long): RoomOffer {
            require(bytes.size == SIZE && isPacket(bytes))
            val data = ByteBuffer.wrap(bytes, 4, SIZE - 4)
            val group = data.uuid().toString()
            val generation = data.long
            val standing = data.bytes(RoomFormat.KEY_BYTES)
            val id = data.uuid()
            val sent = data.long
            require(generation in 1L..PhoneMembership.MAX_GENERATION && PeerPacketClock.isValidMilliseconds(sent, now))
            return RoomOffer(group, generation, standing, sent, id)
        }
    }
}

/** `FPH1`: asks another phone in the group to read the room again. */
internal class RoomHello(val kind: Int, val group: String, val sent: Long, val id: UUID = UUID.randomUUID()) {
    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).put(MAGIC).put(kind.toByte()).putUuid(UUID.fromString(group))
        .putUuid(id).putLong(sent).array()

    companion object {
        const val JOINED = 1
        const val CHANGED = 2
        private val MAGIC = "FPH1".encodeToByteArray()
        private const val SIZE = 45

        fun isPacket(bytes: ByteArray) = bytes.size >= 4 && bytes.copyOf(4).contentEquals(MAGIC)

        fun decode(bytes: ByteArray, now: Long): RoomHello {
            require(bytes.size == SIZE && isPacket(bytes))
            val data = ByteBuffer.wrap(bytes, 4, SIZE - 4)
            val kind = data.get().toInt()
            val group = data.uuid().toString()
            val id = data.uuid()
            val sent = data.long
            require(kind in JOINED..CHANGED && PeerPacketClock.isValidMilliseconds(sent, now))
            return RoomHello(kind, group, sent, id)
        }
    }
}
