package com.joeblau.flashpaper.feature.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.graphics.RectF
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.addLastModifiedToFileCacheKey
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.maps.android.compose.ComposeMapColorScheme
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapType
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.MarkerComposable
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.fx.isReduceMotionEnabled
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Framing mode for the playback map camera, mirroring Apple's `mapAnnotationsSubject` (`.them` / `.all`).
 */
enum class MapCameraFraming {
    SENDER_ONLY,
    BOTH_LOCATIONS,
}

/**
 * Single discrete zoom stop along Flashpaper's 15-level street-to-world zoom ladder.
 */
@Immutable
data class MapZoomLevel(
    val step: Int,
    val distanceMeters: Double,
    val googleZoom: Float,
    val name: String,
)

/**
 * Exact 1:1 port of Apple `PlaybackMapZoom` (`MapViewOverlay.swift:174-192`), mapped across
 * 15 discrete Google Maps zoom stops (`3.0f` World .. `20.0f` Closest).
 * Each card starts at street level (`step = 4`, `1_000 m`, `"Street"`).
 */
@Immutable
data class PlaybackMapZoom(
    val step: Int = DEFAULT_STEP,
) {
    private val clampedStep: Int = step.coerceIn(0, LEVELS.lastIndex)

    val level: MapZoomLevel
        get() = LEVELS[clampedStep]

    val distanceMeters: Double
        get() = level.distanceMeters

    val googleZoom: Float
        get() = level.googleZoom

    val name: String
        get() = level.name

    val canZoomIn: Boolean
        get() = clampedStep > 0

    val canZoomOut: Boolean
        get() = clampedStep < LEVELS.lastIndex

    fun move(inward: Boolean): PlaybackMapZoom? {
        if (inward && !canZoomIn) return null
        if (!inward && !canZoomOut) return null
        return PlaybackMapZoom(step = clampedStep + if (inward) -1 else 1)
    }

    fun zoomIn(): PlaybackMapZoom = move(inward = true) ?: this

    fun zoomOut(): PlaybackMapZoom = move(inward = false) ?: this

    companion object {
        const val DEFAULT_STEP: Int = 4
        const val MIN_GOOGLE_ZOOM: Float = 3.0f
        const val MAX_GOOGLE_ZOOM: Float = 20.0f

        val LEVELS: List<MapZoomLevel> = listOf(
            MapZoomLevel(0, 1.0, 20.0f, "Closest"),
            MapZoomLevel(1, 64.0, 18.8f, "Building"),
            MapZoomLevel(2, 160.0, 17.6f, "Block"),
            MapZoomLevel(3, 400.0, 16.4f, "Nearby"),
            MapZoomLevel(4, 1_000.0, 15.2f, "Street"),
            MapZoomLevel(5, 2_500.0, 14.0f, "Neighborhood"),
            MapZoomLevel(6, 6_000.0, 12.8f, "District"),
            MapZoomLevel(7, 15_000.0, 11.5f, "City"),
            MapZoomLevel(8, 40_000.0, 10.2f, "Metro area"),
            MapZoomLevel(9, 100_000.0, 8.9f, "Surrounding cities"),
            MapZoomLevel(10, 300_000.0, 7.6f, "Region"),
            MapZoomLevel(11, 1_000_000.0, 6.2f, "Country"),
            MapZoomLevel(12, 3_000_000.0, 5.0f, "Continent"),
            MapZoomLevel(13, 7_000_000.0, 4.0f, "Hemisphere"),
            MapZoomLevel(14, 50_000_000.0, 3.0f, "World"),
        )
    }
}

/**
 * Pure immutable state machine for all playback map overlay controls:
 * - 15-level street-to-world zoom (`3.0f..20.0f`), reset to Street on each new card.
 * - Street / Satellite layer toggle (persists across cards in session).
 * - 2D / 3D live vertical glass tilt slider (`0f..67.5f`, exact Apple commit `4f04fae` parity!).
 * - People / Sender framing toggle (persists across cards; disables zoom & 3D tilt when framing both).
 */
@Immutable
data class PlaybackMapControlState(
    val zoom: PlaybackMapZoom = PlaybackMapZoom(),
    val isSatellite: Boolean = false,
    val is3dEnabled: Boolean = false,
    val preferredTiltDegrees: Float = DEFAULT_TILT_DEGREES,
    val maxAllowedTiltDegrees: Float = MAX_TILT_DEGREES,
    val framing: MapCameraFraming = MapCameraFraming.SENDER_ONLY,
) {
    val isFocusedOnSender: Boolean
        get() = framing == MapCameraFraming.SENDER_ONLY

    val isTiltEnabled: Boolean
        get() = isFocusedOnSender && zoom.canZoomIn && zoom.canZoomOut && maxAllowedTiltDegrees > 0f

    val isTiltSliderExpanded: Boolean
        get() = isTiltEnabled && is3dEnabled

    val effectivePitchDegrees: Float
        get() = if (isTiltSliderExpanded) {
            preferredTiltDegrees.coerceIn(MIN_TILT_DEGREES, maxAllowedTiltDegrees)
        } else {
            0f
        }

    val effectiveBearingDegrees: Float
        get() = if (isTiltSliderExpanded) DEFAULT_3D_BEARING_DEGREES else 0f

    val canZoomIn: Boolean
        get() = isFocusedOnSender && zoom.canZoomIn

    val canZoomOut: Boolean
        get() = isFocusedOnSender && zoom.canZoomOut

    val layerAccessibilityLabel: String
        get() = if (isSatellite) "Show street map" else "Show satellite map"

    val tiltAccessibilityLabel: String
        get() = if (isTiltSliderExpanded) "Show 2D map" else "Show 3D map"

    val framingAccessibilityLabel: String
        get() = if (isFocusedOnSender) "Show both locations" else "Zoom to sender"

    val tiltAccessibilityValue: String
        get() = "${effectivePitchDegrees.roundToInt()}°"

    fun toggleSatellite(): PlaybackMapControlState = copy(isSatellite = !isSatellite)

    fun toggle3d(): PlaybackMapControlState {
        if (!isTiltEnabled) return this
        val next3d = !is3dEnabled
        val nextPreferred = if (next3d && preferredTiltDegrees <= 0f) {
            DEFAULT_TILT_DEGREES
        } else {
            preferredTiltDegrees
        }
        return copy(
            is3dEnabled = next3d,
            preferredTiltDegrees = nextPreferred.coerceIn(MIN_TILT_DEGREES, MAX_TILT_DEGREES),
        )
    }

    fun updateTiltDegrees(rawDegrees: Float): PlaybackMapControlState {
        if (!isTiltSliderExpanded) return this
        val clamped = clampTilt(rawDegrees, maxAllowedTiltDegrees)
        return copy(preferredTiltDegrees = clamped)
    }

    fun toggleFraming(): PlaybackMapControlState {
        val next = if (framing == MapCameraFraming.SENDER_ONLY) {
            MapCameraFraming.BOTH_LOCATIONS
        } else {
            MapCameraFraming.SENDER_ONLY
        }
        return copy(framing = next)
    }

    fun stepZoom(inward: Boolean): PlaybackMapControlState? {
        if (!isFocusedOnSender) return null
        val moved = zoom.move(inward = inward) ?: return null
        return copy(
            zoom = moved,
            maxAllowedTiltDegrees = maxTiltForZoom(moved.googleZoom),
        )
    }

    /**
     * Reflects actual camera tilt clamping from Google Maps at lower zoom levels while
     * preserving the user's [preferredTiltDegrees] for when they zoom back in.
     */
    fun reflectCameraLimit(observedZoom: Float, actualPitchDegrees: Float): PlaybackMapControlState {
        if (abs(observedZoom - zoom.googleZoom) > 0.35f) return this
        if (actualPitchDegrees + 0.5f >= effectivePitchDegrees) return this
        val limited = actualPitchDegrees.coerceIn(MIN_TILT_DEGREES, MAX_TILT_DEGREES)
        return copy(maxAllowedTiltDegrees = limited)
    }

    /** Resets per-card zoom back to Street level while preserving session layer/3D/framing preferences. */
    fun resetForNextCard(): PlaybackMapControlState = copy(
        zoom = PlaybackMapZoom(),
        maxAllowedTiltDegrees = MAX_TILT_DEGREES,
    )

    companion object {
        const val MIN_TILT_DEGREES: Float = 0f
        const val MAX_TILT_DEGREES: Float = 67.5f
        const val DEFAULT_TILT_DEGREES: Float = 45f
        const val DEFAULT_3D_BEARING_DEGREES: Float = 45f

        fun clampTilt(degrees: Float, maxDegrees: Float = MAX_TILT_DEGREES): Float {
            if (!degrees.isFinite()) return MIN_TILT_DEGREES
            val upper = maxDegrees.coerceIn(MIN_TILT_DEGREES, MAX_TILT_DEGREES)
            return degrees.coerceIn(MIN_TILT_DEGREES, upper)
        }

        /**
         * Matches Google Maps SDK's zoom-dependent maximum camera tilt (`0°..67.5°` at street zoom,
         * gracefully capped at regional/continental zoom levels).
         */
        fun maxTiltForZoom(googleZoom: Float): Float = when {
            googleZoom >= 14.0f -> MAX_TILT_DEGREES
            googleZoom >= 10.0f -> 45.0f + ((googleZoom - 10.0f) / 4.0f) * (MAX_TILT_DEGREES - 45.0f)
            googleZoom >= 6.0f -> 30.0f + ((googleZoom - 6.0f) / 4.0f) * 15.0f
            else -> 30.0f
        }
    }
}

