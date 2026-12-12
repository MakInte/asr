#!/usr/bin/env bash
# Copies the wake-word models (tools/fetch-models.sh output) into a DEBUG build's no-backup dir on a
# device or emulator, where the capture SDK looks for them (T3.2, capture-sdk Listening). Release
# builds can't be reached this way (run-as needs a debuggable app); how models ship to the pilot is
# an open M5 item. The app reads the models once per process: the script force-stops it.
#
# Usage (from apps/android): tools/push-models.sh [package]   default fieldvoice.app.fieldcrew
# ANDROID_SERIAL picks the device when several are attached.
set -euo pipefail
cd "$(dirname "$0")/.."
pkg="${1:-fieldvoice.app.fieldcrew}"
adb="${ADB:-$(command -v adb || echo "$HOME/Library/Android/sdk/platform-tools/adb")}"
kws=sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01

files=(
  "kws/$kws/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
  "kws/$kws/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
  "kws/$kws/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
  "kws/$kws/tokens.txt"
  "kws/$kws/keywords-empty.txt"
  "vad/silero_vad.onnx"
)
for f in "${files[@]}"; do
  [ -f "models/$f" ] || { echo "missing models/$f: run tools/fetch-models.sh first" >&2; exit 1; }
done

stage=/data/local/tmp/fieldvoice-models
"$adb" shell rm -rf "$stage"
for f in "${files[@]}"; do
  "$adb" shell mkdir -p "$stage/$(dirname "$f")"
  "$adb" push -q "models/$f" "$stage/$f" >/dev/null
done
"$adb" shell chmod -R a+rX "$stage"
"$adb" shell am force-stop "$pkg"
"$adb" shell run-as "$pkg" sh -c "'rm -rf no_backup/models && mkdir -p no_backup && cp -r $stage no_backup/models'"
"$adb" shell rm -rf "$stage"
"$adb" shell run-as "$pkg" ls -R no_backup/models | sed 's/^/  /'
echo "models in $pkg/no_backup/models; start a shift to listen for \"okay field voice\""
