#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."

usage() {
    echo "Usage: $0 next-tag | {archive|verify|export|upload} build-N" >&2
    exit 2
}

case "${1:-}" in
    next-tag) [[ $# == 1 ]] || usage; exec ./scripts/mobile-build.sh next-tag ;;
    archive|verify|export|upload)
        [[ $# == 2 ]] || usage
        build=$(./scripts/mobile-build.sh number "$2")
        ;;
    *) usage ;;
esac

version=$(./scripts/mobile-build.sh version)
archive="$PWD/.build/verification/$2.xcarchive"
if [[ $1 == archive || $1 == verify ]]; then
    project=(-project apple/Flashpaper.xcodeproj -scheme Flashpaper -configuration Release -destination generic/platform=iOS)
    if [[ -n ${RUNNER_TEMP:-} ]]; then
        project+=(-derivedDataPath "$RUNNER_TEMP/DerivedData")
    fi
    if [[ $1 == archive ]]; then
        archive="$PWD/.build/testflight/$2.xcarchive"
    else
        project+=(CODE_SIGNING_ALLOWED=NO)
    fi
    xcodebuild "${project[@]}" -archivePath "$archive" \
        CURRENT_PROJECT_VERSION="$build" COMPILER_INDEX_STORE_ENABLE=NO archive
fi

app="$archive/Products/Applications/Flashpaper.app"
check_bundle() {
    local info="$1/Info.plist"
    if [[ ! -f "$info" ||
          $(plutil -extract CFBundleIdentifier raw "$info") != "$2" ||
          $(plutil -extract CFBundleShortVersionString raw "$info") != "$version" ||
          $(plutil -extract CFBundleVersion raw "$info") != "$build" ]]; then
        echo "Missing or mismatched $2. Expected $version ($build)." >&2
        exit 1
    fi
}
check_drive_download_key() {
    local plist="$1/GoogleService-Info.plist"
    if [[ ! -f "$plist" ]]; then
        echo "Missing GoogleService-Info.plist in $1." >&2
        exit 1
    fi
    local key
    key=$(plutil -extract DRIVE_DOWNLOAD_KEY raw "$plist" 2>/dev/null || true)
    key="${key#"${key%%[![:space:]]*}"}"
    key="${key%"${key##*[![:space:]]}"}"
    if [[ -z "$key" ]]; then
        echo "Missing or empty DRIVE_DOWNLOAD_KEY in $plist." >&2
        exit 1
    fi
}
check_bundle "$app" com.joeblau.flashpaper
check_bundle "$app/PlugIns/FlashpaperMessages.appex" com.joeblau.flashpaper.MessagesExtension
check_drive_download_key "$app"
echo "Verified Flashpaper $version ($build) at $archive"
if [[ $1 == archive || $1 == verify ]]; then
    exit 0
fi

if [[ $1 == upload || -n ${CI:-} || -n ${ASC_PRIVATE_KEY_BASE64:-} ]]; then
    if [[ -z ${ASC_KEY_ID:-} || -z ${ASC_ISSUER_ID:-} || -z ${ASC_PRIVATE_KEY_BASE64:-} ]]; then
        echo "Missing App Store Connect credentials for $1" >&2
        exit 1
    fi
fi

# The upload job receives the unsigned verification archive. Give Xcode the
# app's requested entitlements to preserve when it signs for distribution.
umask 077
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/flashpaper.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
# Xcode can preserve the linker's short identifier on static framework
# stubs during export. Seed each signature with its actual bundle ID first.
for framework in "$app"/Frameworks/*.framework; do
    [[ -d "$framework" ]] || continue
    identifier=$(plutil -extract CFBundleIdentifier raw "$framework/Info.plist")
    codesign --force --sign - --identifier "$identifier" "$framework"
done
codesign --force --sign - "$app/PlugIns/FlashpaperMessages.appex"
codesign --force --sign - --generate-entitlement-der \
    --entitlements apple/Flashpaper/SupportingFiles/Flashpaper.entitlements "$app"

team=K78G42H4U2
options="$work/ExportOptions.plist"
plutil -create xml1 "$options"
plutil -insert method -string app-store-connect "$options"
plutil -insert destination -string export "$options"
plutil -insert thinning -string '<none>' "$options"
plutil -insert manageAppVersionAndBuildNumber -bool NO "$options"
plutil -insert teamID -string "$team" "$options"
plutil -insert signingStyle -string automatic "$options"
plutil -insert uploadSymbols -bool YES "$options"

export_dir="$PWD/.build/testflight/$1-$2"
rm -rf "$export_dir"
args=(-exportArchive -allowProvisioningUpdates -archivePath "$archive" -exportOptionsPlist "$options"
      -exportPath "$export_dir")
if [[ -n ${ASC_PRIVATE_KEY_BASE64:-} ]]; then
    printf '%s' "$ASC_PRIVATE_KEY_BASE64" | base64 -D > "$work/key.p8"
    unset ASC_PRIVATE_KEY_BASE64
    args+=(-authenticationKeyPath "$work/key.p8" -authenticationKeyID "$ASC_KEY_ID"
           -authenticationKeyIssuerID "$ASC_ISSUER_ID")
fi
xcodebuild "${args[@]}"

ipa="$export_dir/Flashpaper.ipa"
[[ -s "$ipa" ]] || { echo "Expected exported IPA at $ipa" >&2; exit 1; }
ditto -x -k "$ipa" "$work/export"
signed_app="$work/export/Payload/Flashpaper.app"
check_bundle "$signed_app" com.joeblau.flashpaper
check_bundle "$signed_app/PlugIns/FlashpaperMessages.appex" com.joeblau.flashpaper.MessagesExtension
check_drive_download_key "$signed_app"
# A linker-generated identifier can pass the signature's own requirement
# while failing App Store validation (90035). Check against Info.plist.
for bundle in "$signed_app" "$signed_app"/PlugIns/*.appex "$signed_app"/Frameworks/*.framework; do
    [[ -d "$bundle" ]] || continue
    identifier=$(plutil -extract CFBundleIdentifier raw "$bundle/Info.plist")
    if ! codesign --verify --strict -R="identifier \"$identifier\" and anchor apple generic and certificate leaf[subject.OU] = \"$team\"" "$bundle"; then
        codesign -dvvv "$bundle" >&2 || true
        exit 1
    fi
done

if [[ $1 == upload ]]; then
    xcrun altool --upload-package "$ipa" \
        --api-key "$ASC_KEY_ID" --api-issuer "$ASC_ISSUER_ID" \
        --p8-file-path "$work/key.p8"
fi
