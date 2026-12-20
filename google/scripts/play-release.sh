#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GOOGLE_DIR="$ROOT_DIR/google"
BUILD_OUT="$ROOT_DIR/.build/play"
MOBILE="$ROOT_DIR/scripts/mobile-build.sh"

usage() {
  cat <<EOF
Usage:
  $(basename "$0") next-tag
  $(basename "$0") bundle <build-N>
  $(basename "$0") sign <build-N>
EOF
  exit 1
}

bundle_aab() {
  local tag="${1:-}"
  shift || true
  # Keep historical android-build-N tags usable for local rebuilds.
  local version_code version_name
  version_code=$("$MOBILE" number "${tag#android-}")
  version_name=$("$MOBILE" version)

  mkdir -p "$BUILD_OUT"
  echo "Building Flashpaper Android AAB $version_name ($version_code) from tag $tag..."
  (
    cd "$GOOGLE_DIR"
    ./gradlew :app:bundleRelease "$@" \
      -PFLASHPAPER_VERSION_CODE="$version_code" \
      -PFLASHPAPER_VERSION_NAME="$version_name"
  )

  local aab_src="$GOOGLE_DIR/app/build/outputs/bundle/release/app-release.aab"
  local aab_dst="$BUILD_OUT/flashpaper-${version_name}-${version_code}.aab"
  local manifest="$GOOGLE_DIR/app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml"
  if ! grep -Fq 'package="com.joeblau.flashpaper"' "$manifest" ||
     ! grep -Fq "android:versionName=\"$version_name\"" "$manifest" ||
     ! grep -Fq "android:versionCode=\"$version_code\"" "$manifest"; then
    echo "Unexpected Android release manifest. Expected com.joeblau.flashpaper $version_name ($version_code)." >&2
    exit 1
  fi
  if grep -Fq 'android:name="com.android.vending.BILLING"' "$manifest"; then
    echo "Flashpaper is free. Remove the Play Billing permission before uploading." >&2
    exit 1
  fi
  unzip -tq "$aab_src" >/dev/null
  cp "$aab_src" "$aab_dst"
  echo "Verified AAB written to $aab_dst (versionName=$version_name, versionCode=$version_code)"
}

sign_aab() {
  local code version input output
  code=$("$MOBILE" number "${1:-}")
  version=$("$MOBILE" version)
  input="$BUILD_OUT/flashpaper-$version-$code.aab"
  output="$BUILD_OUT/flashpaper-$version-$code-signed.aab"
  [[ -s "$input" ]] || { echo "Build $input before signing." >&2; exit 1; }
  : "${PLAY_UPLOAD_KEYSTORE:?Set the path to the Play upload keystore}"
  : "${PLAY_UPLOAD_ALIAS:?Set the upload key alias}"
  : "${PLAY_STORE_PASSWORD:?Set the keystore password}"
  : "${PLAY_KEY_PASSWORD:?Set the upload key password}"
  : "${PLAY_UPLOAD_CERT_SHA256:?Set the expected Play upload certificate SHA-256}"
  if [[ "${PLAY_UPLOAD_KEYSTORE##*/}" == debug.keystore || "$PLAY_UPLOAD_ALIAS" == androiddebugkey ]]; then
    echo "A debug key cannot be used for Play uploads." >&2
    exit 1
  fi
  local expected actual certificate
  expected=$(printf '%s' "$PLAY_UPLOAD_CERT_SHA256" | tr -d ':[:space:]' | tr '[:lower:]' '[:upper:]')
  if [[ ! $expected =~ ^[0-9A-F]{64}$ ]]; then
    echo "PLAY_UPLOAD_CERT_SHA256 must be a SHA-256 certificate fingerprint." >&2
    exit 1
  fi
  certificate=$(keytool -list -v -keystore "$PLAY_UPLOAD_KEYSTORE" -alias "$PLAY_UPLOAD_ALIAS" \
    -storepass:env PLAY_STORE_PASSWORD)
  actual=$(printf '%s\n' "$certificate" | sed -n 's/^[[:space:]]*SHA256:[[:space:]]*//p' | head -n 1 \
    | tr -d ':[:space:]' | tr '[:lower:]' '[:upper:]')
  if [[ $actual != "$expected" ]]; then
    echo "The supplied keystore is not the intended Play upload identity." >&2
    exit 1
  fi
  # Sign the tested bundle without rebuilding it or passing passwords as arguments.
  local staging
  staging=$(mktemp -d "$BUILD_OUT/.signing.XXXXXXXX")
  jarsigner -keystore "$PLAY_UPLOAD_KEYSTORE" -storepass:env PLAY_STORE_PASSWORD \
    -keypass:env PLAY_KEY_PASSWORD -signedjar "$staging/bundle.aab" "$input" "$PLAY_UPLOAD_ALIAS"
  jarsigner -verify -strict -keystore "$PLAY_UPLOAD_KEYSTORE" -storepass:env PLAY_STORE_PASSWORD \
    "$staging/bundle.aab" "$PLAY_UPLOAD_ALIAS"
  mv "$staging/bundle.aab" "$output"
  rmdir "$staging"
  echo "Verified upload bundle written to $output"
}

case "${1:-}" in
  next-tag) exec "$MOBILE" next-tag ;;
  bundle) shift; bundle_aab "$@" ;;
  sign) sign_aab "${2:-}" ;;
  *) usage ;;
esac
