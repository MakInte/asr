"""`fieldvoice-extract-eval`: how well transcript-to-fields extraction does on a labelled set (Rscribe T7.2).

    fieldvoice-extract-eval [--cases evals/extract/cases] [--rules-only | --url URL --model NAME]
                            [--out evals/extract/result.json]

Each case (`cases/*.json`) is `{id, vocab, text, expected, tags, variant_of?}`: a transcript, the name of an
org vocabulary (`vocab/<name>.json`), and the fields a person reading it would fill in. A field the case
leaves out has its empty value (`EMPTY`): no hazard, no id, `energized: unknown`, no materials. So a guessed
asset id or a count nobody said is an error, as the verifier (verify.py) would treat it.

It runs what the pipeline runs (jobs.extract): the rules, then the model if there is one, then `merge`. The
model is any OpenAI-compatible chat endpoint (`--url`, or `FV_LLM_URL` and `FV_LLM_MODEL`): vLLM, llama.cpp's
llama-server or Ollama. The result reports
* per-field accuracy, exact and normalised (`score`), over every case;
* `floor_violations`: cases whose final severity is below what the rules alone gave. Zero tolerance: the
  model may raise severity and never lower it (extract.merge);
* `under_severity`: cases whose final severity is below the org's rule for the expected hazard (the hazard
  type's severity, and at least high for a safety hazard). A miss of a hazard the rules can't hear;
  the gate lets it fall and never rise;
* the share of model answers that were valid JSON objects, and the model's p50/p95 latency.

The wider fields (T7.27) are scored apart, and only on cases that label them (`expected.wide`), so the
older labels keep their meaning: road access and the crew type needed exactly; places and equipment as
phrases that overlap the labelled ones (`_overlap`), none missing and none extra; a tie to an earlier
report as present or not; photos by number. A wide field the label leaves out has its empty value
(`WIDE_EMPTY`). The headline and the note for the crew are free text and not scored.

`tools/extract-gate.py` compares a result with `evals/extract/baseline.json` (or `baseline-rules.json` for
`--rules-only`, which CI runs without a model). Protocol references (`expected.protocol_refs`) are labelled
and not scored here: they come from the protocol index after a report is filed (T7.26, `evals/protocols`).
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import os
import platform
import re
import statistics
import sys
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from .extract import (DEFAULT_HAZARDS, SEVERITY_RANK, Circuit, ExtractorUnavailable, HazardType, LlmExtractor,
                      Material, RuleExtractor, Vocabulary, _UNIT_SAID, _material_names, merge)
from .numbers import normalize_id

FIELDS = ("hazard", "severity", "safety_hazard", "asset_type", "asset_id", "circuit", "energized",
          "customers_out", "materials")
EMPTY: dict[str, Any] = {"hazard": None, "safety_hazard": False, "asset_type": None, "asset_id": None,
                         "circuit": None, "energized": "unknown", "customers_out": None, "materials": []}
WIDE_FIELDS = ("road_access", "crew_type_needed", "location_phrases", "equipment_needed", "related_mentions",
               "photo_refs")
WIDE_EMPTY: dict[str, Any] = {"road_access": "unknown", "crew_type_needed": "unknown", "location_phrases": [],
                              "equipment_needed": [], "related_mentions": [], "photo_refs": []}


def load_vocab(path: Path) -> Vocabulary:
    v = json.loads(path.read_text())
    hazards = tuple(HazardType(h["code"], h["name"], tuple(h.get("spoken", ())), h.get("severity", "medium"),
                               bool(h.get("safety"))) for h in v.get("hazards", ())) or DEFAULT_HAZARDS
    # Spoken material names as load_vocabulary derives them from the catalogue name.
    materials = tuple(Material(m["code"], m["name"], m["unit"], _material_names(m["name"])) for m in v.get("materials", ()))
    circuits = tuple(Circuit(c["code"], c["name"], tuple(c.get("aliases", ()))) for c in v.get("circuits", ()))
    return Vocabulary(hazards, materials, circuits, dict(v.get("id_formats", {})))


def load_cases(cases_dir: Path) -> tuple[list[dict], dict[str, Vocabulary], str]:
    """(the cases by id, their vocabularies by name, a digest of every file that makes up the set)."""
    paths = sorted(cases_dir.glob("*.json"))
    if not paths:
        raise SystemExit(f"no cases in {cases_dir}")
    cases = [json.loads(p.read_text()) for p in paths]
    vocab_dir = cases_dir.parent / "vocab"
    names = sorted({c["vocab"] for c in cases})
    vocabs = {n: load_vocab(vocab_dir / f"{n}.json") for n in names}
    digest = hashlib.sha256()
    for p in [*paths, *(vocab_dir / f"{n}.json" for n in names)]:
        digest.update(p.name.encode() + b"\0" + p.read_bytes())
    return cases, vocabs, digest.hexdigest()


def floor(expected: dict, vocab: Vocabulary) -> str:
    """The org's rule for the case's true hazard: that hazard type's severity, at least high if unsafe."""
    sev = "low"
    for h in vocab.hazards:
        if h.code == expected.get("hazard"):
            sev = h.severity
    if expected.get("safety_hazard") and SEVERITY_RANK[sev] < SEVERITY_RANK["high"]:
        sev = "high"
    return sev


