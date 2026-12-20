# Paired notifications

Flashpaper sends user-initiated taps through Firebase Cloud Messaging on Android and iOS. The app registers a separate route for each verified pairing. The recipient verifies each encrypted packet before applying a change. Allow notifications on both devices. In Android’s **My Groups**, open a group to see its members and invitations. Removing someone from one group leaves the phone pairing and their other groups intact.

## What gets stored

- Each app stores the verified phone public keys, labels, selected lists, refresh timestamps and up to 256 recent notice IDs per route on the device. These are scoped to the local encryption identity. Private keys stay in the existing key store.
- Phones derive directional addresses from the X25519 keys exchanged through nearby pairing or a group link. HKDF-SHA256 uses the intended recipient's public key as salt and separate labels for addressing and encryption. Each tap is encrypted separately with ChaCha20-Poly1305, a fresh nonce and an ID. The notice expires after 24 hours. Its schema contains a version, kind, ID and timestamp.
- The HTTPS function stores the private FCM token, a hash of the update credential, an expiry and rate counters under a hashed route in Firestore. The same device token can appear on several routes. The separate quota collection uses a hash of a signed-in Google user ID or Apple App Check token. Firebase processes requests and delivery metadata. Neither collection stores a group roster, message history, media or a copy of the encrypted packet.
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

The `peerPush` HTTPS function accepts `group` (alerting membership changes), `notify` (taps and Drive media pointers), and `silent` (background Drive email announcements, delivery receipts, profile/roster pointers, and key rotation control packets), all under the same authorization, 512-character encrypted box cap, and per-caller/per-route rate limits. On Apple devices, alerting pushes include the encrypted payload and are checked on receipt, notification open, and foreground return, deduplicated by packet ID. Android receives FCM data messages and posts local notifications.

Members send group taps to the owner, who forwards a separately encrypted notification to each other confirmed phone in that group. The owner's phone must be reachable. Invitations, confirmations and removals can be delayed or dropped by the push provider. A local removal stops that phone from accepting further group taps for the old membership, even if the other phone still shows it. If necessary, remove a stale member on the owner’s phone and invite again. Native camera invitations and access to camera files remain separate.

## Cross-platform member profiles

Confirmed cross-platform peers exchange their verified Google Drive reader email (`FPD0`), display name, and encrypted profile/roster snapshots (`FPD3`) stored in their own Google Drive. In an iPhone-owned group, confirmed Android members upload their display name and a small JPEG thumbnail (≤ 32 KiB) to their own Drive and send an encrypted `FPD3` (`kind = 6`) pointer. The owner builds a display-only roster (`kind = 7`, ≤ 128 KiB) of the owner, accepted iCloud participants, and other confirmed phones, encrypts it into the owner's Google Drive, and sends an `FPD3` pointer. Android-owned groups similarly build and share owner rosters with iPhone members. Opening **Members** / **Manage** sends a silent `FPD2` (`kind = 4`, roster request) to trigger a fresh snapshot. Recipients return a silent `FPD2` receipt so the sender deletes the temporary Drive file. These snapshots never enter the inbox or media forwarding queue.

## Photo and video delivery (Zero-Media-Relay)

Flashpaper never relays photo or video bytes through its own servers:

