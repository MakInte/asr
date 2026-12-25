"""Which trail batches the server takes (SEC-29) and late placement of an urgent placeholder (plan 3.2), in
their own org (org-t), whose tenant layer turns `shift_trail_upload` off and on. Positions are synthetic."""

from __future__ import annotations

import json
import uuid

import pytest

from fieldvoice_api import admin
from fieldvoice_api.config import SETTINGS
from fieldvoice_api.devices import lead_batch_id

from .conftest import Caller, digest, open_body, set_tenant, ulid
from .test_crewalerts import run_fast_path

HERE = (-97.25, 38.40)


@pytest.fixture(scope="module")
def org_t(pg):
    org = admin.seed_org("org-t", "Org T", "kc-org-t", url=pg["migrate"])
    admin.require_dpop("org-t", False, url=pg["migrate"])
    set_tenant("org-t", pg["migrate"], {"shift_trail_upload": False})  # the database may be reused
    return uuid.UUID(org)


@pytest.fixture(scope="module")
def tclient(pg, store, org_t):
    from fastapi.testclient import TestClient

    from fieldvoice_api.auth import StaticKeySource
    from fieldvoice_api.main import create_app

    from .conftest import jwks, make_settings

    app = create_app(make_settings(pg), store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        yield c


def fixes(boot: int, *mono_ns: int, where=HERE) -> bytes:
    return b"".join((json.dumps({"t_mono_ns": t, "boot": boot, "lat": where[1], "lon": where[0], "acc_m": 6,
                                 "provider": "gps", "tier": "raw"}) + "\n").encode() for t in mono_ns)


def put(c: Caller, device: str, batch_id: str, body: bytes):
    return c.client.put(f"/api/v1/devices/{device}/trail/{batch_id}", content=body, headers={
        **c.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"})


def test_shift_upload_is_off_by_default():
    assert SETTINGS["shift_trail_upload"].default is False


def test_a_shift_batch_needs_the_org_setting(tclient, pg, org_t):
    w = Caller(tclient, org="T")
    device = w.enrol()
    r = put(w, device, ulid(), fixes(3, 10**9))
    assert (r.status_code, r.json()["code"]) == (403, "trail_upload_off")
    set_tenant("org-t", pg["migrate"], {"shift_trail_upload": True})
    try:
        r = put(w, device, ulid(), fixes(3, 2 * 10**9))
        assert (r.status_code, r.json()["points"]) == (201, 1)
    finally:
        set_tenant("org-t", pg["migrate"], {"shift_trail_upload": False})
    assert put(w, device, ulid(), fixes(3, 3 * 10**9)).status_code == 403


def test_a_report_slice_and_an_urgent_lead_in_go_up_with_the_setting_off(tclient, org_t):
    w = Caller(tclient, org="T")
    device = w.enrol()
    sid = ulid()
    body = open_body(sid, device, urgent=True, user_id=w.sub)
    assert tclient.put(f"/api/v1/sessions/{sid}", headers=w.upload, json=body).status_code == 201
    boot, start = body["boot"], body["start"]["mono_ns"]
    assert put(w, device, sid, fixes(boot, start + 10**9)).status_code == 201
    lead = lead_batch_id(sid)
    assert lead != sid and lead[:10] == sid[:10]
    assert put(w, device, lead, fixes(boot, start - 5 * 10**9)).status_code == 201
    # someone else's session id, or a non-urgent session's lead id, is a shift batch
    other = Caller(tclient, org="T")
    assert put(other, other.enrol(), sid, fixes(boot, start)).status_code == 403
    calm = ulid()
    assert tclient.put(f"/api/v1/sessions/{calm}", headers=w.upload,
                       json=open_body(calm, device, user_id=w.sub)).status_code == 201
    assert put(w, device, lead_batch_id(calm), fixes(boot, start - 4 * 10**9)).status_code == 403


def test_the_lead_id_matches_the_phone():
    """The same vector as the phone's unit test (sync: LeadBatchIdTest)."""
    assert lead_batch_id("01JF8Z3Q4R5S6T7V8W9XAYBZC0") == "01JF8Z3Q4RS58NZBHRFQCPAV20"


def test_a_late_lead_in_places_the_urgent_report_and_the_fast_path_files_it(tclient, pg, store, org_t, superuser):
    w = Caller(tclient, org="T")
    device = w.enrol()
    sid = ulid()
    body = open_body(sid, device, urgent=True, user_id=w.sub)
    assert tclient.put(f"/api/v1/sessions/{sid}", headers=w.upload, json=body).status_code == 201
    run_fast_path(pg, store, org_t, sid)
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'fault.fast_path_unplaced' "
                             "AND subject = %s", (sid,)).fetchone()[0] == 1

    boot, start = body["boot"], body["start"]["mono_ns"]
    assert put(w, device, lead_batch_id(sid), fixes(boot, start - 30 * 10**9, start - 3 * 10**9)).status_code == 201
    loc, version = superuser.execute("SELECT body->'location', version FROM app.report WHERE session_id = %s "
                                     "AND placeholder", (sid,)).fetchone()
    assert loc["verdict"] == "pin" and loc["point"]["coordinates"] == list(HERE) and version == 2
    jobs = superuser.execute("SELECT args FROM jobs.procrastinate_jobs WHERE task_name = 'fv:hazard_fast_path' "
                             "AND args->>'session_id' = %s AND (args->>'late')::bool", (sid,)).fetchall()
    assert len(jobs) == 1

    run_fast_path(pg, store, org_t, sid, late=True)
    flags = superuser.execute("SELECT hazard_type, status FROM app.hazard_flag WHERE report_id IN "
                              "(SELECT id FROM app.report WHERE session_id = %s)", (sid,)).fetchall()
    assert flags == [("unclassified_hazard", "reported")]
    run_fast_path(pg, store, org_t, sid, late=True)  # redelivered: nothing twice
    # a later batch doesn't move it again: it is placed
    assert put(w, device, sid, fixes(boot, start - 10**9, where=(-97.0, 38.0))).status_code == 201
    assert superuser.execute("SELECT version FROM app.report WHERE session_id = %s AND placeholder",
                             (sid,)).fetchone()[0] == 2
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))


