"""The link suggestion job `fv:link` (Rscribe plan T7.22; linking.py). All synthetic.

The eval pairs (`evals/extract/pairs.jsonl`, T7.2) carry text, not places: each pair is scored as if the two
faults were 40 m and 2 hours apart, with the fields the eval expects and with the fields the rules extract
from the words, and must come out as labelled. That is the tuning check the plan asks for.
"""

from __future__ import annotations

import asyncio
import json
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

from fieldvoice_api import linking
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline.extract import RuleExtractor
from fieldvoice_api.pipeline.extract_eval import load_cases

from .conftest import Caller
from .test_reports import confirm, stub_report

ROOT = Path(__file__).resolve().parents[3]
EVALS = ROOT / "evals" / "extract"
T0 = datetime(2026, 12, 1, 12, tzinfo=UTC)
EXPECT = {"duplicate": "duplicate", "related": "related", "unrelated": None}


def _cases():
    cases, vocabs, _ = load_cases(EVALS / "cases")
    return {c["id"]: c for c in cases}, vocabs


def fault(fid: str, fields: dict, at: datetime = T0, status: str = "reported") -> linking.Fault:
    return linking.Fault.of({"id": fid, "hazard_type": fields.get("hazard") or linking.UNCLASSIFIED, "status": status,
                             "lon": -100.0, "lat": 40.0, "created_at": at, "fields": fields})


def pairs() -> list[dict]:
    return [json.loads(line) for line in (EVALS / "pairs.jsonl").read_text().splitlines() if line.strip()]


@pytest.mark.parametrize("source", ["expected", "rules"])
def test_the_eval_pairs_come_out_as_labelled(source):
    cases, vocabs = _cases()

    def fields(cid: str) -> dict:
        c = cases[cid]
        if source == "expected":
            return c["expected"]
        return RuleExtractor().run(c["text"], vocabs[c["vocab"]]).fields

    wrong = []
    for p in pairs():
        a, b = fault(p["a"], fields(p["a"])), fault(p["b"], fields(p["b"]), at=T0 + timedelta(hours=2))
        got = linking.score_pair(b, a, distance_m=40.0, hours=2.0)
        if (got.kind if got else None) != EXPECT[p["relation"]]:
            wrong.append((p["a"], p["b"], p["relation"], got))
    assert not wrong, wrong


@pytest.mark.parametrize("source", ["expected", "rules"])
def test_the_eval_pairs_hold_with_the_similarity_the_model_gave(source):
    """evals/embed/result.json: Qwen3-Embedding-0.6B's cosine for each pair. The lift must not flip a label."""
    cases, vocabs = _cases()
    measured = json.loads((ROOT / "evals" / "embed" / "result.json").read_text())
    assert measured["background"]["p90"] == pytest.approx(linking.SIM_FLOOR, abs=0.02)
    wrong = []
    for p in measured["pairs"]:
        f = {cid: cases[cid]["expected"] if source == "expected" else
             RuleExtractor().run(cases[cid]["text"], vocabs[cases[cid]["vocab"]]).fields for cid in (p["a"], p["b"])}
        a, b = fault(p["a"], f[p["a"]]), fault(p["b"], f[p["b"]], at=T0 + timedelta(hours=2))
        got = linking.score_pair(b, a, distance_m=40.0, hours=2.0, similarity=p["cosine"])
        if (got.kind if got else None) != EXPECT[p["relation"]]:
            wrong.append((p["a"], p["b"], p["relation"], p["cosine"], got))
    assert not wrong, wrong


def test_similarity_lifts_a_pair_a_little_and_says_so():
    a = fault("a", {"hazard": "wire_down"})
    b = fault("b", {"hazard": "wire_down"}, at=T0 + timedelta(hours=1))
    plain = linking.score_pair(b, a, distance_m=30.0)
    low = linking.score_pair(b, a, distance_m=30.0, similarity=0.55)
    high = linking.score_pair(b, a, distance_m=30.0, similarity=0.95)
    assert plain.score == low.score and "similar descriptions" not in low.reasons
    assert high.score == pytest.approx(plain.score + linking.SIM_WEIGHT, abs=0.011)
    assert "similar descriptions" in high.reasons
    far = fault("c", {"hazard": "flooding"})
    assert linking.score_pair(far, a, distance_m=60.0, similarity=0.99) is None   # never on its own


def test_distance_time_and_status_bound_a_duplicate():
    same = {"hazard": "wire_down", "asset_id": "P-1043"}
    a, b = fault("a", same), fault("b", same, at=T0 + timedelta(hours=1))
    s = linking.score_pair(b, a, distance_m=30.0)
    assert s.kind == "duplicate" and s.score >= 0.9
    assert s.reasons == ["98 ft apart", "same hazard type: wire down", "same asset: P1043", "filed 60 min apart"]
    # Too far for a duplicate, but the same asset: related.
    assert linking.score_pair(b, a, distance_m=150.0).kind == "related"
    # Days apart: past the duplicate window, inside the related one.
    later = fault("c", same, at=T0 + timedelta(hours=80))
    assert linking.score_pair(later, a, distance_m=30.0).kind == "related"
    # A remediated fault is never a duplicate of a new one (a recurrence is related).
    fixed = fault("d", same, status="remediated")
    assert linking.score_pair(b, fixed, distance_m=30.0).kind == "related"
    # Near, same type, nothing else said: a duplicate only when close.
    bare = {"hazard": "wire_down"}
    assert linking.score_pair(fault("e", bare), fault("f", bare), distance_m=10.0, hours=0.5).kind == "duplicate"
    assert linking.score_pair(fault("e", bare), fault("f", bare), distance_m=80.0, hours=0.5) is None
    # Unclassified (the urgent fast path's fault) still pairs, lower.
    s = linking.score_pair(fault("g", {}), fault("h", same), distance_m=10.0, hours=0.1)
    assert s.kind == "duplicate" and s.reasons[1] == "hazard type not yet known"


