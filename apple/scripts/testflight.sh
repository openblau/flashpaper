#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."

usage() {
    echo "Usage: $0 next-tag | archive build-N | verify build-N" >&2
    exit 2
}

case "${1:-}" in
    next-tag) [[ $# == 1 ]] || usage; exec ./scripts/mobile-build.sh next-tag ;;
    archive|verify)
        [[ $# == 2 ]] || usage
        build=$(./scripts/mobile-build.sh number "$2")
        ;;
    *) usage ;;
esac

project=(-project apple/Flashpaper.xcodeproj -scheme Flashpaper -configuration Release -destination generic/platform=iOS)
# Check the built products against the Android version, without overriding the
# marketing version in either Xcode target.
version=$(./scripts/mobile-build.sh version)
archive="$PWD/.build/testflight/$2.xcarchive"
if [[ $1 == verify ]]; then
    archive="$PWD/.build/verification/$2.xcarchive"
    project+=(CODE_SIGNING_ALLOWED=NO)
fi
xcodebuild "${project[@]}" -archivePath "$archive" CURRENT_PROJECT_VERSION="$build" archive
app="$archive/Products/Applications/Flashpaper.app"
for bundle in "$app" "$app/PlugIns/FlashpaperMessages.appex"; do
    info="$bundle/Info.plist"
    if [[ ! -f "$info" ||
          $(plutil -extract CFBundleShortVersionString raw "$info") != "$version" ||
          $(plutil -extract CFBundleVersion raw "$info") != "$build" ]]; then
        echo "Missing or mismatched ${bundle##*/}. Expected $version ($build)." >&2
        exit 1
    fi
done
echo "Archived Flashpaper $version ($build) at $archive"
