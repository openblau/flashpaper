// swiftlint:disable all
// Generated using SwiftGen — https://github.com/SwiftGen/SwiftGen

import Foundation

// swiftlint:disable superfluous_disable_command
// swiftlint:disable file_length

// MARK: - Strings

// swiftlint:disable explicit_type_interface function_parameter_count identifier_name line_length
// swiftlint:disable nesting type_body_length type_name
nonisolated internal enum L10n {
  /// Tap a group to send a photo. Press and hold to record a video.
  internal static let bodyCameraUse = L10n.tr("Localizable", "body_camera_use")
  /// Type the word "CONFIRM" in caps to confirm group deletion
  internal static let bodyDeleteGroup = L10n.tr("Localizable", "body_delete_group")
  /// Flashpaper uses your iCloud Apple ID account as your account. You will not be able to use Flashpaper without an iCloud account.
  internal static let bodyIcloudUse = L10n.tr("Localizable", "body_icloud_use")
  /// Choose which groups see where you took a photo or video. Tap the location arrow in the camera to share.
  internal static let bodyLocationUse = L10n.tr("Localizable", "body_location_use")
  /// Use your microphone to record sound with your videos.
  internal static let bodyMicrophoneUse = L10n.tr("Localizable", "body_microphone_use")
  /// Show when you’re walking, running, cycling, or riding in a car. Tap the activity icon to choose who sees it.
  internal static let bodyMotionUse = L10n.tr("Localizable", "body_motion_use")
  /// Enter a name for your new group
  internal static let bodyNewGroup = L10n.tr("Localizable", "body_new_group")
  /// You are currently not connected to the Internet, please connect to cellular or Wi-Fi.
  internal static let bodyNoConnectivity = L10n.tr("Localizable", "body_no_connectivity")
  /// Get notified when a friend sends you a photo or video.
  internal static let bodyNotificationsUse = L10n.tr("Localizable", "body_notifications_use")
  /// Type "RESET KEYS" to reset public and private keys
  internal static let bodyResetKeys = L10n.tr("Localizable", "body_reset_keys")
  /// Use the cloud in the camera to choose which groups see your local weather. You can change access later in Menu → Sensors.
  internal static let bodyWeatherUse = L10n.tr("Localizable", "body_weather_use")
  /// Deferred
  internal static let deferred = L10n.tr("Localizable", "deferred")
  /// Failed to locate stored key.
  internal static let errorKeystoreFailedToLocateStoredKey = L10n.tr("Localizable", "error_keystore_failed_to_locate_stored_key")
  /// Keychain read failed: %@
  internal static func errorKeystoreKeychainReadFailed(_ p1: String) -> String {
    return L10n.tr("Localizable", "error_keystore_keychain_read_failed", p1)
  }
  /// Unable to store item: %@
  internal static func errorKeystoreUnableToStore(_ p1: String) -> String {
    return L10n.tr("Localizable", "error_keystore_unable_to_store", p1)
  }
  /// Unexpected deletion error: %@
  internal static func errorKeystoreUnexpectedDeletion(_ p1: String) -> String {
    return L10n.tr("Localizable", "error_keystore_unexpected_deletion", p1)
  }
  /// No App Store receipt.
  internal static let errorNoAppStoreReceipt = L10n.tr("Localizable", "error_no_app_store_receipt")
  /// Failed
  internal static let failed = L10n.tr("Localizable", "failed")
  /// Key representation contains %d bytes.
  internal static func keyByteCount(_ p1: Int) -> String {
    return L10n.tr("Localizable", "key_byte_count", p1)
  }
  /// Share map location with groups?
  internal static let locationPromptTitle = L10n.tr("Localizable", "location_prompt_title")
  /// Share Location
  internal static let locationShare = L10n.tr("Localizable", "location_share")
  /// Groups you choose can see a map pin and address for where you took each photo or video.
  internal static let locationSharingDetail = L10n.tr("Localizable", "location_sharing_detail")
  /// Member
  internal static let memberGroups = L10n.tr("Localizable", "member_groups")
  /// Share motion activity with groups?
  internal static let motionPromptTitle = L10n.tr("Localizable", "motion_prompt_title")
  /// Share Activity
  internal static let motionShare = L10n.tr("Localizable", "motion_share")
  /// Groups you choose can see your activity, such as walking, running, or cycling, when you take a photo or video.
  internal static let motionSharingDetail = L10n.tr("Localizable", "motion_sharing_detail")
  /// Allow Camera
  internal static let onboardingAllowCamera = L10n.tr("Localizable", "onboarding_allow_camera")
  /// Allow Location
  internal static let onboardingAllowLocation = L10n.tr("Localizable", "onboarding_allow_location")
  /// Allow Microphone
  internal static let onboardingAllowMicrophone = L10n.tr("Localizable", "onboarding_allow_microphone")
  /// Allow Motion & Fitness
  internal static let onboardingAllowMotion = L10n.tr("Localizable", "onboarding_allow_motion")
  /// Allow Notifications
  internal static let onboardingAllowNotifications = L10n.tr("Localizable", "onboarding_allow_notifications")
  /// See it. Snap it.
  internal static let onboardingCamera = L10n.tr("Localizable", "onboarding_camera")
  /// Continue with iCloud
  internal static let onboardingContinue = L10n.tr("Localizable", "onboarding_continue")
  /// Your friends, one tap away.
  internal static let onboardingIcloud = L10n.tr("Localizable", "onboarding_icloud")
  /// Sign in with iCloud to send photos and videos to your friends.
  internal static let onboardingIcloudBody = L10n.tr("Localizable", "onboarding_icloud_body")
  /// Put your taps on the map.
  internal static let onboardingLocation = L10n.tr("Localizable", "onboarding_location")
  /// Bring sound to your taps.
  internal static let onboardingMicrophone = L10n.tr("Localizable", "onboarding_microphone")
  /// Share how you’re moving.
  internal static let onboardingMotion = L10n.tr("Localizable", "onboarding_motion")
  /// Not Now
  internal static let onboardingNotNow = L10n.tr("Localizable", "onboarding_not_now")
  /// Never miss a tap.
  internal static let onboardingNotifications = L10n.tr("Localizable", "onboarding_notifications")
  /// Step %d of %d
  internal static func onboardingProgress(_ p1: Int, _ p2: Int) -> String {
    return L10n.tr("Localizable", "onboarding_progress", p1, p2)
  }
  /// Open Settings
  internal static let onboardingSettings = L10n.tr("Localizable", "onboarding_settings")
  /// Share the weather.
  internal static let onboardingWeather = L10n.tr("Localizable", "onboarding_weather")
  /// Set Up Weather
  internal static let onboardingWeatherReady = L10n.tr("Localizable", "onboarding_weather_ready")
  /// Owned
  internal static let ownedGroups = L10n.tr("Localizable", "owned_groups")
  /// Photo from %@
  internal static func photoFrom(_ p1: String) -> String {
    return L10n.tr("Localizable", "photo_from", p1)
  }
  /// Prompt Authorization
  internal static let promptAuthorization = L10n.tr("Localizable", "prompt_authorization")
  /// Purchased
  internal static let purchased = L10n.tr("Localizable", "purchased")
  /// Purchasing
  internal static let purchasing = L10n.tr("Localizable", "purchasing")
  /// Restored
  internal static let restored = L10n.tr("Localizable", "restored")
  /// To finish, allow location access for Flashpaper in iOS Settings.
  internal static let sensorLocationSettings = L10n.tr("Localizable", "sensor_location_settings")
  /// To finish, allow Motion & Fitness access for Flashpaper in iOS Settings.
  internal static let sensorMotionSettings = L10n.tr("Localizable", "sensor_motion_settings")
  /// Reset public and private keys
  internal static let subtilteResetKeys = L10n.tr("Localizable", "subtilte_reset_keys")
  /// Automatically save sent taps
  internal static let subtitleAutoAve = L10n.tr("Localizable", "subtitle_auto_ave")
  /// Play song from current position when video starts
  internal static let subtitleMusicPlayback = L10n.tr("Localizable", "subtitle_music_playback")
  /// iOS app settings
  internal static let subtitleSettings = L10n.tr("Localizable", "subtitle_settings")
  /// Visualize touches on screen
  internal static let subtitleVisualizer = L10n.tr("Localizable", "subtitle_visualizer")
  /// Auto-Save
  internal static let titleAutoSave = L10n.tr("Localizable", "title_auto_save")
  /// Camera
  internal static let titleCamera = L10n.tr("Localizable", "title_camera")
  /// Cancel
  internal static let titleCancel = L10n.tr("Localizable", "title_cancel")
  /// Cancel Send
  internal static let titleCancelSend = L10n.tr("Localizable", "title_cancel_send")
  /// Create
  internal static let titleCreate = L10n.tr("Localizable", "title_create")
  /// Delete
  internal static let titleDelete = L10n.tr("Localizable", "title_delete")
  /// Delete Group
  internal static let titleDeleteGroup = L10n.tr("Localizable", "title_delete_group")
  /// Done
  internal static let titleDone = L10n.tr("Localizable", "title_done")
  /// Group Name
  internal static let titleGroupName = L10n.tr("Localizable", "title_group_name")
  /// iCloud
  internal static let titleIcloud = L10n.tr("Localizable", "title_icloud")
  /// Image
  internal static let titleImage = L10n.tr("Localizable", "title_image")
  /// Join Flashpaper group
  internal static let titleJoinGroup = L10n.tr("Localizable", "title_join_group")
  /// Location
  internal static let titleLocation = L10n.tr("Localizable", "title_location")
  /// Logged Out
  internal static let titleLoggedOut = L10n.tr("Localizable", "title_logged_out")
  /// Login
  internal static let titleLogin = L10n.tr("Localizable", "title_login")
  /// Microphone
  internal static let titleMicrophone = L10n.tr("Localizable", "title_microphone")
  /// Music Sync
  internal static let titleMusicSync = L10n.tr("Localizable", "title_music_sync")
  /// My Groups
  internal static let titleMyGroups = L10n.tr("Localizable", "title_my_groups")
  /// New Group
  internal static let titleNewGroup = L10n.tr("Localizable", "title_new_group")
  /// No Connectivity
  internal static let titleNoConnectivity = L10n.tr("Localizable", "title_no_connectivity")
  /// You have no friends.
  internal static let titleNoFriends = L10n.tr("Localizable", "title_no_friends")
  /// Notifications
  internal static let titleNotifications = L10n.tr("Localizable", "title_notifications")
  /// Profile
  internal static let titleProfile = L10n.tr("Localizable", "title_profile")
  /// Rename
  internal static let titleRename = L10n.tr("Localizable", "title_rename")
  /// Rename Group
  internal static let titleRenameGroup = L10n.tr("Localizable", "title_rename_group")
  /// Reset
  internal static let titleReset = L10n.tr("Localizable", "title_reset")
  /// Reset Keys
  internal static let titleResetKeys = L10n.tr("Localizable", "title_reset_keys")
  /// Saved Taps
  internal static let titleSavedTaps = L10n.tr("Localizable", "title_saved_taps")
  /// Search
  internal static let titleSearch = L10n.tr("Localizable", "title_search")
  /// Settings
  internal static let titleSettings = L10n.tr("Localizable", "title_settings")
  /// Share
  internal static let titleShare = L10n.tr("Localizable", "title_share")
  /// Sort by Date
  internal static let titleSortByDate = L10n.tr("Localizable", "title_sort_by_date")
  /// Sort by Name
  internal static let titleSortByName = L10n.tr("Localizable", "title_sort_by_name")
  /// Visualizer
  internal static let titleVisualizer = L10n.tr("Localizable", "title_visualizer")
  /// Unknown
  internal static let unknown = L10n.tr("Localizable", "unknown")
  /// Video from %@
  internal static func videoFrom(_ p1: String) -> String {
    return L10n.tr("Localizable", "video_from", p1)
  }
  /// Share weather with groups?
  internal static let weatherPromptTitle = L10n.tr("Localizable", "weather_prompt_title")
  /// Share Weather
  internal static let weatherShare = L10n.tr("Localizable", "weather_share")
  /// For groups you choose, photos and videos include your approximate area (about 11 km across) to show the local weather, even when map sharing is off.
  internal static let weatherSharingDetail = L10n.tr("Localizable", "weather_sharing_detail")
}
// swiftlint:enable explicit_type_interface function_parameter_count identifier_name line_length
// swiftlint:enable nesting type_body_length type_name

// MARK: - Implementation Details

nonisolated extension L10n {
  private static func tr(_ table: String, _ key: String, _ args: CVarArg...) -> String {
    // swiftlint:disable:next nslocalizedstring_key
    let format = NSLocalizedString(key, tableName: table, bundle: Bundle(for: BundleToken.self), comment: "")
    return String(format: format, locale: Locale.current, arguments: args)
  }
}

nonisolated private final class BundleToken {}
