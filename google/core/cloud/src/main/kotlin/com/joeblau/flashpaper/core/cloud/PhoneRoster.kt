package com.joeblau.flashpaper.core.cloud

import android.graphics.BitmapFactory
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.PhoneRoster
import com.joeblau.flashpaper.core.model.senderDisplayName
import java.nio.ByteBuffer
import java.util.Base64

internal const val PHONE_ROSTER_MAX_PAYLOAD_BYTES: Int = 131_072

// FPP1 snapshots contain an owner and accepted members other than the viewer.
// Their positional IDs are only for rendering, never Firebase delivery addresses.
internal fun decodePhoneRoster(payload: ByteArray): PhoneRoster {
    require(payload.size in 6..PHONE_ROSTER_MAX_PAYLOAD_BYTES)
    val input = ByteBuffer.wrap(payload)
    val style = input.get().toInt()
    val count = input.short.toInt()
    require(style in 0..1 && count in 1..1024)
    val people = List(count) { index ->
        val length = input.get().toInt()
        require(length in 0..109)
        val raw = ByteArray(length).also { input.get(it) }.decodeToString(throwOnInvalidSequence = true)
        val name = FlashPreview.from(raw, 1).sender.senderDisplayName()
        val size = input.short.toInt() and 0xffff
        require(size in 0..32_768 && size <= input.remaining())
        val jpeg = ByteArray(size).also { input.get(it) }
        GroupMember(
            uid = "roster." + index.toString().padStart(4, '0'),
            displayName = name ?: if (index == 0) "Group owner" else "Member",
            avatarUrl = jpeg.asThumbnail(),
            isOwner = index == 0,
        )
    }
    require(!input.hasRemaining())
    return PhoneRoster(style == 1, people)
}

private fun ByteArray.asThumbnail(): String? {
    if (isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(this, 0, size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..256 || bounds.outHeight !in 1..256) return null
    return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(this)
}
