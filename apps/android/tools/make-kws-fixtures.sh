#!/usr/bin/env bash
# Synthesizes host-replay audio for the KWS eval (T1.9) with macOS `say` into
# evals/wakeword/audio/ (gitignored; *.wav is ignored repo-wide too). macOS only.
#   pos/<keyword_id>__<voice>.wav   one keyword phrase
#   neg/<n>__<voice>.wav            field-report speech that contains no keyword phrase
# Synthetic TTS is a plumbing check, not the 200-utterance / 10-speaker set of 03 §2.2.
set -euo pipefail
command -v say >/dev/null || { echo "needs macOS say" >&2; exit 2; }
root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="$root/evals/wakeword/audio"
rm -rf "$out"; mkdir -p "$out/pos" "$out/neg"

voices=("Samantha" "Fred" "Albert" "Kathy" "Ralph" "Junior"
        "Eddy (English (US))" "Flo (English (US))" "Reed (English (US))"
        "Shelley (English (US))" "Sandy (English (US))" "Rocko (English (US))")
# keyword_id|phrase — keep in sync with PilotKeywordSets (the replay test checks every id exists).
keywords=(
  "start.hey_fieldnote|hey field note" "end.end_report|end report" "end.over_and_out|over and out"
  "cancel.cancel_report|cancel report" "urgent.urgent|urgent" "continue.continue|continue"
  "confirm.confirm|confirm" "change.location|change location" "repeat.repeat|repeat"
  "later.later|later" "details.details|details"
)
# Near-misses on purpose (field notes, the report, over and above, ...) but never a keyword phrase.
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
)
fmt=(--file-format=WAVE --data-format=LEI16@16000)
for v in "${voices[@]}"; do
  tag="$(echo "${v%% *}" | tr '[:upper:]' '[:lower:]')"
  probe="$out/.probe.wav"; say -v "$v" "${fmt[@]}" -o "$probe" "test" 2>/dev/null && rm -f "$probe" || { echo "skip voice $v (not installed)"; continue; }
  for kw in "${keywords[@]}"; do say -v "$v" "${fmt[@]}" -o "$out/pos/${kw%%|*}__$tag.wav" "${kw#*|}"; done
  i=0; for s in "${negatives[@]}"; do i=$((i+1)); say -v "$v" "${fmt[@]}" -o "$out/neg/$(printf %02d $i)__$tag.wav" "$s"; done
done
echo "$(ls "$out/pos" | wc -l | tr -d ' ') keyword clips, $(ls "$out/neg" | wc -l | tr -d ' ') speech clips in $out"
