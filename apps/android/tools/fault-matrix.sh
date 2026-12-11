#!/usr/bin/env bash
# 08 §9.3 fault matrix on a device or emulator (T2.9). Not run yet: no device was available.
# Usage: tools/fault-matrix.sh            (every row below)
#        tools/fault-matrix.sh <state> <fault> <expected alert regex|none>
# Needs: a debug build and its androidTest APK installed (./gradlew :app-fieldcrew:installDebug installDebugAndroidTest).
# The Samsung OEM-kill row is [HW]: run it by hand on a Samsung with "Put unused apps to sleep" on.
set -euo pipefail

PKG=fieldvoice.app.fieldcrew
RUNNER=$PKG.test/androidx.test.runner.AndroidJUnitRunner
CLASS=fieldvoice.app.fieldcrew.FaultMatrixDeviceTest

instrument() { adb shell am instrument -w -e class "$CLASS#$1" "${@:2}" "$RUNNER"; }

fault() {
  case "$1" in
    oem-kill)   adb shell run-as "$PKG" kill -9 "$(adb shell pidof "$PKG")" ;;
    task-stop)  adb shell cmd activity stop-app "$PKG" ;;
    mic-revoke) adb shell pm revoke "$PKG" android.permission.RECORD_AUDIO ;;
    notif-revoke) adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS; adb shell run-as "$PKG" kill -9 "$(adb shell pidof "$PKG")" ;;
    reboot)     adb reboot; adb wait-for-device; until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done ;;
    *) echo "unknown fault $1" >&2; exit 2 ;;
  esac
}

row() {
  local state=$1 kind=$2 expect=$3
  echo "== $state / $kind (expect: $expect)"
  ( instrument arm -e phase arm -e state "$state" || true ) &
  local armed=0
  for _ in $(seq 1 120); do
    if adb logcat -d -s System.out:I | grep -q FAULT_MATRIX_ARMED; then armed=1; break; fi
    sleep 1
  done
  [ "$armed" = 1 ] || { echo "arm phase did not reach $state" >&2; exit 1; }
  adb logcat -c
  fault "$kind"
  wait || true
  adb shell pm grant "$PKG" android.permission.RECORD_AUDIO || true
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true
  instrument verify -e phase verify -e state "$state" -e expect_alert "$expect"
}

if [ $# -eq 3 ]; then row "$@"; exit; fi
adb logcat -c
row idle       oem-kill     '(?i)listening stopped'
row recording  oem-kill     '(?i)recording interrupted.*'
row idle       task-stop    none
row recording  task-stop    none
row recording  mic-revoke   '(?i)microphone permission was removed'
row idle       notif-revoke none
row idle       reboot       '(?i)shift interrupted by restart'
row recording  reboot       '(?i)recording interrupted.*'