/**
 * Exact procedural `24×18` opaque privacy mosaic matching `MapViewOverlay.privacyMosaic`
 * (`MapViewOverlay.swift:290-319`). Enlarged with nearest-neighbor sampling (`FilterQuality.None`)
 * so even the first frame of a private tap contains zero real map tiles, labels, or position dots.
 */
object PrivacyMosaicGenerator {
    const val WIDTH_PX: Int = 24
    const val HEIGHT_PX: Int = 18

    private val cachedBitmap: Bitmap by lazy { generateBitmap() }
    private val cachedImageBitmap: ImageBitmap by lazy { cachedBitmap.asImageBitmap() }

    fun bitmap(): Bitmap = cachedBitmap

    fun imageBitmap(): ImageBitmap = cachedImageBitmap

    fun generateBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(WIDTH_PX, HEIGHT_PX, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bmp)
        val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)

        // 1. Background slate navy RGB(0.12, 0.18, 0.25, 1.0)
        canvas.drawColor(argbFloat(1f, 0.12f, 0.18f, 0.25f))

        // 2. Two green park ellipses RGB(0.04, 0.29, 0.27, 1.0)
        paint.style = AndroidPaint.Style.FILL
        paint.color = argbFloat(1f, 0.04f, 0.29f, 0.27f)
        canvas.drawOval(RectF(-4f, -3f, -4f + 14f, -3f + 12f), paint)
        canvas.drawOval(RectF(14f, 10f, 14f + 9f, 10f + 7f), paint)

        // 3. Rotated street grid (-30 deg), every 3px from -12..36, RGB(0.53, 0.65, 0.76, 0.48)
        paint.style = AndroidPaint.Style.STROKE
        paint.strokeWidth = 0.7f
        paint.color = argbFloat(0.48f, 0.53f, 0.65f, 0.76f)
        canvas.save()
        canvas.rotate(-30f)
        var i = -12
        while (i <= 36) {
            val f = i.toFloat()
            canvas.drawLine(f, 0f, f, 32f, paint)
            canvas.drawLine(-12f, f, 24f, f, paint)
            i += 3
        }
        canvas.restore()

        // 4. Curved river from (-2, 12) to (26, 2) with cubic controls (12, 18) & (8, 3), width 4.0
        paint.style = AndroidPaint.Style.STROKE
        paint.strokeWidth = 4.0f
        paint.color = argbFloat(1f, 0.06f, 0.25f, 0.39f)
        val river = AndroidPath().apply {
            moveTo(-2f, 12f)
            cubicTo(12f, 18f, 8f, 3f, 26f, 2f)
        }
        canvas.drawPath(river, paint)

        return bmp
    }

    private fun argbFloat(a: Float, r: Float, g: Float, b: Float): Int = AndroidColor.argb(
        (a * 255f).roundToInt().coerceIn(0, 255),
        (r * 255f).roundToInt().coerceIn(0, 255),
        (g * 255f).roundToInt().coerceIn(0, 255),
        (b * 255f).roundToInt().coerceIn(0, 255),
    )
}

@Volatile
private var cachedGoogleMapsApiKeyValid: Boolean? = null

internal fun isGooglePlayServicesStatusUsable(status: Int): Boolean = status == ConnectionResult.SUCCESS

/**
 * `newLatLngBounds(bounds, paddingPx)` is applied inside the viewport left after the GoogleMap
 * `contentPadding`, so both paddings must fit or the Maps SDK throws `IllegalStateException`.
 */
internal fun hasSufficientMapLayoutForBounds(
    widthPx: Int,
    heightPx: Int,
    paddingPx: Int,
    contentPaddingHorizontalPx: Int = 0,
    contentPaddingVerticalPx: Int = 0,
): Boolean {
    if (paddingPx < 0 || contentPaddingHorizontalPx < 0 || contentPaddingVerticalPx < 0) return false
    val usableWidth = widthPx.toLong() - contentPaddingHorizontalPx.toLong()
    val usableHeight = heightPx.toLong() - contentPaddingVerticalPx.toLong()
    return usableWidth > paddingPx.toLong() * 2L && usableHeight > paddingPx.toLong() * 2L
}

internal const val PLAYBACK_MAP_BOUNDS_PADDING_PX: Int = 72
private val PlaybackMapContentBottomPadding = 64.dp

/** Camera command the live playback map applies for its current inputs. */
internal sealed interface PlaybackCameraPlan {
    /** The camera already sits at the pose committed by the tilt drag. */
    data object AlreadyPositioned : PlaybackCameraPlan

