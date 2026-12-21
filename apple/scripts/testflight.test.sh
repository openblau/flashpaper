#!/bin/bash
# Exercise release checks and inspect Xcode arguments without contacting Apple.
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d "${TMPDIR:-/tmp}/flashpaper-test.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{apple/scripts,apple/Flashpaper/SupportingFiles,google,scripts,bin}
cp apple/scripts/testflight.sh "$tmp/apple/scripts/"
cp apple/Flashpaper/SupportingFiles/Flashpaper.entitlements "$tmp/apple/Flashpaper/SupportingFiles/"
cp scripts/mobile-build.sh "$tmp/scripts/"
cp google/gradle.properties "$tmp/google/"
cd "$tmp"
export PATH="$tmp/bin:$PATH"
export CI=true
export RUNNER_TEMP="$tmp"
unset ASC_KEY_ID ASC_ISSUER_ID ASC_PRIVATE_KEY_BASE64

app=.build/verification/build-42.xcarchive/Products/Applications/Flashpaper.app
extension="$app/PlugIns/FlashpaperMessages.appex"
framework="$app/Frameworks/FirebaseCore.framework"
mkdir -p "$extension" "$framework"
plutil -create xml1 "$framework/Info.plist"
plutil -insert CFBundleIdentifier -string com.google.firebase.FirebaseCore "$framework/Info.plist"
for bundle in "$app" "$extension"; do
    id=com.joeblau.flashpaper
    if [[ $bundle == "$extension" ]]; then id+=.MessagesExtension; fi
    plutil -create xml1 "$bundle/Info.plist"
    plutil -insert CFBundleIdentifier -string "$id" "$bundle/Info.plist"
    plutil -insert CFBundleVersion -string 42 "$bundle/Info.plist"
    plutil -insert CFBundleShortVersionString -string "$(./scripts/mobile-build.sh version)" "$bundle/Info.plist"
done
plutil -create xml1 "$app/GoogleService-Info.plist"
plutil -insert DRIVE_DOWNLOAD_KEY -string "AIzaSyFixtureDriveDownloadKey" "$app/GoogleService-Info.plist"
cat >bin/codesign <<'FAKE'
#!/bin/bash
set -eu
case "${!#}" in
    */FirebaseCore.framework) id=com.google.firebase.FirebaseCore ;;
    */FlashpaperMessages.appex) id=com.joeblau.flashpaper.MessagesExtension ;;
    */Flashpaper.app) id=com.joeblau.flashpaper ;;
    *) exit 1 ;;
esac
if [[ $1 == -dvvv ]]; then
    exit 0
