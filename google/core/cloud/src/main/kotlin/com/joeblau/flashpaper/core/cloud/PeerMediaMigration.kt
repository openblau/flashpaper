package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.PhoneMembership
import java.io.File
import java.util.UUID

internal fun migrateQueuedMedia(source: File, target: File, oldChannel: PeerChannel, newChannel: PeerChannel): Int {
    if (!source.isDirectory || source == target) return 0
    var migrated = 0
    for (item in source.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }) {
        val destination = File(target, item.name)
        if (destination.exists()) {
            item.deleteRecursively()
            continue
        }
        val temp = File(target, ".migration-" + UUID.randomUUID())
        var complete = false
        try {
            check(temp.mkdirs())
            for (chunk in item.listFiles().orEmpty().sortedBy { it.name.toLongOrNull() ?: Long.MAX_VALUE }) {
                if (!chunk.isFile || chunk.name.toLongOrNull() == null) continue
                val plain = PublicKeyCryptography.openSymmetric(chunk.readBytes(), oldChannel.mediaSend)
                MediaFrame.decode(plain)
                File(temp, chunk.name).writeBytes(PublicKeyCryptography.sealSymmetric(plain, newChannel.mediaSend))
            }
            check(target.mkdirs() || target.isDirectory)
            check(temp.renameTo(destination))
            complete = true
            migrated++
        } finally {
            temp.deleteRecursively()
            if (complete) item.deleteRecursively()
        }
    }
    source.delete()
    return migrated
}


internal fun stageMediaFile(
    file: File,
    root: File,
    type: Int,
    targets: List<PhoneMembership>,
    channels: List<PeerChannel>,
    id: UUID,
    sent: Long,
): Set<String> {
    require(file.isFile && file.length() in 1..MediaFrame.MAX.toLong() && type in 1..4 && targets.size == channels.size)
    val touched = HashSet<String>(targets.size)
    val staged = mutableListOf<Pair<File, File>>()
    try {
        java.io.RandomAccessFile(file, "r").use { input ->
            for ((row, channel) in targets.zip(channels)) {
                touched += channel.incoming
                val directory = File(root, channel.incoming)
                val final = File(directory, id.toString())
                if (final.exists()) continue
                val temp = File(directory, "." + UUID.randomUUID())
                check(temp.mkdirs())
                staged += temp to final
                val size = input.length().toInt()
                for (offset in 0 until size step MediaFrame.CHUNK) {
                    val frame = MediaFrame(type, row.group, row.generation, !row.owned, id, sent, size, offset)
                    val payload = ByteArray(frame.end - offset)
                    input.seek(offset.toLong())
                    input.readFully(payload)
                    val plain = frame.encode(payload)
                    File(temp, offset.toString()).writeBytes(PublicKeyCryptography.sealSymmetric(plain, channel.mediaSend))
                }
            }
        }
        for ((temp, final) in staged) check(temp.renameTo(final))
    } finally {
        staged.forEach { it.first.deleteRecursively() }
    }
    return touched
}
