# Flashpaper Android — Physical Device Hardware Parity QA Checklist

> **Tracking Issue**: `#75` (Physical Hardware Parity Verification) & `#77` (Saved Taps Edit Mode)  
> **Scope**: Release-gate manual verification on real Android hardware confirming 1:1 sensory, camera, GPU, audio, sensor, pairing, billing, and messaging parity with iOS Flashpaper.  
> **Rule**: Emulators cannot sign off hardware haptics, Camera2 multi-lens switchovers, active-mic vibration, UWB ranging, NFC HCE, Spotify App Remote, or Play Billing flows. Every release candidate must pass on the physical device matrix below.

---

## 1. Required Physical Device Test Matrix

| Device Slot | Representative Hardware | OS / API Level | Key Hardware Paths Exercised |
| --- | --- | --- | --- |
| **D1 — Pixel Flagship** | Pixel 8 Pro / Pixel 9 Pro | Android 14–16 (API 34–36) | StrongBox Keystore, AGSL `RuntimeShader`, rich `VibrationEffect.Composition` (all 8 primitives), Android Spatializer, multi-lens `0.5x`/`1x`/`2x`/`5x` Camera2 switchovers, Jetpack UWB + NFC HCE, Google Messages RCS. |
| **D2 — Samsung Flagship** | Galaxy S24 Ultra / S25 Ultra | Android 14–15 (API 34–35, One UI) | Samsung linear resonant motor fallback/primitive fidelity, One UI Camera2 logical multi-camera zoom & persistent flip behavior, Knox/TEE Keystore, UWB + NFC antenna positioning, Play Billing, Google Messages / Samsung Messages intent pickers. |
| **D3 — Non-UWB / Legacy API 29–32** | Pixel 6a / Pixel 7a (non-UWB) **and/or** Android 10–12 (API 29–32) device | Android 10–12 (API 29–32) + non-UWB API 33+ | **OpenGL ES 3.0** (`FlashpaperGlRenderer`) burn shader & 156 instanced embers + Canvas fallback, `createOneShot`/`createWaveform` haptic fallback, non-UWB **NFC HCE + QR + Nearby manual invite** fallback, `AudioAttributes` API 29–32 vibration path. |
| **D4 — Peer Device(s)** | Second signed-in Android phone (+ optional iOS Flashpaper device) | Android 13–15 (and iOS 26 optional) | Two-device E2EE photo/video delivery, `VideoEnvelope` v1 multi-recipient cleanup, UWB/NFC/QR Tap-to-Pair, FCM push notifications, cross-platform Apple Flash link (`https://flashpaper.joeblau.com/#flash/1/<UUID>`) & EXIF/QuickTime metadata parity. |

### Pre-Flight Environment Setup

- [ ] Release-signed or staging-signed APK/AAB installed with real `MAPS_API_KEY`, Android-restricted `WEATHER_API_KEY`, `SPOTIFY_CLIENT_ID`, and `google-services.json` (with Firestore/Storage rules, the Firestore-to-FCM push trigger `google/cloud/functions/src/index.ts`, and static `assetlinks.json` Hosting deployed via `firebase deploy`).
- [ ] App Links verified on test devices (`adb shell pm get-app-links com.joeblau.flashpaper` reports `flashpaper.app: verified`).
- [ ] Two Google test accounts configured (one added to **Play Console → License Testing** for Billing checks).
- [ ] Wired or Bluetooth headphones on hand for 3D binaural spatial audio inspection.
- [ ] YouTube Music and Spotify apps installed on D1/D2; one device also tested *without* Spotify installed for Chrome Custom Tabs PKCE fallback.

---

## 2. All 17 Haptic Cues & Active Video Capture Tactile Parity (`:core:haptics`)

Verify `AndroidHapticsEngine` (`HapticCueRegistry` + `BurnSequencePlanner`) on **D1 (Composition API 31+)**, **D2 (Samsung motor)**, and **D3 (Waveform API 29–30 fallback)**.

### 2.1 Exhaustive 17-Cue Matrix

