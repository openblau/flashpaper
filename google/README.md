# Flashpaper for Android & Google Cloud

Native Kotlin + Jetpack Compose Android client and Google Cloud backend for Flashpaper, built with 1:1 product, cryptographic, audio-visual, and tactile parity with the iOS app in [apple/](../apple).

> See the repository root [README.md](../README.md) for the Apple iOS 26 project and [apple/OnboardingPhotos.md](../apple/OnboardingPhotos.md) for bundled onboarding photography credits.

## Toolchain & Platform Requirements

| Component | Version / Target |
| --- | --- |
| Android Gradle Plugin (AGP) | `8.10.1` |
| Kotlin | `2.1.21` (JVM target `17`) |
| `minSdk` / `targetSdk` / `compileSdk` | `29` (Android 10) / `36` (Android 16) / `36` |
| Jetpack Compose BOM | `2025.05.00` (Material 3, Navigation Compose `2.9.0`) |
| CameraX / Media3 | `1.4.2` / `1.6.1` |
| Firebase BOM | `33.14.0` |
| Cloud Function Runtime | Node.js `>= 22` + TypeScript (two Firestore triggers and an authenticated HTTPS endpoint for paired phones) |
| Firebase Deployment | `firebase deploy` (Firestore rules/indexes, Storage rules, push trigger, static `assetlinks.json` Hosting) |

---

## Module Architecture

The Gradle multi-module build ([settings.gradle.kts](settings.gradle.kts)) separates platform primitives (`:core:*`), isolated feature vertical slices (`:feature:*`), and the thin composition root (`:app`).

```mermaid
flowchart TD
    app[":app (FlashpaperApplication, FlashpaperAppContainer, MainActivity, AppRoutes)"]

    subgraph Features [":feature:*"]
        fAuth[":feature:auth"]
        fCam[":feature:camera"]
        fPlay[":feature:playback"]
        fGrp[":feature:groups"]
        fMenu[":feature:menu"]
        fSaved[":feature:saved"]
        fMsg[":feature:messages (Standalone Zero-Auth Host)"]
    end

    subgraph Core [":core:*"]
        cCloud[":core:cloud"]
        cCam[":core:camera"]
        cEd[":core:editor"]
        cFx[":core:fx"]
        cSens[":core:sensors"]
        cMus[":core:music"]
        cPair[":core:pairing"]
        cCrypto[":core:crypto"]
        cMeta[":core:metadata"]
        cHap[":core:haptics"]
        cDes[":core:design"]
        cMod[":core:model"]
    end

    subgraph GCP ["google/cloud (Firebase — Zero API Server)"]
        fs["Firestore Native + Rules"]
        gcs["Legacy media downloads"]
        fn["Cloud Function: onDocumentCreated -> FCM"]
        host["Firebase Hosting (.well-known/assetlinks.json)"]
    end

    app --> fAuth & fCam & fPlay & fGrp & fMenu & fSaved & fMsg
    fAuth & fCam & fPlay & fGrp & fMenu --> cCloud
    fCam --> cCam & cEd & cSens & cMus & cMeta & cHap & cDes
    fPlay --> cFx & cSens & cMeta & cHap & cDes
    fGrp --> cPair & cMeta & cHap & cDes
    fSaved --> cMeta & cSens & cHap & cDes
    fMsg --> cCam & cEd & cMus & cMeta & cHap & cDes
    cCloud --> cCrypto & cMeta & cSens & cHap & cMod
    drive["User’s Google Drive"]
    cCloud <--> drive & fs
    gcs --> cCloud
    fs -. onDocumentCreated .-> fn
    fn -. silent FCM push .-> cCloud
    host -. App Links .-> app
```

### Module Directory

