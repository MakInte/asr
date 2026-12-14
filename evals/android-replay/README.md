# Android fixture replay (T3.7, 08 §9.2)

Each directory here is one case: audio played into the real capture pipeline (ring, the real
sherpa-onnx KWS and Silero VAD, the capture controller and reducer, chunk writer, sealer), with timed
injections, and what must come out. The same files run in two places:

| Where | Test | Engines |
|---|---|---|
| JVM | `capture-sdk` `FixtureReplayTest` (`./gradlew :capture-sdk:testDebugUnitTest --tests 'fieldvoice.capture.sdk.replay.*'`) | the APK's model files on sherpa-onnx's host natives (macOS arm64, Linux x64) |
| Device | `capture-sdk` `FixtureReplayOnDeviceTest` (`connectedDebugAndroidTest`, class filter) | `Listening.create`: the sherpa-onnx AAR, as the app runs it |

Time is virtual (200 ms of audio, then the 250 ms heartbeat's work), so a run is deterministic and fast.
The JVM run writes `report.json` here when every case ran.

## Inputs (not committed)

- Models: `apps/android/tools/fetch-models.sh` (pinned sha256) into `apps/android/models/`.
- Speech clips: `apps/android/tools/make-kws-fixtures.sh` (macOS `say`) into `evals/wakeword/audio/`.
- Read-back clips (T4.4): the same script renders every line of `tts_lines.txt` in the read-back voice
  into `evals/wakeword/audio/tts/<sha1[:10]>__<voice>.wav`, with a `.words` file next to it ("charOffset
  frame" per word, measured by rendering each prefix) for the fake player's word timings
  (`--tts-only` makes just these). A review case also needs the `schemas/fixtures/review-bundle` reports.

Without them every test skips with the reason. `-Pfieldvoice.replay.required=true` turns a skip into
a failure (CI's `replay` job). The device test's APK carries the cases, only the clips they name, and
the models (test APK only, never the AAR).

## Files

`script.yaml`:

```yaml
description: ...
voices: [samantha, eddy, fred]      # run once per voice; every run must pass
noise: {floor: 30, cab: {snr_db: 10}}  # gaussian floor (LSB); optional synthetic truck-cab noise
route: builtin                     # or bt_sco: the mic at the shift start
audio:                             # composed in order (or put a 16 kHz mono PCM16 audio.wav next to it)
  - quiet: 2.0
  - say: start.okay_field_voice    # evals/wakeword/audio/pos/<keyword_id>__<voice>.wav
    as: wake                       # a label for times
  - talk: 1                        # evals/wakeword/audio/neg/01__<voice>.wav (speech with no keyword)
    trim: true                     # cut the TTS lead-in/tail (run two clips together with no pause)
  - mark: here                     # a zero-length label
inject:
  - call: [report.offset-1.0, call.end]
  - zero_run: [a, b]
  - client_silenced: [a, b]
    other_app: false
  - route: report.end
    to: builtin
    reason: device_removed
  - read_error: 12.0
    lost_ms: 200
  - button: record                 # record, hazard, mark_urgent, stop, stop_shift
    at: 3.0
review:                            # voice review (T4.4): a report arrives in Room's voice queue
  - at: 1.0
    fixture: hazard-pin            # schemas/fixtures/review-bundle/<fixture>.json
    urgent: false
tts: {voice: ralph, gain_db: -6}   # the read-back: rendered in this voice, mixed into the mic at this gain
pending: T4.5                      # defined, but waits for that ticket: reported as skipped
```

A time is seconds, or `label[.start|.onset|.offset|.end][±seconds]`: `onset`/`offset` are the clip's
first/last voiced sample (above ±300), `start`/`end` the segment's edges.

`expect.yaml` (anything left out isn't checked):

```yaml
sessions:                          # exactly these, in start order
  - trigger: wake_word
    start: {at: wake.onset, tol: 0.15}
    end_reason: end_phrase
    end: end.offset .. end.offset+1.5
    chunks: 1                      # or {min: 1, max: 2}
    epochs: [0, 1]                 # epochs the chunks come from
    events: {end_rejected: 1}      # Session log events by wire type
    urgent: true
shift:
  final: idle                      # state when the audio has played
  states: [starting, idle, recording, closing, finalizing, idle]
  pauses: [phone_call]
  wakes_ignored: 0
  earcons: {knock: [report.offset+8 .. report.offset+9.2]}   # or a count
  said: [call_report_saved]
  not_said: [mic_blocked]
review:                            # T4.4: the voice review's outcomes
  commands: [confirm]              # command roles the coordinator took (shift log `command` events)
  revisions: [confirm+escalate]    # confirm | discard, +escalate, +implicit; in order
  deferred: [voice_again, screen]  # each MarkDeferred, in order
  cut: answer.offset .. answer.offset+1.2   # when the read-back was cut (barge-in); false = never cut
  lines: ["Tree on lines", "Sent."]         # lines said, in order, each matched by its prefix
```

**The read-back in the mic.** With a `review:`, the runner runs a `ReviewCoordinator` (slot answers
off, as in the service) and a fake TTS player: each line it is asked to say is mixed into the case's
audio 200 ms ahead of the recorder, at `tts.gain_db`, reporting each word's start from the `.words`
file (Android's `onRangeStart`) and its end; a barge-in stops it mid-clip. The sound the phone makes is
therefore in the mic exactly where it would be on a loudspeaker with no echo cancelling, so the real
spotter has to hear the worker through it, and the echo guard has to keep the phone from hearing
itself ("yes confirm" is in the hint it says). Earcons are not mixed in.

## Cases

| Case | 08 §9.2 | Voices |
|---|---|---|
| clean_wake_report | clean wake + report | samantha, eddy, fred |
| wake_in_truck_cab_noise | wake in truck-cab noise (synthetic, 10 dB SNR) | samantha, fred |
| end_phrase_mid_sentence | end phrase mid-sentence must not stop | samantha, eddy, fred |
| missed_end_word | missed end word → knock at 8 s → stop at 28 s | samantha, eddy, fred |
| continue_within_3s | "continue" within 3 s | samantha, eddy, fred |
| cancel | cancel | samantha, shelley |
| call_interruption | call interruption | samantha, fred |
| mic_blocked | mic blocked | samantha, eddy, fred |
| bt_drop_mid_report | BT drop mid-report | samantha, eddy, fred |
| tts_barge_in | TTS barge-in: "yes confirm" over the read-back (-6 dB) cuts it and confirms with escalation | samantha |
| tts_echo_not_a_command | the read-back alone (0 dB, its hint names "yes confirm") is never taken as a command: re-prompt, then the screen | samantha |
| wake_during_read_back | the wake word over the read-back starts a report; the review is voiced again after it, then left for the screen | samantha |

The Kannada end-word case is left out (US pilot).

**Recall over the read-back is low** with no echo cancelling: with the read-back at -6 dB, of samantha,
eddy, fred, albert and kathy only samantha's "yes confirm" and wake phrase are heard (with no read-back:
3 of 5 for "yes confirm" in the boosted `review_tts` set, 4 of 5 without the boost). The three cases
check what the pipeline does with what it hears; the phone turns on `AcousticEchoCanceler` while it
speaks, which the replay can't model. No run in any voice or gain had the phone confirm itself.

**The voices are the ones the engine hears.** The clips are synthetic TTS, and the keyword spotter
misses some of them (about 27 % of keyword clips, `evals/wakeword/report.json`; on the emulator,
"cancel recording" in fred's voice is missed although the host build hears it). These cases test what
the pipeline does with what it hears: starts, ends, rejections, pauses and timings. Recall on real
voices is M1's field set (03 §2.2), not this suite. A voice that stops passing after an engine or
threshold change is a recall change to look at in `evals/wakeword/report.json`, not a reason to drop it
silently.
