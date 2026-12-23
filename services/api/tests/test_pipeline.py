"""The speech pipeline end to end (plan 2.1–2.3, pipeline/jobs.py): a finished session is transcribed,
extracted, verified and stored as a review bundle. Speech recognition is scripted here (the words are the
test's input); test_stt.py runs a real local model. All data is synthetic: the feeder of test_dataimport,
in its own org (org-p), so other tests' lists don't change what is extracted."""

from __future__ import annotations

import asyncio
import uuid
from pathlib import Path

import psycopg
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import admin, jobqueue
from fieldvoice_api.db import Database
from fieldvoice_api.main import create_app
from fieldvoice_api.pipeline import jobs
from fieldvoice_api.pipeline.extract import Extraction
from fieldvoice_api.pipeline.stt import ScriptedEngine
from fieldvoice_api.auth import StaticKeySource

from .conftest import Caller, allow_shift_trail, digest, events_ndjson, flac, jwks, make_settings, manifest, ulid
from .test_api import finalize, open_session, put_chunk, put_events
from .test_dataimport import MAPPING, make
from .test_reports import BUNDLE

AUDIO = Path(__file__).parent / "fixtures" / "audio"
RUN = uuid.uuid4().hex[:6]
NEAR_P1001 = (-89.6621, 39.8121)


@pytest.fixture(scope="module")
def org_p(pg, tmp_path_factory):
    org = admin.seed_org("org-p", "Org P", "kc-org-p", url=pg["migrate"])
    admin.require_dpop("org-p", False, url=pg["migrate"])
    allow_shift_trail("org-p", pg["migrate"])
    admin.import_data("org-p", "assets", str(make("geojson", tmp_path_factory.mktemp("feeder"))), "gis", MAPPING,
                      url=pg["migrate"])
    with psycopg.connect(pg["super"], autocommit=True) as su:
        su.execute("INSERT INTO app.material_item (org_id, code, name, unit) VALUES (%s, 'XARM8', 'Crossarm, 8 ft', "
                   "'each'), (%s, 'INS-15', 'Insulator, 15 kV', 'each') ON CONFLICT DO NOTHING", (org, org))
        su.execute("INSERT INTO app.code_list_item (org_id, list, code, name, attrs) VALUES (%s, 'asset_id_format', "
                   "'pole', 'Pole', '{\"pattern\": \"P-\\\\d{4}\", \"example\": \"P-1001\"}') ON CONFLICT DO NOTHING", (org,))
    return uuid.UUID(org)


@pytest.fixture(scope="module")
def pclient(pg, store, org_p):
    from fastapi.testclient import TestClient

    app = create_app(make_settings(pg, pipeline=True), store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        yield c


def finished_session(c: Caller, chunks: list[bytes], where=NEAR_P1001, urgent=False) -> str:
    """A session uploaded and finalized, with a position fix from just before it opened (its trail slice)."""
    device = c.enrol()
    sid, opened, r = open_session(c, device=device, urgent=urgent)
    assert r.status_code == 201, r.text
    if where is not None:
        t = opened["start"]["mono_ns"] - 10**9
        body = (f'{{"t_mono_ns":{t},"boot":{opened["boot"]},"lat":{where[1]},"lon":{where[0]},'
                f'"acc_m":8,"provider":"gps","tier":"raw"}}\n').encode()
        r = c.client.put(f"/api/v1/devices/{device}/trail/{sid}", content=body,
                         headers={**c.upload, "Repr-Digest": digest(body), "Content-Type": "application/x-ndjson"})
        assert r.status_code == 201, r.text
    for i, data in enumerate(chunks, start=1):
        assert put_chunk(c, sid, i, data).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    r = finalize(c, sid, manifest(opened, chunks, events_ndjson()))
    assert r.status_code == 200 and r.json()["session"]["state"] == "queued", r.text
    return sid


def run_pipeline(pg, store, org, sid, engine, extractor=None, check: bool = True):
    """Speech to text, then extraction. A transcript that waits for its scouter's check (T7.5) is submitted
    as heard first, as the scouter would on the phone; `check=False` leaves it waiting."""
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, None, stt=engine, extractor=extractor))
        try:
            await jobs.transcribe(org_id=str(org), session_id=sid)
            if check:
                await submit_as_heard(db, org, sid)
            await jobs.extract(org_id=str(org), session_id=sid)
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())


