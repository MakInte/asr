# Transcript-to-fields extraction (Rscribe plan T7.2)

**Every transcript here is made up.** No real scouter's words are in this set yet. Real transcripts,
labelled by someone who knows the work, would beat all of these; add them as `cases/r*.json` when there
are some (with names, addresses and anything else personal taken out).

## What is here

| Path | What |
|---|---|
| `cases/b*.json` | 36 hand-written reports in the way scouters talk: pole numbers, "two spans east of", numbers as words, self-corrections ("P-1204, no, sorry, P-1240"), a hazard that turns out not to be ours, "no outage" |
| `cases/d*.json` | 6 second reports of the same or a nearby event, worded the way another scouter would |
| `cases/v*.json` | each `b` case as speech recognition might hand it over: made by `make_variants.py`, never edited by hand |
| `pairs.jsonl` | duplicate, related and unrelated pairs of cases, for duplicate and link suggestions (T7.22) |
| `vocab/default.json` | the made-up utility's lists: materials, circuits, id formats and protocols. Hazard types are the built-in ones |
| `baseline-rules.json` | the rules alone. CI runs this part again |
| `baseline.json`, `result.json` | rules plus a model: the baseline, and the last run's result |

A case's `expected` holds the fields a person would fill in from the words. A field it leaves out has its
empty value: no hazard, no id, `energized: unknown`, no materials. So an id nobody said counts as an error.
`severity` is never below the org's own rule for the expected hazard (the hazard type's severity, at least
high for a safety hazard). `protocol_refs` are labelled but not scored until the extractor gives them (T7.26).

Labelling choices, so new cases follow them:
* `asset_type` is the equipment the report is about. A bare pole-format id ("by P-1043") is a pole. A
  report about a feeder with no equipment named is `circuit`. Equipment named only as context ("the
  recloser locked out") is not the asset.
* `asset_id` is the id as said, the first one when two are said, the corrected one after a correction.
* `materials` are what the scouter says is needed, not every piece of equipment named.
* `customers_out` is a count of customers or houses without power; "sixty customers on it" is not one.

## Run

From `services/api`:

    uv run fieldvoice-extract-eval --rules-only --cases ../../evals/extract/cases --out ../../evals/extract/baseline-rules.json
    uv run fieldvoice-extract-eval --url http://127.0.0.1:18091/v1 --model qwen3-8b-q4_k_m-llama.cpp \
        --cases ../../evals/extract/cases --out ../../evals/extract/result.json

`--url` is any OpenAI-compatible chat endpoint (or `FV_LLM_URL` and `FV_LLM_MODEL`): vLLM, llama.cpp's
`llama-server`, or Ollama. After editing a `b` case, re-run `python3 evals/extract/make_variants.py`.

## Gate

`tools/extract-gate.py` fails when a result is on another set or engine than its baseline, has any
severity below the rules' own (zero tolerance), lost more than 2 points on any field, has more cases
below the org's rule for their hazard, or a lower JSON-valid rate. A slower p95 is only a warning: it
depends on the machine. CI runs the rules-only eval itself, and gates the committed `result.json`,
because CI has no model. Whoever changes the prompt, the schema, the model or the rules re-runs the eval
and commits `result.json`; moving a baseline is a deliberate change with its reason in the commit message.

## Measured (2026-12-23, Apple M5 Pro 48 GB, llama.cpp b10964 with Metal)

| Engine | Hazard | Severity | Safety | Asset type | Asset id | Circuit | Energized | Customers out | Materials | All fields | Below org rule | p50 / p95 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Rules only | 59.0% | 66.7% | 85.9% | 64.1% | 59.0% | 92.3% | 88.5% | 85.9% | 88.5% | 12.8% | 22 | n/a |
| Rules + Qwen3-8B Q4_K_M, T7.2 prompt (first baseline) | 73.1% | 52.6% | 74.4% | 64.1% | 57.7% | 93.6% | 67.9% | 83.3% | 35.9% | 1.3% | 11 | 2.6 s / 5.0 s |
| Rules + Qwen3-8B Q4_K_M, T7.3 schema, prompt and grounding | 76.9% | 79.5% | 83.3% | 80.8% | 80.8% | 100.0% | 92.3% | 96.2% | 88.5% | 29.5% | 3 | 2.8 s / 3.9 s |
| Rules + Qwen3-VL-30B-A3B-Instruct Q4_K_M, T7.4 (the baseline now) | 78.2% | 84.6% | 93.6% | 80.8% | 84.6% | 100.0% | 96.2% | 96.2% | 89.7% | 41.0% | 2 | 1.7 s / 2.6 s |

Accuracies are normalised. Every model answer was valid JSON, and no final severity was below the
rules' own. llama-server's resident memory was 6.2 GB. Two runs of the T7.3 row gave the same answer
for every case (temperature 0).

The first baseline listed every catalogue material at quantity 0 and marked lines energized when nothing
was said. T7.3 fixed that with a closed schema (every field required, null when not said; materials only
from the catalogue, quantity at least 1; an id must contain a digit) and a prompt that spells out each
field. Its first run then lost asset id and circuit points: Qwen3-8B wrote "NORTH" as the circuit of
reports naming none and put the feeder's code in asset_id. So the server now drops a model id whose
digits the words can't spell, or that is a circuit's code, and a circuit none of whose words were said;
and a model's severity is never below the org's rule for the hazard the model itself named.

Still wrong most often: severity when the scouter downplays or the hazard is taken back ("scratch that,
it's a phone line"), and hazard on reports of damage with no hazard word. The T7.4 bake-off
(`evals/models/README.md`) moved the baseline to Qwen3-VL-30B-A3B: every field up or level, all-fields-exact
29.5% → 41.0%, faster.