fi
if [[ $1 == --verify ]]; then
    [[ $2 == --strict && $3 == "-R=identifier \"$id\" and anchor apple generic and certificate leaf[subject.OU] = \"K78G42H4U2\"" ]] || exit 1
    [[ $4 == */Payload/* && $id != "${BAD_SIGNATURE:-}" ]] || exit 1
    touch "verified-$id"
    exit 0
fi
[[ $1 == --force && $2 == --sign && $3 == - ]] || exit 1
case "${!#}" in
    *.framework) [[ $4 == --identifier && $5 == "$id" ]] || exit 1 ;;
    *.app)
        [[ -f signed-com.google.firebase.FirebaseCore && -f signed-com.joeblau.flashpaper.MessagesExtension ]] || exit 1
        [[ "$*" == *"--entitlements apple/Flashpaper/SupportingFiles/Flashpaper.entitlements"* ]] || exit 1
        touch requested-entitlements ;;
esac
touch "signed-$id"
FAKE
cat >bin/xcodebuild <<'FAKE'
#!/bin/bash
set -eu
touch called-xcode
[[ -f requested-entitlements && -z ${ASC_PRIVATE_KEY_BASE64:-} ]] || exit 1
[[ $1 == -exportArchive && $2 == -allowProvisioningUpdates ]] || exit 1
while [[ $# -gt 0 ]]; do
    case "$1" in
        -archivePath) archive=$2 ;;
        -authenticationKeyPath) key=$2 ;;
        -exportOptionsPlist) plist=$2 ;;
        -exportPath) out=$2 ;;
    esac
    shift
done
[[ $(cat "$key") == sample-key ]] || exit 1
printf '%s' "$key" > temporary-key-path
[[ $(plutil -extract destination raw "$plist") == export ]] || exit 1
[[ $(plutil -extract thinning raw "$plist") == '<none>' ]] || exit 1
[[ $(plutil -extract method raw "$plist") == app-store-connect ]] || exit 1
[[ $(plutil -extract manageAppVersionAndBuildNumber raw "$plist") == false ]] || exit 1
if [[ "${XCODE_RESULT:-0}" == 0 ]]; then
    mkdir -p "$out/Payload"
    ditto "$archive/Products/Applications" "$out/Payload"
    ditto -c -k --keepParent "$out/Payload" "$out/Flashpaper.ipa"
fi
exit "${XCODE_RESULT:-0}"
FAKE
cat >bin/xcrun <<'FAKE'
#!/bin/bash
set -eu
[[ $1 == altool && $2 == --upload-package ]] || exit 1
[[ -f verified-com.google.firebase.FirebaseCore && -f verified-com.joeblau.flashpaper && -f verified-com.joeblau.flashpaper.MessagesExtension ]] || exit 1
ipa=$3
[[ -s "$ipa" && -z ${ASC_PRIVATE_KEY_BASE64:-} ]] || exit 1
shift 3
key=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --p8-file-path) key=$2 ;;
    esac
    shift
done
[[ $(cat "$key") == sample-key ]] || exit 1
touch called-altool
FAKE
chmod +x bin/codesign bin/xcodebuild bin/xcrun

expect_rejection() {
    if ./apple/scripts/testflight.sh upload build-42 2>/dev/null; then
        echo "Unexpected success for $1" >&2
        exit 1
    fi
    [[ ! -f called-xcode && ! -f called-altool ]] || exit 1
}
expect_rejection 'missing credentials'
export ASC_ISSUER_ID=example ASC_KEY_ID=example
ASC_PRIVATE_KEY_BASE64=$(printf 'sample-key' | base64)
export ASC_PRIVATE_KEY_BASE64
plutil -replace CFBundleVersion -string 41 "$extension/Info.plist"
expect_rejection 'different extension version'
plutil -replace CFBundleVersion -string 42 "$extension/Info.plist"
plutil -replace CFBundleIdentifier -string com.example "$app/Info.plist"
expect_rejection 'different application'
plutil -replace CFBundleIdentifier -string com.joeblau.flashpaper "$app/Info.plist"
rm -f "$app/GoogleService-Info.plist"
expect_rejection 'missing GoogleService-Info.plist'
plutil -create xml1 "$app/GoogleService-Info.plist"
expect_rejection 'missing DRIVE_DOWNLOAD_KEY'
plutil -insert DRIVE_DOWNLOAD_KEY -string "   " "$app/GoogleService-Info.plist"
expect_rejection 'blank DRIVE_DOWNLOAD_KEY'
plutil -replace DRIVE_DOWNLOAD_KEY -string "AIzaSyFixtureDriveDownloadKey" "$app/GoogleService-Info.plist"
for mode in export upload; do
    rm -f called-altool signed-* verified-*
    ./apple/scripts/testflight.sh "$mode" build-42
    [[ -f verified-com.google.firebase.FirebaseCore && -f verified-com.joeblau.flashpaper && -f verified-com.joeblau.flashpaper.MessagesExtension ]] || exit 1
    [[ -s temporary-key-path && ! -f $(cat temporary-key-path) ]] || exit 1
    if [[ $mode == upload ]]; then
        [[ -f called-altool ]] || exit 1
    else
        [[ ! -f called-altool ]] || exit 1
    fi
done
rm -f called-altool
if BAD_SIGNATURE=com.google.firebase.FirebaseCore ./apple/scripts/testflight.sh upload build-42; then
    echo "Accepted a framework with a mismatched signing identifier" >&2
    exit 1
fi
[[ ! -f called-altool && ! -f $(cat temporary-key-path) ]] || exit 1
result=0
XCODE_RESULT=65 ./apple/scripts/testflight.sh upload build-42 || result=$?
[[ $result == 65 && ! -f called-altool && ! -f $(cat temporary-key-path) ]] || exit 1
echo "TestFlight release checks passed"
