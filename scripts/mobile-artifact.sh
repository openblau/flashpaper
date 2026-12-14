#!/usr/bin/env bash
# GitHub artifacts in this public repository are visible to anyone with read access.
set -euo pipefail
umask 077
if [[ $# != 3 || ! -s "$2" || -e "$3" ]]; then
  echo "Usage: $0 encrypt|decrypt existing-input new-output" >&2
  exit 2
fi
case "$1" in
  encrypt) mode=(--symmetric --cipher-algo AES256 --compress-algo none) ;;
  decrypt) mode=(--decrypt) ;;
  *) exit 2 ;;
esac
: "${ARTIFACT_PASSWORD:?Missing ARTIFACT_PASSWORD}"
gnupg_home=$(mktemp -d "${TMPDIR:-/tmp}/flashpaper-gpg.XXXXXXXX")
chmod 700 "$gnupg_home"
trap 'rm -rf "$gnupg_home"' EXIT
printf '%s\n' "$ARTIFACT_PASSWORD" | gpg --homedir "$gnupg_home" --no-options --no-greeting \
  --batch --yes --no-symkey-cache --pinentry-mode loopback --passphrase-fd 0 \
  --output "$3" "${mode[@]}" -- "$2"