    /** The viewport is too small for bounds fitting; wait for the next layout pass. */
    data object AwaitLayout : PlaybackCameraPlan

    data class FitBounds(
        val senderLat: Double,
        val senderLon: Double,
        val viewerLat: Double,
        val viewerLon: Double,
        val paddingPx: Int,
    ) : PlaybackCameraPlan

    data class FocusSender(
        val lat: Double,
        val lon: Double,
        val zoom: Float,
        val tilt: Float,
        val bearing: Float,
    ) : PlaybackCameraPlan
}

/** Observed live camera pose, used to decide whether a committed tilt drag already matches. */
internal data class ObservedPlaybackCamera(
    val lat: Double,
    val lon: Double,
    val zoom: Float,
    val bearing: Float,
)

internal fun planPlaybackCamera(
    senderLat: Double,
    senderLon: Double,
    viewerLat: Double?,
    viewerLon: Double?,
    controlState: PlaybackMapControlState,
    committedDragTilt: Float?,
    camera: ObservedPlaybackCamera,
    mapWidthPx: Int,
    mapHeightPx: Int,
    contentPaddingHorizontalPx: Int,
    contentPaddingVerticalPx: Int,
): PlaybackCameraPlan {
    if (committedDragTilt != null &&
        controlState.framing == MapCameraFraming.SENDER_ONLY &&
        abs(committedDragTilt - controlState.effectivePitchDegrees) < 0.25f &&
        abs(camera.zoom - controlState.zoom.googleZoom) < 0.25f &&
        abs(camera.bearing - controlState.effectiveBearingDegrees) < 0.5f &&
        // Sender coordinates may have changed during the drag; only skip when still on target.
        abs(camera.lat - senderLat) < 1e-6 &&
        abs(camera.lon - senderLon) < 1e-6
    ) {
        return PlaybackCameraPlan.AlreadyPositioned
    }
    val shouldFitBothLocations = controlState.framing == MapCameraFraming.BOTH_LOCATIONS &&
        viewerLat != null &&
        viewerLon != null &&
        Formatters.haversineMeters(senderLat, senderLon, viewerLat, viewerLon) >= 5.0
    if (shouldFitBothLocations) {
        if (!hasSufficientMapLayoutForBounds(
                mapWidthPx,
                mapHeightPx,
                PLAYBACK_MAP_BOUNDS_PADDING_PX,
                contentPaddingHorizontalPx,
                contentPaddingVerticalPx,
            )
        ) {
            return PlaybackCameraPlan.AwaitLayout
        }
        return PlaybackCameraPlan.FitBounds(
            senderLat = senderLat,
            senderLon = senderLon,
            viewerLat = checkNotNull(viewerLat),
            viewerLon = checkNotNull(viewerLon),
            paddingPx = PLAYBACK_MAP_BOUNDS_PADDING_PX,
        )
    }
    return PlaybackCameraPlan.FocusSender(
        lat = senderLat,
        lon = senderLon,
        zoom = controlState.zoom.googleZoom,
        tilt = controlState.effectivePitchDegrees,
        bearing = controlState.effectiveBearingDegrees,
    )
}

/**
 * Live maps need a real API key and a usable Play Services install. The key never changes at
 * runtime, but Play Services can be updating, disabled or re-enabled, so its status is asked
 * every time instead of being cached for the life of the process.
 */
internal fun isGoogleMapsRuntimeReady(
    hasValidApiKey: () -> Boolean,
    playServicesStatus: () -> Int,
): Boolean = runCatching {
    hasValidApiKey() && isGooglePlayServicesStatusUsable(playServicesStatus())
}.getOrDefault(false)

private val SatelliteBackgroundBrush: Brush = Brush.verticalGradient(
    listOf(Color(0xFF10221C), Color(0xFF0A171C)),
)
private val StreetBackgroundBrush: Brush = Brush.verticalGradient(
    listOf(Color(0xFF18222F), Color(0xFF121A24)),
)
private val MapGlassPillShape: RoundedCornerShape = RoundedCornerShape(24.dp)

/**
 * Checks whether a real Google Maps API key is declared in `AndroidManifest.xml` AND Google Play
 * Services is available, so missing-key, unavailable-service, or offline environments smoothly use
 * the stylized dark vector/satellite fallback map without crashing the Google Maps SDK.
 *
 * The manifest key lookup is cached process-wide; Play Services availability is re-checked on each
 * call (once per map composition) so a transient `SERVICE_UPDATING` or a later disable is noticed.
 */
fun isGoogleMapsRuntimeReady(context: Context): Boolean = isGoogleMapsRuntimeReady(
    hasValidApiKey = {
        cachedGoogleMapsApiKeyValid ?: hasValidGoogleMapsApiKey(context).also {
            cachedGoogleMapsApiKeyValid = it
        }
    },
    playServicesStatus = { GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) },
)

private fun hasValidGoogleMapsApiKey(context: Context): Boolean =
    runCatching {
        val pm = context.packageManager
        val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(
                context.packageName,
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        }
        val apiKey = appInfo.metaData?.getString("com.google.android.geo.API_KEY")?.trim().orEmpty()
        val hasValidKey = apiKey.isNotEmpty() &&
            !apiKey.startsWith("YOUR_", ignoreCase = true) &&
            !apiKey.contains("PLACEHOLDER", ignoreCase = true) &&
            !apiKey.equals("REPLACE_ME", ignoreCase = true) &&
            !apiKey.equals("DEBUG", ignoreCase = true)
        hasValidKey
    }.getOrDefault(false)

/**
 * Nearest-neighbor enlarged privacy mosaic rendered in place of the map whenever a tap does
 * NOT share an exact GPS location (`sharedLocation == null`).
 */
@Composable
fun PrivacyMosaicView(
    modifier: Modifier = Modifier,
) {
    val mosaicImage: ImageBitmap = remember { PrivacyMosaicGenerator.imageBitmap() }
    Canvas(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF1F2E40))
            .clearAndSetSemantics { },
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val srcW = mosaicImage.width.toFloat()
        val srcH = mosaicImage.height.toFloat()
        val scale = max(w / srcW, h / srcH)
        val drawW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val drawH = (srcH * scale).roundToInt().coerceAtLeast(1)
        val offsetX = ((w - drawW) / 2f).roundToInt()
        val offsetY = ((h - drawH) / 2f).roundToInt()
        drawImage(
            image = mosaicImage,
            dstOffset = IntOffset(offsetX, offsetY),
            dstSize = IntSize(drawW, drawH),
            filterQuality = FilterQuality.None,
        )
    }
}

/**
 * Full playback map surface hosting either:
 * - Private taps (`senderLatitude == null || senderLongitude == null`): ONLY [PrivacyMosaicView]
 *   (GoogleMap and [PlaybackMapOverlay] are NEVER instantiated!).
 * - Shared location taps: Live `GoogleMap` (`maps-compose`) when online & API key configured,
 *   or a responsive stylized dark/satellite fallback map when offline/unconfigured, paired with
 *   [PlaybackMapOverlay] (Street/Satellite, 3D Glass Tilt Slider `0°..67.5°`, People/Pin toggle
 *   directly above the 15-stop `+`/`-` zoom pill!).
 */
