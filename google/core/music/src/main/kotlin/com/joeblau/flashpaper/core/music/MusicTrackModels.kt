package com.joeblau.flashpaper.core.music

import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.MusicTrack
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import java.net.URI
import kotlin.math.floor

/**
 * Shared constants and provider display metadata mirroring Apple's MusicProvider.swift,
 * with native YouTube Music replacing Apple Music on Android.
 */
object MusicProviderMeta {
    const val YOUTUBE_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"
    const val SPOTIFY_PACKAGE = "com.spotify.music"
    const val REWIND_STEP_MS = 5_000L
    const val MAX_TIMELINE_DURATION_MS = 86_400_000L
    const val MAX_ARTWORK_BYTES = 4_000_000

    fun title(provider: MusicProviderType): String = when (provider) {
        MusicProviderType.AUTOMATIC -> "Automatic"
        MusicProviderType.YOUTUBE_MUSIC -> "YouTube Music"
        MusicProviderType.SPOTIFY -> "Spotify"
    }
}

/**
 * Canonical Spotify track identifier.
 * Only canonical track IDs go into a tap; Flashpaper never launches arbitrary incoming URLs.
 * Exact 1:1 parity with SpotifyTrackID in apple/Flashpaper/Types/World/Models/MusicProvider.swift.
 */
@JvmInline
value class SpotifyTrackId private constructor(val value: String) {
    val uri: String get() = "spotify:track:$value"
    val url: String get() = "https://open.spotify.com/track/$value"

    companion object {
        private const val PREFIX = "spotify:track:"
        private const val REQUIRED_LENGTH = 22

        fun fromRaw(raw: String?): SpotifyTrackId? {
            if (raw == null) return null
            val bytes = raw.toByteArray(Charsets.UTF_8)
            if (bytes.size != REQUIRED_LENGTH) return null
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val valid = (c in 48..57) || (c in 65..90) || (c in 97..122)
                if (!valid) return null
            }
            return SpotifyTrackId(raw)
        }

        fun fromLink(link: String?): SpotifyTrackId? {
            val text = link?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith(PREFIX)) {
                return fromRaw(text.removePrefix(PREFIX))
            }
            val uri = parseStrictHttpsUri(text) ?: return null
            if (!uri.host.equals("open.spotify.com", ignoreCase = true)) return null
            val rawPath = uri.rawPath ?: return null
            val parts = rawPath.split('/').filter { it.isNotEmpty() }.toMutableList()
            if (parts.firstOrNull()?.startsWith("intl-") == true) {
                parts.removeAt(0)
            }
            if (parts.size != 2 || parts[0] != "track") return null
            return fromRaw(parts[1])
        }
    }
}

/**
 * Canonical YouTube Music / YouTube video track identifier (11-character base64url ID).
 * Supports music.youtube.com/watch?v=..., youtube.com/watch?v=..., www.youtube.com/watch?v=...,
 * m.youtube.com/watch?v=..., youtu.be/..., and canonical ytmusic:track:... URIs.
 */
@JvmInline
value class YouTubeMusicTrackId private constructor(val value: String) {
    val uri: String get() = "ytmusic:track:$value"
    val url: String get() = "https://music.youtube.com/watch?v=$value"
    val youtubeWatchUrl: String get() = "https://www.youtube.com/watch?v=$value"

    companion object {
        private const val YTMUSIC_PREFIX = "ytmusic:track:"
        private const val YOUTUBE_PREFIX = "youtube:video:"
        private const val REQUIRED_LENGTH = 11
        private val YOUTUBE_HOSTS = setOf(
            "music.youtube.com",
            "youtube.com",
            "www.youtube.com",
            "m.youtube.com",
        )

        fun fromRaw(raw: String?): YouTubeMusicTrackId? {
            if (raw == null) return null
            val bytes = raw.toByteArray(Charsets.UTF_8)
            if (bytes.size != REQUIRED_LENGTH) return null
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val valid = (c in 48..57) || (c in 65..90) || (c in 97..122) || c == 45 || c == 95
                if (!valid) return null
            }
            return YouTubeMusicTrackId(raw)
        }

        fun fromLink(link: String?): YouTubeMusicTrackId? {
            val text = link?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith(YTMUSIC_PREFIX)) {
                return fromRaw(text.removePrefix(YTMUSIC_PREFIX))
            }
            if (text.startsWith(YOUTUBE_PREFIX)) {
                return fromRaw(text.removePrefix(YOUTUBE_PREFIX))
            }
            val uri = parseStrictHttpsUri(text) ?: return null
            val host = uri.host?.lowercase() ?: return null
            val rawPath = uri.rawPath.orEmpty()
            val segments = rawPath.split('/').filter { it.isNotEmpty() }

            if (host == "youtu.be") {
                if (segments.size != 1) return null
                return fromRaw(segments[0])
            }

            if (host in YOUTUBE_HOSTS) {
                if (segments.size != 1 || segments[0] != "watch") return null
                val queryPairs = MusicUrlSecurity.parseRawQuery(uri.rawQuery)
                val vValues = queryPairs.filter { it.first == "v" }.map { it.second }
                if (vValues.size != 1) return null
                return fromRaw(vValues.first())
            }

            return null
        }
    }
}