| Module | Responsibility |
| --- | --- |
| `:app` | `FlashpaperApplication`, `FlashpaperAppContainer` DI graph, `MainActivity` (`Theme.Flashpaper.Splash`, App Links, Spotify OAuth callback, `FlashpaperLaunchBurnOverlay`, `TouchVisualizerOverlay`), and `AppRoutes` NavHost. |
| `:core:model` | Pure-Kotlin domain models, repository interfaces, `Constants`, and all 17 `HapticCue` identifiers. |
| `:core:design` | Forced-dark Compose theme (`FlashpaperTheme`), `TouchVisualizerOverlay`, bundled launch textures (`Ivory.jpg`, `Charcoal.jpg`, `Fire.png`), and 9+1 WAV burn audio stems. |
| `:core:haptics` | `AndroidHapticsEngine`, `HapticCueRegistry` (`VibrationEffect.Composition` on API 30+/31+, waveform fallback on API 29+, recording-safe `VibrationAttributes.USAGE_TOUCH`), and 9-keyframe 780ms `BurnSequencePlanner`. |
| `:core:crypto` | BouncyCastle X25519 + HKDF-SHA256 + ChaCha20-Poly1305 + Ed25519 sealing, `VideoEnvelope` v1 manifest/receipt codec, and `AndroidKeyStoreSecretKeyStore` (StrongBox with TEE fallback). |
| `:core:metadata` | `FlashpaperMetadataCodec` (EXIF/QuickTime/MP4 custom tags, `v1/<row>/<col>` weather cell, lossless `stripLegacyPhotoMusic`) and `GroupIconCodec`. |
| `:core:fx` | `BurnShaderSource` (AGSL `RuntimeShader` on API 33+, OpenGL ES 3.0 instanced 156-ember renderer on API 29–32, Canvas fallback), `FlashpaperLaunchBurnOverlay`, `FlashpaperCardDissolve`, and 9-stem 3D binaural `FlashpaperLaunchAudioEngine`. |
| `:core:sensors` | `MotionSensor` (Activity Recognition + 3s dip hold), `LocationSensor` (`FusedLocationProviderClient` + `Geocoder`), `WeatherGridCell` (~11 km), `GoogleWeatherClient`, and `GroupCapturePreferencesStore`. |
| `:core:music` | `YouTubeMusicController` (`FlashpaperMusicNotificationListenerService` + `MediaSessionManager`), `SpotifyAuthAndApiClient` (PKCE + Keystore AES-256-GCM + `SpotifyAppRemoteBridge` + Web API), and `MusicProviderCoordinator`. |
| `:core:camera` | `FlashCameraController` (CameraX + Camera2 focal-length presets, 1080p 9:16 5 Mbps persistent video recording with mid-recording flip, 10s cap, zero LED flash, continuous AF/AE), `ZoomMath`, `RecordingMeterBar`, and `MediaOverlayCompositor`. |
| `:core:editor` | Non-focusing `DrawingCanvasView` (the iOS pen only: widths 1/6/12/18/25, 8 iOS swatches at 0.8 alpha, no eraser or undo; Clear erases everything), `TextOverlayCanvas` (44sp / 36sp ExtraBold, drag/pinch/rotate, suppressed copy/paste toolbar), and `CameraEditorBar`. |
| `:core:pairing` | `ProximityPairingCoordinator` (Google Nearby Connections UKEY2 + Jetpack UWB ranging), `FlashpaperNfcHceService` (ISO 7816-4 AID `F0464C4153485041504552`), and ZXing QR fallback. |
| `:core:cloud` | `FlashpaperCloudContainer`, `GoogleAuthRepository`, `CloudUserRepository`, `CloudPkiRepository`, `CloudGroupRepository`, `CloudMessageRepository`, `FlashpaperMessagingService`, `NotificationHelper`, and `NetworkReachabilityMonitor`. |
| `:feature:auth` | `RootStateMachine`, `LoggedInBootstrapCoordinator`, `OnboardingScreen` + `OnboardingPhotoStack`, `LoggedOutScreen`, and `ProfileSetupSheet` (`AvatarCompressor` 256×256 ≤ 32 KiB). |
| `:feature:camera` | `CameraScreen`, `CameraViewModel`, `CaptureFlightOverlay` (300ms parabolic arc), `CancelSendController` (3s undo), `GroupSensorControlsOverlay`, and `CameraGroupPagerGrid` (4×2 = 8 slots/page). |
| `:feature:playback` | `PlaybackScreen`, `PlaybackViewModel`, 3D `PlaybackCardStack`, gapless `PlayerLooperView` (Media3 ExoPlayer), `PlaybackMapOverlay` (Google Maps 15-level zoom, 3D glass tilt slider, `PrivacyMosaicView`), `ContextualGlassFooter`, and `MediaStoreExporter`. |
| `:feature:groups` | `MyGroupsScreen` (drag-to-reorder pages), `GroupEditorScreen`, `GroupShareSheet`, `ProximityPairingScreen`, `ContactSearchScreen`, and `GroupMemberGrid`. |
| `:feature:menu` | `MenuScreen`, `SensorSettingsScreen`, `WeatherDataSourcesScreen`, `MusicSettingsScreen`, and `ResetKeysScreen`. |
| `:feature:saved` | `SavedTapStore` (`noBackupFilesDir/SavedTaps/<sha256(uid)>/` POSIX hard links + `.nomedia`), `SavedTapsScreen` (Videos/Photos tabs + Edit Mode `#77`), and `SavedTapPagerScreen`. |
| `:feature:messages` | Standalone zero-auth `FlashMessagesActivity` (`ACTION_GET_CONTENT`, `ACTION_PICK`, `ACTION_SEND`, App Links viewer), `FlashMessagesFileProvider`, `MessagesCompanionScreen`, `FlashMusicPanel`, and `FlashViewerScreen`. |

