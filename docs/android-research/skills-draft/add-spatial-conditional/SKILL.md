---
name: add-spatial-conditional
description: Scaffold a new spatial "conditional" (a kind of spoken location phrase such as "two poles past the bridge" or "upstream of the dam") for the fieldai geo engine. Adds a pydantic schema, prompt fragment with few-shots, resolver that returns a likelihood field, unit tests and golden utterances, then runs the geo eval. Use when the user wants the system to understand a new type of spatial or relative reference, or when eval shows a phrase type is unsupported.
---

# Add a spatial conditional

A conditional turns one kind of spoken spatial phrase into a **soft constraint** (a log-likelihood field
on the local grid). It never produces coordinates from the LLM. Design reference:
`docs/android-research/05-geo-resolution-and-ai.md` §3–4.

## Inputs to get from the user (ask only for what is missing)

1. 3–5 example utterances, with the original language if not English.
2. What the phrase anchors to: the speaker's fix, the travelled track, a named place, a feature class or an asset.
3. Whether ground truth exists for any example (lat/lon from a site visit). Truth is needed for geometry goldens.

## Steps

1. **Check for overlap first.** Read `server/fieldai/conditionals/` and the registry in
   `server/fieldai/core/registry.py`. If an existing `kind` can express the phrase with a new parameter
   (e.g. a new `unit` such as `poles`), extend that conditional instead, bump its `version`, and skip to step 5.
2. **Pick a `kind`**: snake_case, a noun phrase for the relation (`upstream_of`, `n_spans_from_asset`).
3. **Create `server/fieldai/conditionals/<kind>.py`** with:
   - `class Schema(ConstraintBase)` with `kind: Literal["<kind>"]`, typed slots only (enums, bounded numbers,
     `Distance`, short strings for names), and `evidence: Evidence`. **No lat/lon fields.**
   - `prompt_fragment`: one paragraph on when to emit this kind and what each field means, plus one line on
     when *not* to emit it.
   - `examples`: ≥ 3 `(utterance, expected_json)` pairs, including one negative example where the phrase
     looks similar but is a different kind.
   - `required_context`: e.g. `{"track"}`, `{"heading"}`, `{"data:power.line_any"}`.
   - `extent_m(c, ctx)`: the 3σ support radius so the grid is sized correctly.
   - `resolve(c, ctx) -> LikelihoodField`: build only from `LikelihoodField` helpers (`annulus`, `sector`,
     `from_polyline_density`, `proximity`, `mixture`, `convolve`, `uniform`). Map-derived terms must use
     `Field.mixture(w=ctx.data.completeness(...), ...)` so missing map data cannot zero out the posterior.
     When required context is missing, degrade (e.g. κ=0 for heading) and append a note to `ctx.notes`.
     Don't raise.
   - Decorate with `@conditional`. Set `version = "1.0"`.
4. **Uncertainty defaults**: distances use log-normal (`sigma_ln` from `core/uncertainty.py`), bearings use
   von Mises. Don't invent new distributions unless the phrase needs one. If it does, put it in
   `core/uncertainty.py` with a docstring that explains the rationale.
5. **Unit tests** in `tests/conditionals/test_<kind>.py` (no LLM, no network):
   - the field integrates to a finite value and its MAP lies where expected on a synthetic grid;
   - degradation path (missing context) gives a wider but valid field and a note;
   - the missing-data mixture stays above `log(ε)` everywhere.
6. **Goldens**: add ≥ 8 files in `tests/golden/conditionals/<kind>/` in the YAML format of §4.4 of the
   design doc: ≥ 2 code-mixed or non-English when the tenant uses them, ≥ 1 negative (expects
   `constraints: []` or another kind), and ≥ 2 with `geometry.truth`. Freeze any OSM data needed into
   `tests/fixtures/osm/` with `python -m fieldai.sources.osm_overpass --freeze <bbox> <out.geojson>`.
   **Tests must never hit the network.**
7. **Run**: `pytest tests/conditionals/test_<kind>.py -q`, then the `eval-geo-resolver` skill with
   `--only <kind>` and once on the full set to check for regressions in other kinds (the extractor prompt
   changed for everyone).
8. **Report** to the user: files created, the eval table for the new kind, and any regression elsewhere
   (> 10% MAP-error increase or a drop in HPD-95 coverage on another kind). Don't claim success if
   coverage < 0.9 or there was a regression. Say what is failing.

## Rules

- The LLM fills slots. Geometry comes only from `resolve()`.
- Every slot keeps its `evidence` span. The validator drops slots whose text isn't in the transcript.
- Keep the schema small. Every new branch grows the constrained-decoding grammar for all requests.
