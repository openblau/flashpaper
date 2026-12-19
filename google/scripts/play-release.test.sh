#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d "${TMPDIR:-/tmp}/flashpaper-play-signing.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{google/scripts,scripts}
cp google/scripts/play-release.sh "$tmp/google/scripts/"
cp scripts/mobile-build.sh "$tmp/scripts/"
cp google/gradle.properties "$tmp/google/"
cd "$tmp"

for identity in intended other; do
  keytool -genkeypair -alias upload -keyalg RSA -keysize 2048 -validity 2 \
    -dname "CN=Synthetic $identity" -keystore "$identity.jks" -storetype PKCS12 \
    -storepass fixture-password -keypass fixture-password >/dev/null 2>&1
done
fingerprint=$(keytool -exportcert -rfc -alias upload -keystore intended.jks \
  -storepass fixture-password | openssl x509 -noout -fingerprint -sha256 | cut -d= -f2)
export PLAY_UPLOAD_ALIAS=upload
export PLAY_STORE_PASSWORD=fixture-password
export PLAY_KEY_PASSWORD=fixture-password
export PLAY_UPLOAD_CERT_SHA256
PLAY_UPLOAD_CERT_SHA256=$(printf '%s' "$fingerprint" | tr -d ':' | tr '[:upper:]' '[:lower:]')

version=$(./scripts/mobile-build.sh version)
input=".build/play/flashpaper-$version-42.aab"
output=".build/play/flashpaper-$version-42-signed.aab"
mkdir -p .build/play fixture/META-INF
printf 'Manifest-Version: 1.0\nCreated-By: synthetic test\n' > fixture/META-INF/MANIFEST.MF
printf 'synthetic bundle\n' > fixture/base
jar --create --file "$input" -C fixture .

if PLAY_UPLOAD_KEYSTORE="$tmp/other.jks" ./google/scripts/play-release.sh sign build-42 2>/dev/null; then
  echo "Accepted a synthetic key with the wrong certificate" >&2
  exit 1
fi
[[ ! -e "$output" ]] || { echo "Wrong key produced a signed bundle" >&2; exit 1; }

if PLAY_UPLOAD_CERT_SHA256=invalid PLAY_UPLOAD_KEYSTORE="$tmp/intended.jks" \
  ./google/scripts/play-release.sh sign build-42 2>/dev/null; then
  echo "Accepted a malformed certificate fingerprint" >&2
  exit 1
fi
[[ ! -e "$output" ]] || { echo "Invalid fingerprint produced a signed bundle" >&2; exit 1; }

PLAY_UPLOAD_KEYSTORE="$tmp/intended.jks" ./google/scripts/play-release.sh sign build-42
[[ -s "$output" ]] || { echo "Expected a signed synthetic bundle" >&2; exit 1; }
echo "Android signing identity checks passed"
