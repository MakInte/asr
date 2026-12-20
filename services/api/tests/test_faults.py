"""Faults (plan 14 T6.6, T6.12, T6.13, T6.37): `/hazard-flags`, its state machine and the Report → fault path."""

from __future__ import annotations

import json
import math
import random

import pytest

from fieldvoice_api.faults import NEXT, may_move

from .conftest import Caller, digest, photo_put, sign_reenergize
from .test_reports import confirm, stub_report

STATUSES = ["reported", "assigned", "in_progress", "remediated", "verified", "cancelled", "duplicate"]


def spot() -> tuple[float, float]:
    """A random point in the continental US, so tests sharing the database don't see each other's faults."""
    return round(random.uniform(-120, -75), 6), round(random.uniform(30, 47), 6)


def offset(lon: float, lat: float, east_m: float = 0, north_m: float = 0) -> tuple[float, float]:
    return lon + east_m / (111_320 * math.cos(math.radians(lat))), lat + north_m / 110_574


def point(lon: float, lat: float) -> dict:
    return {"type": "Point", "coordinates": [lon, lat]}


def file(c: Caller, lon: float, lat: float, hazard_type: str = "wire_down_unguarded", key: str | None = None, **extra):
    headers = {**c.read, **({"Idempotency-Key": key} if key else {})}
    body = {"hazard_type": hazard_type, "severity": "high", "point": point(lon, lat), **extra}
    return c.client.post("/api/v1/hazard-flags", headers=headers, json=body)


def after_photo(c: Caller, flag: dict) -> None:
    """The fix's after photo, which `remediated` needs (after_photo_required is on by default, plan 3.4)."""
    r = photo_put(c, c.enrol(), flag_id=flag["id"], where=tuple(flag["point"]["coordinates"]))
    assert r.status_code == 201, r.text


def move(c: Caller, flag: dict, to: str, version: int | None = None, **extra):
    headers = {**c.read, "If-Match": f'"{version if version is not None else flag["version"]}"'}
    return c.client.post(f"/api/v1/hazard-flags/{flag['id']}/transitions", headers=headers, json={"to": to, **extra})


def near(c: Caller, lon: float, lat: float, **params):
    r = c.client.get("/api/v1/hazard-flags", headers=c.read, params={"lat": lat, "lon": lon, **params})
    assert r.status_code == 200, r.text
    return r.json()["flags"]


# ---- the state machine (table-driven) ------------------------------------------------------------


@pytest.mark.parametrize("frm", STATUSES)
def test_cancel_and_duplicate_from_every_state_before_verified_and_nothing_after_a_closing_state(frm):
    closing = frm in ("verified", "cancelled", "duplicate")
    assert ("cancelled" in NEXT[frm]) == (not closing)
    assert ("duplicate" in NEXT[frm]) == (not closing)
    if closing:
        assert NEXT[frm] == frozenset()


def test_the_main_line_and_its_shortcuts():
    assert {"assigned", "in_progress", "remediated"} <= NEXT["reported"]
    assert "verified" not in NEXT["reported"] and "verified" not in NEXT["in_progress"]
    assert NEXT["remediated"] >= {"verified", "in_progress"}
    assert "reported" not in set().union(*NEXT.values())


@pytest.mark.parametrize("roles, frm, to, own, ok", [
    (("field_worker",), "reported", "in_progress", False, True),
    (("field_worker",), "in_progress", "remediated", False, True),
    (("field_worker",), "reported", "assigned", False, False),
    (("field_worker",), "remediated", "verified", False, False),
    (("field_worker",), "remediated", "in_progress", False, False),
    (("field_worker",), "reported", "cancelled", True, True),
    (("field_worker",), "reported", "cancelled", False, False),
    (("field_worker",), "in_progress", "cancelled", True, False),
    (("supervisor",), "reported", "assigned", False, True),
    (("supervisor",), "remediated", "verified", False, True),
    (("supervisor",), "remediated", "in_progress", False, True),
    (("admin",), "assigned", "cancelled", False, True),
    (("auditor",), "reported", "in_progress", False, False),
])
def test_the_permission_table(roles, frm, to, own, ok):
    assert may_move(roles, frm, to, own=own) is ok


# ---- filing and listing ------------------------------------------------------------------------


