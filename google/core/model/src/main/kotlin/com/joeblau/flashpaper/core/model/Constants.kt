package com.joeblau.flashpaper.core.model

object Constants {
    const val APP_PACKAGE = "com.joeblau.flashpaper"
    /** The only link domain Flashpaper owns. The manifests' App Link filters must claim no other invite host. */
    const val INVITE_HOST = "flashpaper.joeblau.com"

    /**
     * Build 33 and earlier generated links on this domain, which Flashpaper has never owned. Links scanned or
     * pasted inside the app still parse, but the app never generates, claims or opens this host.
     */
    const val LEGACY_INVITE_HOST = "flashpaper.app"

    /** Every host whose `https://<host>/invite/<token>` links both invite parsers read. */
    val ACCEPTED_INVITE_HOSTS: Set<String> = setOf(INVITE_HOST, LEGACY_INVITE_HOST)
    const val INVITE_PATH_PREFIX = "/invite/"
    const val FLASH_LINK_PATH_PREFIX = "/flash/"
    const val MAX_CLOUD_NAME_LENGTH = 120
    const val INVITE_LIFETIME_MS = 86_400_000L
    const val SPOTIFY_CALLBACK_SCHEME = "com.joeblau.flashpaper.spotify"
    const val SPOTIFY_CALLBACK_URI = "com.joeblau.flashpaper.spotify://callback"

    // Capture & timing invariants (1:1 Apple parity)
    const val MAX_VIDEO_DURATION_MS = 10_000L
    const val VIDEO_COUNTDOWN_WARNING_START_MS = 7_000L
    const val CANCEL_SEND_DURATION_MS = 3_000L
    const val SCREEN_FLASH_DURATION_MS = 250L
    const val CAPTURE_FLIGHT_DURATION_MS = 300L
    const val AUTO_FLUSH_AGE_MS = 6L * 60L * 60L * 1000L // 6 hours
    const val WEATHER_LOCATION_REFRESH_MS = 300_000L // 5 minutes
    const val WEATHER_LOCATION_MAX_AGE_MS = 900_000L // 15 minutes

    // Group pagination (4 columns x 2 rows = 8 slots per page)
    const val GROUP_GRID_COLUMNS = 4
    const val GROUP_GRID_ROWS = 2
    const val GROUP_PAGE_CAPACITY = GROUP_GRID_COLUMNS * GROUP_GRID_ROWS

    // Profile avatar & group icon compression limits
    const val AVATAR_MAX_DIMENSION_PX = 256
    const val AVATAR_MAX_BYTES = 32 * 1024
    const val AVATAR_EXIF_SAFE_MAX_BYTES = 32_000
    const val GROUP_ICON_MAX_DIMENSION_PX = 512
    const val GROUP_ICON_MAX_BYTES = 512 * 1024

    // Crypto & protocol versions
    const val VIDEO_ENVELOPE_VERSION = 1
    const val VIDEO_MANIFEST_DOMAIN = "Flashpaper/video-manifest/v1"
    const val VIDEO_KEY_WRAP_SALT = "Flashpaper/video-key/v1"
    const val GROUP_ICON_METADATA_PREFIX = "FlashpaperIcon/1 "

    // Proximity pairing service ID
    const val NEARBY_SERVICE_ID = "com.joeblau.flashpaper.pair"

    // Weather attribution URL
    const val GOOGLE_WEATHER_ATTRIBUTION_URL = "https://developers.google.com/maps/documentation/weather"

    // Confirm strings (exact Apple parity)
    const val CONFIRM_DELETE_GROUP_KEYWORD = "CONFIRM"
    const val CONFIRM_RESET_KEYS_KEYWORD = "RESET KEYS"
}

/**
 * Exact 1:1 mirror of all 17 tactile cues in apple/Flashpaper/Types/World/Haptics.swift.
 */
enum class HapticCue {
    TAP,
    SELECTION,
    SUCCESS,
    WARNING,
    ERROR,
    CANCEL,
    SHUTTER,
    RECORDING_STARTED,
    RECORDING_ENDING,
    RECORDING_STOPPED,
    CAMERA_FLIP,
    ZOOM_PRESET,
    CARD_THRESHOLD,
    CARD_DISMISSED,
    HEART_SAVED,
    BURN_IGNITE,
    PAIRING_PROXIMITY_PULSE,
}
