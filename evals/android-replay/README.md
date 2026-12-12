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
pending: T4.4                      # defined, but waits for that ticket: reported as skipped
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
```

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
| tts_barge_in | TTS barge-in | pending T4.4 |

The Kannada end-word case is left out (US pilot).

**The voices are the ones the engine hears.** The clips are synthetic TTS, and the keyword spotter
misses some of them (about 27 % of keyword clips, `evals/wakeword/report.json`; on the emulator,
"cancel recording" in fred's voice is missed although the host build hears it). These cases test what
the pipeline does with what it hears: starts, ends, rejections, pauses and timings. Recall on real
voices is M1's field set (03 §2.2), not this suite. A voice that stops passing after an engine or
threshold change is a recall change to look at in `evals/wakeword/report.json`, not a reason to drop it
silently.
