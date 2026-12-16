"""The phone's draft transcript, `draft.json` (plan 13 T5.17): stored with the session, never extracted from."""

from __future__ import annotations

import hashlib
import json

import pytest

from .conftest import EXAMPLE, Caller, digest, events_ndjson, flac, manifest
from .test_api import conforms, finalize, open_session, put_chunk, put_events
from .test_reports import result


def draft_for(sid: str, **changes) -> bytes:
    d = json.loads((EXAMPLE / "draft.json").read_text())
    d.update(session_id=sid, **changes)
    return (json.dumps(d) + "\n").encode()


def with_draft(m: dict, body: bytes | None) -> dict:
    files = {k: v for k, v in m["files"].items() if k != "draft"}
    if body is not None:
        files["draft"] = {"name": "draft.json", "bytes": len(body), "sha256": hashlib.sha256(body).hexdigest()}
    return {**m, "files": files}


def put_draft(c: Caller, sid: str, body: bytes, *, digest_of: bytes | None = None, content_type="application/json",
              creds="upload"):
    h = {**getattr(c, creds), "Repr-Digest": digest(digest_of if digest_of is not None else body),
         "Content-Type": content_type}
    return c.client.put(f"/api/v1/sessions/{sid}/draft", content=body, headers=h)


def uploaded(c: Caller, draft: bool = True):
    """An open session with its chunk and events stored, the manifest (listing a draft or not) and the draft."""
    sid, opened, _ = open_session(c)
    chunk = flac("a")
    assert put_chunk(c, sid, 1, chunk).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    body = draft_for(sid)
    return sid, with_draft(manifest(opened, [chunk], events_ndjson()), body if draft else None), body


def test_draft_before_finalize_is_stored_then_duplicate(worker, superuser, store):
    sid, m, body = uploaded(worker)
    r = put_draft(worker, sid, body)
    assert r.status_code == 201, r.text
    conforms(r.json(), "DraftReceipt")
    assert r.json()["status"] == "stored" and r.json()["words"] == 14
    assert r.json()["sha256"] == hashlib.sha256(body).hexdigest()

    again = put_draft(worker, sid, body)
    assert again.status_code == 200 and again.json()["status"] == "duplicate"
    other = put_draft(worker, sid, draft_for(sid, text="something else"))
    assert other.status_code == 409 and other.json()["code"] == "chunk_digest_mismatch"

    row = superuser.execute("SELECT * FROM app.session_draft WHERE session_id = %s", (sid,)).fetchone()
    assert row is not None
    assert store.objects[row[2]] == body  # the phone's bytes, as sent

    done = finalize(worker, sid, m)
    assert done.status_code == 200, done.text
    assert put_draft(worker, sid, body).status_code == 200  # a late repeat is still a duplicate


def test_the_draft_never_holds_up_the_receipt(worker):
    """Listed in the manifest but not sent (lost, or the phone gave up): the session completes anyway."""
    sid, m, body = uploaded(worker)
    r = finalize(worker, sid, m)
    assert r.status_code == 200 and r.json()["receipt"] is not None
    assert put_draft(worker, sid, body).status_code == 201  # and it can still follow


@pytest.mark.parametrize("case", ["unlisted", "other_digest"])
def test_after_finalize_only_the_listed_draft_is_accepted(worker, case):
    sid, m, body = uploaded(worker, draft=case != "unlisted")
    if case == "other_digest":
        m = with_draft(m, draft_for(sid, text="another"))
    assert finalize(worker, sid, m).status_code == 200
    r = put_draft(worker, sid, body)
    assert r.status_code == 409 and r.json()["code"] == "session_conflict"


@pytest.mark.parametrize("listed", ["none", "another"])
def test_a_draft_the_signed_manifest_disowns_is_dropped_at_finalize(worker, superuser, store, listed):
    """Red team: a draft sent before the phone's (by anyone holding the upload token) used to make every
    finalize 409. The signed manifest is the authority: finalize deletes the stored draft, completes the
    session, and the phone's own draft can follow."""
    sid, m, body = uploaded(worker)
    planted = draft_for(sid, text="planted words")
    assert put_draft(worker, sid, planted).status_code == 201
    assert put_draft(worker, sid, body).status_code == 409  # the phone's own is refused for now
    signed = with_draft(m, None) if listed == "none" else m
    r = finalize(worker, sid, signed)
    assert r.status_code == 200 and r.json()["receipt"] is not None, r.text
    assert planted not in store.objects.values()
    assert superuser.execute("SELECT count(*) FROM app.session_draft WHERE session_id = %s", (sid,)).fetchone()[0] == 0
    detail = superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'session.draft_dropped' "
                               "AND subject = %s", (sid,)).fetchone()[0]
    assert detail["sha256"] == hashlib.sha256(planted).hexdigest()
    r = put_draft(worker, sid, body)
    assert r.status_code == (201 if listed == "another" else 409)  # only the listed draft may follow


@pytest.mark.parametrize("change, status, code", [
    (lambda sid, b: (b, b"x", "application/json"), 422, "digest_mismatch"),
    (lambda sid, b: (b, b, "text/plain"), 415, "unsupported_media_type"),
    (lambda sid, b: ((s := draft_for("01JF3Z8Q4K7M2N5P8R1S3T6V9W")), s, "application/json"), 422, "schema_invalid_fields"),
    (lambda sid, b: ((s := draft_for(sid, words=[{"w": "", "start_ms": 0, "end_ms": 1}])), s, "application/json"),
     422, "schema_invalid_fields"),
    (lambda sid, b: (b"not json", b"not json", "application/json"), 422, "schema_invalid_fields"),
])
def test_draft_body_checks(worker, change, status, code):
    sid, _, body = uploaded(worker)
    sent, of, ct = change(sid, body)
    r = put_draft(worker, sid, sent, digest_of=of, content_type=ct)
    assert (r.status_code, r.json()["code"]) == (status, code), r.text


def test_draft_too_large_is_413(worker):
    sid, _, _ = uploaded(worker)
    big = b"x" * (2 * 1024 * 1024 + 1)
    assert put_draft(worker, sid, big).status_code == 413


def test_a_hardened_session_gets_no_plaintext_draft(worker, superuser):
    sid, _, body = uploaded(worker)
    superuser.execute("UPDATE app.audio_chunk SET encrypted = true WHERE session_id = %s", (sid,))
    r = put_draft(worker, sid, body)
    assert r.status_code == 409 and r.json()["code"] == "session_conflict"


def test_only_the_sessions_own_worker_sends_its_draft(worker, client):
    sid, _, body = uploaded(worker)
    assert put_draft(Caller(client), sid, body).status_code == 404


def test_the_draft_is_not_used_for_the_result(stub_client):
    """The server never extracts from the draft: the result's transcript is the server's own."""
    c = Caller(stub_client)
    sid, m, _ = uploaded(c)
    marker = draft_for(sid, text="draft only words", words=[{"w": "draft", "start_ms": 0, "end_ms": 300}])
    assert put_draft(c, sid, marker).status_code == 201
    assert finalize(c, sid, with_draft(m, marker)).status_code == 200
    r = result(c, sid, "hazard-pin")
    assert r.status_code == 200, r.text
    assert "draft only" not in json.dumps(r.json())
    assert r.json()["transcript"]["segments"][0]["text"].startswith("tree fell on the lines")
