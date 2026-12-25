# Model bake-off (Rscribe plan T7.4)

Measured 2026-12-23 on an Apple M5 Pro with 48 GB (the appliance floor). LLMs ran on llama.cpp
(`llama-server` build 13368, Metal, `-ngl 99 -c 8192 --jinja`), one at a time, with nothing else loaded.
Speech models ran through `fieldvoice-stt-eval`: sherpa-onnx on the CPU with 4 threads, and whisper.cpp
(Homebrew, Metal).

**Every input is synthetic.** The extraction cases are 78 made-up reports (`evals/extract/cases`). The
speech set is 10 made-up reports read by macOS voices (`evals/stt/set.jsonl`), plus the same clips in brown
noise at 10 dB and 0 dB SNR (`evals/stt/make_noisy.py`). These numbers rank the engines against each
other. They don't measure accuracy in the field. Real scouter recordings, with their corrected
transcripts, would change the ranking more than anything here.

## Choice

| Role | Model | Why |
|---|---|---|
| Extraction (and photo captions, T7.28) | **Qwen3-VL-30B-A3B-Instruct Q4_K_M** (Apache-2.0, ungated) | 41.0% of cases exactly right on every field, against 29.5% for Qwen3-8B. That is 3 cases short of Qwen3-32B, at 1/7 of its latency. It also reads photos, so one model does both jobs and the 20 GB budget isn't spent twice. |
| Speech to text | **Parakeet TDT 0.6B v2 int8** (CC-BY-4.0, ungated), unchanged | Best on clean speech. Within 1 to 2.5 points of Whisper turbo in noise, at less than half the decode time, and it takes the org's hotwords. v3 adds languages the US-only pilot doesn't need, and wasn't better on English. |
| Report vectors (T7.25) | **Qwen3-Embedding-0.6B Q8_0** (Apache-2.0, ungated) | Not part of the bake-off: picked for size (0.6 GB, about 13 ms a report on the Mac) and because it runs on the same llama.cpp image. Measured in `evals/embed/result.json`: it separates topics but not duplicates from near neighbours, so linking uses it as a small bonus only. |

The new defaults are in `deploy/appliance/docker-compose.yml`, `deploy/docker-compose.yml`, `settings.py` and
`birdseye ai install`. The gates moved too: `evals/extract/baseline.json` and `evals/stt/baseline.json`.
Attribution for the CC-BY weights is in `deploy/appliance/MODEL-NOTICES.md`, which is shipped in the models
artefact as `models/NOTICE.md`.

On a GPU with 24 GB (an L4), the VL-30B model does not fit next to Parakeet. Set `FV_LLM_GGUF` and
`FV_LLM_MODEL` back to Qwen3-8B there (`deploy/README.md`).

## Extraction (`fieldvoice-extract-eval`, rules + model, 78 cases)

| Model (Q4_K_M GGUF) | All fields | Hazard | Severity | Safety | Asset type | Asset id | Energized | Customers out | Materials | p50 / p95 | Weights | Peak footprint | Load |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Qwen3-8B (the earlier baseline) | 29.5% | 77% | 79% | 83% | 81% | 81% | 92% | 96% | 87% | 2.3 s / 3.3 s | 5.0 GB | 1.3 GB | 8 s |
| Qwen3-VL-8B-Instruct | 35.9% | 78% | 78% | 87% | 79% | 83% | 92% | 96% | 90% | 2.3 s / 3.2 s | 5.0 + 1.2 GB | 2.4 GB | 4 s |
| Qwen3-30B-A3B (MoE) | 37.2% | 76% | 81% | 90% | 82% | 83% | 94% | 92% | 90% | 1.3 s / 1.7 s | 18.6 GB | 1.0 GB | 6 s |
| **Qwen3-VL-30B-A3B-Instruct (MoE)** | **41.0%** | 78% | 85% | 94% | 81% | 85% | 96% | 97% | 90% | 1.2 s / 1.5 s; 1.7 s / 2.6 s on a re-run | 18.6 + 1.1 GB | 2.0 GB | 8 s |
| Qwen3-32B (dense) | 44.9% | 77% | 83% | 90% | 83% | 88% | 94% | 97% | 90% | 9.0 s / 11.3 s | 19.8 GB | 2.2 GB | 8 s |

