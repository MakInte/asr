"""Where each scouter stands (Rscribe plan T7.11; scouterstate.py, migration 0040).

The phone reports with `PUT /devices/{id}/state`; the server moves scouters itself when a transcript waits for
their check (org-p's pipeline, as test_verification), when the check comes or times out, and when their crew's
work order moves (org-w's crews, as test_operations). D1: with `live_positions` off, a phone's fix is never
stored. History is one row per change and goes with the trail under retention (test_retention). All synthetic."""

from __future__ import annotations

import uuid
from datetime import UTC, datetime, timedelta

import psycopg
import pytest

from fieldvoice_api import admin
from fieldvoice_api.pipeline import jobs
from fieldvoice_api.pipeline.stt import ScriptedEngine
from fieldvoice_api.scouterstate import scouter_settle, scouter_state_event

from .conftest import ORG_CLAIMS, Caller, set_tenant
from .test_operations import fault, org_w, people, setup_  # noqa: F401  (fixtures)
from .test_pipeline import audio, finished_session, org_p, pclient, run_pipeline  # noqa: F401  (fixtures)
from .test_verification import HEARD, device_of, run, submit, time_out, user_id

PHONE_FIX = {"lat": 41.8, "lon": -87.6, "acc_m": 8.0}


@pytest.fixture(scope="module")
def org_s(pg):
    """An org of its own, new each run, so `live_positions` starts off whatever ran before."""
    slug = f"org-s-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["S"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org S", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    yield {"id": org, "slug": slug}
    del ORG_CLAIMS["S"]


class Clock:
    """Increasing `at`s, a second apart, from a little in the past."""

    def __init__(self) -> None:
        self.t = datetime.now(UTC) - timedelta(minutes=2)

    def __call__(self) -> str:
        self.t += timedelta(seconds=1)
        return self.t.isoformat()


def put(c: Caller, device: str, state: str, at: str, **kw):
    return c.client.put(f"/api/v1/devices/{device}/state", headers=c.read, json={"state": state, "at": at, **kw})


def uid_of(superuser, device: str) -> str:
    return str(superuser.execute("SELECT user_id FROM app.device WHERE id = %s", (device,)).fetchone()[0])


def row(superuser, uid: str) -> dict:
    cur = superuser.cursor(row_factory=psycopg.rows.dict_row)
    return cur.execute("SELECT *, position IS NULL AS no_position FROM app.scouter_state WHERE user_id = %s",
                       (uid,)).fetchone()


def history(superuser, uid: str) -> list[tuple]:
    return superuser.execute("SELECT prev_state, state, source, reason, position IS NULL FROM app.scouter_state_event "
                             "WHERE user_id = %s ORDER BY id", (uid,)).fetchall()


def announced(superuser, org) -> int:
    return superuser.execute("SELECT count(*) FROM app.event WHERE org_id = %s AND type = 'scouter_state' "
                             "AND audience = 'dashboard'", (org,)).fetchone()[0]


def trailing(superuser, uid: str) -> int:
    return superuser.execute("SELECT count(*) FROM jobs.procrastinate_jobs WHERE task_name = 'fv:scouter_state_event' "
                             "AND status = 'todo' AND args->>'user_id' = %s", (uid,)).fetchone()[0]


# ---- the phone ---------------------------------------------------------------------------------


def test_a_phone_reports_its_scouters_state_and_only_changes_are_history(client, org_s, superuser):
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    first = put(c, device, "available", at(), battery=81, shift_id="shift-1")
    assert first.status_code == 200, first.text
    body = first.json()
    assert (body["state"], body["applied"], body["battery"], body["position_source"]) == ("available", True, 81, "none")
    assert body["since"] and body["position"] is None
    assert put(c, device, "available", at(), battery=80).json()["battery"] == 80   # a heartbeat
    r = put(c, device, "reporting", at(), session_id="01" + "A" * 24)
    assert (r.json()["state"], r.json()["session_id"]) == ("reporting", "01" + "A" * 24)
    assert history(superuser, uid) == [(None, "available", "device", None, True),
                                       ("available", "reporting", "device", None, True)]
    stored = row(superuser, uid)
    assert (stored["shift_id"], stored["battery"], str(stored["device_id"])) == ("shift-1", 80, device)
    assert stored["heartbeat_at"] is not None
    off = put(c, device, "off_shift", at(), reason="end of shift")
    assert (off.json()["state"], off.json()["session_id"]) == ("off_shift", None)   # off shift holds no session


