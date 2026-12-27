#!/bin/bash
# Xcode distributes the Metal compiler separately. It can be absent after
# Xcode updates even when the iOS SDK and simulator runtime are installed.
set -euo pipefail
xcodebuild -version
if ! xcrun metal --version; then
    xcodebuild -downloadComponent MetalToolchain
    xcrun metal --version
fi
