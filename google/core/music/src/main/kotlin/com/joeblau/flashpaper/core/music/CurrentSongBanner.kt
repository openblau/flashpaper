package com.joeblau.flashpaper.core.music

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata

/**
 * Placement hints for [CurrentSongBanner] across Playback, Editor, and Messages overlays:
 * - [PLAYBACK_FLOATING]: sleek floating glass pill on the full-screen playback deck
 * - [MESSAGES_PHOTO_TOP]: pinned near the top of photo messages
 * - [MESSAGES_VIDEO_BOTTOM]: centered near the bottom of video messages
 */
enum class SongBannerPlacement {
    PLAYBACK_FLOATING,
    MESSAGES_PHOTO_TOP,
    MESSAGES_VIDEO_BOTTOM,
}

/**
 * Launches the canonical music destination for [song], preferring the native Spotify or
 * YouTube Music app when installed and falling back to the canonical HTTPS web URL.
 * NEVER launches arbitrary unvalidated URLs.
 */
fun launchPlaybackSong(context: Context, song: PlaybackSong): Boolean =
    if (song.isSpotify) {
        SpotifyAuthAndApiClient.openTrackInSpotify(context, song.spotifyId)
    } else {
        YouTubeMusicController.openInYouTubeMusic(context, song.musicUrl)
    }

/**
 * Translucent floating glass song banner mirroring apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Playback/Views/CurrentSongView.swift.
 * Tapping fires [HapticCue.TAP] and opens the canonical track in YouTube Music or Spotify,
 * firing [HapticCue.ERROR] if launching fails.
 */
@Composable
fun CurrentSongBanner(
    song: PlaybackSong,
    modifier: Modifier = Modifier,
    artworkBitmap: Bitmap? = null,
    placement: SongBannerPlacement = SongBannerPlacement.PLAYBACK_FLOATING,
    enabled: Boolean = true,
    haptics: HapticsEngine? = null,
    onOpenSong: ((PlaybackSong) -> Boolean)? = null,
) {
    val context = LocalContext.current
    val outerRadius = 16.dp
    val inset = 6.dp
    val artworkRadius = outerRadius - inset
    val bannerHeight = when (placement) {
        SongBannerPlacement.PLAYBACK_FLOATING -> 52.dp
        SongBannerPlacement.MESSAGES_PHOTO_TOP -> 48.dp
        SongBannerPlacement.MESSAGES_VIDEO_BOTTOM -> 48.dp
    }
    val artworkSize = bannerHeight - (inset * 2)
    val artworkImageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }

    Surface(
        onClick = {
            if (!enabled) return@Surface
            haptics?.play(HapticCue.TAP)
            val launched = onOpenSong?.invoke(song) ?: launchPlaybackSong(context, song)
            if (!launched) {
                haptics?.play(HapticCue.ERROR)
            }
        },
        enabled = enabled,
        shape = RoundedCornerShape(outerRadius),
        color = Color.Black.copy(alpha = 0.36f),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.22f)),
        modifier = modifier
            .height(bannerHeight)
            .widthIn(min = 132.dp, max = 300.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "${song.accessibilityLabel}. ${song.accessibilityHint}"
            },
    ) {
        Row(
            modifier = Modifier.padding(
                start = inset,
                top = inset,
                bottom = inset,
                end = 12.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left square artwork / provider icon
            Box(
                modifier = Modifier
                    .size(artworkSize)
                    .clip(RoundedCornerShape(artworkRadius))
                    .background(
                        if (song.isSpotify) Color.Transparent else Color.Black.copy(alpha = 0.22f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    song.isSpotify -> {
                        ProviderBadgeIcon(
                            provider = MusicProviderType.SPOTIFY,
                            size = artworkSize,
                            cornerRadius = artworkRadius,
                        )
                    }

                    artworkImageBitmap != null -> {
                        Image(
                            bitmap = artworkImageBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    !song.artworkUrl.isNullOrBlank() -> {
                        AsyncImage(
                            model = song.artworkUrl,
                            imageLoader = rememberMusicArtworkImageLoader(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    else -> {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.width(8.dp))

            // Title & optional Artist
            Column(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = song.title,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!song.artist.isNullOrBlank()) {
                    Text(
                        text = song.artist,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(6.dp))

            // Trailing external link arrow
            Icon(
                imageVector = Icons.Rounded.NorthEast,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * Convenience overload rendering [CurrentSongBanner] directly from [PlaybackMetadata].
 * Renders nothing when no valid canonical music metadata is present.
 */
@Composable
fun CurrentSongBanner(
    metadata: PlaybackMetadata?,
    modifier: Modifier = Modifier,
    artworkBitmap: Bitmap? = null,
    placement: SongBannerPlacement = SongBannerPlacement.PLAYBACK_FLOATING,
    enabled: Boolean = true,
    haptics: HapticsEngine? = null,
    onOpenSong: ((PlaybackSong) -> Boolean)? = null,
) {
    val song = remember(metadata) { PlaybackSong.fromMetadata(metadata) } ?: return
    CurrentSongBanner(
        song = song,
        modifier = modifier,
        artworkBitmap = artworkBitmap,
        placement = placement,
        enabled = enabled,
        haptics = haptics,
        onOpenSong = onOpenSong,
    )
}
