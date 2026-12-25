#!/usr/bin/env bash
# Synthesizes host-replay audio for the KWS eval (T1.9, T3.1) with macOS `say` into
# evals/wakeword/audio/ (gitignored; *.wav is ignored repo-wide too). macOS only.
#   pos/<keyword_id>__<voice>.wav   one keyword phrase
#   neg/<n>__<voice>.wav            field-report speech that contains no keyword phrase
#   confusable/<n>__<voice>.wav     speech that sounds near the wake phrase (T7.10), from neg_confusable_lines.txt
#   pos/command.*__<voice>.wav      the voice commands (Rscribe T8.5), as keyword clips like the rest
#   asset/<id>__<form>__<voice>.wav register assets said digit by digit or in pairs (T8.5)
#   cmdneg/<n>__<voice>.wav         report speech near the commands (T8.5), from neg_command_lines.txt
#   tts/<sha1[:10]>__<voice>.wav    the phone's read-back lines (T4.4 replay), one per line of
#                                   evals/android-replay/tts_lines.txt, in the read-back voice,
#                                   and .words: each word's start frame (measured from prefixes)
# Synthetic TTS is a plumbing check, not the 200-utterance / 10-speaker set of 03 §2.2.
# --tts-only: (re)render only the read-back lines, keeping the rest.
# --commands-only: (re)render only the T8.5 command, asset and near-command clips, keeping the rest.
set -euo pipefail
command -v say >/dev/null || { echo "needs macOS say" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="$root/evals/wakeword/audio"
fmt=(--file-format=WAVE --data-format=LEI16@16000)

# The read-back voice is not one the cases speak with as the worker. Lines: ReplayCase.TTS_LINES.
tts_voice="Ralph"
render_tts() {
  rm -rf "$out/tts"; mkdir -p "$out/tts"
  local tag n=0; tag="$(echo "${tts_voice%% *}" | tr '[:upper:]' '[:lower:]')"
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ""|"#"*) continue ;; esac
    key="$(printf %s "$line" | shasum -a 1 | cut -c1-10)"
    say -v "$tts_voice" "${fmt[@]}" -o "$out/tts/${key}__$tag.wav" "$line"; n=$((n+1))
    # Word timings (Android's onRangeStart; `say` reports none): where each word starts is where the
    # line's text up to it ends when said alone. "<char offset> <frame>" per word, in the .words file.
    : > "$out/tts/${key}__$tag.words"
    for off in $(LINE="$line" python3 -c 'import os,re; print(" ".join(str(m.start()) for m in re.finditer(r"\S+", os.environ["LINE"])))'); do
      if [ "$off" -eq 0 ]; then echo "0 0" >> "$out/tts/${key}__$tag.words"; continue; fi
      say -v "$tts_voice" "${fmt[@]}" -o "$out/tts/.prefix.wav" "${line:0:$off}"
      python3 - "$out/tts/.prefix.wav" "$off" >> "$out/tts/${key}__$tag.words" <<'PY'
import struct, sys
b = open(sys.argv[1], "rb").read()
i = b.index(b"data"); n = struct.unpack("<I", b[i + 4:i + 8])[0] // 2
pcm = struct.unpack("<%dh" % n, b[i + 8:i + 8 + 2 * n])
last = max((k for k, v in enumerate(pcm) if abs(v) > 300), default=0)
print(sys.argv[2], last + 1)
PY
    done
    rm -f "$out/tts/.prefix.wav"
  done < "$root/evals/android-replay/tts_lines.txt"
  echo "$n read-back lines in $out/tts"
}
voices=("Samantha" "Fred" "Albert" "Kathy" "Ralph" "Junior"
        "Eddy (English (US))" "Flo (English (US))" "Reed (English (US))"
        "Shelley (English (US))" "Sandy (English (US))" "Rocko (English (US))")