/**
 * Immutable Spotify track snapshot matching SpotifyTrack in MusicProvider.swift.
 * The artwork URL is for local preview only; recipients receive canonical track links.
 */
data class SpotifyTrack(
    val id: SpotifyTrackId,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
) {
    fun toMusicTrack(
        positionMs: Long = 0L,
    ): MusicTrack {
        val safeDurationMs = durationMs?.coerceAtLeast(0L) ?: 0L
        return MusicTrack(
            title = title,
            artist = artist.orEmpty(),
            album = album,
            artworkUrl = artworkUrl?.takeIf(MusicUrlSecurity::isAllowedSpotifyArtworkUrl),
            externalUrl = id.url,
            provider = MusicProviderType.SPOTIFY,
            durationMs = safeDurationMs,
            positionMs = if (safeDurationMs > 0L) {
                positionMs.coerceIn(0L, safeDurationMs)
            } else {
                positionMs.coerceAtLeast(0L)
            },
        )
    }
}

/**
 * Cross-platform playback song model rendered in CurrentSongBanner (mirroring PlaybackSong
 * in CurrentSongView.swift).
 * Enforces the strict security invariant: ONLY canonical Spotify / YouTube Music URLs or
 * properly percent-encoded YouTube Music search URLs are ever constructed.
 */
data class PlaybackSong(
    val title: String,
    val artist: String? = null,
    val spotifyId: SpotifyTrackId? = null,
    val youtubeMusicId: YouTubeMusicTrackId? = null,
    val appleCatalogId: Long? = null,
    val artworkUrl: String? = null,
) {
    val provider: MusicProviderType
        get() = if (spotifyId != null) MusicProviderType.SPOTIFY else MusicProviderType.YOUTUBE_MUSIC

    val isSpotify: Boolean
        get() = spotifyId != null

    val musicUrl: String
        get() = when {
            spotifyId != null -> spotifyId.url
            youtubeMusicId != null -> youtubeMusicId.url
            else -> buildYouTubeMusicSearchUrl(title = title, artist = artist)
        }

    val accessibilityLabel: String
        get() = listOfNotNull(title, artist).joinToString(", ")

    val accessibilityHint: String
        get() = when {
            spotifyId != null -> "Opens the song in Spotify"
            youtubeMusicId != null -> "Opens the song in YouTube Music"
            else -> "Searches YouTube Music"
        }

    companion object {
        fun parse(
            title: String?,
            artist: String? = null,
            songIdOrUrl: String? = null,
            artworkUrl: String? = null,
        ): PlaybackSong? {
            val cleanTitle = title?.trim().orEmpty()
            if (cleanTitle.isEmpty()) return null

            val cleanSongRef = songIdOrUrl?.trim()?.takeIf { it.isNotEmpty() }
            val parsedSpotify = SpotifyTrackId.fromLink(cleanSongRef)
            if (cleanSongRef?.startsWith("spotify:") == true && parsedSpotify == null) {
                return null
            }

            val parsedYouTube = YouTubeMusicTrackId.fromLink(cleanSongRef)
            if (cleanSongRef?.startsWith("ytmusic:") == true && parsedYouTube == null) {
                return null
            }

            val cleanArtist = artist?.trim()?.takeIf { it.isNotEmpty() }
            val numericAppleId = cleanSongRef?.toLongOrNull()?.takeIf { it > 0L }
            val safeArtwork = artworkUrl?.trim()?.takeIf {
                if (parsedSpotify != null) {
                    MusicUrlSecurity.isAllowedSpotifyArtworkUrl(it)
                } else {
                    MusicUrlSecurity.isAllowedYouTubeArtworkUrl(it)
                }
            }

            return PlaybackSong(
                title = cleanTitle,
                artist = cleanArtist,
                spotifyId = parsedSpotify,
                youtubeMusicId = parsedYouTube,
                appleCatalogId = numericAppleId,
                artworkUrl = safeArtwork,
            )
        }

        fun fromMetadata(metadata: PlaybackMetadata?): PlaybackSong? {
            if (metadata == null || !metadata.hasMusic) return null
            return parse(
                title = metadata.musicTitle,
                artist = metadata.musicArtist,
                songIdOrUrl = metadata.musicUrl,
                artworkUrl = metadata.musicArtworkUrl,
            )
        }

        fun fromMusicTrack(track: MusicTrack?): PlaybackSong? {
            if (track == null) return null
            return parse(
                title = track.title,
                artist = track.artist,
                songIdOrUrl = track.externalUrl,
                artworkUrl = track.artworkUrl,
            )
        }

        fun buildYouTubeMusicSearchUrl(title: String, artist: String?): String {
            val query = listOfNotNull(
                title.trim().takeIf { it.isNotEmpty() },
                artist?.trim()?.takeIf { it.isNotEmpty() },
            ).joinToString(" ")
            val encoded = MusicUrlSecurity.percentEncodeQueryValue(query)
            return "https://music.youtube.com/search?q=$encoded"
        }
    }
}