def test_reports_are_idempotent_by_at_and_refuse_the_future(client, org_s, superuser):
    c = Caller(client, org="S")
    device = c.enrol()
    at = Clock()
    t1 = at()
    assert put(c, device, "available", t1).json()["applied"] is True
    again = put(c, device, "available", t1)
    assert again.status_code == 200 and again.json()["applied"] is False
    older = put(c, device, "off_shift", (datetime.fromisoformat(t1) - timedelta(seconds=30)).isoformat())
    assert older.status_code == 200 and (older.json()["applied"], older.json()["state"]) == (False, "available")
    ahead = put(c, device, "available", (datetime.now(UTC) + timedelta(minutes=10)).isoformat())
    assert (ahead.status_code, ahead.json()["code"]) == (422, "at_in_future")
    assert put(c, device, "napping", at()).status_code in (400, 422)
    assert put(c, device, "available", at(), position={"lat": 91, "lon": 0}).status_code in (400, 422)
    assert put(c, device, "available", at(), work_order_id="wo_nope").status_code in (400, 422)
    assert history(superuser, uid_of(superuser, device)) == [(None, "available", "device", None, True)]


def test_only_the_devices_owner_reports_for_it(client, org_s):
    owner, other = Caller(client, org="S"), Caller(client, org="S")
    device = owner.enrol()
    other.enrol()
    assert put(other, device, "available", Clock()()).status_code == 404
    assert put(owner, str(uuid.uuid4()), "available", Clock()()).status_code == 404
    assert put(owner, "not-a-device", "available", Clock()()).status_code == 404


def test_reports_are_rate_limited(client, org_s):
    c = Caller(client, org="S")
    device = c.enrol()
    at = Clock()
    for _ in range(30):
        assert put(c, device, "available", at()).status_code == 200
    r = put(c, device, "available", at())
    assert (r.status_code, r.json()["code"]) == (429, "rate_limited")
    assert 1 <= int(r.headers["Retry-After"]) <= 60


def test_d1_off_never_stores_a_phones_position_and_on_stores_it(client, org_s, superuser, pg):
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at = uid_of(superuser, device), Clock()
    r = put(c, device, "available", at(), position=PHONE_FIX)
    assert (r.json()["position_source"], r.json()["position"], r.json()["last_fix_at"]) == ("none", None, None)
    assert row(superuser, uid)["no_position"] is True
    set_tenant(org_s["slug"], pg["migrate"], {"live_positions": True})
    try:
        fix_at = datetime.now(UTC).isoformat()
        r = put(c, device, "unavailable", at(), position={**PHONE_FIX, "fix_at": fix_at})
        assert r.json()["position_source"] == "live" and r.json()["position"] == {"lat": 41.8, "lon": -87.6}
        assert datetime.fromisoformat(r.json()["last_fix_at"]) == datetime.fromisoformat(fix_at)
        assert row(superuser, uid)["no_position"] is False
        assert history(superuser, uid)[-1][4] is False   # the change's history row carries where it happened
    finally:
        set_tenant(org_s["slug"], pg["migrate"], {"live_positions": False})
    r = put(c, device, "available", at(), position=PHONE_FIX)
    assert (r.json()["position_source"], r.json()["position"]) == ("none", None)   # turned off: the live fix goes
    assert row(superuser, uid)["no_position"] is True
    assert superuser.execute("SELECT count(*) FROM app.scouter_state_event WHERE user_id = %s AND position IS NOT NULL",
                             (uid,)).fetchone()[0] == 1   # only the one made while it was on


def test_the_dashboard_hears_at_most_one_event_per_window_and_the_last_change_is_never_lost(
        client, org_s, superuser, pg, store):
    c = Caller(client, org="S")
    device = c.enrol()
    uid, at, org = uid_of(superuser, device), Clock(), org_s["id"]
    before = announced(superuser, org)
    put(c, device, "available", at())
    assert announced(superuser, org) == before + 1 and trailing(superuser, uid) == 0
    put(c, device, "reporting", at())
    put(c, device, "available", at())   # two more changes inside the window: one trailing event between them
    assert announced(superuser, org) == before + 1 and trailing(superuser, uid) == 1
    put(c, device, "available", at())   # a heartbeat is not a change
    assert trailing(superuser, uid) == 1 and len(history(superuser, uid)) == 3
    (late,) = superuser.execute("SELECT scheduled_at - now() FROM jobs.procrastinate_jobs WHERE task_name = "
                                "'fv:scouter_state_event' AND status = 'todo' AND args->>'user_id' = %s",
                                (uid,)).fetchone()
    assert 0 < late.total_seconds() <= 10
    run(pg, store, lambda: scouter_state_event(org_id=str(org), user_id=uid))   # as the worker would, when due
    assert announced(superuser, org) == before + 2


