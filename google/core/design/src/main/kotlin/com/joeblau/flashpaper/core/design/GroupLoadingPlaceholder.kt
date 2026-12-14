package com.joeblau.flashpaper.core.design

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.joeblau.flashpaper.core.model.GroupPages
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos

/** Keep quick cache reads invisible. Only the tile layers change during the pulse. */
@Composable
fun GroupLoadingPlaceholder(
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = !ValueAnimator.areAnimatorsEnabled(),
    content: @Composable (tileModifier: (Int) -> Modifier) -> Unit,
) {
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(reduceMotion) {
        delay(100)
        if (reduceMotion) entrance.snapTo(1f) else entrance.animateTo(1f, tween(180))
    }
    val phase = if (reduceMotion) null else {
        rememberInfiniteTransition(label = "Loading groups").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1900, easing = LinearEasing)),
            label = "Group pulse",
        )
    }
    Box(
        modifier.semantics { contentDescription = "Loading groups" }
            .graphicsLayer { alpha = entrance.value },
    ) {
        content { index ->
            val offset = (index * 3 % GroupPages.CAPACITY).toFloat() / GroupPages.CAPACITY
            Modifier.graphicsLayer {
                alpha = if (phase == null) 1f else 0.81f - 0.19f * cos((phase.value + offset) * 2 * PI).toFloat()
            }
        }
    }
}

