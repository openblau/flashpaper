#!/usr/bin/env bash
# Shared release numbering. Never create a tag or change either project here.
set -euo pipefail
cd "$(dirname "$0")/.."

build_number() {
    if [[ $1 =~ ^build-([1-9][0-9]{0,9})$ ]] && (( BASH_REMATCH[1] <= 2100000000 )); then
        echo "${BASH_REMATCH[1]}"
    else
        echo "Expected build-N with N between 1 and 2100000000. Got $1" >&2
        return 1
    fi
}

case "${1:-}" in
    next-tag)
        # Include historical Android-only tags and both pre-tag build numbers.
        last=$(sed -n 's/^FLASHPAPER_VERSION_CODE=//p' google/gradle.properties)
        [[ $last =~ ^[1-9][0-9]*$ ]]
        while read -r number; do
            if (( number > last )); then last=$number; fi
        done < <(awk '/CURRENT_PROJECT_VERSION = [0-9]+;/ {print $3+0}' apple/Flashpaper.xcodeproj/project.pbxproj)
        tags=$(git tag --list 'build-*' 'android-build-*')
        while read -r tag; do
            if [[ $tag =~ ^(android-)?build-([1-9][0-9]*)$ ]] && (( BASH_REMATCH[2] > last )); then
                last="${BASH_REMATCH[2]}"
            fi
        done <<< "$tags"
        next=$(build_number "build-$((last + 1))")
        echo "build-$next"
        ;;
    number) build_number "${2:-}" ;;
    version)
        version=$(sed -n 's/^FLASHPAPER_VERSION_NAME=//p' google/gradle.properties)
        [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Invalid release version" >&2; exit 1; }
        echo "$version"
        ;;
    *) echo "Usage: $0 next-tag | number build-N | version" >&2; exit 2 ;;
esac
