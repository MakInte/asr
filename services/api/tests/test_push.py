"""The push sender stub (plan 13 T4.2, 10 §0.8): one content-free `{"t": "sync"}`, after the commit."""

from __future__ import annotations

import asyncio
import uuid

import pytest
from jsonschema import Draft202012Validator

from fieldvoice_api.push import SYNC_MESSAGE, RecordingPushSender, sync

from .conftest import Caller, events_ndjson, flac, manifest
from .test_api import finalize, open_session, put_chunk, put_events
from .test_reports import SPEC, revise


def with_token(c: Caller) -> tuple[str, str]:
    """Enrols a device and registers a fresh FCM token for it."""
    device, token = c.enrol(), f"fcm-{uuid.uuid4()}"
    r = c.client.put(f"/api/v1/devices/{device}/push-token", headers=c.read, json={"fcm_token": token})
    assert r.status_code == 204, r.text
    return device, token


def sent_to(pushes: RecordingPushSender, token: str) -> list[tuple[dict[str, str], bool]]:
    return [(data, high) for t, data, high in pushes.sent if t == token]


def upload(c: Caller, device: str, *, chunks_first: int = 2):
    """Opens a two-chunk session, uploads `chunks_first` chunks and the events, then finalizes."""
    sid, opened, r = open_session(c, device)
    assert r.status_code == 201, r.text
    chunks = [flac("a"), flac("b")]
    for i in range(chunks_first):
        assert put_chunk(c, sid, i + 1, chunks[i]).status_code == 201
    assert put_events(c, sid, 1, events_ndjson()).status_code == 201
    m = manifest(opened, chunks, events_ndjson())
    return sid, chunks, m, finalize(c, sid, m)


@pytest.fixture
def sworker(stub_client):
    return Caller(stub_client)


def test_the_push_is_the_contract_message_with_nothing_else():
    schema = {"$ref": "#/components/schemas/PushMessage", "components": SPEC["components"]}
    Draft202012Validator(schema).validate(SYNC_MESSAGE)
    assert SYNC_MESSAGE == {"t": "sync", "v": "1"}


def test_completion_pushes_sync_once_with_high_priority(sworker, pushes):
    device, token = with_token(sworker)
    sid, _, m, r = upload(sworker, device)
    assert r.status_code == 200, r.text
    assert sent_to(pushes, token) == [({"t": "sync", "v": "1"}, True)]
    assert sid not in str(pushes.sent)  # no ids in any push (10 §7.4)

    assert finalize(sworker, sid, m).status_code == 200  # an idempotent repeat completes nothing new
    assert len(sent_to(pushes, token)) == 1


def test_a_late_chunk_that_completes_the_session_pushes(sworker, pushes):
    device, token = with_token(sworker)
    sid, chunks, _, r = upload(sworker, device, chunks_first=1)
    assert r.status_code == 202 and sent_to(pushes, token) == []
    assert put_chunk(sworker, sid, 2, chunks[1]).status_code == 201
    assert sent_to(pushes, token) == [({"t": "sync", "v": "1"}, True)]


def test_no_push_without_a_result_or_a_token(worker, sworker, pushes):
    # Stub off: nothing is ready at completion (the pipeline will push when it has a result).
    device, token = with_token(worker)
    assert upload(worker, device)[3].status_code == 200
    assert sent_to(pushes, token) == []
    # No token registered: the upload still succeeds.
    before = len(pushes.sent)
    assert upload(sworker, sworker.enrol())[3].status_code == 200
    assert len(pushes.sent) == before


def test_a_supervisor_revision_pushes_the_author_at_normal_priority(stub_client, pushes):
    author, boss = Caller(stub_client), Caller(stub_client, roles=("supervisor",))
    device, token = with_token(author)
    sid, _, _ = open_session(author, device)
    rpt = author.client.get(f"/api/v1/sessions/{sid}/result", headers={**author.read, "X-Stub-Fixture": "cloud"})
    report = rpt.json()["reports"][0]

    r = revise(boss, report["id"], report["version"], {"op": "set_field", "path": "/title", "value": "Downed line"})
    assert r.status_code == 202, r.text
    assert sent_to(pushes, token) == [({"t": "sync", "v": "1"}, False)]

    r = revise(author, report["id"], r.json()["version"], {"op": "set_field", "path": "/title", "value": "Line down"})
    assert r.status_code == 202, r.text
    assert len(sent_to(pushes, token)) == 1  # the author's own change needs no push


def test_a_failing_sender_never_fails_the_request():
    class Broken:
        async def send(self, token, data, *, high):
            raise RuntimeError("fcm down")

    asyncio.run(sync(Broken(), "tok", high=True))  # logged, not raised
    nobody = RecordingPushSender()
    asyncio.run(sync(nobody, None, high=True))
    assert nobody.sent == []
