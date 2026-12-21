package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.senderDisplayName
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/** Same wire format as PhoneGroupLink.swift. The ID stays in the URL fragment
 * and in the encrypted request. A route digest alone cannot redeem a link. */
internal class PhoneGroupLink(val owner: ByteArray, val offer: GroupSignal) {
    internal val bytes: ByteArray
    val url: String
    val route: String

    init {
        require(owner.size == 32 && offer.action == GroupSignal.Action.INVITE)
        require(offer.generation / 1000 == offer.sentAt)
        require(offer.title == normalizeGroupTitle(offer.title))
        require(offer.title.encodeToByteArray().size <= MAX_NORMALIZED_GROUP_TITLE_BYTES)
        val encoded = owner + offer.encode()
        val token = encoded.web64()
        require(encoded.size in 86..MAX_RAW_LINK_BYTES && token.length <= MAX_LINK_TOKEN_CHARS)
        bytes = encoded
        url = WEB + token
        route = MessageDigest.getInstance("SHA-256").digest(encoded).web64()
    }

    // The separate path lets older Android apps open the browser fallback for query links.
    fun sharingUrl(admin: String?): String {
        fun encode(name: String) = URLEncoder.encode(name, "UTF-8")
            .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
        val name = FlashPreview.from(admin.senderDisplayName(), 1).sender
        val byline = if (name.isEmpty()) "" else "&admin=" + encode(name)
        return LANDING + "invite?group=" + encode(offer.title) + byline + "#" + bytes.web64()
    }

    fun request(key: AgreementKeyPair): String {
        val channel = PeerChannel(key, owner)
        val join = offer.copy(action = GroupSignal.Action.JOIN, title = "")
        val ephemeral = PublicKeyCryptography.generateAgreementKeyPair()
        val shared = PublicKeyCryptography.x25519SharedSecret(ephemeral.privateKey, owner)
        val linkKey = PublicKeyCryptography.hkdfSha256(shared, owner, LINK_JOIN_INFO)
        return try {
            val routeData = route.encodeToByteArray()
            val proof = PublicKeyCryptography.hmacSha256(
                channel.sendingKey,
                LINK_PROOF_DOMAIN + routeData + ephemeral.publicKey,
            ).copyOf(16)
            val plaintext = key.publicKey + join.encode() + proof
            val sealed = PublicKeyCryptography.sealSymmetric(plaintext, linkKey, additionalData = routeData)
            (ephemeral.publicKey + sealed).web64()
        } finally {
            ephemeral.privateKey.fill(0)
            shared.fill(0)
            linkKey.fill(0)
        }
    }

    fun claimant(box: String, key: AgreementKeyPair, now: Long): ByteArray {
        require(key.publicKey.contentEquals(owner) && offer.generation > now - 86_400_000)
        // The JOIN echoes this owner-minted offer's sentAt; judge it against the owner's own
        // generation clock so a wall-clock rollback cannot strand an outstanding link (#85 C0136).
        val joinClock = maxOf(now, offer.generation) / 1000
        // Rolling-upgrade compatibility: accept legacy 151-char v1 boxes from un-updated clients
        // while always emitting the 215-char ephemeral + HMAC possession-proof box on send.
        if (box.length == 151) {
            val raw = Base64.getUrlDecoder().decode(box)
            require(raw.size == 113 && raw.web64() == box)
            val peer = raw.copyOfRange(0, 32)
            require(!peer.contentEquals(owner) && peer.any { it != 0.toByte() })
            val bytes = PeerChannel(key, peer).decrypt(raw.copyOfRange(32, raw.size).web64())
            val join = GroupSignal.decode(bytes, joinClock)
            require(join == offer.copy(action = GroupSignal.Action.JOIN, title = ""))
            return peer
        }
        require(box.length == 215)
        val raw = Base64.getUrlDecoder().decode(box)
        require(raw.size == 161 && raw.web64() == box)
        val ephemeralPub = raw.copyOfRange(0, 32)
        val shared = PublicKeyCryptography.x25519SharedSecret(key.privateKey, ephemeralPub)
        val linkKey = PublicKeyCryptography.hkdfSha256(shared, owner, LINK_JOIN_INFO)
        return try {
            val routeData = route.encodeToByteArray()
            val plain = PublicKeyCryptography.openSymmetric(
                raw.copyOfRange(32, raw.size),
                linkKey,
                additionalData = routeData,
            )
            require(plain.size == 101)
            val peer = plain.copyOfRange(0, 32)
            require(!peer.contentEquals(owner) && peer.any { it != 0.toByte() })
            val join = GroupSignal.decode(plain.copyOfRange(32, 85), joinClock)
            require(join == offer.copy(action = GroupSignal.Action.JOIN, title = ""))
            val channel = PeerChannel(key, peer)
            val expectedProof = PublicKeyCryptography.hmacSha256(
                channel.receivingKey,
                LINK_PROOF_DOMAIN + routeData + ephemeralPub,
            ).copyOf(16)
            require(MessageDigest.isEqual(plain.copyOfRange(85, 101), expectedProof))
            peer
        } finally {
            shared.fill(0)
            linkKey.fill(0)
        }
    }

    fun membership(peer: ByteArray, owned: Boolean) = PhoneMembership(
        offer.group, offer.title, peer.web64(), owned, offer.generation,
        if (owned) PhoneMembership.State.INVITED else PhoneMembership.State.JOINING, viaLink = true,
    )

    companion object {
        internal const val MAX_RAW_LINK_BYTES = 194
        internal const val MAX_LINK_TOKEN_CHARS = 259
        private const val LANDING = "https://flashpaper-app.web.app/join/"
        const val WEB = LANDING + "#"
        const val APP = "com.joeblau.flashpaper.join://group/#"
        private val LINK_JOIN_INFO = "flashpaper/link-join/v1".encodeToByteArray()
        private val LINK_PROOF_DOMAIN = "flashpaper/link-proof/v1".encodeToByteArray()

        // Never persist or trust the public preview labels when opening an invite.
        fun canonicalUrl(text: String): String? {
            if (text.length > 1024) return null
            val token = text.substringAfter('#', "")
            if (token.length !in 115..MAX_LINK_TOKEN_CHARS) return null
            val path = text.substringBefore('#').substringBefore('?')
            if (path != LANDING && path != LANDING + "invite" && !text.startsWith(APP)) return null
            return WEB + token
        }

        /**
         * [ownerMinted] is only for links this phone created and stored itself. Their generation came
         * from this phone's monotonic counter, so a wall clock rolled back by more than the allowed skew
         * must not make them look like future-dated forgeries (#85 C0136). Expiry still uses [now].
         */
        fun parse(text: String, now: Long = System.currentTimeMillis(), ownerMinted: Boolean = false): PhoneGroupLink {
            val token = requireNotNull(canonicalUrl(text)).removePrefix(WEB)
            val raw = Base64.getUrlDecoder().decode(token)
            require(raw.size in 86..MAX_RAW_LINK_BYTES && raw.web64() == token)
            val body = raw.copyOfRange(32, raw.size)
            val clock = if (ownerMinted) maxOf(now / 1000, java.nio.ByteBuffer.wrap(body, 5, 8).long) else now / 1000
            val signal = GroupSignal.decode(body, clock)
            require(signal.generation > now - 86_400_000)
            val link = PhoneGroupLink(raw.copyOfRange(0, 32), signal)
            // The route is a digest of the exact bytes. A pre-#85 title that only decodes after
            // normalization would route elsewhere, so such a link is rejected explicitly (#85 C0140).
            require(link.bytes.contentEquals(raw))
            return link
        }
    }
}
