package com.joeblau.flashpaper.core.camera

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects

/** Local to the camera. The document URI and filename must never go into a message. */
data class VideoSoundtrack(
    val uri: Uri,
    val durationMs: Long,
    val startMs: Long = 0,
    val displayName: String? = null,
) {
    init {
        require(startMs >= 0 && startMs < durationMs)
    }

    companion object {
        private const val GRANT_PREFS_NAME: String = "flashpaper_soundtrack_grants"
        private const val KEY_OWNED_PERSISTED_URIS: String = "owned_persisted_uris"

        private val grantLock = Any()
        private val activeExportCounts = HashMap<String, Int>()
        private val pendingReleaseUris = HashSet<String>()

        /** Only a user-selected audio document, never a streaming provider's track URL. */
        fun open(context: Context, uri: Uri): VideoSoundtrack =
            open(
                context = context,
                uri = uri,
                access = ContentResolverDocumentAccess(context.contentResolver),
                ownershipStore = SharedPreferencesSoundtrackGrantStore(context),
            )

        /**
         * Drops the persisted read grant of a soundtrack the user removed once no active export
         * still references [uri]. Any non-soundtrack persisted grants held by the app are untouched.
         */
        fun releaseAccess(context: Context, uri: Uri) {
            releaseAccess(
                uri = uri,
                access = ContentResolverDocumentAccess(context.contentResolver),
                ownershipStore = SharedPreferencesSoundtrackGrantStore(context),
            )
        }

        /** Marks [uri] as referenced by an in-flight soundtrack video export so replacement does not revoke it mid-export. */
        fun acquireExportUse(uri: Uri) {
            val key = uri.toString()
            synchronized(grantLock) {
                activeExportCounts[key] = (activeExportCounts[key] ?: 0) + 1
            }
        }

        /** Releases an export reference for [uri], revoking any deferred soundtrack-owned grant when the count reaches zero. */
        fun releaseExportUse(context: Context, uri: Uri) {
            releaseExportUse(
                uri = uri,
                access = ContentResolverDocumentAccess(context.contentResolver),
                ownershipStore = SharedPreferencesSoundtrackGrantStore(context),
            )
        }

        internal fun releaseAccess(
            uri: Uri,
            access: SoundtrackDocumentAccess,
            ownershipStore: SoundtrackGrantStore,
        ) {
            val key = uri.toString()
            val shouldReleaseNow = synchronized(grantLock) {
                if ((activeExportCounts[key] ?: 0) > 0) {
                    pendingReleaseUris.add(key)
                    false
                } else {
                    pendingReleaseUris.remove(key)
                    ownershipStore.remove(key)
                    true
                }
            }
            if (shouldReleaseNow) {
                access.release(uri)
            }
        }

        internal fun releaseExportUse(
            uri: Uri,
            access: SoundtrackDocumentAccess,
            ownershipStore: SoundtrackGrantStore,
        ) {
            val key = uri.toString()
            val shouldReleaseDeferred = synchronized(grantLock) {
                val remaining = (activeExportCounts[key] ?: 0) - 1
                if (remaining > 0) {
                    activeExportCounts[key] = remaining
                    false
                } else {
                    activeExportCounts.remove(key)
                    if (pendingReleaseUris.remove(key)) {
                        ownershipStore.remove(key)
                        true
                    } else {
                        false
                    }
                }
            }
            if (shouldReleaseDeferred) {
                access.release(uri)
            }
        }

        internal fun open(
            context: Context,
            uri: Uri,
            access: SoundtrackDocumentAccess,
            ownershipStore: SoundtrackGrantStore = SharedPreferencesSoundtrackGrantStore(context),
        ): VideoSoundtrack {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            val key = uri.toString()
            val alreadyPersisted = uri in access.persisted()
            // A FileProvider URI or a picker result without FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            // has no persistable grant; its transient grant still covers processing.
            val persisted = try {
                access.take(uri)
                true
            } catch (_: SecurityException) {
                false
            }
            val soundtrack = try {
                read(context, uri)
            } catch (error: Throwable) {
                if (persisted && !alreadyPersisted) access.release(uri)
                throw error
            }
            // Only release previously recorded soundtrack-owned persisted URIs once no active export
            // references them — never sweep ContentResolver.persistedUriPermissions globally.
            val staleToRelease = mutableListOf<Uri>()
            synchronized(grantLock) {
                val previouslyOwned = ownershipStore.ownedUris().toList()
                if (persisted) {
                    ownershipStore.add(key)
                    pendingReleaseUris.remove(key)
                }
                for (ownedKey in previouslyOwned) {
                    if (ownedKey == key) continue
                    if ((activeExportCounts[ownedKey] ?: 0) > 0) {
                        pendingReleaseUris.add(ownedKey)
                    } else {
                        pendingReleaseUris.remove(ownedKey)
                        ownershipStore.remove(ownedKey)
                        staleToRelease.add(Uri.parse(ownedKey))
                    }
                }
            }
            for (stale in staleToRelease) {
                access.release(stale)
            }
            return soundtrack
        }

        internal fun resetExportTrackingForTest() {
            synchronized(grantLock) {
                activeExportCounts.clear()
                pendingReleaseUris.clear()
            }
        }

        private fun read(context: Context, uri: Uri): VideoSoundtrack =
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(context, uri)
                require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
                require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes")
                val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                require(duration != null && duration in 1..Int.MAX_VALUE.toLong())
                val name = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
                        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                    }.getOrNull()
                VideoSoundtrack(uri, duration, displayName = name)
            }
    }

    /** Length of song mixed under a movie: from [startMs] for the movie's length, cut at the song's end. */
    internal fun requestedRangeMs(movieDurationMs: Long): Long =
        minOf(durationMs, startMs + movieDurationMs) - startMs

    @OptIn(UnstableApi::class)
    internal fun mixWith(
        camera: EditedMediaItem,
        movieDurationMs: Long,
        gains: FloatArray,
        onFramesProcessed: (frames: Long, sampleRate: Int) -> Unit = { _, _ -> },
    ): Composition {
        require(movieDurationMs > 0)
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(startMs + requestedRangeMs(movieDurationMs))
            .build()
        val source = MediaItem.Builder().setUri(uri).setClippingConfiguration(clip).build()
        val song = EditedMediaItem.Builder(source)
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(SoundtrackGain(gains, onFramesProcessed)), emptyList()))
            .build()
        return Composition.Builder(
            EditedMediaItemSequence.Builder(camera).build(),
            EditedMediaItemSequence.Builder(song).build(),
        ).build()
    }
}

