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
mkdir -p "$extension"
for bundle in "$app" "$extension"; do
    id=com.joeblau.flashpaper
    if [[ $bundle == "$extension" ]]; then id+=.MessagesExtension; fi
    plutil -create xml1 "$bundle/Info.plist"
    plutil -insert CFBundleIdentifier -string "$id" "$bundle/Info.plist"
    plutil -insert CFBundleVersion -string 42 "$bundle/Info.plist"
    plutil -insert CFBundleShortVersionString -string "$(./scripts/mobile-build.sh version)" "$bundle/Info.plist"
done
cat >bin/codesign <<'FAKE'
#!/bin/bash
set -eu
[[ "$*" == *"--entitlements apple/Flashpaper/SupportingFiles/Flashpaper.entitlements"* ]]
touch requested-entitlements
FAKE
cat >bin/xcodebuild <<'FAKE'
#!/bin/bash
set -eu
touch called-xcode
[[ -f requested-entitlements && -z ${ASC_PRIVATE_KEY_BASE64:-} ]]
[[ $1 == -exportArchive && $2 == -allowProvisioningUpdates ]]
while [[ $# -gt 0 ]]; do
    case "$1" in
        -authenticationKeyPath) key=$2 ;;
        -exportOptionsPlist) plist=$2 ;;
        -exportPath) out=$2 ;;
    esac
    shift
done
[[ $(cat "$key") == sample-key ]]
printf '%s' "$key" > temporary-key-path
[[ $(plutil -extract destination raw "$plist") == export ]]
[[ $(plutil -extract thinning raw "$plist") == '<none>' ]]
[[ $(plutil -extract method raw "$plist") == app-store-connect ]]
[[ $(plutil -extract manageAppVersionAndBuildNumber raw "$plist") == false ]]
if [[ "${XCODE_RESULT:-0}" == 0 ]]; then
    mkdir -p "$out"
    printf 'fake-ipa' > "$out/Flashpaper.ipa"
fi
exit "${XCODE_RESULT:-0}"
FAKE
cat >bin/xcrun <<'FAKE'
#!/bin/bash
set -eu
[[ $1 == altool && $2 == --upload-package ]]
ipa=$3
[[ -s "$ipa" && -z ${ASC_PRIVATE_KEY_BASE64:-} ]]
shift 3
key=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --p8-file-path) key=$2 ;;
    esac
    shift
done
[[ $(cat "$key") == sample-key ]]
touch called-altool
FAKE
chmod +x bin/codesign bin/xcodebuild bin/xcrun

expect_rejection() {
    if ./apple/scripts/testflight.sh upload build-42 2>/dev/null; then
        echo "Unexpected success for $1" >&2
        exit 1
    fi
    [[ ! -f called-xcode && ! -f called-altool ]]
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
for mode in export upload; do
    rm -f called-altool
    ./apple/scripts/testflight.sh "$mode" build-42
    [[ -s temporary-key-path && ! -f $(cat temporary-key-path) ]]
    if [[ $mode == upload ]]; then
        [[ -f called-altool ]]
    else
        [[ ! -f called-altool ]]
    fi
done
rm -f called-altool
result=0
XCODE_RESULT=65 ./apple/scripts/testflight.sh upload build-42 || result=$?
[[ $result == 65 && ! -f called-altool && ! -f $(cat temporary-key-path) ]]
echo "TestFlight release checks passed"
