# Paired notifications

Flashpaper sends user-initiated taps through Firebase Cloud Messaging on Android and iOS. The app registers a separate route for each verified pairing. The recipient verifies each encrypted packet before applying a change. Allow notifications on both devices. In Android’s **My Groups**, open a group to see its members and invitations. Removing someone from one group leaves the phone pairing and their other groups intact.

## What gets stored

- Each app stores the verified phone public keys, labels, selected lists, refresh timestamps and up to 256 recent notice IDs per route on the device. These are scoped to the local encryption identity. Private keys stay in the existing key store.
- Phones derive directional addresses from the X25519 keys exchanged through nearby pairing or a group link. HKDF-SHA256 uses the intended recipient's public key as salt and separate labels for addressing and encryption. Each tap is encrypted separately with ChaCha20-Poly1305, a fresh nonce and an ID. The notice expires after 24 hours. Its schema contains a version, kind, ID and timestamp.
- The HTTPS function stores the private FCM token, a hash of the update credential, an expiry and rate counters under a hashed route in Firestore. The same device token can appear on several routes. Separate quota collections use a hash of a signed-in Google user ID or Apple App Check token and a stable route digest. Firebase processes requests and delivery metadata. These collections do not store a group roster, message history, media or a copy of the encrypted packet. [Group rooms](group-rooms.md) are separate: they hold one sealed card for each phone in a group, so the server can count the phones in an anonymous room but cannot tell who they are.
- The app refreshes registrations on token changes, after pairing and at most daily during ordinary use. An unpair removes the key locally and requests remote revocation. Offline revocations may leave an unused registration until expiration. The service refuses expired routes immediately. Firestore removes expired documents asynchronously.
- Android continues to use its existing Android group services, including Firestore membership and delivery headers. iOS continues to receive CloudKit notifications. A saved notification list grants no access to camera groups, cloud accounts or media.

## Cross-platform invite links

In **My Groups**, manage or edit an owned group and choose **Invite Link** once per person. Each tap creates an independent link. You can send several at once and recipients can join in any order. A link expires 24 hours after creation or when the owner’s phone accepts its first new member. Joining this way does not add a nearby contact. Both phones need working push registration. If confirmation stalls, open both apps and retry from My Groups.

New shares use `https://flashpaper-app.web.app/join/invite?group=Weekend%20Crew&admin=Joe%20Blau#<invitation>`. Firebase and link preview services can read both display labels. The owner’s public profile name supplies the optional `admin` byline. Older Android builds fall back to the web page on this path. The original `/join/` links still work.

The landing page passes only the fragment to Flashpaper. It contains the owner’s public key followed by an encoded FPG1 invite with a random invitation ID. Treat the full URL as private. The hosting request excludes the fragment. A link preview cannot accept an invitation. Android also handles the verified HTTPS URL directly. Both apps ignore query labels when deciding which group to open.

The owner registers a separate route for each invitation using a digest of the invitation bytes and a random registration credential. After the recipient confirms, their phone registers a reply route and sends its public key plus a sealed join request. The owner checks the invitation ID, generation, group, account and expiration. If the group list is loading, the owner keeps the request with its invitation for retry. Only a successful new membership consumes that invitation. The owner replies through the existing membership protocol and attempts to revoke the route. A used or expired invitation is rejected even if its route still exists.

Keep the files in `google/cloud/hosting/public/join/` and the Android association file in the same Firebase Hosting deployment. The iOS and Android tests use the same example invitation and verify encrypted requests from the opposite platform.

## Joining groups with paired phones

Open **My Groups → Tap to Pair**. The owner selects **Share Group** and a group. The recipient selects **Join Group**. Confirm a matching verification code on both phones. Nearby carries the public keys and the selected invitation. The recipient sees the group name and can accept immediately or choose **Join** in My Groups. To invite a previously paired phone on Android, open the group and choose **Invite a Paired Phone**. The menu beside a pending invitation lets the owner resend or cancel it. Each joined group has its own **Manage** action. The owner records acceptance and returns confirmation over FCM. Only confirmed members appear on the camera grid.

Each phone keeps memberships under its current encryption identity. An entry includes the owner or member role, the native group UUID, the paired phone’s public key, the title at invitation time, the invitation generation and status. This permits multiple phones per group and multiple groups between a pair. No CloudKit share URL, Google invitation token or cloud account ID travels with a membership. Unpairing clears the local relationship. Device loss or a key reset can require pairing and joining again.

Group signals use the same directional authenticated encryption and `peerPush` signaling endpoint as taps. The plaintext begins with `FPG1`, a one-byte action, seconds since the epoch (8 bytes), packet and group UUIDs (16 bytes each), and an invitation generation (8 bytes, owner clock in milliseconds). Only invitations carry a title, limited to 110 UTF-8 bytes. Integers use network byte order. The sender key comes from the verified channel. Each join or confirmation must match the role, peer, group and generation. Retrying a join repeats the owner acknowledgement. Incoming invitations expire after 24 hours.

