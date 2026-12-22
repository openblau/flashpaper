package com.joeblau.flashpaper.feature.messages

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import com.joeblau.flashpaper.core.camera.MediaOverlayCompositor
import com.joeblau.flashpaper.core.editor.CameraEditorPanelMetrics
import com.joeblau.flashpaper.core.editor.SongBadgeMetrics
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.music.MusicUrlSecurity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Supported canonical URL representations for ephemeral Messages companion flashes.
 * Never carries a file path, caption, or Flashpaper account ID.
 */
enum class FlashLinkFormat {
    /** Canonical Android App Link: `https://flashpaper.joeblau.com/flash/v1/<uuid>` */
    ANDROID_APP_LINK,

    /** Custom scheme deep link: `flashpaper://flash?v=1&id=<uuid>` */
    CUSTOM_SCHEME,

    /** Cross-platform iMessage canonical link: `https://flashpaper.joeblau.com/#flash/1/<UUID>` */
    APPLE_CANONICAL_FRAGMENT,
}

/**
 * Validated ephemeral flash link parsed from an incoming App Link, custom URI, or iMessage URL.
 */
data class ParsedFlashLink(
    val id: UUID,
    val version: Int = FlashMessageLink.FORMAT_VERSION,
    val format: FlashLinkFormat,
    val canonicalAppLink: String = FlashMessageLink.encodeAppLink(id),
    val shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
)

/**
 * Descriptor for an outgoing Messages companion flash mirroring `FlashMessage.make(_:id:)`
 * in `apple/FlashpaperMessages/FlashMessage.swift`.
 */
data class FlashMessagePayload(
    val id: UUID,
    val version: Int = FlashMessageLink.FORMAT_VERSION,
    val mediaType: CaptureMediaType,
    val localFile: File,
    val linkUrl: String,
    val customSchemeUrl: String,
    val appleCompatibleUrl: String,
    val summaryText: String,
    val caption: String,
    val accessibilityLabel: String,
    val mimeType: String,
    val shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
)

/**
 * Device-local conversation/thread identity mirroring `FlashThread` in `FlashMessage.swift`.
 * Participant & thread identifiers are strictly device-local and must NEVER be treated
 * as Flashpaper account identifiers.
 */
data class FlashThread(
    val local: UUID,
    val others: Set<UUID> = emptySet(),
    val conversationKey: String? = null,
)

object FlashConversationIdentity {
    fun key(
        routeKind: String,
        callingPackage: String?,
        suppliedConversationKey: String?,
        anonymousIntentId: UUID,
    ): String {
        val verifiedHost = callingPackage?.trim()?.takeIf { it.isNotEmpty() }
        if (verifiedHost == null) {
            val suppliedSuffix = suppliedConversationKey?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { ":$it" }
                .orEmpty()
            return "$routeKind:unverified-$anonymousIntentId$suppliedSuffix"
        }
        val conversation = suppliedConversationKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: "anonymous-$anonymousIntentId"
        return "$routeKind:$verifiedHost:$conversation"
    }
}

/**
 * Exact 1:1 port of `FlashMessage.swift` extended with Android verified App Link and
 * custom-scheme encoding/parsing.
 *
 * Security invariants:
 * - Embeds ONLY format version (`1`) and a random RFC 4122 UUID.
 * - NEVER embeds local file paths, captions, music titles, or Flashpaper account IDs.
 * - Strictly rejects non-HTTPS web URLs, arbitrary hosts, `file://` URLs, unsupported
 *   format versions, extra query parameters, path traversal, and malformed UUIDs.
 */
object FlashMessageLink {
    const val FORMAT_VERSION: Int = 1
    const val CANONICAL_HOST: String = Constants.INVITE_HOST
    const val CANONICAL_PATH_PREFIX: String = Constants.FLASH_LINK_PATH_PREFIX
    const val APPLE_CANONICAL_HOST: String = "flashpaper.joeblau.com"
    const val CUSTOM_SCHEME: String = "flashpaper"
    const val CUSTOM_HOST: String = "flash"
    const val DEFAULT_SHOULD_EXPIRE: Boolean = true

    const val SUMMARY_PHOTO: String = "Photo flash"
    const val SUMMARY_VIDEO: String = "Video flash"
    const val CAPTION_SUFFIX: String = " · Tap to open"
    const val ACCESSIBILITY_PHOTO: String = "Flashpaper photo. Tap to open or reply."
    const val ACCESSIBILITY_VIDEO: String = "Flashpaper video. Tap to open or reply."

    const val EXTRA_FLASH_LINK: String = "com.joeblau.flashpaper.extra.FLASH_LINK"
    const val EXTRA_SHOULD_EXPIRE: String = "com.joeblau.flashpaper.extra.SHOULD_EXPIRE"
    const val EXTRA_MEDIA_TYPE: String = "com.joeblau.flashpaper.extra.MEDIA_TYPE"
    const val EXTRA_MEDIA_URI: String = "com.joeblau.flashpaper.extra.MEDIA_URI"
    const val EXTRA_CONVERSATION_KEY: String = "com.joeblau.flashpaper.extra.CONVERSATION_KEY"

