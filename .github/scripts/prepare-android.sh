#!/bin/bash
# The minis share a Homebrew SDK between runner services. Install Flashpaper's
# platform and build tools in this job only, using the machine's existing licenses.
set -euo pipefail
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"
export ANDROID_USER_HOME="$RUNNER_TEMP/android-user"
export ANDROID_HOME="$RUNNER_TEMP/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
mkdir -p "$ANDROID_HOME" "$ANDROID_USER_HOME"
cp -R "$sdk/licenses" "$ANDROID_HOME/"
sdkmanager --sdk_root="$ANDROID_HOME" 'platforms;android-36' 'build-tools;35.0.0' </dev/null
test -s "$ANDROID_HOME/platforms/android-36/android.jar"
test -x "$ANDROID_HOME/build-tools/35.0.0/aapt2"
{
  echo "ANDROID_HOME=$ANDROID_HOME"
  echo "ANDROID_SDK_ROOT=$ANDROID_HOME"
  echo "ANDROID_USER_HOME=$ANDROID_USER_HOME"
  echo "GRADLE_USER_HOME=$RUNNER_TEMP/gradle"
} >> "$GITHUB_ENV"