internal interface SoundtrackGrantStore {
    fun ownedUris(): Set<String>
    fun add(uriString: String)
    fun remove(uriString: String)
}

internal class SharedPreferencesSoundtrackGrantStore(context: Context) : SoundtrackGrantStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        "flashpaper_soundtrack_grants",
        Context.MODE_PRIVATE,
    )

    override fun ownedUris(): Set<String> =
        prefs.getStringSet(KEY_OWNED_URIS, emptySet())?.toSet().orEmpty()

    override fun add(uriString: String) {
        val updated = ownedUris() + uriString
        prefs.edit().putStringSet(KEY_OWNED_URIS, updated).apply()
    }

    override fun remove(uriString: String) {
        val current = ownedUris()
        if (uriString !in current) return
        prefs.edit().putStringSet(KEY_OWNED_URIS, current - uriString).apply()
    }

    companion object {
        private const val KEY_OWNED_URIS = "owned_persisted_uris"
    }
}

/** Persistable read grants for picked soundtrack documents. */
internal interface SoundtrackDocumentAccess {
    fun persisted(): List<Uri>

    /** Throws [SecurityException] when [uri] carries no persistable grant. */
    fun take(uri: Uri)

    fun release(uri: Uri)
}

internal class ContentResolverDocumentAccess(private val resolver: ContentResolver) : SoundtrackDocumentAccess {
    override fun persisted(): List<Uri> =
        runCatching { resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri } }
            .getOrDefault(emptyList())

    override fun take(uri: Uri) {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    override fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Nothing was persisted for this URI.
        }
    }
}
