"""Material roll-up and fleet health (plan 4.8). All synthetic."""

from __future__ import annotations

import json
import random

import pytest

from fieldvoice_api.materialuse import rollup

from .conftest import Caller, flac
from .test_api import put_chunk
from .test_reports import conforms
from .test_reportview import report


@pytest.fixture
def sworker(stub_client):
    return Caller(stub_client)


@pytest.fixture
def boss(stub_client):
    return Caller(stub_client, roles=("supervisor",))


def test_rollup_adds_quantities_and_counts_unsaid_ones_apart():
    rows = [{"circuit": "C-11", "zone_id": "pz_1", "zone_name": "North",
             "materials": [{"code": "XF25", "name": "said name", "unit": "ea", "quantity": 2}]},
            {"circuit": None, "zone_id": None, "zone_name": None,
             "materials": [{"code": "XF25", "name": "said name", "unit": "ea"},
                           {"code": "W2", "name": "Wire", "unit": "ft", "quantity": 150.5}]},
            {"circuit": "C-11", "zone_id": "pz_1", "zone_name": "North", "materials": []}]
    got = rollup(rows, {"XF25": {"name": "25 kVA transformer", "unit": "ea"}})
    assert got["reports"] == 3 and got["reports_with_materials"] == 2
    assert got["totals"] == [
        {"code": "W2", "name": "Wire", "unit": "ft", "quantity": 150.5, "reports": 1, "unquantified": 0},
        {"code": "XF25", "name": "25 kVA transformer", "unit": "ea", "quantity": 2, "reports": 2, "unquantified": 1}]
    assert [c["circuit"] for c in got["by_circuit"]] == ["C-11", None]
    assert [(z["zone_id"], [m["quantity"] for m in z["materials"]]) for z in got["by_zone"]] == [
        ("pz_1", [2]), (None, [150.5, 0])]


def test_the_storm_rollup_groups_by_circuit_and_zone(sworker, boss, superuser):
    storm = boss.client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Materials storm"}).json()["id"]
    lon, lat = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4)
    zone = boss.client.post("/api/v1/patrol-zones", headers=boss.read, json={
        "storm_event_id": storm, "name": "Zone M", "geometry": {"type": "Polygon", "coordinates": [[
            [lon, lat], [lon + 0.01, lat], [lon + 0.01, lat + 0.01], [lon, lat + 0.01], [lon, lat]]]}}).json()["id"]
    inside, outside = report(sworker)[1]["id"], report(sworker)[1]["id"]
    for rid, fields, where in ((inside, {"circuit": "C-11", "materials": [
                                   {"code": "XF25", "name": "Transformer", "unit": "ea", "quantity": 2}]},
                                [lon + 0.005, lat + 0.005]),
                               (outside, {"materials": [{"code": "XF25", "name": "Transformer", "unit": "ea"}]},
                                [lon + 1, lat + 1])):
        superuser.execute(
            """UPDATE app.report SET body = jsonb_set(jsonb_set(body, '{fields}', coalesce(body->'fields', '{}')
                                                                    || %s::jsonb),
                                                      '{location}', %s::jsonb) WHERE id = %s""",
            (json.dumps(fields), json.dumps({"point": {"type": "Point", "coordinates": where}}), rid))

    path = f"/api/v1/storm-events/{storm}/materials"
    assert sworker.client.get(path, headers=sworker.read).status_code == 403
    r = boss.client.get(path, headers=boss.read)
    assert r.status_code == 200, r.text
    got = r.json()
    conforms(got, "MaterialRollup")
    xf = [m for m in got["totals"] if m["code"] == "XF25"]
    assert xf == [{"code": "XF25", "name": "Transformer", "unit": "ea", "quantity": 2, "reports": 2,
                   "unquantified": 1}]
    by_zone = {z["zone_id"]: z for z in got["by_zone"]}
    assert by_zone[zone]["zone_name"] == "Zone M" and by_zone[zone]["materials"][0]["quantity"] == 2
    assert {c["circuit"] for c in got["by_circuit"]} >= {"C-11", None}


def test_fleet_health_shows_last_upload_battery_and_version(sworker, boss, superuser):
    sid, _, device = report(sworker)
    assert put_chunk(sworker, sid, 1, flac("fleet")).status_code in (200, 201)
    superuser.execute(
        """INSERT INTO app.context_event (org_id, session_id, kind, t_mono_ns, boot, seq, utc, payload)
           SELECT org_id, id, 'battery', 99, 1, 99, now(), '{"pct": 12, "charging": false}'::jsonb
           FROM app.session WHERE id = %s""", (sid,))

    assert sworker.client.get("/api/v1/fleet", headers=sworker.read).status_code == 403
    assert boss.client.get("/api/v1/fleet", headers=boss.read, params={"stale_after_min": 0}).status_code == 400
    r = boss.client.get("/api/v1/fleet", headers=boss.read)
    assert r.status_code == 200, r.text
    got = r.json()
    conforms(got, "FleetHealth")
    mine = next(d for d in got["devices"] if d["device_id"] == device)
    assert mine["last_upload_at"] and mine["stale"] is False
    assert mine["battery"]["pct"] == 12 and mine["battery"]["charging"] is False
    assert mine["app_version"] and mine["sessions_receiving"] >= 0
    assert got["summary"]["low_battery"] >= 1 and got["summary"]["devices"] >= 1
    assert sum(v["devices"] for v in got["summary"]["app_versions"]) == got["summary"]["devices"]
