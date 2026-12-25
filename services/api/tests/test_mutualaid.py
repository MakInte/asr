"""Mutual-aid onboarding and the briefing (plan 3.7), in org-h, with Keycloak replaced by MemoryGuests.
Each run works in its own random territory (the database may be reused). All synthetic."""

from __future__ import annotations

import asyncio
import random
import uuid

import pytest

from fieldvoice_api import admin, mutualaid
from fieldvoice_api.db import Database
from fieldvoice_api.guests import MemoryGuests

from .conftest import Caller, mint
from .test_photos import org_h  # noqa: F401 - fixture


@pytest.fixture
def guests(client):
    before = client.app.state.guests
    client.app.state.guests = MemoryGuests()
    yield client.app.state.guests
    client.app.state.guests = before


@pytest.fixture
def area(pg, org_h):
    """A 0.2° square territory somewhere in the US, and a point inside it and one outside."""
    lon, lat = round(random.uniform(-115, -80), 4), round(random.uniform(32, 45), 4)
    tid = admin.add_territory("org-h", f"Area {uuid.uuid4().hex[:8]}", {"type": "Polygon", "coordinates": [[
        [lon, lat], [lon + 0.2, lat], [lon + 0.2, lat + 0.2], [lon, lat + 0.2], [lon, lat]]]}, url=pg["migrate"])
    return {"id": tid, "inside": (lon + 0.1, lat + 0.1), "outside": (lon + 0.5, lat + 0.1)}


@pytest.fixture
def boss(client, org_h):
    return Caller(client, org="H", roles=("supervisor",))


def storm(boss: Caller) -> str:
    r = boss.client.post("/api/v1/storm-events", headers=boss.read, json={"name": "Derecho"})
    assert r.status_code == 201, r.text
    return r.json()["id"]


def make_code(boss: Caller, area, **extra) -> dict:
    body = {"storm_event_id": extra.pop("storm_event_id", None) or storm(boss), "territory_id": area["id"], **extra}
    r = boss.client.post("/api/v1/mutual-aid/codes", headers=boss.read, json=body)
    assert r.status_code == 201, r.text
    return r.json()


def enrol(client, code: str, name: str = "Sam Visitor"):
    return client.post("/api/v1/mutual-aid/enrolments", json={"code": code, "display_name": name,
                                                               "company": "Neighbor Electric Co-op"})


def as_guest(client, guests: MemoryGuests, enrolled: dict) -> Caller:
    """A Caller with the token Keycloak would give the guest's account."""
    kc_id = next(k for k, a in guests.accounts.items() if a["username"] == enrolled["username"])
    c = Caller(client, org="H")
    c.sub = kc_id
    c.read = {"Authorization": f"Bearer {mint(kc_id, 'H', 'openid read', ('field_worker',))}"}
    return c


def fault(c: Caller, where) -> str:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": "wire_down", "severity": "critical", "point": {"type": "Point", "coordinates": list(where)},
        "confirm_new": True})
    assert r.status_code == 201, r.text
    return r.json()["id"]


