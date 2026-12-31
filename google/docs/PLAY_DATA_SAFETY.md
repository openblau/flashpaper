# Flashpaper Android — Google Play Data Safety & Privacy Manifest Specification

> **Tracking Issue**: `#4` — Play Data Safety, Required-Reason API Parity, Permission Justifications & Auto Backup Exclusions  
> **Apple Reference**: [apple/Flashpaper/SupportingFiles/PrivacyInfo.xcprivacy](../../apple/Flashpaper/SupportingFiles/PrivacyInfo.xcprivacy), [apple/Flashpaper/SupportingFiles/Info.plist](../../apple/Flashpaper/SupportingFiles/Info.plist), [apple/FlashpaperMessages/Info.plist](../../apple/FlashpaperMessages/Info.plist)  
> **Application ID**: `com.joeblau.flashpaper` (`minSdk = 29`, `targetSdk = 36`)

---

## 1. Executive Privacy Architecture

Flashpaper is an **end-to-end encrypted, ephemeral photo and video messaging app** engineered with strict data minimization and zero behavioral tracking:

- **Zero Tracking & Zero Advertising ID**: Flashpaper does **not** include any ad SDK, analytics SDK, attribution SDK, or crash-fingerprinting SDK. The `com.google.android.gms.permission.AD_ID` permission is **not declared** (and should remain absent/removed in merged release manifests).
- Groups joined by a single-use link or nearby pairing store encrypted media directly in each sender's own **Google Drive** (`drive.file` scope with an unlisted reader link, `allowFileDiscovery = false`, so iPhone recipients can download ciphertext without Google Sign-In). Firebase `peerPush` delivers only tiny encrypted signaling pointers (`FPD0`–`FPD3`) carrying the file ID and 32-byte ChaCha20-Poly1305 content key plus silent delivery receipts; **zero photo or video bytes ever transit Flashpaper servers**. Firebase `peerRoom` stores one end-to-end encrypted card for each phone in a group (display name, public key and push route) under hashed identifiers for at most 60 days after the group was last used, so members can reach each other while the owner's phone is off. Flashpaper cannot read the cards. Once every recipient returns a silent delivery receipt (or after 24 hours), the sender deletes the file from their Google Drive. iPhone-to-iPhone groups use native Apple CloudKit `CKShare`.
- For groups previously shared through Android-only links, the app encrypts outgoing media on the phone. The sender stores ciphertext in My Drive and grants individual Google accounts reader access. Firestore holds the signed delivery records. Private group files and profile images use the account’s hidden Drive app-data folder.
- **Delivery cleanup**
  - After saving the decrypted tap to the private inbox, the recipient removes its Firestore delivery record.
  - The completing recipient removes the Firestore envelope after collecting all video receipts. The sender can remove completed Drive uploads on a later online sync. Ciphertext can remain in Drive if the sender stays offline.
  - Undownloaded non-video messages can be flushed manually from the app or automatically every 6 hours on-device per the user's `AutoFlushPolicy`.
- **Opt-In Per-Group Sensor Privacy**: Motion, coarse weather (~11 km `v1/<row>/<col>` grid cell), and map location default to **OFF** for every group. Granting Android runtime permissions during onboarding never enables sharing for any group.
- **Zero-Auth Messaging Companion Isolation**: `FlashMessagesActivity` (`:feature:messages`) mirrors `apple/FlashpaperMessages/Info.plist` with **zero** authentication, **zero** cloud uploads, **zero** Location/Motion/Weather/Contacts permissions, and 24-hour auto-pruned local cache drafts.

---

## 2. 1:1 Mapping of `PrivacyInfo.xcprivacy` Required-Reason APIs to Android

Apple's `PrivacyInfo.xcprivacy` declares 4 Required-Reason API categories (`NSPrivacyAccessedAPITypes`) and zero `NSPrivacyCollectedDataTypes` tracking entries. Android does not ship an XML equivalent to `PrivacyInfo.xcprivacy`, instead enforcing transparency through the **Google Play Data Safety section**, **runtime permission reviews**, and **scoped storage / backup manifests**.

