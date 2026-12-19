package com.joeblau.flashpaper.core.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * Exact 1:1 color palette mirroring Apple Flashpaper system colors & sensor tints.
 */
object FlashpaperColors {
    val BackgroundDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF1C1C1E)
    val SurfaceElevatedDark = Color(0xFF2C2C2E)
    val SurfaceLight = Color(0xFFF2F2F7)
    val BackgroundLight = Color(0xFFFFFFFF)

    // Exact GroupSensorControls active colors (Apple parity)
    val SensorMotionYellow = Color(0xFFFFD60A)
    val SensorWeatherGreen = Color(0xFF30D158)
    val SensorLocationMint = Color(0xFF63E6E2)
    val SensorLockPurple = Color(0xFFBF5AF2)

    // Functional accent colors
    val RecordCrimson = Color(0xFFFF3B30)
    val MusicActiveRed = Color(0xFFFF3B30)
    val SelectionBlue = Color(0xFF007AFF)
    val SavedHeartPink = Color(0xFFFF2D55)
    val ExportSuccessGreen = Color(0xFF34C759)
    val SpotifyGreen = Color(0xFF1DB954)
    val YouTubeMusicRed = Color(0xFFFF0033)
    val EmberOrange = Color(0xFFFF6A1A)
    val EmberGold = Color(0xFFFFB830)

    // Translucent glass surfaces
    val GlassFillDark = Color(0x991C1C1E)
    val GlassStrokeDark = Color(0x3DFFFFFF)
    val GlassFillLight = Color(0xB3FFFFFF)
    val GlassStrokeLight = Color(0x26000000)
}

private val FlashpaperDarkScheme = darkColorScheme(
    primary = FlashpaperColors.SelectionBlue,
    onPrimary = Color.White,
    secondary = FlashpaperColors.EmberOrange,
    onSecondary = Color.White,
    tertiary = FlashpaperColors.SensorLockPurple,
    background = FlashpaperColors.BackgroundDark,
    onBackground = Color.White,
    surface = FlashpaperColors.SurfaceDark,
    onSurface = Color.White,
    surfaceVariant = FlashpaperColors.SurfaceElevatedDark,
    onSurfaceVariant = Color(0xFFEBEBF5).copy(alpha = 0.68f),
    error = FlashpaperColors.RecordCrimson,
    onError = Color.White,
)

private val FlashpaperLightScheme = lightColorScheme(
    primary = FlashpaperColors.SelectionBlue,
    onPrimary = Color.White,
    secondary = FlashpaperColors.EmberOrange,
    onSecondary = Color.White,
    tertiary = FlashpaperColors.SensorLockPurple,
    background = FlashpaperColors.BackgroundLight,
    onBackground = Color.Black,
    surface = FlashpaperColors.SurfaceLight,
    onSurface = Color.Black,
    surfaceVariant = Color(0xFFE5E5EA),
    onSurfaceVariant = Color(0xFF3C3C43).copy(alpha = 0.68f),
    error = FlashpaperColors.RecordCrimson,
    onError = Color.White,
)

/**
 * Mirrors Apple's per-screen theme override hierarchy (`AppDelegate.swift:54-60`):
 * - Global default: forced Dark across Camera, Editor, Playback, Menu, Saved Taps, Groups.
 * - `followSystemTheme = true`: Onboarding and Profile Setup dynamically follow device light/dark mode.
 */
@Composable
fun FlashpaperTheme(
    followSystemTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    val useDark = if (followSystemTheme) isSystemInDarkTheme() else true
    SystemBarIconsMatchTheme(darkTheme = useDark)
    MaterialTheme(
        colorScheme = if (useDark) FlashpaperDarkScheme else FlashpaperLightScheme,
        content = content,
    )
}

/**
 * Keeps status and navigation bar icons legible against the active theme, like Apple's forced-dark
 * windows showing light status bar content: light icons while dark, dark icons only on a light
 * follow-system screen. A nested theme restores the enclosing theme's icons when it leaves.
 */
@Composable
private fun SystemBarIconsMatchTheme(darkTheme: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, darkTheme) {
        val window = view.context.findActivity()?.window
        if (view.isInEditMode || window == null) return@DisposableEffect onDispose {}
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previousStatus = controller.isAppearanceLightStatusBars
        val previousNavigation = controller.isAppearanceLightNavigationBars
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
        onDispose {
            controller.isAppearanceLightStatusBars = previousStatus
            controller.isAppearanceLightNavigationBars = previousNavigation
        }
    }
}
