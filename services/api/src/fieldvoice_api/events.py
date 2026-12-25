"""Events outbox and Server-Sent Events (plan phase 0.4; replaces FCM, T5.15): `/events/device`, `/events/dashboard`.

A writer calls `emit(conn, ...)` inside its own transaction, as its last write (migration 0016 explains why:
the org's head row stays locked until commit). The event names a kind of change and who should hear of it;
the wire carries only `{"t": "sync", "type": <kind>}` (plus `"high": true` when there is something to review
now), so a stream reveals no ids, names, places or text (10 §0.8). Clients then fetch over the API.

One `EventHub` per process polls every org's head (`app.event_heads()`, counters only) and wakes the streams
of orgs whose head moved; a stream then reads its own events under its principal's tenant context. No
LISTEN/NOTIFY: it needs a session-pinned connection (PgBouncer runs in transaction mode, plan 0.3) and
NOTIFY serialises every notifying commit cluster-wide.

A stream:
  * resumes after `Last-Event-ID` and replays every event since, each once, in `seq` order;
  * without one, begins at the org's head (`event: ready`, `id: <head>`): a client connects first, then
    does its full fetch, so nothing falls between the two;
  * sends `event: reset` when it can't replay (the id is older than the kept events, or newer than the head
    after a restore): the client does a full fetch;
  * sends a comment line every `events_heartbeat_s` (30 s) so proxies and phones keep the connection;
  * ends with `event: end` when the caller's token expires or their device or web key is revoked: the client
    reconnects with a fresh token and its `Last-Event-ID`.
"""

from __future__ import annotations

import asyncio
import json
import logging
import secrets
import time
from collections.abc import AsyncIterator
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Header, Query, Request
from fastapi.responses import StreamingResponse

from .access import allows, permit
from .auth import READ, Token
from .db import Database, Principal
from .deps import require, token
from .problems import ApiError

log = logging.getLogger(__name__)
router = APIRouter(tags=["events"])

Audience = Literal["device", "dashboard"]
#: The kinds a stream may name. Adding one is deliberate: the contract's StreamEvent enum lists them too.
TYPES = frozenset({"session_result", "report", "hazard_flag", "crew_alert", "work_order", "guide",
                   "break_glass",           # dashboard only (T7.35 B4): a request, decision, revocation or lapse
                   "transcript_ready",      # device only (T7.5): a transcript waits for its scouter's check
                   "transcript_verified",   # dashboard only (T7.5): a scouter checked one (a feed item, T7.14)
                   "scouter_state",         # dashboard only (T7.11): a scouter's state changed (throttled)
                   "feed",                  # dashboard only (T7.14): a feed item (feed.py; its seq is the item's)
                   "message",               # T7.16: device (high, per recipient) and dashboard (messages.py)
                   "catalogue",             # device only (T8.2): setup lists, materials or templates changed
                   "patrol_zone"})          # device only (T8.3): a patrol zone was drawn, changed or assigned
PAGE = 500
KEEP_DAYS = 7  # how long events stay replayable


# ---- writing ---------------------------------------------------------------------------------

EMIT_SQL = """
WITH h AS (INSERT INTO app.event_head AS h (org_id, seq) VALUES (%(org)s, 1)
           ON CONFLICT (org_id) DO UPDATE SET seq = h.seq + 1 RETURNING seq)
INSERT INTO app.event (org_id, seq, audience, user_id, device_id, type, high)
SELECT %(org)s, h.seq, %(aud)s, %(user)s, %(device)s, %(type)s, %(high)s FROM h RETURNING seq"""


async def emit(conn, org_id: UUID | str, audience: Audience, type_: str, *, user_id: UUID | str | None = None,
               device_id: UUID | str | None = None, high: bool = False) -> int:
    """Queues one event in the caller's transaction; returns its `seq`. Emit last: from here to the commit,
    the org's other event writers wait."""
    if type_ not in TYPES:
        raise ValueError(f"unknown event type {type_!r}")
    row = await (await conn.execute(EMIT_SQL, {"org": org_id, "aud": audience, "user": user_id, "device": device_id,
                                               "type": type_, "high": high})).fetchone()
    if secrets.randbelow(256) == 0:  # now and then; the head row is ours until commit anyway
        await prune(conn, org_id, KEEP_DAYS)
    return row["seq"] if isinstance(row, dict) else row[0]


async def emit_both(conn, org_id: UUID | str, type_: str) -> None:
    """A change every phone and every dashboard of the org should fetch (e.g. the shared fault map)."""
    await emit(conn, org_id, "device", type_)
    await emit(conn, org_id, "dashboard", type_)


