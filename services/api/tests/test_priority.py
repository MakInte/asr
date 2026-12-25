"""Fault prioritization (plan 4.5): scoring fixtures with and without customer counts, and the API over
synthetic assets in org-w."""

from __future__ import annotations

import uuid

import pytest

from fieldvoice_api.priority import Inputs, score

from .test_operations import org_w  # noqa: F401 - fixture
from .conftest import Caller


# ---- fixtures: inputs -> score, reasons, missing ---------------------------------------------------------

CASES = [
    ("a wire down on a 3 200-customer circuit with a hospital, quick to fix",
     Inputs("critical", True, "pole", 3200, "ast_circuit", {"hospital": 1}, "ast_circuit", 1.5),
     91.7, ["severity", "safety", "customers", "hierarchy", "critical_loads", "repair_time"], []),
    ("the same fault before the utility uploaded customer counts",
     Inputs("critical", True, "pole", None, None, {"hospital": 1}, "ast_circuit", 1.5),
     68.0, ["severity", "safety", "hierarchy", "critical_loads", "repair_time"], ["customer_counts"]),
    ("a leaning pole, no asset matched, no repair time configured",
     Inputs("medium", False), 16.0, ["severity"], ["customer_counts", "asset", "repair_hours"]),
    ("a substation fault feeding 20 000 customers and four critical loads, long repair",
     Inputs("high", False, "substation", 20000, "ast_sub", {"hospital": 2, "water": 2}, "ast_feeder", 12),
     78.0, ["severity", "customers", "hierarchy", "critical_loads", "repair_time"], []),
    ("a tree on a transformer serving 40 customers",
     Inputs("high", False, "transformer", 40, "ast_tx", {}, None, 4),
     46.4, ["severity", "customers", "hierarchy", "repair_time"], []),
]


@pytest.mark.parametrize("name,inputs,expected,factors,missing", CASES, ids=[c[0] for c in CASES])
def test_scoring_fixtures(name, inputs, expected, factors, missing):
    p = score(inputs)
    assert p.score == expected, p.reasons
    assert [r["factor"] for r in p.reasons] == factors
    assert p.missing == missing
    assert all(r["detail"] for r in p.reasons), "every part says what it used"
    assert 0 <= p.score <= 100


def test_more_customers_never_lower_the_score_and_missing_counts_never_guess():
    base = dict(severity="high", safety=False, asset_type="pole", critical_loads={}, repair_hours=3)
    scores = [score(Inputs(customers=n, customers_from="c", **base)).score for n in (0, 10, 100, 1000, 5000, 50000)]
    assert scores == sorted(scores) and scores[-1] == scores[-2], "capped at 5 000"
    assert score(Inputs(customers=None, **base)).score == score(Inputs(customers=0, customers_from="c", **base)).score


# ---- the API over synthetic assets -------------------------------------------------------------------------


@pytest.fixture(scope="module")
def network(org_w, pg):
    """substation -> circuit -> pole, a 1 200-customer count on the circuit, a hospital on the circuit, and
    a hazard type with a repair time (all synthetic)."""
    import psycopg

    run = uuid.uuid4().hex[:8]
    with psycopg.connect(pg["super"], autocommit=True) as su:
        def asset(kind, parent, lon):
            return su.execute(
                "INSERT INTO app.asset (org_id, source, external_id, asset_type, parent_id, geom) VALUES "
                "(%s, 'gis', %s, %s, %s, ST_SetSRID(ST_MakePoint(%s, 41.0), 4326)::geography) RETURNING id",
                (org_w, f"{kind}-{run}-{lon}", kind, parent, lon)).fetchone()[0]
        sub = asset("substation", None, -87.0)
        circuit = asset("circuit", sub, -87.01)
        pole = asset("pole", circuit, -87.02)
        bare = asset("pole", None, -87.03)
        su.execute("INSERT INTO app.customer_count (org_id, asset_id, customers, as_of, source) "
                   "VALUES (%s, %s, 1200, '2026-12-01', 'synthetic')", (org_w, circuit))
        su.execute("INSERT INTO app.critical_load (org_id, category, name, geom, asset_id, source, source_date, "
                   "external_id) VALUES (%s, 'hospital', 'General', 'SRID=4326;POINT(-87.01 41.0)', %s, 'synthetic', "
                   "'2026-12-01', %s)", (org_w, circuit, f"h-{run}"))
        su.execute("INSERT INTO app.code_list_item (org_id, list, code, name, attrs) VALUES "
                   "(%s, 'hazard_type', 'tree_on_line', 'Tree on line', '{\"repair_hours\": \"3\"}') "
                   "ON CONFLICT (org_id, list, code) DO UPDATE SET attrs = EXCLUDED.attrs", (org_w,))
    return {"pole": pole, "bare": bare, "circuit": circuit}