/**
 * Pure JVM URL security & percent-encoding helpers so validation runs identically in
 * Android runtime and JVM unit tests (without depending on android.net.Uri).
 */
object MusicUrlSecurity {
    private val YOUTUBE_ARTWORK_HOSTS = setOf(
        "i.ytimg.com",
        "i1.ytimg.com",
        "i2.ytimg.com",
        "i3.ytimg.com",
        "i4.ytimg.com",
        "img.youtube.com",
        "lh3.googleusercontent.com",
        "yt3.ggpht.com",
    )

    fun isAllowedSpotifyArtworkUrl(url: String?): Boolean {
        val uri = parseStrictHttpsUri(url ?: return false) ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host.endsWith(".scdn.co") || host.endsWith(".spotifycdn.com")
    }

    fun isAllowedYouTubeArtworkUrl(url: String?): Boolean {
        val uri = parseStrictHttpsUri(url ?: return false) ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host in YOUTUBE_ARTWORK_HOSTS || NUMBERED_YOUTUBE_ARTWORK_HOST.matches(host)
    }

    fun isAllowedArtworkUrl(url: String?): Boolean =
        isAllowedSpotifyArtworkUrl(url) || isAllowedYouTubeArtworkUrl(url)

    fun isAllowedYouTubeDestinationUrl(url: String?): Boolean {
        val text = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val uri = parseStrictHttpsUri(text) ?: return false
        if (uri.rawFragment != null) return false
        if (YouTubeMusicTrackId.fromLink(text) != null) return true
        if (!uri.host.equals("music.youtube.com", ignoreCase = true)) return false
        when (uri.rawPath.orEmpty()) {
            "", "/" -> return uri.rawQuery == null
            "/search" -> {
                val query = parseRawQuery(uri.rawQuery)
                return query.size == 1 && query[0].first == "q" && query[0].second.isNotBlank()
            }
        }
        return false
    }

    fun isAllowedYouTubeMusicDestinationUrl(url: String?): Boolean {
        val uri = parseStrictHttpsUri(url ?: return false) ?: return false
        if (!uri.host.equals("music.youtube.com", ignoreCase = true)) return false
        return when (uri.rawPath.orEmpty()) {
            "", "/" -> uri.rawQuery.isNullOrEmpty() && uri.rawFragment.isNullOrEmpty()
            "/watch" -> YouTubeMusicTrackId.fromLink(url) != null
            "/search" -> {
                val queries = MusicUrlSecurity.parseRawQuery(uri.rawQuery)
                    .filter { it.first == "q" }
                    .map { it.second }
                queries.size == 1 && queries.first().isNotBlank()
            }
            else -> false
        }
    }

    /**
     * RFC 3986 percent-encoding of query values (spaces become %20, '+' becomes %2B).
     */
    fun percentEncodeQueryValue(raw: String): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            if (unreserved) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[c ushr 4])
                out.append(HEX_DIGITS[c and 0x0F])
            }
        }
        return out.toString()
    }

    fun percentDecode(raw: String): String {
        val out = java.io.ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < raw.length) {
                val hi = hexDigitValue(raw[i + 1])
                val lo = hexDigitValue(raw[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(utf8)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun parseRawQuery(rawQuery: String?): List<Pair<String, String>> {
        if (rawQuery.isNullOrEmpty()) return emptyList()
        return rawQuery.split('&').mapNotNull { entry ->
            if (entry.isEmpty()) return@mapNotNull null
            val idx = entry.indexOf('=')
            if (idx < 0) {
                percentDecode(entry) to ""
            } else {
                percentDecode(entry.substring(0, idx)) to percentDecode(entry.substring(idx + 1))
            }
        }
    }

    private val NUMBERED_YOUTUBE_ARTWORK_HOST = Regex(
        "(?:i[0-9]*\\.ytimg\\.com|lh[0-9]+\\.googleusercontent\\.com|yt[0-9]+\\.ggpht\\.com)",
    )

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    private fun hexDigitValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}

internal fun parseStrictHttpsUri(raw: String): URI? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val uri = try {
        URI(trimmed)
    } catch (_: Throwable) {
        return null
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) return null
    if (uri.rawUserInfo != null) return null
    if (uri.port != -1) return null
    if (uri.host.isNullOrBlank()) return null
    return uri
}

/**
 * Formats millisecond song positions into m:ss flooring fractional seconds,
 * matching Apple's Duration.seconds(time.rounded(.down)).formatted(.time(pattern: .minuteSecond)).
 */
object MusicTimeFormatter {
    fun formatMinuteSecond(milliseconds: Long): String {
        val safeSeconds = floor(milliseconds.coerceAtLeast(0L) / 1000.0).toLong()
        val minutes = safeSeconds / 60L
        val seconds = safeSeconds % 60L
        return "$minutes:${seconds.toString().padStart(2, '0')}"
    }
}