| ID | `HapticCue` | `isRecordingSafe` | Trigger Surface / Action | Expected Physical Feel (Primitives / Fallback) | D1 | D2 | D3 |
| --- | --- | --- | --- | --- | :-: | :-: | :-: |
| `HAP-01` | `TAP` | No | Tap standard menu/group/tool buttons | Crisp light click (`TICK` 0.55 / 14ms @ 140) | [ ] | [ ] | [ ] |
| `HAP-02` | `SELECTION` | No | Switch segmented tabs (`Videos \| Photos`), sensor/music options, swatch selection | Subtle micro-tick (`TICK` 0.40 / 10ms @ 102) | [ ] | [ ] | [ ] |
| `HAP-03` | `SUCCESS` | No | Group saved, profile updated, invite accepted, Tap-to-Pair joined | Ascending two-beat confirm (`TICK` 0.55 → 65ms → `CLICK` 0.90) | [ ] | [ ] | [ ] |
| `HAP-04` | `WARNING` | No | Destructive dialog warning, offline/permission warning, retryable alert | Two-step heavy caution (`THUD` 0.78 → 95ms → `LOW_TICK` 0.62) | [ ] | [ ] | [ ] |
| `HAP-05` | `ERROR` | No | Failed send, invalid Spotify/YouTube link, invalid confirmation input | Distinct 4-pulse reject cadence (`CLICK`×2 → `THUD` 1.0 → `LOW_TICK`) | [ ] | [ ] | [ ] |
| `HAP-06` | `CANCEL` | No | Tap **Cancel** during 3s Cancel Send window or dismiss modal | Soft single low pulse (`LOW_TICK` 0.70 / 22ms @ 178) | [ ] | [ ] | [ ] |
| `HAP-07` | `SHUTTER` | **Yes** | Tap group tile (or Messages shutter) to capture a photo | Crisp rigid shutter snap (`CLICK` 0.85 / 18ms @ 217) | [ ] | [ ] | [ ] |
| `HAP-08` | `RECORDING_STARTED` | **Yes** | Hold group tile past 250ms to start 10s video recording | Firm rising start thump (`QUICK_RISE` 0.85 → 25ms → `CLICK` 1.0) | [ ] | [ ] | [ ] |
| `HAP-09` | `RECORDING_ENDING` | **Yes** | Continue holding video recording at **7s, 8s, and 9s** (`VIDEO_COUNTDOWN_WARNING_START_MS`) | Three light rhythmic ticks, one per second (`TICK` 0.45 / 12ms @ 115) | [ ] | [ ] | [ ] |
| `HAP-10` | `RECORDING_STOPPED` | **Yes** | Release hold or hit 10s automatic cap | Clean double-detent stop (`CLICK` 0.65 → 35ms → `LOW_TICK` 0.50) | [ ] | [ ] | [ ] |
| `HAP-11` | `CAMERA_FLIP` | **Yes** | Double-tap preview (idle **and** mid-recording) to flip front/back lens | Distinct spin-and-click feel (`SPIN` 0.55 → 30ms → `CLICK` 0.55) | [ ] | [ ] | [ ] |
| `HAP-12` | `ZOOM_PRESET` | **Yes** | Tap zoom badge or drag across a physical lens switchover (`0.5x ↔ 1x ↔ 2x/5x`) | Sharp optical detent tick (`TICK` 0.50 / 10ms @ 128) | [ ] | [ ] | [ ] |
| `HAP-13` | `CARD_THRESHOLD` | No | Drag Playback 3D card across dismiss threshold (+ progressive `playDragTick` during drag) | Crisp threshold snap (`CLICK` 0.55) + gentle escalating drag ticks (`0.08 + step*0.07`) | [ ] | [ ] | [ ] |
| `HAP-14` | `CARD_DISMISSED` | No | Flick Playback card off-screen | Solid dismissal thud (`THUD` 0.85 / 24ms @ 217) | [ ] | [ ] | [ ] |
| `HAP-15` | `HEART_SAVED` | No | Tap Heart icon on Playback card to archive to Saved Taps | Warm ascending double-beat (`QUICK_RISE` 0.60 → 55ms → `CLICK` 0.85) | [ ] | [ ] | [ ] |
| `HAP-16` | `BURN_IGNITE` | No | Paper burn ignition start (synced with 9-keyframe 780ms `BurnSequencePlanner`) | Strike ignition (`QUICK_RISE` 0.68 → 20ms → `THUD` 0.65) followed by crackle & ember fade-out | [ ] | [ ] | [ ] |
| `HAP-17` | `PAIRING_PROXIMITY_PULSE` | No | Bring two UWB phones together in Tap-to-Pair (`closeness` ≥ 0.45 → 0.55x, ≥ 0.78 → 0.90x) | Escalating closeness pulses (`LOW_TICK` scaled 0.35 / 0.55 / 0.90) | [ ] | [ ] | [ ] |

### 2.2 Active Video Recording & Haptics Guardrails

- [ ] `HAP-REC-01` **Active Microphone Haptics (`USAGE_TOUCH`)**: Hold to record a 10s video with audio on D1, D2, and D3. Mid-recording, drag zoom across a lens switchover (`ZOOM_PRESET`), flip front↔back (`CAMERA_FLIP`), feel countdown ticks at 7s/8s/9s (`RECORDING_ENDING`), and let it stop at 10s (`RECORDING_STOPPED`). **Pass**: All 5 cues are physically felt during active audio capture (Android does not silently mute `USAGE_TOUCH` haptics while `RECORD_AUDIO` is active) and played-back video audio contains no clipping or motor buzz artifacts.
- [ ] `HAP-REC-02` **Foreground-Active & Toggle Suppression**: Toggle **Menu → Haptics** OFF (or background the app mid-burn sequence). **Pass**: Burn haptic sequence halts immediately via `cancelBurnSequence()`; zero cues fire while disabled or backgrounded.

---

## 3. GPU Burn Shaders & Instanced Embers (`:core:fx`)