def test_a_mention_of_the_other_asset_relates_them():
    a = fault("a", {"hazard": "outage", "asset_id": "P-3310"})
    b = fault("b", {"hazard": "fuse_blown", "asset_id": "P-3312", "related_mentions": ["P-3310", "the one I called in"]})
    s = linking.score_pair(b, a, distance_m=60.0, hours=1.0)
    assert s.kind == "related" and "mentions P3310" in s.reasons


def test_communities_split_two_clusters_and_keep_a_star_whole():
    star = linking.communities(["n", "a", "b", "c"], {("n", "a"): 0.9, ("n", "b"): 0.7, ("c", "n"): 0.6})
    assert len(set(star.values())) == 1
    # Two tight clusters; n leans to the first.
    w = {("x1", "x2"): 1.0, ("x2", "x3"): 1.0, ("x1", "x3"): 1.0, ("y1", "y2"): 1.0,
         ("n", "x1"): 0.8, ("n", "x2"): 0.7, ("n", "y1"): 0.6}
    got = linking.communities(["n", "x1", "x2", "x3", "y1", "y2"], w)
    assert got["n"] == got["x1"] == got["x2"] == got["x3"] and got["y1"] == got["y2"] != got["n"]
    # No edges: everyone alone.
    assert len(set(linking.communities(["a", "b"], {}).values())) == 2


# ---- against the database ------------------------------------------------------------------------------

LON, LAT = -111.0, 46.5


def report_fault(c: Caller, superuser, hazard: str, dx: float, **fields) -> str:
    """A fault filed from a confirmed (stub) report, moved to [dx] east of the spot with the given fields."""
    _, report = stub_report(c, "hazard-pin")
    assert confirm(c, report["id"], report["version"]).status_code == 200
    fid = superuser.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (report["id"],)).fetchone()[0]
    superuser.execute("UPDATE app.hazard_flag SET hazard_type = %s, geom = ST_SetSRID(ST_MakePoint(%s, %s), 4326) "
                      "WHERE id = %s", (hazard, LON + dx, LAT, fid))
    superuser.execute("UPDATE app.report SET body = jsonb_set(body, '{fields}', (body->'fields') || %s::jsonb) "
                      "WHERE id = %s", (json.dumps({"hazard": hazard, **fields}), report["id"]))
    return fid


def run(pg, superuser, fid: str):
    org = superuser.execute("SELECT org_id FROM app.hazard_flag WHERE id = %s", (fid,)).fetchone()[0]

    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org) as conn:
                return await linking.suggest_links(conn, org, fid)
        finally:
            await db.close()
    return asyncio.run(go())


def test_the_job_suggests_duplicates_and_related_faults_with_feed_items(stub_client, pg, superuser):
    w = Caller(stub_client)
    first = report_fault(w, superuser, "wire_down", 0.0, asset_id="P-1043")
    other = report_fault(w, superuser, "wire_down", 0.0004, asset_id="P-2500")      # ~30 m, another pole
    t1 = report_fault(w, superuser, "transformer_damage", 0.002, asset_id="T-5001", circuit="F7")   # ~150 m
    t2 = report_fault(w, superuser, "transformer_damage", 0.0025, asset_id="T-5007", circuit="F7")
    again = report_fault(w, superuser, "wire_down", 0.0003, asset_id="P1043")        # ~23 m from the first
    queued = {r[0] for r in superuser.execute(
        "SELECT args->>'flag_id' FROM jobs.procrastinate_jobs WHERE task_name = 'fv:link'").fetchall()}
    assert {first, other, t1, t2, again} <= queued

    links = lambda fid: superuser.execute(  # noqa: E731
        "SELECT CASE WHEN a = %s THEN b ELSE a END, kind, state, score, reasons FROM app.fault_link "
        "WHERE (a = %s OR b = %s) AND created_by IS NULL ORDER BY score DESC", (fid, fid, fid)).fetchall()
    superuser.execute("DELETE FROM app.fault_link WHERE a = ANY(%s) OR b = ANY(%s)",
                      ([first, other, t1, t2, again],) * 2)   # T7.20's at-once suggestions, made before the moves

    made = run(pg, superuser, again)
    got = links(again)
    assert len(made) == 1 and [(g[0], g[1], g[2]) for g in got] == [(first, "duplicate", "suggested")]
    assert got[0][3] >= 0.9 and "same asset: P1043" in got[0][4]
    assert run(pg, superuser, again) == []                                  # once per pair

    made = run(pg, superuser, t2)
    got = links(t2)
    assert len(made) == 1 and [(g[0], g[1]) for g in got] == [(t1, "related")] and "same circuit: F7" in got[0][4]

    assert run(pg, superuser, other) == []        # near, same type, another pole: not suggested
    item = superuser.execute("SELECT headline, refs FROM app.feed_item WHERE type = 'link_suggested' "
                             "AND refs->>'link_id' = %s", (made[0],)).fetchone()
    assert item[0].startswith("Possibly related: transformer damage fault") and item[1]["flag_id"] == t2


def test_a_hand_filed_fault_gets_no_duplicate_suggestion(client, pg, superuser):
    """The person filing it passed (or overrode) the duplicate check already."""
    w = Caller(client)
    for dx in (0.0, 0.0001):
        r = client.post("/api/v1/hazard-flags", headers=w.read, json={
            "hazard_type": "wire_down", "severity": "high", "confirm_new": True,
            "point": {"type": "Point", "coordinates": [LON - 1 + dx, LAT]}})
        assert r.status_code == 201, r.text
    assert run(pg, superuser, r.json()["id"]) == []
