"""Telling the phone its result is ready (plan 13 T4.2) over its event stream (plan 0.4).

These were the FCM push stub's tests. The stub is gone (Rscribe T8.9): the device stream's `sync` events
carry the same notice, still with no ids or content in the frame (`test_events`).
"""

from __future__ import annotations

from .conftest import Caller, events_ndjson, flac, manifest
from .test_api import finalize, open_session, put_chunk, put_events
from .test_reports import revise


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


def result_notices(superuser, device: str) -> list[bool]:
    """The `high` flag of each `session_result` event queued for `device`, oldest first."""
    rows = superuser.execute(
        "SELECT high FROM app.event WHERE audience = 'device' AND device_id = %s AND type = 'session_result' "
        "ORDER BY seq", (device,)).fetchall()
    return [r[0] for r in rows]


def report_notices(superuser, device: str) -> int:
    """How many `report` events reached the user of `device` (user-wide, no device)."""
    return superuser.execute(
        """SELECT count(*) FROM app.event e JOIN app.device d ON d.user_id = e.user_id AND d.org_id = e.org_id
           WHERE d.id = %s AND e.audience = 'device' AND e.type = 'report'""", (device,)).fetchone()[0]


def test_completion_tells_the_device_once_at_high_priority(stub_client, superuser):
    c = Caller(stub_client)
    device = c.enrol()
    sid, _, m, r = upload(c, device)
    assert r.status_code == 200, r.text
    assert result_notices(superuser, device) == [True]

    assert finalize(c, sid, m).status_code == 200  # an idempotent repeat completes nothing new
    assert result_notices(superuser, device) == [True]


def test_a_late_chunk_that_completes_the_session_tells_the_device(stub_client, superuser):
    c = Caller(stub_client)
    device = c.enrol()
    sid, chunks, _, r = upload(c, device, chunks_first=1)
    assert r.status_code == 202 and result_notices(superuser, device) == []
    assert put_chunk(c, sid, 2, chunks[1]).status_code == 201
    assert result_notices(superuser, device) == [True]


def test_no_notice_at_completion_without_a_result(worker, superuser):
    # Stub off: nothing is ready at completion; the pipeline tells the device when it has a result.
    device = worker.enrol()
    assert upload(worker, device)[3].status_code == 200
    assert result_notices(superuser, device) == []


def test_a_supervisor_revision_tells_the_author_and_their_own_does_not(stub_client, superuser):
    author, boss = Caller(stub_client), Caller(stub_client, roles=("supervisor",))
    device = author.enrol()
    sid, _, _ = open_session(author, device)
    rpt = author.client.get(f"/api/v1/sessions/{sid}/result", headers={**author.read, "X-Stub-Fixture": "cloud"})
    report = rpt.json()["reports"][0]
    before = report_notices(superuser, device)

    r = revise(boss, report["id"], report["version"], {"op": "set_field", "path": "/title", "value": "Downed line"})
    assert r.status_code == 202, r.text
    assert report_notices(superuser, device) == before + 1

    r = revise(author, report["id"], r.json()["version"], {"op": "set_field", "path": "/title", "value": "Line down"})
    assert r.status_code == 202, r.text
    assert report_notices(superuser, device) == before + 1  # the author's own change needs no notice