async def submit_as_heard(db, org, sid: str) -> None:
    """The scouter's check with nothing changed, through the same code as POST /submit."""
    from fieldvoice_api.db import Principal
    from fieldvoice_api.reports import request_hash
    from fieldvoice_api.verification import SubmitBody, record_submission

    async with db.tx(org) as conn:
        s = await (await conn.execute("SELECT * FROM app.session WHERE id = %s FOR UPDATE", (sid,))).fetchone()
        if s is None or s["stage"] != "verify":
            return
        tr = await (await conn.execute("SELECT text FROM app.session_transcript WHERE session_id = %s",
                                       (sid,))).fetchone()
        raw = {"verified_text": tr["text"]}
        p = Principal(org, s["user_id"], ("field_worker",), frozenset(), "")
        await record_submission(conn, p, s, SubmitBody.model_validate(raw), request_hash("submit", raw), None)


def audio() -> list[bytes]:
    return [(AUDIO / f"pole-report-{i}.flac").read_bytes() for i in (1, 2)]


def result(c: Caller, sid: str) -> dict:
    r = c.client.get(f"/api/v1/sessions/{sid}/result", headers=c.read)
    assert r.status_code == 200, r.text
    return r.json()


def test_finishing_a_session_queues_speech_to_text(pclient, pg, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    jobs_ = superuser.execute("SELECT task_name, queue_name, args FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s",
                              (sid,)).fetchall()
    assert [(t, q) for t, q, _ in jobs_] == [("fv:transcribe", "stt")]
    superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s", (sid,))


def test_a_clean_checked_report_is_extracted_verified_and_accepted(pclient, pg, store, org_p, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    said = ("Pole P one zero zero one is leaning toward the road. We need two crossarms and three insulators. "
            "About one hundred twenty customers are out.")
    engine = ScriptedEngine(said)
    run_pipeline(pg, store, org_p, sid, engine)
    assert "crossarm" in engine.calls[0] and "leaning pole" in engine.calls[0]   # the org's words were boosted
    assert engine.calls[0][0] == "Rscribe"   # T7.10: the product's name (the wake phrase) first
    body = result(c, sid)
    BUNDLE.validate(body)
    assert body["session"]["state"] == "processed" and body["session"]["outcome"] == "report"
    assert body["transcript"]["engine"] == "scripted" and body["transcript"]["segments"][0]["text"] == said
    (rep,) = body["reports"]
    f = rep["fields"]
    assert (f["hazard"], f["asset_type"], f["asset_id"], f["customers_out"]) == ("leaning_pole", "pole", "P-1001", 120)
    assert f["asset_ref"].startswith("ast_") and f["verification"] == {"ok": True, "flags": []}
    assert [(m["code"], m["quantity"]) for m in f["materials"]] == [("XARM8", 2), ("INS-15", 3)]
    # T7.8: the scouter checked the words and nothing is flagged, so it needs no Confirm.
    assert (rep["severity"], rep["urgent"], rep["review_state"], rep["auto_accept_eligible"]) == (
        "medium", False, "auto_accepted", True)
    assert rep["review_policy"] == {"kind": "implicit", "undo_seconds": 5}
    assert rep["location"]["verdict"] == "pin"
    assert rep["spoken_summary"].startswith("Leaning pole at pole P-1001. Materials: 2 Crossarm, 8 ft")
    runs = superuser.execute("SELECT stage, engine, ok FROM app.pipeline_run WHERE session_id = %s ORDER BY created_at",
                             (sid,)).fetchall()
    assert runs == [("stt", "scripted", True), ("extract", "rules", True)]


def test_a_misheard_pole_number_goes_to_review(pclient, pg, store, org_p):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("pole p one zero zero seven is leaning"))
    (rep,) = result(c, sid)["reports"]
    assert rep["review_state"] == "pending_review" and rep["auto_accept_eligible"] is False
    assert [(x["field"], x["reason"]) for x in rep["fields"]["verification"]["flags"]] == [
        ("/asset_id", "unknown_asset")]
    slot = next(s for s in rep["slots"] if s["key"] == "asset_id")
    assert slot["display"] == "P1007" and slot["confidence"] < 0.5
    assert rep["spoken_summary"].endswith("Please check: asset.")


def test_an_asset_two_miles_away_goes_to_review(pclient, pg, store, org_p):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio(), where=(-89.662, 39.841))   # ~2 mi north of P-1001
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("pole p one zero zero one is leaning"))
    (rep,) = result(c, sid)["reports"]
    (flag,) = rep["fields"]["verification"]["flags"]
    assert (flag["reason"], rep["review_state"]) == ("asset_far", "pending_review")
    assert "2.0 mi" in flag["detail"]


