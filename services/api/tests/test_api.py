"""Upload protocol scenarios against the real app and Postgres (09 §9 "API contract" (4), plan 13 T2.4)."""

from __future__ import annotations

import hashlib
import json
import time

import psycopg
import pytest
import yaml
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

from fastapi.testclient import TestClient

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.db import SET_CTX_SQL
from fieldvoice_api.digest import jcs
from fieldvoice_api.main import create_app

from .conftest import (SCHEMAS, URGENT_LIMIT, Caller, digest, events_ndjson, flac, jwks, make_settings, manifest,
                       mint, open_body,
                       receipt_payload, registration, ulid)
from .test_contract import spec_operations

SPEC = yaml.safe_load((SCHEMAS / "openapi.yaml").read_text())


# openapi.yaml points at the review bundle schema beside it (`./review-bundle.schema.json#/$defs/point`).
SPEC_BASE = "file:///schemas/openapi.yaml"
SPEC_REFS = Registry().with_resource(
    "file:///schemas/review-bundle.schema.json",
    Resource.from_contents(json.loads((SCHEMAS / "review-bundle.schema.json").read_text())))


def conforms(body, component: str) -> None:
    """Response bodies match their openapi.yaml component schema."""
    Draft202012Validator({"$id": SPEC_BASE, "$ref": f"#/components/schemas/{component}",
                          "components": SPEC["components"]}, registry=SPEC_REFS).validate(body)


def err(r) -> tuple[int, str]:
    return r.status_code, r.json()["code"]


def put_chunk(c: Caller, sid: str, seq: int, data: bytes, *, headers=None, digest_of: bytes | None = None,
              creds="upload"):
    h = {**getattr(c, creds), "Repr-Digest": digest(digest_of if digest_of is not None else data),
         "X-Chunk-Offset-Ms": str((seq - 1) * 30000), "X-Chunk-Duration-Ms": "30000", "Content-Type": "audio/flac"}
    h.update(headers or {})
    return c.client.put(f"/api/v1/sessions/{sid}/chunks/{seq}", content=data, headers=h)


def put_events(c: Caller, sid: str, part: int, data: bytes, digest_of: bytes | None = None):
    h = {**c.upload, "Repr-Digest": digest(digest_of if digest_of is not None else data),
         "Content-Type": "application/x-ndjson"}
    return c.client.put(f"/api/v1/sessions/{sid}/events/{part}", content=data, headers=h)


def open_session(c: Caller, device: str | None = None, urgent: bool = False, sid: str | None = None):
    sid = sid or ulid()
    body = open_body(sid, device or c.enrol(), urgent, user_id=c.sub)
    r = c.client.put(f"/api/v1/sessions/{sid}", headers=c.upload, json=body)
    return sid, body, r


def finalize(c: Caller, sid: str, m: dict, parts: int = 1, jws: str | None = None):
    body = {"manifest": m, "manifest_jws": jws or c.sign(m), "events_parts": parts}
    return c.client.post(f"/api/v1/sessions/{sid}/finalize", headers=c.upload, json=body)


# ---- session open --------------------------------------------------------------------------------

def test_open_is_idempotent_and_immutable(worker):
    sid, body, r = open_session(worker)
    assert r.status_code == 201, r.text
    conforms(r.json(), "Session")
    assert r.json()["state"] == "receiving" and r.json()["urgent"] is False

    again = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body)
    assert again.status_code == 200 and again.json()["id"] == sid

    changed = {**body, "tool": {**body["tool"], "id": "other-tool"}}
    r = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=changed)
    assert (r.status_code, r.json()["code"]) == (409, "session_conflict")
    assert r.headers["content-type"] == "application/problem+json"

    # mutable fields (e.g. locale) may change on a retry
    assert worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload,
                             json={**body, "locale": "en-GB"}).status_code == 200


def test_open_rejects_bad_bodies(worker):
    device = worker.enrol()
    sid = ulid()
    body = open_body(sid, device, user_id=worker.sub)
    r = worker.client.put(f"/api/v1/sessions/{ulid()}", headers=worker.upload, json=body)
    assert (r.status_code, r.json()["code"]) == (400, "invalid_request")  # path id != body id
    del body["start"]
    r = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body)
    assert r.status_code == 400 and any(e["pointer"].startswith("/start") for e in r.json()["errors"])
    assert worker.client.put("/api/v1/sessions/not-a-ulid", headers=worker.upload, json=body).status_code == 400
    someone_else = open_body(sid, device, user_id="another-users-subject")
    r = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=someone_else)
    assert (r.status_code, r.json()["code"]) == (422, "schema_invalid_fields")


def test_open_needs_a_device_the_caller_enrolled(client, worker):
    other = Caller(client)
    their_device = other.enrol()
    for device in (their_device, "dev_7Q2", "00000000-0000-0000-0000-000000000000"):
        sid, _, r = open_session(worker, device=device)
        assert (r.status_code, r.json()["code"]) == (403, "device_not_owned")


# ---- chunks ----------------------------------------------------------------------------------

def test_chunk_stored_then_duplicate_then_conflict(worker, store):
    sid, _, _ = open_session(worker)
    data = flac("one")
    r = put_chunk(worker, sid, 1, data)
    assert r.status_code == 201, r.text
    conforms(r.json(), "ChunkReceipt")
    assert r.json()["status"] == "stored" and r.json()["sha256"] == hashlib.sha256(data).hexdigest()
    [key] = [k for k in store.objects if f"/s/{sid}/audio/00001-" in k]
    assert store.objects[key] == data
    assert key.endswith(f"-{hashlib.sha256(data).hexdigest()}.flac")  # the whole digest, not a prefix

    dup = put_chunk(worker, sid, 1, data)
    assert dup.status_code == 200 and dup.json()["status"] == "duplicate"

    other = put_chunk(worker, sid, 1, flac("two"))
    assert (other.status_code, other.json()["code"]) == (409, "chunk_digest_mismatch")
    assert store.objects[key] == data  # stored evidence is never overwritten

    head = worker.client.head(f"/api/v1/sessions/{sid}/chunks/1", headers=worker.upload)
    assert head.status_code == 200 and head.headers["repr-digest"] == digest(data)
    assert worker.client.head(f"/api/v1/sessions/{sid}/chunks/2", headers=worker.upload).status_code == 404


def test_chunk_digest_mismatch_is_422_and_stores_nothing(worker, store):
    sid, _, _ = open_session(worker)
    r = put_chunk(worker, sid, 1, flac("body"), digest_of=flac("something else"))
    assert (r.status_code, r.json()["code"]) == (422, "digest_mismatch")
    assert not [k for k in store.objects if f"/s/{sid}/" in k]
    assert put_chunk(worker, sid, 1, flac("body")).status_code == 201  # the seq is still free


