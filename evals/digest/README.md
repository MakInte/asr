# Digest wording

`GET /digest` counts by fixed rules. Where an organization turns on `digest_ai_draft`, a supervisor can ask the local
chat model to put those lines into a few sentences (`services/api/src/fieldvoice_api/digestdraft.py`). This measures
two things: whether the sentences can be trusted, and what a draft costs the reports that share the model.

    uv run fieldvoice-digest-eval quality --url URL --model NAME --n 60 --seed 8 --out ../../evals/digest/result.json
    uv run fieldvoice-digest-eval load    --url URL --model NAME --rate 12 --rate 20 --out ../../evals/digest/load.json

Measured 2026-12-24 on the Mac Studio (Apple M5 Max 48 GB, llama.cpp build 13368, `-c 16384 -np 2`) with
Qwen3-VL-30B-A3B-Instruct Q4_K_M.

## The sentences (`result.json`)

60 made-up digests, from the real rules over random faults. The prompt and checks were adjusted on seed 7; these are
seed 8.

| | |
|---|---|
| sentences kept / dropped by the checks | 342 / 0 |
| drafts with nothing left | 0 of 60 |
| attention lines the model left out | 0 of 84 |
| time for one draft, p50 / p95 / max | 1.65 / 2.16 / 2.25 s |

271 of the 342 sentences are a digest line, word for word or with its numbers spelled out. The other 71 were compared
with their lines by hand on 2026-12-24: none said something the lines do not, with no wrong number, crew or
place. The wording is sometimes clumsy: "the longest for" about a single fault, "2 info".

What the checks catch: a number, duration, severity count or name that is not in the lines the sentence cites; a time
window put on a line without one; words that claim a trend, a cause or advice. What they can't: a sentence that uses
the right numbers and says something else with them. So the draft is labeled as one, links each sentence to its
lines, and an attention line the model skips is added in the rules' own words.

Before the last changes (seed 7, same day) the checks dropped 10 of 338 sentences, 6 attention lines were lost with
them, and one kept sentence in the run before that put "in the last 12 h" on a count of crews working now.

## What it costs reports (`load.json`)

30 extraction requests a run, one at a time as the worker does, from arrival to answer. Drafts are written back to
back, far more than people will ask for.

| Reports a minute | Drafts | Extraction p50 / p95 / max | Drafts written |
|---|---|---|---|
| 12 | none | 1.33 / 1.53 / 1.56 s | 0 |
| 12 | queued behind reports (shipped) | 2.25 / 2.96 / 3.04 s | 66 |
| 12 | beside reports | 1.70 / 2.04 / 2.07 s | 81 |
| 20 | none | 1.26 / 1.48 / 1.49 s | 0 |
| 20 | queued behind reports (shipped) | 1.72 / 2.80 / 2.82 s | 33 |
| 20 | beside reports | 1.70 / 2.03 / 2.06 s | 45 |

A report waits at most for the one draft already being written: 1.5 s more here, against a target of 5 minutes from
upload to map. Beside is a little faster at these rates, but it would keep running, and slow every report, when
reports pile up. Queued, a draft is not started while any report waits.

## Limits

- The digests are made up. Real crew and circuit names are longer and stranger.
- Extraction only: speech-to-text runs elsewhere on the server and was not part of the load.
- One model, one machine. No NVIDIA figures.
