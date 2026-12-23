#!/usr/bin/env bash
# Downloads the on-device models into apps/android/models/ (gitignored; never commit models).
# Every download is pinned by URL and sha256. Usage: tools/fetch-models.sh [--stt-candidates]   (from apps/android)
#
# | Model | Archive | Licence | Files we use (size) |
# |---|---|---|---|
# | sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01 (English KWS, BPE-500, trained on GigaSpeech XL) | 17 626 723 B | Apache-2.0 (model card front matter; k2-fsa/sherpa-onnx is Apache-2.0) | encoder int8 4 807 159 B, decoder fp32 1 063 189 B, joiner int8 163 380 B, tokens.txt 5 006 B, bpe.model 244 837 B (build-time tokens only) |
# | sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8 (draft STT, T5.16; NVIDIA stt_en_fastconformer_hybrid_large_streaming_multi, transducer head, 480 ms lookahead) | 105 913 204 B | CC-BY-4.0 (NVIDIA model card; attribution required) | encoder int8 131 507 603 B, decoder int8 3 955 864 B, joiner int8 1 408 182 B, tokens.txt 11 896 B |
# | Silero VAD v4 (`silero_vad.onnx`, 512-sample windows at 16 kHz; T3.1) | 643 854 B | MIT (snakers4/silero-vad) | the file itself |
# | kitten-nano-en-v0_8-int8 (bundled offline voice, Rscribe T7.9; KittenML/KittenTTS nano 0.8 int8, packaged by sherpa-onnx) | 31 MB | Apache-2.0 (LICENSE in the archive) | model.int8.onnx 24 370 878 B, voices.bin 3 276 800 B, tokens.txt 1 064 B (espeak-ng-data unused: sherpa-onnx 2.x reads a lexicon) |
# | lexicon-en-us.txt (sherpa-onnx tts-models release; built from misaki's dictionaries, k2-fsa/sherpa-onnx#4350) | 6 305 773 B | to confirm: the header lists CMUDict (BSD-2) and espeak-ng's en_list (GPL-3.0) as sources; legal review before the pilot ships it | the file itself, plus our tools/tts-lexicon-extra.txt |
#
# Source: https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models and .../tag/asr-models (silero_vad.onnx;
# v4 on purpose: sherpa's v5 file needs 512 + 64 context samples per compute() call) (checksum.txt there lists the
# same sha256). The "-mobile" variant is not used: its int8 encoder fails in onnxruntime with
# sherpa-onnx 2.0.4 (Reshape error), see docs/android-research/13-progress.md T1.9.
set -euo pipefail
cd "$(dirname "$0")/.."
dest=models/kws
mkdir -p "$dest"

fetch() { # url sha256 out
  local url="$1" sha="$2" out="$3"
  if [ -f "$out" ] && echo "$sha  $out" | shasum -a 256 -c --status; then return 0; fi
  curl -fL --retry 3 -o "$out.part" "$url"
  echo "$sha  $out.part" | shasum -a 256 -c --status || { echo "sha256 mismatch for $url" >&2; rm -f "$out.part"; exit 1; }
  mv "$out.part" "$out"
}

kws=sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$kws.tar.bz2" \
  f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a "$dest/$kws.tar.bz2"
rm -rf "${dest:?}/$kws"
tar -xjf "$dest/$kws.tar.bz2" -C "$dest" \
  "$kws/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" \
  "$kws/decoder-epoch-12-avg-2-chunk-16-left-64.onnx" \
  "$kws/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx" \
  "$kws/tokens.txt" "$kws/bpe.model" "$kws/README.md"
# sherpa adds the default keywords file to every stream; each keyword set brings its own.
: > "$dest/$kws/keywords-empty.txt"
rm "$dest/$kws.tar.bz2"
echo "KWS model ready in $dest/$kws"

mkdir -p models/vad
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" \
  9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6 models/vad/silero_vad.onnx
echo "VAD model ready in models/vad"

# Draft STT (T5.16): the pilot model. evals/draft-stt/report.json also measured two Apache-2.0 icefall zipformers
# (sherpa-onnx-streaming-zipformer-en-20M-2023-02-17, -en-2023-06-26); --stt-candidates fetches them too.
stt=sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8
mkdir -p models/stt
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$stt.tar.bz2" \
  da93061cbf7b708b6b65976f70b29f519be29df750d8cdcabf98c65645930f13 "models/stt/$stt.tar.bz2"
rm -rf "models/stt/$stt"
tar -xjf "models/stt/$stt.tar.bz2" -C models/stt "$stt/encoder.int8.onnx" "$stt/decoder.int8.onnx" "$stt/joiner.int8.onnx" "$stt/tokens.txt"
rm "models/stt/$stt.tar.bz2"
echo "draft STT model ready in models/stt/$stt"

# Bundled offline voice (T7.9): used only when the phone has no offline system voice. GitHub's release digests.
tts=kitten-nano-en-v0_8-int8
mkdir -p models/tts
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$tts.tar.bz2" \
  6fa5be852612ce761094ba74ee6123b4fc4acfefa79bf64dc63acae4a83af2fd "models/tts/$tts.tar.bz2"
rm -rf "models/tts/$tts"
tar -xjf "models/tts/$tts.tar.bz2" -C models/tts "$tts/model.int8.onnx" "$tts/voices.bin" "$tts/tokens.txt" "$tts/LICENSE" "$tts/README.md"
rm "models/tts/$tts.tar.bz2"
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/lexicon-en-us.txt" \
  8b67ae549a465eee78f92ecb74644ad90c3c58ce65f19c68baf85878a10ef73a "models/tts/$tts/lexicon-en-us.txt"
cp tools/tts-lexicon-extra.txt "models/tts/$tts/lexicon-extra.txt"
echo "bundled voice ready in models/tts/$tts"

if [ "${1:-}" = "--stt-candidates" ]; then
  # GitHub publishes no digest for these two; the sha256 is what T5.16 downloaded and measured.
  for pair in "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17 9c559283e8498d3fe95913c79ca1cb454bb26281ac2b102b41306c7d752765d9 epoch-99-avg-1" \
              "sherpa-onnx-streaming-zipformer-en-2023-06-26 639e25b578e9e997131402199419c13a941f8e4e198e2da1ce57dbf5cf401282 epoch-99-avg-1-chunk-16-left-128"; do
    set -- $pair
    fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$1.tar.bz2" "$2" "models/stt/$1.tar.bz2"
    rm -rf "models/stt/$1"
    tar -xjf "models/stt/$1.tar.bz2" -C models/stt "$1/encoder-$3.int8.onnx" "$1/decoder-$3.int8.onnx" "$1/joiner-$3.int8.onnx" "$1/tokens.txt"
    rm "models/stt/$1.tar.bz2"
    echo "STT candidate ready in models/stt/$1"
  done
fi