def test_chunk_too_large_is_413(worker):
    sid, _, _ = open_session(worker)
    big = b"fLaC" + b"\0" * (8 * 1024 * 1024 - 3)
    r = put_chunk(worker, sid, 1, big)
    assert (r.status_code, r.json()["code"]) == (413, "payload_too_large")


@pytest.mark.parametrize("change, status, code", [
    ({"Content-Type": "audio/wav"}, 415, "unsupported_media_type"),
    ({"Repr-Digest": "md5=:AAAA:"}, 400, "invalid_request"),
    ({"X-Chunk-Offset-Ms": "-1"}, 400, "invalid_request"),
])
def test_chunk_header_checks(worker, change, status, code):
    sid, _, _ = open_session(worker)
    r = put_chunk(worker, sid, 1, flac("x"), headers=change)
    assert (r.status_code, r.json()["code"]) == (status, code)


def test_chunk_that_is_not_flac_is_415(worker):
    sid, _, _ = open_session(worker)
    r = put_chunk(worker, sid, 1, b"RIFF....WAVE")
    assert (r.status_code, r.json()["code"]) == (415, "unsupported_media_type")


def test_chunk_for_a_session_never_opened_is_404(worker):
    r = put_chunk(worker, ulid(), 1, flac("x"))
    assert (r.status_code, r.json()["code"]) == (404, "not_found")


# ---- events ----------------------------------------------------------------------------------

def test_event_part_stored_duplicate_conflict_and_rows(worker, superuser):
    sid, body, _ = open_session(worker)
    data = events_ndjson()
    r = put_events(worker, sid, 1, data)
    assert r.status_code == 201, r.text
    conforms(r.json(), "PartReceipt")
    assert put_events(worker, sid, 1, data).json()["status"] == "duplicate"
    assert put_events(worker, sid, 1, data + b"\n{}").status_code == 409
    q = "SELECT count(*) FROM app.context_event WHERE session_id = %s"
    # unsigned on arrival: no context events until the parts match the signed manifest
    assert superuser.execute(q, (sid,)).fetchone()[0] == 0
    assert put_chunk(worker, sid, 1, flac("x")).status_code == 201
    assert finalize(worker, sid, manifest(body, [flac("x")], data)).status_code == 200
    rows = superuser.execute(
        "SELECT kind, ST_X(geom::geometry) AS lon FROM app.context_event WHERE session_id = %s ORDER BY t_mono_ns",
        (sid,)).fetchall()
    n_lines = len([line for line in data.splitlines() if line.strip()])
    assert len(rows) == n_lines
    assert any(kind == "location" and lon is not None for kind, lon in rows)


def put_partial(c: Caller, sid: str, data: bytes):
    h = {**c.upload, "Repr-Digest": digest(data), "Content-Type": "application/x-ndjson"}
    return c.client.put(f"/api/v1/sessions/{sid}/partial-events", content=data, headers=h)


def test_partial_events_replace_while_recording_and_parts_do_not_duplicate_them(worker, superuser, store):
    """T3.6: an urgent session's events so far go up before the seal; the sealed parts add only what's new."""
    sid, _, _ = open_session(worker, urgent=True)
    lines = events_ndjson().splitlines(keepends=True)
    first = b"".join(lines[:2])
    r = put_partial(worker, sid, first)
    assert r.status_code == 200, r.text
    conforms(r.json(), "PartialEventsReceipt")
    assert r.json()["events"] == 2
    count = "SELECT count(*) FROM app.context_event WHERE session_id = %s"
    assert superuser.execute(count, (sid,)).fetchone()[0] == 2
    # a later copy replaces the stored object and adds only the new lines
    assert put_partial(worker, sid, events_ndjson()).status_code == 200
    assert superuser.execute(count, (sid,)).fetchone()[0] == len([x for x in lines if x.strip()])
    assert any(k.endswith("/events/partial.jsonl") and store.objects[k] == events_ndjson() for k in store.objects)
    # the sealed part repeats them: no duplicates
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201
    assert superuser.execute(count, (sid,)).fetchone()[0] == len([x for x in lines if x.strip()])


def test_partial_events_checks(worker):
    data = events_ndjson()
    plain, _, _ = open_session(worker)
    r = put_partial(worker, plain, data)
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition"), "partial events are for urgent sessions"
    sid, body, _ = open_session(worker, urgent=True)
    bad = worker.client.put(f"/api/v1/sessions/{sid}/partial-events", content=data,
                            headers={**worker.upload, "Repr-Digest": digest(b"x"), "Content-Type": "application/x-ndjson"})
    assert (bad.status_code, bad.json()["code"]) == (422, "digest_mismatch")
    assert put_partial(worker, sid, b'{"nope": 1}\n').status_code == 422
    assert put_partial(worker, ulid(), data).status_code == 404
    # after finalize the sealed parts are the record: no more partial copies
    finalize(worker, sid, manifest(body, [flac("x")]))
    r = put_partial(worker, sid, data)
    assert (r.status_code, r.json()["code"]) == (409, "invalid_transition")


def test_a_forged_event_part_is_dropped_and_the_phones_own_is_asked_for(worker, superuser, store):
    """Red team: a part sent before the phone's (by anyone holding the upload token) is not trusted. The
    signed manifest names the real events.jsonl, so finalize stores no forged location, drops the part,
    and asks the phone for its own (202), which then completes the session."""
    sid, body, _ = open_session(worker)
    real = events_ndjson()
    forged = b"".join(real.splitlines(keepends=True)[:-1])  # valid events, one dropped
    assert put_events(worker, sid, 1, forged).status_code == 201
    assert put_events(worker, sid, 1, real).status_code == 409  # the phone's own part is refused for now
    assert put_chunk(worker, sid, 1, flac("x")).status_code == 201
    m = manifest(body, [flac("x")], real)
    r = finalize(worker, sid, m)
    assert r.status_code == 202 and r.json()["session"]["missing_event_parts"] == [1]
    assert superuser.execute("SELECT count(*) FROM app.context_event WHERE session_id = %s", (sid,)).fetchone()[0] == 0
    assert not any("/events/" in k and store.objects[k] == forged for k in store.objects), "the forged object is gone"
    detail = superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'session.event_parts_dropped' "
                               "AND subject = %s", (sid,)).fetchone()[0]
    assert detail["parts"] == [{"part": 1, "sha256": hashlib.sha256(forged).hexdigest()}]
    assert put_events(worker, sid, 1, real).status_code == 201
    r = finalize(worker, sid, m)
    assert r.status_code == 200 and r.json()["receipt"] is not None
    assert superuser.execute("SELECT count(*) FROM app.context_event WHERE session_id = %s", (sid,)).fetchone()[0] > 0


def test_an_extra_event_part_is_dropped(worker, superuser):
    sid, body, _ = open_session(worker)
    real = events_ndjson()
    assert put_events(worker, sid, 1, real).status_code == 201
    assert put_events(worker, sid, 2, real).status_code == 201  # the manifest will declare one part
    assert put_chunk(worker, sid, 1, flac("x")).status_code == 201
    r = finalize(worker, sid, manifest(body, [flac("x")], real))
    assert r.status_code == 200, r.json()
    assert superuser.execute("SELECT array_agg(part) FROM app.session_events_part WHERE session_id = %s",
                             (sid,)).fetchone()[0] == [1]