| ID | Verification Case | Steps | Expected Result | D1 (AGSL) | D2 (AGSL) | D3 (GLES 3.0) |
| --- | --- | --- | --- | :-: | :-: | :-: |
| `FX-01` | **Splash-to-Burn Continuity (Light & Dark)** | Cold-launch app in system Light mode, then switch Android system theme to Dark mode and cold-launch again. | `Theme.Flashpaper.Splash` hands off pixel-for-pixel into `Ivory.jpg` (Light) or `Charcoal.jpg` (Dark) with zero black flash, even though in-app chrome stays forced-dark. | [ ] | [ ] | [ ] |
| `FX-02` | **AGSL Launch Burn (API 33+)** | Cold-launch on D1/D2; observe full `1.26s` reveal. | Smooth 60/120fps animated burn front from bottom to top, charred paper lip, glowing coals, fire lick texture, and **156 velocity-stretched shimmering embers** (`BurnChoreography.EMBER_INSTANCE_COUNT`) with zero stutter. | [ ] | [ ] | N/A |
| `FX-03` | **OpenGL ES 3.0 Launch Burn (API 29–32)** | Cold-launch on D3 (API 29–32). | `FlashpaperGlSurfaceView` / `FlashpaperGlRenderer` compiles `#version 300 es` shaders, renders burn front + 156 hardware-instanced ember billboards cleanly; if GL init fails, falls back to `LaunchBurnCanvasFallback` without hanging past `1.65s` safety deadline. | N/A | N/A | [ ] |
| `FX-04` | **Interaction Handoff (`0.86s`) & Tap-to-Skip** | During launch burn: (a) tap camera button at ~0.9s; (b) on next launch, tap screen immediately at ~0.2s. | (a) Touch passes through to UI by `0.86s` before embers fully finish; (b) tapping early immediately dismisses overlay, cancels haptics, and stops audio cleanly. | [ ] | [ ] | [ ] |
| `FX-05` | **Playback Exit Card Dissolve (`0.52s`)** | Open Playback, tap Back (`onBackPressed`) repeatedly across multiple sessions. | Silent `0.52s` live-view card burn dissolve (`FlashpaperCardDissolve`) uses a fresh randomized `cardSeed` each time (single-pass AGSL `RenderEffect` on API 33+, GLES 3.0 on API 29–32), revealing live Camera underneath with zero flicker or double-trigger. | [ ] | [ ] | [ ] |
| `FX-06` | **Reduce Motion Accessibility** | Enable **Settings → Accessibility → Color and motion → Remove animations** (`ANIMATOR_DURATION_SCALE = 0`), then cold-launch and exit Playback. | Both launch reveal and Playback card dissolve replace fire shader + embers + burn audio/haptics with a clean `180ms` ease-out alpha fade. | [ ] | [ ] | [ ] |

---

## 4. 9-Stem 3D Spatial Burn Audio & Silent-Switch Etiquette (`:core:fx`)

All 9 bundled mono stems (`Strike`, `Fuse`, `Flame`, `FlameLeft`, `FlameRight`, `SparksLeft`, `SparksRight`, `EmbersLeft`, `EmbersRight`, 44.1 kHz 16-bit PCM) + stereo fallback (`FlashBurn.wav`).

- [ ] `AUD-01` **9-Stem 3D Spatial Mix on Headphones**: Put on wired or Bluetooth headphones, set ringer to **Normal**, ensure no music is playing, and cold-launch. **Pass**: Strike ignites front-center, Fuse arcs upward/around, Flame widens left/right, Sparks whip past left then right ears with perceptible ITD & rear head-shadow warmth, and Embers drift behind/above with subtle 6% small-room reverb. Zero crackling, clipping, or main-thread jank.
- [ ] `AUD-02` **Device Speaker Mix**: Repeat `AUD-01` on phone speakers (Normal ringer). **Pass**: Clean stereo burn cue finishes crisply without distorting phone speakers.
- [ ] `AUD-03` **Silent & Vibrate Mode Etiquette**: Switch Android ringer mode to **Vibrate** (`RINGER_MODE_VIBRATE`) and then **Silent** (`RINGER_MODE_SILENT`). Cold-launch each time. **Pass**: Launch burn audio stays **100% silent** (`canPlayRespectingEtiquette()` checks `RINGER_MODE_NORMAL`); burn haptics still play in Vibrate mode.
- [ ] `AUD-04` **Zero Audio-Focus Theft Over Background Music**: Start playing a song in Spotify or YouTube Music, then cold-launch Flashpaper. **Pass**: Background music is **never paused, ducked, or interrupted** (`!audioManager.isMusicActive` skips burn audio without requesting audio focus).
- [ ] `AUD-05` **Camera Microphone Handoff (`60ms` Fade before `0.86s`)**: Cold-launch directly into Camera (signed in) with ringer Normal, then immediately long-press a group tile to record video right as Camera becomes interactive. **Pass**: Burn audio fades linearly over 60ms and releases `AudioTrack` by `0.86s`, invoking `onFinish` to restore the camera mic; the recorded video contains **zero** bleed of the launch burn sound.

---

## 5. CameraX Multi-Lens Zoom, 10s Portrait Video, Mid-Recording Flip & 0.25s Screen Flash (`:core:camera`, `:feature:camera`)