@Composable
fun PlaybackMapSurface(
    senderLatitude: Double?,
    senderLongitude: Double?,
    senderName: String?,
    senderAvatarUrl: String?,
    senderAvatarData: String? = null,
    senderAvatarCacheKey: String? = null,
    viewerLatitude: Double?,
    viewerLongitude: Double?,
    controlState: PlaybackMapControlState,
    isOnline: Boolean,
    showControls: Boolean,
    onToggleSatellite: () -> Unit,
    onToggle3d: () -> Unit,
    onUpdateTilt: (Float) -> Unit,
    onToggleFraming: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onCameraObserved: (zoom: Float, pitch: Float) -> Unit,
    modifier: Modifier = Modifier,
    haptics: HapticsEngine? = null,
) {
    val hasValidSenderLocation = senderLatitude != null &&
        senderLongitude != null &&
        senderLatitude.isFinite() &&
        senderLongitude.isFinite() &&
        senderLatitude in -90.0..90.0 &&
        senderLongitude in -180.0..180.0

    if (!hasValidSenderLocation) {
        PrivacyMosaicView(modifier = modifier)
        return
    }

    val safeLat = senderLatitude!!
    val safeLon = senderLongitude!!
    val validViewer = viewerLatitude != null &&
        viewerLongitude != null &&
        viewerLatitude.isFinite() &&
        viewerLongitude.isFinite() &&
        viewerLatitude in -90.0..90.0 &&
        viewerLongitude in -180.0..180.0

    val context = LocalContext.current
    val reduceMotion = remember(context) { isReduceMotionEnabled(context) }
    // MarkerComposable snapshots its child. Load the portrait outside the marker
    // so the completed bitmap invalidates the snapshot, including on a card swipe.
    var portrait by remember(senderAvatarData, senderAvatarUrl, senderAvatarCacheKey) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(senderAvatarData, senderAvatarUrl, senderAvatarCacheKey) {
        val bytes = senderAvatarData?.takeIf { it.length <= 43_692 }?.let {
            runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull()
        }
        suspend fun load(model: Any, cacheKey: String? = null): Bitmap? {
            val builder = ImageRequest.Builder(context)
                .data(model)
                .size(160)
                .allowHardware(false)
                .addLastModifiedToFileCacheKey(true)
            if (cacheKey != null) {
                builder.memoryCacheKey(cacheKey)
                builder.diskCacheKey(cacheKey)
            }
            return context.imageLoader.execute(builder.build()).image?.toBitmap()
        }
        val sanitizedAvatarModel = AvatarUrlSecurity.sanitizeDisplayAvatarModel(senderAvatarUrl)
        portrait = bytes?.let { load(it) } ?: sanitizedAvatarModel?.let { load(it, senderAvatarCacheKey) }
    }
    val useLiveGoogleMap = remember(context, isOnline) {
        isOnline && isGoogleMapsRuntimeReady(context)
    }

    // Live interactive tilt drag state kept strictly local so dragging the vertical 3D slider
    // drives GoogleMap.move() / Canvas draw scope at display refresh rate without per-pixel
    // ViewModel recompositions or queued 280ms animations.
    val liveTiltDegrees = remember { mutableFloatStateOf(controlState.effectivePitchDegrees) }
    val isDraggingTilt = remember { mutableStateOf(false) }
    LaunchedEffect(controlState.effectivePitchDegrees) {
        if (!isDraggingTilt.value) {
            liveTiltDegrees.floatValue = controlState.effectivePitchDegrees
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (useLiveGoogleMap) {
            LiveGooglePlaybackMap(
                senderLat = safeLat,
                senderLon = safeLon,
                senderName = senderName,
                portrait = portrait,
                viewerLat = if (validViewer) viewerLatitude else null,
                viewerLon = if (validViewer) viewerLongitude else null,
                controlState = controlState,
                liveTiltDegrees = liveTiltDegrees,
                isDraggingTilt = isDraggingTilt,
                reduceMotion = reduceMotion,
                onCameraObserved = onCameraObserved,
            )
        } else {
            OfflineStylizedPlaybackMap(
                senderLat = safeLat,
                senderLon = safeLon,
                senderName = senderName,
                portrait = portrait,
                viewerLat = if (validViewer) viewerLatitude else null,
                viewerLon = if (validViewer) viewerLongitude else null,
                controlState = controlState,
                liveTiltDegrees = liveTiltDegrees,
                isDraggingTilt = isDraggingTilt,
            )
        }

        if (showControls) {
            PlaybackMapOverlay(
                state = controlState,
                reduceMotion = reduceMotion,
                haptics = haptics,
                onToggleSatellite = onToggleSatellite,
                onToggle3d = onToggle3d,
                onUpdateTilt = onUpdateTilt,
                onToggleFraming = onToggleFraming,
                onZoomIn = onZoomIn,
                onZoomOut = onZoomOut,
                modifier = Modifier.fillMaxSize(),
                liveTiltDegrees = liveTiltDegrees,
                isDraggingTilt = isDraggingTilt,
            )
        }
    }
}

internal fun effectiveViewerLatLngForCameraKey(
    framing: MapCameraFraming,
    viewerLatLng: LatLng?,
): LatLng? = if (framing == MapCameraFraming.BOTH_LOCATIONS) viewerLatLng else null

/**
 * Executes a discrete Google Maps camera transition while guaranteeing:
 * - [CancellationException] is always rethrown so cancelling an in-flight animation never snaps
 *   the camera to the cancelled stale pose via [move].
 * - Non-cancellation animation failures fall back cleanly to [move].
 * - Returns `true` iff the requested transition completed without throwing.
 */
internal suspend fun executeDiscretePlaybackCameraTransition(
    reduceMotion: Boolean,
    move: () -> Unit,
    animate: suspend () -> Unit,
): Boolean {
    if (reduceMotion) {
        return runCatching {
            move()
            true
        }.getOrDefault(false)
    }
    return try {
        animate()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        runCatching {
            move()
            true
        }.getOrDefault(false)
    }
}

@Composable
private fun LiveGooglePlaybackMap(
    senderLat: Double,
    senderLon: Double,
    senderName: String?,
    portrait: Bitmap?,
    viewerLat: Double?,
    viewerLon: Double?,
    controlState: PlaybackMapControlState,
    liveTiltDegrees: MutableFloatState,
    isDraggingTilt: MutableState<Boolean>,
    reduceMotion: Boolean,
    onCameraObserved: (zoom: Float, pitch: Float) -> Unit,
) {
    val context = LocalContext.current
    val senderLatLng = remember(senderLat, senderLon) { LatLng(senderLat, senderLon) }
    val viewerLatLng = remember(viewerLat, viewerLon) {
        if (viewerLat != null && viewerLon != null) LatLng(viewerLat, viewerLon) else null
    }
    val polylinePoints = remember(senderLatLng, viewerLatLng) {
        if (viewerLatLng != null) listOf(senderLatLng, viewerLatLng) else null
    }
    val latestControlState = rememberUpdatedState(controlState)
    val latestSenderLatLng = rememberUpdatedState(senderLatLng)
    val latestOnCameraObserved by rememberUpdatedState(onCameraObserved)

    val hasLocationPermission = remember(context) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
    }

    val cameraPositionState = rememberCameraPositionState {
        position = CameraPosition.Builder()
            .target(senderLatLng)
            .zoom(controlState.zoom.googleZoom)
            .tilt(controlState.effectivePitchDegrees)
            .bearing(controlState.effectiveBearingDegrees)
            .build()
    }
    var mapLoaded by remember { mutableStateOf(false) }
    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    val contentPaddingVerticalPx = with(LocalDensity.current) { PlaybackMapContentBottomPadding.roundToPx() }
    var lastInteractiveMovedTilt by remember { mutableStateOf<Float?>(null) }
    var discreteCameraTransitionRevision by remember { mutableLongStateOf(0L) }

    // Interactive tilt slider drag: stream live tilt directly via synchronous camera move()
    // (never queueing 280ms animate() calls per pixel).
    LaunchedEffect(mapLoaded) {
        if (!mapLoaded) return@LaunchedEffect
        snapshotFlow {
            if (isDraggingTilt.value) liveTiltDegrees.floatValue else Float.NaN
        }
            .filter { !it.isNaN() }
            .distinctUntilChanged()
            .collect { rawTilt ->
                val state = latestControlState.value
                if (!state.isTiltSliderExpanded || state.framing != MapCameraFraming.SENDER_ONLY) {
                    return@collect
                }
                discreteCameraTransitionRevision += 1L
                val clampedTilt = PlaybackMapControlState.clampTilt(rawTilt, state.maxAllowedTiltDegrees)
                lastInteractiveMovedTilt = clampedTilt
                val cameraPos = CameraPosition.Builder()
                    .target(latestSenderLatLng.value)
                    .zoom(state.zoom.googleZoom)
                    .tilt(clampedTilt)
                    .bearing(state.effectiveBearingDegrees)
                    .build()
                cameraPositionState.move(CameraUpdateFactory.newCameraPosition(cameraPos))
            }
    }

    // Only react to viewer GPS updates when framing both locations; routine GPS fixes in
    // SENDER_ONLY framing must never cancel in-flight 2D/3D/zoom transitions (F127).
    val cameraKeyViewerLatLng = effectiveViewerLatLngForCameraKey(controlState.framing, viewerLatLng)

    // Discrete camera updates (zoom +/-, 2D/3D toggle, framing toggle, new card coordinates).
    LaunchedEffect(
        mapLoaded,
        mapSize,
        senderLatLng,
        cameraKeyViewerLatLng,
        controlState.zoom,
        controlState.effectivePitchDegrees,
        controlState.effectiveBearingDegrees,
        controlState.framing,
        reduceMotion,
    ) {
        if (!mapLoaded || isDraggingTilt.value) return@LaunchedEffect
        val transitionRevision = ++discreteCameraTransitionRevision
        val livePosition = cameraPositionState.position
        val plan = planPlaybackCamera(
            senderLat = senderLat,
            senderLon = senderLon,
            viewerLat = cameraKeyViewerLatLng?.latitude,
            viewerLon = cameraKeyViewerLatLng?.longitude,
            controlState = controlState,
            committedDragTilt = lastInteractiveMovedTilt,
            camera = ObservedPlaybackCamera(
                lat = livePosition.target.latitude,
                lon = livePosition.target.longitude,
                zoom = livePosition.zoom,
                bearing = livePosition.bearing,
            ),
            mapWidthPx = mapSize.width,
            mapHeightPx = mapSize.height,
            contentPaddingHorizontalPx = 0,
            contentPaddingVerticalPx = contentPaddingVerticalPx,
        )
        lastInteractiveMovedTilt = null
        val update = when (plan) {
            PlaybackCameraPlan.AwaitLayout -> return@LaunchedEffect
            PlaybackCameraPlan.AlreadyPositioned -> {
                if (!isDraggingTilt.value && discreteCameraTransitionRevision == transitionRevision) {
                    val settled = cameraPositionState.position
                    latestOnCameraObserved(settled.zoom, settled.tilt)
                }
                return@LaunchedEffect
            }
            is PlaybackCameraPlan.FitBounds -> {
                val bounds = LatLngBounds.Builder()
                    .include(LatLng(plan.senderLat, plan.senderLon))
                    .include(LatLng(plan.viewerLat, plan.viewerLon))
                    .build()
                CameraUpdateFactory.newLatLngBounds(bounds, plan.paddingPx)
            }
            is PlaybackCameraPlan.FocusSender -> {
                val cameraPos = CameraPosition.Builder()
                    .target(LatLng(plan.lat, plan.lon))
                    .zoom(plan.zoom)
                    .tilt(plan.tilt)
                    .bearing(plan.bearing)
                    .build()
                CameraUpdateFactory.newCameraPosition(cameraPos)
            }
        }

        // The Maps SDK can still reject a bounds update (for example if the view shrinks between
        // the layout check and the move); skip this pass rather than crash the playback screen.
        // Always rethrow CancellationException so cancelled animations never snap to a stale pose
        // or feed interrupted tilt into reflectCameraLimit() (F127).
        val completed = executeDiscretePlaybackCameraTransition(
            reduceMotion = reduceMotion,
            move = { cameraPositionState.move(update) },
            animate = { cameraPositionState.animate(update, durationMs = 280) },
        )
        if (completed && !isDraggingTilt.value && discreteCameraTransitionRevision == transitionRevision) {
            val settled = cameraPositionState.position
            latestOnCameraObserved(settled.zoom, settled.tilt)
        }
    }

    val mapProperties = remember(controlState.isSatellite, hasLocationPermission) {
        MapProperties(
            mapType = if (controlState.isSatellite) MapType.HYBRID else MapType.NORMAL,
            isBuildingEnabled = true,
            isMyLocationEnabled = hasLocationPermission,
        )
    }

    // Disable all direct map gestures so single-finger swiping on PlaybackCardStack is never blocked.
    val mapUiSettings = remember {
        MapUiSettings(
            zoomControlsEnabled = false,
            zoomGesturesEnabled = false,
            scrollGesturesEnabled = false,
            tiltGesturesEnabled = false,
            rotationGesturesEnabled = false,
            compassEnabled = false,
            myLocationButtonEnabled = false,
            mapToolbarEnabled = false,
            indoorLevelPickerEnabled = false,
        )
    }

    val senderMarkerState = rememberUpdatedMarkerState(position = senderLatLng)
    val pinLabel = senderName?.trim()?.takeIf { it.isNotEmpty() && it != "-" } ?: "Sender"

    GoogleMap(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { mapSize = it },
        cameraPositionState = cameraPositionState,
        properties = mapProperties,
        uiSettings = mapUiSettings,
        mapColorScheme = ComposeMapColorScheme.DARK,
        contentPadding = PaddingValues(bottom = PlaybackMapContentBottomPadding),
        onMapLoaded = { mapLoaded = true },
    ) {
        if (polylinePoints != null) {
            Polyline(
                points = polylinePoints,
                color = FlashpaperColors.SensorMotionYellow,
                width = 9f,
                geodesic = true,
            )
        }

        MarkerComposable(
            pinLabel,
            portrait ?: Unit,
            state = senderMarkerState,
            title = pinLabel,
            contentDescription = pinLabel,
            anchor = Offset(0.5f, 1.0f),
        ) {
            SenderPhotoPinBadge(
                senderName = senderName,
                avatarBitmap = portrait,
            )
        }
    }
}