def test_a_fault_is_filed_and_every_crew_in_the_org_sees_it_nearest_first(client):
    finder, other_crew, other_org = Caller(client), Caller(client), Caller(client, org="B")
    lon, lat = spot()
    r = file(finder, lon, lat, note="primary down across the road")
    assert r.status_code == 201, r.text
    flag = r.json()
    assert flag["status"] == "reported" and flag["version"] == 1 and r.headers["ETag"] == '"1"'
    assert flag["id"].startswith("flt_") and flag["resolved_by"] is None
    assert flag["identified_by_me"] is True and flag["resolved_by_me"] is False
    far = file(finder, *offset(lon, lat, east_m=2_000), hazard_type="flooding").json()
    out = file(finder, *offset(lon, lat, east_m=20_000), hazard_type="broken_pole").json()

    seen = near(other_crew, *offset(lon, lat, north_m=10))
    assert [f["id"] for f in seen] == [flag["id"], far["id"]], "within 5 miles, nearest first"
    assert seen[0]["identified_by_me"] is False, "another crew's view"
    assert 5 <= seen[0]["distance_m"] <= 15
    assert out["id"] in [f["id"] for f in near(other_crew, lon, lat, radius_m=25_000)]
    assert near(other_org, lon, lat) == []
    assert other_org.client.get(f"/api/v1/hazard-flags/{flag['id']}", headers=other_org.read).status_code == 404


def test_a_second_fault_of_the_same_type_within_150_ft_asks_first(client):
    a, b = Caller(client), Caller(client)
    lon, lat = spot()
    first = file(a, lon, lat).json()
    r = file(b, *offset(lon, lat, east_m=30))
    assert r.status_code == 409 and r.json()["code"] == "possible_duplicate", r.text
    assert [f["id"] for f in r.json()["existing"]] == [first["id"]]
    assert file(b, *offset(lon, lat, east_m=30), hazard_type="fire_smoke").status_code == 201, "another type"
    assert file(b, *offset(lon, lat, east_m=60)).status_code == 201, "beyond 150 ft"
    assert file(b, *offset(lon, lat, east_m=30), confirm_new=True).status_code == 201, "the worker said no"


def test_a_retried_filing_returns_the_same_fault(client):
    c = Caller(client)
    lon, lat = spot()
    one = file(c, lon, lat, key="k-1")
    two = file(c, lon, lat, key="k-1")
    assert (one.status_code, two.status_code) == (201, 200)
    assert one.json()["id"] == two.json()["id"] and two.headers["Idempotent-Replayed"] == "true"
    assert file(c, lon, lat, key="k-1", hazard_type="flooding").json()["code"] == "idempotency_key_reused"


@pytest.mark.parametrize("body", [
    {"hazard_type": "Wire Down", "severity": "high", "point": point(-90, 40)},
    {"hazard_type": "wire_down", "severity": "urgent", "point": point(-90, 40)},
    {"hazard_type": "wire_down", "severity": "high", "point": point(-90, 95)},
    {"hazard_type": "wire_down", "severity": "high", "point": point(-90, 40), "transcript": "pole down"},
])
def test_bad_bodies_are_refused(client, body):
    c = Caller(client)
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json=body)
    assert r.status_code == 422, r.text


# ---- moving through statuses -------------------------------------------------------------------