async def prune(conn, org_id: UUID | str, keep_days: int) -> int:
    """Deletes the org's events older than `keep_days` and moves `oldest` past them. Returns how many."""
    row = await (await conn.execute(
        """WITH gone AS (DELETE FROM app.event WHERE org_id = %(org)s
                         AND created_at < now() - make_interval(days => %(days)s) RETURNING seq)
           UPDATE app.event_head SET oldest = greatest(oldest, (SELECT max(seq) + 1 FROM gone))
           WHERE org_id = %(org)s AND EXISTS (SELECT 1 FROM gone)
           RETURNING (SELECT count(*) FROM gone) AS n""", {"org": org_id, "days": keep_days})).fetchone()
    return 0 if row is None else (row["n"] if isinstance(row, dict) else row[0])


# ---- waking streams --------------------------------------------------------------------------


class EventHub:
    """Every org's head, polled; streams wait here for their org's head to pass their cursor."""

    def __init__(self, database: Database, poll_s: float) -> None:
        self.db, self.poll_s = database, poll_s
        self.heads: dict[UUID, int] = {}
        self._moved: dict[UUID, asyncio.Event] = {}
        self._task: asyncio.Task | None = None
        self.closed = False

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.get_running_loop().create_task(self._run(), name="event-hub")

    async def close(self) -> None:
        self.closed = True
        for ev in self._moved.values():
            ev.set()
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    async def _run(self) -> None:
        while not self.closed:
            try:
                await self.poll()
            except Exception:  # noqa: BLE001 - a database blip must not kill the hub
                log.warning("event hub poll failed", exc_info=True)
            await asyncio.sleep(self.poll_s)

    async def poll(self) -> None:
        async with self.db.tx() as conn:
            rows = await (await conn.execute("SELECT org_id, seq FROM app.event_heads()")).fetchall()
        for r in rows:
            if self.heads.get(r["org_id"]) != r["seq"]:
                self.heads[r["org_id"]] = r["seq"]
                ev = self._moved.pop(r["org_id"], None)
                if ev is not None:
                    ev.set()

    async def wait(self, org_id: UUID, after: int, timeout: float) -> bool:
        """True once the org's head is past `after` (or the hub closes); False on timeout."""
        if self.closed or self.heads.get(org_id, 0) > after:
            return True
        ev = self._moved.setdefault(org_id, asyncio.Event())
        try:
            await asyncio.wait_for(ev.wait(), timeout)
            return True
        except TimeoutError:
            return False


# ---- streaming -------------------------------------------------------------------------------


def frame(data: dict, *, event: str | None = None, seq: int | None = None) -> str:
    lines = []
    if seq is not None:
        lines.append(f"id: {seq}")
    if event is not None:
        lines.append(f"event: {event}")
    lines.append("data: " + json.dumps(data, separators=(",", ":")))
    return "\n".join(lines) + "\n\n"


def parse_last_id(value: str | None) -> int | None:
    if value is None or value.strip() == "":
        return None
    v = value.strip()
    if not v.isdigit() or len(v) > 18:
        raise ApiError(400, "invalid_request", "Last-Event-ID must be an event id this stream sent")
    return int(v)