def heard_asset(superuser, org, sid: str, value: str, t: int = 5) -> None:
    """The phone heard an asset by keyword in the report (Rscribe T8.5): its `voice_command` event."""
    superuser.execute(
        "INSERT INTO app.context_event (org_id, session_id, kind, t_mono_ns, boot, seq, payload) "
        "VALUES (%s, %s, 'voice_command', %s, 1, %s, %s)",
        (org, sid, 10**12 + t, 900 + t, psycopg.types.json.Jsonb(
            {"type": "voice_command", "command": "asset", "context": "recording", "value": value})))


def test_an_asset_the_phone_heard_is_the_report_s_when_the_words_give_none(pclient, pg, store, org_p, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    heard_asset(superuser, org_p, sid, "P9999", t=1)   # not in the register
    heard_asset(superuser, org_p, sid, "P1001", t=2)
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("this one is leaning badly"))
    (rep,) = result(c, sid)["reports"]
    assert (rep["fields"]["asset_id"], rep["fields"]["asset_type"]) == ("P-1001", "pole")
    assert rep["fields"]["verification"]["flags"] == [], "heard by the phone, so it was said"

    # What the words name stays: the transcript is the fuller hearing.
    sid2 = finished_session(c, audio())
    heard_asset(superuser, org_p, sid2, "P1001")
    run_pipeline(pg, store, org_p, sid2, ScriptedEngine("pole p one zero zero two is leaning"))
    (rep,) = result(c, sid2)["reports"]
    assert rep["fields"]["asset_id"] == "P-1002"


class Model:
    """A stand-in for the local LLM: answers what the test says, as LlmExtractor.parse would hand it on."""
    name = "llm:test"

    def __init__(self, fields, severity, safety=False):
        self.out = Extraction(fields, severity, safety, {}, self.name)

    async def extract(self, text, vocab):
        return self.out


def test_the_model_may_raise_severity_but_never_lower_it_and_its_inventions_are_flagged(pclient, pg, store, org_p):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    model = Model({"asset_id": "P1002", "customers_out": 300, "energized": "unknown"}, "info")
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("tree on the line at pole p one zero zero one"), model)
    (rep,) = result(c, sid)["reports"]
    assert rep["severity"] == "high"   # tree_on_line's; the model said info
    assert rep["fields"]["extractor"] == "rules+llm:test"
    assert sorted((x["field"], x["reason"]) for x in rep["fields"]["verification"]["flags"]) == [
        ("/asset_id", "not_in_transcript"), ("/customers_out", "not_in_transcript")]
    sid2 = finished_session(c, audio())
    run_pipeline(pg, store, org_p, sid2, ScriptedEngine("pole p one zero zero one is leaning"),
                 Model({"energized": "yes"}, "critical"))
    (rep,) = result(c, sid2)["reports"]
    assert rep["severity"] == "critical" and rep["fields"]["energized"] == "yes"


def test_a_safety_hazard_is_urgent_and_on_the_map_before_review(pclient, pg, store, org_p, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("wire down at pole p one zero zero one and it's sparking"))
    (rep,) = result(c, sid)["reports"]
    assert (rep["severity"], rep["urgent"], rep["fields"]["hazard"]) == ("critical", True, "wire_down")
    assert rep["review_policy"] == {"kind": "explicit", "offer_escalation": True}
    flag = superuser.execute("SELECT hazard_type, severity, status, report_id FROM app.hazard_flag WHERE report_id = %s",
                             (rep["id"],)).fetchone()
    assert flag == ("wire_down", "critical", "reported", rep["id"])
    events = superuser.execute("SELECT audience, type FROM app.event WHERE org_id = %s ORDER BY seq DESC LIMIT 5",
                               (org_p,)).fetchall()
    assert ("dashboard", "hazard_flag") in events and ("device", "session_result") in events


