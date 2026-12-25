#!/usr/bin/env bash
# 08 §9.3 fault matrix on a device or emulator (T2.9). Run on a Pixel 7a emulator (API 37) except the reboot rows.
# Usage: tools/fault-matrix.sh            (every row below; NO_REBOOT=1 skips the reboot rows)
#        tools/fault-matrix.sh <state> <fault> <expected alert regex|none> [tap_start]
# With several devices attached, set ANDROID_SERIAL.
# Needs: a debug build and its androidTest APK installed (./gradlew :app-fieldcrew:installDebug installDebugAndroidTest).
# The Samsung OEM-kill row is [HW]: run it by hand on a Samsung with "Put unused apps to sleep" on.
set -euo pipefail
APK="$(cd "$(dirname "$0")/.." && pwd)/app-fieldcrew/build/outputs/apk/debug/app-fieldcrew-debug.apk"

PKG=fieldvoice.app.fieldcrew
RUNNER=$PKG.test/androidx.test.runner.AndroidJUnitRunner
CLASS=fieldvoice.app.fieldcrew.FaultMatrixDeviceTest

# `adb shell` joins its arguments into one device shell line: single-quote each (the regexes have `(`).
instrument() {
  local q=() a
  for a in "${@:2}"; do q+=("'${a//\'/\'\\\'\'}'"); done
  adb shell am instrument -w -e class "$CLASS#$1" "${q[@]}" "$RUNNER"
}

# kill -9 the app's process if it is still there (a revoke may already have killed it).
kill9() { local pid; pid=$(adb shell pidof "$PKG" | tr -d '\r' || true); [ -z "$pid" ] || adb shell run-as "$PKG" kill -9 "$pid"; }

fault() {
  case "$1" in
    oem-kill)   kill9 ;;
    task-stop)  adb shell cmd activity stop-app "$PKG" ;;
    mic-revoke) adb shell pm revoke "$PKG" android.permission.RECORD_AUDIO ;;
    notif-revoke) adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS; kill9 ;;
    # An app update mid-shift (MY_PACKAGE_REPLACED, ApplicationExitInfo REASON_PACKAGE_UPDATED, 08 E15).
    update)     adb install -r -t "$APK" >/dev/null ;;
    reboot)     adb reboot; adb wait-for-device; until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done ;;
    *) echo "unknown fault $1" >&2; exit 2 ;;
  esac
}

row() {
  local state=$1 kind=$2 expect=$3 tap=${4:-false}
  echo "== $state / $kind (expect: $expect)"
  # A token per row: `logcat -c` doesn't reliably drop an earlier row's line.
  local token="$state-$kind-$$-$RANDOM"
  ( instrument arm -e phase arm -e state "$state" -e token "$token" || true ) &
  local armed=0
  for _ in $(seq 1 120); do
    if adb logcat -d -s System.out:I | grep -q "FAULT_MATRIX_ARMED $token"; then armed=1; break; fi
    sleep 1
  done
  [ "$armed" = 1 ] || { echo "arm phase did not reach $state" >&2; exit 1; }
  adb logcat -c
  fault "$kind"
  wait || true
  # Permissions are restored by the verify phase after recovery has read them (mic-revoke's alert).
  local by=self
  if [ "$kind" = update ] || [ "$kind" = reboot ]; then
    # The broadcast's own process runs recovery; let it finish before `am instrument` force-stops it.
    by=receiver
    for _ in $(seq 1 60); do adb logcat -d -s FieldVoice:I | grep -q startup_recovery && break; sleep 1; done
  fi
  local out
  out=$(instrument verify -e phase verify -e state "$state" -e expect_alert "$expect" -e tap_start "$tap" -e recovered_by "$by")
  echo "$out"
  # `am instrument` exits 0 on a failed test: read the result.
  echo "$out" | grep -q '^OK (1 test)' || { echo "FAILED: $state / $kind" >&2; exit 1; }
}

if [ $# -ge 3 ]; then row "$@"; exit; fi
adb logcat -c
row idle       oem-kill     '(?i)listening stopped'
row recording  oem-kill     '(?i)recording interrupted.*'
row idle       task-stop    none
row recording  task-stop    none
row recording  mic-revoke   '(?i)microphone permission was removed'
row idle       notif-revoke none
row idle       update       '(?i)shift interrupted by restart' true
row recording  update       '(?i)recording interrupted.*'
[ "${NO_REBOOT:-}" = 1 ] && exit 0
row idle       reboot       '(?i)shift interrupted by restart'
row recording  reboot       '(?i)recording interrupted.*'
