"""The events outbox and its Server-Sent Events streams (plan phase 0.4, events.py, migration 0016).

These run a real uvicorn server on a loopback port: a streaming response needs a real connection to be
read while it is open and to be cut off mid-stream.
"""

from __future__ import annotations

import asyncio
import json
import socket
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import httpx
import psycopg
import pytest
import uvicorn
from psycopg.rows import dict_row

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.events import emit, prune
from fieldvoice_api.main import create_app

from .conftest import Caller, jwks, make_settings, mint

HEARTBEAT_S = 0.5


@pytest.fixture(scope="module")
def server(pg, store):
    app = create_app(make_settings(pg, events_poll_s=0.05, events_heartbeat_s=HEARTBEAT_S), store=store,
                     keys=StaticKeySource(jwks()))
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    srv = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning", lifespan="on"))
    thread = threading.Thread(target=srv.run, daemon=True)
    thread.start()
    deadline = time.monotonic() + 20
    while not srv.started:
        assert time.monotonic() < deadline, "uvicorn did not start"
        time.sleep(0.05)
    yield f"http://127.0.0.1:{port}"
    srv.should_exit = True
    thread.join(timeout=10)


class Sse:
    """A minimal EventSource: frames as dicts {id, event, data} or {"comment": text}."""

    def __init__(self, base: str, path: str, headers: dict, last_id: int | str | None = None) -> None:
        h = dict(headers)
        if last_id is not None:
            h["Last-Event-ID"] = str(last_id)
        self.cm = httpx.stream("GET", base + "/api/v1" + path, headers=h, timeout=httpx.Timeout(10.0))
        self.response = self.cm.__enter__()
        self.lines = self.response.iter_lines()

    def next(self) -> dict:
        frame: dict = {}
        for line in self.lines:
            if line == "":
                if frame and set(frame) != {"retry"}:
                    return frame
                frame = {}
            elif line.startswith(":"):
                frame["comment"] = line[1:].strip()
            else:
                field, _, value = line.partition(":")
                value = value.removeprefix(" ")
                frame[field] = json.loads(value) if field == "data" else int(value) if field == "id" else value
        raise EOFError("stream closed")

    def syncs_for(self, seconds: float = 1.5) -> list[dict]:
        """Every frame with an id the stream sends in the next `seconds`. Heartbeats every HEARTBEAT_S make
        sure `next` returns often enough to stop on time; the writes under test are committed before this."""
        out, end = [], time.monotonic() + seconds
        while time.monotonic() < end:
            f = self.next()
            if "id" in f:
                out.append(f)
        return out

    def close(self) -> None:
        self.cm.__exit__(None, None, None)


def headers(sub: str, org: str = "A", roles=("field_worker",), **claims) -> dict:
    return {"Authorization": f"Bearer {mint(sub, org, 'openid read', roles, **claims)}"}


def file_fault(client, caller: Caller, lon: float) -> None:
    r = client.post("/api/v1/hazard-flags", headers=caller.read,
                    json={"hazard_type": "wire_down", "severity": "high", "confirm_new": True,
                          "point": {"type": "Point", "coordinates": [lon, 35.0]}})
    assert r.status_code == 201, r.text


def org_id(pg, slug: str):
    with psycopg.connect(pg["super"]) as c:
        return c.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()[0]


def emit_as_app(pg, org, *args, **kw) -> int:
    async def go():
        async with await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row) as c:
            async with c.transaction():
                await c.execute("SELECT set_config('app.org_id', %s, true)", (str(org),))
                return await emit(c, org, *args, **kw)

    return asyncio.run(go())


def test_a_reconnect_with_last_event_id_gets_every_missed_event_exactly_once(server, client):
    worker = Caller(client)
    worker.enrol()
    s = Sse(server, "/events/device", worker.read)
    ready = s.next()
    assert ready["event"] == "ready" and ready["data"] == {"t": "ready"} and isinstance(ready["id"], int)
    for i in range(3):
        file_fault(client, worker, -97.0 - i / 100)
    first = s.next()
    assert first["data"] == {"t": "sync", "type": "hazard_flag"} and first["id"] > ready["id"]
    s.close()  # cut off mid-stream, two events unread

    for i in range(3, 5):
        file_fault(client, worker, -97.0 - i / 100)
    s = Sse(server, "/events/device", worker.read, last_id=first["id"])
    assert s.next() == {"event": "ready", "data": {"t": "ready"}}  # no id: the client keeps its own
    got = s.syncs_for()
    assert [f["data"] for f in got] == [{"t": "sync", "type": "hazard_flag"}] * 4
    ids = [f["id"] for f in got]
    assert ids == sorted(set(ids)) and ids[0] > first["id"]
    file_fault(client, worker, -97.9)  # and live again after the replay
    live = s.next()
    assert live["data"]["type"] == "hazard_flag" and live["id"] > ids[-1]
    s.close()


