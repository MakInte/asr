"""The scouter's check of the transcript (Rscribe plan T7.5, D2; verification.py, pipeline/jobs.py).

A finished session is transcribed and then waits at stage `verify` until its scouter submits the checked
words or `verify_timeout_min` passes. Extraction reads the checked words; after a timeout it reads the
words as heard, once, and the report says `unverified`. An urgent session is extracted at once and its
report made again when the check comes. Sessions run through the pipeline of test_pipeline (org-p,
scripted speech); jobs are called directly, as the worker would."""

from __future__ import annotations

import asyncio
import uuid

import pytest

from fieldvoice_api import jobqueue
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline import jobs
from fieldvoice_api.pipeline.stt import ScriptedEngine

from .conftest import Caller, photo_put, set_tenant, ulid
from .test_pipeline import audio, finished_session, org_p, pclient, result  # noqa: F401  (fixtures)
from .test_reports import revise

HEARD = "pole p one zero zero one is leaning we need two cross arms"
SAID = "pole p one zero zero one is leaning we need two crossarms"
#: HEARD → SAID: words 11–13 ("cross arms") become "crossarms"
FIX = {"segment": 0, "from_word": 11, "to_word": 13, "text": "crossarms"}


def run(pg, store, *steps, engine=None):
    """Runs job coroutines in order, with the worker's resources bound (as test_pipeline.run_pipeline)."""
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, None, stt=engine, extractor=None))
        try:
            for s in steps:
                await s()
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())


def transcribed(c: Caller, pg, store, org, heard: str = HEARD, urgent: bool = False) -> str:
    sid = finished_session(c, audio(), urgent=urgent)
    run(pg, store, lambda: jobs.transcribe(org_id=str(org), session_id=sid), engine=ScriptedEngine(heard))
    return sid


def extract(pg, store, org, sid):
    run(pg, store, lambda: jobs.extract(org_id=str(org), session_id=sid))


def time_out(pg, store, org, sid):
    run(pg, store, lambda: jobs.verify_timeout(org_id=str(org), session_id=sid))


def reextract(pg, store, org, sid, actor, cause):
    run(pg, store, lambda: jobs.reextract(org_id=str(org), session_id=sid, actor=str(actor), cause=cause))


def transcript(c: Caller, sid: str):
    return c.client.get(f"/api/v1/sessions/{sid}/transcript", headers=c.read)


def submit(c: Caller, sid: str, text: str, edits=(), photos=(), key: str | None = None):
    headers = {**c.read, **({"Idempotency-Key": key} if key else {})}
    return c.client.post(f"/api/v1/sessions/{sid}/submit", headers=headers,
                         json={"verified_text": text, "word_edits": list(edits), "photo_ids": list(photos)})


def session(c: Caller, sid: str) -> dict:
    return c.client.get(f"/api/v1/sessions/{sid}", headers=c.read).json()


def queued(superuser, sid: str) -> list[str]:
    """The session's jobs queued after speech to text (whose own job the test ran directly)."""
    return [t for (t,) in superuser.execute(
        "SELECT task_name FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s AND status = 'todo' "
        "AND task_name <> 'fv:transcribe' ORDER BY id", (sid,)).fetchall()]


