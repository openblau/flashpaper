package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.model.PhoneMembership
import java.security.MessageDigest
import java.util.Base64

/** Same wire format as PhoneGroupLink.swift. The ID stays in the URL fragment
 * and in the encrypted request. A route digest alone cannot redeem a link. */
internal class PhoneGroupLink(val owner: ByteArray, val offer: GroupSignal) {
    init {
        require(owner.size == 32 && offer.action == GroupSignal.Action.INVITE)
        require(offer.generation / 1000 == offer.sentAt)
        require(offer.title == FlashPreview.from(offer.title, 1).sender)
    }

    private val bytes = owner + offer.encode()
    val url = WEB + bytes.web64()
    val route = MessageDigest.getInstance("SHA-256").digest(bytes).web64()

    fun request(key: AgreementKeyPair): String {
        val join = offer.copy(action = GroupSignal.Action.JOIN, title = "")
        val sealed = PeerChannel(key, owner).sealBytes(join.encode())
        return (key.publicKey + Base64.getUrlDecoder().decode(sealed)).web64()
    }

    fun claimant(box: String, key: AgreementKeyPair, now: Long): ByteArray {
        require(key.publicKey.contentEquals(owner) && box.length == 151 && offer.generation > now - 86_400_000)
        val raw = Base64.getUrlDecoder().decode(box)
        require(raw.web64() == box)
        val peer = raw.copyOfRange(0, 32)
        val bytes = PeerChannel(key, peer).decrypt(raw.copyOfRange(32, raw.size).web64())
        val join = GroupSignal.decode(bytes, now / 1000)
        require(join == offer.copy(action = GroupSignal.Action.JOIN, title = ""))
        return peer
    }

    fun membership(peer: ByteArray, owned: Boolean) = PhoneMembership(
        offer.group, offer.title, peer.web64(), owned, offer.generation,
        if (owned) PhoneMembership.State.INVITED else PhoneMembership.State.JOINING, viaLink = true,
    )

    companion object {
        const val WEB = "https://flashpaper-app.web.app/join/#"
        const val APP = "com.joeblau.flashpaper.join://group/#"

        fun parse(text: String, now: Long = System.currentTimeMillis()): PhoneGroupLink {
            require(text.length <= 320)
            val token = text.removePrefix(listOf(WEB, APP).first { text.startsWith(it) })
            val raw = Base64.getUrlDecoder().decode(token)
            require(raw.size > 85 && raw.web64() == token)
            val signal = GroupSignal.decode(raw.copyOfRange(32, raw.size), now / 1000)
            require(signal.generation > now - 86_400_000)
            return PhoneGroupLink(raw.copyOfRange(0, 32), signal)
        }
    }
}