# keyword_id|phrase — keep in sync with PilotKeywordSets (the replay test checks every id exists).
# The phrase after | is what `say` speaks: "okay R scribe" is how Rscribe is said ("are scribe").
keywords=(
  "start.okay_rscribe|okay R scribe" "start.okay_field_voice|okay field voice" "end.stop_recording|stop recording" "end.finish_report|finish report"
  "cancel.cancel_recording|cancel recording" "urgent.this_is_urgent|this is urgent" "urgent.urgent_report|urgent report"
  "continue.continue|continue" "confirm.yes_confirm|yes confirm" "confirm.thats_correct|that's correct"
  "change.location|change location" "change.wrong_location|wrong location" "repeat.repeat_that|repeat that"
  "later.ask_me_later|ask me later" "details.more_details|more details" "ack.got_it|got it" "ack.copy_that|copy that"
  "ack.roger_that|roger that" "ack.understood|understood"
  # T1.9's phrases: the replay re-measures them as the "before" profile (HostReplayTest.T19_SETS).
  "start.hey_fieldnote|hey field note" "end.end_report|end report" "end.over_and_out|over and out" "confirm.confirm|confirm"
  "cancel.cancel_report|cancel report" "urgent.urgent|urgent" "repeat.repeat|repeat"
  "later.later|later" "details.details|details"
)
# Rscribe T8.5: keep in sync with VoiceCommandKeywords (one clip per id; ETR said as its letters).
commands=(
  "command.mark_in_progress|mark in progress" "command.mark_fixed|mark fixed" "command.take_photo|take a photo"
  "command.road_blocked|road blocked" "command.flooding|flooding here"
  "command.etr_30|E T R thirty minutes" "command.etr_60|E T R one hour" "command.etr_90|E T R ninety minutes"
  "command.etr_120|E T R two hours" "command.etr_180|E T R three hours" "command.etr_240|E T R four hours"
  "command.etr_300|E T R five hours" "command.etr_360|E T R six hours" "command.etr_480|E T R eight hours"
  "command.etr_720|E T R twelve hours"
)
# id|form|what is said: near ids on purpose (4417/4418/4471), so a wrong pole shows up as a cross-fire.
assets=(
  "4417|digits|pole four four one seven" "4417|pairs|pole forty four seventeen"
  "4418|digits|pole four four one eight" "4471|digits|pole four four seven one"
  "P1001|digits|pole P one zero zero one" "TX404|oh|transformer T X four oh four"
)
render_commands() {
  rm -rf "$out/asset" "$out/cmdneg"; mkdir -p "$out/pos" "$out/asset" "$out/cmdneg"
  rm -f "$out"/pos/command.*.wav
  local cmdneg=()
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ""|"#"*) continue ;; esac
    cmdneg+=("$line")
  done < "$root/evals/wakeword/neg_command_lines.txt"
  for v in "${voices[@]}"; do
    tag="$(echo "${v%% *}" | tr '[:upper:]' '[:lower:]')"
    probe="$out/.probe.wav"; say -v "$v" "${fmt[@]}" -o "$probe" "test" 2>/dev/null && rm -f "$probe" || continue
    for kw in "${commands[@]}"; do say -v "$v" "${fmt[@]}" -o "$out/pos/${kw%%|*}__$tag.wav" "${kw#*|}"; done
    for a in "${assets[@]}"; do
      IFS='|' read -r id form said <<< "$a"
      say -v "$v" "${fmt[@]}" -o "$out/asset/${id}__${form}__$tag.wav" "$said"
    done
    i=0; for s in "${cmdneg[@]}"; do i=$((i+1)); say -v "$v" "${fmt[@]}" -o "$out/cmdneg/$(printf %02d $i)__$tag.wav" "$s"; done
  done
  echo "$(ls "$out"/pos/command.* | wc -l | tr -d ' ') command clips, $(ls "$out/asset" | wc -l | tr -d ' ') asset clips, $(ls "$out/cmdneg" | wc -l | tr -d ' ') near-command clips"
}
if [ "${1:-}" = "--tts-only" ]; then render_tts; exit 0; fi
if [ "${1:-}" = "--commands-only" ]; then render_commands; exit 0; fi

rm -rf "$out"; mkdir -p "$out/pos" "$out/neg" "$out/confusable"

# The lines live in evals/wakeword/neg_lines.txt (also the draft STT references, T5.16).
negatives=()
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in ""|"#"*) continue ;; esac
  negatives+=("$line")
done < "$root/evals/wakeword/neg_lines.txt"
confusables=()
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in ""|"#"*) continue ;; esac
  confusables+=("$line")
done < "$root/evals/wakeword/neg_confusable_lines.txt"
for v in "${voices[@]}"; do
  tag="$(echo "${v%% *}" | tr '[:upper:]' '[:lower:]')"
  probe="$out/.probe.wav"; say -v "$v" "${fmt[@]}" -o "$probe" "test" 2>/dev/null && rm -f "$probe" || { echo "skip voice $v (not installed)"; continue; }
  for kw in "${keywords[@]}"; do say -v "$v" "${fmt[@]}" -o "$out/pos/${kw%%|*}__$tag.wav" "${kw#*|}"; done
  i=0; for s in "${negatives[@]}"; do i=$((i+1)); say -v "$v" "${fmt[@]}" -o "$out/neg/$(printf %02d $i)__$tag.wav" "$s"; done
  i=0; for s in "${confusables[@]}"; do i=$((i+1)); say -v "$v" "${fmt[@]}" -o "$out/confusable/$(printf %02d $i)__$tag.wav" "$s"; done
done
echo "$(ls "$out/pos" | wc -l | tr -d ' ') keyword clips, $(ls "$out/neg" | wc -l | tr -d ' ') speech clips, $(ls "$out/confusable" | wc -l | tr -d ' ') confusable clips in $out"
render_commands
render_tts