def user_id(superuser, sid: str) -> uuid.UUID:
    return superuser.execute("SELECT user_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0]


def device_of(superuser, sid: str) -> str:
    """The device that recorded the session: a session photo must come from it (T7.7)."""
    return str(superuser.execute("SELECT device_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0])


def extract_runs(superuser, sid: str) -> int:
    return superuser.execute("SELECT count(*) FROM app.pipeline_run WHERE session_id = %s AND stage = 'extract'",
                             (sid,)).fetchone()[0]


def test_a_transcript_waits_for_its_scouters_check(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    s = session(c, sid)
    assert (s["state"], s["stage"]) == ("processing", "verify")
    assert queued(superuser, sid) == ["fv:verify_timeout"]   # no extraction yet
    (late,) = superuser.execute(
        "SELECT scheduled_at - now() FROM jobs.procrastinate_jobs WHERE args->>'session_id' = %s AND "
        "task_name = 'fv:verify_timeout'", (sid,)).fetchone()
    assert 59 * 60 < late.total_seconds() <= 60 * 60   # verify_timeout_min, 60 by default
    body = transcript(c, sid).json()
    assert body["transcript"]["segments"][0]["text"] == HEARD and body["verified"] is None
    assert body["verification"]["status"] == "awaiting" and body["verification"]["due_at"] is not None
    assert body["low_confidence"] == 0.6
    (high,) = superuser.execute("SELECT high FROM app.event WHERE org_id = %s AND type = 'transcript_ready' "
                                "ORDER BY seq DESC LIMIT 1", (org_p,)).fetchone()
    assert high is True   # pushed: the scouter is asked to check now
    extract(pg, store, org_p, sid)   # a stray extraction job does nothing while it waits
    assert session(c, sid)["stage"] == "verify" and extract_runs(superuser, sid) == 0


def test_a_check_with_edits_is_what_extraction_reads(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    r = submit(c, sid, SAID, [FIX], key="check-1")
    assert r.status_code == 202, r.text
    assert "Idempotent-Replayed" not in r.headers
    v = r.json()["verification"]
    assert (v["status"], v["mode"]) == ("verified", "scouter")
    assert r.json()["verified"]["kind"] == "human" and r.json()["verified"]["segments"][0]["text"] == SAID
    assert "words" not in r.json()["verified"]["segments"][0]   # the edited segment's timings no longer line up
    assert (r.json()["state"], r.json()["stage"]) == ("processing", "extract")
    assert "fv:extract" in queued(superuser, sid)
    # the check is also the session's transcript correction (plan 2.4)
    (machine, corrected) = superuser.execute(
        "SELECT machine, corrected FROM app.transcript_correction WHERE session_id = %s", (sid,)).fetchone()
    assert (machine, corrected) == (HEARD, SAID)
    assert superuser.execute("SELECT 1 FROM app.event WHERE org_id = %s AND audience = 'dashboard' AND "
                             "type = 'transcript_verified'", (org_p,)).fetchone()
    (action,) = superuser.execute("SELECT action FROM app.audit_event WHERE subject = %s AND action = 'session.verified'",
                                  (sid,)).fetchone()
    extract(pg, store, org_p, sid)
    bundle = result(c, sid)
    assert bundle["transcript"]["segments"][0]["text"] == SAID and bundle["transcript"]["kind"] == "human"
    (rep,) = bundle["reports"]
    assert rep["transcript_verification"] == "verified"
    assert any(m.get("code") == "XARM8" for m in rep["fields"].get("materials") or []), rep["fields"]


def test_a_checked_report_with_nothing_flagged_needs_no_confirm(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    assert submit(c, sid, HEARD).status_code == 202
    extract(pg, store, org_p, sid)
    (rep,) = result(c, sid)["reports"]
    assert (rep["review_state"], rep["transcript_verification"]) == ("auto_accepted", "verified")
    (kind, actor, request) = superuser.execute(
        "SELECT kind, actor, request FROM app.report_revision WHERE report_id = %s ORDER BY version DESC LIMIT 1",
        (rep["id"],)).fetchone()
    assert (kind, actor, request["channel"]) == ("confirmation", user_id(superuser, sid), "transcript_check")
    # Still the scouter's to confirm or change on the review screen.
    r = c.client.post(f"/api/v1/reports/{rep['id']}/confirmations", headers={**c.read, "If-Match": f'"{rep["version"]}"'},
                      json={"action": "confirm", "channel": "screen"})
    assert r.status_code == 200 and r.json()["review_state"] == "confirmed", r.text


def test_a_checked_report_the_checks_flag_still_needs_the_scouters_confirm(pclient, pg, store, org_p):  # noqa: F811
    c = Caller(pclient, org="P")
    heard = "pole p one zero zero seven is leaning"   # no P-1007 in the register
    sid = transcribed(c, pg, store, org_p, heard=heard)
    assert submit(c, sid, heard).status_code == 202
    extract(pg, store, org_p, sid)
    (rep,) = result(c, sid)["reports"]
    assert (rep["review_state"], rep["auto_accept_eligible"]) == ("pending_review", False)


def test_stray_spaces_in_what_was_heard_dont_make_a_clean_check_a_mismatch(pclient, pg, store, org_p):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p, heard="pole  p one zero zero one is leaning ")
    assert "  " in transcript(c, sid).json()["transcript"]["segments"][0]["text"]
    r = submit(c, sid, "pole p one zero zero one is leaning")   # the phone's words, single-spaced
    assert r.status_code == 202, r.text


def test_a_repeated_submit_replays_and_a_second_check_is_refused(pclient, pg, store, org_p):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    first = submit(c, sid, HEARD, key="k-1")
    assert first.status_code == 202
    again = submit(c, sid, HEARD, key="k-1")
    assert again.status_code == 202 and again.headers["Idempotent-Replayed"] == "true"
    assert again.json() == first.json()
    assert submit(c, sid, HEARD).headers.get("Idempotent-Replayed") == "true"   # same body, no key: a retry
    r = submit(c, sid, SAID, [FIX], key="k-1")
    assert (r.status_code, r.json()["code"]) == (422, "idempotency_key_reused")
    r = submit(c, sid, SAID, [FIX], key="k-2")
    assert (r.status_code, r.json()["code"]) == (409, "already_verified")


@pytest.mark.parametrize("text, edits, code, pointer", [
    ("pole down", [], "verified_text_mismatch", None),
    (HEARD, [{**FIX, "to_word": 99}], "schema_invalid_fields", "/word_edits/0/to_word"),
    (HEARD, [{**FIX, "segment": 7}], "schema_invalid_fields", "/word_edits/0/segment"),
    (HEARD, [{"segment": 0, "from_word": 3, "to_word": 3, "text": " "}], "schema_invalid_fields", "/word_edits/0/text"),
    (HEARD, [FIX, {**FIX, "from_word": 12, "text": "x"}], "schema_invalid_fields", "/word_edits/1/from_word"),
])
def test_a_check_that_doesnt_add_up_is_422_and_changes_nothing(pclient, pg, store, org_p, text, edits, code,  # noqa: F811
                                                                pointer):
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    r = submit(c, sid, text, edits)
    assert (r.status_code, r.json()["code"]) == (422, code), r.text
    if pointer:
        assert r.json()["errors"][0]["pointer"] == pointer
    else:
        assert r.json()["expected"] == HEARD
    assert transcript(c, sid).json()["verification"]["status"] == "awaiting"


def test_after_the_wait_the_words_as_heard_are_used_once_and_marked_unverified(pclient, pg, store, org_p,  # noqa: F811
                                                                               superuser):
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p, "pole p one zero zero one is leaning")
    superuser.execute("UPDATE app.session_verification SET due_at = now() - interval '1 minute' WHERE session_id = %s",
                      (sid,))
    time_out(pg, store, org_p, sid)
    time_out(pg, store, org_p, sid)   # a redelivery does nothing
    assert transcript(c, sid).json()["verification"]["status"] == "timed_out"
    r = submit(c, sid, "pole p one zero zero one is leaning")
    assert (r.status_code, r.json()["code"]) == (409, "verify_timed_out")
    extract(pg, store, org_p, sid)
    extract(pg, store, org_p, sid)
    assert extract_runs(superuser, sid) == 1
    (rep,) = result(c, sid)["reports"]
    assert rep["transcript_verification"] == "unverified" and rep["auto_accept_eligible"] is False
    assert superuser.execute("SELECT 1 FROM app.audit_event WHERE subject = %s AND action = 'session.verify_timed_out'",
                             (sid,)).fetchone()


def test_a_timeout_run_early_comes_back_when_it_is_due(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    time_out(pg, store, org_p, sid)
    assert session(c, sid)["stage"] == "verify"
    assert queued(superuser, sid) == ["fv:verify_timeout", "fv:verify_timeout"]


def test_the_timeout_after_a_check_does_nothing(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    assert submit(c, sid, HEARD).status_code == 202
    superuser.execute("UPDATE app.session_verification SET due_at = now() - interval '1 minute' WHERE session_id = %s",
                      (sid,))
    time_out(pg, store, org_p, sid)
    assert transcript(c, sid).json()["verification"]["mode"] == "scouter"


def test_an_urgent_session_is_extracted_at_once_and_made_again_from_the_check(pclient, pg, store, org_p,  # noqa: F811
                                                                              superuser):
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p, HEARD, urgent=True)
    assert session(c, sid)["stage"] == "extract" and "fv:verify_timeout" not in queued(superuser, sid)
    assert transcript(c, sid).json()["verification"] == {
        "status": "pending_after", "due_at": None, "mode": None, "submitted_at": None, "photo_ids": []}
    extract(pg, store, org_p, sid)
    (rep,) = result(c, sid)["reports"]
    assert rep["transcript_verification"] == "pending" and rep["urgent"] is True
    r = submit(c, sid, SAID, [FIX])
    assert r.status_code == 202 and r.json()["verification"]["mode"] == "urgent_after"
    assert "fv:reextract" in queued(superuser, sid)
    reextract(pg, store, org_p, sid, user_id(superuser, sid), "verify")
    reextract(pg, store, org_p, sid, user_id(superuser, sid), "verify")   # one run per cause
    bundle = result(c, sid)
    (again,) = bundle["reports"]
    assert again["id"] == rep["id"] and again["version"] == rep["version"] + 1
    assert again["transcript_verification"] == "verified" and again["urgent"] is True
    assert bundle["transcript"]["segments"][0]["text"] == SAID
    assert any(m.get("code") == "XARM8" for m in again["fields"].get("materials") or []), again["fields"]
    (raw,) = superuser.execute("SELECT request FROM app.report_revision WHERE report_id = %s ORDER BY version DESC "
                               "LIMIT 1", (rep["id"],)).fetchone()
    assert raw["rerun"] == "extract" and raw["cause"] == "verify"


def test_a_safety_hazard_heard_is_not_held_for_the_check(pclient, pg, store, org_p):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p, "wire down at pole p one zero zero one and it's sparking")
    assert session(c, sid)["stage"] == "extract"
    assert transcript(c, sid).json()["verification"]["status"] == "pending_after"


def test_fixing_words_on_a_report_makes_it_again_but_keeps_what_a_person_set(pclient, pg, store, org_p,  # noqa: F811
                                                                             superuser):
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p, "pole p one zero zero one is leaning on circuit twelve")
    assert submit(c, sid, "pole p one zero zero one is leaning on circuit twelve").status_code == 202
    extract(pg, store, org_p, sid)
    bundle = result(c, sid)
    (rep,) = bundle["reports"]
    r = revise(c, rep["id"], rep["version"], {"op": "set_field", "path": "/title", "value": "Leaning pole by the creek"})
    assert r.status_code == 202, r.text
    r = revise(c, rep["id"], rep["version"] + 1,
               {"op": "fix_words", "transcript_id": bundle["transcript"]["id"], "segment": 0, "from_word": 7,
                "to_word": 8, "text": "down"})
    assert r.status_code == 202, r.text
    (rev_id,) = superuser.execute("SELECT id FROM app.report_revision WHERE report_id = %s ORDER BY version DESC "
                                  "LIMIT 1", (rep["id"],)).fetchone()
    assert "fv:reextract" in queued(superuser, sid)
    reextract(pg, store, org_p, sid, user_id(superuser, sid), str(rev_id))
    (again,) = result(c, sid)["reports"]
    assert again["version"] == rep["version"] + 3
    assert again["title"] == "Leaning pole by the creek"   # what the person set stays
    assert again["fields"].get("hazard") != rep["fields"].get("hazard"), (rep["fields"], again["fields"])


def test_only_the_scouter_checks_and_other_orgs_see_nothing(pclient, pg, store, org_p):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    other = Caller(pclient, org="P")
    assert submit(other, sid, HEARD).status_code == 404
    assert transcript(other, sid).status_code == 404   # RLS: workers see only their own
    assert transcript(Caller(pclient, org="A"), sid).status_code == 404
    sup = Caller(pclient, org="P", roles=("supervisor",))
    assert transcript(sup, sid).status_code == 200      # a supervisor reads it
    assert submit(sup, sid, HEARD).status_code == 404   # but the check is the scouter's
    assert transcript(c, sid).json()["verification"]["status"] == "awaiting"


def test_nothing_to_check_before_speech_recognition_or_after_abandon(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = finished_session(c, audio())
    r = transcript(c, sid)
    assert (r.status_code, r.json()["code"]) == (409, "not_transcribed")
    assert (submit(c, sid, HEARD).json()["code"]) == "not_awaiting_verify"
    sid = transcribed(c, pg, store, org_p)
    superuser.execute("UPDATE app.session SET state = 'abandoned' WHERE id = %s", (sid,))
    r = submit(c, sid, HEARD)
    assert (r.status_code, r.json()["code"]) == (409, "not_awaiting_verify")
    superuser.execute("UPDATE app.session_verification SET due_at = now() - interval '1 minute' WHERE session_id = %s",
                      (sid,))
    time_out(pg, store, org_p, sid)
    assert transcript(c, sid).json()["verification"]["status"] == "awaiting" and extract_runs(superuser, sid) == 0


def test_photos_kept_must_be_the_scouters_own_from_the_session(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    sid = transcribed(c, pg, store, org_p)
    other_sid = finished_session(c, audio())
    mine = photo_put(c, device_of(superuser, sid), session_id=sid)
    assert mine.status_code == 201, mine.text
    elsewhere = photo_put(c, device_of(superuser, other_sid), session_id=other_sid)
    assert elsewhere.status_code == 201, elsewhere.text
    r = submit(c, sid, HEARD, photos=[mine.json()["id"], elsewhere.json()["id"], ulid()])
    assert (r.status_code, r.json()["code"]) == (422, "unknown_photo")
    assert sorted(e["pointer"] for e in r.json()["errors"]) == ["/photo_ids/1", "/photo_ids/2"]
    r = submit(c, sid, HEARD, photos=[mine.json()["id"]])
    assert r.status_code == 202 and r.json()["verification"]["photo_ids"] == [mine.json()["id"]]


def test_an_org_that_turns_the_check_off_extracts_at_once(pclient, pg, store, org_p, superuser):  # noqa: F811
    c = Caller(pclient, org="P")
    set_tenant("org-p", pg["migrate"], {"verify_required": False})
    try:
        sid = transcribed(c, pg, store, org_p)
    finally:
        set_tenant("org-p", pg["migrate"], {"verify_required": True})
    assert session(c, sid)["stage"] == "extract" and queued(superuser, sid) == ["fv:extract"]
    assert transcript(c, sid).json()["verification"]["status"] == "not_required"
    extract(pg, store, org_p, sid)
    (rep,) = result(c, sid)["reports"]
    assert "transcript_verification" not in rep
