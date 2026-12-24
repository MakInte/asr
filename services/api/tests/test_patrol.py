"""Patrol zones and coverage (plan 4.3, 4.8) in org-w, around a random spot per run. All synthetic."""

from __future__ import annotations

import random
import uuid

import pytest

from .conftest import Caller
from .test_crewalerts import at
from .test_operations import org_w  # noqa: F401 - fixture


def square(lon, lat, d=0.01) -> dict:
    return {"type": "Polygon", "coordinates": [[[lon, lat], [lon + d, lat], [lon + d, lat + d], [lon, lat + d],
                                                [lon, lat]]]}


@pytest.fixture
def setting(client, org_w):
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    users = {u["display_name"]: u["id"] for u in client.get("/api/v1/users", headers=boss.read).json()["users"]}
    storm = client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Patrol storm"}).json()["id"]
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Patrol 1", "storm_event_id": storm}).json()
    client.put(f"/api/v1/crews/{crew['id']}/members/{users[worker.sub]}", headers=boss.read, json={})
    spot = (round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4))
    return {"boss": boss, "worker": worker, "storm": storm, "crew": crew["id"], "spot": spot}


def test_zones_are_drawn_assigned_and_versioned(client, setting):
    boss, worker, (lon, lat) = setting["boss"], setting["worker"], setting["spot"]
    r = client.post("/api/v1/patrol-zones", headers=worker.read, json={
        "storm_event_id": setting["storm"], "name": "North", "geometry": square(lon, lat)})
    assert r.status_code == 403
    r = client.post("/api/v1/patrol-zones", headers=boss.read, json={
        "storm_event_id": setting["storm"], "name": "North", "geometry": square(lon, lat)})
    assert r.status_code == 201, r.text
    z = r.json()
    assert z["status"] == "open" and z["geometry"]["type"] == "MultiPolygon"
    path = f"/api/v1/patrol-zones/{z['id']}"
    assert client.patch(path, headers=boss.read, json={"crew_id": setting["crew"]}).status_code == 428
    r = client.patch(path, headers={**boss.read, "If-Match": '"1"'}, json={"crew_id": setting["crew"]})
    assert r.json()["status"] == "assigned" and r.json()["version"] == 2
    r = client.patch(path, headers={**boss.read, "If-Match": '"2"'}, json={"geometry": square(lon, lat, 0.02)})
    assert r.status_code == 200 and r.json()["version"] == 3
    got = client.get(path, headers=worker.read).json()
    assert [sorted(v["changes"]) for v in got["revisions"]] == [["crew_id", "name", "status"], ["crew_id", "status"],
                                                                 ["geometry"]]
    listed = client.get("/api/v1/patrol-zones", headers=worker.read, params={"crew_id": setting["crew"]}).json()
    assert [x["id"] for x in listed["zones"]] == [z["id"]]
    mine = client.get("/api/v1/patrol-zones", headers=worker.read, params={"mine": "true"}).json()["zones"]
    assert [x["id"] for x in mine] == [z["id"]]       # the worker is on the zone's crew
    assert z["id"] not in [x["id"] for x in client.get("/api/v1/patrol-zones", headers=boss.read,
                                                        params={"mine": "true"}).json()["zones"]]
    for bad in ({"type": "LineString", "coordinates": [[lon, lat], [lon + 1, lat]]},
                {"type": "Polygon", "coordinates": [[[lon, lat], [lon, lat], [lon, lat], [lon, lat]]]},
                {"type": "Polygon", "coordinates": "nope"}):
        r = client.post("/api/v1/patrol-zones", headers=boss.read, json={
            "storm_event_id": setting["storm"], "name": "Bad", "geometry": bad})
        assert (r.status_code, r.json()["code"]) == (422, "invalid_geometry"), bad


def test_a_zone_change_tells_the_phones(client, setting, superuser):
    # seq is per org: take this org's head, not the highest across orgs.
    org = superuser.execute("SELECT org_id FROM app.storm_event WHERE id = %s", (setting["storm"],)).fetchone()[0]
    before = superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event WHERE org_id = %s", (org,)).fetchone()[0]
    lon, lat = setting["spot"]
    z = client.post("/api/v1/patrol-zones", headers=setting["boss"].read, json={
        "storm_event_id": setting["storm"], "name": "Ev", "geometry": square(lon, lat)})
    assert z.status_code == 201, z.text
    rows = superuser.execute("SELECT audience, type FROM app.event WHERE org_id = %s AND seq > %s ORDER BY seq",
                             (org, before)).fetchall()
    assert sorted(tuple(x) for x in rows) == [("dashboard", "work_order"), ("device", "patrol_zone")]


def test_coverage_counts_spans_the_zones_crew_passed_while_on_it(client, setting, superuser, org_w):
    boss, worker, (lon, lat) = setting["boss"], setting["worker"], setting["spot"]
    z = client.post("/api/v1/patrol-zones", headers=boss.read, json={
        "storm_event_id": setting["storm"], "name": "Grid", "geometry": square(lon, lat),
        "crew_id": setting["crew"]}).json()
    empty = client.get(f"/api/v1/patrol-zones/{z['id']}/coverage", headers=boss.read).json()
    assert empty["share"] is None and empty["note"]
    run = uuid.uuid4().hex[:6]
    spans = [(lon + 0.002 * (i + 1), lat + 0.005) for i in range(4)]
    for i, (x, y) in enumerate(spans):
        superuser.execute("INSERT INTO app.asset (org_id, source, external_id, asset_type, geom) VALUES "
                          "(%s, 'gis', %s, 'span', ST_SetSRID(ST_MakeLine(ST_MakePoint(%s, %s), ST_MakePoint(%s, %s)),"
                          " 4326)::geography)", (org_w, f"span-{run}-{i}", x, y, x, y + 0.0005))
    superuser.execute("UPDATE app.storm_event SET started_at = now() - interval '3 hours' WHERE id = %s",
                      (setting["storm"],))
    superuser.execute("UPDATE app.crew_member SET joined_at = now() - interval '1 hour' WHERE crew_id = %s",
                      (setting["crew"],))
    device = at(worker, spans[0], age_s=600)                 # on the crew: counts
    at(worker, (spans[1][0] + 0.0002, spans[1][1]), age_s=300, device=device)   # ~17 m away: counts
    at(worker, spans[2], age_s=2 * 3600, device=device)      # before they joined the crew: doesn't
    stranger = Caller(client, org="W")
    at(stranger, spans[3], age_s=60)                         # not on the crew: doesn't
    cov = client.get(f"/api/v1/patrol-zones/{z['id']}/coverage", headers=boss.read).json()
    assert (cov["spans"], cov["spans_patrolled"], cov["share"]) == (4, 2, 0.5)
    tight = client.get(f"/api/v1/patrol-zones/{z['id']}/coverage", headers=boss.read, params={"buffer_ft": 10}).json()
    assert tight["spans_patrolled"] == 1, "the near pass is ~55 ft away"
