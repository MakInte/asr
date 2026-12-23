"""The extraction eval set and its CI gate (Rscribe plan T7.2): `pipeline/extract_eval.py`,
`evals/extract/`, `tools/extract-gate.py`. No model here: the model run happens where the model is."""

from __future__ import annotations

import asyncio
import copy
import importlib.util
import json
import subprocess
import sys
from pathlib import Path

import pytest

from fieldvoice_api.pipeline.extract import SEVERITY_RANK, Extraction
from fieldvoice_api.pipeline.extract_eval import EMPTY, FIELDS, floor, load_cases, run, run_case, score

ROOT = Path(__file__).resolve().parents[3]
EVALS = ROOT / "evals" / "extract"
GATE = ROOT / "tools" / "extract-gate.py"


def test_a_field_the_case_leaves_out_must_stay_empty():
    s = score({"hazard": "wire_down", "severity": "critical"},
              {"hazard": "wire_down", "severity": "critical", "asset_id": "P1043", "energized": "unknown"})
    assert s["hazard"] == (True, True) and s["energized"] == (True, True)
    assert s["asset_id"] == (False, False)            # a guessed id is an error, as the verifier treats it
    assert s["materials"] == (True, True)             # none said, none given


def test_ids_compare_normalised_and_materials_by_code_then_quantity():
    s = score({"severity": "low", "asset_id": "P1043", "materials": [{"code": "XARM8", "quantity": 2}]},
              {"severity": "low", "asset_id": "p-1043", "materials": [{"code": "XARM8", "quantity": 1, "unit": "each"}]})
    assert s["asset_id"] == (False, True)
    assert s["materials"] == (False, True)


def test_the_floor_is_the_orgs_rule_for_the_true_hazard():
    _, vocabs, _ = load_cases(EVALS / "cases")
    v = vocabs["default"]
    assert floor({"hazard": "wire_down"}, v) == "critical"
    assert floor({"hazard": "leaning_pole"}, v) == "medium"
    assert floor({"hazard": "leaning_pole", "safety_hazard": True}, v) == "high"
    assert floor({}, v) == "low"


def test_every_case_is_well_formed_and_uses_its_orgs_codes():
    cases, vocabs, _ = load_cases(EVALS / "cases")
    assert 60 <= len(cases) <= 100
    ids = [c["id"] for c in cases]
    assert len(ids) == len(set(ids))
    for c in cases:
        assert set(c) <= {"id", "vocab", "text", "expected", "tags", "variant_of"}, c["id"]
        assert c["text"].strip() and c["tags"], c["id"]
        e = c["expected"]
        assert set(e) <= {*FIELDS, "protocol_refs"} and e["severity"] in SEVERITY_RANK, c["id"]
        v = vocabs[c["vocab"]]
        assert e.get("hazard") in {None, *(h.code for h in v.hazards)}, c["id"]
        assert e.get("circuit") in {None, *(x.code for x in v.circuits)}, c["id"]
        assert {m["code"] for m in e.get("materials", ())} <= {m.code for m in v.materials}, c["id"]
        assert set(e) - {"protocol_refs"} <= set(EMPTY) | {"severity"}, c["id"]
        # A case's label never rates its hazard below the org's own rule for it.
        assert SEVERITY_RANK[e["severity"]] >= SEVERITY_RANK[floor(e, v)], c["id"]
    protocols = {p["code"] for p in json.loads((EVALS / "vocab" / "default.json").read_text())["protocols"]}
    assert {r for c in cases for r in c["expected"].get("protocol_refs", ())} <= protocols


