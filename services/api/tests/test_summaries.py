"""Fault summaries by area and by user (plan 5.1) in org-w, around a random spot per run. All synthetic."""

from __future__ import annotations

import random
import uuid

from .conftest import Caller, sign_reenergize
from .test_faults import after_photo, move
from .test_operations import org_w  # noqa: F401 - fixture
from .test_patrol import square
from .test_reports import conforms


def test_faults_are_counted_by_zone_territory_circuit_polygon_and_user(client, org_w, superuser):
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Summary storm"}).json()["id"]
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Sum 1", "storm_event_id": storm}).json()
    client.put(f"/api/v1/crews/{crew['id']}/members/{users[worker.sub]}", headers=boss.read, json={})
    lon, lat, tag = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4), uuid.uuid4().hex[:8]

    def filed(x, severity):   # the worker's crew works this storm, so each fault joins it
        r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "tree_on_line", "severity": severity, "confirm_new": True,
            "point": {"type": "Point", "coordinates": [x, lat + 0.005]}})
        assert r.status_code == 201, r.text
        return r.json()
    a, b, far = filed(lon + 0.002, "high"), filed(lon + 0.008, "low"), filed(lon + 0.05, "high")
    dup = filed(lon + 0.0081, "low")
    assert move(boss, dup, "duplicate", duplicate_of=b["id"]).status_code == 200

    zone = client.post("/api/v1/patrol-zones", headers=boss.read,
                       json={"storm_event_id": storm, "name": f"Zone {tag}", "geometry": square(lon, lat)})
    assert zone.status_code == 201, zone.text
    org = str(org_w)
    ter = superuser.execute("INSERT INTO app.territory (org_id, name, geom) VALUES (%s, %s, ST_Multi("
                            "ST_MakeEnvelope(%s, %s, %s, %s, 4326))::geography) RETURNING id",
                            (org, f"Ter {tag}", lon + 0.04, lat, lon + 0.06, lat + 0.01)).fetchone()[0]
    ckt = superuser.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, name) "
                            "VALUES (%s, 'gis', %s, 'circuit', %s) RETURNING id",
                            (org, f"CKT-{tag}", f"Circuit {tag}")).fetchone()[0]
    pole = superuser.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, parent_id) "
                             "VALUES (%s, 'gis', %s, 'pole', %s) RETURNING id", (org, f"P-{tag}", ckt)).fetchone()[0]
    superuser.execute("UPDATE app.hazard_flag SET asset_id = %s WHERE org_id = %s AND id = %s", (pole, org, a["id"]))

    # The worker fixes a; the supervisor verifies it.
    a = move(worker, a, "in_progress").json()
    after_photo(worker, a)
    a = move(worker, a, "remediated").json()
    assert sign_reenergize(boss, a["id"], where=tuple(a["point"]["coordinates"])).status_code == 201
    assert move(boss, a, "verified").status_code == 200

    def areas(by, **params):
        r = client.get("/api/v1/fault-summaries/areas", headers=boss.read,
                       params={"by": by, "storm_event_id": storm, **params})
        assert r.status_code == 200, r.text
        conforms(r.json(), "FaultSummaryByArea")
        return r.json()

    z = areas("zone")
    assert (z["total"], z["exercise"]) == (3, False)          # the duplicate is left out
    assert [(x["id"], x["total"]) for x in z["areas"]] == [(zone.json()["id"], 2)]
    assert z["areas"][0]["by_status"]["verified"] == 1 and z["areas"][0]["by_severity"]["low"] == 1
    assert z["outside"]["total"] == 1 and z["outside"]["by_severity"]["high"] == 1

    t = areas("territory")
    assert [(x["id"], x["name"], x["total"]) for x in t["areas"]] == [(ter, f"Ter {tag}", 1)]
    assert t["outside"]["total"] == 2

    c = areas("circuit")
    assert [(x["id"], x["name"], x["total"]) for x in c["areas"]] == [(ckt, f"Circuit {tag}", 1)]
    assert c["outside"]["total"] == 2
    assert areas("zone", **{"from": "2099-01-01T00:00:00Z"})["total"] == 0

    r = client.post("/api/v1/fault-summaries/area", headers=boss.read,
                    json={"area": square(lon, lat), "storm_event_id": storm, "limit": 1})
    assert r.status_code == 200, r.text
    conforms(r.json(), "FaultSummaryForPolygon")
    s = r.json()
    assert s["total"] == 2 and len(s["faults"]) == 1 and s["truncated"] is True
    assert s["faults"][0]["id"] in (a["id"], b["id"])

    u = client.get("/api/v1/fault-summaries/users", headers=boss.read, params={"storm_event_id": storm})
    assert u.status_code == 200, u.text
    conforms(u.json(), "FaultSummaryByUser")
    by = {x["user_id"]: x for x in u.json()["users"]}
    assert (by[users[worker.sub]]["identified"], by[users[worker.sub]]["resolved"]) == (4 - 1, 1)
    assert (by[users[boss.sub]]["verified"], by[users[boss.sub]]["identified"]) == (1, 0)
    assert u.json()["totals"] == {"identified": 3, "resolved": 1, "verified": 1}

    # Field workers can't; bad input is refused.
    assert client.get("/api/v1/fault-summaries/users", headers=worker.read).status_code == 403
    assert client.get("/api/v1/fault-summaries/areas", headers=boss.read, params={"by": "zone"}).status_code == 400
    assert client.get("/api/v1/fault-summaries/areas", headers=boss.read, params={"by": "county"}).status_code == 400
    assert client.get("/api/v1/fault-summaries/areas", headers=boss.read,
                      params={"by": "circuit", "storm_event_id": f"stm_{'0' * 32}"}).status_code == 404
    assert client.get("/api/v1/fault-summaries/users", headers=boss.read,
                      params={"from": "2026-01-02T00:00:00Z", "to": "2026-01-01T00:00:00Z"}).status_code == 400
    bad = client.post("/api/v1/fault-summaries/area", headers=boss.read,
                      json={"area": {"type": "Point", "coordinates": [lon, lat]}})
    assert bad.status_code == 422


def test_without_a_storm_exercise_faults_are_left_out(client, org_w):
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    drill = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Drill", "exercise": True})
    assert drill.status_code == 201, drill.text
    storm = drill.json()["id"]
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Drill 1", "storm_event_id": storm}).json()
    client.put(f"/api/v1/crews/{crew['id']}/members/{users[worker.sub]}", headers=boss.read, json={})
    lon, lat = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4)
    assert client.post("/api/v1/hazard-flags", headers=worker.read, json={
        "hazard_type": "tree_on_line", "severity": "high", "confirm_new": True,
        "point": {"type": "Point", "coordinates": [lon + 0.001, lat + 0.001]}}).status_code == 201

    def total(**extra):
        r = client.post("/api/v1/fault-summaries/area", headers=boss.read, json={"area": square(lon, lat), **extra})
        assert r.status_code == 200, r.text
        return r.json()
    assert total(storm_event_id=storm)["total"] == 1 and total(storm_event_id=storm)["exercise"] is True
    assert total()["total"] == 0
