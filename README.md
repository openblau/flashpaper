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