    private val STRICT_UUID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
    )

    /** Encodes the canonical Android App Link: `https://flashpaper.joeblau.com/flash/v1/<uuid>`. */
    fun encodeAppLink(id: UUID = UUID.randomUUID()): String =
        "https://$CANONICAL_HOST${CANONICAL_PATH_PREFIX}v$FORMAT_VERSION/$id"

    /** Encodes the custom-scheme deep link: `flashpaper://flash?v=1&id=<uuid>`. */
    fun encodeCustomScheme(id: UUID = UUID.randomUUID()): String =
        "$CUSTOM_SCHEME://$CUSTOM_HOST?v=$FORMAT_VERSION&id=$id"

    /** Encodes Apple's exact `FlashMessage.swift` URL: `https://flashpaper.joeblau.com/#flash/1/<UUID>`. */
    fun encodeAppleCanonicalLink(id: UUID = UUID.randomUUID()): String =
        "https://$APPLE_CANONICAL_HOST/#flash/$FORMAT_VERSION/${id.toString().uppercase(Locale.US)}"

    /**
     * Strictly parses and validates [rawUrl] against the 3 canonical ephemeral flash formats.
     * Returns `null` for any unexpected host, scheme, version, query parameter, or malformed UUID.
     */
    fun parse(rawUrl: String?): ParsedFlashLink? {
        if (rawUrl == null || rawUrl.isEmpty() || rawUrl != rawUrl.trim()) return null
        val uri = try {
            URI(rawUrl)
        } catch (_: Throwable) {
            return null
        }

        if (uri.rawUserInfo != null || uri.port != -1) return null
        val scheme = uri.scheme ?: return null

        return when {
            scheme.equals("https", ignoreCase = true) -> parseHttpsLink(rawUrl, uri)
            scheme.equals(CUSTOM_SCHEME, ignoreCase = true) -> parseCustomSchemeLink(uri)
            else -> null
        }
    }

    /** Convenience extractor mirroring `FlashMessage.identifier(_:)`. */
    fun identifier(rawUrl: String?): UUID? = parse(rawUrl)?.id

    /** Returns true iff [rawUrl] is a strictly valid format-v1 ephemeral flash link. */
    fun isValid(rawUrl: String?): Boolean = parse(rawUrl) != null

    /**
     * Builds the complete outgoing [FlashMessagePayload] mirroring `FlashMessage.make(_:id:)`.
     */
    fun makePayload(
        media: FlashMedia,
        id: UUID = UUID.randomUUID(),
    ): FlashMessagePayload {
        val mediaType = media.mediaType
        val summary = when (mediaType) {
            CaptureMediaType.PHOTO -> SUMMARY_PHOTO
            CaptureMediaType.VIDEO -> SUMMARY_VIDEO
        }
        val accessibility = when (mediaType) {
            CaptureMediaType.PHOTO -> ACCESSIBILITY_PHOTO
            CaptureMediaType.VIDEO -> ACCESSIBILITY_VIDEO
        }
        val mimeType = when (mediaType) {
            CaptureMediaType.PHOTO -> "image/jpeg"
            CaptureMediaType.VIDEO -> "video/mp4"
        }
        return FlashMessagePayload(
            id = id,
            version = FORMAT_VERSION,
            mediaType = mediaType,
            localFile = media.file,
            linkUrl = encodeAppLink(id),
            customSchemeUrl = encodeCustomScheme(id),
            appleCompatibleUrl = encodeAppleCanonicalLink(id),
            summaryText = summary,
            caption = "$summary$CAPTION_SUFFIX",
            accessibilityLabel = accessibility,
            mimeType = mimeType,
            shouldExpire = DEFAULT_SHOULD_EXPIRE,
        )
    }

    private fun parseHttpsLink(rawUrl: String, uri: URI): ParsedFlashLink? {
        val host = uri.host?.lowercase(Locale.US) ?: return null
        // iPhone links share the host but carry the ID in the fragment. Links sent by build 33 use the legacy host.
        val isAppLinkPath = uri.rawPath?.startsWith(CANONICAL_PATH_PREFIX) == true
        if (isAppLinkPath && (host == CANONICAL_HOST || host == Constants.LEGACY_INVITE_HOST)) {
            if (uri.rawQuery != null || uri.rawFragment != null) return null
            val rawPath = uri.rawPath ?: return null
            val prefix = "${CANONICAL_PATH_PREFIX}v$FORMAT_VERSION/"
            if (!rawPath.startsWith(prefix)) return null
            val idPart = rawPath.removePrefix(prefix)
            if (idPart.contains('/')) return null
            val uuid = parseStrictUuid(idPart) ?: return null
            return ParsedFlashLink(
                id = uuid,
                version = FORMAT_VERSION,
                format = FlashLinkFormat.ANDROID_APP_LINK,
                canonicalAppLink = encodeAppLink(uuid),
                shouldExpire = DEFAULT_SHOULD_EXPIRE,
            )
        }

        if (host == APPLE_CANONICAL_HOST) {
            if (uri.rawQuery != null || uri.rawPath != "/") return null
            val fragment = uri.rawFragment ?: return null
            val expectedPrefix = "flash/$FORMAT_VERSION/"
            if (!fragment.startsWith(expectedPrefix)) return null
            val idPart = fragment.removePrefix(expectedPrefix)
            if (idPart.contains('/')) return null
            val uuid = parseStrictUuid(idPart) ?: return null
            // Mirror Apple's exact absoluteString equality invariant (no extraneous slashes/queries).
            val expectedExact = "https://$APPLE_CANONICAL_HOST/#flash/$FORMAT_VERSION/$idPart"
            if (!rawUrl.equals(expectedExact, ignoreCase = true)) return null
            return ParsedFlashLink(
                id = uuid,
                version = FORMAT_VERSION,
                format = FlashLinkFormat.APPLE_CANONICAL_FRAGMENT,
                canonicalAppLink = encodeAppLink(uuid),
                shouldExpire = DEFAULT_SHOULD_EXPIRE,
            )
        }

        return null
    }

    private fun parseCustomSchemeLink(uri: URI): ParsedFlashLink? {
        if (!uri.host.equals(CUSTOM_HOST, ignoreCase = true)) return null
        if (!uri.rawPath.isNullOrEmpty() || uri.rawFragment != null) return null
        val params = MusicUrlSecurity.parseRawQuery(uri.rawQuery)
        if (params.size != 2) return null
        val keys = params.map { it.first }.toSet()
        if (keys != setOf("v", "id")) return null
        val versionValue = params.first { it.first == "v" }.second
        if (versionValue != FORMAT_VERSION.toString()) return null
        val idValue = params.first { it.first == "id" }.second
        val uuid = parseStrictUuid(idValue) ?: return null
        return ParsedFlashLink(
            id = uuid,
            version = FORMAT_VERSION,
            format = FlashLinkFormat.CUSTOM_SCHEME,
            canonicalAppLink = encodeAppLink(uuid),
            shouldExpire = DEFAULT_SHOULD_EXPIRE,
        )
    }

    private fun parseStrictUuid(raw: String): UUID? {
        if (!STRICT_UUID_REGEX.matches(raw)) return null
        return try {
            UUID.fromString(raw)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/**
 * Allowed capture types requested by an external messaging attachment picker.
 */
enum class PickerMediaFilter {
    ALL,
    PHOTO_ONLY,
    VIDEO_ONLY,
}

/**
 * Parsed entry route for [FlashMessagesActivity].
 * Pure Kotlin so intent routing & validation can be exhaustively JVM unit-tested.
 */
sealed interface FlashIncomingRoute {
    /** Launched from Google Messages / Android RCS attachment picker (`ACTION_GET_CONTENT` / `ACTION_PICK`). */
    data class AttachmentPicker(
        val filter: PickerMediaFilter = PickerMediaFilter.ALL,
        val threadKey: String? = null,
    ) : FlashIncomingRoute

    /** Launched to view a received flash (via verified App Link, custom scheme, or explicit viewer intent). */
    data class OpenReceivedFlash(
        val link: ParsedFlashLink?,
        val mediaUriString: String?,
        val mediaTypeHint: CaptureMediaType?,
        val shouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
    ) : FlashIncomingRoute

    /** Launched directly into companion camera to compose and share an ephemeral flash. */
    data class DirectCompose(
        val threadKey: String? = null,
        val initialErrorMessage: String? = null,
    ) : FlashIncomingRoute
}

/**
 * Pure intent router translating Android intent fields into a validated [FlashIncomingRoute].
 */
object FlashIncomingIntentRouter {
    const val UNAVAILABLE_MEDIA_MESSAGE: String =
        "Open the original in the conversation. You can create a new flash here."

    fun resolve(
        action: String?,
        dataUriString: String?,
        mimeType: String?,
        extraMediaUriString: String? = null,
        extraFlashLink: String? = null,
        extraMediaType: String? = null,
        extraShouldExpire: Boolean = FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
        conversationKey: String? = null,
    ): FlashIncomingRoute {
        when (action) {
            Intent.ACTION_GET_CONTENT,
            Intent.ACTION_PICK,
            -> {
                val filter = when {
                    mimeType.isNullOrBlank() || mimeType == "*/*" -> PickerMediaFilter.ALL
                    mimeType.startsWith("image/", ignoreCase = true) -> PickerMediaFilter.PHOTO_ONLY
                    mimeType.startsWith("video/", ignoreCase = true) -> PickerMediaFilter.VIDEO_ONLY
                    else -> PickerMediaFilter.ALL
                }
                return FlashIncomingRoute.AttachmentPicker(
                    filter = filter,
                    threadKey = conversationKey,
                )
            }

            Intent.ACTION_VIEW -> {
                val parsedLink = FlashMessageLink.parse(dataUriString)
                    ?: FlashMessageLink.parse(extraFlashLink)
                val resolvedMediaUri = extraMediaUriString?.takeIf { isAllowedLocalMediaUri(it) }
                    ?: dataUriString?.takeIf { parsedLink == null && isAllowedLocalMediaUri(it) }
                val typeHint = parseMediaTypeHint(extraMediaType, mimeType)

                if (parsedLink != null || resolvedMediaUri != null) {
                    return FlashIncomingRoute.OpenReceivedFlash(
                        link = parsedLink,
                        mediaUriString = resolvedMediaUri,
                        mediaTypeHint = typeHint,
                        shouldExpire = extraShouldExpire,
                    )
                }

                // Unexpected or invalid deep-link destination -> fall back cleanly to new flash + alert.
                if (!dataUriString.isNullOrBlank()) {
                    return FlashIncomingRoute.DirectCompose(
                        threadKey = conversationKey,
                        initialErrorMessage = UNAVAILABLE_MEDIA_MESSAGE,
                    )
                }
            }
        }

        return FlashIncomingRoute.DirectCompose(threadKey = conversationKey)
    }

    fun resolve(intent: Intent?, callingPackage: String? = null): FlashIncomingRoute {
        if (intent == null) {
            return FlashIncomingRoute.DirectCompose(threadKey = callingPackage)
        }
        val extraUri = intent.getStringExtra(FlashMessageLink.EXTRA_MEDIA_URI)
            ?: @Suppress("DEPRECATION") (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.toString())
        return resolve(
            action = intent.action,
            dataUriString = intent.dataString,
            mimeType = intent.type,
            extraMediaUriString = extraUri,
            extraFlashLink = intent.getStringExtra(FlashMessageLink.EXTRA_FLASH_LINK),
            extraMediaType = intent.getStringExtra(FlashMessageLink.EXTRA_MEDIA_TYPE),
            extraShouldExpire = intent.getBooleanExtra(
                FlashMessageLink.EXTRA_SHOULD_EXPIRE,
                FlashMessageLink.DEFAULT_SHOULD_EXPIRE,
            ),
            conversationKey = intent.getStringExtra(FlashMessageLink.EXTRA_CONVERSATION_KEY),
        )
    }

    /**
     * Accepts a canonical Android `content://` URI without trimming or rewriting it. Remote URLs
     * and path-based `file://` URIs are rejected before media routing or playback.
     */
    fun allowedLocalMediaUri(uriString: String?): String? {
        if (uriString.isNullOrBlank() || uriString != uriString.trim()) return null
        val uri = try {
            URI(uriString)
        } catch (_: Throwable) {
            return null
        }
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        if (uri.rawAuthority.isNullOrBlank() || uri.rawUserInfo != null || uri.port != -1) return null
        return uriString
    }

    fun isAllowedLocalMediaUri(uriString: String?): Boolean = allowedLocalMediaUri(uriString) != null

    /**
     * Returns the external `https://` URI to forward back to a browser when an `ACTION_VIEW`
     * intent arrived with a web URL that is NOT a valid ephemeral Flash link or local media URI
     * (e.g., `https://flashpaper.joeblau.com/` or `https://flashpaper.joeblau.com/privacy/`).
     */
    fun browserFallbackUrl(
        action: String?,
        dataUriString: String?,
        resolvedRoute: FlashIncomingRoute,
    ): String? {
        if (action != Intent.ACTION_VIEW) return null
        if (resolvedRoute !is FlashIncomingRoute.DirectCompose || resolvedRoute.initialErrorMessage == null) return null
        val candidate = dataUriString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = try {
            URI(candidate)
        } catch (_: Throwable) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        return candidate
    }

    private fun parseMediaTypeHint(extra: String?, mimeType: String?): CaptureMediaType? {
        if (!extra.isNullOrBlank()) {
            return when (extra.uppercase(Locale.US)) {
                CaptureMediaType.PHOTO.name -> CaptureMediaType.PHOTO
                CaptureMediaType.VIDEO.name -> CaptureMediaType.VIDEO
                else -> null
            }
        }
        return when {
            mimeType?.startsWith("image/", ignoreCase = true) == true -> CaptureMediaType.PHOTO
            mimeType?.startsWith("video/", ignoreCase = true) == true -> CaptureMediaType.VIDEO
            else -> null
        }
    }
}

/**
 * Exact 1:1 song badge placement contract mirroring `FlashEditor.swift:231-243`:
 * - Photos place `"♫  <song>"` centered at the **top** edge (`18dp` inset).
 * - Videos place `"♫  <song>"` centered at the **bottom** edge (`18dp` inset).
 */
enum class SongPlacementEdge {
    TOP_CENTER,
    BOTTOM_CENTER,
}

object FlashSongPlacement {
    const val EDGE_INSET_DP: Float = SongBadgeMetrics.EDGE_INSET_DP
    const val HORIZONTAL_MARGIN_TOTAL_DP: Float = SongBadgeMetrics.HORIZONTAL_MARGIN_TOTAL_DP
    const val SONG_FONT_SIZE_SP: Float = SongBadgeMetrics.FONT_SIZE_SP
    const val SONG_MAX_LINES: Int = SongBadgeMetrics.MAX_LINES
    const val SONG_PREFIX: String = "♫  "

    fun edgeFor(mediaType: CaptureMediaType): SongPlacementEdge = when (mediaType) {
        CaptureMediaType.PHOTO -> SongPlacementEdge.TOP_CENTER
        CaptureMediaType.VIDEO -> SongPlacementEdge.BOTTOM_CENTER
    }

    fun isSongAtBottom(mediaType: CaptureMediaType): Boolean =
        mediaType == CaptureMediaType.VIDEO

    fun isSongAtBottom(isRecordingVideo: Boolean): Boolean = isRecordingVideo

    fun formatSongOverlayText(song: String?): String? {
        val clean = song?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (clean.startsWith("♫")) clean else "$SONG_PREFIX$clean"
    }

    fun formatCandidateSong(title: String?, artist: String?): String? {
        val parts = listOfNotNull(
            title?.trim()?.takeIf { it.isNotEmpty() },
            artist?.trim()?.takeIf { it.isNotEmpty() },
        )
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    /**
     * Exact top Y coordinate (in pixels) for drawing the song badge on a canvas of height
     * [canvasHeightPx], matching `FlashEditor.swift:241-242`.
     */
    fun computeSongTopYPx(
        canvasHeightPx: Float,
        labelHeightPx: Float,
        edgeInsetPx: Float,
        mediaType: CaptureMediaType,
    ): Float = SongBadgeMetrics.topYPx(
        canvasHeightPx = canvasHeightPx,
        labelHeightPx = labelHeightPx,
        edgeInsetPx = edgeInsetPx,
        atBottom = isSongAtBottom(mediaType),
    )
}

/**
 * Pure geometry helpers mirroring `FlashMedia.editedSize(_:in:)`, `FlashCamera.layoutSubviews()`,
 * and `FlashShutter.layoutSubviews()` for deterministic JVM verification and 1:1 visual parity.
 */
object FlashMediaGeometry {
    const val COMPACT_SHUTTER_DIAMETER_DP: Float = 58f
    const val COMPACT_SHUTTER_BOTTOM_OFFSET_DP: Float = 19f // safe.maxY - 77 -> 77 - 58 = 19dp
    const val EXPANDED_SHUTTER_MAX_DIAMETER_DP: Float = 116f
    const val EXPANDED_INSTRUCTION_MIN_HEIGHT_DP: Float = 170f
    const val EXPANDED_CARD_CORNER_RADIUS_DP: Float = 34f
    const val EXPANDED_MIN_PREVIEW_FRACTION: Float = 0.35f
    const val EXPANDED_CONTROLS_EXTRA_GAP_DP: Float = 18f
    const val PREVIEW_FADE_HEIGHT_DP: Float = 134f
    const val DRAG_HANDLE_EXCLUSION_TOP_DP: Float = 44f
    const val PHOTO_MAX_PIXEL_DIMENSION: Int = 1920
    const val KEYBOARD_SETTLE_MS: Long = 120L

    data class PixelSize(val width: Int, val height: Int)

    data class CropPlacement(
        val targetWidth: Int,
        val targetHeight: Int,
        val sourceOriginX: Float,
        val sourceOriginY: Float,
    )

    /**
     * Exact port of `FlashMedia.editedSize(_:in:)`:
     * Keeps the same center crop as the aspect-fill preview using `AVMakeRect`-equivalent aspect
     * fitting, floored to even pixel dimensions (`>= 2`) required by H.264/HEVC video codecs.
     */
    fun computeCropMatchedSize(
        canvasWidth: Float,
        canvasHeight: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): PixelSize {
        if (sourceWidth <= 0 || sourceHeight <= 0) return PixelSize(2, 2)
        if (!canvasWidth.isFinite() || !canvasHeight.isFinite() || canvasWidth <= 0f || canvasHeight <= 0f) {
            return PixelSize(
                width = max(2, (sourceWidth / 2) * 2),
                height = max(2, (sourceHeight / 2) * 2),
            )
        }
        val scale = min(sourceWidth.toFloat() / canvasWidth, sourceHeight.toFloat() / canvasHeight)
        val fitW = canvasWidth * scale
        val fitH = canvasHeight * scale
        val evenW = max(2, (floor((fitW / 2f).toDouble()) * 2.0).toInt())
        val evenH = max(2, (floor((fitH / 2f).toDouble()) * 2.0).toInt())
        return PixelSize(width = evenW, height = evenH)
    }

    /**
     * Exact port of `FlashMedia.applying(_:)` photo center-crop origin math:
     * `origin = CGPoint(x: (size.width - source.width) / 2, y: (size.height - source.height) / 2)`.
     */
    fun computeCropPlacement(
        canvasWidth: Float,
        canvasHeight: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): CropPlacement {
        val target = computeCropMatchedSize(canvasWidth, canvasHeight, sourceWidth, sourceHeight)
        return CropPlacement(
            targetWidth = target.width,
            targetHeight = target.height,
            sourceOriginX = (target.width - sourceWidth) * 0.5f,
            sourceOriginY = (target.height - sourceHeight) * 0.5f,
        )
    }

    /**
     * Exact port of `FlashCamera.layoutSubviews()` expanded preview height formula.
     * Reserves the same bottom space before the keyboard appears so opening Draw/Music/Text
     * never covers or reframes the bottom of the camera preview.
     */
    fun computeExpandedPreviewHeightDp(
        totalHeightDp: Float,
        viewportWidthDp: Float,
        editorBarHeightDp: Float = CameraEditorPanelMetrics.EDITOR_BAR_HEIGHT_DP,
        measuredImeHeightDp: Float? = null,
        measuredImeWidthDp: Float? = null,
        measuredImeViewportHeightDp: Float? = null,
    ): Float {
        if (!totalHeightDp.isFinite() || totalHeightDp <= 0f) return 0f
        val panelHeight = CameraEditorPanelMetrics.panelHeightDp(
            viewportWidthDp = viewportWidthDp,
            viewportHeightDp = totalHeightDp,
            measuredImeHeightDp = measuredImeHeightDp,
            measuredImeWidthDp = measuredImeWidthDp,
            measuredImeViewportHeightDp = measuredImeViewportHeightDp,
        )
        val controlsHeight = panelHeight + editorBarHeightDp + EXPANDED_CONTROLS_EXTRA_GAP_DP
        return max(totalHeightDp * EXPANDED_MIN_PREVIEW_FRACTION, totalHeightDp - controlsHeight)
    }

    /** Exact port of `FlashShutter.layoutSubviews()` outer circle diameter formula. */
    fun computeShutterDiameterDp(
        expanded: Boolean,
        regionWidthDp: Float,
        regionHeightDp: Float,
    ): Float = if (expanded) {
        minOf(
            EXPANDED_SHUTTER_MAX_DIAMETER_DP,
            regionHeightDp * 0.46f,
            regionWidthDp * 0.36f,
        ).coerceAtLeast(44f)
    } else {
        COMPACT_SHUTTER_DIAMETER_DP
    }

    /** Exact port of `FlashShutter.layoutSubviews()` inner center mark size formula. */
    fun computeShutterMarkSizeDp(
        expanded: Boolean,
        recording: Boolean,
        highlighted: Boolean,
        shutterDiameterDp: Float,
    ): Float = if (recording) {
        shutterDiameterDp * 0.39f
    } else {
        shutterDiameterDp * (if (expanded) 0.81f else 1f) * (if (highlighted) 0.9f else 1f)
    }

    fun shouldShowExpandedInstruction(expanded: Boolean, regionHeightDp: Float): Boolean =
        expanded && regionHeightDp >= EXPANDED_INSTRUCTION_MIN_HEIGHT_DP
}

/**
 * Isolated per-draft ephemeral storage directory mirroring `FlashFiles` in `FlashMedia.swift`.
 *
 * Each capture or edited export receives its own `<cacheDir>/FlashpaperDrafts/<UUID>/` folder
 * so discarding one draft never affects another draft, and orphaned directories older than
 * 24 hours are pruned automatically.
 */
class FlashDraftFiles private constructor(
    val directory: File,
) {
    val photoFile: File
        get() = File(directory, "capture.jpg")

    val editedPhotoFile: File
        get() = File(directory, "edited.jpg")

    val recordingFile: File
        get() = File(directory, "capture.mp4")

    val editedVideoFile: File
        get() = File(directory, "edited.mp4")

    /** Deletes only this draft's isolated directory and its files. */
    fun cleanup(): Boolean = runCatching {
        if (directory.exists()) directory.deleteRecursively() else true
    }.getOrDefault(false)

    companion object {
        const val ROOT_DIR_NAME: String = "FlashpaperDrafts"
        const val STALE_DRAFT_MAX_AGE_MS: Long = 24L * 60L * 60L * 1000L

        fun create(
            cacheRoot: File,
            nowEpochMs: Long = System.currentTimeMillis(),
            id: UUID = UUID.randomUUID(),
        ): FlashDraftFiles {
            val draftsRoot = File(cacheRoot, ROOT_DIR_NAME)
            val draftDir = File(draftsRoot, id.toString())
            if (!draftDir.mkdirs() && !draftDir.isDirectory) {
                throw IllegalStateException("Unable to create isolated draft directory: ${draftDir.absolutePath}")
            }
            pruneStaleDrafts(draftsRoot, exclude = draftDir, nowEpochMs = nowEpochMs)
            return FlashDraftFiles(draftDir)
        }

        fun create(context: Context): FlashDraftFiles = create(context.cacheDir)

        fun pruneStaleDrafts(
            draftsRoot: File,
            exclude: File? = null,
            nowEpochMs: Long = System.currentTimeMillis(),
            maxAgeMs: Long = STALE_DRAFT_MAX_AGE_MS,
        ): Int {
            val children = draftsRoot.listFiles() ?: return 0
            var removed = 0
            for (child in children) {
                if (exclude != null && child.absolutePath == exclude.absolutePath) continue
                val ageMs = nowEpochMs - child.lastModified()
                if (ageMs > maxAgeMs) {
                    if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                        removed += 1
                    }
                }
            }
            return removed
        }
    }
}

/**
 * Captured media item for the Messages companion pipeline mirroring `FlashMedia` in `FlashMedia.swift`.
 */
sealed interface FlashMedia {
    val mediaType: CaptureMediaType
    val file: File
    val draftFiles: FlashDraftFiles?

    data class Photo(
        override val file: File,
        override val draftFiles: FlashDraftFiles? = null,
    ) : FlashMedia {
        override val mediaType: CaptureMediaType = CaptureMediaType.PHOTO
    }

    data class Video(
        val files: FlashDraftFiles,
        override val file: File = files.recordingFile,
    ) : FlashMedia {
        override val mediaType: CaptureMediaType = CaptureMediaType.VIDEO
        override val draftFiles: FlashDraftFiles = files
    }
}

enum class FlashMediaFailure {
    UNREADABLE,
    STORAGE_UNAVAILABLE,
    EXPORT_FAILED,
}

class FlashMediaException(
    val failure: FlashMediaFailure,
    message: String = failure.name,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Crop-matched, metadata-stripped photo & video compositor mirroring `FlashMedia.swift`.
 *
 * Guarantees:
 * - Photos decode upright EXIF orientation, cap max dimension to 1920px, and strip ALL
 *   camera/GPS/location metadata by writing fresh JPEG pixels.
 * - Edited photos center-crop to match the aspect-fill preview canvas (`FlashMediaGeometry.computeCropPlacement`)
 *   before drawing the watermark so an edge of the canvas is an edge of the export.
 * - Unedited videos take a strict zero-reencode fast path.
 * - Edited videos center-crop to the editor aspect and composite the bottom-anchored song
 *   watermark + drawing + caption via [MediaOverlayCompositor.compositeVideoFile] into a fresh
 *   [FlashDraftFiles], preserving the original recording for insertion retry.
 */
object FlashMediaCompositor {
    const val JPEG_QUALITY: Int = MediaOverlayCompositor.DEFAULT_JPEG_QUALITY

    /**
     * Decodes raw JPEG/PNG bytes into an upright, metadata-stripped JPEG capped at the requested
     * pixel dimension (1920px by default).
     * Mirrors `FlashMedia.photoData(_:)`: rejects empty or unreadable bytes with [FlashMediaFailure.UNREADABLE].
     */
    suspend fun normalizePhotoBytes(
        data: ByteArray,
        destination: File,
        maxPixelSize: Int = FlashMediaGeometry.PHOTO_MAX_PIXEL_DIMENSION,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (data.isEmpty()) {
            return@withContext Result.failure(
                FlashMediaException(FlashMediaFailure.UNREADABLE, "Empty photo data."),
            )
        }
        runCatching {
            val orientation = runCatching {
                ExifInterface(ByteArrayInputStream(data)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = computePowerOfTwoSampleSize(
                    sourceWidth = bounds.outWidth,
                    sourceHeight = bounds.outHeight,
                    maxPixelSize = maxPixelSize,
                )
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(data, 0, data.size, decodeOptions)
                ?: throw FlashMediaException(FlashMediaFailure.UNREADABLE, "Could not decode photo bytes.")

            val upright = applyExifOrientation(decoded, orientation)
            val scaled = downscaleIfNeeded(upright, maxPixelSize)
            try {
                writeCleanJpeg(scaled, destination)
            } finally {
                if (scaled !== upright) scaled.recycle()
                if (upright !== decoded) upright.recycle()
                decoded.recycle()
            }
        }
    }

    /**
     * Normalizes a CameraX-captured photo file into an upright, metadata-stripped JPEG capped at
     * the requested pixel dimension (1920px by default). When [cropCanvasWidthPx] and
     * [cropCanvasHeightPx] are positive, center-crops the upright sensor image once to match the
     * live preview aspect ratio (`FlashMediaGeometry.computeCropPlacement`) before downscaling,
     * keeping framing 1:1 with the preview across Compact/Expanded and IME resizes without
     * relying on bind-time CameraX `ViewPort`.
     */
    suspend fun normalizePhotoFile(
        sourceFile: File,
        destination: File,
        maxPixelSize: Int = FlashMediaGeometry.PHOTO_MAX_PIXEL_DIMENSION,
        cropCanvasWidthPx: Int = 0,
        cropCanvasHeightPx: Int = 0,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return@withContext Result.failure(
                FlashMediaException(FlashMediaFailure.UNREADABLE, "Captured photo file is missing or empty."),
            )
        }
        runCatching {
            val orientation = runCatching {
                ExifInterface(sourceFile).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(sourceFile.absolutePath, bounds)
            // #104 (C0440): floor sampling keeps the decoded longest side >= maxPixelSize so the
            // final downscale lands exactly on the requested limit instead of undershooting it.
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = computePowerOfTwoSampleSize(
                    sourceWidth = bounds.outWidth,
                    sourceHeight = bounds.outHeight,
                    maxPixelSize = maxPixelSize,
                )
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOptions)
                ?: throw FlashMediaException(FlashMediaFailure.UNREADABLE, "Could not decode captured photo.")
            val upright = applyExifOrientation(decoded, orientation)
            val cropped = if (cropCanvasWidthPx > 0 && cropCanvasHeightPx > 0) {
                cropPhotoToCanvasAspect(
                    sourcePhoto = upright,
                    canvasWidth = cropCanvasWidthPx.toFloat(),
                    canvasHeight = cropCanvasHeightPx.toFloat(),
                )
            } else {
                upright
            }
            val scaled = downscaleIfNeeded(cropped, maxPixelSize)
            try {
                writeCleanJpeg(scaled, destination)
            } finally {
                if (scaled !== cropped) scaled.recycle()
                if (cropped !== upright) cropped.recycle()
                if (upright !== decoded) upright.recycle()
                decoded.recycle()
            }
        }
    }

    /** Center-crops [sourcePhoto] once to match [canvasWidth] x [canvasHeight] aspect ratio. */
    fun cropPhotoToCanvasAspect(
        sourcePhoto: Bitmap,
        canvasWidth: Float,
        canvasHeight: Float,
    ): Bitmap {
        val placement = FlashMediaGeometry.computeCropPlacement(
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            sourceWidth = sourcePhoto.width,
            sourceHeight = sourcePhoto.height,
        )
        if (placement.targetWidth == sourcePhoto.width &&
            placement.targetHeight == sourcePhoto.height &&
            placement.sourceOriginX == 0f &&
            placement.sourceOriginY == 0f
        ) {
            return sourcePhoto
        }
        val output = Bitmap.createBitmap(
            placement.targetWidth,
            placement.targetHeight,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(sourcePhoto, placement.sourceOriginX, placement.sourceOriginY, paint)
        return output
    }

    /**
     * Flattens only the user-selected edits onto [media] into a new isolated [FlashDraftFiles],
     * leaving the original untouched so a failed insertion can be retried cleanly.
     */
    suspend fun applyWatermark(
        context: Context,
        media: FlashMedia,
        watermarkBitmap: Bitmap?,
        draftFilesFactory: () -> FlashDraftFiles = { FlashDraftFiles.create(context) },
    ): Result<FlashMedia> {
        if (watermarkBitmap == null || watermarkBitmap.width <= 0 || watermarkBitmap.height <= 0) {
            return Result.success(media)
        }
        return when (media) {
            is FlashMedia.Photo -> withContext(Dispatchers.IO) {
                runCatching {
                    val outputFiles = try {
                        draftFilesFactory()
                    } catch (t: Throwable) {
                        throw FlashMediaException(FlashMediaFailure.STORAGE_UNAVAILABLE, "Draft storage unavailable.", t)
                    }
                    val upright = MediaOverlayCompositor.decodeUprightBitmap(media.file)
                        ?: throw FlashMediaException(FlashMediaFailure.UNREADABLE, "Unable to decode photo.")
                    val composited = try {
                        compositeCropMatchedPhoto(upright, watermarkBitmap)
                    } catch (t: Throwable) {
                        upright.recycle()
                        outputFiles.cleanup()
                        throw t
                    }
                    try {
                        writeCleanJpeg(composited, outputFiles.editedPhotoFile)
                        FlashMedia.Photo(file = outputFiles.editedPhotoFile, draftFiles = outputFiles)
                    } catch (t: Throwable) {
                        outputFiles.cleanup()
                        throw t
                    } finally {
                        composited.recycle()
                        upright.recycle()
                    }
                }
            }

            is FlashMedia.Video -> {
                val outputFiles = try {
                    withContext(Dispatchers.IO) { draftFilesFactory() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    return Result.failure(
                        FlashMediaException(FlashMediaFailure.STORAGE_UNAVAILABLE, "Draft storage unavailable.", t),
                    )
                }
                val result = try {
                    MediaOverlayCompositor.compositeVideoFile(
                        context = context,
                        inputVideoFile = media.file,
                        outputVideoFile = outputFiles.editedVideoFile,
                        drawingBitmap = watermarkBitmap,
                        cropToOverlay = true,
                    )
                } catch (cancelled: CancellationException) {
                    outputFiles.cleanup()
                    throw cancelled
                }
                result.fold(
                    onSuccess = { exportedFile ->
                        Result.success(FlashMedia.Video(files = outputFiles, file = exportedFile))
                    },
                    onFailure = { error ->
                        outputFiles.cleanup()
                        Result.failure(
                            FlashMediaException(
                                FlashMediaFailure.EXPORT_FAILED,
                                error.message ?: "Failed to composite video overlay.",
                                error,
                            ),
                        )
                    },
                )
            }
        }
    }

    /**
     * Center-crops [sourcePhoto] to match the aspect ratio of [watermark] and draws [watermark]
     * edge-to-edge on top, matching `FlashMedia.applying(_:)` in `FlashMedia.swift:54-66`.
     */
    fun compositeCropMatchedPhoto(
        sourcePhoto: Bitmap,
        watermark: Bitmap,
    ): Bitmap {
        val placement = FlashMediaGeometry.computeCropPlacement(
            canvasWidth = watermark.width.toFloat(),
            canvasHeight = watermark.height.toFloat(),
            sourceWidth = sourcePhoto.width,
            sourceHeight = sourcePhoto.height,
        )
        val output = Bitmap.createBitmap(
            placement.targetWidth,
            placement.targetHeight,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(sourcePhoto, placement.sourceOriginX, placement.sourceOriginY, paint)
        canvas.drawBitmap(
            watermark,
            null,
            RectF(0f, 0f, placement.targetWidth.toFloat(), placement.targetHeight.toFloat()),
            paint,
        )
        return output
    }

    private fun writeCleanJpeg(bitmap: Bitmap, destination: File): File {
        destination.parentFile?.mkdirs()
        val temp = File(destination.parentFile, ".${destination.name}.tmp")
        FileOutputStream(temp).use { stream ->
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            if (!ok) {
                throw FlashMediaException(FlashMediaFailure.EXPORT_FAILED, "Failed to compress JPEG.")
            }
            stream.flush()
        }
        if (destination.exists()) destination.delete()
        if (!temp.renameTo(destination)) {
            temp.delete()
            throw FlashMediaException(FlashMediaFailure.EXPORT_FAILED, "Failed to commit JPEG atomically.")
        }
        return destination
    }

    internal fun computePowerOfTwoSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        maxPixelSize: Int,
    ): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 || maxPixelSize <= 0) return 1
        val maxDim = max(sourceWidth, sourceHeight)
        var sampleSize = 1
        while (maxDim / (sampleSize * 2) >= maxPixelSize) {
            sampleSize *= 2
        }
        return sampleSize
    }

    internal fun computeNormalizationSize(
        sourceWidth: Int,
        sourceHeight: Int,
        maxPixelSize: Int,
    ): FlashMediaGeometry.PixelSize {
        if (sourceWidth <= 0 || sourceHeight <= 0) return FlashMediaGeometry.PixelSize(0, 0)
        val maxDim = max(sourceWidth, sourceHeight)
        if (maxPixelSize <= 0 || maxDim <= maxPixelSize) {
            return FlashMediaGeometry.PixelSize(sourceWidth, sourceHeight)
        }
        val scale = maxPixelSize.toFloat() / maxDim.toFloat()
        return FlashMediaGeometry.PixelSize(
            width = (sourceWidth * scale).roundToInt().coerceIn(1, maxPixelSize),
            height = (sourceHeight * scale).roundToInt().coerceIn(1, maxPixelSize),
        )
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxPixelSize: Int): Bitmap {
        val target = computeNormalizationSize(bitmap.width, bitmap.height, maxPixelSize)
        if (target.width <= 0 || target.height <= 0 ||
            (target.width == bitmap.width && target.height == bitmap.height)
        ) {
            return bitmap
        }
        return Bitmap.createScaledBitmap(bitmap, target.width, target.height, true)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}

/**
 * Dedicated `FileProvider` subclass scoped exclusively to `cacheDir/FlashpaperDrafts/`
 * so `:feature:messages` never conflicts with `:app`'s primary `FileProvider` during manifest merge.
 */
class FlashMessagesFileProvider : FileProvider() {
    companion object {
        fun authority(context: Context): String = "${context.packageName}.messages.fileprovider"

        fun getUriForDraftFile(context: Context, file: File): Uri =
            getUriForFile(context, authority(context), file)
    }
}
