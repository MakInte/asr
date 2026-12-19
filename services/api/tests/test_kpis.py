"""Storm KPIs and the funnel (plan 4.7): golden files for the arithmetic, then the endpoint. All synthetic.

Regenerate a golden file after a deliberate change with FV_UPDATE_GOLDEN=1, and check the diff by hand.
"""

from __future__ import annotations

import json
import os
import random
from datetime import date, datetime
from pathlib import Path

import pytest

from fieldvoice_api.kpis import compute

from .conftest import Caller
from .test_operations import org_w  # noqa: F401 - fixture
from .test_reports import conforms

GOLDEN = Path(__file__).parent / "fixtures" / "kpis"


def _when(v: str) -> datetime:
    return datetime.fromisoformat(v.replace("Z", "+00:00"))


def _load(name: str):
    raw = json.loads((GOLDEN / f"{name}_input.json").read_text())
    rows = lambda xs: [{k: _when(v) if k == "created_at" else v for k, v in x.items()} for x in xs]  # noqa: E731
    storm = {k: _when(v) if k.endswith("_at") and v else v for k, v in raw["storm"].items()}
    assets = {k: {**v, "as_of": date.fromisoformat(v["as_of"]) if v["as_of"] else None}
              for k, v in raw["assets"].items()}
    return compute(storm, rows(raw["flags"]), rows(raw["revisions"]), rows(raw["work_orders"]),
                   rows(raw["reports"]), assets, _when(raw["as_of"]))


@pytest.mark.parametrize("name", ["storm", "empty"])
def test_kpis_match_the_golden_files(name):
    got = _load(name)
    conforms(json.loads(json.dumps(got)), "StormKpis")
    path = GOLDEN / f"{name}_expected.json"
    if os.environ.get("FV_UPDATE_GOLDEN"):
        path.write_text(json.dumps(got, indent=1, sort_keys=True) + "\n")
    assert got == json.loads(path.read_text())


def test_the_storm_golden_numbers_are_the_hand_worked_ones():
    k = _load("storm")
    assert k["faults"]["total"] == 7 and k["faults"]["open"] == 4          # f8 is after as_of
    assert k["faults"]["by_status"]["reported"] == 2                         # f3's 13:00 move is after as_of
    assert [s["reached"] for s in k["funnel"]] == [6, 3, 2, 1, 1]            # the duplicate is left out
    rep = k["time_in_status"]["reported"]
    assert (rep["finished"], rep["median_seconds"], rep["p90_seconds"]) == (5, 3600, 7200)
    assert (rep["current"], rep["oldest_current_seconds"]) == (2, 36000)
    out = k["customers_out"]
    assert out["kind"] == "estimate" and out["label"].startswith("Estimate")
    assert out["value"] == 900 and out["assets_nested"] == 1                 # T1 sits under C1
    assert {m["input"] for m in out["missing"]} == {"fault_asset", "customer_count"}
    assert k["work_orders"]["total"] == 2 and k["reports"] == {
        "total": 2, "urgent": 1, "by_review_state": {"machine_draft": 0, "pending_review": 1, "confirmed": 1,
                                                     "auto_accepted": 0, "withdrawn": 0}}


def test_an_empty_storm_has_no_estimate_and_no_shares():
    k = _load("empty")
    assert k["exercise"] is True and k["customers_out"]["value"] is None
    assert all(s["share"] is None for s in k["funnel"])


def test_the_endpoint_follows_faults_through_the_storm(client, org_w):
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "KPI storm"}).json()["id"]
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "KPI crew", "storm_event_id": storm}).json()
    client.put(f"/api/v1/crews/{crew['id']}/members/{users[worker.sub]}", headers=boss.read, json={})
    path = f"/api/v1/storm-events/{storm}/kpis"
    assert client.get(path, headers=worker.read).status_code == 403
    assert client.get(f"/api/v1/storm-events/stm_{'0' * 32}/kpis", headers=boss.read).status_code == 404
    lon, lat = random.uniform(-110, -85), random.uniform(33, 44)
    for i in range(3):   # the worker's crew works this storm, so each fault joins it
        r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "wire_down_unguarded", "severity": "high", "confirm_new": True,
            "point": {"type": "Point", "coordinates": [lon + i / 100, lat]}})
        assert r.status_code == 201, r.text
    k = client.get(path, headers=boss.read).json()
    conforms(k, "StormKpis")
    assert k["storm_event"]["id"] == storm and k["exercise"] is False
    assert k["faults"]["by_status"]["reported"] == 3 and k["funnel"][0]["reached"] == 3
    assert k["customers_out"]["value"] is None
    assert k["customers_out"]["missing"] == [{"input": "fault_asset", "count": 3,
                                              "detail": "open faults not tied to an asset"}]
    early = client.get(path, headers=boss.read, params={"as_of": "2000-01-01T00:00:00Z"}).json()
    assert early["faults"]["total"] == 0