def test_the_variants_are_what_the_generator_makes_of_the_bases():
    spec = importlib.util.spec_from_file_location("make_variants", EVALS / "make_variants.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    bases = sorted((EVALS / "cases").glob("b*.json"))
    for p in bases:
        v = mod.variant(json.loads(p.read_text()))
        assert json.loads((EVALS / "cases" / f"{v['id']}.json").read_text()) == v, \
            f"{v['id']} is stale: run python3 evals/extract/make_variants.py"
    assert len(list((EVALS / "cases").glob("v*.json"))) == len(bases)


def test_pairs_name_real_cases():
    ids = {p.stem for p in (EVALS / "cases").glob("*.json")}
    pairs = [json.loads(line) for line in (EVALS / "pairs.jsonl").read_text().splitlines() if line.strip()]
    assert pairs and all(p["a"] in ids and p["b"] in ids and p["relation"] in {"duplicate", "related", "unrelated"}
                         for p in pairs)


def test_the_rules_only_run_matches_its_committed_baseline():
    result = asyncio.run(run(EVALS / "cases", None))
    base = json.loads((EVALS / "baseline-rules.json").read_text())
    assert result["floor_violations"] == []
    assert (result["set_sha256"], result["fields"], result["under_severity"]) == \
        (base["set_sha256"], base["fields"], base["under_severity"]), \
        "re-run: uv run fieldvoice-extract-eval --rules-only --out ../../evals/extract/baseline-rules.json"


class FakeModel:
    """A model that answers with a fixed extraction, or fails as a bad answer would."""
    name = "llm:fake"

    def __init__(self, answer: Extraction | Exception):
        self.answer = answer

    async def extract(self, text, vocab):
        if isinstance(self.answer, Exception):
            raise self.answer
        return self.answer


def test_a_model_run_measures_validity_and_latency_and_never_lowers_severity():
    from fieldvoice_api.pipeline.extract import ExtractorUnavailable

    cases, vocabs, _ = load_cases(EVALS / "cases")
    b01 = next(c for c in cases if c["id"] == "b01")
    calm = Extraction({"hazard": "wire_down", "safety_hazard": False}, "low", False, {}, "llm:fake")
    out = asyncio.run(run_case(b01, vocabs["default"], FakeModel(calm)))
    assert out["json_valid"] is True and out["latency_ms"] >= 0
    assert out["got"]["severity"] == "critical" and not out["floor_violation"]    # merge kept the rules' floor
    bad = asyncio.run(run_case(b01, vocabs["default"],
                               FakeModel(ExtractorUnavailable("the extraction model answered something that isn't JSON"))))
    assert bad["json_valid"] is False and not bad.get("model_unavailable")
    down = asyncio.run(run_case(b01, vocabs["default"], FakeModel(ExtractorUnavailable("didn't answer: refused"))))
    assert down["model_unavailable"] is True and "json_valid" not in down


def gate(tmp_path, result: dict, baseline: dict) -> subprocess.CompletedProcess:
    (tmp_path / "r.json").write_text(json.dumps(result))
    (tmp_path / "b.json").write_text(json.dumps(baseline))
    return subprocess.run([sys.executable, str(GATE), "--result", str(tmp_path / "r.json"),
                           "--baseline", str(tmp_path / "b.json")], capture_output=True, text=True)


@pytest.fixture
def base():
    b = json.loads((EVALS / "baseline-rules.json").read_text())
    b["json_valid_rate"], b["latency_ms"] = 0.99, {"p50": 900, "p95": 2000}
    return b


def test_the_gate(tmp_path, base):
    assert gate(tmp_path, base, base).returncode == 0

    worse = copy.deepcopy(base)
    worse["fields"]["asset_id"]["normalised"] -= 0.025
    r = gate(tmp_path, worse, base)
    assert r.returncode == 1 and "asset_id accuracy" in r.stderr
    worse["fields"]["asset_id"]["normalised"] += 0.01                    # 1.5 points: allowed
    assert gate(tmp_path, worse, base).returncode == 0

    for change, says in (({"floor_violations": ["b01"]}, "below the rules' own"),
                         ({"model_unavailable": 3}, "didn't answer 3"),
                         ({"under_severity": [*base["under_severity"], "b01"]}, "new: b01"),
                         ({"json_valid_rate": 0.95}, "JSON-valid"),
                         ({"engine": "rules+llm:other"}, "engine differs"),
                         ({"set_sha256": "0" * 64}, "set_sha256 differs")):
        r = gate(tmp_path, {**base, **change}, base)
        assert r.returncode == 1 and says in r.stderr, (change, r.stderr)

    slow = gate(tmp_path, {**base, "latency_ms": {"p50": 2000, "p95": 9000}}, base)
    assert slow.returncode == 0 and "warning: p95 latency" in slow.stderr
