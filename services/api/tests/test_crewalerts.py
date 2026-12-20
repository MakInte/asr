"""Crew alerts (plan 3.1) and the hazard fast path (plan 3.2), in their own org (org-g) so that only this
module's crews are near anything. Positions are synthetic."""

from __future__ import annotations

import asyncio
import random
import time
import uuid

import pytest

from fieldvoice_api import admin, fastpath, jobqueue
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.db import Database
from fieldvoice_api.main import create_app
from fieldvoice_api.pipeline.stt import ScriptedEngine

from .conftest import Caller, allow_shift_trail, digest, events_ndjson, jwks, make_settings, manifest, open_body, ulid
from .test_api import finalize, put_chunk, put_events
from .test_pipeline import audio, run_pipeline

# Each run in its own place (a reused database keeps earlier runs' crews): 0.5° of longitude apart is ~26 mi.
_LON = -110 + random.randrange(80) * 0.5
HERE = (_LON, 39.80)
HALF_MILE_N = (_LON, 39.8072)
TWENTY_MILES_N = (_LON, 40.09)


@pytest.fixture(scope="module")
def org_g(pg):
    org = admin.seed_org("org-g", "Org G", "kc-org-g", url=pg["migrate"])
    admin.require_dpop("org-g", False, url=pg["migrate"])
    allow_shift_trail("org-g", pg["migrate"])
    return uuid.UUID(org)


