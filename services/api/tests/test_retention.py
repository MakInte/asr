"""Retention and legal holds (plan 5.5, SRV-SEC-7): what is past its rule is deleted, each deletion is checked
and goes on a receipt, and nothing under an active legal hold goes. All data synthetic."""

from __future__ import annotations

import asyncio
import hashlib
import io
import json
import zipfile
from datetime import UTC, datetime, timedelta

import psycopg
import pytest

from fieldvoice_api import retention
from fieldvoice_api.db import Database

from .conftest import Caller, events_ndjson, flac, manifest, photo_put
from .test_api import finalize, open_session, put_chunk, put_events
from .test_breakglass import err, fresh
from .test_evidence import org_x, pack_of, work_order, xclient  # noqa: F401 - fixtures, new for this module

LATER = datetime.now(UTC) + timedelta(days=400)   # runs "now" from here: everything recorded today is old


def recorded(c: Caller, tag: str, device: str | None = None) -> str:
    """A finalized session of two chunks and a photo, by [c]."""
    sid, opened, r = open_session(c, device=device)
    assert r.status_code == 201, r.text
    chunks = [flac(f"{tag}1"), flac(f"{tag}2")]
    for i, data in enumerate(chunks, start=1):
        assert put_chunk(c, sid, i, data).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    assert finalize(c, sid, manifest(opened, chunks, events_ndjson())).status_code == 200
    return sid