def test_found_by_one_crew_fixed_by_another_verified_by_a_supervisor(client, superuser):
    finder, fixer, boss = Caller(client), Caller(client), Caller(client, roles=("supervisor",))
    lon, lat = spot()
    flag = file(finder, lon, lat).json()
    assert move(fixer, flag, "assigned").status_code == 403, "assigning is a supervisor's"
    flag = move(boss, flag, "assigned").json()
    flag = move(fixer, flag, "in_progress", point=point(*offset(lon, lat, north_m=5))).json()
    assert move(fixer, flag, "verified").status_code == 409, "not straight from in_progress"
    after_photo(fixer, flag)
    r = move(fixer, flag, "remediated", note="re-strung")
    assert r.status_code == 200, r.text
    flag = r.json()
    assert flag["status"] == "remediated" and flag["version"] == 4
    ids = superuser.execute("SELECT identified_by, resolved_by FROM app.hazard_flag WHERE id = %s",
                            (flag["id"],)).fetchone()
    assert ids[0] != ids[1], "both crews are credited"
    assert flag["identified_by"] == str(ids[0]) and flag["resolved_by"] == str(ids[1])
    assert move(fixer, flag, "verified").status_code == 403
    assert flag["id"] in [f["id"] for f in near(finder, lon, lat)], "the green pin still shows"
    r = move(boss, flag, "verified")
    assert (r.status_code, r.json()["code"]) == (409, "checklist_required")
    assert sign_reenergize(fixer, flag["id"], where=(lon, lat)).status_code == 201
    flag = move(boss, flag, "verified").json()
    assert flag["status"] == "verified" and flag["verified_by"] is not None
    assert flag["id"] not in [f["id"] for f in near(finder, lon, lat)]
    assert flag["id"] in [f["id"] for f in near(finder, lon, lat, include_closed="true")]
    assert move(boss, flag, "cancelled").status_code == 409, "nothing after verified"

    got = finder.client.get(f"/api/v1/hazard-flags/{flag['id']}", headers=finder.read).json()
    assert [(h["from"], h["to"]) for h in got["history"]] == [
        (None, "reported"), ("reported", "assigned"), ("assigned", "in_progress"),
        ("in_progress", "remediated"), ("remediated", "verified")]
    assert got["history"][2]["point"] is not None and got["history"][3]["note"] == "re-strung"
    actions = superuser.execute("SELECT action FROM app.audit_event WHERE subject = %s ORDER BY seq",
                                (flag["id"],)).fetchall()
    assert [a[0] for a in actions] == ["fault.reported", "fault.assigned", "fault.in_progress",
                                       "fault.remediated", "fault.verified"]


def test_the_resolver_cannot_verify_their_own_fix_and_a_reopen_clears_the_credit(client):
    boss, other = Caller(client, roles=("supervisor",)), Caller(client, roles=("supervisor",))
    flag = file(boss, *spot()).json()
    after_photo(boss, flag)
    flag = move(boss, flag, "remediated").json()
    assert move(boss, flag, "verified").status_code == 409
    flag = move(other, flag, "in_progress").json()
    assert flag["status"] == "in_progress" and flag["resolved_by"] is None


def test_versions_are_checked(client):
    c = Caller(client)
    flag = file(c, *spot()).json()
    r = c.client.post(f"/api/v1/hazard-flags/{flag['id']}/transitions", headers=c.read, json={"to": "in_progress"})
    assert r.status_code == 428
    assert move(c, flag, "in_progress").status_code == 200
    r = move(c, flag, "remediated", version=1)
    assert r.status_code == 412 and r.json()["flag"]["status"] == "in_progress", r.text


def test_a_worker_cancels_only_their_own_fresh_fault_and_marks_duplicates(client):
    finder, other = Caller(client), Caller(client)
    lon, lat = spot()
    first = file(finder, lon, lat).json()
    second = file(other, *offset(lon, lat, east_m=20), confirm_new=True).json()
    assert move(other, first, "cancelled").status_code == 403
    assert move(other, second, "duplicate").status_code == 422, "duplicate_of is required"
    assert move(other, second, "duplicate", duplicate_of=second["id"]).status_code == 409
    dup = move(other, second, "duplicate", duplicate_of=first["id"])
    assert dup.status_code == 200 and dup.json()["duplicate_of"] == first["id"]
    assert [f["id"] for f in near(finder, lon, lat)] == [first["id"]]
    assert move(finder, first, "cancelled").json()["status"] == "cancelled"


def test_an_auditor_only_reads(client):
    worker, auditor = Caller(client), Caller(client, roles=("auditor",))
    lon, lat = spot()
    flag = file(worker, lon, lat).json()
    assert [f["id"] for f in near(auditor, lon, lat)] == [flag["id"]]
    assert move(auditor, flag, "in_progress").status_code == 403


def test_a_retried_move_is_answered_once(client):
    c = Caller(client)
    flag = file(c, *spot()).json()
    headers = {**c.read, "If-Match": '"1"', "Idempotency-Key": "m-1"}
    url = f"/api/v1/hazard-flags/{flag['id']}/transitions"
    one = c.client.post(url, headers=headers, json={"to": "in_progress"})
    two = c.client.post(url, headers=headers, json={"to": "in_progress"})
    assert (one.status_code, two.status_code) == (200, 200) and two.json()["version"] == 2
    assert two.headers["Idempotent-Replayed"] == "true"


# ---- from a confirmed hazard Report ------------------------------------------------------------


