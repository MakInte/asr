#!/usr/bin/env python3
"""CI gate on transcript-to-fields extraction (Rscribe T7.2): fails when a result from
`fieldvoice-extract-eval` is worse than the baseline for the same set and engine.

    tools/extract-gate.py [--result evals/extract/result.json] [--baseline evals/extract/baseline.json]
                          [--max-points 2.0]

Fails on:
* another set or engine than the baseline's: move the baseline on purpose, in the same change, with the
  reason in the commit message;
* any `floor_violations`: a final severity below the rules' own. Zero tolerance, whatever the baseline;
* a model that didn't answer some cases (`model_unavailable`): the run measured nothing;
* any field's normalised accuracy (the wider fields' too, on the cases that label them), or the share
  of cases with every field exact, more than `--max-points` worse than the baseline's;
* more `under_severity` cases than the baseline (a hazard missed that the org's rules rate higher);
* a JSON-valid rate more than 1 point lower.

Latency depends on the machine: a p95 more than 1.5 times the baseline's is a warning, not a failure.
CI runs it twice: on `--rules-only` output it makes itself (against `baseline-rules.json`), and on the
committed `result.json` of the last run with a model. Standard library only.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def check(result: dict, baseline: dict, max_points: float) -> tuple[list[str], list[str]]:
    """(problems, warnings)."""
    problems, warnings = [], []
    for key in ("set_sha256", "engine"):
        if result.get(key) != baseline.get(key):
            problems.append(f"{key} differs from the baseline ({result.get(key)!r} vs {baseline.get(key)!r}): "
                            "re-run the eval on the baseline's setup, or move the baseline on purpose")
    if problems:
        return problems, warnings
    if result.get("floor_violations"):
        problems.append(f"severity below the rules' own in {', '.join(result['floor_violations'])}: "
                        "the model may raise severity, never lower it")
    if result.get("model_unavailable"):
        problems.append(f"the model didn't answer {result['model_unavailable']} cases")
    pairs = [(f"{f} accuracy", result["fields"].get(f, {}).get("normalised"), b["normalised"])
             for f, b in baseline["fields"].items()]
    pairs.append(("all-fields-exact share", result.get("all_fields_exact"), baseline.get("all_fields_exact")))
    # The wider fields (T7.27), on the cases that label them.
    have = (result.get("wide") or {}).get("fields", {})
    pairs += [(f"wide {f} accuracy", have.get(f), b)
              for f, b in (baseline.get("wide") or {}).get("fields", {}).items()]
    for name, got, base in pairs:
        if got is None or base is None:
            problems.append(f"no {name} in the result or the baseline")
        elif (delta := (base - got) * 100) > max_points:
            problems.append(f"{name} {got:.1%} is {delta:.1f} points worse than the baseline's {base:.1%} "
                            f"(allowed: {max_points:.1f})")
    more = set(result.get("under_severity", ())) - set(baseline.get("under_severity", ()))
    if len(result.get("under_severity", ())) > len(baseline.get("under_severity", ())):
        problems.append(f"{len(result['under_severity'])} cases rated below the org's rule for their hazard, "
                        f"baseline {len(baseline['under_severity'])} (new: {', '.join(sorted(more))})")
    if baseline.get("json_valid_rate") is not None:
        got = result.get("json_valid_rate")
        if got is None or (baseline["json_valid_rate"] - got) * 100 > 1.0:
            problems.append(f"JSON-valid rate {got} is below the baseline's {baseline['json_valid_rate']}")
    lat, blat = result.get("latency_ms") or {}, baseline.get("latency_ms") or {}
    if lat.get("p95") and blat.get("p95") and lat["p95"] > 1.5 * blat["p95"]:
        warnings.append(f"p95 latency {lat['p95']} ms is over 1.5 times the baseline's {blat['p95']} ms "
                        f"(another machine? baseline: {baseline.get('machine')}, this: {result.get('machine')})")
    return problems, warnings


def main(argv: list[str] | None = None) -> int:
    root = Path(__file__).resolve().parents[1]
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--result", type=Path, default=root / "evals" / "extract" / "result.json")
    ap.add_argument("--baseline", type=Path, default=root / "evals" / "extract" / "baseline.json")
    ap.add_argument("--max-points", type=float, default=2.0)
    a = ap.parse_args(argv)
    result, baseline = json.loads(a.result.read_text()), json.loads(a.baseline.read_text())
    problems, warnings = check(result, baseline, a.max_points)
    for w in warnings:
        print(f"extract-gate: warning: {w}", file=sys.stderr)
    for p in problems:
        print(f"extract-gate: {p}", file=sys.stderr)
    if not problems:
        f = result["fields"]
        print(f"extract-gate: ok, {result['engine']} on {result['cases']} cases: hazard {f['hazard']['normalised']:.1%}, "
              f"severity {f['severity']['normalised']:.1%}, asset id {f['asset_id']['normalised']:.1%}, "
              f"all fields {result['all_fields_exact']:.1%}")
    return 1 if problems else 0


if __name__ == "__main__":
    raise SystemExit(main())
