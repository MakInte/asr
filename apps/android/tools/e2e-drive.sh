#!/usr/bin/env bash
# The drive test: a crew truck's shift against the dev stack, with the emulator's GPS driven like a car.
#
#   yard → 45 mph → stop sign → north → Elm Street, slowing: an urgent voice report of a wire down, parked at
#   it, read back and confirmed → the same hazard by hand is a duplicate; a tree on the line is new →
#   dispatch's roadblock alert and work order reach the phone's stream → away at 35 mph, the tree falls
#   behind → the server's trail, faults and patrol coverage
#
# 1. Starts the dev stack (deploy/up.sh) with the stub pinned to `hazard-urgent`, unless --no-stack.
# 2. Turns the dev realm's password-grant client on for the dispatcher (deploy/dev-cli.sh; off again at exit).
# 3. Runs the host's drive controller (tools/drive/controller.py) on :8099: the car's GPS through the
#    emulator console, the dispatcher (`supervisor`), and the server-side checks.
# 4. `adb reverse` 8088 (the stack) and 8099 (the controller), and runs capture-sdk's e2e/DriveEndToEndTest
#    alone. The timeline is in logcat (tag System.out, "DriveE2E"); the measurements in build/drive-report.json.
#
# Needs: Docker, an emulator (the GPS is driven through its console, so not a physical phone; ANDROID_SERIAL
# picks one), tools/fetch-models.sh and tools/make-kws-fixtures.sh run once, and uv.
# Usage (from apps/android): tools/e2e-drive.sh [--no-stack]
set -euo pipefail
cd "$(dirname "$0")/.."
android=$(pwd)
repo=$(cd ../.. && pwd)
export FV_STUB_ROTATION=hazard-urgent

if [[ "${1:-}" != "--no-stack" ]]; then
  "$repo/deploy/up.sh"
fi
env_file="$repo/deploy/.env"
[[ -f "$env_file" ]] || { echo "no deploy/.env: run deploy/up.sh once" >&2; exit 1; }
password=$(grep -E '^FV_DEV_PASSWORD=' "$env_file" | cut -d= -f2-)
port=$(grep -E '^FV_HTTP_PORT=' "$env_file" | cut -d= -f2 || true); port=${port%%[[:space:]#]*}; port=${port:-8088}
grep -qE "^FV_PUBLIC_URL=http://localhost:${port}\$" "$env_file" \
  || { echo "FV_PUBLIC_URL in deploy/.env must be http://localhost:${port} (no tunnel) for this test" >&2; exit 1; }
curl -fsS "http://127.0.0.1:${port}/healthz" >/dev/null || { echo "the stack is not answering on :${port}" >&2; exit 1; }
[[ "$(docker compose -f "$repo/deploy/docker-compose.yml" exec -T api printenv FV_STUB_ROTATION)" == hazard-urgent ]] \
  || { echo "the api is not running with FV_STUB_ROTATION=hazard-urgent (run without --no-stack)" >&2; exit 1; }

adb=${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb
command -v adb >/dev/null && adb=$(command -v adb)
serial=${ANDROID_SERIAL:-$("$adb" devices | awk 'NR > 1 && $2 == "device" { print $1; exit }')}
[[ "$serial" == emulator-* ]] || { echo "needs an emulator (its console drives the GPS); got '${serial:-none}'" >&2; exit 1; }
export ANDROID_SERIAL=$serial ADB=$adb

report="$android/build/drive-report.json"
log="$android/build/drive-controller.log"
mkdir -p "$android/build"
rm -f "$report"

ctl_pid=""
cleanup() {
  [[ -n "$ctl_pid" ]] && kill "$ctl_pid" 2>/dev/null || true
  "$adb" reverse --remove tcp:8099 >/dev/null 2>&1 || true
  "$repo/deploy/dev-cli.sh" off >/dev/null || echo "warning: could not turn the dev CLI client off: run deploy/dev-cli.sh off" >&2
}
trap cleanup EXIT
"$repo/deploy/dev-cli.sh" on >/dev/null

uv run --project "$repo/services/api" pytest -q -p no:cacheprovider --rootdir "$android/tools/drive" "$android/tools/drive"
uv run --project "$repo/services/api" python "$android/tools/drive/controller.py" --report "$report" >"$log" 2>&1 &
ctl_pid=$!
for _ in $(seq 1 30); do curl -fsS http://127.0.0.1:8099/healthz >/dev/null 2>&1 && break; sleep 1; done
curl -fsS http://127.0.0.1:8099/healthz >/dev/null || { cat "$log" >&2; echo "the drive controller did not start" >&2; exit 1; }

"$adb" reverse "tcp:${port}" "tcp:${port}"
"$adb" reverse tcp:8099 tcp:8099

status=0
./gradlew :capture-sdk:connectedDebugAndroidTest -Pksp.incremental=false \
  -Pandroid.testInstrumentationRunnerArguments.class=fieldvoice.capture.sdk.e2e.DriveEndToEndTest \
  -Pandroid.testInstrumentationRunnerArguments.fvPublicUrl="http://localhost:${port}" \
  -Pandroid.testInstrumentationRunnerArguments.fvDevPassword="$password" || status=$?

if [[ -f "$report" ]]; then
  echo "drive report: $report"
  uv run --project "$repo/services/api" python "$android/tools/drive/summary.py" "$report" || true
else
  echo "no drive report (the test did not get far enough to send one); controller log: $log" >&2
fi
exit $status
