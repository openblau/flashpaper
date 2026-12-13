# Flashpaper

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
