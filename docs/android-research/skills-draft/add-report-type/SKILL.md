---
name: add-report-type
description: Scaffold a new field report type (e.g. "pole damage", "construction task completed", "gas odour") for the fieldai understanding pipeline. Adds the report's typed fields, extractor prompt and few-shots, severity and notification rules, implied asset class for location snapping, dashboard columns and golden transcripts. Use when a customer or the user wants the system to recognise and structure a new kind of spoken report.
---

# Add a report type

A report type defines **what** was reported. Conditionals define **where**. Design reference:
`docs/android-research/05-geo-resolution-and-ai.md` §4 and §7 (the FieldReport schema; type-specific data goes
in `details`).

## Inputs to get from the user

1. Name and 1-line definition; who receives it (crew lead, control room, PM).
2. The fields a manager needs (e.g. asset ID, damage kind, quantity, % complete, hazard present).
3. Severity rules in plain words ("wire down on road = critical").
4. 5+ real or realistic example utterances, in the languages crews actually speak.

## Steps

1. Read `server/fieldai/reports/` and the registry. If an existing type fits with one more field, extend it
   (bump `version`, keep old fields readable) instead of adding a near-duplicate. The triage enum is capped
   (laya/LLM accuracy drops with many options), so keep the number of types small.
2. Create `server/fieldai/reports/<name>.py`:
   - `class Fields(BaseModel)`: enums and bounded numbers wherever possible. Free strings only for names/IDs.
     Each field gets `description=`, which ends up in the JSON schema the LLM sees. Add
     `evidence: dict[str, Evidence]` keyed by field name.
   - `prompt_fragment` and ≥ 4 `examples`, including one that is *not* this type (closest confusable type)
     and one with negation ("no damage to the pole").
   - `default_subject_asset_class` (e.g. `power.pole`), so the geo engine adds an implicit
     `near_asset_class` constraint and can snap to an asset ID. Use `None` for non-asset reports.
   - `pin_radius_target_m`: the r95 that is "good enough" (pole: 15 m; road damage: 50 m; task completed on a
     site: site polygon).
   - `severity(fields, text)`: **deterministic rules**, not the LLM. The LLM may *suggest* a severity in
     `Fields`. The rule result wins, and both are logged.
   - `notify(report)`: routing keys only. Delivery lives elsewhere.
   - Decorate with `@report_type`, `version = "1.0"`.
3. Add the type to the dashboard column config `server/fieldai/reports/dashboard.yaml` (list and filter fields).
4. Tests: `tests/reports/test_<name>.py` for severity rules (table-driven) and Fields validation.
   Goldens: ≥ 8 in `tests/golden/reports/<name>/`, each with expected `type`, `details` and `severity`. At least
   2 include a spatial phrase with `geometry.truth` so the end-to-end path is exercised.
5. Run `pytest tests/reports -q` and the `eval-geo-resolver` skill (full set, because the triage prompt changed).
   Also check the **confusion matrix** between the new type and its neighbours in the eval output.
6. Report: files, per-type precision/recall from the eval, any type that lost > 5 points of F1, and the
   open questions for the user (e.g. ambiguous severity wording).

## Rules

- Safety-relevant severity (wire down, gas, fire, injury) must be rule-based and must err high. Add a test
  for each such phrase, including the negated form.
- Never drop the original-language evidence. The dashboard plays the audio at `audio_offset_s`.
