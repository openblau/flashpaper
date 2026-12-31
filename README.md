# Flashpaper

## Build the Apple app

Open [apple/Flashpaper.xcodeproj](apple/Flashpaper.xcodeproj) and select the **Flashpaper** scheme. The app, Messages extension, tests, and Swift tool configuration live together in `apple/`. The deployment target is iOS 26. The [onboarding photo credits](apple/OnboardingPhotos.md) are alongside the project.

From the repository root, build for the simulator with this command.

```sh
xcodebuild build -project apple/Flashpaper.xcodeproj -scheme Flashpaper \
  -configuration Debug -destination 'generic/platform=iOS Simulator'
```

To run tests, choose a simulator from `xcrun simctl list devices available` and set `SIMULATOR_UDID` to its identifier.

```sh
xcodebuild test -project apple/Flashpaper.xcodeproj -scheme Flashpaper \
  -destination "platform=iOS Simulator,id=$SIMULATOR_UDID"
```

After editing `apple/Flashpaper/Resources/Localizable.strings`, run `(cd apple && swiftgen config lint && swiftgen config run)`. Lint resolves the template from the working directory. The template preserves the `nonisolated` declarations used by CloudKit and Keychain.

## Notifications between paired phones

Use **Share Group** and **Join Group** in **My Groups → Tap to Pair**. Verify that the codes match on both phones before confirming. Once you’ve joined, open that group in **My Groups** and choose **Send Group Tap**. A successful request does not confirm delivery or viewing.

## Joining groups across iPhone and Android

Flashpaper uses a zero-media-relay architecture where users store encrypted photos and videos in their own personal cloud storage and recipients pull directly from the sender's storage:

- **iPhone ↔ iPhone**: Native Apple CloudKit (`CKShare`) in **My Groups → Share via iCloud** or **Edit Group → Invite iPhone (iCloud)**. No Google account is required.
- **Android & Mixed iPhone ↔ Android**: Open a group you own in **My Groups** or tap its pencil and choose **Invite Link** / **Invite Android**. Each single-use link works once on iPhone or Android and expires after 24 hours. iPhone users do not need a Google account.

The recipient opens the link on their phone, taps **Open in Flashpaper** if shown, checks the group name and taps **Join Group**. They are a member at once: they can send to everyone in the group and get everyone’s flashes, even while the owner’s phone is off. The phones find each other through a [group room](google/docs/group-rooms.md). If a phone still has an older app, the owner’s phone confirms the join and forwards flashes to and from that phone.

In **My Groups**, open a group you own and choose nearby sharing. The other person opens **Tap to Pair → Join Group**. Compare codes, then choose **Codes Match** on both phones. The recipient can join immediately or tap **Join** on the invitation in **My Groups**. To invite a phone you’ve already paired, open the group and choose **Invite a Paired Phone**. Invitations expire after 24 hours. Open Flashpaper on both phones and use **Retry** if confirmation stalls.

Repeat for each phone or group. Joining keeps all existing memberships. An owner can use the menu next to a paired member or pending invitation to remove that person or cancel the invitation. Members can open the group and choose **Leave Group**. These changes only affect that group. For iCloud participants on iPhone, use **Share via iCloud** / **Manage iCloud Members** in the group. A group tap goes straight to every phone in the group, and through the owner’s phone to phones with an older app. Each recipient gets a separate encrypted packet.

Once confirmed, the group appears in the camera grid. Tap for a photo or hold for a video. In paired groups, iPhone stores encrypted assets in the sender’s private iCloud database and shares each file through a read-only CKShare. Apple may reveal the sender’s name and email to anyone with that share link. Android sends encrypted assets through Google Drive. Anyone with the storage link can download ciphertext. The app sends the key inside an encrypted peer message. Files are limited to 64 MiB. The sender attempts deletion after all receipts arrive or when it next checks for expired files after 24 hours. See [paired group setup and verification](google/docs/paired-notifications.md).

## Flashpaper in Messages

Open an iMessage conversation and tap **+ → Flashpaper**. Flashpaper asks Messages to expand the camera automatically. Use the top-right arrows to collapse or expand it during that session.

The expanded camera keeps the full drawing surface above the controls. Tap **Text**, **Music**, or **Draw**. Switch tools above the keyboard, then tap **Done** to bring back the capture card. Tap the trash button to clear the edits. Music Sync applies only to videos. Edited flashes match the camera crop. Videos include microphone audio when available.

Tap anywhere on the bottom card for a photo or hold to record up to ten seconds of video with sound. The compact camera has a circular shutter. In either size, slide up to zoom in or down to zoom out while holding the shutter. Release to finish. Flashpaper puts the capture straight into the message field and closes the camera.

Tap the Messages send arrow to send the flash, or remove it from the draft to start over. Tap a received flash to open it, play a video, or choose **Flash back** to reply.

