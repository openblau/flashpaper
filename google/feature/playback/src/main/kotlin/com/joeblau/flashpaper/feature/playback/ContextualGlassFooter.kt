package com.joeblau.flashpaper.feature.playback

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.FilterDrama
import androidx.compose.material.icons.rounded.Grain
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.Thunderstorm
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.CaptureActivity
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import java.util.Locale

/**
 * Pure rendered footer content for [ContextualGlassFooter], mirroring `PlaybackLocationView`
 * (`MapViewOverlay.swift:29-170`) with 8-state graceful collapse, width-aware compaction,
 * strict location privacy guards, and complete TalkBack labeling.
 */
data class PlaybackFooterContent(
    val headline: String,
    val headlineCompact: String? = null,
    val details: String? = null,
    val detailsCompact: String? = null,
    val weatherOnHeadline: Boolean = false,
    val weatherOnDetails: Boolean = false,
    val weatherSymbol: String? = null,
    val accessibilityLabel: String,
) {
    val isSingleLine: Boolean
        get() = details.isNullOrBlank()
}

/**
 * Pure Kotlin formatter composing contextual glass playback footer lines across all 8
 * `motion × map × weather` combinations while enforcing exact privacy invariants:
 * - Never displays [PlaybackMetadata.placeName] unless exact WGS-84 GPS coordinates are present and valid.
 * - Rejects `"-"` sentinel addresses.
 * - Never computes distance from [PlaybackMetadata.weatherArea] (coarse ~11 km grid cell).
 * - Promotes the first available detail onto the headline line when neither activity nor city is present.
 * - Provides both full (`"72° and clear · 1.8 mi away · Just now"`) and compact (`"72° · 1.8 mi away · Just now"`)
 *   variants so long weather descriptions never crowd out distance or relative time.
 */
object PlaybackFooterFormatter {
    const val JUST_NOW_THRESHOLD_MS: Long = 10_000L
    const val MINIMUM_SCALE_FACTOR: Float = 0.8f

    fun isValidCoordinate(latitude: Double?, longitude: Double?): Boolean =
        latitude != null &&
            longitude != null &&
            latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0