def test_an_urgent_placeholder_is_upgraded_not_duplicated(pclient, pg, store, org_p):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio(), urgent=True)
    before = result(c, sid)["reports"]
    assert len(before) == 1 and before[0]["fields"]["source"] == "urgent_hint"
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("pole p one zero zero one is leaning"))
    (rep,) = result(c, sid)["reports"]
    # version 2 was the fix that came after the open (fastpath.place_late); the pipeline's upgrade is 3
    assert rep["id"] == before[0]["id"] and (before[0]["version"], rep["version"]) == (2, 3)
    assert (rep["severity"], rep["urgent"]) == ("high", True)   # the placeholder's high stands over leaning's medium


def test_silence_is_an_empty_result(pclient, pg, store, org_p):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    run_pipeline(pg, store, org_p, sid, ScriptedEngine(""))
    body = result(c, sid)
    assert body["session"]["outcome"] == "empty" and body["reports"] == []


def test_unreadable_audio_fails_the_stage_and_says_why(pclient, pg, store, org_p, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, [flac("x")])
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("never used"))
    s = c.client.get(f"/api/v1/sessions/{sid}", headers=c.read).json()
    assert (s["state"], s["stage"]) == ("failed", "stt")
    (ok, error) = superuser.execute("SELECT ok, error FROM app.pipeline_run WHERE session_id = %s", (sid,)).fetchone()
    assert ok is False and "chunk 1 is not readable FLAC" in error


def test_a_redelivered_job_does_nothing_twice(pclient, pg, store, org_p, superuser):
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    engine = ScriptedEngine("pole p one zero zero one is leaning")
    run_pipeline(pg, store, org_p, sid, engine)
    run_pipeline(pg, store, org_p, sid, engine)
    assert len(engine.calls) == 1
    (n,) = superuser.execute("SELECT count(*) FROM app.report WHERE session_id = %s", (sid,)).fetchone()
    assert n == 1


def test_pipeline_stats_are_the_sizing_measurements(pclient, pg, store, org_p):
    """Plan 2.5: the figures come from real runs. Here: the scripted runs above, so the numbers mean nothing."""
    c = Caller(pclient, org="P")
    run_pipeline(pg, store, org_p, finished_session(c, audio()), ScriptedEngine("pole p one zero zero one"))
    stats = admin.pipeline_stats("org-p", 1, url=pg["migrate"])
    stt = next(s for s in stats if s["stage"] == "stt" and s["engine"] == "scripted")
    assert stt["runs"] >= 1 and stt["audio_h"] > 0 and stt["real_time_factor"] is not None
    assert {s["stage"] for s in stats} == {"stt", "extract"}
    assert admin.pipeline_stats(None, 1, url=pg["migrate"])   # every org


def test_a_safety_fault_near_an_open_one_is_filed_and_suggested_as_its_duplicate(pclient, pg, store, org_p, superuser):
    """T7.20: the pipeline files a voice report's safety fault without the duplicate check a person gets
    (a hazard must never wait), and suggests a duplicate link to the open fault already there instead."""
    c = Caller(pclient, org="P")
    here = (NEAR_P1001[0] + 0.2, NEAR_P1001[1] + 0.2)    # away from this module's other faults
    first = pclient.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": "wire_down", "severity": "high", "point": {"type": "Point", "coordinates": list(here)}})
    assert first.status_code == 201, first.text
    sid = finished_session(c, audio(), where=(here[0] + 0.0001, here[1]))
    run_pipeline(pg, store, org_p, sid, ScriptedEngine("wire down across the road and it's sparking"))
    (rep,) = result(c, sid)["reports"]
    fid = superuser.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (rep["id"],)).fetchone()[0]
    links = pclient.get(f"/api/v1/hazard-flags/{fid}/links", headers=c.read).json()["links"]
    assert [(x["other"], x["kind"], x["state"]) for x in links] == [(first.json()["id"], "duplicate", "suggested")]
    assert links[0]["reasons"][:2] == ["28 ft apart", "same hazard type: wire down"] and links[0]["score"] > 0.9
    assert pclient.get(f"/api/v1/hazard-flags/{fid}", headers=c.read).json()["status"] == "reported"
    assert superuser.execute("SELECT count(*) FROM app.feed_item WHERE type = 'link_suggested' AND refs->>'flag_id' = %s",
                             (fid,)).fetchone()[0] == 1
