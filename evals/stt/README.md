# Speech recognition accuracy (plan 2.4)

**All audio here is synthetic.** Ten made-up field reports (`set.jsonl`), spoken by macOS text-to-speech
voices (Samantha, Eddy, Flo, Fred, Kathy, Ralph; US English), converted to 16 kHz mono FLAC as the phone
records. Text-to-speech is not a lineman on a windy road: these figures compare engines and settings with
each other. They say nothing about accuracy in the field. That needs recordings from real crews,
transcribed by people (the correction pairs of `PUT /sessions/{sid}/transcript-correction`).

## Run

From `services/api`, with a model directory on disk (models are not in git):

    uv run fieldvoice-stt-eval --model DIR --mode online --set ../../evals/stt/set.jsonl \
        --hotwords ../../evals/stt/hotwords.txt --out ../../evals/stt/result.json

`hotwords.txt` stands in for an org's lists (hazard types, materials, circuits), which the pipeline boosts.

## Gate

CI runs `tools/wer-gate.py`: `result.json` must be on the same set, engine, mode and hotword count as
`baseline.json`, and its WER at most 1 point worse. CI has no models, so whoever changes the engine,
decoding or boosting re-runs the eval and commits `result.json`; moving `baseline.json` is a deliberate
change with its reason in the commit message.

## Measured (2026-12-19, Apple M-series CPU, 2 threads, int8, synthetic set)

| Model (sherpa-onnx, streaming) | Hotwords | WER | Real-time factor |
|---|---|---|---|
| Zipformer en 20M 2023-02-17 (the phone's) | 0 | 55.6% | 0.017 |
| Zipformer en 2023-06-26 | 0 | 45.1% | 0.032 |
| NeMo FastConformer transducer 480 ms | 0 | 27.8% | 0.036 |
| NeMo FastConformer transducer 480 ms | 18 | **23.3%** (baseline) | 0.037 |

Without one second of leading silence the 20M Zipformer dropped the first words of most clips (68.4%
WER); `stt.py` pads it (`LEAD_PAD_S`). "o" and "oh" count as the same word.

Not measured yet: Parakeet TDT 0.6B v2, the appliance's model (needs the GPU box; plan 2.5).