    /**
     * Returns trimmed place name ONLY when [metadata] carries valid exact shared GPS coordinates
     * and the place string is non-empty and not `"-"`.
     */
    fun sanitizeSharedCity(metadata: PlaybackMetadata): String? {
        if (!isValidCoordinate(metadata.latitude, metadata.longitude)) return null
        val trimmed = metadata.placeName?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "-") return null
        return trimmed
    }

    /** Exact Apple `FlashActivity.description` mapping. */
    fun activityDescription(activity: CaptureActivity): String = when (activity) {
        CaptureActivity.STATIONARY -> "Stationary"
        CaptureActivity.WALKING -> "Walking"
        CaptureActivity.RUNNING -> "Running"
        CaptureActivity.CYCLING -> "Cycling"
        CaptureActivity.AUTOMOTIVE -> "In a vehicle"
    }

    /**
     * Exact Apple headline title matrix:
     * - `(AUTOMOTIVE, city?)` -> `"Riding through $city"`
     * - `(activity?, city?)` -> `"${activityDescription(activity)} in $city"`
     * - `(activity?, null)` -> `activityDescription(activity)`
     * - `(null, city)` -> `city`
     * - `(null, null)` -> `null`
     */
    fun composeTitle(activity: CaptureActivity?, sharedCity: String?): String? = when {
        activity == CaptureActivity.AUTOMOTIVE && sharedCity != null -> "Riding through $sharedCity"
        activity != null && sharedCity != null -> "${activityDescription(activity)} in $sharedCity"
        activity != null -> activityDescription(activity)
        sharedCity != null -> sharedCity
        else -> null
    }

    /**
     * Computes `"<dist> away"` ONLY when both sender exact coordinates and viewer coordinates
     * are valid WGS-84 coordinates. Uses [Formatters.haversineMeters] and [Formatters.formatDistance].
     */
    fun composeDistanceAway(
        senderLatitude: Double?,
        senderLongitude: Double?,
        viewerLatitude: Double?,
        viewerLongitude: Double?,
        useImperialDistance: Boolean = true,
    ): String? {
        if (!isValidCoordinate(senderLatitude, senderLongitude)) return null
        if (!isValidCoordinate(viewerLatitude, viewerLongitude)) return null
        val meters = Formatters.haversineMeters(
            senderLatitude!!,
            senderLongitude!!,
            viewerLatitude!!,
            viewerLongitude!!,
        )
        val formatted = Formatters.formatDistance(meters, useImperial = useImperialDistance)
        return formatted.takeIf { it.isNotEmpty() }?.let { "$it away" }
    }

    /**
     * Formats capture relative time via [Formatters.formatRelativeTime], guaranteeing `"Just now"`
     * within the initial capture window.
     */
    fun composeRelativeTime(
        capturedAtEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val elapsedMs = nowEpochMs - capturedAtEpochMs
        if (elapsedMs < JUST_NOW_THRESHOLD_MS) return "Just now"
        return Formatters.formatRelativeTime(capturedAtEpochMs, nowEpochMs)
    }

    /**
     * Composes the full [PlaybackFooterContent] from [metadata], optional [weather] reading,
     * and optional viewer GPS coordinates. Returns `null` when [metadata] is `null`.
     */
    fun compose(
        metadata: PlaybackMetadata?,
        weather: FlashWeather? = null,
        viewerLatitude: Double? = null,
        viewerLongitude: Double? = null,
        useFahrenheit: Boolean = defaultUseFahrenheit(),
        useImperialDistance: Boolean = defaultUseImperialDistance(),
        nowEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackFooterContent? {
        if (metadata == null) return null

        val sharedCity = sanitizeSharedCity(metadata)
        val title = composeTitle(metadata.activity, sharedCity)
        val distanceMeters = if (
            isValidCoordinate(metadata.latitude, metadata.longitude) &&
            isValidCoordinate(viewerLatitude, viewerLongitude)
        ) {
            Formatters.haversineMeters(
                metadata.latitude!!,
                metadata.longitude!!,
                viewerLatitude!!,
                viewerLongitude!!,
            )
        } else {
            null
        }

        val distanceText = distanceMeters?.let { meters ->
            Formatters.formatDistance(meters, useImperial = useImperialDistance)
                .takeIf { it.isNotEmpty() }
                ?.let { "$it away" }
        }
        val timeText = composeRelativeTime(metadata.capturedAtEpochMs, nowEpochMs)

        val tempText = weather?.formattedTemperature(useFahrenheit)
        val cleanCondition = weather?.conditionDescription?.trim()?.takeIf { it.isNotEmpty() }
        val conditionsText = when {
            tempText != null && cleanCondition != null ->
                "$tempText and ${cleanCondition.lowercase(Locale.getDefault())}"
            tempText != null -> tempText
            else -> null
        }

        val detailParts = mutableListOf<String>()
        if (conditionsText != null) detailParts.add(conditionsText)
        if (distanceText != null) detailParts.add(distanceText)
        detailParts.add(timeText)

        val firstLine: String
        val remainingParts: List<String>
        if (title != null) {
            firstLine = title
            remainingParts = detailParts
        } else {
            firstLine = detailParts.first()
            remainingParts = detailParts.drop(1)
        }

        val secondLine = remainingParts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val a11yLabel = (listOf(firstLine) + remainingParts).joinToString(", ")

        val hasWeatherDisplay = weather != null && tempText != null
        val weatherOnHeadline = hasWeatherDisplay && title == null
        val weatherOnDetails = hasWeatherDisplay && title != null

        val headlineCompact = if (weatherOnHeadline && tempText != null) tempText else null
        val detailsCompact = if (weatherOnDetails && tempText != null) {
            (listOf(tempText) + remainingParts.drop(1)).joinToString(" · ")
        } else {
            null
        }

        return PlaybackFooterContent(
            headline = firstLine,
            headlineCompact = headlineCompact,
            details = secondLine,
            detailsCompact = detailsCompact,
            weatherOnHeadline = weatherOnHeadline,
            weatherOnDetails = weatherOnDetails,
            weatherSymbol = weather?.conditionSymbol,
            accessibilityLabel = a11yLabel,
        )
    }

    /** Maps Google Weather / Apple SF Symbol names onto Material Rounded icons. */
    fun weatherIconForSymbol(symbol: String?): ImageVector = when (symbol) {
        "sun.max.fill" -> Icons.Rounded.WbSunny
        "moon.stars.fill" -> Icons.Rounded.NightsStay
        "cloud.sun.fill" -> Icons.Rounded.FilterDrama
        "cloud.moon.fill" -> Icons.Rounded.NightsStay
        "cloud.fill" -> Icons.Rounded.Cloud
        "wind" -> Icons.Rounded.Air
        "cloud.rain.fill", "cloud.heavyrain.fill" -> Icons.Rounded.WaterDrop
        "cloud.snow.fill" -> Icons.Rounded.AcUnit
        "cloud.hail.fill" -> Icons.Rounded.Grain
        "cloud.bolt.rain.fill" -> Icons.Rounded.Thunderstorm
        "cloud.fog.fill" -> Icons.Rounded.Cloud
        else -> Icons.Rounded.FilterDrama
    }

    fun defaultUseFahrenheit(locale: Locale = Locale.getDefault()): Boolean =
        locale.country.uppercase(Locale.US) in FAHRENHEIT_COUNTRIES

    fun defaultUseImperialDistance(locale: Locale = Locale.getDefault()): Boolean =
        locale.country.uppercase(Locale.US) in IMPERIAL_DISTANCE_COUNTRIES

    private val FAHRENHEIT_COUNTRIES = setOf("US", "BS", "BZ", "KY", "PW", "FM", "MH", "LR")
    private val IMPERIAL_DISTANCE_COUNTRIES = setOf("US", "GB", "LR", "MM")
}