def test_rls_a_field_worker_sees_only_their_own_state(client, org_s, superuser, pg):
    a, b = Caller(client, org="S"), Caller(client, org="S")
    da, db_ = a.enrol(), b.enrol()
    put(a, da, "available", Clock()())
    put(b, db_, "available", Clock()())
    ua, ub = uid_of(superuser, da), uid_of(superuser, db_)

    def seen(user: str, roles: str) -> set[str]:
        with psycopg.connect(pg["app"]) as conn:
            conn.execute("SELECT set_config('app.org_id', %s, true), set_config('app.user_id', %s, true), "
                         "set_config('app.roles', %s, true)", (str(org_s["id"]), user, roles))
            states = {str(u) for (u,) in conn.execute("SELECT user_id FROM app.scouter_state")}
            events = {str(u) for (u,) in conn.execute("SELECT user_id FROM app.scouter_state_event")}
            assert states == events
            return states

    assert seen(ua, "field_worker") == {ua}
    for boss in ("supervisor", "dispatcher", "field_worker,supervisor"):
        assert {ua, ub} <= seen(ua, boss)
    with psycopg.connect(pg["app"]) as conn:   # history is append-only, even for a supervisor
        conn.execute("SELECT set_config('app.org_id', %s, true), set_config('app.roles', 'supervisor', true)",
                     (str(org_s["id"]),))
        with pytest.raises(psycopg.errors.InsufficientPrivilege):
            conn.execute("UPDATE app.scouter_state_event SET state = 'off_shift' WHERE user_id = %s", (ua,))
    with psycopg.connect(pg["app"]) as conn:   # another org sees nothing
        conn.execute("SELECT set_config('app.org_id', %s, true)", (str(uuid.uuid4()),))
        assert conn.execute("SELECT count(*) FROM app.scouter_state").fetchone()[0] == 0


# ---- the server: a transcript waiting for its check (org-p) -------------------------------------


def transcribe(pg, store, org, sid):
    run(pg, store, lambda: jobs.transcribe(org_id=str(org), session_id=sid), engine=ScriptedEngine(HEARD))


def test_a_waiting_transcript_makes_an_available_scouter_verifying_until_the_check(
        pclient, pg, store, org_p, superuser):  # noqa: F811
    c, at = Caller(pclient, org="P"), Clock()
    first, second = finished_session(c, audio()), finished_session(c, audio())
    device = device_of(superuser, second)
    uid = str(user_id(superuser, first))
    assert put(c, device, "available", at()).json()["state"] == "available"
    transcribe(pg, store, org_p, first)
    s = row(superuser, uid)
    assert (s["state"], s["source"], s["reason"], s["session_id"]) == ("verifying", "server", "transcript_waiting", first)
    transcribe(pg, store, org_p, second)   # already verifying: stays on the first
    assert row(superuser, uid)["session_id"] == first
    r = put(c, device, "available", at())   # the phone's `available` is refined: a check still waits
    assert (r.json()["state"], r.json()["session_id"]) == ("verifying", first)
    assert submit(c, first, HEARD).status_code == 202
    s = row(superuser, uid)   # the next waiting one
    assert (s["state"], s["session_id"], s["reason"]) == ("verifying", second, "transcript_waiting")
    superuser.execute("UPDATE app.session_verification SET due_at = now() - interval '1 minute' WHERE session_id = %s",
                      (second,))
    time_out(pg, store, org_p, second)
    s = row(superuser, uid)
    assert (s["state"], s["session_id"], s["reason"], s["source"]) == ("available", None, "verify_timed_out", "server")
    assert [h[1] for h in history(superuser, uid)] == ["available", "verifying", "available"]   # states, not sessions


def test_a_scouter_giving_a_report_is_not_pulled_into_verifying(pclient, pg, store, org_p, superuser):  # noqa: F811
    c, at = Caller(pclient, org="P"), Clock()
    sid = finished_session(c, audio())
    device, uid = device_of(superuser, sid), str(user_id(superuser, sid))
    put(c, device, "reporting", at())
    transcribe(pg, store, org_p, sid)
    assert row(superuser, uid)["state"] == "reporting"   # busy: the server leaves them be
    assert put(c, device, "available", at()).json()["state"] == "verifying"   # done: the check waits
    assert submit(c, sid, HEARD).status_code == 202
    assert row(superuser, uid)["state"] == "available"