def test_event_parts_that_never_match_are_an_error_after_three_resets(worker, superuser):
    sid, body, _ = open_session(worker)
    real = events_ndjson()
    wrong = b"".join(real.splitlines(keepends=True)[:-1])
    assert put_chunk(worker, sid, 1, flac("x")).status_code == 201
    m = manifest(body, [flac("x")], real)
    for _ in range(3):
        assert put_events(worker, sid, 1, wrong).status_code == 201
        assert finalize(worker, sid, m).status_code == 202
    assert put_events(worker, sid, 1, wrong).status_code == 201
    r = finalize(worker, sid, m)
    assert (r.status_code, r.json()["code"]) == (409, "events_digest_mismatch")
    assert superuser.execute("SELECT completed_at FROM app.session WHERE id = %s", (sid,)).fetchone()[0] is None


def test_invalid_events_are_422_with_pointers(worker):
    sid, _, _ = open_session(worker)
    bad = b'{"v":1,"seq":0,"t_mono_ns":1,"boot":0,"type":"location","lat":95,"lon":0,"provider":"gps"}\n'
    r = put_events(worker, sid, 1, bad)
    assert (r.status_code, r.json()["code"]) == (422, "schema_invalid_fields")
    assert r.json()["errors"][0]["pointer"].startswith("/1/")
    r = put_events(worker, sid, 1, bad, digest_of=b"other")
    assert (r.status_code, r.json()["code"]) == (422, "digest_mismatch")


# ---- finalize --------------------------------------------------------------------------------

def test_chunks_upload_while_recording_then_finalize_is_complete(worker):
    """The hazard fast path (T3.6): open at start, chunks before the manifest exists, then finalize."""
    sid, opened, _ = open_session(worker)
    chunks = [flac("a"), flac("b")]
    for i, c in enumerate(chunks, start=1):
        assert put_chunk(worker, sid, i, c).status_code == 201
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201

    m = manifest(opened, chunks, events_ndjson())
    r = finalize(worker, sid, m)
    assert r.status_code == 200, r.text
    body = r.json()
    conforms(body, "FinalizeResponse")
    assert body["session"]["state"] == "queued" and body["session"]["missing"] == []
    rc = body["receipt"]
    signed = receipt_payload(rc, worker.receipt_key)  # T5.4: signed with the key pinned at enrolment
    assert signed == {k: v for k, v in rc.items() if k not in ("jws", "endorsements")}
    assert rc["manifest_sha256"] == hashlib.sha256(jcs(m)).hexdigest()
    assert rc["chunks"] == [{"seq": i, "sha256": hashlib.sha256(c).hexdigest()} for i, c in enumerate(chunks, 1)]

    again = finalize(worker, sid, m)  # idempotent: the same receipt, signed again
    assert again.status_code == 200 and receipt_payload(again.json()["receipt"], worker.receipt_key) == signed
    assert put_chunk(worker, sid, 1, chunks[0]).status_code == 200  # late duplicate still fine


def test_finalize_with_missing_parts_is_202_until_they_arrive(worker):
    sid, opened, _ = open_session(worker)
    chunks = [flac("a"), flac("b"), flac("c")]
    put_chunk(worker, sid, 1, chunks[0])
    m = manifest(opened, chunks, events_ndjson())

    r = finalize(worker, sid, m)
    assert r.status_code == 202, r.text
    conforms(r.json(), "FinalizeResponse")
    s = r.json()["session"]
    assert (s["missing"], s["missing_event_parts"], s["chunks_expected"]) == ([2, 3], [1], 3)
    assert r.json()["receipt"] is None and s["state"] == "receiving"

    put_chunk(worker, sid, 3, chunks[2])
    put_chunk(worker, sid, 2, chunks[1])  # out of order is fine
    assert worker.client.get(f"/api/v1/sessions/{sid}", headers=worker.read).json()["missing_event_parts"] == [1]
    put_events(worker, sid, 1, events_ndjson())
    s = worker.client.get(f"/api/v1/sessions/{sid}", headers=worker.read).json()
    assert s["state"] == "queued" and s["missing"] == [] and s["chunks_received"] == 3

    done = finalize(worker, sid, m)
    assert done.status_code == 200 and done.json()["receipt"]["stored_at"]


def test_finalize_conflicts(worker):
    sid, opened, _ = open_session(worker)
    put_chunk(worker, sid, 1, flac("a"))

    # the manifest must agree with the open body's immutable fields
    wrong = manifest({**opened, "start": {**opened["start"], "frame": 1}}, [flac("a")])
    assert finalize(worker, sid, wrong).json()["code"] == "session_conflict"
    # seqs must be 1..n
    gap = manifest(opened, [flac("a"), flac("b")])
    gap["audio"]["chunks"][1]["seq"] = 3
    assert (finalize(worker, sid, gap).status_code, finalize(worker, sid, gap).json()["code"]) == \
        (422, "schema_invalid_fields")
    # a manifest for another session
    other = manifest({**opened, "session_id": ulid()}, [flac("a")])
    assert finalize(worker, sid, other).status_code in (409, 422)

    good = manifest(opened, [flac("a"), flac("b")])
    assert finalize(worker, sid, good).status_code == 202
    # after the first finalize, the manifest is fixed
    changed = {**good, "duration_ms": 1}
    assert finalize(worker, sid, changed).json()["code"] == "session_conflict"
    # chunks must now match the sealed manifest
    assert put_chunk(worker, sid, 2, flac("other")).json()["code"] == "chunk_digest_mismatch"
    assert put_chunk(worker, sid, 3, flac("c")).json()["code"] == "session_conflict"
    assert put_chunk(worker, sid, 2, flac("b")).status_code == 201


def test_a_squatted_chunk_is_replaced_once_the_signed_manifest_arrives(worker, store, superuser):
    """Someone with the upload token stores chunks first (contract §4). The phone's PUT gets 409; its
    signed manifest then disowns them, the server drops them, and the phone's own chunks go in."""
    sid, opened, _ = open_session(worker)
    assert put_chunk(worker, sid, 1, flac("squatted")).status_code == 201
    assert put_chunk(worker, sid, 7, flac("beyond the manifest")).status_code == 201
    assert err(put_chunk(worker, sid, 1, flac("phone"))) == (409, "chunk_digest_mismatch")
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201

    m = manifest(opened, [flac("phone")], events_ndjson())
    r = finalize(worker, sid, m)
    assert r.status_code == 202, r.text
    assert r.json()["session"]["missing"] == [1] and r.json()["receipt"] is None
    assert not any(f"/s/{sid}/audio/" in k for k in store.objects)  # objects gone with their rows
    dropped = superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'session.chunks_dropped' "
                                "AND subject = %s", (sid,)).fetchone()[0]
    assert [c["seq"] for c in dropped["chunks"]] == [1, 7]

    assert put_chunk(worker, sid, 1, flac("phone")).status_code == 201
    r = finalize(worker, sid, m)
    assert r.status_code == 200 and r.json()["receipt"], r.text


