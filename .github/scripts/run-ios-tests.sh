#!/bin/bash
# Each job owns its simulator and derived data, even when another runner is
# testing on the same Mac. Never boot or erase a pre-existing device.
set -euo pipefail
: "${RUNNER_TEMP:?}"
read -r runtime device_type < <(xcrun simctl list runtimes -j | jq -er '
  [.runtimes[] | select(.isAvailable and (.name | startswith("iOS "))) |
    .identifier as $runtime | .supportedDeviceTypes[] |
    select(.name | startswith("iPhone")) | [$runtime, .identifier]] | last | @tsv')
simulator=$(xcrun simctl create "Flashpaper-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT" "$device_type" "$runtime")
trap 'xcrun simctl delete "$simulator"' EXIT
args=(-project apple/Flashpaper.xcodeproj -scheme Flashpaper
      -destination "platform=iOS Simulator,id=$simulator" -configuration Debug
      -derivedDataPath "$RUNNER_TEMP/DerivedData" -enableCodeCoverage NO)
xcodebuild build-for-testing "${args[@]}" COMPILER_INDEX_STORE_ENABLE=NO
xcrun simctl bootstatus "$simulator" -b
xcodebuild test-without-building "${args[@]}" -parallel-testing-enabled NO \
  -test-timeouts-enabled YES -default-test-execution-time-allowance 180