The table below preserves exact 1:1 audit traceability for every API category declared in `apple/Flashpaper/SupportingFiles/PrivacyInfo.xcprivacy`:

| Apple `NSPrivacyAccessedAPIType` | Apple Reason Code(s) | Exact Android Equivalent APIs in `google/` | Strictly Scoped In-App Usage (Zero Fingerprinting) |
| --- | --- | --- | --- |
| `NSPrivacyAccessedAPICategoryUserDefaults` | `CA92.1` (App-only info read/write) | Jetpack DataStore Preferences (`flashpaper_cloud_prefs`, `flashpaper_group_sensors`, `flashpaper_music_preferences`) and private `MODE_PRIVATE` `SharedPreferences` (`com.joeblau.flashpaper.secret_keystore`, `flashpaper_spotify_secure_tokens`). | Stores only app-internal preferences (onboarding completion, per-account `camera.groupOrder.<uid>`, per-group sensor bitmasks `camera.groupSensors.<uid>`, `ProcessedMessageStore` 500-ID FIFO, music provider preference, auto-flush policy) and Android Keystore AES-256-GCM wrapped secret blobs. Never shared across apps or read from external containers. |
| `NSPrivacyAccessedAPICategoryFileTimestamp` | `C617.1` (Timestamps inside app container) | `File.lastModified()`, `java.nio.file.Files`, `MediaStore.MediaColumns.DATE_ADDED` / `IS_PENDING`, and `FlashDraftFiles` 24-hour cache pruner. | Reads timestamps solely inside app-private directories (`filesDir/inbox/<uid>/`, `noBackupFilesDir/SavedTaps/<sha256(uid)>/`, `cacheDir/FlashpaperDrafts/`) to order inbox/saved taps and prune ephemeral drafts older than 24 hours. Never inspects external/system file timestamps. |
| `NSPrivacyAccessedAPICategorySystemBootTime` | `35F9.1` (Measure elapsed time within app) & `8FFB.1` (Sensor/keyboard event timestamps) | `SystemClock.elapsedRealtime()`, `System.nanoTime()`, `MotionEvent` / `PointerInputChange.uptimeMillis`, and Compose `withFrameNanos`. | Monotonic clocks strictly measure: (a) `MotionEstimate` 3-second high-confidence dip hold (`MotionSensor.kt`), (b) `FlashCameraController` 10s recording timer & flip-gap timeline (`FlashCameraController.kt`), (c) `YouTubeMusicNowPlaying` playback position extrapolation (`YouTubeMusicController.kt`), (d) `DrawingCanvasView` stroke point timestamps, and (e) `FlashpaperLaunchBurnOverlay` 1.26s animation clock. Never transmitted off-device or combined into a device fingerprint. |
| `NSPrivacyAccessedAPICategoryActiveKeyboards` | `54BD.1` (Customize UI for active keyboard) | Android `WindowInsets.ime`, `LocalSoftwareKeyboardController`, `BasicTextField`, and `SuppressingTextToolbar` (`TextOverlayCanvas.kt`, `CameraScreen.kt`). | Detects IME height/visibility to dock `CameraEditorBar` above the soft keyboard and suppress floating Copy/Paste toolbars over the camera preview. Never enumerates installed IME packages or transmits keyboard lists. |

---

## 3. Google Play Console Data Safety Form Declarations

Use the exact responses below when completing **Play Console → Policy and programs → App content → Data safety**.

### 3.1 Overview Questions

