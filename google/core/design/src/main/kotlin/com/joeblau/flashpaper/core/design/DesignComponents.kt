package com.joeblau.flashpaper.core.design

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private val EmptyDataPulseSpec = infiniteRepeatable<Float>(
    animation = tween(durationMillis = 1800, easing = FastOutSlowInEasing),
    repeatMode = RepeatMode.Reverse,
)
private val EmptyDataButtonShape = RoundedCornerShape(22.dp)
private val EmptyDataButtonPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)

private val DefaultGlassBorderDark = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark)
private val DefaultGlassBorderLight = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeLight)
private val DefaultGlassPillShape = RoundedCornerShape(22.dp)

internal val TouchOuterFillColor = Color.White.copy(alpha = 0.25f)
internal val TouchOuterStrokeColor = Color.White.copy(alpha = 0.9f)
internal val TouchInnerFillColor = FlashpaperColors.EmberOrange.copy(alpha = 0.85f)

private fun isSystemReduceMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f
}.getOrDefault(false)

/**
 * Mirrors apple/Flashpaper/Types/World/EmptyDataView.swift with gentle floating icon motion.
 * Gates the infinite pulse transition behind `!reduceMotion` and lifecycle `RESUMED` state, and
 * reads the animated scale exclusively inside `graphicsLayer` (zero per-frame recompositions).
 */