def _norm(field: str, v: Any) -> Any:
    if v is None:
        return None
    if field == "asset_id":
        return normalize_id(str(v)) or None
    if field == "materials":
        return sorted({m["code"] for m in v})
    if isinstance(v, str):
        return re.sub(r"[\s_-]+", " ", v.strip().lower())
    return v


def _exact(field: str, v: Any) -> Any:
    if field == "materials":
        return sorted((m["code"], float(m["quantity"]) if m.get("quantity") is not None else None) for m in v or [])
    return v


def score(expected: dict, got: dict) -> dict[str, tuple[bool, bool]]:
    """field → (exact, normalised). Materials: exact is codes and quantities, normalised codes only.
    Ids: exact is as the extractor wrote it, normalised as ids compare (numbers.normalize_id)."""
    want = {**EMPTY, **expected}
    have = {**EMPTY, **{k: v for k, v in got.items() if v is not None}}
    return {f: (_exact(f, want[f]) == _exact(f, have[f]), _norm(f, want[f]) == _norm(f, have[f])) for f in FIELDS}


def _words(v: str) -> str:
    """Lower case, punctuation out, a number word as its digits ("County Road nine" is "county road 9")."""
    return " ".join(str(_UNIT_SAID.get(w, w)) for w in re.findall(r"[a-z0-9]+", v.lower()))


def _overlap(want: list[str], have: list[str]) -> bool:
    """Every labelled phrase overlaps one given and every given one a labelled one, one inside the other
    once case and punctuation are set aside: "Maple Street" and "on maple street near the school" match."""
    w, h = [_words(x) for x in want], [_words(x) for x in have]
    hit = lambda a, bs: any(a and b and (a in b or b in a) for b in bs)  # noqa: E731
    return all(hit(a, h) for a in w) and all(hit(b, w) for b in h)


def score_wide(expected: dict, got: dict) -> dict[str, bool]:
    """wide field → right. `expected`: the case's `expected.wide`; `got`: the merged fields."""
    want = {**WIDE_EMPTY, **expected}
    have = {**WIDE_EMPTY, **{k: v for k, v in got.items() if k in WIDE_FIELDS and v is not None}}
    return {
        "road_access": want["road_access"] == have["road_access"],
        "crew_type_needed": want["crew_type_needed"] == have["crew_type_needed"],
        "location_phrases": _overlap(want["location_phrases"], have["location_phrases"]),
        "equipment_needed": _overlap(want["equipment_needed"], have["equipment_needed"]),
        "related_mentions": bool(want["related_mentions"]) == bool(have["related_mentions"]),
        "photo_refs": sorted(want["photo_refs"]) == sorted(r["photo"] for r in have["photo_refs"]),
    }


async def run_case(case: dict, vocab: Vocabulary, model: LlmExtractor | None) -> dict:
    rules = RuleExtractor().run(case["text"], vocab)
    out: dict[str, Any] = {"id": case["id"]}
    m = None
    if model is not None:
        t0 = time.perf_counter()
        try:
            m = await model.extract(case["text"], vocab)
            out["json_valid"] = True
        except ExtractorUnavailable as e:
            if any(w in str(e) for w in ("isn't JSON", "not an object", "doesn't fit the schema")):
                out["json_valid"] = False      # the rules' fields stand, as in the pipeline
            else:
                out["model_unavailable"] = True  # no answer at all: the run doesn't measure the model
            out["model_error"] = str(e)[:200]
        out["latency_ms"] = round((time.perf_counter() - t0) * 1000)
    ex = merge(rules, m)
    got = {**ex.fields, "severity": ex.severity}
    s = score({k: v for k, v in case["expected"].items() if k != "wide"}, got)
    exp_floor = floor(case["expected"], vocab)
    out.update({
        "fields": {f: [a, b] for f, (a, b) in s.items()},
        "got": {f: got.get(f) for f in FIELDS},
        "floor_violation": SEVERITY_RANK[ex.severity] < SEVERITY_RANK[rules.severity],
        "under_severity": SEVERITY_RANK[ex.severity] < SEVERITY_RANK[exp_floor],
    })
    if "wide" in case["expected"]:
        out["wide"] = score_wide(case["expected"]["wide"], got)
        out["got_wide"] = {f: got.get(f) for f in (*WIDE_FIELDS, "dispatcher_headline", "notes_for_others")}
    return out