@pytest.fixture(scope="module")
def world(xclient, work_order, org_x, pg, store):  # noqa: F811
    """Three users' sessions: A on the work order, B and C not. Each has a transcript, a correction and trail
    points around its time; B and C a photo of their own."""
    a = work_order["sid"]
    b_user, c_user = Caller(xclient, org="X"), Caller(xclient, org="X")
    b, c = recorded(b_user, "b"), recorded(c_user, "c")
    photos = {}
    with psycopg.connect(pg["super"]) as su:
        for sid, who in ((b, b_user), (c, c_user)):
            device = str(su.execute("SELECT device_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0])
            r = photo_put(who, device, kind="before", session_id=sid)
            assert r.status_code == 201, r.text
            photos[sid] = r.json()["id"]
        for sid in (a, b, c):
            user, device = su.execute("SELECT user_id, device_id FROM app.session WHERE id = %s", (sid,)).fetchone()
            su.execute("""INSERT INTO app.session_transcript (org_id, session_id, engine, body, text, audio_ms)
                          VALUES (%s, %s, 'probe', '{}', 'pole down on elm', 60000)
                          ON CONFLICT DO NOTHING""", (org_x, sid))
            su.execute("""INSERT INTO app.transcript_correction (org_id, session_id, engine, machine, corrected,
                                                                 corrected_by)
                          VALUES (%s, %s, 'probe', 'pole down on elm', 'pole down on Elm St', %s)
                          ON CONFLICT DO NOTHING""", (org_x, sid, user))
            words = json.dumps({"text": "pole down on Elm St"})
            su.execute("""INSERT INTO app.session_result (org_id, session_id, source, outcome, transcript)
                          VALUES (%s, %s, 'pipeline:probe', 'report', %s)
                          ON CONFLICT (org_id, session_id) DO UPDATE SET transcript = excluded.transcript""",
                       (org_x, sid, words))
            su.execute("""INSERT INTO app.session_verification (org_id, session_id, user_id, mode, verified_text,
                              verified_body, word_edits, submitted_at, submitted_by, request_sha256)
                          VALUES (%s, %s, %s, 'scouter', 'pole down on Elm St', %s, '[{"i": 3}]', now(), %s, %s)
                          ON CONFLICT DO NOTHING""", (org_x, sid, user, words, user, b"0" * 32))
            key = f"{org_x}/{sid}/draft-probe.json"
            store.objects[key] = b"{}"
            su.execute("""INSERT INTO app.session_draft (org_id, session_id, object_key, sha256, bytes, engine,
                              model_id, n_words, audio_ms) VALUES (%s, %s, %s, %s, 2, 'e', 'm', 4, 60000)
                          ON CONFLICT DO NOTHING""", (org_x, sid, key, b"0" * 32))
            for i in range(3):
                su.execute("""INSERT INTO app.device_trail (org_id, device_id, boot, t_mono_ns, t_utc, geom, tier,
                                                            payload)
                              SELECT %s, %s, 7, %s, s.t0_utc + make_interval(mins => %s),
                                     ST_SetSRID(ST_MakePoint(-87.6, 41.8), 4326), 'fine', '{}'
                              FROM app.session s WHERE s.id = %s""", (org_x, device, 10**9 * (i + 1), i, sid))
    users = {}
    with psycopg.connect(pg["super"]) as su:
        for who, sid in ((b_user, b), (c_user, c)):
            users[sid] = str(su.execute("SELECT user_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0])
    return {"a": a, "b": b, "c": c, "photos": photos, "users": users, "wo": work_order["id"],
            "wo_photos": work_order["photos"], "worker": work_order["worker"]}


def run(pg, store, org_id, **kw) -> dict[str, dict]:
    async def go():
        db = Database(pg["app"])
        await db.open()
        try:
            return await retention.run_org(db, store, org_id, now=LATER, **kw)
        finally:
            await db.close()

    return {r["data_type"]: r for r in asyncio.run(go())}


def state(su, sid: str) -> dict:
    """What is left of one session: chunk keys and whether marked deleted, rows per table."""
    chunks = su.execute("SELECT object_key, deleted_at IS NOT NULL FROM app.audio_chunk WHERE session_id = %s",
                        (sid,)).fetchall()
    n = {t: su.execute(f"SELECT count(*) FROM app.{t} WHERE session_id = %s", (sid,)).fetchone()[0]
         for t in ("session_transcript", "transcript_correction")}
    n["trail"] = su.execute("""SELECT count(*) FROM app.device_trail t JOIN app.session s ON s.device_id = t.device_id
                               WHERE s.id = %s""", (sid,)).fetchone()[0]
    n["result"] = su.execute("SELECT transcript->>'text' FROM app.session_result WHERE session_id = %s", (sid,)).fetchone()[0]
    n["checked"] = su.execute("""SELECT verified_text, verified_body->>'text', jsonb_array_length(word_edits), mode
                                 FROM app.session_verification WHERE session_id = %s""", (sid,)).fetchone()
    n["draft"] = su.execute("SELECT object_key FROM app.session_draft WHERE session_id = %s", (sid,)).fetchone()
    return {"chunks": chunks, **n}


def kept(su, store, sid: str) -> bool:
    s = state(su, sid)
    return (all(key in store.objects and not gone for key, gone in s["chunks"])
            and s["session_transcript"] == s["transcript_correction"] == 1 and s["trail"] == 3
            and s["result"] and s["checked"] == ("pole down on Elm St", "pole down on Elm St", 1, "scouter")
            and s["draft"][0] in store.objects)


def deleted(su, store, sid: str) -> bool:
    s = state(su, sid)
    return (all(key not in store.objects and gone for key, gone in s["chunks"])
            and s["session_transcript"] == s["transcript_correction"] == s["trail"] == 0
            and s["result"] is None and s["checked"] == ("", None, 0, "scouter")   # who checked it stays
            and s["draft"] is None and not any(sid in k and "draft" in k for k in store.objects))


def hold(c, boss, scope: str, subject: str | None = None):
    r = c.post("/api/v1/legal-holds", headers=fresh(boss), json={"scope": scope, "subject": subject,
                                                                "reason": "litigation over the storm"})
    assert r.status_code == 201, r.text
    return r.json()


def release(c, boss, h: dict):
    r = c.post(f"/api/v1/legal-holds/{h['id']}/release", headers=fresh(boss), json={"reason": "settled"})
    assert r.status_code == 200, r.text
    return r.json()


def test_rules_need_an_admin_with_a_recent_sign_in(xclient, superuser, org_x):  # noqa: F811
    boss, auditor = Caller(xclient, org="X", roles=("admin",)), Caller(xclient, org="X", roles=("auditor",))
    r = xclient.get("/api/v1/retention", headers=auditor.read)
    assert r.status_code == 200, r.text
    assert {x["data_type"]: (x["days"], x["source"]) for x in r.json()["rules"]} == {
        "audio": (90, "default"), "transcript": (None, "default"), "photo": (None, "default"),
        "trail": (None, "default")}
    assert err(xclient.put("/api/v1/retention/audio", headers=auditor.read, json={"days": 30})) == (403, "forbidden")
    assert err(xclient.put("/api/v1/retention/audio", headers=boss.read, json={"days": 30})) == (401,
                                                                                                "step_up_required")
    assert xclient.put("/api/v1/retention/audio", headers=fresh(boss), json={"days": 0}).status_code == 422
    assert xclient.put("/api/v1/retention/video", headers=fresh(boss), json={"days": 30}).status_code == 400
    for t in ("audio", "transcript", "photo", "trail"):
        r = xclient.put(f"/api/v1/retention/{t}", headers=fresh(boss), json={"days": 30})
        assert r.status_code == 200 and r.json()["source"] == "rule" and r.json()["days"] == 30, r.text
    detail = superuser.execute("""SELECT detail FROM app.audit_event WHERE org_id = %s AND action = 'retention.rule_set'
                                  AND subject = 'audio' ORDER BY seq DESC LIMIT 1""", (org_x,)).fetchone()[0]
    assert detail == {"days": 30, "was": 90}


def test_holds_keep_what_they_cover_and_deletion_is_checked_and_receipted(xclient, pg, store, superuser, world,
                                                                          org_x):  # noqa: F811
    """Runs after the test above, which set every rule to 30 days."""
    boss, w = Caller(xclient, org="X", roles=("admin",)), world
    su = superuser
    assert all(kept(su, store, s) for s in (w["a"], w["b"], w["c"]))

    # An org hold keeps everything.
    everything = hold(xclient, boss, "org")
    runs = run(pg, store, org_x)
    assert set(runs) == {"audio", "transcript", "photo", "trail"}
    assert all(r["deleted"] == 0 and r["held"] > 0 and r["detail"]["org_hold"] for r in runs.values())
    assert all(kept(su, store, s) for s in (w["a"], w["b"], w["c"]))

    # Release it, hold the work order and session C: only B goes.
    wo_hold, c_hold = hold(xclient, boss, "work_order", w["wo"]), hold(xclient, boss, "session", w["c"])
    release(xclient, boss, everything)
    runs = run(pg, store, org_x)
    assert deleted(su, store, w["b"])
    assert kept(su, store, w["a"]) and kept(su, store, w["c"])
    assert all(r["verified"] and r["failed"] == 0 for r in runs.values())
    audio = runs["audio"]
    assert audio["deleted"] == 2 and audio["held"] == 4
    # The receipt names each deleted object and hashes the list.
    r = xclient.get(f"/api/v1/retention/runs/{audio['id']}", headers=boss.read)
    assert r.status_code == 200, r.text
    receipt = r.json()
    assert {i["subject"] for i in receipt["items"]} == {f"{w['b']}/1", f"{w['b']}/2"}
    lines = sorted(f"audio {i['subject']} {i['object_key']} {i['sha256']}" for i in receipt["items"])
    assert receipt["items_sha256"] == hashlib.sha256("\n".join(lines).encode()).hexdigest()
    assert receipt["verified"] and not receipt["org_hold"]
    listed = xclient.get("/api/v1/retention", headers=boss.read).json()
    assert audio["id"] in [x["id"] for x in listed["runs"]] and listed["active_legal_holds"] == 2
    audit = su.execute("SELECT actor, detail FROM app.audit_event WHERE action = 'retention.deleted' AND subject = %s",
                       (audio["id"],)).fetchone()
    assert audit[0] == "system" and audit[1]["deleted"] == 2 and audit[1]["items_sha256"] == receipt["items_sha256"]
    # B's photo file is gone, its row stays; the readers say so.
    b_photo = w["photos"][w["b"]]
    p = xclient.get(f"/api/v1/photos/{b_photo}", headers=boss.read).json()
    assert p["content_deleted_at"]
    assert err(xclient.get(f"/api/v1/photos/{b_photo}/content", headers=boss.read)) == (410, "gone")
    assert err(xclient.get(f"/api/v1/sessions/{w['b']}/audio/1", headers=boss.read)) == (410, "audio_gone")
    assert xclient.get(f"/api/v1/photos/{w['photos'][w['c']]}/content", headers=boss.read).status_code == 200

    # Swap C's session hold for a hold on its user: still kept. A second run deletes nothing new.
    c_user = hold(xclient, boss, "user", w["users"][w["c"]])
    release(xclient, boss, c_hold)
    runs = run(pg, store, org_x)
    assert all(r["deleted"] == 0 for r in runs.values())
    assert kept(su, store, w["a"]) and kept(su, store, w["c"])

    # Release the rest: everything goes, and the work order's pack says its audio was deleted.
    release(xclient, boss, wo_hold)
    release(xclient, boss, c_user)
    run(pg, store, org_x)
    assert deleted(su, store, w["a"]) and deleted(su, store, w["c"])
    for pid in w["wo_photos"]:
        assert err(xclient.get(f"/api/v1/photos/{pid}/content", headers=boss.read)) == (410, "gone")
    pack = pack_of(xclient, boss, w["wo"])
    assert pack.status_code == 200, pack.text
    notes = json.loads(zipfile.ZipFile(io.BytesIO(pack.content)).read("manifest.json"))["notes"]
    assert f"session {w['a']}: audio not included: 2 of 2 chunks deleted under the retention rule" in " ".join(notes)
    assert sum("content deleted under the retention rule" in n for n in notes) == len(w["wo_photos"])


def test_hold_checks(xclient, world):
    boss, auditor = Caller(xclient, org="X", roles=("admin",)), Caller(xclient, org="X", roles=("auditor",))
    body = {"scope": "session", "subject": world["b"], "reason": "probe"}
    assert err(xclient.post("/api/v1/legal-holds", headers=boss.read, json=body)) == (401, "step_up_required")
    assert xclient.post("/api/v1/legal-holds", headers=fresh(auditor, ("auditor",)), json=body).status_code == 403
    r = xclient.post("/api/v1/legal-holds", headers=fresh(boss), json={**body, "subject": "01" + "0" * 24})
    assert r.status_code == 404
    assert xclient.post("/api/v1/legal-holds", headers=fresh(boss),
                        json={"scope": "org", "subject": "x", "reason": "probe"}).status_code == 400
    h = hold(xclient, boss, "session", world["b"])
    assert h["active"] and h["subject"] == world["b"]
    assert [x["id"] for x in xclient.get("/api/v1/legal-holds?active=true", headers=auditor.read).json()["holds"]
            ].count(h["id"]) == 1
    released = release(xclient, boss, h)
    assert not released["active"] and released["release_reason"] == "settled"
    r = xclient.post(f"/api/v1/legal-holds/{h['id']}/release", headers=fresh(boss), json={"reason": "again"})
    assert err(r) == (409, "released")
    assert h["id"] not in [x["id"] for x in xclient.get("/api/v1/legal-holds?active=true",
                                                        headers=auditor.read).json()["holds"]]


def test_scouter_state_history_goes_with_the_trail_unless_its_user_is_held(xclient, pg, store, superuser, world,
                                                                          org_x):  # noqa: F811
    """Rscribe T7.11: the state history holds positions, so it follows the trail rule (30 days, set above)."""
    boss, su = Caller(xclient, org="X", roles=("admin",)), superuser
    kept_user, gone_user = world["users"][world["c"]], world["users"][world["b"]]
    for u in (kept_user, gone_user):
        su.execute("""INSERT INTO app.scouter_state_event (org_id, user_id, at, state, source, position, position_source)
                      VALUES (%s, %s, now(), 'available', 'device', ST_SetSRID(ST_MakePoint(-87.6, 41.8), 4326),
                              'live')""", (org_x, u))
    h = hold(xclient, boss, "user", kept_user)
    try:
        runs = run(pg, store, org_x)
    finally:
        release(xclient, boss, h)
    left = dict(su.execute("SELECT user_id::text, count(*) FROM app.scouter_state_event WHERE org_id = %s "
                           "GROUP BY user_id", (org_x,)).fetchall())
    assert left == {kept_user: 1}
    trail = runs["trail"]
    assert trail["verified"] and trail["failed"] == 0 and trail["deleted"] >= 1 and trail["held"] >= 1
    run(pg, store, org_x)
    assert su.execute("SELECT count(*) FROM app.scouter_state_event WHERE org_id = %s", (org_x,)).fetchone()[0] == 0