def test_a_matching_chunk_can_never_be_deleted(worker, superuser):
    """The ledger's DELETE policy: only what the manifest disowns, and only before completion."""
    sid, opened, _ = open_session(worker)
    assert put_chunk(worker, sid, 1, flac("a")).status_code == 201
    assert finalize(worker, sid, manifest(opened, [flac("a"), flac("b")])).status_code == 202
    org = superuser.execute("SELECT org_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0]
    with psycopg.connect(worker.client.app.state.settings.database_url) as conn, conn.transaction():
        conn.execute(SET_CTX_SQL, (str(org), "", "supervisor", "test"))  # as fv_app, in the right org
        assert conn.execute("DELETE FROM app.audio_chunk WHERE session_id = %s", (sid,)).rowcount == 0


def test_finalize_body_must_be_valid(worker):
    sid, opened, _ = open_session(worker)
    m = manifest(opened, [flac("a")])
    del m["end"]
    r = finalize(worker, sid, m)
    assert (r.status_code, r.json()["code"]) == (400, "invalid_request")
    r = worker.client.post(f"/api/v1/sessions/{sid}/finalize", headers=worker.upload,
                           json={"manifest": (m := manifest(opened, [flac("a")])), "manifest_jws": worker.sign(m),
                                 "events_parts": 0, "chunk_count": 1})
    assert r.status_code == 400  # unknown fields are refused


# ---- result ----------------------------------------------------------------------------------

def test_result_says_not_ready_with_a_valid_review_bundle(worker):
    sid, _, _ = open_session(worker)
    r = worker.client.get(f"/api/v1/sessions/{sid}/result", headers=worker.read)
    assert r.status_code == 200
    schema = json.loads((SCHEMAS / "review-bundle.schema.json").read_text())
    Draft202012Validator(schema).validate(r.json())
    assert r.json()["session"]["state"] == "receiving" and r.json()["reports"] == []
    assert r.json()["session"]["poll_after_s"] >= 1


# ---- credentials (12 R5) ---------------------------------------------------------------------

# The phone's two slots exactly as the dev realm issues them (plan 13 T2.5; checked against Keycloak 26.8.2):
# the read slot asks for `openid read organization`, the upload slot for `upload organization offline_access`.
# A refresh that asks the upload slot's refresh token for `read` silently drops it, leaving `organization`.
UPLOAD_SLOT_SCOPES = ("upload", "offline_access upload organization")
DOWNSCOPED_ONLY = "organization"

# Every operation whose OpenAPI `security` does not list `upload` is a read endpoint. Derived from the spec,
# so a new read operation is covered without editing this test. Unauthenticated ones (`security: []`, only
# the attestation challenge, T5.3) need no token at all.
AUTHENTICATED = {op: v for op, v in spec_operations().items() if v[2]}
READ_ONLY_OPERATIONS = {op: (m, p) for op, (m, p, scopes) in AUTHENTICATED.items() if "upload" not in scopes}
READ_BODIES = {
    "registerDevice": lambda: registration(),
    "putPushToken": lambda: {"fcm_token": "t"},
    "putScouterState": lambda: {"state": "available", "at": "2026-12-23T12:00:00Z"},
    "confirmReport": lambda: {"action": "confirm", "channel": "voice"},
    "reviseReport": lambda: {"ops": []},
    "postSupportTicket": lambda: json.loads((SCHEMAS / "examples" / "support-ticket.json").read_text()),
    "createHazardFlag": lambda: {"hazard_type": "flooding", "severity": "low",
                                 "point": {"type": "Point", "coordinates": [-100.0, 35.0]}, "confirm_new": True},
    "transitionHazardFlag": lambda: {"to": "in_progress"},
    "createDataImport": lambda: {"kind": "assets", "source": "gis", "filename": "a.geojson",
                                 "mapping": {"external_id": "ID", "asset_type_value": "pole"}},
}
READ_BODIES["putDataImportFile"] = lambda: None   # the file is the raw body; an empty one is a 400
READ_BODIES["createFaultLink"] = lambda: {"a": "flt_" + "0" * 32, "b": "flt_" + "1" * 32, "kind": "related"}
READ_BODIES["confirmFaultLink"] = READ_BODIES["rejectFaultLink"] = READ_BODIES["splitFaultGroup"] = lambda: {}
READ_BODIES["askDigestDraft"] = lambda: None
READ_BODIES["suggestNotifications"] = lambda: {"draft": "template"}
READ_BODIES["askProtocols"] = lambda: {"question": "how far back from a downed wire"}
READ_BODIES["putSetupListItem"] = lambda: {"name": "Broken crossarm"}
READ_BODIES["putMaterial"] = lambda: {"name": "40 ft pole", "unit": "each"}
READ_BODIES["uploadMaterials"] = lambda: None
READ_BODIES["putTranscriptCorrection"] = lambda: {"text": "pole down"}
READ_BODIES["submitSession"] = lambda: {"verified_text": "pole down"}
READ_BODIES["runAccuracyReport"] = lambda: {}
READ_BODIES["putBoostTerm"] = lambda: {"weight": 1}
READ_BODIES["deleteBoostTerm"] = lambda: None
READ_BODIES["getFaultSummaryForPolygon"] = lambda: {"area": {
    "type": "Polygon", "coordinates": [[[-100, 35], [-99.9, 35], [-99.9, 35.1], [-100, 35]]]}}
READ_BODIES["createCrewAlert"] = lambda: {"alert_type": "roadblock", "point": {"type": "Point", "coordinates": [-100.0, 35.0]}}
READ_BODIES["clearCrewAlert"] = lambda: {}
READ_BODIES["createStormEvent"] = lambda: {"name": "probe"}
READ_BODIES["closeStormEvent"] = lambda: None
READ_BODIES["createCrew"] = lambda: {"name": "probe"}
READ_BODIES["putCrewMember"] = lambda: {}
READ_BODIES["deleteCrewMember"] = lambda: None
READ_BODIES["createWorkOrder"] = lambda: {"flag_ids": ["flt_" + "0" * 32]}
READ_BODIES["updateWorkOrder"] = lambda: {"priority": 1}
READ_BODIES["createSignOff"] = lambda: {"template_code": "probe", "flag_id": "flt_" + "0" * 32, "answers": {},
                                      "signer_name": "P", "point": {"type": "Point", "coordinates": [-100.0, 35.0]}}
READ_BODIES["createGuide"] = lambda: {"title": "probe"}
READ_BODIES["updateGuide"] = lambda: {"title": "probe"}
READ_BODIES["putGuideFile"] = lambda: None
READ_BODIES["createEnrolmentCode"] = lambda: {"storm_event_id": "stm_" + "0" * 32, "territory_id": "ter_" + "0" * 32}
READ_BODIES["revokeEnrolmentCode"] = lambda: None
READ_BODIES["endGuest"] = lambda: None
READ_BODIES["createPatrolZone"] = lambda: {"storm_event_id": "stm_" + "0" * 32, "name": "probe", "geometry": {
    "type": "Polygon", "coordinates": [[[-105, 40], [-104.99, 40], [-104.99, 40.01], [-105, 40]]]}}
READ_BODIES["updatePatrolZone"] = lambda: {"name": "probe"}
READ_BODIES["importWeatherLayer"] = lambda: {"name": "probe", "kind": "wind", "source": "probe",
                                           "issued_at": "2026-12-18T00:00:00Z", "features": {
    "type": "FeatureCollection", "features": [{"type": "Feature", "properties": {},
                                               "geometry": {"type": "Point", "coordinates": [-100.0, 35.0]}}]}}
READ_BODIES["retireWeatherLayer"] = lambda: None
READ_BODIES["createGisKey"] = lambda: {"name": "probe"}
READ_BODIES["revokeGisKey"] = lambda: None
READ_BODIES["registerWebKey"] = lambda: {"label": "probe"}
READ_BODIES["revokeWebKey"] = lambda: None
READ_BODIES["requestBreakGlass"] = lambda: {"role": "auditor", "reason": "probe of the read slot"}
READ_BODIES["decideBreakGlass"] = lambda: {"approve": False}
READ_BODIES["revokeBreakGlass"] = lambda: None
READ_BODIES["createFeedFilter"] = lambda: {"name": f"probe {ulid()}", "rule": {"min_severity": "high"}}
READ_BODIES["updateFeedFilter"] = lambda: {"name": "probe"}
READ_BODIES["deleteFeedFilter"] = lambda: None
READ_BODIES["sendMessage"] = lambda: {"to_user_ids": ["00000000-0000-0000-0000-000000000000"], "text": "probe"}
READ_BODIES["postMessageReceipt"] = lambda: {"device_id": "00000000-0000-0000-0000-000000000000",
                                           "delivered_at": "2026-12-23T00:00:00Z"}
READ_BODIES["setRetentionRule"] = lambda: {"days": 90}
READ_BODIES["createLegalHold"] = lambda: {"scope": "session", "subject": "probe", "reason": "probe"}
READ_BODIES["releaseLegalHold"] = lambda: {"reason": "probe"}
READ_BODIES["createDrill"] = lambda: {"scenario": {}, "cast": {}}
READ_BODIES["putWeatherPull"] = lambda: {"nws_areas": ["KS"], "stations": []}
READ_BODIES["revokeDevice"] = lambda: {"reason": "probe"}   # a made-up device id: 404, nothing revoked
READ_BODIES["saveTemplate"] = lambda: {"kind": "checklist", "name": "T", "body": {
    "items": [{"id": "ok", "text": "OK", "kind": "check"}]}}
# Admin-only operations: the read-slot probe below calls them with an admin's token.
ADMIN_ONLY = {"createDataImport", "listDataImports", "getDataImport", "putDataImportFile", "putSetupListItem",
              "putMaterial", "uploadMaterials", "saveTemplate", "listAccuracyReports", "runAccuracyReport",
              "putBoostTerm", "deleteBoostTerm", "listUsers", "listWorkFunctions", "createStormEvent", "closeStormEvent", "createCrew",
              "putCrewMember", "deleteCrewMember", "createWorkOrder", "createGuide", "listGuides",
              "updateGuide", "putGuideFile", "createEnrolmentCode", "listEnrolmentCodes", "revokeEnrolmentCode",
              "listGuests", "endGuest", "getQueue", "getAttention", "getDigest", "getDigestDraft", "askDigestDraft", "getHazardFlagPriority", "createPatrolZone",
              "updatePatrolZone", "getSessionAudio", "getStormKpis", "getMaterialRollup", "getFleetHealth",
              "importWeatherLayer", "retireWeatherLayer", "listCustomerCounts", "getFaultSummaryByArea",
              "getFaultSummaryForPolygon", "getFaultSummaryByUser", "getStormSummaryPdf", "createGisKey",
              "listGisKeys", "revokeGisKey", "listAuditCheckpoints", "listAuditAnchors", "getAuditAnchor",
              "exportAuditEvents", "getEvidencePack", "decideBreakGlass", "getRetention", "getRetentionRun",
              "setRetentionRule", "listLegalHolds", "createLegalHold", "releaseLegalHold",
              "createDrill", "getDrillResult", "registerWebKey", "listWebKeys", "revokeWebKey",
              "getRoster", "getRosterStats", "listFeed", "createFeedFilter", "listFeedFilters", "getFeedFilter",
              "updateFeedFilter", "deleteFeedFilter", "sendMessage", "listMessages", "getMessage",
              "getFaultCandidates", "suggestNotifications", "getRecommendation", "getHotspots", "getFaultDensity",
              "getFaultTimeline", "putWeatherPull", "exportTrails",
              "listDevices", "getDevice", "revokeDevice"}
# Console operations an admin may not use: probed with this role's token instead.
PROBE_ROLE = {"sendMessage": "supervisor"}


# Event streams never end, so the test client can't read one: test_events reads them with the read slot.
STREAMS = {"streamDeviceEvents", "streamDashboardEvents"}


def concrete(path: str, sid: str, device: str) -> str:
    return (path.replace("{sid}", sid).replace("{id}", device).replace("{rid}", "rpt_1")
            .replace("{fid}", "flt_" + "0" * 32).replace("{seq}", "1").replace("{part}", "1").replace("{batch_id}", ulid())
            .replace("{import_id}", "imp_" + "0" * 32).replace("{asset_id}", "ast_" + "0" * 32)
            .replace("{list_name}", "damage_code").replace("{code}", "probe").replace("{term}", "probe")
            .replace("{aid}", "alr_" + "0" * 32)
            .replace("{storm_id}", "stm_" + "0" * 32).replace("{crew_id}", "crw_" + "0" * 32)
            .replace("{user_id}", "00000000-0000-0000-0000-000000000000").replace("{wo_id}", "wo_" + "0" * 32)
            .replace("{photo_id}", ulid()).replace("{sign_off_id}", "sgn_" + "0" * 32)
            .replace("{gid}", "gde_" + "0" * 32).replace("{version}", "1")
            .replace("{code_id}", "enr_" + "0" * 32).replace("{zone_id}", "pz_" + "0" * 32)
            .replace("{wx_id}", "wx_" + "0" * 32).replace("{key_id}", "gk_" + "0" * 32)
            .replace("{collection_id}", "faults").replace("{feature_id}", "flt_" + "0" * 32)
            .replace("{layer}", "faults").replace("{z}", "1").replace("{x}", "0").replace("{y}", "0")
            .replace("{day}", "2026-01-01").replace("{grant_id}", "bg_" + "0" * 20)
            .replace("{run_id}", "rr_" + "0" * 20).replace("{hold_id}", "lh_" + "0" * 20)
            .replace("{data_type}", "audio").replace("{drill_id}", "drl_" + "0" * 20)
            .replace("{web_key_id}", "wk_" + "0" * 32).replace("{filter_id}", "ff_" + "0" * 32)
            .replace("{message_id}", "msg_" + "0" * 32).replace("{rec_id}", "rec_" + "0" * 32)
            .replace("{link_id}", "lnk_" + "0" * 32).replace("{group_id}", "grp_" + "0" * 32)
            .replace("{device_id}", "00000000-0000-0000-0000-000000000000"))


def test_read_operations_are_the_ones_the_upload_slot_must_never_reach():
    assert set(READ_ONLY_OPERATIONS) == {"getSession", "getSessionResult", "registerDevice", "putPushToken",
                                         "confirmReport", "reviseReport", "postSupportTicket", "listSupportTickets",
                                         "createHazardFlag", "listHazardFlags", "getHazardFlag",
                                         "transitionHazardFlag", "streamDeviceEvents", "streamDashboardEvents",
                                         "getConfig", "createDataImport", "listDataImports", "getDataImport",
                                         "putDataImportFile", "listAssets", "getAssetCoverage", "getAsset",
                                         "listAssetFaults", "listCriticalLoads", "getSetupList", "putSetupListItem",
                                         "listMaterials", "putMaterial", "uploadMaterials", "listTemplates",
                                         "getTemplate", "saveTemplate", "getCatalogue", "putTranscriptCorrection",
                                         "getTranscriptCorrection", "listAccuracyReports", "runAccuracyReport",
                                         "listBoostTerms", "putBoostTerm", "deleteBoostTerm", "createCrewAlert",
                                         "listCrewAlerts", "getCrewAlertCredits", "getCrewAlert", "clearCrewAlert",
                                         "listUsers", "listWorkFunctions", "createStormEvent", "listStormEvents", "getStormEvent",
                                         "closeStormEvent", "createCrew", "listCrews", "getMyCrew", "getCrew",
                                         "putCrewMember", "deleteCrewMember", "createWorkOrder", "listWorkOrders",
                                         "getWorkOrder", "updateWorkOrder", "listPhotos", "listSessionPhotos", "getPhoto", "searchPhotos",
                                         "getPhotoContent", "putScouterState", "createSignOff", "listSignOffs", "getSignOff",
                                         "createGuide", "listGuides", "getGuideManifest", "updateGuide",
                                         "putGuideFile", "getGuideContent", "createEnrolmentCode",
                                         "listEnrolmentCodes", "revokeEnrolmentCode", "listGuests", "endGuest",
                                         "getBriefing", "getQueue", "getAttention", "getDigest", "getDigestDraft", "askDigestDraft",
                                         "getHazardFlagPriority", "searchReportsAndFaults",
                                         "createPatrolZone", "listPatrolZones", "getPatrolZone",
                                         "updatePatrolZone", "getPatrolCoverage", "listReports", "getReport",
                                         "getSessionAudio", "getStormKpis", "getMaterialRollup",
                                         "getFleetHealth", "listLayers", "importWeatherLayer",
                                         "listWeatherLayers", "getWeatherLayer", "retireWeatherLayer",
                                         "listCustomerCounts", "listTileLayers", "getTile", "getBasemap", "listImagery", "getNewestImagery", "getImagery", "getAppRelease", "getAppReleaseApk",
                                         "getFaultSummaryByArea", "getFaultSummaryForPolygon",
                                         "getFaultSummaryByUser", "exportLayer", "getStormSummaryPdf",
                                         "createGisKey", "listGisKeys", "revokeGisKey", "getOgcLanding",
                                         "getOgcConformance", "listOgcCollections", "getOgcCollection",
                                         "getOgcItems", "getOgcItem", "listAuditCheckpoints",
                                         "listAuditAnchors", "getAuditAnchor", "exportAuditEvents",
                                         "getEvidencePack", "requestBreakGlass", "listBreakGlass",
                                         "decideBreakGlass", "revokeBreakGlass", "getRetention",
                                         "getRetentionRun", "setRetentionRule", "listLegalHolds",
                                         "createLegalHold", "releaseLegalHold", "createDrill", "listDrills",
                                         "getDrill", "getDrillScript", "getDrillResult", "getLicence",
                                         "registerWebKey", "listWebKeys", "revokeWebKey", "getMe",
                                         "getSessionTranscript", "submitSession", "getRoster",
                                         "getRosterStats", "listFeed", "createFeedFilter", "listFeedFilters",
                                         "getFeedFilter", "updateFeedFilter", "deleteFeedFilter", "sendMessage",
                                         "listMessages", "getMessage", "postMessageReceipt",
                                         "listDeviceMessages", "getFaultCandidates", "suggestNotifications",
                                         "getRecommendation", "listFaultLinks", "createFaultLink", "getFaultLink",
                                         "confirmFaultLink", "rejectFaultLink", "getFaultGroup", "splitFaultGroup",
                                         "getHotspots", "getFaultDensity", "getFaultTimeline", "askProtocols",
                                         "getReportProtocols", "getWeatherPull", "putWeatherPull",
                                         "getPublicData", "getReportGpx", "exportTrails",
                                         "listDevices", "getDevice", "revokeDevice"}
    assert all(m == "GET" or op in READ_BODIES for op, (m, _) in READ_ONLY_OPERATIONS.items())


@pytest.mark.parametrize("scopes", UPLOAD_SLOT_SCOPES)
def test_upload_only_token_is_rejected_on_every_read_endpoint(worker, scopes):
    device = worker.enrol()
    sid, _, _ = open_session(worker, device=device)
    upload_only = {"Authorization": f"Bearer {mint(worker.sub, 'A', scopes)}"}
    for op, (method, template) in READ_ONLY_OPERATIONS.items():
        path, body = concrete(template, sid, device), READ_BODIES.get(op, lambda: None)()
        r = worker.client.request(method, path, headers=upload_only, json=body)
        assert (r.status_code, r.json()["code"]) == (403, "forbidden"), (op, scopes)
        # The same call with the read slot gets past authorization: the 403 above is the scope, not the call.
        read = worker.read if op not in ADMIN_ONLY else {
            "Authorization": f"Bearer {mint(worker.sub, 'A', 'openid read', (PROBE_ROLE.get(op, 'admin'),), auth_time=int(time.time()))}"}
        if op not in STREAMS:
            assert worker.client.request(method, path, headers=read, json=body).status_code not in (401, 403), op


def test_a_token_without_read_or_upload_is_rejected_everywhere(worker):
    device = worker.enrol()
    sid, _, _ = open_session(worker, device=device)
    downscoped = {"Authorization": f"Bearer {mint(worker.sub, 'A', DOWNSCOPED_ONLY)}"}
    for op, (method, template, _) in AUTHENTICATED.items():
        r = worker.client.request(method, concrete(template, sid, device), headers=downscoped)
        assert r.status_code == 403, op
        if method != "HEAD":
            assert r.json()["code"] == "forbidden", op


def test_cancel_deletes_what_already_uploaded_and_refuses_more(worker, store, superuser):
    sid, opened, _ = open_session(worker)
    assert put_chunk(worker, sid, 1, flac("bystander")).status_code == 201
    assert any(sid in k for k in store.objects)
    r = worker.client.delete(f"/api/v1/sessions/{sid}", headers=worker.upload)
    assert (r.status_code, r.json()) == (200, {"status": "cancelled"})
    assert not any(sid in k for k in store.objects)
    # Nothing more is accepted, and nothing is left behind by a refused upload.
    assert err(put_chunk(worker, sid, 2, flac("late"))) == (409, "invalid_transition")
    assert err(put_events(worker, sid, 1, events_ndjson())) == (409, "invalid_transition")
    assert err(finalize(worker, sid, manifest(opened, [flac("bystander")], events_ndjson()))) == (409, "invalid_transition")
    assert not any(sid in k for k in store.objects)
    # A repeat answers the same, and the cancel is on record once.
    assert worker.client.delete(f"/api/v1/sessions/{sid}", headers=worker.upload).status_code == 200
    assert superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'session.cancelled' AND subject = %s",
                             (sid,)).fetchall() == [({"chunks": 1},)]


