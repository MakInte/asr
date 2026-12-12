#!/usr/bin/env bash
# 08 §9.4 battery harness (T1.10): one scripted shift on the bench build, then a report.
#
# Usage: tools/battery/run.sh [-d 9h|30m|600s] [-o out-dir] [-p package] [--install] [--screen-off] [--bugreport]
#   -d            shift length (default 9h)
#   -o            output directory (default build/battery/<utc time>)
#   -p            package (default fieldvoice.app.fieldcrew.bench)
#   --install     ./gradlew :app-fieldcrew:installBench first
#   --screen-off  put the screen to sleep during the shift (real runs: yes; default on a phone, off on an emulator)
#   --bugreport   also `adb bugreport` at the end (for Battery Historian; large)
# With several devices attached, set ANDROID_SERIAL.
#
# Before the first run on a device: open the bench app once and finish onboarding (consent notice; the
# script grants the runtime permissions). Use no lock screen on bench phones (the stop command opens the
# app's screen). For real numbers the phone must be on battery: wireless adb, or a hub with switchable
# VBUS; `dumpsys battery unplug` only fakes the state and the cable still charges (08 §9.4). The speaker
# schedule (20 wake + report utterances, noise beds, music for 50 % over A2DP) is played outside this script.
#
# Output: logcat.txt (the app's FieldVoice lines, bench_sample every 5 min), battery-start/end.txt,
# batterystats.txt, meta.json, report.md and report.json (tools/battery/report.py).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
PKG=fieldvoice.app.fieldcrew.bench
DURATION=9h
OUT=""
INSTALL=0
SCREEN_OFF=""
BUGREPORT=0
while [ $# -gt 0 ]; do
  case "$1" in
    -d) DURATION=$2; shift 2 ;;
    -o) OUT=$2; shift 2 ;;
    -p) PKG=$2; shift 2 ;;
    --install) INSTALL=1; shift ;;
    --screen-off) SCREEN_OFF=1; shift ;;
    --no-screen-off) SCREEN_OFF=0; shift ;;
    --bugreport) BUGREPORT=1; shift ;;
    -h|--help) sed -n '2,21p' "$0"; exit 0 ;;
    *) echo "unknown argument $1" >&2; exit 2 ;;
  esac
done

seconds() {
  case "$1" in
    *h) echo $(( ${1%h} * 3600 )) ;;
    *m) echo $(( ${1%m} * 60 )) ;;
    *s) echo "${1%s}" ;;
    *) echo "$1" ;;
  esac
}
SECS=$(seconds "$DURATION")
OUT=${OUT:-"$ROOT/build/battery/$(date -u +%Y%m%dT%H%M%SZ)"}
mkdir -p "$OUT"
sh() { adb shell "$@" | tr -d '\r'; }

if [ "$INSTALL" = 1 ]; then (cd "$ROOT" && ./gradlew -q :app-fieldcrew:installBench); fi
APP_UID=$(sh cmd package list packages -U "$PKG" | sed -n "s/^package:$PKG uid:\([0-9]*\).*/\1/p" | head -1)
[ -n "$APP_UID" ] || { echo "$PKG is not installed (use --install)" >&2; exit 1; }

EMULATOR=0
[ "$(sh getprop ro.kernel.qemu)" = 1 ] || [ "$(sh getprop ro.boot.qemu)" = 1 ] && EMULATOR=1
[ -n "$SCREEN_OFF" ] || SCREEN_OFF=$(( 1 - EMULATOR ))
if [ "$EMULATOR" = 1 ]; then
  echo "!! Emulator: the battery is simulated, so charge, current and drain are FAKE. Only the plumbing is real."
fi
sh dumpsys battery > "$OUT/battery-start.txt"
if grep -Eq '(AC|USB|Wireless) powered: true' "$OUT/battery-start.txt"; then
  echo "!! The device is powered (see battery-start.txt): drain numbers will not be a battery run."
fi

for p in RECORD_AUDIO POST_NOTIFICATIONS ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION; do
  sh pm grant "$PKG" "android.permission.$p" 2>/dev/null || true
done

cat > "$OUT/meta.json" <<EOF
{"package": "$PKG", "duration_s": $SECS, "emulator": $([ "$EMULATOR" = 1 ] && echo true || echo false),
 "model": "$(sh getprop ro.product.model)", "android_sdk": "$(sh getprop ro.build.version.sdk)",
 "fingerprint": "$(sh getprop ro.build.fingerprint)", "started_utc": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
 "screen_off": $([ "$SCREEN_OFF" = 1 ] && echo true || echo false)}
EOF

sh dumpsys batterystats --reset >/dev/null
# Only this app's FieldVoice lines, from now on (other apps and earlier lines stay out).
adb logcat -T 1 -v epoch --uid="$APP_UID" FieldVoice:I '*:S' > "$OUT/logcat.txt" &
LOGCAT=$!
trap 'kill $LOGCAT 2>/dev/null || true' EXIT

shift_cmd() {
  # The DUMP-protected alias: only the shell can start it (src/devtools/AndroidManifest.xml).
  sh am start -n "$PKG/fieldvoice.app.fieldcrew.devtools.ShellCommands" --es fieldvoice.devtools.SHIFT "$1" >/dev/null
}
wait_for() { # pattern, seconds
  for _ in $(seq 1 "$2"); do grep -q "$1" "$OUT/logcat.txt" && return 0; sleep 1; done
  return 1
}

echo "Starting the shift ($DURATION) on $(sh getprop ro.product.model); output in $OUT"
shift_cmd start
wait_for 'devtools_shift_start result=started' 30 || { echo "shift did not start:" >&2; grep devtools_ "$OUT/logcat.txt" >&2 || true; exit 1; }
wait_for 'bench_sample .*reason=start' 30 || { echo "no bench_sample: is this the bench build?" >&2; exit 1; }
[ "$SCREEN_OFF" = 1 ] && sh input keyevent KEYCODE_SLEEP

END=$(( $(date +%s) + SECS ))
while [ "$(date +%s)" -lt "$END" ]; do
  LEFT=$(( END - $(date +%s) ))
  sleep $(( LEFT < 60 ? LEFT : 60 ))
  if [ -z "$(sh pidof "$PKG")" ]; then echo "!! $PKG died during the shift; see logcat.txt" >&2; break; fi
  printf '\r%s samples, %s s left   ' "$(grep -c 'bench_sample ' "$OUT/logcat.txt" || true)" $(( END - $(date +%s) > 0 ? END - $(date +%s) : 0 ))
done
echo

[ "$SCREEN_OFF" = 1 ] && sh input keyevent KEYCODE_WAKEUP
shift_cmd stop
wait_for 'bench_sample .*reason=stop' 60 || echo "!! no stop sample (the report uses the last periodic one)" >&2
sh dumpsys battery > "$OUT/battery-end.txt"
sh dumpsys batterystats > "$OUT/batterystats.txt"
[ "$BUGREPORT" = 1 ] && adb bugreport "$OUT/bugreport.zip"
kill $LOGCAT 2>/dev/null || true

python3 -I "$HERE/report.py" "$OUT"
echo "Report: $OUT/report.md"