The `peerPush` HTTPS function accepts `group` (alerting membership changes), `notify` (taps and media pointers), and `silent` (background delivery receipts, profile/roster pointers, and key rotation control packets), all under the same authorization, 512-character encrypted box cap, and per-caller/per-route rate limits. On Apple devices, alerting pushes include the encrypted payload and are checked on receipt, notification open, and foreground return, deduplicated by packet ID. Android receives FCM data messages and posts local notifications.

Members with a [room](group-rooms.md) send group taps, photos and videos to every other phone themselves. For members whose app has no room support, the owner's phone must be reachable: it forwards a separately encrypted notification to each other confirmed phone in that group. Invitations, confirmations and removals can be delayed or dropped by the push provider. A local removal stops that phone from accepting further group taps for the old membership, even if the other phone still shows it. If necessary, remove a stale member on the owner’s phone and invite again. Native camera invitations and access to camera files remain separate.

## Cross-platform member profiles

Confirmed paired phones exchange encrypted profile and roster snapshots (`FPD3`). In an iPhone-owned group, confirmed Android members upload their display name and a small JPEG thumbnail (≤ 32 KiB) to their own Drive and send an encrypted `FPD3` (`kind = 6`) pointer. The owner builds a display-only roster (`kind = 7`, ≤ 128 KiB) of the owner, accepted iCloud participants, and other confirmed phones, encrypts it in CloudKit, and sends an `FPD3` pointer. Android-owned groups similarly build and share owner rosters with iPhone members. Opening **Members** / **Manage** sends a silent `FPD2` (`kind = 4`, roster request) to trigger a fresh snapshot. Recipients return a silent `FPD2` receipt so the sender deletes the temporary asset. These snapshots never enter the inbox or media forwarding queue.

## Photo and video delivery (Zero-Media-Relay)

Flashpaper never relays photo or video bytes through its own servers:

- **iPhone ↔ iPhone**: Native Apple CloudKit `CKShare` (`privateCloudDatabase` / `sharedCloudDatabase`). Recipients pull encrypted media directly from the group's iCloud share with no Google account required.
- Android sends sealed files through Google Drive with an unlisted reader link. Native Android group delivery still uses named readers. iPhone downloads paired files with a bundle-restricted Drive v3 files.get key. iPhone does not request Google OAuth.
- iPhone stores each sealed file as a PhoneDelivery record in the sender’s private PhoneDeliveries zone, using their iCloud quota. Each root has a separate read-only CKShare. The encrypted pointer carries `cks_<root UUID>_<short GUID>`. Android resolves it through CloudKit records/resolve without signing in. Apple can return the sender’s name and email to anyone holding the share link. Never log or persist the response. Deleting the root revokes its share. The legacy ck1_ path only reads and cleans up pending public deliveries. Android uses the development token in debug and the production token in release. There is no account email handshake. Upgrade both peers together.
- To send a photo or video (up to 64 MiB), the sender generates a fresh 32-byte ChaCha20-Poly1305 content key, seals the file once with AAD `"Flashpaper/drive-media/v1\0" || groupUUID || type || transferID || size`, uploads the ciphertext, and sends each recipient an encrypted `FPD1` pointer containing the file ID and key. A storage link permits anyone to fetch ciphertext and potentially provider metadata. Keep the link and key inside the authenticated peer channel.
- Recipients download directly, authenticate, decrypt, save locally and send a silent `FPD2` receipt. The sender attempts deletion when all recipients acknowledge or on refresh after 24 hours. Cleanup requires the sending client to run. Owners forward sealed copies only to or from members that have no card in the group's [room](group-rooms.md).

### Client configuration

Set DRIVE_DOWNLOAD_KEY in the ignored iOS GoogleService-Info.plist. Set CLOUDKIT_DEVELOPMENT and CLOUDKIT_PRODUCTION for Gradle or place the token values in ~/.config/flashpaper/cloudkit-development and ~/.config/flashpaper/cloudkit-production. The beta workflow uses both CloudKit secrets and IOS_DRIVE_DOWNLOAD_KEY. These client credentials are embedded in the apps. Keep administrative credentials separate. Before release, check that PhoneDelivery is present in Production with a payload ASSET field. Private shares do not require a public delivery record.

## Provider configuration

Use Firebase project `flashpaper-app` in both apps. The Apple bundle ID is `com.joeblau.flashpaper`. The Xcode target uses Firebase Messaging and App Check with the Firebase Firestore package trait disabled to avoid a conflict with Nearby's SSL dependency. The Apple app uses App Attest in the production attestation environment, including on signed development devices. APNs sandbox and production credentials are configured separately from App Attest.