def test_cancel_checks(worker, client):
    assert err(worker.client.delete(f"/api/v1/sessions/{ulid()}", headers=worker.upload)) == (404, "not_found")
    sid, opened, _ = open_session(worker)
    assert put_chunk(worker, sid, 1, flac("a")).status_code == 201
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201
    assert finalize(worker, sid, manifest(opened, [flac("a")], events_ndjson())).status_code == 200
    assert err(worker.client.delete(f"/api/v1/sessions/{sid}", headers=worker.upload)) == (409, "invalid_transition")
    other = Caller(client)  # another worker can't cancel it, or learn it exists
    assert err(other.client.delete(f"/api/v1/sessions/{sid}", headers=other.upload)) == (404, "not_found")
    urgent, _, _ = open_session(worker, urgent=True)
    assert err(worker.client.delete(f"/api/v1/sessions/{urgent}", headers=worker.upload)) == (409, "invalid_transition")


def test_upload_token_can_push_the_whole_package(worker):
    sid, opened, r = open_session(worker)
    assert r.status_code == 201
    assert put_chunk(worker, sid, 1, flac("a"), creds="upload").status_code == 201
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201
    assert finalize(worker, sid, manifest(opened, [flac("a")], events_ndjson())).status_code == 200


def test_authentication_errors(client, worker):
    sid = ulid()
    r = client.get(f"/api/v1/sessions/{sid}")
    assert (r.status_code, r.json()["code"]) == (401, "unauthenticated")
    assert r.headers["www-authenticate"].startswith("Bearer")
    r = client.get(f"/api/v1/sessions/{sid}", headers={"Authorization": f"Bearer {mint('x', aud='nope')}"})
    assert r.status_code == 401
    r = client.get(f"/api/v1/sessions/{sid}", headers={"Authorization": f"Bearer {mint('x', org=None)}"})
    assert (r.status_code, r.json()["code"]) == (403, "org_missing")
    unknown = mint("x", org=None, organization={"org-zzz": {"id": "kc-zzz"}})
    r = client.get(f"/api/v1/sessions/{sid}", headers={"Authorization": f"Bearer {unknown}"})
    assert (r.status_code, r.json()["code"]) == (403, "org_missing")
    assert r.json()["request_id"] == r.headers["x-request-id"]


