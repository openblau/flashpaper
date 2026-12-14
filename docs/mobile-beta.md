# Flashpaper beta releases

## Choose one build

Fetch tags from origin and run `./scripts/mobile-build.sh next-tag` from the repository root. Both platform scripts use the same counter, including past `android-build-N` tags. Check TestFlight and Play for any higher uploads made outside Git before choosing a number. Reserve one unique `build-N` tag on the reviewed commit. Never move a tag after either store has accepted its build.

The [Mobile beta workflow](../.github/workflows/mobile-beta.yml) tests both platforms at the same commit and verifies both release builds against one version and number. Pushing a tag runs checks only. After both platforms pass, an explicitly requested Google Play job can sign the exact Android bundle from that run. iPhone distribution remains manual.

## Run from GitHub Actions

The workflow must be on the default branch and in the selected release tag. In **Actions → Mobile beta → Run workflow**, choose the `build-N` tag and a Play action. The equivalent CLI command for the first upload is `gh workflow run mobile-beta.yml --ref build-20 -f play=sign`. Substitute the actual pushed tag.

| Play action | What happens after both builds pass |
| --- | --- |
| `verify` (default) | Record the shared version and commit. No signing or store changes. |
| `sign` | Return an encrypted, signed AAB for manual upload. No Play API access is needed. |
| `draft` | Upload a new build to Open testing as a draft. Finish its rollout in Play Console. |
| `release` | Submit a new build to all eligible Open testing participants, subject to Google review and publishing controls. |

