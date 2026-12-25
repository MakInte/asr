# Protocol retrieval eval (Rscribe T7.26)

Synthetic: two guides written for this eval (`guides/`, not any utility's procedures) and 32 cases
(`cases.jsonl`): 15 reports (summary, hazard, asset type), 13 questions the guides answer, 4 they don't.
Each case names the sections that apply (`expect`, the end of the heading path); out-of-scope ones name none.

    cd services/api
    uv run fieldvoice-protocol-eval --embed-url http://127.0.0.1:18096/v1 --llm-url http://127.0.0.1:18099/v1

Both endpoints are llama-server: `--embedding --pooling last` on Qwen3-Embedding-0.6B Q8_0, and
`--jinja -c 16384 -np 2` on Qwen3-VL-30B-A3B-Instruct Q4_K_M. Without `--llm-url` only retrieval is scored.

## Result (`result.json`, 2026-12-23, M5 Pro 48 GB)

| | |
|---|---|
| chunks | 17 from 2 guides |
| retrieval hit@1 / hit@3 / hit@8, MRR (28 answerable cases) | 0.929 / 1.0 / 1.0, 0.964 |
| model quotes kept by the check (before) | 36 of 36 (1.0) |
| kept quotes that are the guide's text at their offset (after; must be 1.0) | 1.0 |
| kept quotes in an expected section | 0.833 |
| reports with a quote from an expected section | 13 of 15 |
| answerable questions answered, with a right quote | 13 of 13 |
| out-of-scope questions refused | 4 of 4 |
| latency p50 / p95: retrieval (embed the query + rank) | 14 / 15 ms |
| latency p50 / p95: the model's quoting | 1.1 / 2.2 s |

The misses:
* r07 "top of pole 3302 is smoking": the right section ranked first but the model quoted nothing, though
  3.4 says a burning pole top is a fire hazard.
* r15 "road blocked by a fallen tree, no lines": no quote; the expected sections (reporting, public safety)
  are general, and a model passing them over is defensible.
* Most quotes outside an expected section are fair calls (a limb on a line also gets the vegetation guide's
  storm-work rule; a crowd at a broken pole gets the public-safety cones rule). The labels are narrow.

The model copied every quote exactly here (the whitespace-tolerant match wasn't needed); a PDF's line breaks
will need it. Every figure is from synthetic text: real utility procedures, longer and with tables, will
score lower and are the test that counts.