/**
 * Graceful offline / missing-API-key stylized dark map fallback that faithfully visualizes
 * Street vs Satellite styling, all 15 zoom stops, 3D tilt perspective pitch, geodesic yellow
 * connector line to the viewer, and the circular sender portrait pin.
 */
@Composable
private fun OfflineStylizedPlaybackMap(
    senderLat: Double,
    senderLon: Double,
    senderName: String?,
    portrait: Bitmap?,
    viewerLat: Double?,
    viewerLon: Double?,
    controlState: PlaybackMapControlState,
    liveTiltDegrees: MutableFloatState,
    isDraggingTilt: MutableState<Boolean>,
) {
    val density = LocalDensity.current
    val zoomScale = remember(controlState.zoom) {
        val norm = (controlState.zoom.googleZoom - PlaybackMapZoom.MIN_GOOGLE_ZOOM) /
            (PlaybackMapZoom.MAX_GOOGLE_ZOOM - PlaybackMapZoom.MIN_GOOGLE_ZOOM)
        0.55f + norm * 2.1f
    }
    val bearingDeg = controlState.effectiveBearingDegrees
    val riverPath = remember { Path() }
    val geodesicPath = remember { Path() }
    val riverStroke = remember(zoomScale) {
        Stroke(width = (14f * zoomScale).coerceIn(8f, 28f), cap = StrokeCap.Round)
    }
    val geodesicStroke = remember(density) {
        Stroke(width = with(density) { 3.dp.toPx() }, cap = StrokeCap.Round)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (controlState.isSatellite) SatelliteBackgroundBrush else StreetBackgroundBrush),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val pitchDeg = if (isDraggingTilt.value) {
                        liveTiltDegrees.floatValue
                    } else {
                        controlState.effectivePitchDegrees
                    }
                    rotationX = pitchDeg * 0.55f
                    rotationZ = -bearingDeg * 0.25f
                    cameraDistance = 12f * this.density
                },
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val gridSpacing = (36f * zoomScale).coerceIn(18f, 110f)
            val roadColor = if (controlState.isSatellite) {
                Color(0xFF8BB8A8).copy(alpha = 0.22f)
            } else {
                Color(0xFF6B85A0).copy(alpha = 0.26f)
            }
            val waterColor = if (controlState.isSatellite) {
                Color(0xFF0B354D).copy(alpha = 0.85f)
            } else {
                Color(0xFF0F3D5E).copy(alpha = 0.78f)
            }
            val parkColor = if (controlState.isSatellite) {
                Color(0xFF1B4B34).copy(alpha = 0.62f)
            } else {
                Color(0xFF123F38).copy(alpha = 0.55f)
            }

            // Stylized parks
            drawOval(
                color = parkColor,
                topLeft = Offset(w * 0.08f, h * 0.12f),
                size = Size(w * 0.30f, h * 0.36f),
            )
            drawOval(
                color = parkColor,
                topLeft = Offset(w * 0.64f, h * 0.42f),
                size = Size(w * 0.28f, h * 0.30f),
            )

            // Stylized street grid rotated by coordinate hash
            val angleOffset = (((senderLat + senderLon) * 13.0) % 25.0).toFloat()
            rotate(degrees = -18f + angleOffset, pivot = Offset(w / 2f, h / 2f)) {
                var x = -w
                while (x <= w * 2f) {
                    drawLine(
                        color = roadColor,
                        start = Offset(x, -h),
                        end = Offset(x, h * 2f),
                        strokeWidth = 1.6f,
                    )
                    x += gridSpacing
                }
                var y = -h
                while (y <= h * 2f) {
                    drawLine(
                        color = roadColor,
                        start = Offset(-w, y),
                        end = Offset(w * 2f, y),
                        strokeWidth = 1.6f,
                    )
                    y += gridSpacing
                }
            }

            // Curved river (reuses Path & Stroke)
            riverPath.reset()
            riverPath.moveTo(-w * 0.05f, h * 0.64f)
            riverPath.cubicTo(w * 0.38f, h * 0.84f, w * 0.52f, h * 0.20f, w * 1.05f, h * 0.32f)
            drawPath(
                path = riverPath,
                color = waterColor,
                style = riverStroke,
            )

            // Geodesic yellow connector line when viewer location is known
            if (viewerLat != null && viewerLon != null) {
                val senderPt = if (controlState.framing == MapCameraFraming.BOTH_LOCATIONS) {
                    Offset(w * 0.36f, h * 0.36f)
                } else {
                    Offset(w * 0.5f, h * 0.38f)
                }
                val dLat = (viewerLat - senderLat).toFloat()
                val dLon = (viewerLon - senderLon).toFloat()
                val viewerPt = if (controlState.framing == MapCameraFraming.BOTH_LOCATIONS) {
                    Offset(w * 0.66f, h * 0.50f)
                } else {
                    Offset(
                        x = (senderPt.x + (dLon * 1200f).coerceIn(-w * 0.42f, w * 0.42f)),
                        y = (senderPt.y - (dLat * 1200f).coerceIn(-h * 0.35f, h * 0.35f)),
                    )
                }
                val arcMid = Offset(
                    x = (senderPt.x + viewerPt.x) / 2f,
                    y = min(senderPt.y, viewerPt.y) - 18f,
                )
                geodesicPath.reset()
                geodesicPath.moveTo(senderPt.x, senderPt.y)
                geodesicPath.quadraticTo(arcMid.x, arcMid.y, viewerPt.x, viewerPt.y)
                drawPath(
                    path = geodesicPath,
                    color = FlashpaperColors.SensorMotionYellow,
                    style = geodesicStroke,
                )
                // Viewer blue dot
                drawCircle(Color.White, radius = 6.dp.toPx(), center = viewerPt)
                drawCircle(FlashpaperColors.SelectionBlue, radius = 4.dp.toPx(), center = viewerPt)
            }
        }

        // Centered circular sender portrait pin (shifted slightly up above the 48dp footer)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 64.dp),
            contentAlignment = if (controlState.framing == MapCameraFraming.BOTH_LOCATIONS) {
                Alignment.CenterStart
            } else {
                Alignment.Center
            },
        ) {
            Box(
                modifier = if (controlState.framing == MapCameraFraming.BOTH_LOCATIONS) {
                    Modifier.padding(start = 96.dp)
                } else {
                    Modifier
                },
            ) {
                SenderPhotoPinBadge(
                    senderName = senderName,
                    avatarBitmap = portrait,
                )
            }
        }
    }
}