Notes on the table:

- Circuit was 100% for every model, and every answer was valid JSON.
- No final severity was below the org's rule.
- At temperature 0, a re-run of the VL-30B differed in one case: customers out, 97% → 96%. All fields stayed at 41.0%. Latency varied by about 40% between runs.
- *Weights* is the GGUF file, plus the vision projector (`mmproj`, F16) for the VL models. llama.cpp maps the file into memory, and macOS counts those pages as "mapped file" rather than in the process footprint; about 17 GB was resident for each 30B-class model. *Peak footprint* covers the rest: KV cache, compute buffers and the projector. So the VL-30B needs roughly 21–22 GB in all.
- With the `-c 16384 -np 2` the appliance uses, the KV cache grows by about 1.6 GB more.

The gap between VL-30B-A3B and 32B is 3 of 78 cases, which is within what a different made-up set would
move. Their difference in latency is not. Severity and hazard stay the weakest fields for every model:
scouters who downplay a hazard, or take something back, still trip them up (`evals/extract/README.md`).

## Speech to text (`fieldvoice-stt-eval`, 10 clips, 117–133 reference words)

`wer` is over spoken-form words, the old gate figure. It penalises an engine for writing "P-1001" where
the reference says "p one zero zero one". `wer_written` scores what was heard whatever the number
formatting (`accuracy.written`), so it is the fair comparison between engines that spell numbers out and
engines that write digits. It is now the gate's figure. Hotwords: the 18 of `evals/stt/hotwords.txt` for
sherpa-onnx engines; whisper.cpp got none.

| Engine | Clean, written (spoken) | 10 dB SNR | 0 dB SNR | Real-time factor | Peak RSS |
|---|---|---|---|---|---|
| NeMo FastConformer 480 ms streaming (old dev baseline) | 27.4% (23.3%) | 32.5% | 37.6% | 0.03 | 0.4 GB |
| **Parakeet TDT 0.6B v2 int8** | **10.3%** (27.1%) | **10.3%** | 17.9% | 0.031 | 1.5 GB |
| Parakeet TDT 0.6B v3 int8 | 13.7% (28.6%) | 12.8% | 17.9% | 0.026 | not measured |
| Whisper large-v3-turbo (whisper.cpp, Metal) | 12.0% (29.3%) | 11.1% | **15.4%** | 0.074–0.154 | 1.9 GB |

The bake-off found a bug in the pipeline. In offline mode, Parakeet returned **nothing at all** for a
clip whose speech started on its first sample (clip 06, 13 words lost), but transcribed all of it once
given half a second of silence first. A phone recording that starts as the button is pressed does that,
so `stt.py` now pads offline audio by 0.5 s (`OFFLINE_LEAD_PAD_S`, `tests/test_stt.py`). The figures above
are after the fix. Before it, Parakeet v2 scored 23.1% on clean speech.

Most of the remaining errors are close-sounding words: "glass three" for "class three", "told" for
"pole", "four hundred two" for "four oh two". Extraction's checks (T7.3) and the scouter's own check of the
transcript (T7.5) are where those get caught.

## Re-run

    # LLMs: each GGUF on llama-server :18092, then
    uv run fieldvoice-extract-eval --cases ../../evals/extract/cases --url http://127.0.0.1:18092/v1 --model NAME --out X
    # Speech
    uv run fieldvoice-stt-eval --model DIR --mode offline --set ../../evals/stt/set-snr0.jsonl --hotwords ../../evals/stt/hotwords.txt --threads 4
    python3 ../../evals/stt/whisper_cpp.py --model ggml-large-v3-turbo.bin --set ../../evals/stt/set.jsonl --out hyp.jsonl
    uv run fieldvoice-stt-eval --hypotheses hyp.jsonl --engine whisper.cpp:ggml-large-v3-turbo --set ../../evals/stt/set.jsonl

All weights were downloaded over plain HTTPS without an account; the GGUF files come from Qwen's own
`Qwen/*-GGUF` repositories on Hugging Face.