- [ ] `CAM-01` **Optical Preset Discovery (`0.5x` / `1x` / Tele)**: Inspect Camera zoom presets on D1 (Triple lens), D2 (Quad lens), and D3 (Dual/Single lens). **Pass**: Native focal lengths map cleanly to user-facing labels (`0.5x`, `1x`, `2x`, `4x`/`5x` as supported by hardware); camera defaults to `1x` Wide (`defaultZoomFactor`).
- [ ] `CAM-02` **Logarithmic Vertical Hold-and-Slide & Pinch Zoom**: Hold a group tile and slide finger smoothly up (zoom in) and down (zoom out); also pinch-to-zoom on preview. **Pass**: Constant-speed perceptual zoom with zero sudden jumps across physical lens boundaries, smooth 8x/sec ramps on preset tap, and `HapticCue.ZOOM_PRESET` fires exactly when crossing switchover thresholds.
- [ ] `CAM-03` **Fixed Portrait & Front-Camera Mirroring**: Rotate phone 90° landscape while capturing a photo and a video on both Back and Front cameras. **Pass**: Output remains locked to portrait (`ROTATION_0`, 9:16 1080p); front-camera preview and captured output are horizontally mirrored consistently.
- [ ] `CAM-04` **Zero LED Flash & Continuous AF/AE Only**: Capture photos/videos in a dark room and tap across the camera preview. **Pass**: Hardware LED flash/torch **never** fires (`FLASH_MODE_OFF`); tapping preview does **not** lock exposure/focus (`CONTROL_AF_MODE_CONTINUOUS_*`, `CONTROL_AE_MODE_ON` maintained).
- [ ] `CAM-05` **0.25s White Screen Flash (`SCREEN_FLASH_DURATION_MS`)**: Capture a photo on both back and front cameras. **Pass**: Crisp full-preview white overlay snaps to `alpha = 1.0` and eases cleanly to `0.0` over `250ms` in sync with `HapticCue.SHUTTER`.
- [ ] `CAM-06` **10-Second Video Cap & `RecordingMeterBar`**: Hold a group tile for >10 seconds. **Pass**: Top `RecordingMeterBar` fills smoothly 0%→100%; countdown warning haptic ticks at 7s, 8s, 9s; recording stops automatically at `10,000ms` (`reachedDurationCap = true`); output is 1080p 9:16 ~5 Mbps MP4 with synced audio.
- [ ] `CAM-07` **Persistent Mid-Recording Camera Flip (`asPersistentRecording()`)**: Start holding to record video on Back camera, double-tap preview at ~3s to flip to Front camera, continue recording to ~7s, flip back at ~8s, release. **Pass**: Recording produces a **single continuous MP4 file** with seamless audio, zero crash/drop, `HapticCue.CAMERA_FLIP` fires on each flip, and `RecordedTimelineSegment` tracks flip gaps cleanly for Music Sync alignment.
- [ ] `CAM-08` **3-Second Cancel Send Window**: Capture a photo or video to a group; verify the 3-second (`CANCEL_SEND_DURATION_MS`) Cancel toast/pill appears. Tap **Cancel** before 3s expires, then test letting 3s elapse. **Pass**: Cancelling aborts upload completely with `HapticCue.CANCEL` and peer receives nothing; letting 3s elapse encrypts and uploads normally.

---

## 6. `CaptureFlight` 300ms Parabolic Flight (`:feature:camera`)

- [ ] `FLT-01` **Full Parabolic Flight Curve (`300ms`)**: Tap a group tile in top row and another in bottom row (and page 2) to trigger `CaptureFlightOverlay`. **Pass**: Captured thumbnail (with text/ink watermark baked in) lifts `-10dp` (`0..66ms`), tilts slightly and arcs cleanly (`66..228ms`) into the exact tapped group tile bounds (`228..279ms`), flashes the target tile white (`alpha = 0.24`), and fades out (`264..300ms`) with zero frame drops.
- [ ] `FLT-02` **Reduce Motion / Null-Thumbnail Fallback (`180ms`)**: Enable Remove Animations (`ANIMATOR_DURATION_SCALE = 0`) and capture a tap. **Pass**: No flying card animates; exact landing group tile flashes white (`alpha = 0.32 -> 0.0`) over `180ms`.

---

## 7. Ink Drawing Canvas (`DrawingCanvasView`) & 44sp / 36sp Text Overlay (`:core:editor`)

