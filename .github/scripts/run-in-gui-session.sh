#!/bin/bash
# Mini Cluster runners are launch daemons. XCTest needs the same user's Aqua
# session to contact testmanagerd. Submit a one-shot job without sudo.
set -euo pipefail
if [[ $(launchctl managername) == Aqua ]]; then exec "$@"; fi
domain="gui/$(id -u)"
launchctl print "$domain" >/dev/null || { echo "::error::Runner needs a GUI login for XCTest"; exit 1; }

umask 077
work=$(mktemp -d "${RUNNER_TEMP:?}/flashpaper-gui.XXXXXX")
label="com.joeblau.flashpaper.ci.$GITHUB_RUN_ID.$GITHUB_RUN_ATTEMPT.$$"
# shellcheck disable=SC2329  # Invoked by the EXIT trap.
cleanup() {
  launchctl bootout "$domain/$label" >/dev/null 2>&1 || true
  if [[ -n ${tail_pid:-} ]]; then kill "$tail_pid" 2>/dev/null || true; fi
  rm -rf "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Pass only the build settings needed by the simulator, never the runner's
# token or the rest of the Actions environment.
{
  printf 'cd %q || exit 1\n' "$PWD"
  printf 'export PATH=%q RUNNER_TEMP=%q GITHUB_RUN_ID=%q GITHUB_RUN_ATTEMPT=%q CI=true\n' \
    "$PATH" "$RUNNER_TEMP" "$GITHUB_RUN_ID" "$GITHUB_RUN_ATTEMPT"
  printf 'export DEVELOPER_DIR=%q\n' "$(xcode-select -p)"
  printf '%q ' "$@"
  printf '\necho $? > %q\n' "$work/status.tmp"
  printf 'mv %q %q\n' "$work/status.tmp" "$work/status"
} > "$work/job.sh"
touch "$work/output.log"
/usr/libexec/PlistBuddy \
  -c "Add :Label string $label" \
  -c "Add :ProgramArguments array" \
  -c "Add :ProgramArguments:0 string /bin/bash" \
  -c "Add :ProgramArguments:1 string $work/job.sh" \
  -c "Add :StandardOutPath string $work/output.log" \
  -c "Add :StandardErrorPath string $work/output.log" \
  -c "Add :RunAtLoad bool true" \
  -c "Add :ProcessType string Interactive" "$work/job.plist" >/dev/null
launchctl bootstrap "$domain" "$work/job.plist"
tail -n +1 -f "$work/output.log" &
tail_pid=$!
while [[ ! -f "$work/status" ]]; do
  sleep 1
  if ! launchctl print "$domain/$label" >/dev/null 2>&1 && [[ ! -f "$work/status" ]]; then
    echo "::error::Simulator session stopped without returning a status"
    exit 1
  fi
done
sleep 1
exit "$(cat "$work/status")"