def test_events_reach_only_their_user_device_and_audience(server, client, pg, superuser):
    a, b = Caller(client), Caller(client)
    a_device, _ = a.enrol(), b.enrol()
    org = org_id(pg, "org-a")
    sa, sb = Sse(server, "/events/device", a.read), Sse(server, "/events/device", b.read)
    sa.next(), sb.next()
    a_user = superuser.execute("SELECT user_id FROM app.device WHERE id = %s", (a_device,)).fetchone()[0]
    emit_as_app(pg, org, "device", "session_result", user_id=a_user, device_id=a_device, high=True)
    emit_as_app(pg, org, "dashboard", "hazard_flag")  # not for phones
    emit_as_app(pg, org, "device", "report", user_id=a_user)
    assert [f["data"] for f in sa.syncs_for()] == [
        {"t": "sync", "type": "session_result", "high": True}, {"t": "sync", "type": "report"}]
    assert sb.syncs_for() == []
    sa.close(), sb.close()


def test_another_orgs_events_never_show(server, client):
    other = Caller(client, org="B")
    other.enrol()
    s = Sse(server, "/events/device", other.read)
    s.next()
    worker = Caller(client)
    file_fault(client, worker, -96.5)
    assert s.syncs_for() == []
    s.close()


def test_the_dashboard_stream_is_for_supervisors_and_gets_dashboard_events(server, client):
    r = httpx.get(server + "/api/v1/events/dashboard", headers=headers(f"u-{uuid.uuid4()}"))
    assert r.status_code == 403 and r.json()["code"] == "forbidden"
    s = Sse(server, "/events/dashboard", headers(f"u-{uuid.uuid4()}", roles=("supervisor",)))
    s.next()
    file_fault(client, Caller(client), -96.6)
    # The fault's feed item (T7.14) is announced first: its event is written before the map's.
    assert [f["data"] for f in s.syncs_for()] == [{"t": "sync", "type": "feed"}, {"t": "sync", "type": "hazard_flag"}]
    s.close()


def test_an_unreplayable_id_gets_reset(server, client, pg):
    worker = Caller(client)
    s = Sse(server, "/events/device", worker.read)
    head = s.next()["id"]
    s.close()
    s = Sse(server, "/events/device", worker.read, last_id=head + 1000)  # e.g. after a restore
    assert s.next() == {"event": "reset", "data": {"t": "reset"}, "id": head}
    s.close()
    r = httpx.get(server + "/api/v1/events/device", headers={**worker.read, "Last-Event-ID": "abc"})
    assert r.status_code == 400


def test_pruned_events_get_reset(server, client, pg):
    org = org_id(pg, "org-a")
    worker = Caller(client)
    s = Sse(server, "/events/device", worker.read)
    start = s.next()["id"]
    s.close()
    emit_as_app(pg, org, "device", "hazard_flag")
    emit_as_app(pg, org, "device", "hazard_flag")

    async def prune_all():
        async with await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row) as c:
            async with c.transaction():
                await c.execute("SELECT set_config('app.org_id', %s, true)", (str(org),))
                return await prune(c, org, keep_days=-1)  # everything is older than tomorrow

    assert asyncio.run(prune_all()) >= 2
    s = Sse(server, "/events/device", worker.read, last_id=start)
    assert s.next()["event"] == "reset"
    s.close()


def test_concurrent_writers_get_a_gapless_sequence_in_commit_order(server, client, pg):
    org = org_id(pg, "org-a")
    worker = Caller(client)
    s = Sse(server, "/events/device", worker.read)
    start = s.next()["id"]
    with ThreadPoolExecutor(8) as pool:
        seqs = list(pool.map(lambda _: emit_as_app(pg, org, "device", "hazard_flag"), range(24)))
    assert sorted(seqs) == list(range(start + 1, start + 25))
    got = [f["id"] for f in s.syncs_for()]
    assert got == list(range(start + 1, start + 25))
    s.close()


def test_a_rolled_back_event_leaves_no_gap(pg):
    org = org_id(pg, "org-a")
    before = emit_as_app(pg, org, "device", "hazard_flag")

    async def rolled_back():
        async with await psycopg.AsyncConnection.connect(pg["app"], row_factory=dict_row) as c:
            await c.execute("BEGIN")
            await c.execute("SELECT set_config('app.org_id', %s, true)", (str(org),))
            await emit(c, org, "device", "hazard_flag")
            await c.execute("ROLLBACK")

    asyncio.run(rolled_back())
    assert emit_as_app(pg, org, "device", "hazard_flag") == before + 1


