# Flashpaper beta releases

## Choose one build

Fetch tags from origin and run `./scripts/mobile-build.sh next-tag` from the repository root. Both platform scripts use the same counter, including past `android-build-N` tags. Check TestFlight and Play for any higher uploads made outside Git before choosing a number. Reserve one unique `build-N` tag on the reviewed commit. Never move a tag after either store has accepted its build.

The [Mobile beta workflow](../.github/workflows/mobile-beta.yml) tests and archives iPhone (in parallel jobs) and Android at the same commit. It checks both Apple bundle IDs, both Apple versions and the Android manifest against the shared release number. The workflow must already be on the default branch and in the selected tag. Pushing a new `build-N` tag stages each platform independently in parallel as soon as its own checks pass, with no manual approval step.

| Destination | Default on `build-*` tag push |
| --- | --- |
| [TestFlight](https://appstoreconnect.apple.com/apps/6846602265/testflight/ios) | Upload the verified app and Messages extension for processing. Existing tester group settings apply. |
| [Google Play open testing](https://play.google.com/console/u/0/developers/7236902340762618251/app/4974263757167237276/tracks/open-testing) | Upload the signed bundle and save it as a draft on the `beta` track. Finish the rollout in Play Console when ready. |

Each deployment restores its own encrypted archive from the same workflow run and checks the SHA-256 digest before signing. The uploads run independently. Check both consoles for acceptance before announcing the beta. The workflow leaves production, tester limits, availability and the store listing unchanged.

Flashpaper is free on both platforms. Android open testing uses the same release build as production. The upload script checks that the merged manifest contains no Play Billing permission.

## Self-hosted builders

All repository workflows run on the Mini Cluster. Each job requires `self-hosted`, `macOS`, `ARM64` and `macmini`. If no matching runner is free, the job waits. GitHub's separate CodeQL default setup uses the `macmini` label.

| Extra label | Jobs | Runner requirements |
| --- | --- | --- |
| `mobile-ios` | iPhone tests, archive, TestFlight and dependency builds | Xcode 27 selected, access to the Metal toolchain download, iPhone simulator runtime, a GUI session for the runner user, jq, GnuPG and GitHub CLI |
| `mobile-android` | Android builds and Play signing and upload | Homebrew Android command-line tools with SDK licenses, jq and GnuPG |
| None | Tag validation, Firebase tests and dependency verification | Standard Mac mini toolchain |

The iOS tests create and remove a simulator per job. Android installs SDK platform 36 and build tools 35.0.0 under `RUNNER_TEMP`. Keep the runner user logged in for XCTest.

Flashpaper is public. Keep the repository's Actions approval policy set to **Require approval for all external contributors**. Review workflow edits before approving any fork run. The build jobs skip fork pull requests. To test a reviewed contribution, push it to a branch in this repository.

Older tags keep their original workflow files. Use a new tag containing these workflows for self-hosted releases.

## Run manually or retry one platform

Choose **Actions → Mobile beta → Run workflow** and select a release tag. The manual defaults run verification only. Select **Upload to TestFlight** for Apple delivery. Choose a Play action independently.

| Play action | Result |
| --- | --- |
| `verify` | Verify both builds without a Play upload. |
| `sign` | Return an encrypted signed AAB for manual upload. |
| `draft` | Upload a new open-testing draft. |
| `release` | Submit a new build to all eligible open testers, subject to Google review and publishing controls. |

For example, to retry just one missing upload on a tag containing this workflow, choose the matching command below. A saved Play draft must be completed in Play Console.

```sh
gh workflow run mobile-beta.yml --ref build-21 -f testflight=true -f play=verify
gh workflow run mobile-beta.yml --ref build-21 -f testflight=false -f play=draft
```

### Build inputs

Include the Android source, Gradle wrapper, Apple project, Swift package lockfile, scripts and workflows in the tagged commit. Keep private files out of Git. Supply the following client configuration to Actions before tagging.

| Local input | Actions secret |
| --- | --- |
| `apple/Flashpaper/SupportingFiles/GoogleService-Info.plist` from Firebase | `IOS_GOOGLE_SERVICE_INFO_PLIST_BASE64` |
| `google/app/google-services.json` from Firebase, including release and debug clients | `ANDROID_GOOGLE_SERVICES_JSON_BASE64` |
| `google/local.properties` values | `MAPS_API_KEY`, `WEATHER_API_KEY`, `GOOGLE_WEB_CLIENT_ID` |

Use single-line Base64 for the two client files. Both apps use `com.joeblau.flashpaper`. Android debug uses the additional suffix `.debug`. Restrict the client keys to the appropriate app and signing identity. Only enable release tags for trusted maintainers.

### Configure signing and upload

Restrict both environments to `build-*` tags so only maintainers with tag-push rights can trigger deployments. The repository is public. Keep signing and store secrets in their respective protected environments. Store the independent artifact encryption passphrase in the repository secret `PLAY_ARTIFACT_PASSWORD` and a password manager. Both platforms use this secret for transfer. Artifacts expire after one day.

**TestFlight.** Set `ASC_KEY_ID`, `ASC_ISSUER_ID` and `ASC_PRIVATE_KEY_BASE64` in `testflight`. The last value is the single-line Base64 encoding of the App Store Connect team key file. Use a key authorized for distribution signing and upload. Keep the private key out of Git. The workflow restores it only for the signing step. `testflight.sh` exports the signed IPA locally with Apple automatic cloud signing (`manageAppVersionAndBuildNumber` disabled) and uploads it directly with `xcrun altool --upload-package`.

**Prebuilt iOS binary dependencies.** `apple/Packages/FlashpaperDeps` links prebuilt static XCFrameworks for Firebase (`Core`, `Messaging`, `AppCheck`) and `NearbyCoreAdapter` hosted as GitHub Release assets, avoiding ~8 minutes of C++/gRPC/Firebase compilation per build. To refresh those assets when upgrading Firebase or `google/nearby`, run the [Build iOS binary dependencies](../.github/workflows/ios-deps.yml) workflow or `./apple/scripts/build-ios-deps.sh --sync-package <tag>`. The [Verify iOS binary dependencies](../.github/workflows/ios-deps-verify.yml) workflow runs `node apple/scripts/verify-ios-deps.mjs` on every change to `apple/Packages/**` and weekly. It checks that all binary targets use one release tag and downloads each archive to compare its SHA-256 with the pinned checksum.

**Google Play.** Set `PLAY_UPLOAD_KEYSTORE_BASE64`, `PLAY_UPLOAD_ALIAS`, `PLAY_STORE_PASSWORD` and `PLAY_KEY_PASSWORD` in `google-play`. Set the environment variable `PLAY_UPLOAD_CERT_SHA256` to the **upload certificate** SHA-256 fingerprint shown in Play Console (colons are optional); signing stops before creating an AAB if the supplied key has any other identity. Back up the upload key separately. Set the environment variables `PLAY_WORKLOAD_IDENTITY_PROVIDER` and `PLAY_SERVICE_ACCOUNT` to the full provider resource name and service account email.

Enable the [Google Play Android Developer API](https://developers.google.com/android-publisher/getting_started), IAM Service Account Credentials API and Security Token Service API. Give the service account **Release apps to testing tracks** for Flashpaper in Play Console. Configure [Workload Identity Federation](https://cloud.google.com/iam/docs/workload-identity-federation-with-deployment-pipelines) and grant the repository principal `roles/iam.workloadIdentityUser` on that service account. Restrict the provider to the numeric repository and owner IDs, the `google-play` environment, release tags and the tagged workflow. Check the current subject prefix with `gh api repos/openblau/flashpaper/actions/oidc/customization/sub` before changing the trust policy.

For a first upload, download the `signed-build-N-ATTEMPT` artifact from a manual `sign` run, extract the ZIP and decrypt the AAB with the artifact password. For example, use `gpg --output flashpaper-build-21.aab --decrypt flashpaper-build-21.aab.gpg` for build 21.

### Local checks

To run the unsigned release checks locally, substitute the chosen tag for the example.

```sh
./apple/scripts/testflight.sh verify build-20
./google/scripts/play-release.sh bundle build-20
```

The verification archive in `.build/verification/` is separate from the signed local archive in `.build/testflight/`. Android writes an unsigned bundle in `.build/play/`. Run `./apple/scripts/testflight.sh export build-20` to test distribution signing locally without uploading. This uses the verification archive and the local Xcode account unless CI credentials are supplied.

Before export, the script signs each embedded framework locally with its bundle ID so Xcode can replace the temporary signature during distribution signing. It then checks the exported app, Messages extension and frameworks against their bundle IDs and the distribution team before upload. If a framework fails this check, inspect its signing identifier with `codesign -dv` and compare it with `CFBundleIdentifier` in its `Info.plist`. A short linker-generated name can cause App Store Connect error 90035.

After both checks pass, sign the verified Android bundle in the same workspace. Supply `PLAY_UPLOAD_KEYSTORE` as a file path, `PLAY_UPLOAD_ALIAS` as the alias and `PLAY_UPLOAD_CERT_SHA256` as the expected upload certificate fingerprint. Inject `PLAY_STORE_PASSWORD` and `PLAY_KEY_PASSWORD` from a password manager or a protected signing job. Run `./google/scripts/play-release.sh sign build-20`. It verifies the key identity and signature before writing `.build/play/flashpaper-1.0.0-20-signed.aab`. Keep the unsigned bundle and the signed copy associated with the same commit.

## First store setup

1. In [Play Console](https://play.google.com/console/developers/7236902340762618251/app/4974263757167237276/app-dashboard), finish the store listing, public support contact, privacy and account deletion links, sign-in instructions, content rating, age, data safety and other required declarations. Verify review access on a fresh install. Demo mode skips Drive and cannot establish that the reviewer has full access.
2. In **Open testing → Testers**, keep **Limited number** selected with a maximum of **10,000** testers. No email group is needed. Use the existing Flashpaper app record and manage testing countries separately from production. See [Play testing tracks](https://support.google.com/googleplay/android-developer/answer/9845334?hl=en).
3. Secure and back up a dedicated Android upload key. Sign the AAB with that key, enable Play App Signing and upload the first bundle in Play Console. [Play publishing edits](https://developers.google.com/android-publisher/edits) require an existing upload. Register the **Play app signing certificate** fingerprints in Firebase and the Google APIs that verify the installed app. Verify sign-in, push, maps, invitations and cross-platform transfers on the Play-delivered build.
4. For iPhone, confirm the signing team and [TestFlight group settings](https://developer.apple.com/help/app-store-connect/test-a-beta-version/invite-external-testers/) before approving the upload.

## Recover from an interrupted release

The publisher checks the uploaded version code and SHA-256 and commits the edit with `changesInReviewBehavior=ERROR_IF_IN_REVIEW` so Google rejects the commit if another review is in progress. It stops on an existing draft, in-progress, halted or unspecified release and on an equal or higher completed Open testing version. After a timeout, inspect Play Console before retrying. Complete any saved draft there instead of uploading the same code again. If the build changed, choose a new tag for both apps. Review and propagation times can differ between stores.