# ---- tenant isolation (12 R9) ----------------------------------------------------------------

def test_another_orgs_ids_are_404_everywhere(client, worker):
    device = worker.enrol()
    sid, opened, _ = open_session(worker, device=device)
    put_chunk(worker, sid, 1, flac("a"))
    intruder = Caller(client, org="B", roles=("supervisor",))
    intruder.enrol()

    checks = [
        client.get(f"/api/v1/sessions/{sid}", headers=intruder.read),
        client.get(f"/api/v1/sessions/{sid}/result", headers=intruder.read),
        client.head(f"/api/v1/sessions/{sid}/chunks/1", headers=intruder.upload),
        put_chunk(intruder, sid, 2, flac("b")),
        put_events(intruder, sid, 1, events_ndjson()),
        finalize(intruder, sid, manifest(opened, [flac("a")])),
        client.put(f"/api/v1/devices/{device}/push-token", headers=intruder.read, json={"fcm_token": "t"}),
        client.put(f"/api/v1/devices/{device}/trail/{ulid()}", content=b"",
                   headers={**intruder.upload, "Repr-Digest": digest(b""), "Content-Type": "application/x-ndjson"}),
    ]
    for r in checks:
        assert r.status_code == 404, (r.request.method, r.request.url, r.status_code, r.text)
        if r.request.method != "HEAD":
            assert r.json()["code"] == "not_found"