| Play Console Question | Required Answer | Rationale / Verification |
| --- | --- | --- |
| Does the app collect or share user data? | **Yes** | Sign-in, profiles, public keys, shared group records, device tokens, delivery metadata and optional weather lookups. Check Drive permission grants and retention when completing the release questionnaire. |
| Is transport encrypted? | **Yes** | Google Drive, Firebase and the connected services use HTTPS. Media is encrypted before upload. Nearby Connections uses an encrypted channel. |
| Which of the following methods of account creation does your app support? | **OAuth (Google Sign-In)** | Android Credential Manager (`GetGoogleIdOption`) exchanged for Firebase Auth JWT. |
| Do you provide a way for users to request that their data is deleted? | **Yes** | Users can permanently delete their Flashpaper account, profile, cloud keys, device registrations, owned groups, memberships, Drive app data, and local taps directly from **Menu → Delete Account**, flush undownloaded server messages, or execute `RESET KEYS` (`ResetKeysScreen`). Provide the published web account-deletion URL (`https://flashpaper.joeblau.com/privacy#delete-account`) alongside in-app deletion per Google Play's Account Deletion Policy. |
| Does your app share user data with third parties (as defined by Google Play)? | **No** (for advertising, profiling, or marketing) | Data sent to Google Cloud / Firebase (infrastructure processor), Google Maps Platform (maps/coarse ~11 km weather when user-initiated), and Spotify (only when user explicitly taps **Connect Spotify**) acts solely as user-directed service providers / functionality, never sold or shared for cross-app tracking. |
| Independent Security Review / MASA badge? | **Optional / Not claimed unless audited** | Leave unchecked unless a formal MASA assessment is completed. |

### 3.2 Data Types Matrix

