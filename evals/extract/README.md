# Transcript-to-fields extraction (Rscribe plan T7.2)

**Every transcript here is made up.** No real scouter's words are in this set yet. Real transcripts,
labelled by someone who knows the work, would beat all of these; add them as `cases/r*.json` when there
are some (with names, addresses and anything else personal taken out).

## What is here

| Path | What |
|---|---|
| `cases/b*.json` | 36 hand-written reports in the way scouters talk: pole numbers, "two spans east of", numbers as words, self-corrections ("P-1204, no, sorry, P-1240"), a hazard that turns out not to be ours, "no outage" |
| `cases/w*.json` | 12 reports written for the wider fields (T7.27): road access, the crew and equipment needed, places, a tie to an earlier report, photos named by number, a note for the crew |
| `cases/d*.json` | 6 second reports of the same or a nearby event, worded the way another scouter would |
| `cases/v*.json` | each `b` case as speech recognition might hand it over: made by `make_variants.py`, never edited by hand |
| `pairs.jsonl` | duplicate, related and unrelated pairs of cases, for duplicate and link suggestions (T7.22) |
| `vocab/default.json` | the made-up utility's lists: materials, circuits, id formats and protocols. Hazard types are the built-in ones |
| `baseline-rules.json` | the rules alone. CI runs this part again |
| `baseline.json`, `result.json` | rules plus a model: the baseline, and the last run's result |

A case's `expected` holds the fields a person would fill in from the words. A field it leaves out has its
empty value: no hazard, no id, `energized: unknown`, no materials. So an id nobody said counts as an error.
`severity` is never below the org's own rule for the expected hazard (the hazard type's severity, at least
high for a safety hazard). `protocol_refs` are labelled but not scored here: protocol references come
from the protocol index after a report is filed (T7.26, `evals/protocols`).

### The wider fields (T7.27)

`expected.wide` labels them on 17 cases (the `w` cases, b01, b09, b15, b17 and d06) and so on the 4
variants of those b cases: 21 in all. They are scored apart (`wide` in the result), so the older numbers
keep their meaning:
* `road_access` and `crew_type_needed`: exact. A case that leaves one out expects `unknown`;
* `location_phrases` and `equipment_needed`: every labelled phrase overlaps one given and every given one a
  labelled one (one inside the other, case, punctuation and number words aside). An extra place counts
  against, as a crew sent to it would;
* `related_mentions`: given or not, as the label has one or not; the wording varies;
* `photo_refs`: the photo numbers.

The headline and the note for the crew are free text and not scored; the server drops either if it holds
a number the words can't spell (extract.ground). A label's places and photos are in the words, as ground()
demands of the model; a variant keeps its base's label over the words recognition garbled.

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
    uv run fieldvoice-extract-eval --url http://127.0.0.1:18099/v1 --model qwen3-vl-30b-a3b-q4_k_m-llama.cpp \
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

The rows before T7.27 are on the 78 cases there were then; the T7.27 rows on 90.

| Engine | Hazard | Severity | Safety | Asset type | Asset id | Circuit | Energized | Customers out | Materials | All fields | Below org rule | p50 / p95 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Rules only | 59.0% | 66.7% | 85.9% | 64.1% | 59.0% | 92.3% | 88.5% | 85.9% | 88.5% | 12.8% | 22 | n/a |
| Rules + Qwen3-8B Q4_K_M, T7.2 prompt (first baseline) | 73.1% | 52.6% | 74.4% | 64.1% | 57.7% | 93.6% | 67.9% | 83.3% | 35.9% | 1.3% | 11 | 2.6 s / 5.0 s |
| Rules + Qwen3-8B Q4_K_M, T7.3 schema, prompt and grounding | 76.9% | 79.5% | 83.3% | 80.8% | 80.8% | 100.0% | 92.3% | 96.2% | 88.5% | 29.5% | 3 | 2.8 s / 3.9 s |
| Rules + Qwen3-VL-30B-A3B-Instruct Q4_K_M, T7.4 | 78.2% | 84.6% | 93.6% | 80.8% | 84.6% | 100.0% | 96.2% | 96.2% | 89.7% | 41.0% | 2 | 1.7 s / 2.6 s |
| Rules only, T7.27 (90 cases) | 60.0% | 66.7% | 85.6% | 66.7% | 64.4% | 93.3% | 88.9% | 86.7% | 90.0% | 17.8% | 26 | n/a |
| Rules + Qwen3-VL-30B-A3B-Instruct Q4_K_M, T7.27 wider schema (the baseline now) | 76.7% | 86.7% | 93.3% | 80.0% | 86.7% | 100.0% | 96.7% | 97.8% | 91.1% | 41.1% | 2 | 2.1 s / 3.2 s |

The wider fields, on the 21 cases that label them:

| Engine | Road | Crew | Places | Equipment | Earlier report | Photos | All six |
|---|---|---|---|---|---|---|---|
| Rules only | 90.5% | 0.0% | 9.5% | 100.0% | 100.0% | 100.0% | 0.0% |
| Rules + Qwen3-VL-30B-A3B, T7.27 | 100.0% | 90.5% | 71.4% | 90.5% | 100.0% | 100.0% | 61.9% |

The rules hear road words, equipment, "the one I called in" and "the second photo"; the crew and the places
are the model's. Its misses: an extra place that is where the damage lies ("across the road", "across two
driveways"), a bucket truck nobody asked for (b01, v15), a line crew for a service drop (b15).

What the wider prompt cost on the 78 older cases: three hazards (b22 and v22 smoke from a cutout read as
arcing; v28 two blown transformers read as an outage), against severity, asset id and customers-out gains.
The first T7.27 run found the prompt's own examples copied into answers: the example id P-1043 and the gate
code 4411 turned up in headlines and notes of reports that said neither. The examples went from the
headline and note lines (the asset id ones stay: without them the model wrote ids without their letter,
asset id 86.7% → 77.8% on the 90 cases), and the server now drops a headline or note with a number the words can't spell
and a place that is only an id.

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