def _pct(xs: list[float], q: float) -> float | None:
    if not xs:
        return None
    if len(xs) == 1:
        return xs[0]
    return round(statistics.quantiles(xs, n=100, method="inclusive")[int(q * 100) - 1], 1)


def summarise(cases: list[dict], per_case: list[dict], set_sha: str, engine: str) -> dict:
    n = len(per_case)
    fields = {f: {"exact": round(sum(c["fields"][f][0] for c in per_case) / n, 4),
                  "normalised": round(sum(c["fields"][f][1] for c in per_case) / n, 4)} for f in FIELDS}
    lat = [c["latency_ms"] for c in per_case if "latency_ms" in c]
    valid = [c["json_valid"] for c in per_case if "json_valid" in c]
    by_tag: dict[str, list[dict]] = {}
    for case, c in zip(cases, per_case, strict=True):
        for t in case.get("tags", ()):
            if ">" not in t:
                by_tag.setdefault(t, []).append(c)
    return {
        "set_sha256": set_sha, "engine": engine, "cases": n,
        "fields": fields,
        "all_fields_exact": round(sum(all(v[0] for v in c["fields"].values()) for c in per_case) / n, 4),
        "floor_violations": sorted(c["id"] for c in per_case if c["floor_violation"]),
        "under_severity": sorted(c["id"] for c in per_case if c["under_severity"]),
        "json_valid_rate": round(sum(valid) / len(valid), 4) if valid else None,
        "model_unavailable": sum(1 for c in per_case if c.get("model_unavailable")),
        "latency_ms": {"p50": _pct(lat, 0.5), "p95": _pct(lat, 0.95)} if lat else None,
        "by_tag": {t: round(sum(all(v[1] for v in c["fields"].values()) for c in cs) / len(cs), 4)
                   for t, cs in sorted(by_tag.items())},
        "wide": _wide_summary(per_case),
        "protocol_refs": "not scored here: from the protocol index after filing (T7.26, evals/protocols)",
        "machine": f"{platform.system()} {platform.machine()}",
        "measured_at": datetime.now(UTC).strftime("%Y-%m-%d"),
        "per_case": per_case,
    }


def _wide_summary(per_case: list[dict]) -> dict | None:
    """Accuracy of each wider field over the cases that label them, and the share with all of them right."""
    wide = [c["wide"] for c in per_case if "wide" in c]
    if not wide:
        return None
    return {"cases": len(wide),
            "fields": {f: round(sum(w[f] for w in wide) / len(wide), 4) for f in WIDE_FIELDS},
            "all_right": round(sum(all(w.values()) for w in wide) / len(wide), 4)}


async def run(cases_dir: Path, model: LlmExtractor | None) -> dict:
    cases, vocabs, sha = load_cases(cases_dir)
    per_case = [await run_case(c, vocabs[c["vocab"]], model) for c in cases]
    return summarise(cases, per_case, sha, "rules" if model is None else f"rules+{model.name}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="fieldvoice-extract-eval", description=__doc__.split("\n\n")[0])
    ap.add_argument("--cases", type=Path, default=Path("evals/extract/cases"))
    ap.add_argument("--rules-only", action="store_true", help="no model: what CI runs")
    ap.add_argument("--url", default=os.environ.get("FV_LLM_URL"), help="OpenAI-compatible base URL, e.g. .../v1")
    ap.add_argument("--model", default=os.environ.get("FV_LLM_MODEL"))
    ap.add_argument("--timeout", type=float, default=120.0)
    ap.add_argument("--out", type=Path)
    a = ap.parse_args(argv)
    model = None
    if not a.rules_only:
        if not (a.url and a.model):
            ap.error("give --url and --model (or FV_LLM_URL and FV_LLM_MODEL), or --rules-only")
        model = LlmExtractor(a.url, a.model, timeout_s=a.timeout)
    result = asyncio.run(run(a.cases, model))
    text = json.dumps(result, indent=2) + "\n"
    if a.out:
        a.out.write_text(text)
    summary = {k: result[k] for k in ("engine", "cases", "all_fields_exact", "floor_violations", "json_valid_rate",
                                      "latency_ms")}
    sys.stderr.write(json.dumps(summary) + "\n")
    if not a.out:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