@Composable
fun EmptyDataView(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reduceMotion = remember(context) { isSystemReduceMotionEnabled(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val scaleState: State<Float>? = if (!reduceMotion && isResumed) {
        val transition = rememberInfiniteTransition(label = "emptyDataPulse")
        transition.animateFloat(
            initialValue = 0.96f,
            targetValue = 1.04f,
            animationSpec = EmptyDataPulseSpec,
            label = "emptyIconScale",
        )
    } else {
        null
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(56.dp)
                .graphicsLayer {
                    val s = scaleState?.value ?: 1f
                    scaleX = s
                    scaleY = s
                },
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onAction,
                shape = EmptyDataButtonShape,
                contentPadding = EmptyDataButtonPadding,
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
fun GlassCircleSurface(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    fillColor: Color = FlashpaperColors.GlassFillDark,
    strokeColor: Color = FlashpaperColors.GlassStrokeDark,
    content: @Composable () -> Unit,
) {
    val border = remember(strokeColor) {
        when (strokeColor) {
            FlashpaperColors.GlassStrokeDark -> DefaultGlassBorderDark
            FlashpaperColors.GlassStrokeLight -> DefaultGlassBorderLight
            else -> BorderStroke(0.75.dp, strokeColor)
        }
    }
    Surface(
        modifier = modifier.size(size),
        shape = CircleShape,
        color = fillColor,
        border = border,
    ) {
        Box(contentAlignment = Alignment.Center) {
            content()
        }
    }
}

@Composable
fun GlassPillSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    fillColor: Color = FlashpaperColors.GlassFillDark,
    strokeColor: Color = FlashpaperColors.GlassStrokeDark,
    content: @Composable () -> Unit,
) {
    val shape = remember(cornerRadius) {
        if (cornerRadius == 22.dp) DefaultGlassPillShape else RoundedCornerShape(cornerRadius)
    }
    val border = remember(strokeColor) {
        when (strokeColor) {
            FlashpaperColors.GlassStrokeDark -> DefaultGlassBorderDark
            FlashpaperColors.GlassStrokeLight -> DefaultGlassBorderLight
            else -> BorderStroke(0.75.dp, strokeColor)
        }
    }
    Surface(
        modifier = modifier,
        shape = shape,
        color = fillColor,
        border = border,
    ) {
        content()
    }
}

/**
 * Fixed-capacity primitive ring/array buffer for up to 10 simultaneous multi-touch pointers.
 * Avoids `SnapshotStateMap` boxing and per-event allocations during 120Hz touch moves.
 */
internal class TouchPointerBuffer {
    val ids = LongArray(MAX_POINTERS)
    val xs = FloatArray(MAX_POINTERS)
    val ys = FloatArray(MAX_POINTERS)
    var count: Int = 0
        private set

    fun upsert(id: Long, x: Float, y: Float) {
        for (i in 0 until count) {
            if (ids[i] == id) {
                xs[i] = x
                ys[i] = y
                return
            }
        }
        if (count < MAX_POINTERS) {
            ids[count] = id
            xs[count] = x
            ys[count] = y
            count += 1
        }
    }

    fun remove(id: Long) {
        for (i in 0 until count) {
            if (ids[i] == id) {
                val last = count - 1
                if (i != last) {
                    ids[i] = ids[last]
                    xs[i] = xs[last]
                    ys[i] = ys[last]
                }
                count = last
                return
            }
        }
    }

    fun clear() {
        count = 0
    }

    companion object {
        const val MAX_POINTERS: Int = 10
    }
}

/**
 * Interactive multi-touch Touch & Gesture Visualizer overlay toggled from Settings (#76).
 * Mirrors apple/Flashpaper/Types/World/SensorVisuzlier/SensorVisualizerWindow.swift
 * and SensorVisualizerWindow+Touch.swift using non-consuming Initial pass pointer observation.
 *
 * Keeps [content] in the same composition when toggled. When enabled, draws active pointers inside
 * `Modifier.drawWithCache` backed by primitive arrays + cached [Stroke] with zero recompositions
 * per touch move.
 */
@Composable
fun TouchVisualizerOverlay(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val pointerBuffer = remember { TouchPointerBuffer() }
    val pointerVersion = remember { mutableIntStateOf(0) }
    // Dialogs and bottom sheets are separate windows the pointer modifier below cannot see.
    VisualizeDialogWindowTouches(enabled)

    Box(modifier = modifier.fillMaxSize().touchRings(enabled, pointerBuffer, pointerVersion)) {
        // Popups (DropdownMenu) have no Window to hook, so their content opts in through this local.
        CompositionLocalProvider(LocalTouchVisualizerEnabled provides enabled) {
            content()
        }
    }
}

/**
 * Records pressed pointers on the non-consuming Initial pass and draws Apple's touch rings over the
 * content. Shared by [TouchVisualizerOverlay] and [visualizePopupTouches].
 */
internal fun Modifier.touchRings(
    enabled: Boolean,
    pointerBuffer: TouchPointerBuffer,
    pointerVersion: MutableIntState,
): Modifier = this
    .pointerInput(enabled) {
        if (!enabled) return@pointerInput
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    var mutated = false
                    for (change in event.changes) {
                        if (change.pressed) {
                            pointerBuffer.upsert(
                                change.id.value,
                                change.position.x,
                                change.position.y,
                            )
                            mutated = true
                        } else {
                            pointerBuffer.remove(change.id.value)
                            mutated = true
                        }
                    }
                    if (mutated) {
                        pointerVersion.intValue = pointerVersion.intValue + 1
                    }
                }
            }
        } finally {
            pointerBuffer.clear()
            pointerVersion.intValue = pointerVersion.intValue + 1
        }
    }
    .drawWithCache {
        val outerRadius = 26.dp.toPx()
        val innerRadius = 11.dp.toPx()
        val outerStroke = Stroke(width = 2.5.dp.toPx())
        onDrawWithContent {
            drawContent()
            // Read version strictly in Draw phase so touch moves never trigger recomposition.
            val version = pointerVersion.intValue
            if (enabled && version >= 0) {
                val n = pointerBuffer.count
                for (i in 0 until n) {
                    val center = Offset(pointerBuffer.xs[i], pointerBuffer.ys[i])
                    drawCircle(
                        color = TouchOuterFillColor,
                        radius = outerRadius,
                        center = center,
                    )
                    drawCircle(
                        color = TouchOuterStrokeColor,
                        radius = outerRadius,
                        center = center,
                        style = outerStroke,
                    )
                    drawCircle(
                        color = TouchInnerFillColor,
                        radius = innerRadius,
                        center = center,
                    )
                }
            }
        }
    }
