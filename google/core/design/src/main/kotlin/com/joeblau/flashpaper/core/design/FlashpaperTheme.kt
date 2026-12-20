package com.joeblau.flashpaper.core.design

import android.content.res.Configuration
import android.view.View
import android.view.ViewParent
import android.view.Window
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import java.util.TreeMap
import java.util.WeakHashMap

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
 *
 * Like Apple's `overrideUserInterfaceStyle`, the chosen style is what descendants see as the system
 * style: [LocalConfiguration]'s night bits are overridden, so `isSystemInDarkTheme()` (which Material3
 * reads, e.g. to pick a ModalBottomSheet window's status and navigation bar icons) reports the theme.
 * Use [isDeviceInDarkTheme] for the real device setting.
 */
@Composable
fun FlashpaperTheme(
    followSystemTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    val deviceDark = isDeviceInDarkTheme()
    val useDark = if (followSystemTheme) deviceDark else true
    val configuration = LocalConfiguration.current
    val themedConfiguration = remember(configuration, useDark) { configuration.withNightMode(useDark) }
    SystemBarIconsMatchTheme(darkTheme = useDark)
    CompositionLocalProvider(
        LocalDeviceDarkTheme provides deviceDark,
        LocalConfiguration provides themedConfiguration,
    ) {
        MaterialTheme(
            colorScheme = if (useDark) FlashpaperDarkScheme else FlashpaperLightScheme,
            content = content,
        )
    }
}

/** The device's own light/dark setting, ignoring any enclosing [FlashpaperTheme] override. */
@Composable
@ReadOnlyComposable
fun isDeviceInDarkTheme(): Boolean = LocalDeviceDarkTheme.current ?: LocalConfiguration.current.isNightMode()

private val LocalDeviceDarkTheme = compositionLocalOf<Boolean?> { null }

private fun Configuration.isNightMode(): Boolean =
    (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

private fun Configuration.withNightMode(dark: Boolean): Configuration {
    if (isNightMode() == dark) return this
    val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    return Configuration(this).also {
        it.uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
    }
}

/**
 * Keeps status and navigation bar icons legible against the active theme, like Apple's forced-dark
 * windows showing light status bar content: light icons while dark, dark icons only on a light
 * follow-system screen. It drives the window hosting the theme: the activity window, or the dialog
 * or sheet window when the theme sits inside one.
 *
 * Several themes can be active on one window at once (nested screens, or two screens during a
 * transition), and they need not leave in the order they entered. Each window therefore keeps every
 * active request: the most recently composed theme wins, and when the last one leaves the window gets
 * back the icons it had before any theme touched it.
 */
@Composable
private fun SystemBarIconsMatchTheme(darkTheme: Boolean) {
    val view = LocalView.current
    val order = remember { nextSystemBarRequestOrder++ }
    DisposableEffect(view, darkTheme) {
        val window = view.hostWindow()
        if (view.isInEditMode || window == null) return@DisposableEffect onDispose {}
        val requests = systemBarRequests.getOrPut(window) { SystemBarIconRequests(window) }
        requests.put(order, lightIcons = !darkTheme)
        onDispose {
            if (requests.remove(order)) systemBarRequests.remove(window)
        }
    }
}

private var nextSystemBarRequestOrder = 0L
private val systemBarRequests = WeakHashMap<Window, SystemBarIconRequests>()

private class SystemBarIconRequests(window: Window) {
    private val controller = WindowCompat.getInsetsController(window, window.decorView)
    private val originalStatus = controller.isAppearanceLightStatusBars
    private val originalNavigation = controller.isAppearanceLightNavigationBars
    private val lightIconsByOrder = TreeMap<Long, Boolean>()

    fun put(order: Long, lightIcons: Boolean) {
        lightIconsByOrder[order] = lightIcons
        apply()
    }

    /** Returns `true` once no request is left and the original icons are back. */
    fun remove(order: Long): Boolean {
        lightIconsByOrder.remove(order)
        apply()
        return lightIconsByOrder.isEmpty()
    }

    private fun apply() {
        val top = lightIconsByOrder.lastEntry()?.value
        controller.isAppearanceLightStatusBars = top ?: originalStatus
        controller.isAppearanceLightNavigationBars = top ?: originalNavigation
    }
}

private fun View.hostWindow(): Window? {
    var current: ViewParent? = parent
    if (this is DialogWindowProvider) return window
    while (current is View) {
        if (current is DialogWindowProvider) return current.window
        current = current.parent
    }
    return context.findActivity()?.window
}
