"""The roster and its statistics (Rscribe plan T7.13; roster.py): golden files for the arithmetic, then the
endpoints on an org of their own (org-s, as test_scouterstate). All synthetic.

Regenerate a golden file after a deliberate change with FV_UPDATE_GOLDEN=1, and check the diff by hand.
"""

from __future__ import annotations

import json
import os
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

from fieldvoice_api.roster import compute_stats

from .conftest import Caller, set_tenant
from .test_reports import conforms
from .test_scouterstate import PHONE_FIX, Clock, org_s, put, uid_of  # noqa: F401  (fixture)

GOLDEN = Path(__file__).parent / "fixtures" / "roster"
TIMES = {"at", "created_at", "submitted_at", "from", "to"}


def _when(v: str) -> datetime:
    return datetime.fromisoformat(v.replace("Z", "+00:00"))


def _load(name: str) -> dict:
    raw = json.loads((GOLDEN / f"{name}_input.json").read_text())
    rows = lambda xs: [{k: _when(v) if k in TIMES else v for k, v in x.items()} for x in xs]  # noqa: E731
    window = {k: _when(v) if k in TIMES else v for k, v in raw["window"].items()}
    return compute_stats(window, raw["users"], rows(raw["events"]), rows(raw["reports"]), rows(raw["checks"]),
                         raw["found"], raw["resolved"], raw["messages"])


@pytest.mark.parametrize("name", ["shifts", "empty"])
def test_stats_match_the_golden_files(name):
    got = _load(name)
    conforms(json.loads(json.dumps(got)), "RosterStats")
    path = GOLDEN / f"{name}_expected.json"
    if os.environ.get("FV_UPDATE_GOLDEN"):
        path.write_text(json.dumps(got, indent=1, sort_keys=True) + "\n")
    assert got == json.loads(path.read_text())


def test_the_shift_golden_numbers_are_the_hand_worked_ones():
    s = _load("shifts")
    ana, ben, cy = s["scouters"]
    assert [x["display_name"] for x in s["scouters"]] == ["Ana", "Ben", "Cy"]
    # Ana: off shift as the window opens (her last change was the night before), two shifts in it.
    assert ana["time_in_state_s"] == {"off_shift": 3600, "available": 36600, "reporting": 600, "verifying": 600,
                                      "en_route": 0, "on_job": 0, "unavailable": 1800}
    assert ana["on_shift_s"] == 39600 and ana["reports"] == 4
    assert ana["reports_per_on_shift_hour"] == 0.27          # 3 on shift / 11 h: the 16:45 one was off shift
    assert ana["shifts"] == 2
    assert ana["first_report_in_shift"] == {"count": 1, "median_s": 2100, "p90_s": 2100,
                                            "shifts_without_report": 1}
    assert ana["verify_turnaround"] == {"count": 2, "median_s": 120, "p90_s": 720, "timed_out": 0}
    assert (ana["faults_found"], ana["faults_resolved"]) == (2, 0)
    assert ana["messages"] == {"received": 3, "acknowledged": 2, "acknowledged_share": 0.67}
    # Ben: already on shift as the window opens, so no shift start is counted for him.
    assert ben["time_in_state_s"]["available"] == 21600 and ben["time_in_state_s"]["on_job"] == 12600
    assert (ben["on_shift_s"], ben["shifts"], ben["reports_per_on_shift_hour"]) == (36000, 0, 0.1)
    assert ben["verify_turnaround"] == {"count": 0, "median_s": None, "p90_s": None, "timed_out": 1}
    # Cy: no phone reports, no history: all zeros, no rate.
    assert cy["on_shift_s"] == 0 and cy["reports_per_on_shift_hour"] is None
    assert cy["messages"] == {"received": 0, "acknowledged": 0, "acknowledged_share": None}
    t = s["totals"]
    assert (t["scouters"], t["on_shift_s"], t["reports"], t["shifts"]) == (3, 75600, 5, 2)
    assert t["reports_per_on_shift_hour"] == 0.19            # 4 on shift / 21 h
    assert t["verify_turnaround"] == {"count": 2, "median_s": 120, "p90_s": 720, "timed_out": 1}
    assert (t["faults_found"], t["faults_resolved"]) == (3, 1)
    # Totals count the scouters listed only (the fifth message went to someone outside the window's list).
    assert t["messages"] == {"received": 4, "acknowledged": 2, "acknowledged_share": 0.5}
    assert ben["messages"] == {"received": 1, "acknowledged": 0, "acknowledged_share": 0.0}


def test_an_empty_window_has_no_rates():
    s = _load("empty")
    assert s["scouters"] == [] and s["totals"]["reports_per_on_shift_hour"] is None
    assert s["totals"]["first_report_in_shift"]["median_s"] is None


# ---- the endpoints -------------------------------------------------------------------------------


def roster(c: Caller, **params):
    return c.client.get("/api/v1/roster", headers=c.read, params=params)


def stats(c: Caller, **params):
    return c.client.get("/api/v1/roster/stats", headers=c.read, params=params)


def test_only_dispatch_roles_read_the_roster(client, org_s):
    worker = Caller(client, org="S")
    assert roster(worker).status_code == 403 and stats(worker).status_code == 403
    assert roster(Caller(client, org="S", roles=("auditor",))).status_code == 403
    for role in ("dispatcher", "supervisor", "admin"):
        r = roster(Caller(client, org="S", roles=(role,)))
        assert r.status_code == 200, (role, r.text)
        conforms(r.json(), "Roster")


