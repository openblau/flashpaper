package com.joeblau.flashpaper

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CameraMenuSheet(
    onDismiss: () -> Unit,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    // One resting height just below the top. A swipe goes straight to dismissal
    // without stopping at Material's halfway position.
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: () -> Unit = {
        scope.launch {
            state.hide()
            if (!state.isVisible) onDismiss()
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
        containerColor = FlashpaperColors.BackgroundDark,
        contentColor = Color.White,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            // Keep the rounded edge discernible even against a dark camera preview.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(FlashpaperColors.SurfaceDark, Color.Transparent)))
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 5.dp)
                        .background(Color.White.copy(alpha = 0.32f), RoundedCornerShape(50)),
                )
            }
        },
    ) {
        // Give child screens first refusal on Back. At the menu root it closes the sheet.
        BackHandler(onBack = close)
        // Size the content so Material can position the sheet against the full window.
        Box(Modifier.fillMaxHeight(0.92f).consumeWindowInsets(WindowInsets.statusBars)) {
            // The sheet is its own window, whose composition resets the configuration to the device's.
            // Re-apply the forced-dark theme so sheets opened from the menu keep light bar icons.
            FlashpaperTheme {
                content(close)
            }
        }
    }
}