Google Play distinguishes between **Collected** (transmitted off device to the developer's servers or third-party SDKs), **Ephemerally Processed** (processed in memory only and not retained), and **Not Collected / On-Device Only** (including user-to-user **end-to-end encrypted** content that cannot be decrypted by the developer, which Play Data Safety exempts from collection when strictly E2EE—documented transparently below for reviewer clarity).

| Play Data Safety Category | Data Type | Collected? | Shared? | Ephemeral? | Required or Optional? | Exact Purpose & Technical Boundary |
| --- | --- | --- | --- | --- | --- | --- |
| **Personal info** | **Name** | **Yes** | No | No | Required (for account/groups) | User-chosen display name in `users/{uid}` (1–120 chars) so group members recognize who sent a tap. Not required for zero-auth `FlashMessagesActivity`. |
| **Personal info** | **User IDs** | Yes | No | No | Required | Firebase user IDs associate profiles, public keys, memberships and delivery records with accounts. |
| **Personal info** | **Email address** | Yes | Shared within a group | No | Required for Google Drive delivery | Group members can access the Google address used to grant Drive access. Older profiles may still contain an address. |
| **Photos and videos** | **Photos** | Profile and group images | User-initiated delivery | Cleanup depends on sender sync | Optional | Images for private groups and profiles use the hidden Drive app-data folder. Legacy Android-only groups store encrypted photos in the sender's own My Drive with named per-recipient reader grants; cross-platform and link/nearby-paired groups use an unlisted reader link (`allowFileDiscovery = false`) and send the 32-byte decryption key inside the E2EE `peerPush` channel. Recipients pull directly from Drive. |
| **Photos and videos** | **Videos** | Encrypted media | User-initiated delivery | Cleanup depends on sender sync | Optional | Legacy Android-only groups store encrypted videos in the sender's own My Drive with named per-recipient reader grants; cross-platform and link/nearby-paired groups use an unlisted reader link (`allowFileDiscovery = false`) and send the 32-byte decryption key inside the E2EE `peerPush` channel. Recipients pull directly from Drive and return a silent receipt so the sender deletes the file. |
| **Audio** | **Voice or sound recordings** | **No** (E2EE & Ephemeral) | No | **Yes** | Optional | Microphone audio is muxed inside E2EE video taps only. Never uploaded separately or analyzed. |
| **Location** | **Approximate location** | **Yes** (Optional, Ephemeral) | No | **Yes** | Optional | When a viewer opens a tap whose sender opted into **Weather**, the client sends only the coarse **~11 km grid cell** (`v1/<row>/<col>`) + capture hour directly to Google Maps Platform Weather API (using an Android-restricted API key). Responses are cached in RAM only, never persisted to disk or Firestore. |
| **Location** | **Precise location** | **No** (E2EE user-to-user / on-device Maps only) | No | **Yes** | Optional | When a sender opts into **Location** for a specific group, GPS coordinates are embedded inside the E2EE photo/video payload and decrypted only on recipients' devices to render the optional Google Maps overlay (`PlaybackMapOverlay`). Flashpaper cloud infrastructure never receives plaintext GPS coordinates. |
| **Health and fitness** | **Fitness info / Physical activity** | **No** (E2EE user-to-user only) | No | **Yes** | Optional | When a sender opts into **Motion** for a specific group, only a single discrete activity label (`stationary`, `walking`, `running`, `cycling`, `automotive`) is embedded inside the E2EE payload. No step counts, motion history, or confidence scores are stored or sent off device. |
| **Contacts** | **Contacts** | **No** (On-device only) | No | N/A | Optional | `READ_CONTACTS` is queried strictly on device inside `ContactSearchScreen` to filter local contacts for SMS/Sharesheet invites. Contact lists are **never** uploaded, hashed to a server, or persisted. |
| **Financial info** | **Purchase history** | No | No | N/A | N/A | Flashpaper is free and offers no in-app purchases. |
| **Device or other IDs** | **Device or other IDs** | **Yes** | No | No | Required (for Push / App Check) | FCM registration token stored directly by Android in owner-only Firestore `users/{uid}/devices/{sha256(token)}` strictly for the Firestore `onDocumentCreated` Cloud Function (`google/cloud/functions/src/index.ts`) to send silent new-tap push wakeups, plus Firebase App Check Play Integrity tokens for Firebase abuse prevention. Zero hardware IMEI, Android ID fingerprinting, or Advertising ID. |
| **App activity / Diagnostics** | **Analytics / Crash logs / Ad tracking** | **No** | No | N/A | N/A | Not collected. Server error responses strictly sanitize record IDs, credentials, and stack traces. |

---

## 4. Android Permissions & Play Store Review Justifications

Every permission requested across `:app`, `:core:*`, and `:feature:*` must match the exact runtime scope below. No broad storage permissions (`READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `MANAGE_EXTERNAL_STORAGE`) or background location (`ACCESS_BACKGROUND_LOCATION`) permissions are requested.

| Permission / Feature | Protection / Scope | Where Used | User-Facing Rationale & Play Review Justification |
| --- | --- | --- | --- |
| `android.permission.CAMERA` (`hardware.camera` `required="false"`) | Dangerous (Runtime) | `:core:camera`, `:feature:camera`, `:feature:messages`, `:feature:groups` (QR scan) | Core app functionality: live camera preview, photo capture, 10s portrait video recording, and QR invite scanning. Prompted in onboarding (`CAMERA` step) and on-demand in `FlashMessagesActivity`. |
| `android.permission.RECORD_AUDIO` | Dangerous (Runtime) | `:core:camera`, `:feature:camera`, `:feature:messages` | Core app functionality: records ambient audio during 10-second video taps (photos never open the microphone). Prompted in onboarding (`MICROPHONE` step) or on first video capture. |
| `android.permission.ACCESS_COARSE_LOCATION` & `android.permission.ACCESS_FINE_LOCATION` | Dangerous (Runtime, **Foreground Only**) | `:core:sensors`, `:feature:camera`, `:feature:playback` | Optional user-triggered context: (1) quantizes a foreground fix (≤ 15 min) into a ~11 km `v1/<row>/<col>` grid cell when **Weather** is enabled for a group (works with Coarse location alone), (2) embeds a GPS pin inside E2EE taps when **Location** is enabled for a group, and (3) optionally computes sender-to-viewer distance on the playback map. **Never requests `ACCESS_BACKGROUND_LOCATION`.** Pre-OS consent modal (`Share Weather` / `Share Location`) explains scope before prompting. |
| `android.permission.ACTIVITY_RECOGNITION` | Dangerous (Runtime, API 29+) | `:core:sensors` (`MotionSensor`) | Optional user-triggered context: detects the current foreground movement state (`walking`, `running`, `cycling`, `automotive`, `stationary`) so recipients see e.g. *"Cycling in San Francisco"* only for groups where the user turned on Motion. |
| `android.permission.READ_CONTACTS` | Dangerous (Runtime, Optional) | `:feature:groups` (`ContactSearchScreen`) | Optional convenience in **Menu → Search Contacts**: lets users search their local address book to invite friends via Android Sharesheet. Contacts never leave the device. |
| `android.permission.POST_NOTIFICATIONS` | Dangerous (Runtime, API 33+) | `:core:cloud` (`NotificationHelper`, `FlashpaperMessagingService`) | Delivers heads-up notifications for incoming decrypted taps (`flashpaper_taps`), group invites (`flashpaper_invites`), and 2-second delayed offline connectivity alerts (`flashpaper_sync`). |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` and legacy Bluetooth permissions | Normal | Nearby Connections | Play services checks Wi-Fi state before discovery. Legacy Bluetooth permissions apply through API 30. |
| Bluetooth scan, advertise and connect, `NEARBY_WIFI_DEVICES`, optional UWB | Runtime | Tap to Pair | Android 12 and later use nearby device access. Versions through Android 12 also need location for discovery. QR and NFC remain available for Android group invitations. |
| `android.permission.NFC` & `android.permission.BIND_NFC_SERVICE` (`hardware.nfc` / `hardware.nfc.hce` `required="false"`) | Normal / Service Binding | `:core:pairing` (`FlashpaperNfcHceService`, AID `F0464C4153485041504552`) | Fallback Tap-to-Pair transport on non-UWB Android phones: serves a signed/validated `NfcInvitePayload` (`https://flashpaper.joeblau.com/invite/...`) only while the Host actively has the Tap-to-Pair Share screen open (otherwise replies ISO 7816-4 `69 85` Conditions Not Satisfied). |
| `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` | Special App Access (**Opt-In Settings Toggle**) | `:core:music` (`FlashpaperMusicNotificationListenerService`) | **Play Review Declaration (Critical)**: Android requires a `NotificationListenerService` component token exclusively to call `MediaSessionManager.getActiveSessions(componentName)` so users who opt into **Music Sync** can see their currently playing YouTube Music / Spotify track and scrub/preview it before recording. `FlashpaperMusicNotificationListenerService` overrides **zero** `onNotificationPosted` / `onNotificationRemoved` callbacks and **never reads, inspects, stores, or transmits any notification content** from any app. Users can decline this access and still choose an audio file through the system picker. |
| **Scoped MediaStore & Photo Picker** (**Zero Storage Permissions**) | No runtime permission on API 29+ | `:feature:playback` (`MediaStoreExporter`), `:feature:saved` (`AndroidMediaStoreExporter`), `:feature:auth` (`ProfileSetupSheet`) | Exporting received/saved taps writes directly to `Pictures/Flashpaper` and `Movies/Flashpaper` using `MediaStore` `IS_PENDING = 1 -> 0` (requiring **zero** `WRITE_EXTERNAL_STORAGE` or `READ_MEDIA_*` permissions on `minSdk = 29`). Choosing a profile avatar uses Android's system Photo Picker (`ActivityResultContracts.PickVisualMedia`), which grants one-shot URI access without broad gallery permissions. |
| `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, `VIBRATE` | Normal | `:core:cloud`, `:core:haptics`, `:core:fx` | Cloud sync, reachability banner/offline alerts, and tactile feedback (all 17 haptic cues + burn sequence). |
| `<queries>` (`com.google.android.apps.youtube.music`, `com.spotify.music`, `CustomTabsService`) | Package Visibility | `:core:music` | Checks whether YouTube Music or Spotify is installed to offer native music deep-links/App Remote, and opens Chrome Custom Tabs for Spotify PKCE OAuth. No `QUERY_ALL_PACKAGES` permission is declared. |

### Standalone Messaging Companion (`FlashMessagesActivity`) Permission Boundary

`google/feature/messages/src/main/AndroidManifest.xml` enforces strict 1:1 parity with `apple/FlashpaperMessages/Info.plist`:
- Declares **only** `CAMERA`, `RECORD_AUDIO`, and `VIBRATE`.
- Never requests Location, Motion, Weather, Contacts, Nearby/UWB/NFC, or Google Account credentials.
- Shares drafts solely via `FlashMessagesFileProvider` (`${applicationId}.messages.fileprovider`, `exported="false"`, `grantUriPermissions="true"`) scoped strictly to `cacheDir/FlashpaperDrafts/`.

---

## 5. Android Auto Backup & Device-to-Device (D2D) Transfer Exclusions

Just as iOS sets `URLResourceValues.isExcludedFromBackup = true` on Saved Taps and stores Keychain items with non-migrating device protection, Flashpaper Android **must exclude** hardware-bound cryptographic material, OAuth tokens, and ephemeral media from Google Drive Auto Backup and Device-to-Device transfers.

### Complete On-Device Storage Inventory & Backup Policy

| Storage Path / File | Owner Module | Sensitivity | Cloud Backup (`backup_rules.xml` / `cloud-backup`) | D2D Transfer (`device-transfer`) | Rationale |
| --- | --- | --- | --- | --- | --- |
| `shared_prefs/com.joeblau.flashpaper.secret_keystore.xml` | `:core:crypto` (`AndroidKeyStoreSecretKeyStore`) | **Critical (E2EE Private Keys)** | **EXCLUDE** | **EXCLUDE** | AES-256-GCM blobs wrapped by non-exportable `AndroidKeyStore` key `com.joeblau.flashpaper.keystore.master.v1` (StrongBox/TEE). Private keys remain strictly device-local and are never backed up to Firestore or Google Drive (legacy `privateKeys/{uid}` records are write-disabled and purged during bootstrap); each device generates its own keypair on install. |
| `shared_prefs/flashpaper_spotify_secure_tokens.xml` | `:core:music` (`KeystoreSpotifyTokenStore`) | **Critical (OAuth Refresh Token)** | **EXCLUDE** | **EXCLUDE** | Encrypted with non-exportable Keystore alias `com.joeblau.flashpaper.spotify.refresh.aes`; unusable on a different device. |
| `files/inbox/` | `:core:cloud` (`CloudMessageRepository`) | **High (Ephemeral Decrypted Media)** | **EXCLUDE** | **EXCLUDE** | Unviewed ephemeral photos/videos must never be copied to Google Drive Backup or migrated between devices. |
| `no_backup/SavedTaps/<sha256(uid)>/` (with `.nomedia`) | `:feature:saved` (`SavedTapStore`) | **High (Device-Only Saved Taps)** | **Automatically Excluded** (`noBackupFilesDir`) | **Automatically Excluded** (`noBackupFilesDir`) | Stored under `Context.getNoBackupFilesDir()` (exact Android equivalent of `isExcludedFromBackup = true`) with `.nomedia` to block MediaStore indexing. |
| `cache/FlashpaperDrafts/` & `cache/outbox/` | `:feature:messages`, `:core:cloud` | **High (Ephemeral Drafts / Ciphertexts)** | **Automatically Excluded** (`cacheDir`) | **Automatically Excluded** (`cacheDir`) | Cache directory is never backed up by Android; `FlashDraftFiles` auto-prunes drafts after 24 hours. |
| `files/datastore/flashpaper_cloud_prefs.preferences_pb` | `:core:cloud` (`FlashpaperCloudDataStore`) | **Medium (Session, Processed IDs, Group Order)** | **EXCLUDE** | **EXCLUDE** | Prevents restoring stale auth sessions, stale `ProcessedMessageStore` FIFOs, or another account's local preferences onto a fresh install. |
| `files/datastore/flashpaper_group_sensors.preferences_pb` | `:core:sensors` (`GroupCapturePreferencesStore`) | **Medium (Per-Group Sensor Opt-Ins)** | **EXCLUDE** | **EXCLUDE** | Sensor sharing choices are strictly device-local; fresh installs must always start with all per-group sensors OFF. |
| `files/datastore/flashpaper_music_preferences.preferences_pb` | `:core:music` (`DataStoreMusicPreferenceStore`) | Low (UI Provider Preference) | Optional / Exclude | Optional / Exclude | Excluding keeps backup policy uniform (`exclude` all sensitive/local DataStores). |

### Reference Manifest Rules (`app/src/main/res/xml/`)

Ensure `<application>` in `app/src/main/AndroidManifest.xml` configures both `android:fullBackupContent="@xml/backup_rules"` (API 29–30) and `android:dataExtractionRules="@xml/data_extraction_rules"` (API 31+):

#### `res/xml/backup_rules.xml` (Android 10–11 / API 29–30)

```xml
<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
    <!-- Never back up hardware-Keystore-wrapped E2EE keys or Spotify OAuth tokens -->
    <exclude domain="sharedpref" path="com.joeblau.flashpaper.secret_keystore.xml" />
    <exclude domain="sharedpref" path="flashpaper_spotify_secure_tokens.xml" />

    <!-- Never back up ephemeral decrypted inbox taps -->
    <exclude domain="file" path="inbox/" />

    <!-- Keep sessions, processed message FIFOs, and per-group sensor opt-ins strictly device-local -->
    <exclude domain="file" path="datastore/flashpaper_cloud_prefs.preferences_pb" />
    <exclude domain="file" path="datastore/flashpaper_group_sensors.preferences_pb" />
    <exclude domain="file" path="datastore/flashpaper_music_preferences.preferences_pb" />
</full-backup-content>
```

#### `res/xml/data_extraction_rules.xml` (Android 12+ / API 31+)

```xml
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup disableIfNoEncryptionCapabilities="true">
        <exclude domain="sharedpref" path="com.joeblau.flashpaper.secret_keystore.xml" />
        <exclude domain="sharedpref" path="flashpaper_spotify_secure_tokens.xml" />
        <exclude domain="file" path="inbox/" />
        <exclude domain="file" path="datastore/flashpaper_cloud_prefs.preferences_pb" />
        <exclude domain="file" path="datastore/flashpaper_group_sensors.preferences_pb" />
        <exclude domain="file" path="datastore/flashpaper_music_preferences.preferences_pb" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="com.joeblau.flashpaper.secret_keystore.xml" />
        <exclude domain="sharedpref" path="flashpaper_spotify_secure_tokens.xml" />
        <exclude domain="file" path="inbox/" />
        <exclude domain="file" path="datastore/flashpaper_cloud_prefs.preferences_pb" />
        <exclude domain="file" path="datastore/flashpaper_group_sensors.preferences_pb" />
        <exclude domain="file" path="datastore/flashpaper_music_preferences.preferences_pb" />
    </device-transfer>
</data-extraction-rules>
```

---

## 6. Pre-Submission Play Console Compliance Checklist

Before promoting an AAB from Internal Testing to Production:

- [ ] **Merged Manifest Audit**: Inspect `app/build/outputs/logs/manifest-merger-release-report.txt` and verify:
  - Zero `AD_ID`, `ACCESS_BACKGROUND_LOCATION`, `QUERY_ALL_PACKAGES`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, or `MANAGE_EXTERNAL_STORAGE` permissions.
  - `BLUETOOTH_SCAN` and `NEARBY_WIFI_DEVICES` carry `android:usesPermissionFlags="neverForLocation"`.
  - Hardware features (`camera`, `nfc`, `nfc.hce`, `uwb`) all declare `android:required="false"` so non-UWB/non-NFC phones remain eligible in Play Store device catalog.
  - `android:fullBackupContent="@xml/backup_rules"` and `android:dataExtractionRules="@xml/data_extraction_rules"` are active.
- [ ] **Play Console App Content**:
  - Data Safety form matches Section 3 verbatim.
  - Privacy Policy URL and Web Account Deletion URL are live and reachable over HTTPS.
  - Advertising ID declaration states **No, my app does not use advertising ID**.
  - Notification Listener review notes explain `FlashpaperMusicNotificationListenerService`'s sole `MediaSessionManager.getActiveSessions` scope (with short screen-recording demo if requested by Google Play review).
- [ ] **Google Weather & Maps Attribution**:
  - **Menu → Sensors → Weather Data Sources** displays Google Weather attribution and opens `https://developers.google.com/maps/documentation/weather`.
  - Google Maps watermark remains unobstructed on `PlaybackMapOverlay`.
- [ ] **Export Compliance**:
  - Mirrors Apple's `ITSAppUsesNonExemptEncryption = false` declaration (standard authenticated encryption solely for user-to-user messaging privacy and HTTPS transport).