- **iPhone ↔ iPhone**: Native Apple CloudKit `CKShare` (`privateCloudDatabase` / `sharedCloudDatabase`). Recipients pull encrypted media directly from the group's iCloud share with no Google account required.
- **Android ↔ Android & Mixed iPhone ↔ Android**: Each user stores outgoing encrypted media in their own **Google Drive** (`https://www.googleapis.com/auth/drive.file` scope). On Android, Google Drive is authorized via Google Identity Services; on iPhone, users optionally connect Google Drive via zero-dependency OAuth 2.0 + PKCE (`ASWebAuthenticationSession`) in **Menu → Cloud Storage** or **Group Members**.
- Confirmed paired/linked peers exchange their verified Google Drive reader email over an authenticated silent `FPD0` packet inside `PeerChannel`.
- To send a photo or video (up to 64 MiB), the sender generates a fresh 32-byte ChaCha20-Poly1305 content key, seals the file once with AAD `"Flashpaper/drive-media/v1\0" || groupUUID || type || transferID || size`, uploads the ciphertext to their own Google Drive, grants `type: "user", role: "reader"` permissions strictly to each target peer's verified email (`sendNotificationEmail=false`, never link sharing), and sends each recipient an encrypted `FPD1` pointer (`fileID`, `contentKey`, group, generation, size, sender name) over `peerPush`. If any permission grant or all push deliveries fail, the sender deletes the Drive blob immediately.
- Recipients pull the ciphertext directly from the sender's Google Drive (`files.get?alt=media`), authenticate and decrypt with the exact AAD, commit atomically to their private inbox, and send back a silent `FPD2` delivery receipt. Once every target peer ACKs (or after 24 hours), the sender deletes the file from their Google Drive. Group owners forward incoming member media to other confirmed paired members by uploading an owner-owned copy to the owner's Drive.

## Provider configuration

Use Firebase project `flashpaper-app` in both apps. The Apple bundle ID is `com.joeblau.flashpaper`. The Xcode target uses Firebase Messaging and App Check with the Firebase Firestore package trait disabled to avoid a conflict with Nearby's SSL dependency. The Apple app uses App Attest in the production attestation environment, including on signed development devices. APNs sandbox and production credentials are configured separately from App Attest.

In [Firebase Cloud Messaging settings](https://console.firebase.google.com/project/flashpaper-app/settings/cloudmessaging), select the Apple app. Configure a valid APNs key for the development build and for production before TestFlight. Use the Apple team matching the signing profile. Keep the private key outside the source tree. The project uses explicit APNs token mapping. The FCM Admin SDK sends to registration tokens, so migration to Firebase installation ID targeting must be coordinated across the clients and the server.

The HTTPS function validates Apple App Check tokens against the registered iOS app ID and Google sign-in ID tokens against the Firebase project. Its public HTTPS invocation setting permits the mobile apps to reach this check. Firestore clients must have no access to `pushRoutes` or `pushLimits`. Keep the default deny in `firestore.rules`. The runtime service account needs Firestore data access and Firebase Messaging send permission.

## Deploy and verify

In `google/cloud/functions`, run the following with access to the Firebase project.

```sh
npm ci
npm test
cd ..
firebase deploy --project flashpaper-app --only functions:peerPush
```

The deployed function runs in `us-central1`. Use the Firestore TTL field `expiresAt` on both `pushRoutes` and `pushLimits`. The expiration windows are 30 days and one hour respectively. The function allows 90 authenticated requests per caller per minute and 12 sends per route per minute. Apple App Check identifies an app instance for a limited time, so a token refresh can reset the caller counter. Monitor function, Firestore and logging usage separately from FCM.

1. Run the Android cloud, pairing and groups unit tests and the Swift `ProximityPairingTests`. Both suites use the same independent cryptographic fixture.
2. Pair two authorized test phones. Check both route registrations, then send one tap from each phone using the bell. Repeat with the recipient in the background. Confirm the receiving phone actually decrypted the tap. HTTP 204 only means that the provider accepted it.
3. Create two temporary groups, one per platform. Invite each phone to the other group. Verify both invitations appear, join both, then check the owners and recipients see confirmed membership. Leave one and verify the other membership still works. Remove the other member and check that delayed confirmations cannot restore access.
4. A missing route returns HTTP 404. Open Flashpaper on the recipient and verify registration. HTTP 429 indicates rate limiting. HTTP 502 with `messaging/third-party-auth-error` means the Apple provider credential needs attention. Inspect provider error codes without logging request bodies or device tokens.
5. Verify that unpairing prevents subsequent notifications. A failed multi-recipient send should leave only failed recipients selected.

These are best-effort notifications. iOS can delay or discard background pushes, especially when the user has force-quit the app. The sender’s local queue retains undelivered media between sessions.