def test_same_ulid_in_another_org_is_a_separate_session(client, worker):
    """Phone-chosen ids can't probe other tenants: (org_id, id) keys (12 R9, 09 §9.1)."""
    sid, _, r = open_session(worker)
    assert r.status_code == 201
    other = Caller(client, org="B")
    _, _, r2 = open_session(other, sid=sid)
    assert r2.status_code == 201 and r2.json()["device_id"] != r.json()["device_id"]


def test_field_workers_see_only_their_own_sessions(client, worker):
    sid, body, _ = open_session(worker)
    colleague = Caller(client)
    assert client.get(f"/api/v1/sessions/{sid}", headers=colleague.read).status_code == 404
    # ... and can't claim the id either
    hijack = open_body(sid, colleague.enrol(), user_id=colleague.sub)
    assert client.put(f"/api/v1/sessions/{sid}", headers=colleague.upload, json=hijack).status_code == 404
    assert put_chunk(colleague, sid, 1, flac("x")).status_code == 404
    supervisor = Caller(client, roles=("supervisor",))
    assert client.get(f"/api/v1/sessions/{sid}", headers=supervisor.read).status_code == 200
    # Reading is not uploading: only the session's own user (and device) can push to it (11 §3.4).
    assert put_chunk(supervisor, sid, 1, flac("x")).status_code == 404
    assert put_events(supervisor, sid, 1, events_ndjson()).status_code == 404
    assert finalize(supervisor, sid, manifest(body, [flac("x")])).status_code == 404
    assert client.put(f"/api/v1/sessions/{sid}", headers=supervisor.upload,
                      json=open_body(sid, supervisor.enrol(), user_id=supervisor.sub)).status_code == 404