@pytest.fixture(scope="module")
def gclient(pg, store, pushes, org_g):
    from fastapi.testclient import TestClient

    app = create_app(make_settings(pg, pipeline=True), store=store, keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(app) as c:
        yield c


def at(c: Caller, where, age_s: float = 60, device: str | None = None) -> str:
    """The caller's device, with a trail fix at `where`, `age_s` seconds old."""
    device = device or c.enrol()
    ms = int((time.time() - age_s) * 1000)
    body = (f'{{"t_mono_ns":{time.monotonic_ns()},"boot":7,"lat":{where[1]},"lon":{where[0]},"acc_m":6,'
            f'"fix_utc_ms":{ms},"provider":"gps","tier":"raw"}}\n').encode()
    r = c.client.put(f"/api/v1/devices/{device}/trail/{ulid()}", content=body,
                     headers={**c.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"})
    assert r.status_code == 201, r.text
    return device


def point(where) -> dict:
    return {"type": "Point", "coordinates": list(where)}


def device_events(superuser, org, since: int) -> list[tuple]:
    return superuser.execute("SELECT audience, type, device_id::text, high FROM app.event WHERE org_id = %s AND seq > %s "
                             "ORDER BY seq", (org, since)).fetchall()


def head(superuser, org) -> int:
    return superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event WHERE org_id = %s", (org,)).fetchone()[0]


@pytest.fixture(scope="module")
def crews(gclient):
    """Three crews: one half a mile away, one twenty miles away, one near but last seen three hours ago."""
    near, far, stale = Caller(gclient, org="G"), Caller(gclient, org="G"), Caller(gclient, org="G")
    return {"near": (near, at(near, HALF_MILE_N)), "far": (far, at(far, TWENTY_MILES_N)),
            "stale": (stale, at(stale, HALF_MILE_N, age_s=3 * 3600))}


def test_an_alert_reaches_the_crews_near_it_and_no_one_else(gclient, org_g, crews, superuser):
    reporter = Caller(gclient, org="G")
    since = head(superuser, org_g)
    r = gclient.post("/api/v1/crew-alerts", headers={**reporter.read, "Idempotency-Key": "k1"},
                     json={"alert_type": "roadblock", "point": point(HERE), "note": "tree across Main"})
    assert r.status_code == 201, r.text
    a = r.json()
    assert (a["status"], a["alert_type"], a["notified"], a["created_by"]) == ("active", "roadblock", 1, a["created_by"])
    hours = (time.mktime(time.strptime(a["expires_at"][:19], "%Y-%m-%dT%H:%M:%S"))
             - time.mktime(time.strptime(a["created_at"][:19], "%Y-%m-%dT%H:%M:%S"))) / 3600
    assert round(hours) == 12   # roadblock_expiry_h
    ev = device_events(superuser, org_g, since)
    assert ("device", "crew_alert", crews["near"][1], True) in ev and ("dashboard", "crew_alert", None, False) in ev
    assert not any(d in (crews["far"][1], crews["stale"][1]) for _, _, d, _ in ev)

    again = gclient.post("/api/v1/crew-alerts", headers={**reporter.read, "Idempotency-Key": "k1"},
                         json={"alert_type": "roadblock", "point": point(HERE)})
    assert again.status_code == 200 and again.json()["id"] == a["id"] and again.headers["Idempotent-Replayed"] == "true"

    near, far = crews["near"][0], crews["far"][0]
    mine = gclient.get("/api/v1/crew-alerts", headers=near.read, params={"lon": HALF_MILE_N[0], "lat": HALF_MILE_N[1]})
    assert [x["id"] for x in mine.json()["alerts"]] == [a["id"]] and mine.json()["alerts"][0]["distance_m"] > 700
    there = gclient.get("/api/v1/crew-alerts", headers=far.read, params={"lon": TWENTY_MILES_N[0], "lat": TWENTY_MILES_N[1]})
    assert there.json()["alerts"] == []
    assert a["id"] in [x["id"] for x in gclient.get("/api/v1/crew-alerts", headers=far.read).json()["alerts"]]

    flood = gclient.post("/api/v1/crew-alerts", headers=reporter.read,
                         json={"alert_type": "flooding", "point": point(TWENTY_MILES_N)}).json()
    assert flood["notified"] == 1   # the far crew, this time
    kinds = {t: [x["alert_type"] for x in gclient.get("/api/v1/crew-alerts", headers=far.read,
                                                       params={"alert_type": t}).json()["alerts"]]
             for t in ("roadblock", "flooding")}
    assert set(kinds["roadblock"]) == {"roadblock"} and set(kinds["flooding"]) == {"flooding"}
    assert gclient.get("/api/v1/crew-alerts", headers=far.read, params={"alert_type": "fire"}).status_code == 400
    assert gclient.post("/api/v1/crew-alerts", headers=Caller(gclient, org="G", roles=("auditor",)).read,
                        json={"alert_type": "flooding", "point": point(HERE)}).status_code == 403


def test_any_crew_clears_an_alert_once_and_is_credited(gclient, org_g, crews):
    reporter, clearer = Caller(gclient, org="G"), crews["near"][0]
    a = gclient.post("/api/v1/crew-alerts", headers=reporter.read,
                     json={"alert_type": "flooding", "point": point(HERE)}).json()
    r = gclient.post(f"/api/v1/crew-alerts/{a['id']}/clearance", headers={**clearer.read, "If-Match": '"1"'},
                     json={"note": "water's down"})
    assert r.status_code == 200, r.text
    assert (r.json()["status"], r.json()["version"]) == ("cleared", 2) and r.json()["cleared_by"]
    second = gclient.post(f"/api/v1/crew-alerts/{a['id']}/clearance", headers=reporter.read, json={})
    assert (second.status_code, second.json()["code"]) == (409, "already_cleared")
    active = [x["id"] for x in gclient.get("/api/v1/crew-alerts", headers=reporter.read).json()["alerts"]]
    assert a["id"] not in active
    credits = {c["user_id"]: c for c in gclient.get("/api/v1/crew-alerts/credits", headers=clearer.read).json()["credits"]}
    me = next(c for c in credits.values() if c["me"])
    assert me["cleared"] >= 1 and credits[a["created_by"]]["reported"] >= 1


def test_alerts_expire(gclient, org_g, superuser):
    c = Caller(gclient, org="G")
    a = gclient.post("/api/v1/crew-alerts", headers=c.read, json={"alert_type": "roadblock", "point": point(HERE)}).json()
    superuser.execute("UPDATE app.crew_alert SET created_at = now() - interval '13 hours', "
                      "expires_at = now() - interval '1 hour' WHERE id = %s", (a["id"],))
    assert a["id"] not in [x["id"] for x in gclient.get("/api/v1/crew-alerts", headers=c.read).json()["alerts"]]
    every = gclient.get("/api/v1/crew-alerts", headers=c.read, params={"include_inactive": True}).json()["alerts"]
    assert next(x for x in every if x["id"] == a["id"])["status"] == "expired"
    r = gclient.post(f"/api/v1/crew-alerts/{a['id']}/clearance", headers=c.read, json={})
    assert (r.status_code, r.json()["code"]) == (409, "expired")
    assert gclient.get(f"/api/v1/crew-alerts/{a['id']}", headers=c.read).json()["status"] == "expired"


# ---- hazard fast path (plan 3.2) ----------------------------------------------------------------------------


def run_fast_path(pg, store, org, sid, throttled=False, late=False):
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store))
        try:
            await fastpath.hazard_fast_path(org_id=str(org), session_id=sid, throttled=throttled, late=late)
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())