def fast_path_fault(c: Caller, pg, store, superuser, fix: tuple[float, float]) -> tuple[str, dict]:
    """An urgent stub report whose fast-path fault was filed at [fix], the phone's position when it opened."""
    from fieldvoice_api.devices import lead_batch_id

    from .test_api import open_session
    from .test_crewalerts import run_fast_path
    from .test_reports import result

    device = c.enrol()
    sid, body, r = open_session(c, device, urgent=True)
    assert r.status_code == 201, r.text
    line = json.dumps({"t_mono_ns": body["start"]["mono_ns"] - 2 * 10**9, "boot": body["boot"], "lon": fix[0],
                       "lat": fix[1], "acc_m": 6, "provider": "gps", "tier": "raw"}).encode() + b"\n"
    r = c.client.put(f"/api/v1/devices/{device}/trail/{lead_batch_id(sid)}", content=line,
                     headers={**c.upload, "Repr-Digest": digest(line), "Content-Type": "application/x-ndjson"})
    assert r.status_code == 201, r.text
    org = superuser.execute("SELECT org_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0]
    run_fast_path(pg, store, org, sid, late=True)
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))
    r = result(c, sid, "hazard-urgent")
    assert r.status_code == 200, r.text
    return sid, r.json()["reports"][0]


def test_confirming_an_urgent_report_classifies_its_fast_path_fault_and_moves_it_to_the_pin(
        stub_client, pg, store, superuser):
    worker = Caller(stub_client)
    pin = (-83.01734, 39.98861)        # the hazard-urgent fixture's pin
    spoke = offset(*pin, east_m=-300)  # the truck, 300 m short of it, when the worker started speaking
    _, report = fast_path_fault(worker, pg, store, superuser, spoke)
    q = ("SELECT id, hazard_type, severity, status, ST_Distance(geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography) "
         "FROM app.hazard_flag WHERE report_id = %s")
    (fid, kind, sev, status, off), = superuser.execute(q, (*pin, report["id"])).fetchall()
    assert (kind, sev, status) == ("unclassified_hazard", "high", "reported") and 290 < off < 310

    r = confirm(worker, report["id"], report["version"])
    assert r.status_code == 200, r.text
    rows = superuser.execute(q, (*pin, report["id"])).fetchall()
    assert len(rows) == 1 and rows[0][:4] == (fid, "wire_down", "critical", "reported") and rows[0][4] < 0.5
    note, = superuser.execute("SELECT note FROM app.hazard_flag_revision WHERE flag_id = %s ORDER BY version DESC "
                              "LIMIT 1", (fid,)).fetchone()
    assert "moved 300 m" in note
    assert fid in [f["id"] for f in near(worker, *pin, radius_m=50)]


def test_a_fast_path_fault_dispatch_already_acted_on_is_classified_but_not_moved(stub_client, pg, store, superuser):
    worker = Caller(stub_client)
    pin = (-83.01734, 39.98861)
    _, report = fast_path_fault(worker, pg, store, superuser, offset(*pin, east_m=-300))
    superuser.execute("UPDATE app.hazard_flag SET status = 'assigned' WHERE report_id = %s", (report["id"],))
    assert confirm(worker, report["id"], report["version"]).status_code == 200
    kind, off = superuser.execute(
        "SELECT hazard_type, ST_Distance(geom, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography) FROM app.hazard_flag "
        "WHERE report_id = %s", (*pin, report["id"])).fetchone()
    assert kind == "wire_down" and 290 < off < 310


def test_a_confirmed_hazard_report_becomes_a_fault_once(stub_client, superuser):
    worker = Caller(stub_client)
    _, report = stub_report(worker, "hazard-pin")
    r = confirm(worker, report["id"], report["version"])
    assert r.status_code == 200, r.text
    rows = superuser.execute("SELECT id, hazard_type, severity, status, identified_by FROM app.hazard_flag "
                             "WHERE report_id = %s", (report["id"],)).fetchall()
    assert len(rows) == 1 and rows[0][1:4] == ("vegetation_contact", "high", "reported")
    lon, lat = report["location"]["point"]["coordinates"]
    assert rows[0][0] in [f["id"] for f in near(worker, lon, lat, radius_m=50)]
    # Confirming again changes nothing and files nothing.
    assert confirm(worker, report["id"], r.json()["version"]).status_code == 200
    assert superuser.execute("SELECT count(*) FROM app.hazard_flag WHERE report_id = %s",
                             (report["id"],)).fetchone()[0] == 1
