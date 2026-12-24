# Search eval

How well `GET /search` finds the reports a question means. `reports.jsonl` has 54 made-up field reports, their
fields filled in by the real extraction model. `queries.jsonl` has 48 made-up searches with the reports each
should find.

    cd services/api && uv run fieldvoice-search-eval --db postgresql://... --url http://127.0.0.1:18095/v1

`--db` is any Postgres; nothing is kept in it. Words are matched with the SQL functions of migration 0053, and
meaning with search.py's query instruction, floor and weights.

## Results (2026-12-24, qwen3-embedding-0.6b)

Measured: embeddings on an Apple M5 Max 48 GB, llama.cpp build 13368. `result.json` is this run.

Recall in the first ten / mean reciprocal rank of the first right report:

| searches | example | words only | meaning only | **both (shipped)** |
|---|---|---|---|---|
| 6 ids | `P-1043` | 0.90 / 0.92 | 0.51 / 0.50 | **0.93 / 0.92** |
| 12 words | `leaking oil` | 0.98 / 1.00 | 0.70 / 0.75 | **0.98 / 1.00** |
| 22 sentences | the same thing said another way | 0.30 / 0.32 | 0.77 / 0.79 | **0.87 / 0.91** |
| 8 with no answer: results shown | | 0 | 0.25 | **0.25** |

* **The transcript is embedded, not the summary.** In an earlier run on the same files, vectors of the summary
  without an instruction found 0.83 of the sentences' reports and 0.42 of the words', against 0.93 and 0.87 for
  the transcript (at floors of 0.45 to 0.5).
* **Matching any word is not mixed in.** It added nothing to the ranking, and alone gave about six results to a
  search that has no answer. It is used only when the model doesn't answer and no record has every word.

## What this doesn't show

* The floor (0.5) and the weights were chosen on these same 48 searches, so the figures are optimistic.
* 54 reports is a small pile. In a big storm more unrelated reports pass the floor.
* The reports are synthetic and clean. Real transcripts have recognition errors.
* A fault filed at the desk, with no report, has no vector. It is found by its words, number or asset only.