The extension shares the capture through Messages. It requires no Flashpaper sign-in and does not post a copy to a Flashpaper group. The link in the message contains only a format version and a random identifier. Flashpaper requests [Messages expiration](https://developer.apple.com/documentation/messages/msmessage/shouldexpire). Participants can keep the message.

The Flashpaper scheme embeds `com.joeblau.flashpaper.MessagesExtension` in the app. Both targets use the same signing team and version. The simulator tests use synthetic captures and a test conversation. On an iPhone, check that tapping the shutter and releasing a recording each create a single unsent draft. Check that the video plays with sound and that a received flash opens in the viewer.

If the drawer stays blank after a local reinstall, save any draft, close Messages from the app switcher, then reopen the conversation and tap **+ → Flashpaper**. Messages can keep the old extension path after the app moves. A device log showing `PlugInKit Code=4` with a missing `FlashpaperMessages.appex` path means the launch failed before Flashpaper could show its controls.

## Shared iPhone and Android beta builds

Both releases use one Git tag and one commit. With the current marketing version, `build-20` produces **1.0.0 (20)** on iPhone, its Messages extension and Android. Keep counting across version changes. Change the app version only when the owner requests a major, minor or patch release.

Run `git fetch --tags origin` then `./scripts/mobile-build.sh next-tag`. Check both stores before reserving the number. Pushing a new `build-N` tag starts the [mobile beta workflow](.github/workflows/mobile-beta.yml). Each platform deploys independently in parallel as soon as its own checks pass: iPhone uploads to TestFlight and Android saves a Google Play open-testing draft. See the [beta checklist](docs/mobile-beta.md) for configuration, retries and rollout.

## Camera controls by group

Open **Menu → My Groups** and drag the handle on a row to move a group within or between camera pages. Each page holds eight groups. Flashpaper remembers the order for your account on this device and appends new groups at the end. Tap the pencil to edit a group you own or the info button to manage a group you joined.

Tap **Sensors** at the bottom left of the camera. Each group shows three icons. Yellow means motion activity is on, green means local weather is on, and mint means map location is on. Gray icons are off. Tap a group to change its three switches, then go back to review the list. Changes are saved immediately for this account on this device. Tapping a group tile below the camera still captures and sends a flash.

The bottom-right row shows **Draw**, **Music**, and **Text** from left to right. Captions and drawings clear after each send.

The camera takes a snapshot of the destination’s settings when it captures a photo or starts a video. Only the selected activity label travels with the encrypted media, without motion history or confidence scores. The viewer can show **Cycling in San Francisco** above distance and time, or just **Cycling** when the sender leaves location off. An uncertain reading is omitted. These controls apply to Flashpaper groups. The Messages extension sends no activity or location tag.

### Weather at capture

Choose **Set Up Weather → Share Weather** during onboarding, or turn on **Local Weather** in **Menu → Sensors** and confirm **Share Weather**. Flashpaper asks before sharing your approximate area even if iOS already allows location access. In the camera’s **Sensors** sheet, choose a group and switch **Local Weather** on or off. The cloud and sun icon turns green for groups that receive weather. **Menu → Sensors** can pause map location, motion or weather for every group without clearing the group choices. Weather requires iOS location access even when map sharing is off.

When weather is on, Flashpaper sends the approximate area (a grid cell about 11 km across) in photo EXIF and QuickTime metadata. The area can be recovered from a saved file. Only the separate map control includes a GPS pin and address. A group with weather enabled gets no weather tag if the camera lacks a recent location. The Messages extension never adds this tag.

The viewer asks WeatherKit for the hour containing the capture time. Saved files contain the lookup area and time so they can be reopened without archiving Apple's weather data. Weather needs a network connection and coverage for that hour. The footer shows activity and place above the weather, distance and time. Missing details drop out. If only the time is available, it appears on its own. Open **Menu → Apple Weather → Data Sources** to see Apple's weather credits inside Flashpaper.

For device builds, enable WeatherKit in both [App Services and Capabilities](https://developer.apple.com/help/account/services/weatherkit) for the main app ID. See [Apple's attribution requirements](https://developer.apple.com/weatherkit/) and [Attachment 8 of the program agreement](https://developer.apple.com/support/terms/apple-developer-program-license-agreement/).

## Group video delivery

A writable group uses one encrypted video when every recipient can post a receipt and advertises version 1 of the envelope format. The sender takes a snapshot of accepted members, excludes itself, and requires one usable public key per recipient. Photos, groups with restricted write access, and groups with older clients use individually encrypted messages.

The video record includes a signed manifest with the ciphertext digest and a separately wrapped content key for each member. Each packet also contains a random receipt ID. Only its hash appears in the manifest. The video record name commits to the entire manifest, so a shorter recipient list cannot authorize cleanup of the original record.

A recipient posts its receipt after authenticating the movie and writing it atomically to the local inbox. Receipt retries reuse the original ID. CloudKit and the Firestore receipt lifecycle remove the shared video only after every expected receipt is present. CloudKit receipts reference the video with `deleteSelf`; Firestore cleanup deletes the parent before its receipts across batch boundaries. Delivery is per account, independent of viewing, hearting, or exporting to Photos. An offline or unreachable account can keep a video pending indefinitely. Resetting keys or leaving the share before downloading can prevent a member from completing delivery.

### CloudKit rollout

The following fields belong to the `iCloud.com.joeblau.flashpaper` container. Inbox scans use zone changes and require no new query indexes.

| Record | Fields | Database |
| --- | --- | --- |
| `PublicKey` | `videoEnvelopeVersion` (Int64) | Public |
| `VideoEnvelope` | `videoManifest` (Bytes), `manifestSignature` (Bytes), `ciphertext` (Asset) | Group zone, parented to the group |
| `VideoReceipt` | `videoReference` (Reference) | Same zone, parented to the envelope |
| `Group` | `room` (Encrypted Bytes) | Group zone. iCloud members use it to reach the group’s [Android and link members](google/docs/group-rooms.md) without the owner’s phone |

Before TestFlight distribution, verify these fields in development and [deploy the schema to production](https://developer.apple.com/documentation/cloudkit/deploying-an-icloud-container-s-schema). Updated apps advertise support during key synchronization.

The default tests use local synthetic data. To run `VideoCloudTests`, add `FLASHPAPER_CLOUDKIT_TESTS` to the test target's active compilation conditions on a development build with iCloud. The test uses two synthetic recipient keys in a temporary private zone and removes that zone afterward.

To check **Continue with iCloud** on a signed development device, enable `FLASHPAPER_SIGN_IN_TESTS` for the test target. The test signs in with the device’s iCloud account, creates its Flashpaper development profile if needed, and reads the profile back from CloudKit.

## Music providers

To include music in a video while wearing headphones, choose **Music → … → Add Audio File** on iPhone or Android. Pick an unprotected file you have permission to share. Drag the slider to the start time and tap Play to preview it. Tap **Done** and record. Flashpaper mixes that section with the microphone in the next video, so the recipient can hear it without a music subscription. Selecting a file replaces any song link. Reopen Music to remove it before recording.

On iPhone, Music Sync can also mix an unprotected track from the Music library when iOS provides an exportable audio asset. Subscription tracks, Spotify and YouTube Music share song details or a link. The microphone can pick up music playing over a speaker, but it cannot hear the audio going to headphones.

Choose **Menu → Music** to select Automatic, Apple Music, or Spotify. Automatic keeps an existing selection, prefers active Apple Music playback, then tries the connected Spotify account. When other audio is playing and Spotify is installed, Flashpaper can offer to connect. Only Spotify can identify the song.

Tap **Connect Spotify** on the song card or in Music settings. With Spotify installed, Flashpaper uses [Spotify’s iOS SDK](https://developer.spotify.com/business/documentation/ios) to request permission from the account in the Spotify app. The music panel subscribes to the local player while visible. If that player is unavailable, it checks the connected account through the Web API. Without the Spotify app, sign in through the browser. The music card and Music settings show **Connected** while authorization is saved, even with no active player. Use **Disconnect** in Music settings to remove the local token.

Open **Music Sync**, turn on the switch, and use the scrubber or five-second rewind button to choose a position. To change the song, select it in your music app. Spotify also offers **Refresh Now Playing** while connected.

Hold a group tile to record. On iPhone, Music Sync resumes Apple Music at the current position, even when the track only supports sharing song details. Releasing the tile pauses it. Video-only mode leaves the Apple Music player alone. On Android, Flashpaper resumes the selected paused YouTube Music track if the same session is available. It leaves unrelated playback alone.

Start a Spotify preview with Play. Closing the keyboard leaves it running. When recording ends, Flashpaper requests a pause for the same Spotify preview you started or adjusted. Music Sync attaches a link, title and available artist credits to the video. Tap the artwork to open the track in Spotify. Photos omit music.

The project uses the public `SPOTIFY_CLIENT_ID` build setting and `com.joeblau.flashpaper.spotify://callback`. The app uses authorization code with PKCE, stores the refresh token in Keychain, and requests `user-read-playback-state` and `user-modify-playback-state`. The native connection also requests `app-remote-control`. Keep client secrets out of the app.

For live playback testing, check [Spotify’s access tiers](https://developer.spotify.com/documentation/web-api/concepts/access-tiers). Personal access requires Premium for the app owner and allows up to five additional accounts in User Management. Product distribution of the Web API integration requires Business access.