def test_the_api_explains_each_faults_score(client, network, superuser):
    boss = Caller(client, org="W", roles=("supervisor",))
    ids = {}
    for name, asset in (("counted", network["pole"]), ("uncounted", network["bare"]), ("none", None)):
        r = client.post("/api/v1/hazard-flags", headers=boss.read, json={
            "hazard_type": "tree_on_line", "severity": "high", "confirm_new": True,
            "point": {"type": "Point", "coordinates": [-87.02 - len(ids) * 0.01, 41.0]}})
        ids[name] = r.json()["id"]
        if asset:
            superuser.execute("UPDATE app.hazard_flag SET asset_id = %s WHERE id = %s", (asset, ids[name]))
    got = {k: client.get(f"/api/v1/hazard-flags/{v}/priority", headers=boss.read).json() for k, v in ids.items()}
    counted = got["counted"]
    assert counted["missing"] == [] and {r["factor"] for r in counted["reasons"]} == {
        "severity", "customers", "hierarchy", "critical_loads", "repair_time"}
    assert "1200 customers" in next(r["detail"] for r in counted["reasons"] if r["factor"] == "customers")
    assert got["uncounted"]["missing"] == ["customer_counts"]
    assert got["none"]["missing"] == ["customer_counts", "asset"]
    assert counted["score"] > got["uncounted"]["score"] > got["none"]["score"]
    worker = Caller(client, org="W")
    assert client.get(f"/api/v1/hazard-flags/{ids['counted']}/priority", headers=worker.read).status_code == 403


def test_the_queue_puts_the_most_urgent_first_and_filters(client, network, superuser):
    boss = Caller(client, org="W", roles=("supervisor",))
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Queue test"}).json()["id"]
    made = {}
    for name, sev, asset in (("low", "low", None), ("big", "high", network["pole"]), ("mid", "medium", None)):
        r = client.post("/api/v1/hazard-flags", headers=boss.read, json={
            "hazard_type": "tree_on_line", "severity": sev, "confirm_new": True,
            "point": {"type": "Point", "coordinates": [-86.5 - len(made) * 0.01, 41.2]}})
        made[name] = r.json()["id"]
        superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s, asset_id = %s WHERE id = %s",
                          (storm, asset, made[name]))
    q = client.get("/api/v1/queue", headers=boss.read, params={"storm_event_id": storm}).json()
    assert [f["id"] for f in q["flags"]] == [made["big"], made["mid"], made["low"]]
    assert q["flags"][0]["priority"]["score"] > q["flags"][1]["priority"]["score"]
    only = client.get("/api/v1/queue", headers=boss.read, params={"storm_event_id": storm,
                                                                   "severity": ["low", "medium"]}).json()
    assert {f["id"] for f in only["flags"]} == {made["low"], made["mid"]}
    newest = client.get("/api/v1/queue", headers=boss.read, params={"storm_event_id": storm, "sort": "newest"}).json()
    assert [f["id"] for f in newest["flags"]] == [made["mid"], made["big"], made["low"]]
    wo = client.post("/api/v1/work-orders", headers=boss.read, json={"flag_ids": [made["big"]]}).json()
    q = client.get("/api/v1/queue", headers=boss.read, params={"storm_event_id": storm}).json()
    assert q["flags"][0]["work_order"]["id"] == wo["id"]
    assert client.get("/api/v1/queue", headers=Caller(client, org="W").read).status_code == 403