def test_the_fast_path_and_its_late_run_at_once_file_one_flag(tclient, pg, store, org_t, superuser):
    """The phone sends its lead-in right after the open: the open's fast path and the late one placing the report
    can run at the same moment. One files the flag, the other finds it (a load run hit a UniqueViolation)."""
    import asyncio

    from fieldvoice_api import fastpath, jobqueue
    from fieldvoice_api.db import Database

    w = Caller(tclient, org="T")
    device = w.enrol()

    async def both(sid):
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store))
        try:
            return await asyncio.gather(
                *(fastpath.hazard_fast_path(org_id=str(org_t), session_id=sid, late=late) for late in (False, True)),
                return_exceptions=True)
        finally:
            jobqueue.bind(None)
            await db.close()

    for _ in range(4):  # a race: a few sessions
        sid = ulid()
        body = open_body(sid, device, urgent=True, user_id=w.sub)
        assert tclient.put(f"/api/v1/sessions/{sid}", headers=w.upload, json=body).status_code == 201
        boot, start = body["boot"], body["start"]["mono_ns"]
        assert put(w, device, lead_batch_id(sid), fixes(boot, start - 3 * 10**9)).status_code == 201
        assert [r for r in asyncio.run(both(sid)) if isinstance(r, BaseException)] == []
        assert superuser.execute("SELECT count(*) FROM app.hazard_flag WHERE report_id IN "
                                 "(SELECT id FROM app.report WHERE session_id = %s)", (sid,)).fetchone()[0] == 1
        superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))


def test_a_fix_from_another_boot_or_too_old_does_not_place_it(tclient, superuser, org_t):
    w = Caller(tclient, org="T")
    device = w.enrol()
    sid = ulid()
    body = open_body(sid, device, urgent=True, user_id=w.sub)
    assert tclient.put(f"/api/v1/sessions/{sid}", headers=w.upload, json=body).status_code == 201
    boot, start = body["boot"], body["start"]["mono_ns"]
    assert put(w, device, lead_batch_id(sid), fixes(boot + 1, start) + fixes(boot, start - 11 * 60 * 10**9)
               ).status_code == 201
    loc = superuser.execute("SELECT body->'location' FROM app.report WHERE session_id = %s AND placeholder",
                            (sid,)).fetchone()[0]
    assert loc["verdict"] == "unresolved"
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))