---

## Apple → Google Ecosystem Parity Map

| Capability | Apple (`apple/`) | Android & Google Cloud (`google/`) |
| --- | --- | --- |
| UI Framework | SwiftUI + UIKit (`SceneDelegate`) | Jetpack Compose + Material 3 (`MainActivity`, `AppRoutes`) |
| Burn Shaders & Embers | Metal (`Flashpaper.metal`) | AGSL `RuntimeShader` (API 33+) & OpenGL ES 3.0 `#version 300 es` (API 29–32) + Canvas fallback |
| Launch Spatial Audio | `AVAudioEngine` + `AVAudioEnvironmentNode` (9 mono stems) | `WavPcmMixer` 3D binaural spatializer + `AudioTrack` (`MODE_STATIC`, 9 mono stems + `FlashBurn.wav` fallback) |
| Haptics (17 cues + burn) | Core Haptics (`CHHapticEngine`) + `UIImpactFeedbackGenerator` | `VibratorManager` / `VibrationEffect.Composition` (API 30+/31+) + waveform fallback + `VibrationAttributes.USAGE_TOUCH` |
| Camera & Video | `AVFoundation` (`AVCaptureSession`, multi-cam/lens) | CameraX `1.4.2` + Camera2 Interop + `asPersistentRecording()` + Media3 `Transformer` |
| Drawing & Text | PencilKit (`PKCanvasView`) + `TextOverlayView` | `DrawingCanvasView` (offscreen Compose ink layer) + `TextOverlayCanvas` |
| Identity & Auth | Sign in with Apple / iCloud Account (`CKContainer`) | Android Credential Manager (Google Sign-In) + Firebase Auth + Firebase App Check (Play Integrity) |
| Cloud database and files | CloudKit private and shared databases with CKAsset | Personal Google Drive stores files. Firestore coordinates shared groups, public keys and delivery. |
| Push notifications | `CKDatabaseSubscription` + APNs | [Paired phone FCM](docs/paired-notifications.md) plus Firestore group triggers and `FlashpaperMessagingService` |
| Scheduled Auto-Flush | Client & CloudKit 6-hour sweep | Client-side 6-hour throttled sweep in `CloudMessageRepository` (matching Apple's CloudKit sweep) |
| Key Storage | Keychain (`kSecAttrAccessibleAfterFirstUnlock`) | Android Keystore AES-256-GCM master key (StrongBox → TEE) + private wrapped prefs (excluded from Auto Backup) |
| Sensors & Weather | CoreMotion + CoreLocation + WeatherKit | Activity Recognition API + `FusedLocationProviderClient` + direct Google Maps Platform Weather API (Android-restricted API key, `v1/<row>/<col>`) |
| Maps | MapKit (15-level zoom, 3D pitch, privacy mosaic) | Google Maps Compose (15-level zoom `3.0f..20.0f`, `0°..67.5°` 3D glass tilt slider, `PrivacyMosaicView`) |
| Music Sync | MusicKit (Apple Music) + Spotify iOS SDK / PKCE | YouTube Music (`NotificationListenerService` + `MediaSessionManager`) + Spotify PKCE / App Remote / Web API |
| Tap to Pair | Nearby Connections with Share Group and Join Group. | Nearby Connections with the same group invitation protocol. |
| Messaging Extension | iMessage App Extension (`FlashpaperMessages.appex`) | Zero-auth `FlashMessagesActivity` (`ACTION_GET_CONTENT`/`PICK`, `ACTION_SEND`, App Links, `FlashMessagesFileProvider`) |
| Access | Free | Free |
| Privacy & Release | `PrivacyInfo.xcprivacy` + `testflight.sh` (IPA) | [PLAY_DATA_SAFETY.md](docs/PLAY_DATA_SAFETY.md) + `backup_rules.xml` / `data_extraction_rules.xml` + `play-release.sh` (AAB) |

---

## Local Build & Testing

All Gradle commands run from `google/` (or from the repo root via `./google/gradlew -p google ...`).

### Build Debug APK

```sh
cd google
./gradlew :app:assembleDebug
```

Debug builds automatically apply `applicationIdSuffix = ".debug"` (`com.joeblau.flashpaper.debug`) and `versionNameSuffix = "-debug"` so they install side-by-side with release builds.

### Run All JVM Unit Tests

```sh
cd google
./gradlew testDebugUnitTest
```

Every `:core:*` and `:feature:*` module ships pure-JVM unit tests covering cryptography, `VideoEnvelope` v1, metadata codecs, shaders/audio math, haptics specs, zoom/timeline math, sensors/weather quantization, Spotify/YouTube Music, pairing state machines, cloud sync/flush, and UI view models—using deterministic fakes with no network or emulator required.

### Run Firebase push tests

```sh
cd google/cloud/functions
npm run typecheck
npm test
```

### Run On-Device / Emulator Instrumentation Tests

Connect a physical Android device (API 29+) or boot an emulator, then run:

```sh
cd google
./gradlew :app:connectedDebugAndroidTest
```

### Opt-In Live End-to-End Integration Flags

Default unit and instrumentation tests run completely offline against local synthetic fixtures. To run live backend, authentication, or weather checks (mirroring Apple's `FLASHPAPER_CLOUDKIT_TESTS` and `FLASHPAPER_SIGN_IN_TESTS` compile flags), pass Gradle properties from the command line or set them in `google/local.properties`:

| Gradle Property | `BuildConfig` Field | Default | Purpose |
| --- | --- | --- | --- |
| `-PflashpaperGcpTests=true` | `BuildConfig.FLASHPAPER_GCP_TESTS` | `false` | Runs live Firebase Hosting `assetlinks.json`, direct Firestore schema, and optional Google Weather readiness checks. |
| `-PflashpaperSignInTests=true` | `BuildConfig.FLASHPAPER_SIGN_IN_TESTS` | `false` | Runs live Google Credential Manager + Firebase Auth sign-in & profile round-trip verification on a signed device. |
| `-PflashpaperWeatherTests=true` | `BuildConfig.FLASHPAPER_WEATHER_TESTS` | `false` | Runs live Google Maps Platform Weather API hourly lookup checks using `WEATHER_API_KEY`. |

Example:

```sh
cd google
./gradlew :app:connectedDebugAndroidTest \
  -PflashpaperGcpTests=true \
  -PflashpaperSignInTests=true \
  -PflashpaperWeatherTests=true
```

---

## Feature Parity Highlights

### Flashpaper in Google Messages / RCS (`:feature:messages`)

`FlashMessagesActivity` is a completely standalone, zero-authentication companion mirroring `apple/FlashpaperMessages`:

- **Entrypoints**: Launched directly from Google Messages / Android RCS attachment pickers (`ACTION_GET_CONTENT` / `ACTION_PICK` for `image/*` and `video/*`), via Android Sharesheet / Direct Share (`ACTION_SEND`), or when opening incoming ephemeral Flash links (`https://flashpaper.joeblau.com/flash/v1/<uuid>`, `flashpaper://flash?v=1&id=<uuid>`, or cross-platform Apple `https://flashpaper.joeblau.com/#flash/1/<UUID>`).
- **Strict privacy isolation**: Declares only `CAMERA`, `RECORD_AUDIO`, and `VIBRATE`. Requires no Google Sign-In, touches no Flashpaper groups, and never embeds GPS location, motion activity, or weather metadata.
- **Capture & editor**: Compact circular shutter or expanded 34dp-rounded capture card; 250ms tap-vs-hold for photo or up to 10s portrait video with hold-and-slide zoom; `36sp` (4-line cap) caption overlay, freehand ink drawing, and zero-auth `FlashMusicPanel` (top-center on photos, bottom-center on videos).
- **Draft storage**: Writes isolated drafts to `cacheDir/FlashpaperDrafts/<UUID>/`, shared strictly via `FlashMessagesFileProvider` (`${applicationId}.messages.fileprovider`) with `FLAG_GRANT_READ_URI_PERMISSION` and automatic 24-hour pruning.
- **Incoming viewer**: `FlashViewerScreen` opens in forced-dark aspect-fit mode, starts videos paused (10s cap, resets to 0 on end, pauses on background), shows an expiry hint pill, and provides a one-tap **Flash back** reply flow.

### Camera Controls, Per-Group Sensors & Coarse Weather

- **Group pages**: Open **Menu → My Groups** to drag-reorder groups across 8-slot (4×2) camera pages. Order is persisted per account (`camera.groupOrder.<uid>`).
- Tap **Sensors** at the bottom left of the camera to see which groups receive **Motion Activity** (yellow `#FFD60A`), **Local Weather** (green `#30D158`) and **Map Location** (mint `#63E6E2`). Tap a group to change its three switches and use Back to review the updated colors. **Menu → Sensors** pauses sharing across groups while preserving each group’s choices. The bottom-right row shows **Draw**, **Music**, and **Text** from left to right. Captions and drawings clear after each send.
- **Weather privacy**: Enabling weather requires explicit in-app consent (**Share Weather**) and location permission. Flashpaper quantizes fixes (≤ 15 min old) into a latitude-compensated ~11 km grid cell (`v1/<row>/<col>`, max 12 UTF-8 bytes) stored in EXIF/QuickTime metadata—never used as a GPS pin or distance coordinate. Viewers query hourly conditions via Google Weather (cached in memory only, never written to disk) and display attribution under **Menu → Sensors → Weather Data Sources** (`https://developers.google.com/maps/documentation/weather`).

### Personal storage and nearby pairing

Private groups, their icon images, profile images and private key backups live in the signed-in user’s hidden Drive app-data folder. Choose **Invite Link** to create a single-use invitation for iPhone or Android. The group stays private. Older Android groups can still use their existing Firestore memberships and Google delivery addresses. No existing cloud files are deleted during setup.

Encrypted messages go into the sender’s My Drive. The sender grants reader access to the intended Google accounts. The app suppresses Drive notification emails. Firebase carries public keys, delivery references, signed headers, receipts and push notifications. A failed permission grant triggers cleanup before the app publishes a message. New uploads require Drive authorization.

In **My Groups**, open the group and choose **Tap to Pair Nearby**. The recipient selects **Join Group** in Tap to Pair. Verify the code on both phones. The invitation appears directly in **My Groups** and the confirmed group becomes a camera destination. To invite someone you’ve paired with before, open the group and choose **Invite a Paired Phone**. Use the menu beside a member to remove them from that group. [Paired groups](docs/paired-notifications.md) store encrypted photos and videos in CloudKit for iPhone senders and Google Drive for Android senders and exchange tiny encrypted push pointers via Firebase — zero media transits Flashpaper servers. Native iPhone-to-iPhone groups use Apple CloudKit `CKShare`.

### Shared Group Video Delivery (`VideoEnvelope` v1)

- When all recipients support version 1 of the video envelope, the app uploads one encrypted video to the sender’s My Drive and writes its signed manifest and file ID to Firestore.
- Recipients verify the signature and ciphertext digest, atomically persist the decrypted tap to `filesDir/inbox/<uid>/`, and write their capability receipt directly to Firestore (`groups/{groupId}/videoReceipts/{receiptId}`).
- When all expected receipts arrive, the completing client removes the Firestore envelope. The sender removes completed Drive files on a later sync. The file can remain if the sender never reconnects.

### Music Providers (YouTube Music & Spotify)

- To include audio in the next video, choose **Music → … → Add Audio File**. Select an unprotected file you have permission to share, choose the start time and preview it. Media3 mixes it with the microphone before the video is sent or saved. This works with headphones. The file replaces the provider link for that recording, and its location stays on the phone.

- Choose **Automatic**, **YouTube Music**, or **Spotify** in **Menu → Music**.
- **YouTube Music**: Uses the privacy-scoped `FlashpaperMusicNotificationListenerService` solely to obtain `MediaSessionManager.getActiveSessions` access for Now Playing metadata and `TransportControls` (5s rewind, seek, play/pause). When Music Sync is on, holding a group tile resumes the selected paused track if it still matches the current session. Flashpaper never reads or logs notification content from any app.
- **Spotify**: Uses OAuth 2.0 Authorization Code with PKCE (`S256`) over Chrome Custom Tabs returning to `com.joeblau.flashpaper.spotify://callback`, requesting `user-read-playback-state user-modify-playback-state app-remote-control`. Refresh tokens are AES-256-GCM encrypted in Android Keystore (`KeystoreSpotifyTokenStore`). Connects locally via `SpotifyAppRemoteBridge` and falls back to the Spotify Web API.
- Flashpaper never embeds a Spotify or YouTube Music audio stream in video files, pauses only previews it initiated when recording stops, and strips/omits music metadata from photos.

---

## Firebase & Google Cloud Deployment (Zero-API-Server Architecture)

Enable the Google Drive API for the Google Cloud project that owns the Android OAuth client. The app uses Android Credential Manager for sign-in and Google Identity Services for separate Drive authorization. Configure the OAuth consent screen for `drive.appdata` and `drive.file`. The project also uses Firebase Authentication, Firestore, FCM, and Google Maps Platform Weather.

The **only** cloud code in [google/cloud/](cloud) is:
1. Security rules (`firestore.rules`, `firestore.indexes.json`, `storage.rules`) enforcing anti-spoofing ownership, group membership ACLs, direct `invites/{token}` acceptance, and video-flush protection.
2. Two [Firestore triggers](cloud/functions/src/index.ts) notify Android group members on message or video creation. The separate [paired notification endpoint](cloud/functions/src/peerPush.ts) accepts authenticated registration, revocation and encrypted notification requests from both platforms. The [room endpoint](cloud/functions/src/peerRoom.ts) lets the phones of a group find each other while the owner's phone is off ([protocol](docs/group-rooms.md)).
3. Static Firebase Hosting serving `https://flashpaper.joeblau.com/.well-known/assetlinks.json` for verified Android App Links.

```text
google/cloud/
├── firebase.json                     # Firestore, Storage, Functions & Hosting deploy manifest
├── firestore.rules                   # Firestore Native security rules (anti-spoofing, group ACLs, invites, video protection)
├── firestore.indexes.json            # Composite collection indexes
├── storage.rules                     # Locked Cloud Storage rules (zero client uploads; all media lives in user-owned Google Drive / iCloud)
├── public/
│   └── .well-known/assetlinks.json   # Static Verified Android App Links manifest
└── functions/
    ├── package.json                  # Firebase Functions (2nd Gen) + Admin SDK
    └── src/index.ts                  # Exports group triggers, peerPush and peerRoom
```

### 1. Deploy Rules, Push Trigger Function & Static `assetlinks.json`

```sh
cd google/cloud/functions
npm ci
npm run typecheck
npm test

cd ..
firebase deploy --project <YOUR_FIREBASE_PROJECT_ID>
```

You can also deploy individual targets (`--only firestore,storage`, `--only functions`, or `--only hosting`).

Only the backend is per-environment. The apps are production-only, with client endpoints hard-coded on purpose. See [Environments](docs/paired-notifications.md#environments) for where they live and how to test staging.

### 2. Android App Links Verification (`assetlinks.json`)

Update `google/cloud/public/.well-known/assetlinks.json` with your Google Play App Signing SHA-256 certificate fingerprint (plus local debug/release upload certificate fingerprints when testing staging) and deploy via `firebase deploy --only hosting` so `https://flashpaper.joeblau.com/.well-known/assetlinks.json` serves:

```json
[
  {
    "relation": ["delegate_permission/common.handle_all_urls"],
    "target": {
      "namespace": "android_app",
      "package_name": "com.joeblau.flashpaper",
      "sha256_cert_fingerprints": ["<PLAY_APP_SIGNING_SHA256>"]
    }
  }
]
```

Verify on a connected device after installing:

```sh
adb shell pm verify-app-links --re-verify com.joeblau.flashpaper
adb shell pm get-app-links com.joeblau.flashpaper
```

Confirm `flashpaper.joeblau.com: verified` for both group invites (`https://flashpaper.joeblau.com/invite/*` → `MainActivity`) and ephemeral messaging flashes (`https://flashpaper.joeblau.com/flash/*` → `FlashMessagesActivity`).

---

## Secrets & API Keys

Configure local development overrides in `google/local.properties` (git-ignored) or pass `-P` flags in CI. **Never commit API keys, `google-services.json`, or release keystores to Git.**

| Key / File | Where Configured | Notes & Restrictions |
| --- | --- | --- |
| `SPOTIFY_CLIENT_ID` | `gradle.properties` / `local.properties` → `BuildConfig.SPOTIFY_CLIENT_ID` | **Public** Spotify OAuth client ID only. Flashpaper uses Authorization Code + PKCE (`com.joeblau.flashpaper.spotify://callback`); keep the Spotify client secret completely out of the APK. Personal dev apps allow the Premium owner + up to 5 test users; public distribution requires Spotify Business access. |
| `MAPS_API_KEY` | `gradle.properties` / `local.properties` → `manifestPlaceholders["MAPS_API_KEY"]` | Maps SDK for Android key. Restrict in Google Cloud Console to **Android apps** (`com.joeblau.flashpaper` + release/debug SHA-1 fingerprints) and limit to **Maps SDK for Android**. |
| `WEATHER_API_KEY` | `gradle.properties` / `local.properties` → `BuildConfig.WEATHER_API_KEY` | Google Maps Platform Weather API key called directly from `GoogleWeatherClient`. Restrict in Google Cloud Console to **Android apps** (`com.joeblau.flashpaper` + release/debug SHA-1 fingerprints) and limit to **Weather API**; gracefully falls back to `null` when blank or offline. |
| `google/app/google-services.json` | Firebase Console → Android app `com.joeblau.flashpaper` (and `.debug`) | Configures Firebase Auth, Cloud Firestore, Cloud Storage, FCM, and App Check (Play Integrity). When absent in local/demo builds, `FlashpaperCloudContainer` gracefully runs with offline/in-memory repositories. |
| Release signing keystore | Protected signing environment | Run `./google/scripts/play-release.sh sign build-N` from the repository root with the dedicated Play upload key. See the [signing inputs](../docs/mobile-beta.md). |

Example `google/local.properties` snippet:

```properties
sdk.dir=/Users/<you>/Library/Android/sdk
SPOTIFY_CLIENT_ID=<spotify-public-client-id>
MAPS_API_KEY=<restricted-android-maps-key>
WEATHER_API_KEY=<restricted-android-weather-key>
```

---

## Google Play beta builds

Use the same `build-N` tag as TestFlight. From the repository root, run the following commands to check the next number and build an unsigned example.

```sh
git fetch --tags origin
./google/scripts/play-release.sh next-tag
./google/scripts/play-release.sh bundle build-20
```

Both platforms count historical Android tags when suggesting the next number. The script verifies the package and version in the merged manifest and checks the bundle archive before copying it to `.build/play/`. It accepts historical `android-build-N` tags for local rebuilds.

See the [shared beta checklist](../docs/mobile-beta.md) for signing and Play Open testing. The [English store listing](fastlane/metadata/android/en-US) includes screenshots captured on a clean Android emulator.

## Privacy, Compliance & Hardware QA Docs

- [docs/PLAY_DATA_SAFETY.md](docs/PLAY_DATA_SAFETY.md) — Exact 1:1 Android equivalent of `PrivacyInfo.xcprivacy`, Google Play Console Data Safety declarations, runtime permission justifications for Play review, and Auto Backup / D2D exclusion rules.
- [docs/HARDWARE_PARITY_CHECKLIST.md](docs/HARDWARE_PARITY_CHECKLIST.md) — Exhaustive physical device QA matrix across Pixel, Samsung, and non-UWB / legacy API 29–32 Android hardware covering all 17 haptic cues, GPU burn shaders, 9-stem spatial audio, CameraX, `CaptureFlight`, editor, sensors, music, Google Maps, UWB/NFC/QR pairing, Saved Taps Edit Mode, and Google Messages companion flows.
