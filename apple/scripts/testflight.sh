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
check_bundle "$app" com.joeblau.flashpaper
check_bundle "$app/PlugIns/FlashpaperMessages.appex" com.joeblau.flashpaper.MessagesExtension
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
codesign --force --sign - --generate-entitlement-der \
    --entitlements apple/Flashpaper/SupportingFiles/Flashpaper.entitlements "$app"

options="$work/ExportOptions.plist"
plutil -create xml1 "$options"
plutil -insert method -string app-store-connect "$options"
plutil -insert destination -string export "$options"
plutil -insert thinning -string '<none>' "$options"
plutil -insert manageAppVersionAndBuildNumber -bool NO "$options"
plutil -insert teamID -string K78G42H4U2 "$options"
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

if [[ $1 == upload ]]; then
    ipa="$export_dir/Flashpaper.ipa"
    [[ -s "$ipa" ]] || { echo "Expected exported IPA at $ipa" >&2; exit 1; }
    xcrun altool --upload-package "$ipa" \
        --api-key "$ASC_KEY_ID" --api-issuer "$ASC_ISSUER_ID" \
        --p8-file-path "$work/key.p8"
fi