def test_a_code_makes_a_storm_guest_who_sees_only_their_territory(client, guests, area, boss):
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Visitors 1", "mutual_aid": True}).json()
    code = make_code(boss, area, crew_id=crew["id"], max_uses=5, guest_hours=10_000 // 100)
    assert code["status"] == "active" and len(code["code"]) == 14 and code["guest_hours"] <= 72, "capped by the org"
    assert "code" not in client.get("/api/v1/mutual-aid/codes", headers=boss.read).json()["codes"][0], "shown once"
    inside, outside = fault(boss, area["inside"]), fault(boss, area["outside"])

    typed = code["code"].replace("-", "").lower().replace("0", "o")   # as someone might type it
    r = enrol(client, typed)
    assert r.status_code == 201, r.text
    got = r.json()
    assert got["password_change_required"] and got["org"] == "org-h" and got["territory_id"] == area["id"]
    account = next(a for a in guests.accounts.values() if a["username"] == got["username"])
    assert account["enabled"] and account["password"] == got["password"] and account["org"] == "kc-org-h"

    guest = as_guest(client, guests, got)
    seen = lambda where: {f["id"] for f in client.get("/api/v1/hazard-flags", headers=guest.read, params={  # noqa: E731
        "lat": where[1], "lon": where[0], "radius_m": 5000}).json()["flags"]}
    assert inside in seen(area["inside"]) and outside not in seen(area["outside"])
    assert client.get(f"/api/v1/hazard-flags/{outside}", headers=guest.read).status_code == 404
    assert client.get("/api/v1/crews/mine", headers=guest.read).json()["id"] == crew["id"]
    listed = client.get("/api/v1/mutual-aid/guests", headers=boss.read).json()["guests"]
    assert next(g for g in listed if g["username"] == got["username"])["company"] == "Neighbor Electric Co-op"
    assert client.get("/api/v1/mutual-aid/guests", headers=guest.read).status_code == 403
    assert client.get("/api/v1/mutual-aid/codes", headers=guest.read).status_code == 403


def test_expired_revoked_used_up_and_unknown_codes_are_refused(client, guests, area, boss, superuser):
    once = make_code(boss, area, max_uses=1)
    assert enrol(client, once["code"]).status_code == 201
    r = enrol(client, once["code"])
    assert (r.status_code, r.json()["code"]) == (410, "code_used_up")

    old = make_code(boss, area)
    superuser.execute("UPDATE app.enrolment_code SET created_at = now() - interval '2 days', "
                      "expires_at = now() - interval '1 second' WHERE id = %s", (old["id"],))
    r = enrol(client, old["code"])
    assert (r.status_code, r.json()["code"]) == (410, "code_expired")

    withdrawn = make_code(boss, area)
    assert client.post(f"/api/v1/mutual-aid/codes/{withdrawn['id']}/revocation", headers=boss.read).json()[
        "status"] == "revoked"
    assert enrol(client, withdrawn["code"]).json()["code"] == "code_revoked"

    sid = storm(boss)
    closing = make_code(boss, area, storm_event_id=sid)
    client.post(f"/api/v1/storm-events/{sid}/closure", headers={**boss.read, "If-Match": '"1"'})
    assert enrol(client, closing["code"]).json()["code"] == "storm_closed"

    r = enrol(client, mutualaid.new_code())
    assert (r.status_code, r.json()["code"]) == (404, "code_unknown")
    users = superuser.execute("SELECT count(*) FROM app.guest_account g JOIN app.enrolment_code c ON c.id = g.code_id "
                              "WHERE c.id = ANY(%s)", ([old["id"], withdrawn["id"], closing["id"]],)).fetchone()[0]
    assert users == 0 and len(guests.accounts) == 1, "no account made for a refused code"

    working = make_code(boss, area)
    guests.fail = True
    r = enrol(client, working["code"])
    assert r.status_code == 503
    guests.fail = False
    assert enrol(client, working["code"]).status_code == 201, "a failed try doesn't use the code up"


def test_an_ended_guest_is_refused_everywhere_and_turned_off(client, pg, guests, area, boss, org_h, superuser):
    code = make_code(boss, area, max_uses=2)
    first, second = enrol(client, code["code"]).json(), enrol(client, code["code"]).json()
    guest = as_guest(client, guests, first)
    assert client.get("/api/v1/hazard-flags", headers=guest.read, params={
        "lat": area["inside"][1], "lon": area["inside"][0]}).status_code == 200
    r = client.post(f"/api/v1/mutual-aid/guests/{first['user_id']}/end", headers=boss.read)
    assert r.status_code == 200 and r.json()["active"] is False
    for path in ("/api/v1/hazard-flags?lat=40&lon=-100", "/api/v1/config", "/api/v1/crews/mine"):
        r = client.get(path, headers=guest.read)
        assert (r.status_code, r.json()["code"]) == (403, "access_expired"), path
    kc = {a["username"]: a for a in guests.accounts.values()}
    assert kc[first["username"]]["enabled"] is False and kc[second["username"]]["enabled"] is True

    superuser.execute("UPDATE app.guest_account SET expires_at = now() - interval '1 minute' WHERE user_id = %s",
                      (second["user_id"],))

    async def run_job():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org_id=org_h) as conn:
                return await mutualaid.disable_ended(conn, org_h, guests)
        finally:
            await db.close()

    assert asyncio.run(run_job()) >= 1
    assert kc[second["username"]]["enabled"] is False, "the hourly job turned the ended account off"


def test_the_briefing_covers_the_days_work_and_respects_the_restricted_layer(client, guests, area, boss, org_h,
                                                                             superuser):
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Visitors 2", "mutual_aid": True}).json()
    code = make_code(boss, area, crew_id=crew["id"])
    guest = as_guest(client, guests, enrol(client, code["code"]).json())
    x, y = area["inside"]
    loads = {}
    for name, restricted, where in (("Clinic", False, (x + 0.001, y)), ("Home oxygen", True, (x - 0.001, y)),
                                    ("Far hospital", False, area["outside"])):
        loads[name] = superuser.execute(
            "INSERT INTO app.critical_load (org_id, category, name, geom, restricted, source, source_date, external_id) "
            "VALUES (%s, 'medical', %s, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, %s, 'synthetic', "
            "'2026-12-01', %s) RETURNING id", (org_h, name, *where, restricted, uuid.uuid4().hex)).fetchone()[0]
    hazard = fault(boss, (x + 0.002, y))
    alert = client.post("/api/v1/crew-alerts", headers=boss.read, json={
        "alert_type": "flooding", "point": {"type": "Point", "coordinates": [x, y + 0.002]}}).json()

    r = client.get("/api/v1/briefing", headers=guest.read)
    assert (r.status_code, r.json()["code"]) == (422, "no_work_area"), "no work yet and no place given"
    wo = client.post("/api/v1/work-orders", headers=boss.read, json={"flag_ids": [hazard], "crew_id": crew["id"]}).json()
    b = client.get("/api/v1/briefing", headers=guest.read, params={"radius_m": 2000}).json()
    assert [w["id"] for w in b["work_orders"]] == [wo["id"]]
    assert hazard in [h["id"] for h in b["hazards"]] and alert["id"] in [a["id"] for a in b["crew_alerts"]]
    names = {c["name"] for c in b["critical_loads"]}
    assert "Clinic" in names and "Home oxygen" not in names, "the restricted layer stays hidden from guests"
    assert [t["id"] for t in b["territories"]] == [area["id"]] and b["access_ends_at"]

    far = client.get("/api/v1/briefing", headers=guest.read, params={"lat": area["outside"][1],
                                                                     "lon": area["outside"][0], "radius_m": 2000}).json()
    assert "Far hospital" not in {c["name"] for c in far["critical_loads"]}, "outside their territory"

    sup = client.get("/api/v1/briefing", headers=boss.read, params={"lat": y, "lon": x, "radius_m": 2000}).json()
    assert {"Clinic", "Home oxygen"} <= {c["name"] for c in sup["critical_loads"]} and sup["territories"] is None