- [ ] `EDT-01` **All 4 Drawing Brushes & Offscreen Eraser**: Open **Draw** tool (orange `#FF9500`). Draw overlapping strokes with **Pen** (`0.80` alpha), **Marker** (`0.92` alpha), and **Highlighter** (`0.38` alpha), vary stroke width, then erase across them with **Eraser**. **Pass**: Eraser cuts cleanly back to live camera preview transparency (never leaves black/dark streaks thanks to offscreen `CompositingStrategy`), Undo/Redo step accurately, and trash clears all edits.
- [ ] `EDT-02` **10 Vivid Light-Mode Swatches**: Select every swatch in the 2×5 palette (`White`, `Red`, `Orange`, `Yellow`, `Green`, `Black`, `Cyan`, `Blue`, `Purple`, `Pink`) with Android system Dark Mode active. **Pass**: Colors never invert or shift in dark mode; `DrawingCanvasView` never steals focus or opens the keyboard.
- [ ] `EDT-03` **44sp Main Camera Text Overlay & Gestures**: Tap **Text** (pink `#FF2EA3`), type multi-line caption, verify `44sp` ExtraBold white typography with `3dp` 85% black shadow, long-press text to confirm floating Copy/Paste toolbar is suppressed (`SuppressingTextToolbar`). Close keyboard, then simultaneously **drag**, **pinch-scale**, and **two-finger rotate** the caption. **Pass**: Smooth gesture transforms, passes touches through to camera when inactive, and keyboard never pops back unexpectedly on app resume.
- [ ] `EDT-04` **36sp / 4-Line Messages Companion Text Override**: Repeat text entry inside `FlashMessagesActivity`. **Pass**: Uses `36sp` ExtraBold capped at 4 lines, docked cleanly above IME without clipping.
- [ ] `EDT-05` **Per-Group Edit Lock & Crop-Matched Export**: Toggle **Lock** (purple `#BF5AF2`), send a tap to Group A, switch to Group B, then return to Group A. **Pass**: Retained drawing + text stay locked in memory for Group A; final delivered photo and video match the exact live camera crop and watermark pixel alignment.

---

## 8. Sensors & Context: Activity Recognition + Fused Location + Google Weather (~11 km) (`:core:sensors`)

- [ ] `SNS-01` **Default-Off & Per-Account Isolation**: Sign in fresh (or switch accounts) and inspect camera sensor icons. **Pass**: Motion (yellow), Weather (green), and Location (mint) are OFF for every group even after granting OS permissions in onboarding.
- [ ] `SNS-02` **Pre-OS Consent Dialog & Global Pause**: Tap Weather or Location on camera before consenting. **Pass**: Explicit consent dialog (**Share Weather** / **Share Location**) appears before OS permission prompt. Toggling global pause OFF in **Menu → Sensors** suspends sensor attachment across all groups without erasing per-group selections when re-enabled.
- [ ] `SNS-03` **Activity Recognition (`MotionSensor`)**: Enable Motion for a test group; capture while stationary, walking, and riding in a vehicle/cycling. **Pass**: Activity resolves using priority `AUTOMOTIVE > CYCLING > RUNNING > WALKING > STATIONARY`, holds a high-confidence reading across brief (<3s) dips, omits uncertain readings, and delivers only the single wire label (`walking`, `cycling`, etc.) inside E2EE media.
- [ ] `SNS-04` **Fused Location (`LocationSensor`) & Coarse-Only Weather**: Test with **Approximate Location only** (Android 12+ Precise toggle OFF) and Weather ON, Location OFF. **Pass**: `WeatherGridCell` (`v1/<row>/<col>`, ≤ 12 UTF-8 bytes) still populates from valid fixes ≤ 15 min old; **no GPS pin or street address** appears on the recipient's map.
- [ ] `SNS-05` **Google Weather Hourly Lookup & Attribution**: Enable Weather + Location, send a tap, open on peer device D4 (both online and Airplane Mode). **Pass**: Online playback footer renders e.g. *"Walking in San Francisco"* above weather icon/temp, distance, and relative time; Airplane Mode omits weather gracefully without errors. Open **Menu → Sensors → Weather Data Sources** and verify Google Weather attribution opens `https://developers.google.com/maps/documentation/weather`.

---

## 9. Music Sync: YouTube Music MediaSession + Spotify App Remote / PKCE / oEmbed (`:core:music`)

- [ ] `MUS-01` **YouTube Music Live MediaSession (`NotificationListenerService`)**: Start playing a song in YouTube Music. Open **Music** tool (red `#FF3B30`) → grant Notification Access for *Flashpaper Music Sync* when prompted. **Pass**: Current track title, artist, album art, and live extrapolated timeline populate immediately; **5s rewind**, **scrubber**, and **Play/Pause** control YouTube Music smoothly; tapping artwork deep-links into YouTube Music.
- [ ] `MUS-02` **YouTube Music Pasted Link (oEmbed)**: Deny Notification Access (or pause YouTube Music), tap **… → Paste Song Link** with a `music.youtube.com/watch?v=...` URL. **Pass**: Track title, channel/artist, and thumbnail resolve via public YouTube oEmbed without OAuth.
- [ ] `MUS-03` **Spotify PKCE + App Remote (Spotify Installed)**: In **Menu → Music**, select **Spotify** → **Connect Spotify**. Complete OAuth via Chrome Custom Tabs returning to `com.joeblau.flashpaper.spotify://callback`. **Pass**: Shows **Connected**, refresh token is encrypted in Keystore (`KeystoreSpotifyTokenStore`), local playback syncs via `SpotifyAppRemoteBridge` (with Web API fallback when local session inactive), and **Disconnect** purges token immediately.
- [ ] `MUS-04` **Spotify Browser-Only PKCE & Unauthenticated oEmbed (Spotify Not Installed)**: On a device without Spotify installed, test **Connect Spotify** (browser PKCE sign-in) and separately paste a `https://open.spotify.com/track/...` link without signing in. **Pass**: Browser PKCE completes cleanly via `com.joeblau.flashpaper.spotify://callback`; unauthenticated oEmbed resolves song title & artwork.
- [ ] `MUS-05` **Recording Audio Etiquette & Photo Music Stripping**: (a) Start a Spotify/YT Music preview inside Music Sync, close keyboard → music keeps playing; record & stop a video → Flashpaper pauses **only** the preview it started; unrelated background music continues undisturbed. (b) Send a **video** with Music Sync ON → recipient sees song card & deep-link, audio is ambient mic (never copied stream). (c) Send a **photo** with Music Sync ON → photo omits music metadata (and exporting legacy photos runs lossless `stripLegacyPhotoMusic`).