The publisher only updates the [Open testing track](https://play.google.com/console/u/0/developers/7236902340762618251/app/4974263757167237276/tracks/open-testing) (`beta`) for `com.joeblau.flashpaper`. The production track, tester limit, countries and listing remain managed in Play Console. Check Publishing overview for unrelated pending changes before release. To coordinate with TestFlight, choose `draft` and finish distribution when both apps are ready.

### Build inputs

Include the Android source, Gradle wrapper, Apple project, Swift package lockfile, scripts and workflows in the tagged commit. Keep private files out of Git. Supply the following client configuration to Actions before tagging.

| Local input | Actions secret |
| --- | --- |
| `apple/Flashpaper/SupportingFiles/GoogleService-Info.plist` from Firebase | `IOS_GOOGLE_SERVICE_INFO_PLIST_BASE64` |
| `google/app/google-services.json` from Firebase, including release and debug clients | `ANDROID_GOOGLE_SERVICES_JSON_BASE64` |
| `google/local.properties` values | `MAPS_API_KEY`, `WEATHER_API_KEY`, `GOOGLE_WEB_CLIENT_ID` |

Use single-line Base64 for the two client files. Both apps use `com.joeblau.flashpaper`. Android debug uses the additional suffix `.debug`. Restrict the client keys to the appropriate app and signing identity. Only enable release tags for trusted maintainers.

### Configure signing and upload

1. Protect creation and updates of `build-*` tags. Create a GitHub environment named `google-play`, restrict deployments to those tags and require an authorized reviewer. Check the commit and requested action before approving a deployment.
2. Set a repository secret `PLAY_ARTIFACT_PASSWORD` to an independent random single-line password. Retain it in a password manager. The repository is public, so the workflow encrypts the AAB before artifact transfer. Artifacts expire after one day. The signing job checks the decrypted bundle's SHA-256 against the Android job.
3. In the `google-play` environment, create secrets `PLAY_UPLOAD_KEYSTORE_BASE64` (single-line Base64 of the backed-up upload keystore), `PLAY_UPLOAD_ALIAS`, `PLAY_STORE_PASSWORD` and `PLAY_KEY_PASSWORD`. The last two may have the same value for PKCS#12. Keep the upload key separate from the Play app signing key and the debug key.
4. For the first release, use `sign` and download the `signed-build-N-ATTEMPT` artifact from the Actions run. Extract the ZIP, then run `gpg --output flashpaper-build-20.aab --decrypt flashpaper-build-20.aab.gpg` with the correct number. Enter the artifact password when prompted. Upload the signed AAB in Play Console.
5. For later `draft` and `release` runs, enable the [Google Play Android Developer API](https://developers.google.com/android-publisher/getting_started), IAM Service Account Credentials API and Security Token Service API in the publishing project. Grant a dedicated service account app-level access to Flashpaper in Play Console with **Release apps to testing tracks**. Omit production permissions.
6. Configure [Workload Identity Federation for GitHub Actions](https://cloud.google.com/iam/docs/workload-identity-federation-with-deployment-pipelines#github-actions) with service account impersonation. Restrict the provider to the repository ID, owner ID, `google-play` environment and the tagged workflow. Grant the restricted principal `roles/iam.workloadIdentityUser` on the service account. Set environment variables `PLAY_WORKLOAD_IDENTITY_PROVIDER` to the full provider resource name and `PLAY_SERVICE_ACCOUNT` to the account email. GitHub obtains a short-lived Android Publisher token. No Google service account JSON is needed.

For this repository, an example provider attribute condition is

```text
assertion.repository_id == '237565786' &&
assertion.repository_owner_id == '357464691' &&
assertion.sub == 'repo:openblau/flashpaper:environment:google-play' &&
assertion.workflow_ref.startsWith('openblau/flashpaper/.github/workflows/mobile-beta.yml@refs/tags/build-')
```

### Local checks

To run the unsigned release checks locally, substitute the chosen tag for the example.

```sh
./apple/scripts/testflight.sh verify build-20
./google/scripts/play-release.sh bundle build-20
```

The verification archive in `.build/verification/` is separate from the signed local archive in `.build/testflight/`. Android writes an unsigned bundle in `.build/play/`.

After both checks pass, sign the verified Android bundle in the same workspace. Supply `PLAY_UPLOAD_KEYSTORE` as a file path and `PLAY_UPLOAD_ALIAS` as the alias. Inject `PLAY_STORE_PASSWORD` and `PLAY_KEY_PASSWORD` from a password manager or a protected signing job. Run `./google/scripts/play-release.sh sign build-20`. It verifies the signature against the keystore and writes `.build/play/flashpaper-1.0.0-20-signed.aab`. Keep the unsigned bundle and the signed copy associated with the same commit.

## First store setup

1. In [Play Console](https://play.google.com/console/developers/7236902340762618251/app/4974263757167237276/app-dashboard), finish the store listing, public support contact, privacy and account deletion links, sign-in instructions, content rating, age, data safety and other required declarations. Verify review access on a fresh install. Demo mode skips Drive and cannot establish that the reviewer has full access.
2. In **Open testing → Testers**, keep **Limited number** selected with a maximum of **10,000** testers. No email group is needed. Use the existing Flashpaper app record and manage testing countries separately from production. See [Play testing tracks](https://support.google.com/googleplay/android-developer/answer/9845334?hl=en).
3. Secure and back up a dedicated Android upload key. Sign the AAB with that key, enable Play App Signing and upload the first bundle in Play Console. [Play publishing edits](https://developers.google.com/android-publisher/edits) require an existing upload. Register the **Play app signing certificate** fingerprints in Firebase and the Google APIs that verify the installed app. Verify sign-in, push, maps, invitations and cross-platform transfers on the Play-delivered build.
4. For iPhone, run `./apple/scripts/testflight.sh archive build-20` on the tagged commit with the signing team configured. Keep `manageAppVersionAndBuildNumber` false during export. Verify the app and Messages extension. Prepare a [TestFlight external group and public link](https://developer.apple.com/help/app-store-connect/test-a-beta-version/invite-external-testers/) with manual distribution.

## Recover from an interrupted release

The publisher checks the uploaded version code and SHA-256, validates the edit and requests an error if another review is in progress. It stops on an existing draft, an unfinished rollout or an equal or higher Open testing version. After a timeout, inspect Play Console before retrying. Complete any saved draft there instead of uploading the same code again. If the build changed, choose a new tag for both apps. Review and propagation times can differ between stores.
