# Flashpaper

## TestFlight build numbers

Keep the app version (`MARKETING_VERSION`) unchanged until the owner explicitly requests a major, minor, or patch release. For each TestFlight build, increment only the number in the Git tag. The tag `build-19` produces **1.0.0 (19)** and `build-20` produces **1.0.0 (20)** while the app version is 1.0.0. Keep counting across version changes.

Run `git fetch --tags origin` and then `./scripts/testflight.sh next-tag` to see the next number. This reads local tags and the project’s starting build number (18). Reserve a fresh number for each upload and check TestFlight if anyone has uploaded outside this process.

Run `./scripts/testflight.sh archive build-19` with the chosen tag to archive the current checkout. The script sets `CURRENT_PROJECT_VERSION` for that archive, verifies both numbers in the built app, and writes to `.build/testflight/`. It leaves Git tags, the Xcode project, and App Store Connect untouched.

For CI, check out the tagged commit and pass the tag name to the archive command. Disable **Manage version and build number** (`manageAppVersionAndBuildNumber = false`) during export so Xcode preserves the tag number.

## Group video delivery

A writable group uses one encrypted video when every recipient advertises version 1 of the envelope format. The sender takes a snapshot of accepted members, excludes itself, and requires one usable public key per recipient. Photos, read-only groups, and groups with older clients use individually encrypted messages.

The video record includes a signed manifest with the ciphertext digest and a separately wrapped content key for each member. Each packet also contains a random receipt ID. Only its hash appears in the manifest. The video record name commits to the entire manifest, so a shorter recipient list cannot authorize cleanup of the original record.

A recipient posts its receipt after authenticating the movie and writing it atomically to the local inbox. Receipt retries reuse the original ID. A subsequent inbox sync removes the shared video only after every expected receipt is present. The receipts reference the video with `deleteSelf` so CloudKit removes them together. Delivery is per account, independent of viewing, hearting, or exporting to Photos. An offline or unreachable account can keep a video pending indefinitely. Resetting keys or leaving the share before downloading can prevent a member from completing delivery.

### CloudKit rollout

The following fields belong to the `iCloud.com.joeblau.flashpaper` container. Inbox scans use zone changes and require no new query indexes.

| Record | Fields | Database |
| --- | --- | --- |
| `PublicKey` | `videoEnvelopeVersion` (Int64) | Public |
| `VideoEnvelope` | `videoManifest` (Bytes), `manifestSignature` (Bytes), `ciphertext` (Asset) | Group zone, parented to the group |
| `VideoReceipt` | `videoReference` (Reference) | Same zone, parented to the envelope |

Before TestFlight distribution, verify these fields in development and [deploy the schema to production](https://developer.apple.com/documentation/cloudkit/deploying-an-icloud-container-s-schema). Updated apps advertise support during key synchronization.

The default tests use local synthetic data. To run `VideoCloudTests`, add `FLASHPAPER_CLOUDKIT_TESTS` to the test target's active compilation conditions on a development build with iCloud. The test uses two synthetic recipient keys in a temporary private zone and removes that zone afterward.

To check **Continue with iCloud** on a signed development device, enable `FLASHPAPER_SIGN_IN_TESTS` for the test target. The test signs in with the device’s iCloud account, creates its Flashpaper development profile if needed, and reads the profile back from CloudKit.

## Music providers

Choose **Menu → Music** to select Automatic, Apple Music, or Spotify. Automatic keeps an existing selection, prefers active Apple Music playback, then tries the connected Spotify account. When other audio is playing and Spotify is installed, Flashpaper can offer to connect. Only Spotify can identify the song.

Tap **Connect Spotify** on the song card or in Music settings. With Spotify installed, Flashpaper uses [Spotify’s iOS SDK](https://developer.spotify.com/business/documentation/ios) to request permission from the account in the Spotify app. The music panel subscribes to the local player while visible. If that player is unavailable, it checks the connected account through the Web API. Without the Spotify app, sign in through the browser. The music card and Music settings show **Connected** while authorization is saved, even with no active player. Use **Disconnect** in Music settings to remove the local token.

Open **Music Sync** to see what’s playing automatically. Turn on the switch to share that song. The card follows track changes while open and keeps the last selection when closed. For a different track, choose **… → Paste Song Link**. That link stays pinned until you choose **… → Use Now Playing** or turn off the switch.

Use the five-second rewind button or scrubber to choose a position, then press Play to listen. A connected account can load the track’s title, artists and duration before playback. When only a public link preview is available, start playback to load the missing credits and timeline. Spotify controls which songs and devices allow seeking.

Closing the keyboard leaves playback running. When recording ends, Flashpaper requests a pause for the same Spotify preview you started or adjusted. Unrelated background playback is left alone. Music Sync attaches a link, title and available artist credits to the video. Tap the artwork to open the track in Spotify. Flashpaper never copies a Spotify stream into the video or automatically starts Spotify when recording. Photos omit music.

The project uses the public `SPOTIFY_CLIENT_ID` build setting and `com.joeblau.flashpaper.spotify://callback`. The app uses authorization code with PKCE, stores the refresh token in Keychain, and requests `user-read-playback-state` and `user-modify-playback-state`. The native connection also requests `app-remote-control`. Keep client secrets out of the app.

For live playback testing, check [Spotify’s access tiers](https://developer.spotify.com/documentation/web-api/concepts/access-tiers). Personal access requires Premium for the app owner and allows up to five additional accounts in User Management. Product distribution of the Web API integration requires Business access. The public [song link preview](https://developer.spotify.com/documentation/embeds/tutorials/using-the-oembed-api) works without a connected account.