---

## 10. Playback 3D Card Stack, Gapless Video Looper & Google Maps (`:feature:playback`)

- [ ] `PLY-01` **3D Card Stack Physics**: Receive 3+ taps (mix of photos and videos). Drag a card slowly in all directions, release before threshold (settles smoothly), then drag past threshold (`CARD_THRESHOLD`) and flick away (`CARD_DISMISSED`). **Pass**: 3D perspective tilt, depth stack scaling, zero frame hitching, and dismissed inbox tap is unlinked from `filesDir/inbox/<uid>/`.
- [ ] `PLY-02` **Gapless Video Looper (`PlayerLooperView`)**: View a 10s portrait video across 3+ full loops; tap video to pause/resume. **Pass**: First-frame poster displays immediately (no black flash), loop seam is gapless with synced audio, and tap pauses/resumes cleanly.
- [ ] `PLY-03` **Google Maps 15-Level Zoom Ladder**: Open a tap containing sender GPS location; tap the glass footer/map toggle. Step through all **15 discrete zoom levels** (`+` / `-`) from `step 0` (*Closest*, `20.0f`) through default `step 4` (*Street*, `15.2f`) out to `step 14` (*World*, `3.0f`). **Pass**: `+` disables at step 0, `-` disables at step 14; advancing to the next card resets zoom back to *Street* (`step 4`).
- [ ] `PLY-04` **Street / Satellite Layer & 2D / 3D Glass Tilt Slider (`0°..67.5°`)**: Toggle Satellite layer, tap **3D** to expand the vertical glass tilt slider, drag smoothly between `0°` and `67.5°` (talkback announces degree value), and swipe to the next card. **Pass**: Pitch updates live with smooth 3D buildings where available; Satellite preference persists across cards in session; 3D tilt disables automatically at step 0 / step 14 or in Both-Locations framing.
- [ ] `PLY-05` **Sender vs Both-Locations Framing**: Tap the framing toggle (`SENDER_ONLY` ↔ `BOTH_LOCATIONS`). **Pass**: Both sender photo pin and viewer pin fit in viewport bounds with connecting line; zoom buttons and 3D tilt disable cleanly while framing both.
- [ ] `PLY-06` **Privacy Mosaic Fallback (`PrivacyMosaicView`)**: Open (a) a tap sent with Location OFF, and (b) a tap with Location ON while offline / Maps tiles unavailable. **Pass**: Renders the procedural `24×18` `PrivacyMosaicView` smoothly without exposing a fake pin or crashing.
- [ ] `PLY-07` **Scoped MediaStore Export Resilience**: Tap **Save / Export** on a 10s video and immediately flick the card away mid-export. **Pass**: Export succeeds via `IS_PENDING = 1 -> 0` into `Movies/Flashpaper` (photos into `Pictures/Flashpaper`) with **zero storage permission prompt**, because `MediaStoreExporter` snapshots a hard link before inbox unlink.

---

## 11. Proximity Pairing: Nearby Connections + UWB + NFC HCE + QR (`:core:pairing`, `:feature:groups`)

