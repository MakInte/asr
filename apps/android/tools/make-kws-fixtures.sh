#!/usr/bin/env bash
# Synthesizes host-replay audio for the KWS eval (T1.9, T3.1) with macOS `say` into
# evals/wakeword/audio/ (gitignored; *.wav is ignored repo-wide too). macOS only.
#   pos/<keyword_id>__<voice>.wav   one keyword phrase
#   neg/<n>__<voice>.wav            field-report speech that contains no keyword phrase
#   tts/<sha1[:10]>__<voice>.wav    the phone's read-back lines (T4.4 replay), one per line of
#                                   evals/android-replay/tts_lines.txt, in the read-back voice,
#                                   and .words: each word's start frame (measured from prefixes)
# Synthetic TTS is a plumbing check, not the 200-utterance / 10-speaker set of 03 §2.2.
# --tts-only: (re)render only the read-back lines, keeping the rest.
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
if [ "${1:-}" = "--tts-only" ]; then render_tts; exit 0; fi

rm -rf "$out"; mkdir -p "$out/pos" "$out/neg"

voices=("Samantha" "Fred" "Albert" "Kathy" "Ralph" "Junior"
        "Eddy (English (US))" "Flo (English (US))" "Reed (English (US))"
        "Shelley (English (US))" "Sandy (English (US))" "Rocko (English (US))")
# keyword_id|phrase — keep in sync with PilotKeywordSets (the replay test checks every id exists).
keywords=(
  "start.okay_field_voice|okay field voice" "end.stop_recording|stop recording" "end.finish_report|finish report"
  "cancel.cancel_recording|cancel recording" "urgent.this_is_urgent|this is urgent" "urgent.urgent_report|urgent report"
  "continue.continue|continue" "confirm.yes_confirm|yes confirm" "confirm.thats_correct|that's correct"
  "change.location|change location" "change.wrong_location|wrong location" "repeat.repeat_that|repeat that"
  "later.ask_me_later|ask me later" "details.more_details|more details"
  # T1.9's phrases: the replay re-measures them as the "before" profile (HostReplayTest.T19_SETS).
  "start.hey_fieldnote|hey field note" "end.end_report|end report" "end.over_and_out|over and out" "confirm.confirm|confirm"
  "cancel.cancel_report|cancel report" "urgent.urgent|urgent" "repeat.repeat|repeat"
  "later.later|later" "details.details|details"
)
# Near-misses on purpose (field notes, the report, over and above, ...). None holds an idle or recording
# phrase; the T3.1 lines hold single words of the short-lived closing/review sets ("continue", "that is
# correct") and T1.9's single words, so their false accepts are measured, not hidden.
negatives=(
  "Crew six on site at the substation on Maple Road. Transformer two has oil on the pad and a cracked bushing."
  "The field notes from Tuesday say the pole was leaning about five degrees toward the road."
  "We replaced the fuse, tested the line, and restored power to the east feeder at ten forty."
  "Traffic control is set up, two flaggers on the north side, cones out to the intersection."
  "The report from yesterday mentioned a squirrel guard missing on the cutout, still missing today."
  "Hey Mike, hand me the meter. Reading is two hundred forty volts on both legs, looks fine."
  "Over the fence there is a vine growing up the guy wire, we should schedule tree trimming."
  "Customer says the lights flicker in the evening. Checked the service drop, connector is corroded."
  "Weather is clear, wind about ten miles per hour, ground is dry, no hazards around the work zone."
  "Ending the job here, loading the truck, heading back to the yard on Route nine."
  # T3.1: ordinary speech that contains the single words the T1.9 set used, and parts of the new phrases.
  "We need a bucket truck here urgently, the crossarm is split. I will call it in later this afternoon."
  "Can you confirm the address? The location in the ticket is wrong, it is the next pole down."
  "Continue down the road about a mile, the details are in the work order, repeat the test after lunch."
  "The recording meter on the transformer stopped at noon. We will check it again later."
  "That is correct, the report says two poles, but I count three. More crews are coming tomorrow."
)
for v in "${voices[@]}"; do
  tag="$(echo "${v%% *}" | tr '[:upper:]' '[:lower:]')"
  probe="$out/.probe.wav"; say -v "$v" "${fmt[@]}" -o "$probe" "test" 2>/dev/null && rm -f "$probe" || { echo "skip voice $v (not installed)"; continue; }
  for kw in "${keywords[@]}"; do say -v "$v" "${fmt[@]}" -o "$out/pos/${kw%%|*}__$tag.wav" "${kw#*|}"; done
  i=0; for s in "${negatives[@]}"; do i=$((i+1)); say -v "$v" "${fmt[@]}" -o "$out/neg/$(printf %02d $i)__$tag.wav" "$s"; done
done
echo "$(ls "$out/pos" | wc -l | tr -d ' ') keyword clips, $(ls "$out/neg" | wc -l | tr -d ' ') speech clips in $out"
render_tts