private const val WEATHER_INLINE_ID = "weather_icon"
private val FooterPillShape = RoundedCornerShape(18.dp)
private val FooterHeadlineStyle = TextStyle(
    color = Color.White,
    fontSize = 14.sp,
    fontWeight = FontWeight.SemiBold,
    textAlign = TextAlign.Center,
    lineHeight = 17.sp,
)
private val FooterDetailsStyle = TextStyle(
    color = Color.White.copy(alpha = 0.85f),
    fontSize = 12.sp,
    fontWeight = FontWeight.Medium,
    textAlign = TextAlign.Center,
    lineHeight = 15.sp,
)

/**
 * Translucent contextual glass playback footer mirroring `PlaybackLocationView`
 * (`MapViewOverlay.swift:29-170`):
 * - `48dp` height, `18dp` rounded glass pill floating `8dp` above the bottom safe area.
 * - Renders activity + shared place on the top line, and inline weather icon + temperature/condition
 *   + distance away + relative time on the bottom line, collapsing cleanly across all 8 states.
 * - Automatically compacts long weather descriptions (`"72° and partly cloudy"` -> `"72°"`) when
 *   available width would otherwise squeeze out distance or time, while preserving the full reading
 *   for TalkBack.
 * - Supports optional tap-to-toggle map overlay (`onToggleMap`); when `null`, touches pass
 *   through unimpeded to `PlaybackCardStack`.
 */
