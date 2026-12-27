#!/usr/bin/env bash
set -euo pipefail

# Rebuilds the prebuilt iOS binary XCFramework release assets for FlashpaperDeps:
# - 12 untouched official Google-signed Firebase XCFrameworks (Core, Messaging, AppCheck)
# - NearbyCoreAdapter.xcframework (pure C/C++/ObjC++ static framework merging NearbyCommon,
#   abseil, BoringSSL, protobuf, ukey2, and smhasher — zero Swift ABI/compiler coupling)
#
# Usage:
#   ./apple/scripts/build-ios-deps.sh [--firebase 13.3.0] [--nearby <sha>] [--out <dir>] [--sync-package <release-tag>]

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FIREBASE_VERSION="13.3.0"
NEARBY_REVISION="a972054ce945496b8c549a2143f43ebaa6561325"
OUT_DIR="$ROOT/.build/ios-deps"
SYNC_TAG=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --firebase) FIREBASE_VERSION="$2"; shift 2 ;;
    --nearby) NEARBY_REVISION="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    --sync-package) SYNC_TAG="$2"; shift 2 ;;
    -h|--help)
      sed -n '3,11p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

WORK=$(mktemp -d "${TMPDIR:-/tmp}/flashpaper-ios-deps.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$OUT_DIR"
ZIPS_DIR="$OUT_DIR/zips"
rm -rf "$ZIPS_DIR"
mkdir -p "$ZIPS_DIR"

echo "==> Downloading Firebase $FIREBASE_VERSION official XCFrameworks"
FB_URL="https://github.com/firebase/firebase-ios-sdk/releases/download/${FIREBASE_VERSION}/Firebase.zip"
curl -fL --retry 3 --retry-delay 5 -o "$WORK/Firebase.zip" "$FB_URL"

FIREBASE_FRAMEWORKS=(
  "Firebase/FirebaseAnalytics/FBLPromises.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseCore.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseCoreInternal.xcframework"
  "Firebase/FirebaseAnalytics/FirebaseInstallations.xcframework"
  "Firebase/FirebaseAnalytics/GoogleUtilities.xcframework"
  "Firebase/FirebaseAnalytics/nanopb.xcframework"
  "Firebase/FirebaseMessaging/FirebaseMessaging.xcframework"
  "Firebase/FirebaseMessaging/GoogleDataTransport.xcframework"
  "Firebase/FirebaseAppCheck/AppCheckCore.xcframework"
  "Firebase/FirebaseAppCheck/FirebaseAppCheck.xcframework"
  "Firebase/FirebaseAppCheck/FirebaseAppCheckInterop.xcframework"
  "Firebase/FirebaseAppCheck/RecaptchaInterop.xcframework"
)

mkdir -p "$WORK/firebase"
for rel in "${FIREBASE_FRAMEWORKS[@]}"; do
  unzip -q "$WORK/Firebase.zip" "${rel}/*" -d "$WORK/firebase"
  name=$(basename "$rel")
  ditto -c -k --sequesterRsrc --keepParent "$WORK/firebase/$rel" "$ZIPS_DIR/${name}.zip"
done

echo "==> Cloning google/nearby @ $NEARBY_REVISION"
mkdir -p "$WORK/nearby"
git -C "$WORK/nearby" init -q
git -C "$WORK/nearby" remote add origin https://github.com/google/nearby.git
git -C "$WORK/nearby" fetch --depth 1 origin "$NEARBY_REVISION"
git -C "$WORK/nearby" checkout -q FETCH_HEAD
# Nearby's Swift package references sources in its pinned third_party submodules.
git -C "$WORK/nearby" submodule update --init --depth 1 --jobs 4

build_nearby_slice() {
  local destination="$1"
  local derived="$2"
  echo "==> Building NearbyCoreAdapter for $destination"
  (
    cd "$WORK/nearby"
    xcodebuild build \
      -scheme NearbyConnections \
      -destination "$destination" \
      -configuration Release \
      -derivedDataPath "$derived" \
      -clonedSourcePackagesDirPath "$WORK/SourcePackages" \
      COMPILER_INDEX_STORE_ENABLE=NO \
      DEBUG_INFORMATION_FORMAT=dwarf \
      ARCHS=arm64 \
      ONLY_ACTIVE_ARCH=NO \
      -quiet
  )
}

build_nearby_slice "generic/platform=iOS" "$WORK/dd-ios"
build_nearby_slice "generic/platform=iOS Simulator" "$WORK/dd-sim"

package_nearby_framework() {
  local slice="$1"
  local platform="$2"
  local products="$3"
  local fw="$WORK/frameworks/$slice/NearbyCoreAdapter.framework"
  mkdir -p "$fw/Headers" "$fw/Modules"

  libtool -static -o "$fw/NearbyCoreAdapter" \
    "$products/NearbyCoreAdapter.o" \
    "$products/NearbyCommon.o" \
    "$products/abseil.o" \
    "$products/openssl_grpc.o" \
    "$products/protobuf.o" \
    "$products/protobuf-utf8.o" \
    "$products/smhasher.o" \
    "$products/ukey2.o"

  strip -S "$fw/NearbyCoreAdapter"

  cp "$WORK/nearby/connections/swift/NearbyCoreAdapter/Sources/Public/NearbyCoreAdapter/"*.h "$fw/Headers/"
  cp "$products/abseil_abseil.bundle/PrivacyInfo.xcprivacy" "$fw/PrivacyInfo.xcprivacy"

  cat > "$fw/Modules/module.modulemap" <<'EOF'
framework module NearbyCoreAdapter {
  umbrella header "NearbyCoreAdapter.h"
  exclude header "GNCException.h"
  export *
  module * { export * }
  link "c++"
  link framework "CoreBluetooth"
  link framework "CoreLocation"
  link framework "Foundation"
  link framework "Network"
  link framework "NetworkExtension"
  link framework "Security"
  link framework "SystemConfiguration"
  link framework "UIKit"
}
EOF

  cat > "$fw/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleDevelopmentRegion</key>
  <string>en</string>
  <key>CFBundleExecutable</key>
  <string>NearbyCoreAdapter</string>
  <key>CFBundleIdentifier</key>
  <string>com.google.nearby.NearbyCoreAdapter</string>
  <key>CFBundleInfoDictionaryVersion</key>
  <string>6.0</string>
  <key>CFBundleName</key>
  <string>NearbyCoreAdapter</string>
  <key>CFBundlePackageType</key>
  <string>FMWK</string>
  <key>CFBundleShortVersionString</key>
  <string>1.0</string>
  <key>CFBundleSupportedPlatforms</key>
  <array>
    <string>$platform</string>
  </array>
  <key>CFBundleVersion</key>
  <string>1</string>
  <key>MinimumOSVersion</key>
  <string>15.0</string>
</dict>
</plist>
EOF
}

package_nearby_framework iphoneos iPhoneOS "$WORK/dd-ios/Build/Products/Release-iphoneos"
package_nearby_framework iphonesimulator iPhoneSimulator "$WORK/dd-sim/Build/Products/Release-iphonesimulator"

xcodebuild -create-xcframework \
  -framework "$WORK/frameworks/iphoneos/NearbyCoreAdapter.framework" \
  -framework "$WORK/frameworks/iphonesimulator/NearbyCoreAdapter.framework" \
  -output "$WORK/NearbyCoreAdapter.xcframework"

ditto -c -k --sequesterRsrc --keepParent \
  "$WORK/NearbyCoreAdapter.xcframework" \
  "$ZIPS_DIR/NearbyCoreAdapter.xcframework.zip"

CHECKSUMS_FILE="$OUT_DIR/checksums.txt"
: > "$CHECKSUMS_FILE"
for z in "$ZIPS_DIR"/*.zip; do
  sum=$(swift package compute-checksum "$z")
  printf '%s  %s\n' "$sum" "$(basename "$z")" | tee -a "$CHECKSUMS_FILE"
done

if [[ -n "$SYNC_TAG" ]]; then
  PKG="$ROOT/apple/Packages/FlashpaperDeps"
  rm -rf "$PKG/Sources/NearbyConnections"
  mkdir -p "$PKG/Sources/NearbyConnections"
  cp -R "$WORK/nearby/connections/swift/NearbyConnections/Sources/"* "$PKG/Sources/NearbyConnections/"
  cp "$WORK/nearby/LICENSE" "$PKG/LICENSE-NearbyConnections"
  chmod -R u+w "$PKG/Sources/NearbyConnections"

  BASE_URL="https://github.com/openblau/flashpaper/releases/download/${SYNC_TAG}"
  python3 - "$CHECKSUMS_FILE" "$PKG/Package.swift" "$BASE_URL" "$FIREBASE_VERSION" "$NEARBY_REVISION" <<'PY'
import re, sys
from pathlib import Path

checksums = {}
for line in Path(sys.argv[1]).read_text().splitlines():
    digest, filename = line.split()
    name = filename.removesuffix(".xcframework.zip")
    checksums[name] = digest

pkg_path = Path(sys.argv[2])
base_url, fb_ver, nearby_rev = sys.argv[3], sys.argv[4], sys.argv[5]
text = pkg_path.read_text()

text = re.sub(r'(// Firebase: ).*', rf'\g<1>{fb_ver}', text)
text = re.sub(r'(// Nearby: ).*', rf'\g<1>{nearby_rev}', text)
for name, digest in checksums.items():
    pattern = rf'(\.binaryTarget\(\s*name:\s*"{re.escape(name)}",\s*url:\s*")[^"]+(",\s*checksum:\s*")[^"]+("\s*\))'
    repl = rf'\g<1>{base_url}/{name}.xcframework.zip\g<2>{digest}\g<3>'
    text, count = re.subn(pattern, repl, text)
    if count != 1:
        raise SystemExit(f"Expected 1 binaryTarget replacement for {name}, got {count}")

pkg_path.write_text(text)
PY
  echo "==> Synced $PKG/Sources/NearbyConnections and updated $PKG/Package.swift for tag $SYNC_TAG"
fi

echo "==> Done! Release assets written to $ZIPS_DIR"
