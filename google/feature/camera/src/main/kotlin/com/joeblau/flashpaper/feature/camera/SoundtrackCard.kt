package com.joeblau.flashpaper.feature.camera

import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.joeblau.flashpaper.core.camera.VideoSoundtrack
import com.joeblau.flashpaper.core.music.MusicTimeFormatter

@Composable
internal fun SoundtrackCard(
    file: VideoSoundtrack,
    onCue: (Long) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var player by remember(file.uri) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(file.uri) {
        val preview = MediaPlayer()
        failed = false
        preview.setOnPreparedListener { player = it }
        preview.setOnCompletionListener { playing = false }
        preview.setOnErrorListener { _, _, _ ->
            player = null
            playing = false
            failed = true
            true
        }
        runCatching {
            preview.setDataSource(context, file.uri)
            preview.prepareAsync()
        }.onFailure { failed = true }
        onPauseOrDispose {
            preview.release()
            player = null
            playing = false
        }
    }

    Column(
        modifier = modifier
            .background(Brush.linearGradient(listOf(Color(0xFF713663), Color(0xFF363564))), RoundedCornerShape(26.dp))
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GraphicEq, null, tint = Color.White)
            Text("Audio in next video", Modifier.weight(1f).padding(start = 8.dp),
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            IconButton(onClick = onRemove) {
                Icon(Icons.Rounded.Close, "Remove audio file", tint = Color.White)
            }
        }
        Column {
            Text(
                text = file.displayName ?: "Audio file",
                color = Color.White,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (failed) "Can’t preview this file." else "Mix with microphone",
                color = Color.White.copy(alpha = 0.85f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(enabled = player != null, onClick = {
                player?.let {
                    if (playing) it.pause() else {
                        it.seekTo(file.startMs, MediaPlayer.SEEK_CLOSEST)
                        it.start()
                    }
                    playing = !playing
                }
            }) {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    if (playing) "Pause preview" else "Preview audio", tint = Color.White)
            }
            Text(MusicTimeFormatter.formatMinuteSecond(file.startMs), color = Color.White, fontSize = 13.sp)
            Slider(
                value = file.startMs.toFloat(),
                valueRange = 0f..(file.durationMs - 1).coerceAtLeast(1).toFloat(),
                onValueChange = {
                    if (playing) player?.pause()
                    playing = false
                    onCue(it.toLong())
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Audio start time" },
            )
            Text(MusicTimeFormatter.formatMinuteSecond(file.durationMs), color = Color.White, fontSize = 13.sp)
        }
    }
}
