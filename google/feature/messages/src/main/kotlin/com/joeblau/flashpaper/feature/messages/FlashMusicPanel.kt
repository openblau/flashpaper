package com.joeblau.flashpaper.feature.messages

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.editor.CameraInputPanelContainer
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.music.FlashpaperMusicNotificationListenerService
import com.joeblau.flashpaper.core.music.MusicProviderMeta
import com.joeblau.flashpaper.core.music.MusicUrlSecurity
import com.joeblau.flashpaper.core.music.YouTubeMusicController
import com.joeblau.flashpaper.core.music.rememberMusicArtworkImageLoader

/**
 * Now-playing track candidate discovered from Android MediaSession (YouTube Music or any other
 * active media player except Spotify) without requiring any account login or OAuth flow.
 */
@Immutable
data class FlashMusicCandidate(
    val title: String,
    val artist: String? = null,
    val artworkBitmap: Bitmap? = null,
    val artworkUrl: String? = null,
    val provider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC,
) {
    val formattedLabel: String
        get() = FlashSongPlacement.formatCandidateSong(title, artist).orEmpty()
}

/**
 * Pure UI state for [FlashMusicPanel] mirroring `apple/FlashpaperMessages/FlashMusicPanel.swift`.
 *
 * Explicit opt-in invariant:
 * - A track is attached ONLY when the user explicitly taps `"Add Song Info"`.
 * - Once attached (`selectedSong != null`), the attached label remains completely stable even if
 *   background playback switches tracks or stops.
 */
@Immutable
data class FlashMusicPanelUiState(
    val selectedSong: String? = null,
    val hasMusicAccess: Boolean = false,
    val candidate: FlashMusicCandidate? = null,
) {
    val headlineText: String
        get() = when {
            !selectedSong.isNullOrBlank() -> selectedSong
            !hasMusicAccess -> "Now Playing"
            candidate != null -> candidate.title
            else -> "Now Playing"
        }

    val detailText: String?
        get() = when {
            !selectedSong.isNullOrBlank() -> "Title and artist will appear on your flash."
            !hasMusicAccess -> "Show what’s playing and choose whether to include the title and artist."
            candidate != null -> candidate.artist
            else -> "Play a song in YouTube Music, then refresh."
        }

    val actionButtonTitle: String
        get() = when {
            !selectedSong.isNullOrBlank() -> "Remove Song"
            !hasMusicAccess -> "Allow Music Access"
            candidate != null -> "Add Song Info"
            else -> "Refresh"
        }

    val showCandidateArtwork: Boolean
        get() = selectedSong.isNullOrBlank() && hasMusicAccess && candidate != null
}

/**
 * Zero-auth Android MediaSession reader inspecting active YouTube Music or generic music
 * playback sessions when Notification Listener access has been granted.
 *
 * Spotify sessions (including Spotify Lite) are never offered (audit C0450). A MediaSession carries no signal for
 * Spotify's private-listening mode, so the panel cannot tell whether the user hid the track.
 * Like `apple/FlashpaperMessages/FlashMusicPanel.swift`, which reads only the system player,
 * the Messages panel leaves Spotify to the main app, whose Web API checks honor private sessions.
 */
object FlashMusicNowPlayingReader {
    /** Packages whose MediaSession metadata the Messages music panel must never surface. */
    internal val excludedPackages: Set<String> = setOf(
        MusicProviderMeta.SPOTIFY_PACKAGE,
        MusicProviderMeta.SPOTIFY_LITE_PACKAGE,
    )

    internal fun isExcluded(controller: MediaController): Boolean =
        controller.packageName in excludedPackages

    fun hasAccess(context: Context): Boolean =
        YouTubeMusicController.hasNotificationListenerAccess(context)

    fun readNowPlaying(context: Context): FlashMusicCandidate? {
        if (!hasAccess(context)) return null
        val manager = context.applicationContext.getSystemService(MediaSessionManager::class.java)
            ?: return null
        val listenerComponent = FlashpaperMusicNotificationListenerService.componentName(context)
        val controllers = try {
            manager.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            return null
        } catch (_: RuntimeException) {
            return null
        }

        return candidateFrom(controllers)
    }

    internal fun candidateFrom(controllers: List<MediaController>): FlashMusicCandidate? {
        val chosen = selectPreferredController(controllers) ?: return null
        if (isExcluded(chosen)) return null
        val metadata = chosen.metadata ?: return null
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
        val artworkBitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val artworkUrl = listOf(
            metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
            metadata.getString(MediaMetadata.METADATA_KEY_ART_URI),
            metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
        ).firstOrNull { MusicUrlSecurity.isAllowedArtworkUrl(it) }

        return FlashMusicCandidate(
            title = title,
            artist = artist,
            artworkBitmap = artworkBitmap,
            artworkUrl = artworkUrl,
            provider = MusicProviderType.YOUTUBE_MUSIC,
        )
    }

    internal fun selectPreferredController(controllers: List<MediaController>): MediaController? {
        val candidates = controllers.filter { controller ->
            if (isExcluded(controller)) return@filter false
            val metadata = controller.metadata
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            title != null
        }
        val playing = candidates.filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val pool = playing.ifEmpty { candidates }
        return pool.firstOrNull { it.packageName == MusicProviderMeta.YOUTUBE_MUSIC_PACKAGE }
            ?: pool.firstOrNull()
    }
}

/**
 * Exact 1:1 Jetpack Compose port of `apple/FlashpaperMessages/FlashMusicPanel.swift`.
 *
 * Hosted inside [CameraInputPanelContainer] so switching across Text IME, Draw, and Music
 * keeps an identical keyboard-height silhouette with zero vertical jump.
 */
@Composable
fun FlashMusicPanel(
    state: FlashMusicPanelUiState,
    panelHeightDp: Float,
    onSelectSong: (String?) -> Unit,
    onRequestMusicAccess: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
) {
    CameraInputPanelContainer(
        panelHeightDp = panelHeightDp,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // 64dp rounded square artwork or red music note icon
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = if (state.showCandidateArtwork) state.candidate?.artworkBitmap else null
                val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
                val artworkUrl = if (state.showCandidateArtwork) state.candidate?.artworkUrl else null
                when {
                    imageBitmap != null -> {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    !artworkUrl.isNullOrBlank() -> {
                        AsyncImage(
                            model = artworkUrl,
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
                            tint = FlashpaperColors.MusicActiveRed,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = state.headlineText,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            val detail = state.detailText
            if (!detail.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = detail,
                    color = Color(0xFFEBEBF5).copy(alpha = 0.68f),
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            val buttonTitle = state.actionButtonTitle
            Button(
                onClick = {
                    haptics?.play(HapticCue.TAP)
                    when {
                        !state.selectedSong.isNullOrBlank() -> onSelectSong(null)
                        !state.hasMusicAccess -> onRequestMusicAccess()
                        state.candidate != null -> onSelectSong(state.candidate.formattedLabel)
                        else -> onRefresh()
                    }
                },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlashpaperColors.MusicActiveRed,
                    contentColor = Color.White,
                ),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .semantics { contentDescription = buttonTitle },
            ) {
                Text(
                    text = buttonTitle,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}