# ---- urgent hint rate limit (12 R7) ----------------------------------------------------------

def test_urgent_hint_is_rate_limited_per_device_and_user_but_never_dropped(worker, client):
    device = worker.enrol()
    results = [open_session(worker, device=device, urgent=True)[2].json() for _ in range(URGENT_LIMIT + 1)]
    assert [r["urgent"] for r in results] == [True] * (URGENT_LIMIT + 1)  # a hazard is never dropped
    assert [r["urgent_throttled"] for r in results] == [False] * URGENT_LIMIT + [True]
    # non-urgent sessions are unaffected; another device of the same user is not a way around the limit
    assert open_session(worker, device=device)[2].json()["urgent_throttled"] is False
    assert open_session(worker, device=worker.enrol(), urgent=True)[2].json()["urgent_throttled"] is True
    other = Caller(client)  # another worker has their own
    assert open_session(other, urgent=True)[2].json()["urgent_throttled"] is False


def test_open_unfinished_sessions_and_part_numbers_are_bounded(pg, store):
    app = create_app(make_settings(pg, max_open_sessions_per_user_per_day=2, max_parts_before_manifest=3),
                     store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        w = Caller(c)
        device = w.enrol()
        sid, _, r = open_session(w, device=device)
        assert r.status_code == 201
        assert put_chunk(w, sid, 3, flac("c")).status_code == 201
        assert err(put_chunk(w, sid, 4, flac("d"))) == (409, "session_conflict")
        assert err(put_events(w, sid, 4, events_ndjson())) == (409, "session_conflict")
        assert open_session(w, device=device)[2].status_code == 201
        r = open_session(w, device=device)[2]
        assert err(r) == (429, "rate_limited") and r.headers["retry-after"] == "3600"
        # a cancelled one no longer counts
        assert w.client.delete(f"/api/v1/sessions/{sid}", headers=w.upload).status_code == 200
        assert open_session(w, device=device)[2].status_code == 201


def test_a_repeat_open_turns_the_urgent_hint_on_once_and_counts_it(worker):
    """T3.6: the hint came after the start. The repeat open upgrades the session; it never turns off."""
    device = worker.enrol()
    sid, body, r = open_session(worker, device=device)
    assert r.json()["urgent"] is False
    up = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json={**body, "urgent_hint": True})
    assert up.status_code == 200, up.text
    assert (up.json()["urgent"], up.json()["urgent_throttled"]) == (True, False)
    again = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json=body)
    assert again.status_code == 200 and again.json()["urgent"] is True
    # the upgrade counts toward the per-device limit like an urgent open
    results = [open_session(worker, device=device, urgent=True)[2].json() for _ in range(URGENT_LIMIT)]
    assert [x["urgent_throttled"] for x in results] == [False] * (URGENT_LIMIT - 1) + [True]


def test_an_upgrade_over_the_limit_is_still_urgent_but_throttled(worker):
    device = worker.enrol()
    for _ in range(URGENT_LIMIT):
        open_session(worker, device=device, urgent=True)
    sid, body, _ = open_session(worker, device=device)
    up = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json={**body, "urgent_hint": True})
    assert (up.json()["urgent"], up.json()["urgent_throttled"]) == (True, True)


def test_no_upgrade_after_the_session_left_receiving(worker, superuser):
    sid, body, _ = open_session(worker)
    superuser.execute("UPDATE app.session SET state = 'queued' WHERE id = %s", (sid,))
    up = worker.client.put(f"/api/v1/sessions/{sid}", headers=worker.upload, json={**body, "urgent_hint": True})
    assert up.status_code == 200 and up.json()["urgent"] is False


def test_urgent_window_is_one_hour(worker, superuser):
    device = worker.enrol()
    for _ in range(URGENT_LIMIT):
        open_session(worker, device=device, urgent=True)
    superuser.execute("UPDATE app.session SET created_at = now() - interval '61 minutes' WHERE device_id = %s",
                      (device,))
    assert open_session(worker, device=device, urgent=True)[2].json()["urgent_throttled"] is False


# ---- devices and trail -----------------------------------------------------------------------

def test_device_registration_is_idempotent_on_install_id(client, worker):
    reg = registration()
    first = client.post("/api/v1/devices", headers=worker.read, json=reg)
    assert first.status_code == 201
    conforms(first.json(), "Device")
    again = client.post("/api/v1/devices", headers=worker.read, json=reg)
    assert again.status_code == 200 and again.json()["device_id"] == first.json()["device_id"]
    r = client.post("/api/v1/devices", headers=Caller(client).read, json=reg)
    assert (r.status_code, r.json()["code"]) == (403, "device_not_owned")
    assert client.post("/api/v1/devices", headers=worker.read, json={**reg, "os_sdk": 26}).status_code == 400
    assert client.post("/api/v1/devices", headers=worker.read, json={**reg, "extra": 1}).status_code == 400
    r = client.put(f"/api/v1/devices/{first.json()['device_id']}/push-token", headers=worker.read,
                   json={"fcm_token": "fcm-1"})
    assert r.status_code == 204


def test_trail_batches_dedupe_points(worker):
    device = worker.enrol()
    lines = [json.dumps({"t_mono_ns": 1_000 + i, "boot": 7, "lat": 41.9 + i / 1000, "lon": -87.6, "provider": "fused",
                         "acc_m": 5, "tier": "raw"}) for i in range(3)]

    def put(batch, body):
        return worker.client.put(f"/api/v1/devices/{device}/trail/{batch}", content=body,
                                 headers={**worker.upload, "Repr-Digest": digest(body),
                                          "Content-Type": "application/x-ndjson"})

    b1, body1 = ulid(), ("\n".join(lines[:2]) + "\n").encode()
    r = put(b1, body1)
    assert r.status_code == 201 and r.json()["points"] == 2
    conforms(r.json(), "TrailReceipt")
    assert put(b1, body1).json() == {"status": "duplicate", "batch_id": b1, "points": 2}
    assert put(b1, body1 + b"\n").status_code == 409
    r = put(ulid(), ("\n".join(lines[1:]) + "\n").encode())  # overlaps one point
    assert r.status_code == 201 and r.json()["points"] == 1
    bad = put(ulid(), b'{"t_mono_ns":1,"boot":7,"lat":100,"lon":0,"provider":"gps","tier":"raw"}\n')
    assert (bad.status_code, bad.json()["code"]) == (422, "schema_invalid_fields")


def test_reports_do_not_exist_yet(worker):
    r = worker.client.post("/api/v1/reports/rpt_1/confirmations", headers=worker.read,
                           json={"action": "confirm", "channel": "voice"})
    assert (r.status_code, r.json()["code"]) == (404, "not_found")


def test_unknown_route_is_a_problem(client):
    r = client.get("/api/v1/nope")
    assert r.status_code == 404 and r.headers["content-type"] == "application/problem+json"
