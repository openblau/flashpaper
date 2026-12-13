#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."

usage() {
    echo "Usage: $0 next-tag | archive build-N" >&2
    exit 2
}

tag_pattern='^build-([1-9][0-9]*)$'
case "${1:-}" in
    next-tag) [[ $# == 1 ]] || usage ;;
    archive)
        [[ $# == 2 && $2 =~ $tag_pattern ]] || usage
        build="${BASH_REMATCH[1]}"
        ;;
    *) usage ;;
esac

project=(-project apple/Flashpaper.xcodeproj -scheme Flashpaper -configuration Release -destination generic/platform=iOS)
settings=$(xcodebuild "${project[@]}" -showBuildSettings -json)

if [[ $1 == next-tag ]]; then
    # The project records the last build before numbered tags began.
    last=$(plutil -extract 0.buildSettings.CURRENT_PROJECT_VERSION raw - <<< "$settings")
    tags=$(git tag --list 'build-*')
    while IFS= read -r tag; do
        if [[ $tag =~ $tag_pattern ]] && (( BASH_REMATCH[1] > last )); then
            last="${BASH_REMATCH[1]}"
        fi
    done <<< "$tags"
    echo "build-$((last + 1))"
    exit 0
fi

# Only override the build number. The release version belongs to the project.
version=$(plutil -extract 0.buildSettings.MARKETING_VERSION raw - <<< "$settings")
archive="$PWD/.build/testflight/$2.xcarchive"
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
