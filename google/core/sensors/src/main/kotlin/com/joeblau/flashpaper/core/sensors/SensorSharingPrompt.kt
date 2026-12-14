package com.joeblau.flashpaper.core.sensors

import com.joeblau.flashpaper.core.model.SensorSetting

/**
 * OS permission and hardware availability state for a capture sensor,
 * mirroring `SensorSettingsViewController.Access` on iOS.
 */
enum class SensorAccess {
    AUTHORIZED,
    NOT_DETERMINED,
    DENIED,
    UNAVAILABLE,
}

/**
 * Reusable explicit consent prompt definitions shared between Onboarding (`:feature:auth`)
 * and Menu -> Sensors (`:feature:menu`), 1:1 with `SensorSharingPrompt` on iOS.
 */
data class SensorSharingPrompt(
    val setting: SensorSetting,
    val title: String,
    val detail: String,
    val actionLabel: String,
    val cancelLabel: String = "Cancel",
    val deniedSettingsHint: String,
) {
    /** Formats the dialog body, appending the Settings hint when OS access is [SensorAccess.DENIED]. */
    fun formattedMessage(access: SensorAccess): String =
        if (access == SensorAccess.DENIED) "$detail\n\n$deniedSettingsHint" else detail

    companion object {
        val WEATHER = SensorSharingPrompt(
            setting = SensorSetting.WEATHER,
            title = "Share weather with groups?",
            detail = "For groups you choose, photos and videos include your approximate area (about 11 km across) to show the local weather, even when map sharing is off.",
            actionLabel = "Share Weather",
            deniedSettingsHint = "To finish, allow location access for Flashpaper in Android Settings.",
        )

        val LOCATION = SensorSharingPrompt(
            setting = SensorSetting.LOCATION,
            title = "Share map location with groups?",
            detail = "Groups you choose can see a map pin and address for where you took each photo or video.",
            actionLabel = "Share Location",
            deniedSettingsHint = "To finish, allow location access for Flashpaper in Android Settings.",
        )

        val MOTION = SensorSharingPrompt(
            setting = SensorSetting.MOTION,
            title = "Share motion activity with groups?",
            detail = "Groups you choose can see your activity, such as walking, running, or cycling, when you take a photo or video.",
            actionLabel = "Share Activity",
            deniedSettingsHint = "To finish, allow Physical Activity access for Flashpaper in Android Settings.",
        )

        fun forSetting(setting: SensorSetting): SensorSharingPrompt? = when (setting) {
            SensorSetting.WEATHER -> WEATHER
            SensorSetting.LOCATION -> LOCATION
            SensorSetting.MOTION -> MOTION
            SensorSetting.LOCK -> null
        }

        /**
         * Matches iOS `SensorSettingsViewController.confirmSharing`:
         * the first OS permission dialog suffices for Location and Motion when [SensorAccess.NOT_DETERMINED],
         * whereas Weather always requires an explicit consent prompt because it can share
         * a coarse area independently of Map Location.
         */
        fun requiresConsentDialog(setting: SensorSetting, access: SensorAccess): Boolean =
            !(access == SensorAccess.NOT_DETERMINED && setting != SensorSetting.WEATHER)
    }
}

/**
 * Pure presentation metadata for camera sensor pills and Menu -> Sensors rows (1:1 Apple parity).
 */
object SensorSettingsMetadata {
    /** Exact camera vertical & Settings section row order. */
    val SETTINGS_ROW_ORDER: List<SensorSetting> = listOf(
        SensorSetting.MOTION,
        SensorSetting.WEATHER,
        SensorSetting.LOCATION,
    )

    const val SECTION_SHARE_HEADER = "Share with groups"
    const val SECTION_PERMISSIONS_HEADER = "Permissions"
    const val SECTION_PERMISSIONS_FOOTER =
        "Map location and local weather both use Location Services. You can share weather without sharing a map pin."
    val SECTION_SHARE_FOOTER: String =
        "Choose groups in the camera. Turning a sensor off here pauses sharing with all groups and keeps your choices.\n\n${SensorSharingPrompt.WEATHER.detail}"

    fun menuTitle(setting: SensorSetting): String = when (setting) {
        SensorSetting.LOCATION -> "Share location with"
        SensorSetting.MOTION -> "Share activity with"
        SensorSetting.LOCK -> "Keep edits for"
        SensorSetting.WEATHER -> "Share local weather with"
    }

    fun settingsRowTitle(setting: SensorSetting): String = when (setting) {
        SensorSetting.MOTION -> "Motion Activity"
        SensorSetting.WEATHER -> "Local Weather"
        SensorSetting.LOCATION -> "Map Location"
        SensorSetting.LOCK -> "Keep Edits"
    }

    fun settingsRowSubtitle(setting: SensorSetting, access: SensorAccess): String? = when (access) {
        SensorAccess.UNAVAILABLE -> "Unavailable on this device"
        SensorAccess.AUTHORIZED -> null
        SensorAccess.NOT_DETERMINED, SensorAccess.DENIED -> when (setting) {
            SensorSetting.MOTION -> "Requires Physical Activity access"
            SensorSetting.WEATHER, SensorSetting.LOCATION -> "Requires location access"
            SensorSetting.LOCK -> null
        }
    }
}