def test_the_roster_shows_state_battery_phone_and_staleness(client, org_s, superuser):
    disp = Caller(client, org="S", roles=("dispatcher",))
    c, quiet = Caller(client, org="S"), Caller(client, org="S")
    device = c.enrol()
    assert client.get("/api/v1/config", headers=quiet.read).status_code == 200   # a scouter, never reported
    uid, at = uid_of(superuser, device), Clock()
    assert put(c, device, "available", at(), battery=64).status_code == 200
    body = roster(disp).json()
    conforms(body, "Roster")
    me = next(s for s in body["scouters"] if s["user_id"] == uid)
    assert (me["state"], me["battery"], me["device_id"], me["stale"], me["source"]) == (
        "available", 64, device, False, "device")
    assert me["since"] and me["heartbeat_at"] and me["crews"] == [] and me["position_source"] == "none"
    other = next(s for s in body["scouters"] if s["display_name"] == quiet.sub)
    assert (other["state"], other["since"], other["stale"], other["device_id"]) == ("off_shift", None, False, None)
    assert body["summary"]["by_state"]["available"] >= 1 and body["live_positions"] is False
    # Not on the roster with off_shift=false; a scouter on shift with no word for 5 minutes is stale.
    assert quiet.sub not in {s["display_name"] for s in roster(disp, off_shift="false").json()["scouters"]}
    superuser.execute("UPDATE app.scouter_state SET heartbeat_at = now() - interval '6 minutes' WHERE user_id = %s",
                      (uid,))
    again = roster(disp).json()
    assert next(s for s in again["scouters"] if s["user_id"] == uid)["stale"] is True
    assert again["summary"]["stale"] >= 1


def test_the_roster_hides_a_live_fix_once_live_positions_is_off(client, org_s, pg, superuser):
    disp = Caller(client, org="S", roles=("dispatcher",))
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    set_tenant(org_s["slug"], pg["migrate"], {"live_positions": True})
    try:
        assert put(c, device, "available", at(), position=PHONE_FIX).json()["position_source"] == "live"
        me = next(s for s in roster(disp).json()["scouters"] if s["user_id"] == uid)
        assert me["position_source"] == "live" and me["position"] == {"lat": 41.8, "lon": -87.6}
    finally:
        set_tenant(org_s["slug"], pg["migrate"], {"live_positions": False})
    # The stored fix is still there until the phone's next report, but the roster no longer shows it.
    assert superuser.execute("SELECT position_source FROM app.scouter_state WHERE user_id = %s",
                             (uid,)).fetchone()[0] == "live"
    body = roster(disp).json()
    me = next(s for s in body["scouters"] if s["user_id"] == uid)
    assert (me["position_source"], me["position"], me["last_fix_at"]) == ("none", None, None)
    assert body["live_positions"] is False


def test_the_roster_filters_by_crew(client, org_s, superuser):
    boss = Caller(client, org="S", roles=("supervisor",))
    c, other = Caller(client, org="S"), Caller(client, org="S")
    device = c.enrol()
    assert client.get("/api/v1/config", headers=other.read).status_code == 200
    uid = uid_of(superuser, device)
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": "Roster crew"}).json()
    assert client.put(f"/api/v1/crews/{crew['id']}/members/{uid}", headers=boss.read,
                      json={"lead": True}).status_code in (200, 201, 204)
    listed = roster(boss, crew_id=crew["id"]).json()["scouters"]
    assert [s["user_id"] for s in listed] == [uid]
    assert listed[0]["crews"] == [{"id": crew["id"], "name": "Roster crew", "lead": True}]
    assert roster(boss, crew_id="crw_nope").status_code in (400, 422)


def test_stats_follow_the_state_history(client, org_s, superuser):
    disp = Caller(client, org="S", roles=("dispatcher",))
    c = Caller(client, org="S")
    device = c.enrol()
    uid = uid_of(superuser, device)
    t0 = datetime.now(UTC) - timedelta(minutes=3)
    for i, state in enumerate(("available", "unavailable", "available")):
        r = put(c, device, state, (t0 + timedelta(seconds=60 * i)).isoformat())
        assert r.status_code == 200, r.text
    body = stats(disp, **{"from": (t0 - timedelta(minutes=1)).isoformat()}).json()
    conforms(body, "RosterStats")
    me = next(s for s in body["scouters"] if s["user_id"] == uid)
    assert me["shifts"] == 1 and me["time_in_state_s"]["unavailable"] == 60
    assert me["time_in_state_s"]["available"] >= 60 and me["on_shift_s"] >= 120
    assert me["reports"] == 0 and me["messages"] == {"received": 0, "acknowledged": 0, "acknowledged_share": None}


def test_stats_refuse_a_bad_window(client, org_s):
    disp = Caller(client, org="S", roles=("dispatcher",))
    now = datetime.now(UTC)
    later = (now + timedelta(hours=1)).isoformat()
    assert stats(disp, **{"from": later, "to": now.isoformat()}).json()["code"] == "bad_window"
    assert stats(disp, **{"from": (now - timedelta(days=100)).isoformat()}).json()["code"] == "window_too_long"
    assert stats(disp, **{"from": "2026-12-20T08:00:00"}).json()["code"] == "naive_datetime"
    assert stats(disp, storm="stm_" + "0" * 32).status_code == 404
    ok = stats(disp, **{"to": later})            # the window never runs past now
    # (the database's clock, a little apart from the test's)
    assert ok.status_code == 200 and _when(ok.json()["to"]) < datetime.now(UTC) + timedelta(minutes=1)
