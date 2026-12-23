# Speech recognition accuracy (plan 2.4)

**All audio here is synthetic.** Ten made-up field reports (`set.jsonl`), spoken by macOS text-to-speech
voices (Samantha, Eddy, Flo, Fred, Kathy, Ralph; US English), converted to 16 kHz mono FLAC as the phone
records. Text-to-speech is not a lineman on a windy road: these figures compare engines and settings with
each other. They say nothing about accuracy in the field. That needs recordings from real crews,
transcribed by people (the correction pairs of `PUT /sessions/{sid}/transcript-correction`).

## Run

From `services/api`, with a model directory on disk (models are not in git):

    uv run fieldvoice-stt-eval --model DIR --mode offline --set ../../evals/stt/set.jsonl \
        --hotwords ../../evals/stt/hotwords.txt --threads 4 --out ../../evals/stt/result.json

The baseline is Parakeet TDT 0.6B v2 int8, the appliance's engine (T7.4, `evals/models/README.md`).
`set-snr10.jsonl` and `set-snr0.jsonl` are the same clips in brown noise (`make_noisy.py`, repeatable).
An engine that doesn't run in process (whisper.cpp) is scored from its output: `whisper_cpp.py`, then
`--hypotheses FILE --engine NAME`.

`hotwords.txt` stands in for an org's lists (hazard types, materials, circuits), which the pipeline boosts.

## Gate

CI runs `tools/wer-gate.py`: `result.json` must be on the same set, engine, mode and hotword count as
`baseline.json`, and its WER at most 1 point worse. CI has no models, so whoever changes the engine,
decoding or boosting re-runs the eval and commits `result.json`; moving `baseline.json` is a deliberate
change with its reason in the commit message. The gated figure is `wer_written`: word error rate with
number formatting forgiven ("P-1001" for "p one zero zero one"), since Parakeet writes digits.

## Measured (2026-12-19, Apple M-series CPU, 2 threads, int8, synthetic set)

| Model (sherpa-onnx, streaming) | Hotwords | WER | Real-time factor |
|---|---|---|---|
| Zipformer en 20M 2023-02-17 (the phone's) | 0 | 55.6% | 0.017 |
| Zipformer en 2023-06-26 | 0 | 45.1% | 0.032 |
| NeMo FastConformer transducer 480 ms | 0 | 27.8% | 0.036 |
| NeMo FastConformer transducer 480 ms | 18 | **23.3%** (baseline) | 0.037 |

Without one second of leading silence the 20M Zipformer dropped the first words of most clips (68.4%
WER); `stt.py` pads it (`LEAD_PAD_S`). "o" and "oh" count as the same word.

Parakeet TDT v2/v3 and Whisper large-v3-turbo, clean and in noise: `evals/models/README.md` (2026-12-23).
Parakeet v2 int8 on 4 CPU threads: 10.3% written WER clean, 17.9% at 0 dB, real-time factor 0.03.
