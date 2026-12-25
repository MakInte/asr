#!/usr/bin/env bash
# Copies the wake-word, draft STT and bundled voice models (tools/fetch-models.sh output) into a DEBUG build's no-backup dir on a
# device or emulator, where the capture SDK looks for them (T3.2, capture-sdk Listening). Release
# builds can't be reached this way (run-as needs a debuggable app); how models ship to the pilot is
# an open M5 item. The app reads the models once per process: the script force-stops it.
#
# Usage (from apps/android): tools/push-models.sh [package]   default fieldvoice.app.fieldcrew
# ANDROID_SERIAL picks the device when several are attached.
set -euo pipefail
cd "$(dirname "$0")/.."
# --stage-stt: only copy the draft STT model to /data/local/tmp/fieldvoice-stt for capture-sdk's DraftSttOnDeviceTest
# (T5.16), which loads it from there; remove it with `adb shell rm -rf /data/local/tmp/fieldvoice-stt`.
# --stage-tts: likewise the bundled voice to /data/local/tmp/fieldvoice-tts for OfflineVoiceOnDeviceTest (T7.9).
pkg="${1:-fieldvoice.app.fieldcrew}"
adb="${ADB:-$(command -v adb || echo "$HOME/Library/Android/sdk/platform-tools/adb")}"
kws=sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01
stt=sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8
tts=kitten-nano-en-v0_8-int8

files=(
  "kws/$kws/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
  "kws/$kws/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
  "kws/$kws/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
  "kws/$kws/tokens.txt"
  "kws/$kws/keywords-empty.txt"
  "vad/silero_vad.onnx"
  # Draft STT (T5.16): optional; without it the app makes no on-device draft.
  "stt/$stt/encoder.int8.onnx"
  "stt/$stt/decoder.int8.onnx"
  "stt/$stt/joiner.int8.onnx"
  "stt/$stt/tokens.txt"
  # Bundled offline voice (T7.9): optional; used only when the phone has no offline system voice.
  "tts/$tts/model.int8.onnx"
  "tts/$tts/voices.bin"
  "tts/$tts/tokens.txt"
  "tts/$tts/lexicon-en-us.txt"
  "tts/$tts/lexicon-extra.txt"
)
if [ "$pkg" = "--stage-stt" ]; then
  "$adb" shell rm -rf /data/local/tmp/fieldvoice-stt
  "$adb" shell mkdir -p "/data/local/tmp/fieldvoice-stt/stt/$stt"
  for f in encoder.int8.onnx decoder.int8.onnx joiner.int8.onnx tokens.txt; do
    [ -f "models/stt/$stt/$f" ] || { echo "missing models/stt/$stt/$f: run tools/fetch-models.sh first" >&2; exit 1; }
    "$adb" push -q "models/stt/$stt/$f" "/data/local/tmp/fieldvoice-stt/stt/$stt/$f" >/dev/null
  done
  "$adb" shell chmod -R a+rX /data/local/tmp/fieldvoice-stt
  echo "draft STT model staged in /data/local/tmp/fieldvoice-stt"
  exit 0
fi
if [ "$pkg" = "--stage-tts" ]; then
  "$adb" shell rm -rf /data/local/tmp/fieldvoice-tts
  "$adb" shell mkdir -p "/data/local/tmp/fieldvoice-tts/tts/$tts"
  for f in model.int8.onnx voices.bin tokens.txt lexicon-en-us.txt lexicon-extra.txt; do
    [ -f "models/tts/$tts/$f" ] || { echo "missing models/tts/$tts/$f: run tools/fetch-models.sh first" >&2; exit 1; }
    "$adb" push -q "models/tts/$tts/$f" "/data/local/tmp/fieldvoice-tts/tts/$tts/$f" >/dev/null
  done
  "$adb" shell chmod -R a+rX /data/local/tmp/fieldvoice-tts
  echo "bundled voice staged in /data/local/tmp/fieldvoice-tts"
  exit 0
fi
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
echo "models in $pkg/no_backup/models; start a shift to listen for \"okay Rscribe\" (or \"okay field voice\", kept one release)"
