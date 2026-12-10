---
name: eval-geo-resolver
description: Run the fieldai golden set end to end (extraction LLM + validator + geo engine) and report location errors in metres, 95%-region coverage, region size, extraction F1 and pin/cloud status accuracy, per conditional and report type, compared to the last baseline. Use after changing a conditional, report type, prompt, extractor model, uncertainty parameter or data source, or when the user asks how accurate location resolution is.
---

# Evaluate the geo resolver

## Run

```bash
cd server
python -m fieldai.eval.geo_eval \
  --golden ../tests/golden \
  --llm recorded            # 'recorded' = cached responses (deterministic); 'live' = call the model
  [--only <kind-or-report>] [--model <id>] [--baseline eval/baselines/latest.json] \
  --out eval/runs/$(date +%Y%m%d-%H%M%S).json
```

Use `--llm live` when the prompt, schema or model changed (recorded responses would be stale; the runner
warns when a prompt hash isn't in the cache). Live runs against LM Studio need the model loaded. The
existing `vrec.understand.LLM.ready()` handles that.

## Metrics (per case, then aggregated per `kind` / report `type` / language)

| Metric | Definition | Target (initial) |
|---|---|---|
| `map_err_m` | geodesic distance MAP→truth (pyproj `Geod.inv`) | median within each case's `max_error_m` |
| `cover95` | truth inside the HPD-95 polygon | ≥ 0.90 (≈ 0.95 if calibrated) |
| `cover68` | truth inside HPD-68 | ≈ 0.68. Much higher means regions are too wide |
| `r95_m` | sqrt(area95/π) | lower is better *given* coverage |
| `status_acc` | status ∈ `expect.geometry.status_in` | ≥ 0.9 |
| `extract_f1` | constraint-level F1 on (kind, key params), order-insensitive | ≥ 0.9 |
| `type_acc` | report type accuracy + confusion matrix | ≥ 0.9 |
| `invented_coords` | any coordinate not from the engine (must be 0) | 0, **blocking** |

Coverage and r95 must be read together. A resolver that returns a 50 km cloud has perfect coverage and
no use. Flag kinds whose `cover68` > 0.85 as **over-wide** and whose `cover95` < 0.8 as **over-confident**.
These are the signals for tuning `sigma_ln`, κ and the proximity scales in `core/uncertainty.py`.

## Report to the user

1. One table per kind/type: n, median/p90 `map_err_m`, `cover68`, `cover95`, median `r95_m`, `status_acc`,
   `extract_f1`, plus the delta against the baseline (mark regressions > 10% or > 0.05 coverage).
2. The 5 worst cases: utterance, expected vs extracted constraints, MAP error, and which constraint dominated
   (the runner stores per-constraint log-likelihood at the truth point). Say whether the failure is
   **extraction** (wrong slots), **context** (bad fix, short track, wrong heading) or **resolution/data**
   (missing OSM/GIS features, wrong uncertainty).
3. Any `invented_coords` > 0 or validator bypass: stop and report it as a blocking bug.
4. Only update the baseline (`cp <run> eval/baselines/latest.json`) when the user asks.

## Rules

- Never "fix" a failing golden by editing its truth or tolerance unless the user confirms the golden is wrong.
- Never hit public Overpass/Nominatim from the eval. Missing fixtures mean the case is reported as
  `fixture_missing`, not run live.
