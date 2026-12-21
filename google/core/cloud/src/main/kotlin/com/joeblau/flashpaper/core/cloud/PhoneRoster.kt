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

internal data class PeerProfile(val name: String?, val jpeg: ByteArray?, val sent: Long)

internal fun decodePeerProfile(payload: ByteArray, sent: Long): PeerProfile? {
    if (payload.isEmpty()) return null
    val length = payload[0].toInt() and 0xFF
    if (length !in 0..109 || payload.size !in 1 + length..1 + length + 32_768) return null
    val name = runCatching { payload.decodeToString(1, 1 + length, throwOnInvalidSequence = true) }.getOrNull() ?: return null
    val usable = FlashPreview.from(name, 1).sender.senderDisplayName()
    val rawPhoto = payload.copyOfRange(1 + length, payload.size)
    // Reject trailing non-JPEG garbage while permitting photo-only profiles (length == 0 + valid JPEG) (F076, F168).
    val jpeg = if (rawPhoto.isEmpty()) null else rawPhoto.takeIf { it.validatedJPEG() != null } ?: return null
    if (usable == null && jpeg == null) return null
    return PeerProfile(usable, jpeg, sent)
}

internal fun encodePhoneRoster(snapshot: PhoneRoster): ByteArray? {
    if (snapshot.people.isEmpty()) return null
    val capped = snapshot.people.take(1024)
    val names = capped.map {
        FlashPreview.from(it.displayName.senderDisplayName(), 1).sender.encodeToByteArray()
    }
    var remaining = PHONE_ROSTER_MAX_PAYLOAD_BYTES - 3 - names.sumOf { it.size + 3 }
    if (remaining < 0) return null
    val output = ByteBuffer.allocate(PHONE_ROSTER_MAX_PAYLOAD_BYTES)
    output.put(if (snapshot.showMembers) 1 else 0).putShort(capped.size.toShort())
    var writtenCount = 0
    for ((person, name) in capped.zip(names)) {
        output.put(name.size.toByte()).put(name)
        val decoded = person.avatarUrl?.takeIf { it.startsWith("data:image/jpeg;base64,") }
            ?.let { runCatching { Base64.getDecoder().decode(it.removePrefix("data:image/jpeg;base64,")) }.getOrNull() }
        val photo = decoded?.takeIf { it.validatedJPEG() != null && it.size <= minOf(remaining, 32_768) } ?: byteArrayOf()
        output.putShort(photo.size.toShort()).put(photo)
        remaining -= photo.size
        writtenCount += 1
    }
    // Guarantee the 2-byte count header always equals the exact number of serialized entries (F168).
    output.putShort(1, writtenCount.toShort())
    return ByteArray(output.position()).also { output.flip(); output.get(it) }
}

private fun ByteArray.validatedJPEG(): String? {
    if (isEmpty() || size > 32_768) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(this, 0, size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..512 || bounds.outHeight !in 1..512) return null
    return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(this)
}

private fun ByteArray.asThumbnail(): String? = validatedJPEG()