def test_heartbeats_keep_a_quiet_stream_open(server, client):
    s = Sse(server, "/events/device", Caller(client).read)
    s.next()
    t0 = time.monotonic()
    assert s.next() == {"comment": "hb"} and s.next() == {"comment": "hb"}
    assert time.monotonic() - t0 >= HEARTBEAT_S * 1.5
    s.close()


def test_the_stream_ends_when_the_token_expires(server):
    s = Sse(server, "/events/device", headers(f"u-{uuid.uuid4()}", exp=int(time.time()) + 2))
    s.next()
    frames = []
    while "event" not in (f := s.next()) or f["event"] != "end":
        frames.append(f)
    assert f["data"] == {"t": "end", "reason": "token_expired"}
    with pytest.raises(EOFError):
        s.next()
    s.close()


def test_the_stream_ends_when_the_device_is_revoked(server, client, pg, superuser):
    from .conftest import DpopCaller

    caller = DpopCaller(client, org="C")
    device = caller.enrol()
    path = "/api/v1/events/device"
    # The nonce from enrolment is good here too: every app instance shares the nonce secret.
    hdrs = {"Authorization": f"DPoP {caller.tokens['read']}",
            "DPoP": caller.key.proof("GET", server + path, caller.tokens["read"], caller.nonce)}
    s = Sse(server, "/events/device", hdrs)
    assert s.next()["event"] == "ready"
    superuser.execute("UPDATE app.device SET revoked_at = now() WHERE id = %s", (device,))
    emit_as_app(pg, org_id(pg, "org-c"), "device", "hazard_flag")
    frame = s.next()
    while frame == {"comment": "hb"}:  # a heartbeat may come first on a slow machine
        frame = s.next()
    assert frame == {"event": "end", "data": {"t": "end", "reason": "device_revoked"}}
    s.close()


def test_the_stream_end_carries_the_wipe_command(server, client, pg):
    """T8.19: a phone that is listening learns of its wipe at once, from the stream's last frame."""
    from fieldvoice_api.signing import WIPE_TYP, public_key_of, verify_jws

    from .conftest import DpopCaller
    from .test_revocation import admin, revoke

    caller = DpopCaller(client)
    device = caller.enrol()
    path = "/api/v1/events/device"
    hdrs = {"Authorization": f"DPoP {caller.tokens['read']}",
            "DPoP": caller.key.proof("GET", server + path, caller.tokens["read"], caller.nonce)}
    s = Sse(server, "/events/device", hdrs)
    assert s.next()["event"] == "ready"
    assert revoke(client, device, admin(), wipe=True).status_code == 200
    emit_as_app(pg, org_id(pg, "org-a"), "device", "hazard_flag")
    frame = s.next()
    while frame == {"comment": "hb"}:
        frame = s.next()
    assert frame["event"] == "end" and frame["data"]["reason"] == "device_revoked"
    _, payload = verify_jws(public_key_of(caller.receipt_key["jwk"]), frame["data"]["wipe"], WIPE_TYP)
    assert json.loads(payload)["device_id"] == device and frame["data"]["endorsements"] == []
    s.close()


def test_a_console_stream_ends_when_its_web_key_is_revoked(server, client, pg):
    """T7.35: a browser signed with a registered web key gets the dashboard stream until the key is revoked,
    then `end` with reason web_key_revoked (not device_revoked: the console has no device)."""
    from .test_webkeys import Browser

    b = Browser(client, org="C")
    r = b.register()
    assert r.status_code == 201, r.text
    path = "/api/v1/events/dashboard"

    def open_stream() -> Sse:
        hdrs = {"Authorization": f"DPoP {b.tokens['read']}",
                "DPoP": b.key.proof("GET", server + path, b.tokens["read"], b.nonce)}
        return Sse(server, "/events/dashboard", hdrs)

    s = open_stream()
    assert s.next()["event"] == "ready"
    emit_as_app(pg, org_id(pg, "org-c"), "dashboard", "break_glass", high=True)
    frame = s.next()
    while frame == {"comment": "hb"}:
        frame = s.next()
    assert frame["data"] == {"t": "sync", "type": "break_glass", "high": True}

    assert b.call("DELETE", f"/api/v1/web-keys/{r.json()['id']}").status_code == 204
    emit_as_app(pg, org_id(pg, "org-c"), "dashboard", "hazard_flag")
    frame = s.next()
    while frame == {"comment": "hb"}:
        frame = s.next()
    assert frame == {"event": "end", "data": {"t": "end", "reason": "web_key_revoked"}}
    s.close()

    again = open_stream()                      # and it can't come back with the same key
    assert again.response.status_code == 403
    again.close()