In [Firebase Cloud Messaging settings](https://console.firebase.google.com/project/flashpaper-app/settings/cloudmessaging), select the Apple app. Configure a valid APNs key for the development build and for production before TestFlight. Use the Apple team matching the signing profile. Keep the private key outside the source tree. The project uses explicit APNs token mapping. The FCM Admin SDK sends to registration tokens, so migration to Firebase installation ID targeting must be coordinated across the clients and the server.

The HTTPS function validates Apple App Check tokens against the registered iOS app ID and Google sign-in ID tokens against the Firebase project. Its public HTTPS invocation setting permits the mobile apps to reach this check. Firestore clients must have no access to `pushRoutes` or `pushLimits`. Keep the default deny in `firestore.rules`. The runtime service account needs Firestore data access and Firebase Messaging send permission.

## Environments

The backend can be deployed per environment: the functions take `FLASHPAPER_ENVIRONMENT` for their service accounts, and Terraform takes `project_id` and `environment`. The iOS and Android apps are production-only by design. They have no build flavors or Xcode configurations for staging, and every client endpoint is hard-coded to production:

| Endpoint | Production value | Apple | Android |
| --- | --- | --- | --- |
| Push function | `https://us-central1-flashpaper-app.cloudfunctions.net/peerPush` | `PeerPush.swift` | `PeerPush.kt` |
| Room function | `https://us-central1-flashpaper-app.cloudfunctions.net/peerRoom` | `GroupRooms.swift` | `GroupRooms.kt` |
| Invite link landing | `https://flashpaper-app.web.app/join/` | `PhoneGroupLink.swift` | `PhoneGroupLink.kt` |
| Invite and Flash link host | `flashpaper.joeblau.com` | `apple/FlashpaperMessages/FlashMessage.swift` | `Constants.kt` (`INVITE_HOST`, `ACCEPTED_INVITE_HOSTS`) |
| App Link hosts | `flashpaper-app.web.app`, `flashpaper.joeblau.com` | | `google/app/src/main/AndroidManifest.xml`, `google/feature/messages/src/main/AndroidManifest.xml` |

The other Swift files are in `apple/Flashpaper/Types/World/Pairing/`, the Kotlin `PeerPush.kt`, `PhoneMedia.kt` and `PhoneGroupLink.kt` are in `google/core/cloud/src/main/kotlin/com/joeblau/flashpaper/core/cloud/`, and `Constants.kt` is in `google/core/model/src/main/kotlin/com/joeblau/flashpaper/core/model/`. Change all of them together, on both platforms, only when production moves. Do not point a release build at staging.

Staging is tested with the emulators or with the production clients, never with staging builds of the apps. `npm run test:rules` in `google/cloud/functions` runs the security rules against the Firebase Auth, Firestore and Storage emulators, and `firebase emulators:start` in `google/cloud` starts the same emulators for manual checks. `npm ci` then `npm test` in `google/cloud/functions` and `google/cloud/invites` cover the server logic offline.

## Deploy and verify

In `google/cloud/functions`, run the following with access to the Firebase project.

```sh
npm ci
npm test
cd ..
firebase deploy --project flashpaper-app --only functions:peerPush,functions:peerRoom
```

The deployed function and the Firestore triggers run in `us-central1`. The receipt and group-deletion triggers also need Terraform's `roles/storage.objectUser` grant on the default Firebase bucket to remove legacy ciphertext. Their service account is `flashpaper-${FLASHPAPER_ENVIRONMENT}-push@${PROJECT_ID}.iam.gserviceaccount.com`, matching Terraform, and defaults to the `prod` environment. For another project or environment, set `FLASHPAPER_ENVIRONMENT` and a JSON string array named `ALLOWED_APP_CHECK_IDS` in the functions codebase's Firebase `.env.<project-id>` file; the default allowlist contains the two production app IDs. Use the Firestore TTL field `expiresAt` on `pushRoutes`, `pushLimits` and `pushRouteLimits`. Route registrations expire after 30 days and request counters after one hour. The function allows 90 authenticated requests per caller per minute, 90 route-management requests (register, revoke) per route and owner credential per minute, plus 60 sends per destination route per minute. The owner counter remains effective when an Apple App Check token refresh resets the caller counter, and sender traffic never counts against it. Clients space every request to at most 80 per rolling minute. After HTTP 429 they pause registration for a minute and resume where they stopped, and they send a paced tap, group change or media hint once more a minute later instead of dropping it. Each route is derived for one directional pair, so only that pair's sender spends its per-destination budget. Monitor function, Firestore and logging usage separately from FCM.

1. Run the Android cloud, pairing and groups unit tests and the Swift `ProximityPairingTests`. Both suites use the same independent cryptographic fixture.
2. Pair two authorized test phones. Check both route registrations, then send one tap from each phone using the bell. Repeat with the recipient in the background. Confirm the receiving phone actually decrypted the tap. HTTP 204 only means that the provider accepted it.
3. Create two temporary groups, one per platform. Invite each phone to the other group. Verify both invitations appear, join both, then check the owners and recipients see confirmed membership. Leave one and verify the other membership still works. Remove the other member and check that delayed confirmations cannot restore access.
4. A missing route returns HTTP 404. Open Flashpaper on the recipient and verify registration. HTTP 429 indicates rate limiting. HTTP 502 with `messaging/third-party-auth-error` means the Apple provider credential needs attention. Inspect provider error codes without logging request bodies or device tokens.
5. Verify that unpairing prevents subsequent notifications. A failed multi-recipient send should leave only failed recipients selected.

These are best-effort notifications. iOS can delay or discard background pushes, especially when the user has force-quit the app. The sender’s local queue retains undelivered media between sessions.