@Composable
fun ContextualGlassFooter(
    metadata: PlaybackMetadata?,
    weather: FlashWeather?,
    viewerLatitude: Double?,
    viewerLongitude: Double?,
    modifier: Modifier = Modifier,
    useFahrenheit: Boolean = remember { PlaybackFooterFormatter.defaultUseFahrenheit() },
    useImperialDistance: Boolean = remember { PlaybackFooterFormatter.defaultUseImperialDistance() },
    nowEpochMs: Long? = null,
    haptics: HapticsEngine? = null,
    onToggleMap: (() -> Unit)? = null,
) {
    val effectiveNowEpochMs = nowEpochMs ?: remember(metadata?.capturedAtEpochMs) {
        val now = System.currentTimeMillis()
        val captured = metadata?.capturedAtEpochMs ?: now
        if (now - captured < 60_000L) now else (now / 60_000L) * 60_000L
    }

    val content = remember(
        metadata,
        weather,
        viewerLatitude,
        viewerLongitude,
        useFahrenheit,
        useImperialDistance,
        effectiveNowEpochMs,
    ) {
        PlaybackFooterFormatter.compose(
            metadata = metadata,
            weather = weather,
            viewerLatitude = viewerLatitude,
            viewerLongitude = viewerLongitude,
            useFahrenheit = useFahrenheit,
            useImperialDistance = useImperialDistance,
            nowEpochMs = effectiveNowEpochMs,
        )
    } ?: return

    val clickableModifier = if (onToggleMap != null) {
        Modifier
            .clip(FooterPillShape)
            .clickable(
                role = Role.Button,
                onClickLabel = "Toggle map overlay",
            ) {
                haptics?.play(HapticCue.SELECTION)
                onToggleMap()
            }
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = content.accessibilityLabel
            }
    } else {
        Modifier.clearAndSetSemantics {
            contentDescription = content.accessibilityLabel
        }
    }

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    var availableWidthPx by remember { mutableFloatStateOf(0f) }

    val weatherIcon = remember(content.weatherSymbol) {
        PlaybackFooterFormatter.weatherIconForSymbol(content.weatherSymbol)
    }
    val iconAllowancePx = with(density) { 18.dp.toPx() }

    val resolvedHeadline = remember(content.headline, content.headlineCompact, availableWidthPx) {
        val compact = content.headlineCompact
        if (!content.weatherOnHeadline || compact == null || availableWidthPx <= 0f) {
            content.headline
        } else {
            val measured = textMeasurer.measure(
                text = content.headline,
                style = FooterHeadlineStyle,
                maxLines = 1,
            ).size.width + iconAllowancePx
            if (measured * PlaybackFooterFormatter.MINIMUM_SCALE_FACTOR <= availableWidthPx) {
                content.headline
            } else {
                compact
            }
        }
    }

    val resolvedDetails = remember(content.details, content.detailsCompact, availableWidthPx) {
        val full = content.details ?: return@remember null
        val compact = content.detailsCompact
        if (!content.weatherOnDetails || compact == null || availableWidthPx <= 0f) {
            full
        } else {
            val measured = textMeasurer.measure(
                text = full,
                style = FooterDetailsStyle,
                maxLines = 1,
            ).size.width + iconAllowancePx
            if (measured * PlaybackFooterFormatter.MINIMUM_SCALE_FACTOR <= availableWidthPx) {
                full
            } else {
                compact
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .then(clickableModifier),
        shape = FooterPillShape,
        color = FlashpaperColors.GlassFillDark,
        border = BorderStroke(0.75.dp, FlashpaperColors.GlassStrokeDark),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp)
                .onSizeChanged { availableWidthPx = it.width.toFloat() },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                FooterLineText(
                    text = resolvedHeadline,
                    style = FooterHeadlineStyle,
                    showWeatherIcon = content.weatherOnHeadline,
                    weatherIcon = weatherIcon,
                    iconTint = Color.White,
                    iconSizeSp = 14f,
                )

                if (!resolvedDetails.isNullOrBlank()) {
                    FooterLineText(
                        text = resolvedDetails,
                        style = FooterDetailsStyle,
                        showWeatherIcon = content.weatherOnDetails,
                        weatherIcon = weatherIcon,
                        iconTint = Color.White.copy(alpha = 0.85f),
                        iconSizeSp = 12f,
                    )
                }
            }
        }
    }
}

@Composable
private fun FooterLineText(
    text: String,
    style: TextStyle,
    showWeatherIcon: Boolean,
    weatherIcon: ImageVector,
    iconTint: Color,
    iconSizeSp: Float,
) {
    if (!showWeatherIcon) {
        Text(
            text = text,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }

    val annotated = remember(text) {
        buildAnnotatedString {
            appendInlineContent(WEATHER_INLINE_ID, "[weather]")
            append(" ")
            append(text)
        }
    }
    val inlineContent = remember(weatherIcon, iconTint, iconSizeSp) {
        mapOf(
            WEATHER_INLINE_ID to InlineTextContent(
                placeholder = Placeholder(
                    width = (iconSizeSp + 2f).sp,
                    height = (iconSizeSp + 1f).sp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                ),
            ) {
                Icon(
                    imageVector = weatherIcon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(iconSizeSp.dp),
                )
            },
        )
    }

    Text(
        text = annotated,
        inlineContent = inlineContent,
        style = style,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}