/**
 * Exact 1:1 port of Apple `SenderPhotoPin` (`PlaybackViewController+MKMapViewDelegate.swift:61-95`):
 * `48×54dp` full-color circular portrait framed by a `3dp` white ring with a seamless bottom
 * pointer tip pointing directly to the sender's GPS coordinate. Falls back to a yellow pin
 * matching Apple's `MKMarkerAnnotationView.markerTintColor = .systemYellow` when no portrait exists.
 */
@Composable
fun SenderPhotoPinBadge(
    senderName: String?,
    modifier: Modifier = Modifier,
    avatarBitmap: Bitmap? = null,
) {
    val hasPhoto = avatarBitmap != null
    val pinLabel = senderName?.trim()?.takeIf { it.isNotEmpty() && it != "-" } ?: "Sender"
    val pinRingColor = if (hasPhoto) Color.White else FlashpaperColors.SensorMotionYellow
    val avatarImage = remember(avatarBitmap) { avatarBitmap?.asImageBitmap() }
    val pointerPath = remember { Path() }

    Box(
        modifier = modifier
            .size(width = 48.dp, height = 54.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = pinLabel
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        // White (or yellow fallback) circular housing + seamless pointer tip matching Apple's exact path
        Canvas(modifier = Modifier.fillMaxSize()) {
            val scaleX = size.width / 48f
            val scaleY = size.height / 54f

            // Drop shadow silhouette
            drawCircle(
                color = Color.Black.copy(alpha = 0.28f),
                radius = 24f * scaleX,
                center = Offset(24f * scaleX, 26f * scaleY),
            )
            // Main circle
            drawCircle(
                color = pinRingColor,
                radius = 24f * scaleX,
                center = Offset(24f * scaleX, 24f * scaleY),
            )
            // Seamless pointer tip: (15,45) -> (23,53) quad(24,54) (25,53) -> (33,45)
            pointerPath.reset()
            pointerPath.moveTo(15f * scaleX, 45f * scaleY)
            pointerPath.lineTo(23f * scaleX, 53f * scaleY)
            pointerPath.quadraticTo(24f * scaleX, 54f * scaleY, 25f * scaleX, 53f * scaleY)
            pointerPath.lineTo(33f * scaleX, 45f * scaleY)
            pointerPath.close()
            drawPath(path = pointerPath, color = pinRingColor)
        }

        // Circular portrait inset by 3dp on all sides (42dp diameter)
        Box(
            modifier = Modifier
                .padding(top = 3.dp)
                .size(42.dp)
                .clip(CircleShape)
                .background(
                    if (hasPhoto) FlashpaperColors.SurfaceElevatedDark else FlashpaperColors.SensorMotionYellow,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarImage != null) {
                Image(
                    bitmap = avatarImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

/**
 * Floating glass map control overlay with exact 1:1 Apple `MapViewOverlay` geometry:
 * - Left column (`14dp` from top, `20dp` from left, `10dp` vertical spacing, capped above footer):
 *   1. Layer toggle (`48×48dp` glass circle: Street ↔ Satellite)
 *   2. 3D Glass Tilt Pill (`48×48dp` ↔ `48×144dp` critically damped spring, live vertical `0°..67.5°` angle slider!)
 * - Right column (`14dp` from top, `20dp` from right, `10dp` vertical spacing):
 *   1. People / Sender framing toggle (`48×48dp` glass circle) positioned DIRECTLY ABOVE zoom!
 *   2. Stacked Zoom Glass Capsule (`48×96dp`: `+` on top, `-` on bottom, 15 discrete stops!)
 */
@Composable
fun PlaybackMapOverlay(
    state: PlaybackMapControlState,
    reduceMotion: Boolean,
    haptics: HapticsEngine?,
    onToggleSatellite: () -> Unit,
    onToggle3d: () -> Unit,
    onUpdateTilt: (Float) -> Unit,
    onToggleFraming: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    modifier: Modifier = Modifier,
    liveTiltDegrees: MutableFloatState? = null,
    isDraggingTilt: MutableState<Boolean>? = null,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(top = 14.dp, start = 20.dp, end = 20.dp, bottom = 62.dp),
    ) {
        // Left Column: Layer Toggle + Expandable 3D Glass Tilt Slider
        Column(
            modifier = Modifier.align(Alignment.TopStart),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MapGlassIconButton(
                icon = if (state.isSatellite) Icons.Rounded.Map else Icons.Rounded.Public,
                contentDescription = state.layerAccessibilityLabel,
                enabled = true,
                onClick = {
                    haptics?.play(HapticCue.SELECTION)
                    onToggleSatellite()
                },
            )

            MapTiltGlassControl(
                state = state,
                reduceMotion = reduceMotion,
                haptics = haptics,
                onToggle3d = onToggle3d,
                onUpdateTilt = onUpdateTilt,
                liveTiltDegrees = liveTiltDegrees,
                isDraggingTilt = isDraggingTilt,
                modifier = Modifier.weight(1f, fill = false),
            )
        }

        // Right Column: People/Pin Toggle DIRECTLY ABOVE Stacked 15-Level Zoom Capsule (commit 611e7ee!)
        Column(
            modifier = Modifier.align(Alignment.TopEnd),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MapGlassIconButton(
                icon = if (state.isFocusedOnSender) Icons.Rounded.People else Icons.Rounded.Person,
                contentDescription = state.framingAccessibilityLabel,
                enabled = true,
                onClick = {
                    haptics?.play(HapticCue.SELECTION)
                    onToggleFraming()
                },
            )

            StackedZoomGlassCapsule(
                canZoomIn = state.canZoomIn,
                canZoomOut = state.canZoomOut,
                zoomName = if (state.isFocusedOnSender) state.zoom.name else null,
                reduceMotion = reduceMotion,
                haptics = haptics,
                onZoomIn = onZoomIn,
                onZoomOut = onZoomOut,
            )
        }
    }
}

@Composable
private fun MapTiltGlassControl(
    state: PlaybackMapControlState,
    reduceMotion: Boolean,
    haptics: HapticsEngine?,
    onToggle3d: () -> Unit,
    onUpdateTilt: (Float) -> Unit,
    liveTiltDegrees: MutableFloatState?,
    isDraggingTilt: MutableState<Boolean>?,
    modifier: Modifier = Modifier,
) {
    val targetHeight = if (state.isTiltSliderExpanded) 144.dp else 48.dp
    val animatedHeightState = animateDpAsState(
        targetValue = targetHeight,
        animationSpec = if (reduceMotion) {
            snap()
        } else {
            spring(
                dampingRatio = 0.85f,
                stiffness = Spring.StiffnessMediumLow,
            )
        },
        label = "tiltPillHeight",
    )
    val showSlider by remember {
        derivedStateOf { animatedHeightState.value > 64.dp }
    }

    Surface(
        modifier = modifier
            .width(48.dp)
            .layout { measurable, constraints ->
                val minPx = 48.dp.roundToPx().coerceAtMost(constraints.maxHeight)
                val maxPx = animatedHeightState.value
                    .roundToPx()
                    .coerceIn(minPx, constraints.maxHeight.coerceAtLeast(minPx))
                val placeable = measurable.measure(
                    constraints.copy(
                        minHeight = minPx,
                        maxHeight = maxPx,
                    ),
                )
                layout(placeable.width, placeable.height) {
                    placeable.placeRelative(0, 0)
                }
            },
        shape = MapGlassPillShape,
        color = FlashpaperColors.GlassFillDark,
        border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top 48x48 3D/2D toggle button
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(
                        enabled = state.isTiltEnabled,
                        role = Role.Button,
                        onClickLabel = state.tiltAccessibilityLabel,
                    ) {
                        haptics?.play(HapticCue.SELECTION)
                        onToggle3d()
                    }
                    .semantics {
                        contentDescription = state.tiltAccessibilityLabel
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (state.isTiltSliderExpanded) "2D" else "3D",
                    color = Color.White.copy(alpha = if (state.isTiltEnabled) 1f else 0.35f),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // Live vertical angle slider (0° at top -> maxAllowedTiltDegrees up to 67.5° at bottom)
            if (state.isTiltSliderExpanded && showSlider) {
                VerticalAngleSlider(
                    valueDegrees = state.effectivePitchDegrees,
                    maxDegrees = state.maxAllowedTiltDegrees,
                    accessibilityValue = state.tiltAccessibilityValue,
                    onBeginAdjust = { haptics?.play(HapticCue.SELECTION) },
                    onValueChange = onUpdateTilt,
                    liveTiltDegrees = liveTiltDegrees,
                    isDraggingTilt = isDraggingTilt,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}

@Composable
private fun VerticalAngleSlider(
    valueDegrees: Float,
    maxDegrees: Float,
    accessibilityValue: String,
    onBeginAdjust: () -> Unit,
    onValueChange: (Float) -> Unit,
    liveTiltDegrees: MutableFloatState? = null,
    isDraggingTilt: MutableState<Boolean>? = null,
    modifier: Modifier = Modifier,
) {
    val safeMax = maxDegrees.coerceAtLeast(1f)
    val latestOnBeginAdjust by rememberUpdatedState(onBeginAdjust)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestValueDegrees by rememberUpdatedState(valueDegrees)

    val fallbackTilt = remember { mutableFloatStateOf(valueDegrees) }
    val fallbackDragging = remember { mutableStateOf(false) }
    val tiltState = liveTiltDegrees ?: fallbackTilt
    val draggingState = isDraggingTilt ?: fallbackDragging

    LaunchedEffect(valueDegrees) {
        if (!draggingState.value) {
            tiltState.floatValue = valueDegrees
        }
    }

    Box(
        modifier = modifier
            .semantics {
                contentDescription = "Map angle"
                stateDescription = accessibilityValue
            }
            .pointerInput(safeMax) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    draggingState.value = true
                    latestOnBeginAdjust()

                    fun updateForY(yPx: Float) {
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val trackInset = h / 6f
                        val usable = (h - 2f * trackInset).coerceAtLeast(1f)
                        val norm = ((yPx - trackInset) / usable).coerceIn(0f, 1f)
                        tiltState.floatValue = norm * safeMax
                    }

                    try {
                        updateForY(down.position.y)
                        down.consume()

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) break
                            updateForY(change.position.y)
                            change.consume()
                        }
                    } finally {
                        val finalDeg = tiltState.floatValue
                        draggingState.value = false
                        latestOnValueChange(finalDeg)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val h = size.height
            val cx = size.width / 2f
            val trackInset = h / 6f
            val topY = trackInset
            val bottomY = (h - trackInset).coerceAtLeast(topY + 1f)
            val currentDeg = if (draggingState.value) tiltState.floatValue else latestValueDegrees
            val fraction = (currentDeg / safeMax).coerceIn(0f, 1f)
            val thumbY = topY + (bottomY - topY) * fraction

            drawLine(
                color = Color.White.copy(alpha = 0.75f),
                start = Offset(cx, topY),
                end = Offset(cx, bottomY),
                strokeWidth = 2.5.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = Color.White,
                radius = 5.dp.toPx(),
                center = Offset(cx, thumbY),
            )
        }
    }
}

@Composable
private fun StackedZoomGlassCapsule(
    canZoomIn: Boolean,
    canZoomOut: Boolean,
    zoomName: String?,
    reduceMotion: Boolean,
    haptics: HapticsEngine?,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val zoomInBounce = remember { Animatable(0f) }
    val zoomOutBounce = remember { Animatable(0f) }

    Surface(
        modifier = Modifier
            .width(48.dp)
            .height(96.dp),
        shape = MapGlassPillShape,
        color = FlashpaperColors.GlassFillDark,
        border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        enabled = canZoomIn,
                        role = Role.Button,
                        onClickLabel = "Zoom in",
                    ) {
                        haptics?.play(HapticCue.SELECTION)
                        onZoomIn()
                        if (!reduceMotion) {
                            scope.launch {
                                zoomInBounce.snapTo(0f)
                                zoomInBounce.animateTo(
                                    targetValue = -4f,
                                    animationSpec = tween(durationMillis = 80, easing = FastOutLinearInEasing),
                                )
                                zoomInBounce.animateTo(
                                    targetValue = 0f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessHigh,
                                    ),
                                )
                            }
                        }
                    }
                    .semantics {
                        contentDescription = "Zoom in"
                        if (zoomName != null) stateDescription = zoomName
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = if (canZoomIn) 1f else 0.35f),
                    modifier = Modifier
                        .size(21.dp)
                        .graphicsLayer { translationY = zoomInBounce.value },
                )
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        enabled = canZoomOut,
                        role = Role.Button,
                        onClickLabel = "Zoom out",
                    ) {
                        haptics?.play(HapticCue.SELECTION)
                        onZoomOut()
                        if (!reduceMotion) {
                            scope.launch {
                                zoomOutBounce.snapTo(0f)
                                zoomOutBounce.animateTo(
                                    targetValue = 4f,
                                    animationSpec = tween(durationMillis = 80, easing = FastOutLinearInEasing),
                                )
                                zoomOutBounce.animateTo(
                                    targetValue = 0f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessHigh,
                                    ),
                                )
                            }
                        }
                    }
                    .semantics {
                        contentDescription = "Zoom out"
                        if (zoomName != null) stateDescription = zoomName
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Remove,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = if (canZoomOut) 1f else 0.35f),
                    modifier = Modifier
                        .size(21.dp)
                        .graphicsLayer { translationY = zoomOutBounce.value },
                )
            }
        }
    }
}

@Composable
private fun MapGlassIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .size(48.dp)
            .alpha(if (enabled) 1f else 0.45f),
        shape = CircleShape,
        color = FlashpaperColors.GlassFillDark,
        border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = contentDescription,
                    onClick = onClick,
                )
                .semantics {
                    this.contentDescription = contentDescription
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
