#!/usr/bin/env python3
"""CI gate on speech recognition accuracy (plan 2.4): fails when the committed eval result is more than
1 point of WER worse than the baseline for the same set and engine.

    tools/wer-gate.py [--result evals/stt/result.json] [--baseline evals/stt/baseline.json] [--max-points 1.0]

Both files come from `fieldvoice-stt-eval` (services/api, pipeline/evalset.py), run where the model is.
A result on another set or engine than the baseline is an error too: move the baseline on purpose, in the
same change, with the reason in the commit message. Standard library only.

The figure compared is `wer_written` when the baseline has it (number formatting forgiven: Parakeet writes
"P-1001" where the reference says "p one zero zero one", T7.4), else the spoken-form `wer`.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def check(result: dict, baseline: dict, max_points: float) -> list[str]:
    problems = []
    for key in ("set_sha256", "engine", "mode", "hotwords"):
        if result.get(key) != baseline.get(key):
            problems.append(f"{key} differs from the baseline ({result.get(key)!r} vs {baseline.get(key)!r}): "
                            "re-run the eval on the baseline's setup, or move the baseline on purpose")
    key = metric(baseline)
    if result.get(key) is None or baseline.get(key) is None:
        problems.append(f"no {key} in the result or the baseline")
    elif (delta := (result[key] - baseline[key]) * 100) > max_points:
        problems.append(f"{key} {result[key]:.2%} is {delta:.1f} points worse than the baseline's "
                        f"{baseline[key]:.2%} (allowed: {max_points:.1f})")
    return problems


def metric(baseline: dict) -> str:
    return "wer_written" if baseline.get("wer_written") is not None else "wer"


def main(argv: list[str] | None = None) -> int:
    root = Path(__file__).resolve().parents[1]
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--result", type=Path, default=root / "evals" / "stt" / "result.json")
    ap.add_argument("--baseline", type=Path, default=root / "evals" / "stt" / "baseline.json")
    ap.add_argument("--max-points", type=float, default=1.0)
    a = ap.parse_args(argv)
    result, baseline = json.loads(a.result.read_text()), json.loads(a.baseline.read_text())
    problems = check(result, baseline, a.max_points)
    for p in problems:
        print(f"wer-gate: {p}", file=sys.stderr)
    if not problems:
        key = metric(baseline)
        print(f"wer-gate: ok, {key} {result[key]:.2%} (baseline {baseline[key]:.2%}, {result['engine']})")
    return 1 if problems else 0


if __name__ == "__main__":
    raise SystemExit(main())