| ID | Transport Path | Devices | Steps | Expected Result | Pass |
| --- | --- | --- | --- | --- | :-: |
| `PR-01` | **Nearby + UWB Physical Tap** | D1 (Host: Share Group) + D2 (Joiner: Join Group) | Open **Tap to Pair** on both phones; slowly bring top/back antennas together from ~1m → 0.65m → 0.45m → 0.15m → touch (≤ 0.13m). | Nearby Connections (`com.joeblau.flashpaper.pair`, UKEY2) connects automatically; UWB ranging animates outer bloom at `0.65m`, steps haptics at `0.45` and `0.78` closeness (`PAIRING_PROXIMITY_PULSE`), triggers instant tap at `≤ 0.13m` (or 2 consecutive readings `≤ 0.18m` within 1200ms), exchanges invite URL, joins group, and triggers post-join PKI/groups/inbox sync with `HapticCue.SUCCESS`. Moving back past `0.35m` re-arms hysteresis. | [ ] |
| `PR-02` | **Non-UWB NFC HCE Tap** | D3 (Non-UWB Host) + D1/D2 (NFC Reader) | Open Tap-to-Pair Share on D3 and Join on D1; hold NFC antennas back-to-back. | `FlashpaperNfcHceService` selects AID `F0464C4153485041504552` (`90 00`), streams `NfcInvitePayload` JSON via `READ BINARY`, validates `https://flashpaper.app/invite/...`, and joins group automatically. Leaving the Share screen causes HCE to reply `69 85` (refuses stale reads). | [ ] |
| `PR-03` | **Manual Nearby Invite Fallback** | D3 (Non-UWB Host) + D1 (Joiner) | With NFC off on D3, connect via Nearby Connections and tap **Send Invite Now** on Host. | Invite URL transmits over encrypted Nearby payload without requiring UWB tap. | [ ] |
| `PR-04` | **ZXing QR Code Fallback** | D1 (Host) + D3 (Joiner) | Display group QR code on Host; scan using Joiner camera QR scanner. | Valid `https://flashpaper.app/invite/<token>` link decodes and completes group join; malformed/foreign URLs are rejected safely. | [ ] |
| `PR-05` | Device pairing | Android and iPhone | On Android choose **iPhone**. On iPhone choose **Android**. Check the same verification code appears and confirm on both. | Both show paired. Repeat to verify recognition. Neither phone joins a cloud group. |
| `PR-06` | Cancel verification | Android and iPhone | Close either screen before confirming. | Neither device records a new paired key. Returning to the tab allows another attempt. |
| `PR-07` | Permission denial | Android 12 and 16 | Deny discovery and return from Settings after granting access. | No radio discovery begins without access. Android group QR remains available. Search starts on return. |

---

## 12. Saved Taps Gallery & Edit Mode (`#77`) (`:feature:saved`)

- [ ] `SAV-01` **O(1) Hard-Link Survival & `.nomedia` Isolation**: Heart a photo and a 10s video in Playback, then flick both away (unlinking inbox files). Inspect `Android/Gallery` / Google Photos and open **Menu → Saved Taps**. **Pass**: Both taps remain intact in Saved Taps (`noBackupFilesDir/SavedTaps/<sha256(uid)>/`), take zero duplicated storage blocks on same FS, and do **not** leak into Google Photos until explicitly exported.
- [ ] `SAV-02` **Segmented `Videos | Photos` Visibility Rules**: Test with (a) only videos, (b) both videos and photos, and (c) entering **Edit** mode while both exist. **Pass**: Segmented `Videos | Photos` toggle appears **only** when both tabs are non-empty AND outside Edit mode (keeping selection strictly scoped to one tab).
- [ ] `SAV-03` **Edit Mode Selection & Toolbar (`#77`)**: Tap **Edit** on Videos tab (with ≥ 3 saved videos). **Pass**: Header switches to **"Select Videos"** (or **"Select Photos"** on Photos tab); tapping cards toggles checkmarks and updates header to **`N Selected`**; bottom toolbar toggles **Select All** ↔ **Deselect All** accurately; long-press context menu is disabled while in Edit mode.
- [ ] `SAV-04` **Batch & Context-Menu Delete Confirmation**: Tap Delete with 1 item selected, then with multiple items selected; also test single-item long-press delete outside Edit mode. **Pass**: Alert displays exact copy (**"Delete Saved Tap?"** / **"Delete N Saved Taps?"** + *"Only saved copies in Flashpaper on this device will be deleted. Anything in Photos stays there."*). Confirming deletes only Flashpaper copies; any copy previously exported to `Pictures/Flashpaper` or `Movies/Flashpaper` remains untouched.
- [ ] `SAV-05` **Saved Tap Pager & Export**: Tap any card outside Edit mode to open `SavedTapPagerScreen`, swipe between items, verify weather/location footer reloads cleanly from embedded EXIF/QuickTime metadata, and export to MediaStore. **Pass**: Smooth paging, metadata parity, and successful MediaStore export.

---

## 13. Auth, E2EE Cloud Sync, Notifications & Google Play Billing (`:feature:auth`, `:core:cloud`, `:feature:menu`)

