#!/usr/bin/env bash
# T4.7: the hands-free end-to-end run against the dev stack's stub, on an emulator or device.
#
#   wake → "this is urgent" → report → "stop recording" → urgent chunk upload while recording →
#   stub result (hazard-urgent) → spoken read-back → "yes confirm" → outbox → Session DONE
#
# 1. Starts the dev stack (deploy/up.sh) with the stub's round robin pinned to `hazard-urgent`
#    (FV_STUB_ROTATION; the shell's value wins over deploy/.env).
# 2. `adb reverse tcp:8088 tcp:8088`, so the phone's http://localhost:8088 is the stack's Caddy.
# 3. Runs capture-sdk's e2e/HandsFreeEndToEndTest alone, with the dev realm's password from
#    deploy/.env (signs in as `worker`). The microphone is a real-time fixture; nothing touches the
#    screen. The timeline is printed to logcat (tag System.out, "HandsFreeE2E").
#
# Needs: Docker, an attached device (ANDROID_SERIAL picks one), tools/fetch-models.sh and
# tools/make-kws-fixtures.sh run once (the models and clips go into the test APK).
# Usage (from apps/android): tools/e2e-hands-free.sh [--no-stack]
set -euo pipefail
cd "$(dirname "$0")/.."
repo=$(cd ../.. && pwd)
export FV_STUB_ROTATION=hazard-urgent

if [[ "${1:-}" != "--no-stack" ]]; then
  "$repo/deploy/up.sh"
fi
env_file="$repo/deploy/.env"
[[ -f "$env_file" ]] || { echo "no deploy/.env: run deploy/up.sh once" >&2; exit 1; }
password=$(grep -E '^FV_DEV_PASSWORD=' "$env_file" | cut -d= -f2-)
port=$(grep -E '^FV_HTTP_PORT=' "$env_file" | cut -d= -f2); port=${port%%[[:space:]#]*}; port=${port:-8088}
grep -qE "^FV_PUBLIC_URL=http://localhost:${port}\$" "$env_file" \
  || echo "warning: FV_PUBLIC_URL in deploy/.env is not http://localhost:${port}; token issuers won't match the phone's origin" >&2
curl -fsS "http://127.0.0.1:${port}/healthz" >/dev/null || { echo "the stack is not answering on :${port}" >&2; exit 1; }
[[ "$(docker compose -f "$repo/deploy/docker-compose.yml" exec -T api printenv FV_STUB_ROTATION)" == hazard-urgent ]] \
  || { echo "the api is not running with FV_STUB_ROTATION=hazard-urgent (run without --no-stack)" >&2; exit 1; }

adb=${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb
command -v adb >/dev/null && adb=adb
"$adb" reverse "tcp:${port}" "tcp:${port}"

./gradlew :capture-sdk:connectedDebugAndroidTest -Pksp.incremental=false \
  -Pandroid.testInstrumentationRunnerArguments.class=fieldvoice.capture.sdk.e2e.HandsFreeEndToEndTest \
  -Pandroid.testInstrumentationRunnerArguments.fvPublicUrl="http://localhost:${port}" \
  -Pandroid.testInstrumentationRunnerArguments.fvDevPassword="$password"