def test_a_scouter_who_never_reported_has_no_row_made_for_them(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    transcribe(pg, store, org_p, sid)
    assert row(superuser, str(user_id(superuser, sid))) is None


def test_with_d1_off_a_scouter_is_placed_at_their_latest_report(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("pole p one zero zero one is leaning"))
    lon, lat, made = superuser.execute(
        "SELECT ST_X(geom::geometry), ST_Y(geom::geometry), created_at FROM app.report WHERE session_id = %s "
        "AND geom IS NOT NULL ORDER BY created_at DESC LIMIT 1", (sid,)).fetchone()
    r = put(c, device_of(superuser, sid), "available", Clock()(), position=PHONE_FIX)
    assert r.json()["position_source"] == "last_report"
    assert r.json()["position"] == {"lat": pytest.approx(lat), "lon": pytest.approx(lon)}
    assert datetime.fromisoformat(r.json()["last_fix_at"]) == made
    assert r.json()["position"] != {"lat": PHONE_FIX["lat"], "lon": PHONE_FIX["lon"]}


# ---- the server: work orders (org-w) ------------------------------------------------------------


def test_a_crews_work_order_puts_its_scouter_on_the_job_and_back(client, people, setup_, superuser, pg, store,
                                                               org_w):  # noqa: F811
    sup, a1, a2 = people["sup"], people["a1"], people["a2"]
    d1, d2, at = a1.enrol(), a2.enrol(), Clock()
    u1, u2 = people["ids"]["a1"], people["ids"]["a2"]
    wo = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [fault(a1, -88.04)], "crew_id": setup_["crew_a"]}).json()
    path = f"/api/v1/work-orders/{wo['id']}"
    put(a1, d1, "available", at())
    put(a2, d2, "en_route", at(), work_order_id=wo["id"])   # en route comes from the phone
    r = client.patch(path, headers={**a1.read, "If-Match": '"1"'}, json={"status": "in_progress"})
    assert r.status_code == 200, r.text
    s = row(superuser, u1)
    assert (s["state"], s["work_order_id"], s["source"], s["reason"]) == (
        "on_job", wo["id"], "server", "work_order_in_progress")
    assert row(superuser, u2)["state"] == "en_route"   # only the one who started it
    r = put(a1, d1, "available", at())   # the server holds on_job against a phone's `available`
    assert (r.json()["state"], r.json()["work_order_id"]) == ("on_job", wo["id"])
    r = client.patch(path, headers={**a1.read, "If-Match": '"2"'}, json={"status": "complete"})
    assert r.status_code == 200, r.text
    s = row(superuser, u1)
    assert (s["state"], s["work_order_id"], s["reason"]) == ("available", None, "work_order_complete")
    # a crew mate's row is not the caller's to see: a job settles it
    (args,) = superuser.execute("SELECT args FROM jobs.procrastinate_jobs WHERE task_name = 'fv:scouter_settle' "
                                "AND status = 'todo' AND args->>'work_order_id' = %s", (wo["id"],)).fetchone()
    assert args["user_ids"] == [u2]
    assert row(superuser, u2)["state"] == "en_route"
    run(pg, store, lambda: scouter_settle(**args))
    s = row(superuser, u2)
    assert (s["state"], s["reason"], s["work_order_id"]) == ("available", "work_order_complete", None)


def test_another_work_order_closing_leaves_a_scouter_on_theirs(client, people, setup_, superuser, pg,
                                                                store):  # noqa: F811
    sup, b1 = people["sup"], people["b1"]
    d, at, u = b1.enrol(), Clock(), people["ids"]["b1"]
    mine = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [fault(b1, -88.05)], "crew_id": setup_["crew_b"]}).json()
    other = client.post("/api/v1/work-orders", headers=sup.read, json={
        "flag_ids": [fault(b1, -88.06)], "crew_id": setup_["crew_b"]}).json()
    put(b1, d, "available", at())
    assert client.patch(f"/api/v1/work-orders/{mine['id']}", headers={**b1.read, "If-Match": '"1"'},
                        json={"status": "in_progress"}).status_code == 200
    r = client.patch(f"/api/v1/work-orders/{other['id']}", headers={**sup.read, "If-Match": '"1"'},
                     json={"status": "cancelled"})
    assert r.status_code == 200, r.text
    s = row(superuser, u)
    assert (s["state"], s["work_order_id"]) == ("on_job", mine["id"])
    r = client.patch(f"/api/v1/work-orders/{mine['id']}", headers={**sup.read, "If-Match": '"2"'},
                     json={"status": "cancelled"})
    assert r.status_code == 200, r.text
    (args,) = superuser.execute("SELECT args FROM jobs.procrastinate_jobs WHERE task_name = 'fv:scouter_settle' "
                                "AND status = 'todo' AND args->>'work_order_id' = %s", (mine["id"],)).fetchone()
    assert args["user_ids"] == [u] and args["reason"] == "work_order_cancelled"
    run(pg, store, lambda: scouter_settle(**args))
    assert row(superuser, u)["state"] == "available"