- [ ] `CLD-01` **Credential Manager Sign-In & Onboarding Flow**: Install fresh on D1; step through `GOOGLE_ACCOUNT → CAMERA → MICROPHONE → NOTIFICATIONS → LOCATION → MOTION → WEATHER` (observing parallax `OnboardingPhotoStack`), complete `ProfileSetupSheet` (pick high-res avatar → verify compressed ≤ `256×256` & ≤ `32 KiB`). **Pass**: `LoggedInBootstrapCoordinator` finishes PKI → Groups → Inbox → Auto-Flush cleanly.
- [ ] `CLD-02` **Google Play Billing 7.x Direct On-Device Purchase & Restore**: Using a Play License Tester account, open `SubscriptionPaywallScreen`, purchase `com.joeblau.flashpaper.subscription.annual` (and test `monthly`), verify on-device Google Play `BillingClient` acknowledges the purchase and unlocks entitlement immediately (zero billing API server, matching StoreKit 2). Reinstall app and tap **Restore Purchases**. **Pass**: Entitlement unlocks immediately and restores cleanly across reinstalls.
- [ ] `CLD-03` **Shared `VideoEnvelope` v1 Delivery & Client Collective Cleanup**: Create a 3-member writable group (D1, D2, D4). Send a 10s video from D1. **Pass**: Single ciphertext uploaded directly to Cloud Storage (`groups/{groupId}/videoEnvelopes/{envelopeId}.bin`) + Firestore manifest; after D2 downloads and writes its receipt to `groups/{groupId}/videoReceipts/{receiptId}`, envelope remains for D4; once D4 downloads and writes its receipt, client-side collective cleanup deletes the Firestore envelope, its receipts, and the Cloud Storage blob (matching Apple's `CKContainer+Messages.swift`).
- [ ] `CLD-04` **FCM Silent Push (Firestore Trigger), Channels & Offline Alert**: Background D2 and send a photo + video from D1. **Pass**: The Firestore `onDocumentCreated` Cloud Function (`google/cloud/functions/src/index.ts`) sends a silent FCM push to `users/{uid}/devices/{sha256(token)}`; `InboxRefreshCoordinator` coalesces the sync and posts localized notifications (`Photo from <Name>` / `Video from <Name>` / `<N> New Taps`) on channel `flashpaper_taps`; tapping notification opens Playback directly. Enable Airplane Mode while attempting send → 2-second delayed *"No Connectivity"* alert fires on `flashpaper_sync`.
- [ ] `CLD-05` **Manual Flush, 6-Hour Auto-Flush & `RESET KEYS`**: Trigger **Menu → Flush Undownloaded** with both pending photos and an undownloaded `VideoEnvelope` v1. **Pass**: Non-video photos within window are flushed; `VideoEnvelope`, `VideoReceipt`, and legacy `movie-*` records remain intact. Navigate to **Menu → Reset Keys**, verify submit button stays disabled until exact `"RESET KEYS"` is typed, then confirm key rotation succeeds.
- [ ] `CLD-06` **Group Delete Confirmation & Contact Search**: In `GroupEditorScreen`, verify delete requires exact `"CONFIRM"`. In `ContactSearchScreen`, grant/deny `READ_CONTACTS` and verify local filtering + Sharesheet invite works without uploading contacts.

---

## 14. Google Messages Companion (`ACTION_GET_CONTENT`) & Flash-Back App Links (`:feature:messages`)

- [ ] `MSG-01` **Zero-Auth Google Messages Attachment Picker (`ACTION_GET_CONTENT`)**: Sign **OUT** of Flashpaper completely. Open **Google Messages** (RCS conversation) → tap **`+` → Attachment / Files / Flashpaper** (`ACTION_GET_CONTENT` for `image/*` / `video/*`). **Pass**: `FlashMessagesActivity` opens immediately with zero sign-in prompt; camera initializes within 3s (recovery banner if stalled).
- [ ] `MSG-02` **Compact vs Expanded Capture, Editing & Opposite-Edge Song Placement**: Toggle compact circular shutter ↔ expanded 34dp card; test 250ms tap photo & hold 10s video with vertical slide zoom; add drawing + 36sp caption + zero-auth `FlashMusicPanel` song. **Pass**: Song overlay renders **top-center** on photos and **bottom-center** on videos; edited export matches live crop; video preserves mic audio.
- [ ] `MSG-03` **FileProvider Handoff & Strict Metadata Stripping**: Confirm capture returns to Google Messages draft as a single attachment via `FlashMessagesFileProvider` (`${applicationId}.messages.fileprovider`, `FLAG_GRANT_READ_URI_PERMISSION`). Inspect sent photo/video metadata on recipient device. **Pass**: Contains **zero** GPS coordinates, **zero** weather grid cell, and **zero** motion activity tag; draft lives under `cacheDir/FlashpaperDrafts/<UUID>/`.
- [ ] `MSG-04` **Incoming App Links & Cross-Platform Apple Link → Flash-Back Flow**: Send and tap all 3 link formats inside Google Messages:
  1. `https://flashpaper.app/flash/v1/<uuid>` (Verified Android App Link)
  2. `flashpaper://flash?v=1&id=<uuid>` (Custom scheme fallback)
  3. `https://flashpaper.joeblau.com/#flash/1/<UUID>` (Cross-platform iOS Flashpaper link)
  **Pass**: Each opens `FlashViewerScreen` directly in forced-dark aspect-fit mode with expiry hint pill; videos start **paused**, respect the 10s cap, seek to `0` on end, and pause immediately on app background; tapping **Flash back** opens the capture composer for an immediate reply.

---

## 15. Release Candidate Hardware Sign-Off

| Field | Value |
| --- | --- |
| **Git Tag / Build** | `android-build-___` (`versionName`: `___`, `versionCode`: `___`) |
| **Artifact Path** | `.build/play/flashpaper-___-___.aab` |
| **D1 Device & Build** | |
| **D2 Device & Build** | |
| **D3 Device & Build** | |
| **Play Data Safety & Manifest Audit** | `[ ]` Verified against [PLAY_DATA_SAFETY.md](PLAY_DATA_SAFETY.md) |
| **QA Engineer & Date** | |
| **Release Decision** | `[ ] APPROVED FOR PLAY CONSOLE ROLLOUT` / `[ ] BLOCKED (issues linked below)` |
