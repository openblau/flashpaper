package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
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
