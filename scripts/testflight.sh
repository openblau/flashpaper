#!/bin/bash
# Keep the existing entry point for release jobs.
exec "$(dirname "$0")/../apple/scripts/testflight.sh" "$@"