class Stream:
    def __init__(self, request: Request, p: Principal, audience: Audience, expires_at: float,
                 feed=None) -> None:
        self.request, self.p, self.audience, self.expires_at = request, p, audience, expires_at
        self.feed = feed   # feed.Viewer: send feed items whole (T7.14)
        self.db: Database = request.app.state.db
        self.hub: EventHub = request.app.state.events
        s = request.app.state.settings
        self.heartbeat_s: float = s.events_heartbeat_s

    async def head(self) -> tuple[int, int]:
        async with self.db.as_principal(self.p, self.request.state.request_id) as conn:
            row = await (await conn.execute("SELECT seq, oldest FROM app.event_head")).fetchone()
        return (row["seq"], row["oldest"]) if row else (0, 1)

    async def page(self, after: int) -> tuple[list[dict], int, bool]:
        """(this caller's events after `after`, up to the head read in the same snapshot; the head; whether the
        caller's device or web key is still live). A device stream of a DPoP caller follows that key's device."""
        async with self.db.as_principal(self.p, self.request.state.request_id) as conn:
            head = await (await conn.execute("SELECT seq FROM app.event_head")).fetchone()
            head = head["seq"] if head else 0
            devices: list[UUID] = []
            if self.audience == "device":
                devices = [r["id"] for r in await (await conn.execute(
                    """SELECT id FROM app.device WHERE user_id = %s AND revoked_at IS NULL
                       AND (%s::text IS NULL OR jkt = %s)""", (self.p.user_id, self.p.jkt, self.p.jkt))).fetchall()]
                if self.p.jkt is not None and not devices:
                    from .revocation import wipe_order
                    self.end_extra = await wipe_order(conn, jkt=self.p.jkt)   # T8.19: a wipe, if ordered
                    return [], head, False
            if self.p.web_key_id is not None:   # a console's stream ends when its browser key is revoked (T7.35)
                live = await (await conn.execute("SELECT revoked_at IS NULL AS live FROM app.web_key WHERE id = %s",
                                                 (self.p.web_key_id,))).fetchone()
                if live is None or not live["live"]:
                    return [], head, False
            rows = await (await conn.execute(
                """SELECT seq, type, high FROM app.event
                   WHERE seq > %(after)s AND seq <= %(head)s AND audience = %(aud)s
                     AND (user_id IS NULL OR user_id = %(me)s)
                     AND (device_id IS NULL OR device_id = ANY(%(devices)s))
                   ORDER BY seq LIMIT %(limit)s""",
                {"after": after, "head": head, "aud": self.audience, "me": self.p.user_id, "devices": devices,
                 "limit": PAGE})).fetchall()
            if self.feed is not None:
                items = await self.feed.items(conn, [r["seq"] for r in rows if r["type"] == "feed"])
                rows = [{**r, "item": items.get(r["seq"])} for r in rows]
        return rows, head, True

    async def run(self, last_id: int | None) -> AsyncIterator[str]:
        yield "retry: 5000\n\n"
        head, oldest = await self.head()
        if last_id is None:
            cursor = head
            yield frame({"t": "ready"}, event="ready", seq=head)
        elif last_id > head or last_id < oldest - 1:
            cursor = head
            yield frame({"t": "reset"}, event="reset", seq=head)
        else:
            cursor = last_id
            yield frame({"t": "ready"}, event="ready")
        quiet_since = time.monotonic()
        while not self.hub.closed:
            rows, head, enrolled = await self.page(cursor)
            if not enrolled:
                reason = "web_key_revoked" if self.p.web_key_id is not None else "device_revoked"
                yield frame({"t": "end", "reason": reason, **getattr(self, "end_extra", {})}, event="end")
                return
            for r in rows:
                if self.feed is not None and r["type"] == "feed":
                    if r["item"] is None:   # not for this caller, or filtered out
                        continue
                    yield frame({"t": "feed", "item": r["item"]}, event="feed", seq=r["seq"])
                else:
                    yield frame({"t": "sync", "type": r["type"], **({"high": True} if r["high"] else {})},
                                seq=r["seq"])
                quiet_since = time.monotonic()
            if len(rows) == PAGE:
                cursor = rows[-1]["seq"]
                continue
            cursor = head
            left = self.expires_at - time.time()
            if left <= 0:
                yield frame({"t": "end", "reason": "token_expired"}, event="end")
                return
            wait = min(self.heartbeat_s - (time.monotonic() - quiet_since), left)
            if wait > 0 and await self.hub.wait(self.p.org_id, cursor, wait):
                continue
            if time.monotonic() - quiet_since >= self.heartbeat_s:
                yield ": hb\n\n"
                quiet_since = time.monotonic()


def respond(request: Request, p: Principal, tok: Token, audience: Audience, last_event_id: str | None, feed=None):
    s = request.app.state.settings
    expires_at = min(tok.exp or float("inf"), time.time() + s.events_max_stream_s)
    stream = Stream(request, p, audience, expires_at, feed)
    return StreamingResponse(stream.run(parse_last_id(last_event_id)), media_type="text/event-stream",
                             headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no"})


@router.get("/events/device", operation_id="streamDeviceEvents")
async def device_events(request: Request, p: Principal = Depends(require(READ)), tok: Token = Depends(token),
                        last_event_id: str | None = Header(None, alias="Last-Event-ID")):
    return respond(request, p, tok, "device", last_event_id)


@router.get("/events/dashboard", operation_id="streamDashboardEvents")
async def dashboard_events(request: Request, p: Principal = Depends(permit("events.dashboard")),
                           tok: Token = Depends(token), last_event_id: str | None = Header(None, alias="Last-Event-ID"),
                           feed: bool = False, filter_id: Annotated[str | None, Query(pattern=r"^ff_[0-9a-f]{32}$")] = None):
    """`feed=1`: feed items come whole (`event: feed`, T7.14), as the caller may see them and through their
    saved filter `filter_id`; items they may not see or that don't match are left out."""
    viewer = None
    if feed or filter_id is not None:
        if not allows(p.roles, "feed.read", request.state.access.work_functions):
            raise ApiError(403, "forbidden", "your role can't read the feed")
        from . import feed as feed_mod   # feed imports this module
        async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
            viewer = await feed_mod.viewer_for(request, p, conn, filter_id=filter_id)
    return respond(request, p, tok, "dashboard", last_event_id, viewer)