def test_an_urgent_report_is_on_the_map_and_alerts_crews_before_transcription(gclient, pg, store, org_g, crews,
                                                                               superuser):
    worker = Caller(gclient, org="G")
    device = worker.enrol()
    sid = ulid()
    opened = open_body(sid, device, urgent=True, user_id=worker.sub)
    # The phone's fix just before the hint: the placeholder takes the last one from the same boot.
    t = opened["start"]["mono_ns"] - 10**9
    body = (f'{{"t_mono_ns":{t},"boot":{opened["boot"]},"lat":{HERE[1]},"lon":{HERE[0]},"acc_m":8,'
            f'"fix_utc_ms":{int(time.time() * 1000)},"provider":"gps","tier":"raw"}}\n').encode()
    assert gclient.put(f"/api/v1/devices/{device}/trail/{ulid()}", content=body, headers={
        **worker.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"}).status_code == 201
    r = gclient.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=opened)
    assert r.status_code == 201, r.text
    for i, data in enumerate(audio(), start=1):
        put_chunk(worker, sid, i, data)
    put_events(worker, sid, 1, events_ndjson())
    assert finalize(worker, sid, manifest(opened, audio(), events_ndjson())).status_code == 200
    jobs = dict(superuser.execute("SELECT task_name, status::text FROM jobs.procrastinate_jobs "
                                  "WHERE args->>'session_id' = %s", (sid,)).fetchall())
    assert jobs == {"fv:hazard_fast_path": "todo", "fv:transcribe": "todo"}

    since = head(superuser, org_g)
    run_fast_path(pg, store, org_g, sid)
    flag = superuser.execute("SELECT id, hazard_type, severity, status, report_id FROM app.hazard_flag "
                             "WHERE report_id IN (SELECT id FROM app.report WHERE session_id = %s)", (sid,)).fetchone()
    assert flag[1:4] == ("unclassified_hazard", "high", "reported")
    ev = device_events(superuser, org_g, since)
    assert ("device", "hazard_flag", crews["near"][1], True) in ev and ("device", "hazard_flag", device, True) not in ev
    still = superuser.execute("SELECT status::text FROM jobs.procrastinate_jobs WHERE task_name = 'fv:transcribe' "
                              "AND args->>'session_id' = %s", (sid,)).fetchone()[0]
    assert still == "todo"   # speech recognition hasn't even started
    run_fast_path(pg, store, org_g, sid)   # redelivered: nothing twice
    assert superuser.execute("SELECT count(*) FROM app.hazard_flag WHERE id = %s", (flag[0],)).fetchone()[0] == 1

    # Then the pipeline: the same fault gets the hazard type, and a graver severity.
    run_pipeline(pg, store, org_g, sid, ScriptedEngine("wire down by the road and it's sparking"))
    after = superuser.execute("SELECT hazard_type, severity, version FROM app.hazard_flag WHERE id = %s",
                              (flag[0],)).fetchone()
    assert after == ("wire_down", "critical", 2)
    n = superuser.execute("SELECT count(*) FROM app.hazard_flag WHERE report_id = %s", (flag[4],)).fetchone()[0]
    assert n == 1
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))
