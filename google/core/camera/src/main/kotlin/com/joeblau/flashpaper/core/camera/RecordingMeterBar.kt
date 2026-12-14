package com.joeblau.flashpaper.core.camera

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.Constants
import kotlin.math.abs

object RecordingMeterColors {
    val CrimsonBright: Color = FlashpaperColors.RecordCrimson
    val CrimsonPulseDark: Color = Color(red = 0.500f, green = 0.134f, blue = 0.115f, alpha = 1f)
    const val PULSE_DURATION_MS: Int = 1_000
    val DEFAULT_BAR_EXTENSION_HEIGHT: Dp = 12.dp
}

object RecordingMeterMath {
    fun fraction(elapsedMs: Float): Float =
        (elapsedMs / Constants.MAX_VIDEO_DURATION_MS).coerceIn(0f, 1f)
}

/** Read the frame state only during drawing. No camera preview or controls recompose per frame. */
@Composable
fun RecordingMeterBar(
    isRecording: Boolean,
    startedAtMs: Long?,
    modifier: Modifier = Modifier,
    includeStatusBarInset: Boolean = true,
    barExtensionHeight: Dp = RecordingMeterColors.DEFAULT_BAR_EXTENSION_HEIGHT,
    reduceMotion: Boolean = false,
) {
    if (!isRecording || startedAtMs == null) return
    val elapsed = remember(startedAtMs) { mutableFloatStateOf(0f) }
    LaunchedEffect(startedAtMs) {
        // Frame timestamps use uptime. Calibrate once to the controller's elapsed-realtime clock.
        val origin = withFrameNanos { frame ->
            val age = (SystemClock.elapsedRealtimeNanos() - startedAtMs * 1_000_000L).coerceAtLeast(0L)
            elapsed.floatValue = age / 1_000_000f
            frame - age
        }
        while (elapsed.floatValue < Constants.MAX_VIDEO_DURATION_MS) {
            withFrameNanos { frame -> elapsed.floatValue = (frame - origin) / 1_000_000f }
        }
    }
    val inset = if (includeStatusBarInset) WindowInsets.statusBars.asPaddingValues().calculateTopPadding() else 0.dp
    Canvas(modifier.fillMaxWidth().height(inset + barExtensionHeight)) {
        val ms = elapsed.floatValue
        val fraction = RecordingMeterMath.fraction(ms)
        val pulse = if (reduceMotion) 0f else 1f - abs(ms / RecordingMeterColors.PULSE_DURATION_MS % 2f - 1f)
        drawRect(
            color = lerp(RecordingMeterColors.CrimsonBright, RecordingMeterColors.CrimsonPulseDark, pulse),
            size = Size(size.width * fraction, size.height),
        )
    }
}
